package dev.oai.agents

import dev.oai.client.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import kotlin.test.*

private fun parseVoice(value: String) = Json.parseToJsonElement(value).jsonObject
private val call = """{"type":"function_call","status":"completed","call_id":"call_1","arguments":"{}","name":"time"}"""
private val message = """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"12:00"}]}"""
private fun answer(item: String) = parseVoice("""{"id":"response","status":"completed","output":[$item]}""")
private val start = parseVoice("""{"model":"live","delegation":{"type":"client"}}""")

class VoiceTest {
    private class Peer(val live: Boolean = true) : WebSocketListener() {
        val socket = CompletableDeferred<WebSocket>()
        val inbox = Channel<JsonObject>(16)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket.complete(webSocket)
            if (!live) webSocket.send("""{"type":"session.created","session":{}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = parseVoice(text)
            when (event["type"]?.jsonPrimitive?.content) {
                "session.start" -> webSocket.send("""{"type":"session.started","session":{}}""")
                "session.close" -> webSocket.send("""{"type":"session.closed","reason":"client","usage":{}}""")
                else -> inbox.trySend(event)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        suspend fun send(event: String) { check(socket.await().send(event)) }
        suspend fun receive(type: String) = inbox.receive().also { assertEquals(JsonPrimitive(type), it["type"]) }

        suspend fun delegate() {
            send("""{"type":"session.input_transcript.delta","start_ms":0,"end_ms":500,"delta":"time"}""")
            repeat(2) {
                send("""{"type":"session.delegation.created","offset_ms":500,"delegation":{"target":"client","id":"d"}}""")
            }
        }
    }

    private fun socketTest(live: Boolean = true, block: suspend CoroutineScope.(OpenAIClient, Peer) -> Unit) {
        runBlocking {
            MockWebServer().use { server ->
                val peer = Peer(live)
                server.enqueue(MockResponse().withWebSocketUpgrade(peer))
                OpenAIClient("dummy", server.url("/v1").toString()).use { client ->
                    withTimeout(10_000) { block(client, peer) }
                }
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun clientDelegationKeepsAudioFlowingDuringInterruption() = socketTest { client, peer ->
        var executions = 0
        val running = CompletableDeferred<Unit>()
        val interrupted = CompletableDeferred<Unit>()
        val clock = agent<Unit>("clock", "backend") {
            tool("time", "Read time", needsApproval = true) { _, _ ->
                executions++
                running.complete(Unit)
                interrupted.await()
                "12:00"
            }
        }
        val runner = Runner(Model { request, _ ->
            assertContains(request["input"].toString(), "time")
            answer(if (executions == 0) call else message)
        })
        client.live.connect(start).use { session ->
            val received = mutableListOf<Byte>()
            val listener = launch {
                runner.streamLive(session, clock, Unit, approve = { it.name == "time" }).collect {
                    if (it is LiveEvent.AudioDelta) received.addAll(it.audio.toList())
                    if (it is LiveEvent.TranscriptDelta && it.delta == "wait") interrupted.complete(Unit)
                }
            }
            peer.delegate()
            running.await()
            peer.send("""{"type":"session.output_audio.delta","delta":"AQ=="}""")
            session.appendAudio(byteArrayOf(9))
            peer.receive("session.input_audio.append")
            peer.send("""{"type":"session.input_transcript.delta","start_ms":700,"end_ms":900,"delta":"wait"}""")
            val spoken = peer.receive("session.commentary.append")
            assertEquals(JsonPrimitive("d"), spoken["delegation_id"])
            assertEquals(JsonPrimitive("12:00"), spoken["content"])
            peer.send("""{"type":"session.output_audio.delta","delta":"Ag=="}""")
            session.finish()
            listener.join()
            assertEquals(listOf<Byte>(1, 2), received)
        }
        assertEquals(1, executions)
    }

    @Test fun droppedConnectionCancelsBackendAndDoesNotReconnect() = socketTest { client, peer ->
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val runner = Runner(Model { _, _ ->
            started.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        })
        client.live.connect(start).use { session ->
            val listener = launch {
                assertFailsWith<SocketException> {
                    runner.streamLive(session, agent<Unit>("test", "model"), Unit).collect {}
                }
            }
            peer.delegate()
            started.await()
            peer.socket.await().close(1011, "test")
            stopped.await()
            listener.join()
        }
    }

    @Test fun responsesDelegationSubmitsAllResultsOnceBeforeContinuing() = socketTest { client, peer ->
        var count = 0
        val tools = VoiceTools(listOf(FunctionTool<Unit>("time", "Read time") { _, _ -> (++count).toString() }), Unit)
        val configuration = parseVoice("""{"model":"live","delegation":{"type":"responses","responses":{"model":"m","tools":${tools.definitions()}}}}""")
        client.live.connect(configuration).use { session ->
            val listener = launch { tools.stream(session).collect {} }
            suspend fun envelope(event: String) {
                peer.send("""{"type":"response.event","delegation_id":"d","event":$event}""")
            }
            envelope("""{"type":"response.created","response":{"id":"r"}}""")
            for (item in listOf(call, call, call.replace("call_1", "call_2"))) {
                envelope("""{"type":"response.output_item.done","item":$item}""")
            }
            envelope("""{"type":"response.completed","response":{"id":"r","output":[]}}""")
            repeat(2) { index ->
                val item = peer.receive("response.item.create").getValue("item").jsonObject
                assertEquals(JsonPrimitive("call_${index + 1}"), item["call_id"])
            }
            peer.receive("response.create")
            session.finish()
            listener.join()
        }
        assertEquals(2, count)
    }

    @Test fun realtimeSkipsCancelledCallsAndDefaultsToDenial() = socketTest(false) { client, peer ->
        val tool = FunctionTool<Unit>("time", "Read time", needsApproval = true) { _, _ -> error("unapproved") }
        val tools = VoiceTools(listOf(tool), Unit)
        assertFalse("strict" in tools.realtimeDefinitions().first().jsonObject)
        client.realtime.connect("voice").use { session ->
            val listener = launch { tools.stream(session).collect {} }
            peer.send("""{"type":"response.done","response":{"status":"cancelled","output":[${call.replace("call_1", "ignore")}]}}""")
            repeat(2) { peer.send("""{"type":"response.done","response":{"status":"completed","output":[$call]}}""") }
            val item = peer.receive("conversation.item.create").getValue("item").jsonObject
            assertEquals(JsonPrimitive("call_1"), item["call_id"])
            assertContains(item.getValue("output").jsonPrimitive.content, "denied")
            peer.receive("response.create")
            peer.socket.await().close(1000, null)
            listener.join()
            assertTrue(peer.inbox.tryReceive().isFailure)
        }
    }

    @Test fun realtimeHandoffWaitsForUpdateAndGuardrailStopsOnlyBlockedResponse() = socketTest(false) { client, peer ->
        val clock = RealtimeAgent<Unit>("Clock", "Time specialist",
            outputGuardrails = listOf(Guardrail("private") { _, text -> "private" !in text }))
        val receptionist = RealtimeAgent("Reception", "Route requests",
            handoffs = listOf(RealtimeHandoff<Unit>("time", "Transfer to Clock") { _, _ -> clock }))
        client.realtime.connect("voice").use { session ->
            val result = async { receptionist.stream(session, Unit, checkInterval = 4).toList() }
            suspend fun update(instructions: String) {
                val payload = peer.receive("session.update").getValue("session").jsonObject
                assertEquals(JsonPrimitive(instructions), payload["instructions"])
                peer.send("""{"type":"session.updated","session":$payload}""")
            }
            update(receptionist.instructions)
            peer.send("""{"type":"response.created","response":{"id":"r"}}""")
            peer.send("""{"type":"response.done","response":{"id":"r","status":"completed","output":[$call]}}""")
            update(clock.instructions)
            peer.receive("conversation.item.create")
            peer.receive("response.create")
            peer.send("""{"type":"response.created","response":{"id":"r2"}}""")
            peer.send("""{"type":"response.output_audio_transcript.delta","response_id":"r2","delta":"private"}""")
            assertEquals(JsonPrimitive("r2"), peer.receive("response.cancel")["response_id"])
            peer.send("""{"type":"response.output_audio.delta","response_id":"r2","delta":"AQ=="}""")
            peer.send("""{"type":"response.done","response":{"id":"r2","status":"cancelled","output":[]}}""")
            peer.send("""{"type":"response.created","response":{"id":"r3"}}""")
            peer.send("""{"type":"response.output_audio.delta","response_id":"r3","delta":"Ag=="}""")
            peer.socket.await().close(1000, null)
            val events = result.await()
            assertEquals(listOf("Reception", "Clock"), events.filterIsInstance<RealtimeAgentEvent.Active>().map { it.agentName })
            assertContains(events, RealtimeAgentEvent.Blocked("r2", "private"))
            val audio = events.filterIsInstance<RealtimeAgentEvent.Raw>().map { it.event }
                .filterIsInstance<RealtimeEvent.AudioDelta>().single().audio
            assertContentEquals(byteArrayOf(2), audio)
        }
    }

    @Test fun realtimeCorrectionsAreScopedAndBounded() = socketTest(false) { client, peer ->
        val agent = RealtimeAgent<Unit>("Safe",
            outputGuardrails = listOf(Guardrail("private") { _, _ -> false }))
        client.realtime.connect("voice").use { session ->
            val result = async { agent.stream(session, Unit, maxGuardrailCorrections = 1).toList() }
            peer.receive("session.update")
            peer.send("""{"type":"session.updated","session":{}}""")
            suspend fun begin(id: String) {
                peer.send("""{"type":"response.created","response":{"id":"$id"}}""")
                peer.send("""{"type":"response.output_text.delta","response_id":"$id","delta":"secret"}""")
            }
            suspend fun done(id: String) {
                peer.send("""{"type":"response.done","response":{"id":"$id","status":"completed","output":[]}}""")
            }
            begin("stale")
            begin("current")
            done("stale")
            done("current")
            val feedback = peer.receive("conversation.item.create").getValue("item").jsonObject
            assertEquals(JsonPrimitive("user"), feedback["role"])
            assertContains(feedback.toString(), "private")
            assertFalse(feedback.toString().contains("secret"))
            peer.receive("response.create")
            assertFalse(session.correctIfCurrent("stale", "duplicate feedback"))
            assertFalse(session.correctIfCurrent("current", "duplicate feedback"))
            begin("last")
            done("last")
            peer.socket.await().close(1000, null)
            assertEquals(3, result.await().filterIsInstance<RealtimeAgentEvent.Blocked>().size)
            assertTrue(peer.inbox.tryReceive().isFailure)
        }
    }

    @Test fun realtimeInteractiveApprovalChecksBeforeAndAfterDecision() = socketTest(false) { client, peer ->
        var checks = 0
        var calls = 0
        val tool = FunctionTool<String>("time", "Read time", needsApproval = true,
            inputGuardrails = listOf(Guardrail("available") { _, _ -> ++checks > 1 }),
        ) { _, _ -> calls++; "noon" }
        val agent = RealtimeAgent("Clock", tools = listOf(tool), dynamicInstructions = { "Hello $it" },
            handoffs = listOf(RealtimeHandoff<String>("hidden", "Disabled", enabled = { false }) { _, _ ->
                error("Unreachable")
            }))
        client.realtime.connect("voice").use { session ->
            val approvals = Channel<RealtimeAgentEvent.ApprovalRequired>(1)
            val received = mutableListOf<RealtimeAgentEvent>()
            val listener = launch {
                agent.stream(session, "Pat", interactiveApprovals = true, preApprovalChecks = true).collect {
                    received += it
                    if (it is RealtimeAgentEvent.ApprovalRequired) approvals.send(it)
                }
            }
            val config = peer.receive("session.update").getValue("session").jsonObject
            assertEquals(JsonPrimitive("Hello Pat"), config["instructions"])
            assertEquals(1, config.getValue("tools").jsonArray.size)
            peer.send("""{"type":"session.updated","session":$config}""")
            for (i in 1..3) {
                val request = call.replace("call_1", "call_$i")
                peer.send("""{"type":"response.created","response":{"id":"r$i"}}""")
                peer.send("""{"type":"response.done","response":{"id":"r$i","status":"completed","output":[$request]}}""")
                if (i > 1) {
                    val pending = approvals.receive()
                    assertEquals("call_$i", pending.call.id)
                    assertTrue(if (i == 2) pending.reject() else pending.approve())
                    assertFalse(pending.approve())
                }
                val item = peer.receive("conversation.item.create").getValue("item").jsonObject
                assertEquals(JsonPrimitive(if (i < 3) "Tool call denied." else "noon"), item["output"])
                peer.receive("response.create")
            }
            peer.socket.await().close(1000, null)
            listener.join()
            assertEquals(1, calls)
            assertEquals(4, checks)
            assertEquals(2, received.filterIsInstance<RealtimeAgentEvent.ToolDenied>().size)
            assertEquals(1, received.filterIsInstance<RealtimeAgentEvent.ToolStarted>().size)
            assertEquals(1, received.filterIsInstance<RealtimeAgentEvent.ToolFinished>().size)
        }
    }

    @Test fun realtimeInterruptTruncatesCompletedAudioAtPlayerPosition() = socketTest(false) { client, peer ->
        val playback = RealtimePlaybackTracker()
        val played = CompletableDeferred<Unit>()
        val interrupted = mutableListOf<String>()
        client.realtime.connect("voice").use { session ->
            val listener = launch {
                RealtimeAgent<Unit>("Clock").stream(session, Unit, playback = playback).collect { event ->
                    if (event is RealtimeAgentEvent.Raw && event.event is RealtimeEvent.AudioDelta) {
                        assertTrue(playback.played("item", 80))
                        played.complete(Unit)
                    }
                    if (event is RealtimeAgentEvent.AudioInterrupted) interrupted += event.responseId
                }
            }
            peer.receive("session.update")
            peer.send("""{"type":"session.updated","session":{}}""")
            peer.send("""{"type":"response.created","response":{"id":"r"}}""")
            val audio = java.util.Base64.getEncoder().encodeToString(ByteArray(9600))
            peer.send("""{"type":"response.output_audio.delta","response_id":"r","item_id":"item","content_index":0,"delta":"$audio"}""")
            peer.send("""{"type":"response.done","response":{"id":"r","status":"completed","output":[]}}""")
            played.await()
            peer.send("""{"type":"input_audio_buffer.speech_started","audio_start_ms":80,"item_id":"user"}""")
            val truncation = peer.receive("conversation.item.truncate")
            assertEquals(JsonPrimitive(80), truncation["audio_end_ms"])
            assertEquals(JsonPrimitive("item"), truncation["item_id"])
            assertFalse(playback.played("item", 90))
            peer.socket.await().close(1000, null)
            listener.join()
            assertEquals(listOf("r"), interrupted)
        }
    }

    @Test fun transcriptionCommitsAtEofAndOrdersOutOfOrderCompletions() = socketTest(false) { client, peer ->
        val frame = TranscriptionInput.Audio(ByteArray(9600))
        val input = kotlinx.coroutines.flow.flowOf(frame, TranscriptionInput.Commit, frame)
        val result = async { StreamingTranscriber(client).stream(input).toList() }
        val config = peer.receive("session.update").getValue("session").jsonObject
        assertEquals(JsonPrimitive("transcription"), config["type"])
        peer.send("""{"type":"session.updated","session":$config}""")
        for (id in listOf("a", "b")) {
            peer.receive("input_audio_buffer.append")
            peer.receive("input_audio_buffer.commit")
            peer.send("""{"type":"input_audio_buffer.committed","item_id":"$id"}""")
        }
        for (id in listOf("b", "a")) {
            peer.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"$id","transcript":"$id"}""")
        }
        assertEquals(listOf("a", "b"), result.await())
    }

    @Test fun serverVadDrainsSpeechAtEndOfInput() = socketTest(false) { client, peer ->
        val audio = kotlinx.coroutines.flow.flowOf(ByteArray(9600))
        assertFailsWith<IllegalArgumentException> {
            StreamingTranscriber(client, "gpt-live-transcribe").streamVad(audio)
        }
        val result = async {
            StreamingTranscriber(client).streamVad(audio, ServerVad(silenceDurationMillis = 200)).toList()
        }
        suspend fun update(): JsonObject {
            val config = peer.receive("session.update").getValue("session").jsonObject
            peer.send("""{"type":"session.updated","session":$config}""")
            return config.getValue("audio").jsonObject.getValue("input").jsonObject
        }
        val input = update()
        assertEquals(JsonPrimitive("gpt-4o-mini-transcribe"), input.getValue("transcription").jsonObject["model"])
        val detector = input.getValue("turn_detection").jsonObject
        assertEquals(JsonPrimitive("server_vad"), detector["type"])
        assertEquals(JsonPrimitive(200), detector["silence_duration_ms"])
        peer.receive("input_audio_buffer.append")
        peer.send("""{"type":"input_audio_buffer.speech_started","item_id":"a","audio_start_ms":0}""")
        repeat(3) { peer.receive("input_audio_buffer.append") }
        assertEquals(JsonNull, update()["turn_detection"])
        peer.send("""{"type":"input_audio_buffer.speech_stopped","item_id":"a","audio_end_ms":200}""")
        peer.send("""{"type":"input_audio_buffer.committed","item_id":"a"}""")
        peer.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"a","transcript":"Hi"}""")
        assertEquals(listOf("Hi"), result.await())
    }

    @Test fun pipelineDoesNotSynthesizeRejectedReplies() {
        runBlocking {
            val runner = Runner(Model { _, _ -> answer(message) })
            val guarded = agent<Unit>("guarded", "backend") {
                outputGuardrails += Guardrail("block") { _, _ -> false }
            }
            val pipeline = VoicePipeline(runner, Transcriber { "time" }, SpeechSynthesizer {
                error("Unchecked text reached speech synthesis")
            })
            val received = mutableListOf<VoiceEvent>()
            assertFailsWith<GuardrailTriggered> {
                pipeline.stream(guarded, AudioInput(byteArrayOf(1)), Unit).collect { received += it }
            }
            assertEquals(listOf<VoiceEvent>(VoiceEvent.Transcribed("time")), received)
        }
    }

    @Test fun pipelineTranscribesThenSpeaksCheckedReply() {
        runBlocking {
            MockWebServer().use { server ->
                val bytes = byteArrayOf(0, 1, 2, 3)
                server.enqueue(MockResponse().setBody("""{"text":"say noon"}"""))
                server.enqueue(MockResponse().setBody(answer(message).toString()))
                server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
                OpenAIClient("dummy", server.url("/v1").toString()).use { client ->
                    val events = withTimeout(10_000) {
                        VoicePipeline(client).stream(agent<Unit>("clock", "backend"), AudioInput(bytes), Unit).toList()
                    }
                    assertEquals(VoiceEvent.Transcribed("say noon"), events.first())
                    assertEquals(VoiceEvent.Reply("12:00"), events[1])
                    assertContentEquals(bytes.toList(), events.filterIsInstance<VoiceEvent.Audio>().flatMap { it.bytes.toList() })
                    assertEquals(VoiceEvent.TurnFinished, events.last())
                    assertEquals("/v1/audio/transcriptions", server.takeRequest().path)
                    assertContains(server.takeRequest().body.readUtf8(), "say noon")
                    assertContains(server.takeRequest().body.readUtf8(), "12:00")
                }
            }
        }
    }
}
