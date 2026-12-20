package dev.oai.client

import dev.oai.client.models.InputAudioFormat
import dev.oai.client.models.RawAudioFormatParam
import dev.oai.client.models.ResponsesClientEventResponseCreate
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class WebSocketTest {
    private class Peer(server: MockWebServer, val firstEvent: String? = null) : WebSocketListener() {
        val socket = CompletableDeferred<WebSocket>()
        val closed = CompletableDeferred<Unit>()
        val messages = Channel<JsonObject>(16)
        init { server.enqueue(MockResponse().withWebSocketUpgrade(this)) }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            firstEvent?.let(webSocket::send)
            socket.complete(webSocket)
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            check(messages.trySend(Json.parseToJsonElement(text).jsonObject).isSuccess)
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(Unit) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.complete(Unit) }
        suspend fun emit(raw: String) { assertTrue(socket.await().send(raw)) }
        suspend fun next(type: String) = messages.receive().also { assertEquals(JsonPrimitive(type), it["type"]) }
    }

    private fun scenario(block: suspend CoroutineScope.(MockWebServer, OpenAIClient) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("demo", server.url("/v1/").toString()).use { client ->
                withTimeout(8_000) { block(server, client) }
            }
        }
    }

    @Test fun liveStartsBeforeAudioAndFinalizesWhileReceiving() = scenario { server, client ->
        val peer = Peer(server)
        val settings = buildJsonObject { put("model", "live"); put("delegation", JsonNull) }
        val opening = async { client.live.connect(settings) }
        assertEquals(settings, peer.next("session.start")["session"])
        val upgrade = server.takeRequest()
        assertEquals("/v1/live/sessions", upgrade.path)
        assertEquals("Bearer demo", upgrade.getHeader("Authorization"))
        assertFalse(opening.isCompleted)
        peer.emit("""{"type":"session.started","session":{"id":"s1"}}""")
        opening.await().use { session ->
            val events = async { session.events.toList() }
            session.appendAudio(byteArrayOf(0, 1))
            assertEquals(JsonPrimitive("AAE="), peer.next("session.input_audio.append")["audio"])
            peer.emit("""{"type":"session.output_audio.delta","delta":"AgM="}""")
            peer.emit("""{"type":"session.delegation.created","delegation":{"id":"d","target":"client"}}""")
            session.appendCommentary("done", "d")
            assertEquals(JsonPrimitive("d"), peer.next("session.commentary.append")["delegation_id"])
            peer.emit("""{"type":"response.event","event":{"type":"response.output_text.delta","delta":"nested"}}""")
            val finishing = async { session.finish() }
            peer.next("session.close")
            assertFailsWith<SocketException> { session.mute() }
            peer.emit("""{"type":"session.closed","reason":"close_requested","usage":{"seconds":7}}""")
            assertEquals(JsonPrimitive(7), finishing.await().usage["seconds"])
            val result = events.await()
            assertNotNull(assertIs<LiveEvent.Started>(result[0]).variant)
            assertContentEquals(byteArrayOf(2, 3), assertIs<LiveEvent.AudioDelta>(result[1]).audio)
            assertEquals("d", assertIs<LiveEvent.DelegationCreated>(result[2]).id)
            val nested = assertIs<LiveEvent.Response>(result[3]).event
            assertEquals("nested", assertIs<ResponsesEvent.TextDelta>(nested).delta)
            assertIs<LiveEvent.Closed>(result[4])
        }
    }

    @Test fun liveStartupErrorAndMissingFinalizationAreReported() = scenario { server, client ->
        val peer = Peer(server)
        val error = async {
            assertFailsWith<SocketException> { client.live.connect(JsonObject(emptyMap())) }
        }
        peer.next("session.start")
        peer.emit("""{"type":"error","error":{"code":"bad"}}""")
        assertEquals(JsonPrimitive("bad"), error.await().event!!["error"]!!.jsonObject["code"])
        server.takeRequest()
        val sideband = Peer(server)
        client.live.attach("s/1").use {
            assertEquals("/v1/live/sessions/s%2F1/attach", server.takeRequest().path)
            val failed = async { assertFailsWith<SocketException> { it.finish() } }
            sideband.next("session.close")
            sideband.socket.await().close(1000, null)
            assertEquals(1000, failed.await().closeCode)
        }
    }

    @Test fun realtimeControlsAndInterruptions() = scenario { server, client ->
        val peer = Peer(server, """{"type":"session.created"}""")
        client.realtime.connect("abc+xyz", mapOf("OpenAI-Safety-Identifier" to "sid")).use { session ->
            val request = server.takeRequest()
            assertEquals("/v1/realtime?model=abc%2Bxyz", request.path)
            assertEquals("sid", request.getHeader("OpenAI-Safety-Identifier"))
            assertEquals("session.created", session.receive().type)
            session.appendAudio(byteArrayOf(0, 0))
            session.commitAudio()
            session.createResponse()
            peer.next("input_audio_buffer.append")
            peer.next("input_audio_buffer.commit")
            peer.next("response.create")
            peer.emit("""{"type":"input_audio_buffer.speech_started","audio_start_ms":500}""")
            assertEquals(500L, assertIs<RealtimeEvent.SpeechStarted>(session.receive()).audioStartMs)
            session.cancelResponse("resp")
            session.truncateItem("item", 80)
            peer.next("response.cancel")
            assertEquals(JsonPrimitive(80), peer.next("conversation.item.truncate")["audio_end_ms"])
        }
    }

    @Test fun responsesContinuesOnSameConnectionAndNeverReplays() = scenario { server, client ->
        val peer = Peer(server)
        client.responses.connect().use { session ->
            assertEquals("/v1/responses", server.takeRequest().path)
            session.create("model", "first")
            assertNull(peer.next("response.create")["stream"])
            peer.emit("""{"type":"response.output_text.delta","delta":"hi","stream_id":"a"}""")
            peer.emit("""{"type":"future.event","field":null}""")
            peer.emit("""{"type":"response.completed","response":{"id":"r1"}}""")
            assertEquals("a", assertIs<ResponsesEvent.TextDelta>(session.receive()).streamId)
            val unknown = assertIs<ResponsesEvent.Other>(session.receive())
            assertNull(unknown.variant)
            assertEquals(JsonNull, unknown.raw["field"])
            val responseId = assertIs<ResponsesEvent.Completed>(session.receive()).response["id"]!!.jsonPrimitive.content
            session.create("model", "second", responseId)
            assertEquals(JsonPrimitive("r1"), peer.next("response.create")["previous_response_id"])
            peer.socket.await().close(1011, "backend failed")
            assertEquals(1011, assertFailsWith<SocketException> { session.receive() }.closeCode)
            assertFailsWith<SocketException> { session.create("model", "third") }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun cancelledCollectorReleasesSocket() = scenario { server, client ->
        val peer = Peer(server)
        val session = client.responses.connect()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) { session.events.collect {} }
        collecting.cancelAndJoin()
        peer.closed.await()
        assertFailsWith<SocketException> { session.create("m", "q") }
    }

    @Test fun boundedQueuesFailExplicitly() = scenario { server, client ->
        val peer = Peer(server)
        client.responses.connect(options = SocketOptions(receiveCapacity = 1, sendQueueBytes = 4)).use { session ->
            assertFailsWith<SocketException> { session.create("m", "q") }
            peer.emit("""{"type":"one"}""")
            peer.emit("""{"type":"two"}""")
            peer.closed.await()
            assertEquals("one", session.receive().type)
            assertTrue(assertFailsWith<SocketException> { session.receive() }.message!!.contains("buffer full"))
        }
    }

    @Test fun rejectionRetainsRequestId() = scenario { server, client ->
        server.enqueue(MockResponse().setResponseCode(403).setHeader("x-request-id", "req"))
        val error = assertFailsWith<SocketException> { client.responses.connect() }
        assertEquals(403, error.statusCode)
        assertEquals("req", error.requestId)
    }

    @Test fun finalizationTimeoutDisconnects() = scenario { server, client ->
        val peer = Peer(server)
        client.live.attach("old").use { session ->
            assertFailsWith<TimeoutCancellationException> { session.finish(100) }
            peer.closed.await()
            assertFailsWith<SocketException> { session.appendAudio(byteArrayOf(1, 2)) }
        }
    }

    @Test fun malformedEventTerminatesTranscriptionSocket() = scenario { server, client ->
        val peer = Peer(server)
        client.realtime.connectTranscription().use {
            assertEquals("/v1/realtime?intent=transcription", server.takeRequest().path)
            peer.emit("invalid json")
            assertFailsWith<SocketException> { it.receive() }
            peer.closed.await()
        }
    }

    @Test fun betaConnections() = scenario { server, client ->
        Peer(server, """{"type":"session.created"}""")
        client.beta.realtime.connect("old").use {
            val request = server.takeRequest()
            assertEquals("/v1/realtime?model=old", request.path)
            assertEquals("realtime=v1", request.getHeader("OpenAI-Beta"))
        }
        Peer(server)
        client.beta.responses.connect(headers = mapOf("OpenAI-Beta" to "feature=v1")).use {
            val request = server.takeRequest()
            assertEquals("/v1/responses", request.path)
            assertEquals("feature=v1", request.getHeader("OpenAI-Beta"))
        }
    }

    @Test fun commandsMatchPythonSdk() = scenario { server, client ->
        val fixture = Json.parseToJsonElement(
            WebSocketTest::class.java.getResource("/socket-frames.json")!!.readText()
        ).jsonObject
        suspend fun Peer.checkFrames(key: String) {
            for (expected in fixture.getValue(key).jsonArray) {
                val frame = messages.receive()
                val stable = if (frame["type"] == JsonPrimitive("session.start")) {
                    assertNotNull(frame["event_id"])
                    JsonObject(frame - "event_id")
                } else frame
                assertEquals(expected, stable)
            }
        }
        val item = buildJsonObject {
            put("type", "function_call_output")
            put("call_id", "call")
            put("output", "ok")
        }
        val audio = byteArrayOf(1, 2)
        val live = Peer(server, """{"type":"session.started"}""")
        client.live.fork("old", buildJsonObject { put("model", "m") }).use {
            assertEquals("/v1/live/sessions/old/fork", server.takeRequest().path)
            it.update(JsonObject(emptyMap()))
            it.appendAudio(audio)
            it.mute()
            it.mute(false)
            it.playFixture(audio)
            it.appendInstructions("hello", null, "1")
            it.appendThinking("", "d", "2")
            it.appendCommentary("done", "d", "3")
            it.createDecision("4")
            it.createDecisionItem(item)
            it.deleteDecisionItem("id")
            it.createResponseItem(item)
            it.createResponse()
            val finishing = async { it.finish() }
            live.checkFrames("live")
            live.emit("""{"type":"session.closed"}""")
            finishing.await()
        }
        val realtime = Peer(server)
        client.realtime.attach("c").use {
            assertEquals("/v1/realtime?call_id=c", server.takeRequest().path)
            it.update(buildJsonObject { put("type", "realtime") })
            it.appendAudio(audio)
            it.commitAudio()
            it.clearAudio()
            it.clearOutputAudio()
            it.createResponse(buildJsonObject { putJsonArray("output_modalities") { add("text") } })
            it.cancelResponse("r")
            it.createItem(item, "previous")
            it.retrieveItem("id")
            it.truncateItem("id", 700)
            it.deleteItem("id")
            realtime.checkFrames("realtime")
        }
        val translation = Peer(server, """{"type":"session.created"}""")
        client.realtime.translations.connect("translate").use {
            assertEquals("/v1/realtime/translations?model=translate", server.takeRequest().path)
            assertEquals("session.created", it.receive().type)
            it.update(Json.parseToJsonElement("""{"audio":{"output":{"language":"fr"}}}""").jsonObject)
            it.appendAudio(audio)
            translation.emit("""{"type":"session.output_transcript.delta","delta":"Bonjour"}""")
            assertEquals("Bonjour", it.receive().transcript)
            val finishing = async { it.finish() }
            translation.checkFrames("translation")
            translation.emit("""{"type":"session.closed"}""")
            assertEquals("session.closed", finishing.await().type)
        }
        val responses = Peer(server)
        client.responses.connect().use {
            it.create("m", "q", "r")
            it.steer(JsonPrimitive("q2"), "r")
            it.createAudioBuffer("clip", InputAudioFormat(RawAudioFormatParam(sampleRate = 24000)), "lane")
            it.appendAudioBuffer("clip", byteArrayOf(1, 2), "lane")
            it.deleteAudioBuffer("clip", "lane")
            it.create(ResponsesClientEventResponseCreate(
                model = "m", store = false, input = bufferedAudioInput("tone", "Describe the clip"),
            ))
            responses.checkFrames("responses")
            assertFailsWith<IllegalArgumentException> { bufferedAudioInput("", "Describe this") }
            assertFailsWith<IllegalArgumentException> {
                it.create(ResponsesClientEventResponseCreate(model = "m", stream = true))
            }
            assertFailsWith<IllegalArgumentException> { it.appendAudioBuffer("clip", ByteArray(262145)) }
            assertFailsWith<IllegalArgumentException> { it.deleteAudioBuffer("clip", "bad lane") }
        }
        val sideband = Peer(server)
        client.live.attach("s").use {
            it.send(dev.oai.client.models.LiveTransportDTMFSendParam(event = "1", eventId = "dtmf"))
            sideband.checkFrames("sideband")
        }
    }
}
