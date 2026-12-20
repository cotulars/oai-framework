package dev.oai.examples

import dev.oai.agents.*
import java.util.concurrent.atomic.AtomicInteger
import dev.oai.client.*
import dev.oai.client.models.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Billable, bounded connection / audio transport check. Never opens the local microphone. */
suspend fun checkLive(client: OpenAIClient) {
    val configuration = LiveSessionCreateParams(
        model = "gpt-live-1.2", speechEagerness = "low",
        delegation = LiveSessionCreateParamsDelegation(LiveClientDelegationParam()),
        audio = LiveInitialSessionAudioParam(
            format = LiveAudioFormat(LiveSessionAudioFormatPCMParam(rate = 24_000)),
            output = LiveInitialSessionAudioOutputParam(LiveInitialSessionAudioOutputParamVoice("lino")),
        ),
    )
    withTimeout(10_000) {
        client.live.connect(configuration).use { session ->
            val receiver = launch {
                session.events.collect { event ->
                    if (event is LiveEvent.Error) error("Live command failed: ${event.error["code"]}")
                }
            }
            val silence = ByteArray(960)
            repeat(25) {
                session.appendAudio(silence)
                delay(20)
            }
            val closed = session.finish()
            receiver.join()
            println("Live session finalized. Usage ${closed.usage}")
        }
    }
}

/** Send one synthetic status request as raw 24 kHz mono PCM16LE. No microphone or file access. */
suspend fun checkLiveAgent(client: OpenAIClient, pcm: ByteArray) {
    require(pcm.size in 2..480_000 && pcm.size % 2 == 0) { "Expected up to 10 seconds of PCM16LE" }
    val runs = AtomicInteger()
    val requests = AtomicInteger()
    val calls = AtomicInteger()
    val status = agent<Unit>("Status", "gpt-4.1-mini") {
        instructions = "Use lookup for the current status."
        settings = buildJsonObject {
            put("max_output_tokens", 64)
            put("store", false)
            put("parallel_tool_calls", false)
            put("tool_choice", "required")
        }
        hooks += RunHook {
            if (it is RunEvent.ModelStarted) check(requests.incrementAndGet() <= 2)
            if (it is RunEvent.ModelFinished) println("Live backend usage ${it.response["usage"]}")
        }
        stopOnTools += "lookup"
        tool("lookup", "Read the current status") { _, _ ->
            check(calls.incrementAndGet() == 1)
            "The current status is green."
        }
    }
    val config = buildJsonObject {
        put("model", "gpt-live-1.2")
        put("instructions", "Delegate the user's status request to the backend once. " +
            "Wait for the result and say the status aloud in English.")
        putJsonObject("delegation") { put("type", "client") }
        putJsonObject("audio") {
            putJsonObject("format") { put("type", "audio/pcm"); put("rate", 24_000) }
            putJsonObject("output") { put("voice", "marin") }
        }
    }
    withTimeout(35_000) {
        client.live.connect(config).use { session ->
            val verified = CompletableDeferred<Unit>()
            val output = StringBuilder()
            var audioBytes = 0
            var acknowledged = false
            val receiver = launch {
                Runner(client).streamLive(session, status, Unit, input = {
                    check(runs.incrementAndGet() == 1)
                    it.asInput()
                }).collect { event ->
                    if (event is LiveEvent.Error) error("Live command failed: ${event.error["code"]}")
                    if (event.type == "session.commentary.appended") acknowledged = true
                    if (calls.get() == 1) {
                        if (event is LiveEvent.AudioDelta) {
                            val bytes = event.audio
                            if (bytes.any { it != 0.toByte() }) audioBytes += bytes.size
                        }
                        if (event is LiveEvent.TranscriptDelta && !event.input) output.append(event.delta)
                        if (acknowledged && audioBytes > 0 && output.contains("green", ignoreCase = true)) {
                            verified.complete(Unit)
                        }
                    }
                }
            }
            val sender = launch {
                val frame = ByteArray(960)
                var offset = 0
                while (isActive) {
                    frame.fill(0)
                    val end = minOf(offset + frame.size, pcm.size)
                    pcm.copyInto(frame, 0, offset, end)
                    offset = end
                    session.appendAudio(frame)
                    delay(20)
                }
            }
            val succeeded = withTimeoutOrNull(26_000) { verified.await() } != null
            sender.cancelAndJoin()
            val closed = session.finish()
            receiver.join()
            println("Live agent usage ${closed.usage}")
            println("Delegations ${runs.get()}, calls ${calls.get()}, acknowledged $acknowledged, audio bytes $audioBytes")
            check(succeeded) { "Expected a spoken status after one tool call" }
        }
    }
}
