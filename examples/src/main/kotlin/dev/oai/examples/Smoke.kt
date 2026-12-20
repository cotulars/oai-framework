package dev.oai.examples

import dev.oai.agents.*
import dev.oai.client.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

private const val MODEL = "gpt-4.1-mini"

private suspend fun checkSse(client: OpenAIClient) {
    var text = false
    var completed = false
    client.responses.stream(buildJsonObject {
        put("model", MODEL)
        put("input", "Say OK.")
        put("max_output_tokens", 32)
        put("store", false)
    }).collect {
        when (val event = ResponsesEvent.parse(it.json.jsonObject)) {
            is ResponsesEvent.TextDelta -> text = text || event.delta.isNotBlank()
            is ResponsesEvent.Completed -> {
                completed = true
                println("SSE usage ${event.response["usage"]}")
            }
            else -> Unit
        }
    }
    check(text && completed)
}

private suspend fun checkAgent(client: OpenAIClient) {
    var calls = 0
    val test = agent<Unit>("Status", MODEL) {
        instructions = "Read the current status using lookup and reply with the returned code only."
        settings = buildJsonObject {
            put("max_output_tokens", 64)
            put("store", false)
            put("parallel_tool_calls", false)
        }
        tool("lookup", "Read current status") { _, _ -> calls++; "GREEN42" }
    }
    val result = Runner(client).run(test, "Current status?", Unit, maxTurns = 2)
    println("Agent usage ${result.usage}")
    check(calls == 1 && result is RunResult.Completed && "GREEN42" in result.output)
}

private suspend fun checkTranscription(client: OpenAIClient, pcm: ByteArray, vad: Boolean) {
    require(pcm.size in 4800..480_000 && pcm.size % 2 == 0)
    val frames = flow {
        for (start in pcm.indices step 1920) {
            emit(pcm.copyOfRange(start, minOf(start + 1920, pcm.size)))
            delay(40)
        }
    }
    withTimeout(20_000) {
        val transcriber = StreamingTranscriber(client, timeoutMillis = 10_000)
        val words = if (vad) transcriber.streamVad(frames)
                    else transcriber.stream(frames.map { TranscriptionInput.Audio(it) })
        check(words.toList().joinToString(" ").contains("status", ignoreCase = true))
        println("Transcription OK, server VAD $vad")
    }
}

/** Explicitly billable. No retries, unbounded conversations, or microphone. */
fun main(args: Array<String>) = runBlocking {
    val checks = mapOf<String, suspend (OpenAIClient) -> Unit>(
        "sse" to ::checkSse, "agent" to ::checkAgent, "responses" to ::checkResponsesSocket,
        "realtime" to ::checkRealtime, "live" to ::checkLive,
        "decisions" to ::checkDecisions, "audio-input" to ::checkAudioInput,
        "audio-buffer" to ::checkAudioBuffer,
    )
    if (args.firstOrNull() in setOf("live-agent", "stt", "vad")) {
        require(args.size == 2) { "Provide a synthetic PCM16LE 24 kHz mono file path" }
        val pcm = java.io.File(args[1]).inputStream().use { it.readNBytes(480_001) }
        OpenAIClient(baseUrl = "https://api.openai.com/v1", maxRetries = 0, timeoutMillis = 15_000).use {
            if (args.first() == "live-agent") checkLiveAgent(it, pcm)
            else checkTranscription(it, pcm, args.first() == "vad")
        }
        return@runBlocking
    }
    require(args.all { it in checks })
    var failures = 0
    OpenAIClient(baseUrl = "https://api.openai.com/v1", maxRetries = 0, timeoutMillis = 15_000).use { client ->
        for ((name, test) in checks) {
            if (args.isNotEmpty() && name !in args) continue
            try {
                withTimeout(30_000) { test(client) }
                println("$name OK")
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                failures++
                val reason = when (e) {
                    is ApiException -> "HTTP ${e.status} ${e.code} param=${e.param}"
                    else -> e.javaClass.simpleName
                }
                println("$name failed ($reason)")
                if (e is ApiException.Authentication || e is ApiException.RateLimit) break
            }
        }
    }
    check(failures == 0) { "Smoke tests failed" }
}
