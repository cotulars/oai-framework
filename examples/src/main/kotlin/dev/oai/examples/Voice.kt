package dev.oai.examples

import dev.oai.agents.*
import dev.oai.client.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import java.time.Instant
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlin.concurrent.thread

// Both the Live session and delegated Responses requests are billable.
fun main() = runBlocking {
    require(!System.getenv("OPENAI_API_KEY").isNullOrBlank()) { "Set OPENAI_API_KEY" }
    val clock = agent<Unit>("Clock", System.getenv("OPENAI_MODEL") ?: "gpt-4.1-mini") {
        instructions = "Resolve the latest user request from the transcript. Use utc_time for the current time. " +
            "Ask for clarification when uncertain. Reply briefly in the user's language."
        tool("utc_time", "Get the current date and time in UTC") { _, _ -> Instant.now().toString() }
    }
    val configuration = buildJsonObject {
        put("model", System.getenv("OPENAI_LIVE_MODEL") ?: "gpt-live-1.1")
        put("instructions", "Be brief. Delegate requests for the current time or date to the backend.")
        putJsonObject("delegation") { put("type", "client") }
        putJsonObject("audio") {
            putJsonObject("format") { put("type", "audio/pcm"); put("rate", 24_000) }
            putJsonObject("output") { put("voice", "marin") }
        }
    }
    val format = AudioFormat(24_000f, 16, 1, true, false)
    AudioSystem.getTargetDataLine(format).use { mic ->
        AudioSystem.getSourceDataLine(format).use { speaker ->
            mic.open(format, 9600)
            speaker.open(format, 4800)
            OpenAIClient().use { client ->
                client.live.connect(configuration).use { session ->
                    println("Live microphone active. Use headphones. Ask for the UTC time. Press Enter to finish.")
                    val stop = CompletableDeferred<Unit>()
                    thread(isDaemon = true, name = "voice-console") {
                        try { System.`in`.bufferedReader().readLine() } finally { stop.complete(Unit) }
                    }
                    coroutineScope {
                        mic.start()
                        speaker.start()
                        val audio = Channel<ByteArray>(32)
                        val capture = launch(Dispatchers.IO) {
                            val frame = ByteArray(960) // 20 ms, including silence
                            while (isActive) {
                                if (mic.available() < frame.size) { delay(5); continue }
                                check(mic.read(frame, 0, frame.size) == frame.size)
                                session.appendAudio(frame)
                            }
                        }
                        val playback = launch(Dispatchers.IO) {
                            for (chunk in audio) {
                                var offset = 0
                                while (isActive && offset < chunk.size) {
                                    val size = minOf(chunk.size - offset, speaker.available())
                                    if (size == 0) { delay(5); continue }
                                    offset += speaker.write(chunk, offset, size)
                                }
                            }
                        }
                        val shutdown = launch {
                            stop.await()
                            capture.cancelAndJoin()
                            mic.stop()
                            session.finish()
                        }
                        try {
                            Runner(client).streamLive(session, clock, Unit).collect { event ->
                                when (event) {
                                    is LiveEvent.AudioDelta -> audio.send(event.audio)
                                    is LiveEvent.TranscriptDelta -> print(event.delta)
                                    is LiveEvent.DelegationCreated -> println("\nChecking with the backend…")
                                    is LiveEvent.Error -> error("Live error: ${event.error["code"]}")
                                    is LiveEvent.Closed -> println("\nLive session closed.")
                                    else -> Unit
                                }
                            }
                        } finally {
                            shutdown.cancel()
                            capture.cancel()
                            audio.cancel()
                            playback.cancel()
                        }
                    }
                }
            }
        }
    }
}
