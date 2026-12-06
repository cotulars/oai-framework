package dev.oai.agents

import dev.oai.client.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

sealed interface TranscriptionInput {
    /** A raw mono PCM16LE frame at 24 kHz. */
    class Audio(val bytes: ByteArray) : TranscriptionInput
    /** Finish one utterance. End of input also commits any remaining audio. */
    data object Commit : TranscriptionInput
}

/** Controls server-side detection of speech in a continuous PCM stream. */
data class ServerVad(
    val threshold: Double = 0.5,
    val prefixPaddingMillis: Int = 300,
    val silenceDurationMillis: Int = 500,
) {
    init {
        require(threshold in 0.0..1.0)
        require(prefixPaddingMillis >= 0 && silenceDurationMillis in 1..10_000)
    }

    internal fun json() = buildJsonObject {
        put("type", "server_vad")
        put("threshold", threshold)
        put("prefix_padding_ms", prefixPaddingMillis)
        put("silence_duration_ms", silenceDurationMillis)
    }
}

/**
 * Feed [stream] or [streamVad] into [VoicePipeline.streamTranscripts].
 * Each collection starts a new billable session with the specified or mode-default model.
 */
class StreamingTranscriber(
    private val client: OpenAIClient,
    private val model: String? = null,
    private val timeoutMillis: Long = 30_000,
) {
    init {
        require(timeoutMillis > 0)
    }

    /** Manual utterances. Defaults to gpt-live-transcribe. Emits final transcripts in commit order. */
    fun stream(input: Flow<TranscriptionInput>): Flow<String> =
        transcribe(input, model ?: "gpt-live-transcribe", null)

    /**
     * Raw mono PCM16LE at 24 kHz, including silence. Defaults to gpt-4o-mini-transcribe.
     * EOF sends trailing silence and drains detected turns. Cancellation closes immediately.
     */
    fun streamVad(input: Flow<ByteArray>, vad: ServerVad = ServerVad()): Flow<String> {
        val selected = model ?: "gpt-4o-mini-transcribe"
        require(selected != "gpt-live-transcribe" && selected != "gpt-realtime-whisper") {
            "$selected requires manual turn boundaries"
        }
        return transcribe(input.map { TranscriptionInput.Audio(it) }, selected, vad)
    }

    private fun transcribe(
        input: Flow<TranscriptionInput>, selected: String, vad: ServerVad?,
    ): Flow<String> = channelFlow {
        client.realtime.connectTranscription().use { session ->
            val ready = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Unit>()
            val completed = MutableStateFlow(0)
            val receiver = launch {
                val order = ArrayDeque<String>()
                val results = mutableMapOf<String, String>()
                val seen = VoiceIds()
                val speaking = mutableSetOf<String>()
                var vadStopped = false
                session.events.collect { event ->
                    when (event.type) {
                        "session.updated" -> {
                            if (!ready.complete(Unit)) vadStopped = true
                        }
                        "input_audio_buffer.speech_started" -> {
                            check(speaking.size < 16)
                            speaking.add(event.raw.requireStr("item_id"))
                        }
                        "input_audio_buffer.committed" -> {
                            val id = event.raw.requireStr("item_id")
                            check(seen.add(id) && order.size < 16) { "Unexpected transcription commit" }
                            speaking.remove(id)
                            order.addLast(id)
                        }
                        "conversation.item.input_audio_transcription.completed" -> {
                            val id = event.raw.requireStr("item_id")
                            check(id in order && id !in results) { "Unmatched transcript" }
                            results[id] = event.raw.requireStr("transcript")
                            while (order.isNotEmpty() && order.first() in results) {
                                send(results.remove(order.removeFirst())!!)
                                completed.value++
                            }
                        }
                        "error", "conversation.item.input_audio_transcription.failed" ->
                            error("Transcription failed: ${event.raw["error"]?.jsonObject?.str("code")}")
                    }
                    if (vadStopped && speaking.isEmpty() && order.isEmpty()) drained.complete(Unit)
                }
                error("Transcription connection closed before end of input")
            }
            try {
                session.update(buildJsonObject {
                    put("type", "transcription")
                    putJsonObject("audio") {
                        putJsonObject("input") {
                            putJsonObject("format") { put("type", "audio/pcm"); put("rate", 24_000) }
                            putJsonObject("transcription") { put("model", selected) }
                            put("turn_detection", vad?.json() ?: JsonNull)
                        }
                    }
                })
                withTimeout(timeoutMillis) { ready.await() }
                var commits = 0
                var pending = false
                suspend fun commit() {
                    if (!pending) return
                    withTimeout(timeoutMillis) { completed.first { commits - it < 16 } }
                    session.commitAudio()
                    commits++
                    pending = false
                }
                input.collect { frame ->
                    when (frame) {
                        is TranscriptionInput.Audio -> {
                            require(frame.bytes.isNotEmpty() && frame.bytes.size % 2 == 0)
                            session.appendAudio(frame.bytes)
                            pending = true
                        }
                        TranscriptionInput.Commit -> commit()
                    }
                }
                if (vad == null) {
                    commit()
                    withTimeout(timeoutMillis) { completed.first { it == commits } }
                } else if (pending) {
                    // Give the detector enough silence to end the final turn. A manual
                    // commit here races automatic commits and can submit an empty buffer.
                    val silence = ByteArray(4_800)
                    repeat((vad.silenceDurationMillis + 99) / 100 + 1) {
                        session.appendAudio(silence)
                        delay(100)
                    }
                    session.update(buildJsonObject {
                        put("type", "transcription")
                        putJsonObject("audio") {
                            putJsonObject("input") { put("turn_detection", JsonNull) }
                        }
                    })
                    withTimeout(timeoutMillis) { drained.await() }
                }
            } finally {
                receiver.cancelAndJoin()
            }
        }
    }.buffer(16)
}
