package dev.oai.agents

import dev.oai.client.FilePart
import dev.oai.client.OpenAIClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*

/** A complete recording in a format accepted by the transcription endpoint. */
class AudioInput(val bytes: ByteArray, val filename: String = "input.wav", val mediaType: String = "audio/wav")

fun interface Transcriber {
    suspend fun transcribe(audio: AudioInput): String
}

fun interface SpeechSynthesizer {
    fun speak(text: String): Flow<ByteArray>
}

class OpenAITranscriber(
    private val client: OpenAIClient,
    private val model: String = "gpt-4o-mini-transcribe",
    private val language: String? = null,
) : Transcriber {
    override suspend fun transcribe(audio: AudioInput): String {
        val form = buildJsonObject {
            put("model", model)
            language?.let { put("language", it) }
        }
        val file = FilePart("file", audio.filename, audio.bytes, audio.mediaType)
        return client.request("POST", "/audio/transcriptions", form, files = listOf(file))
            .json().jsonObject.getValue("text").jsonPrimitive.content
    }
}

class OpenAISpeechSynthesizer(
    private val client: OpenAIClient,
    private val model: String = "gpt-4o-mini-tts",
    private val voice: String = "marin",
    private val format: String = "pcm",
    private val instructions: String? = null,
) : SpeechSynthesizer {
    override fun speak(text: String): Flow<ByteArray> = client.bytes("POST", "/audio/speech", buildJsonObject {
        put("model", model)
        put("voice", voice)
        put("input", text)
        put("response_format", format)
        instructions?.let { put("instructions", it) }
    })
}

sealed interface VoiceEvent {
    data class Transcribed(val text: String) : VoiceEvent
    data class Reply(val text: String) : VoiceEvent
    class Audio(val bytes: ByteArray) : VoiceEvent
    data object TurnFinished : VoiceEvent
}

/**
 * Serial speech-to-text → agent → text-to-speech workflow. Only completed, guardrail-checked
 * replies are spoken. Every collection starts a new run, including any tool side effects.
 */
class VoicePipeline(
    private val runner: Runner,
    private val transcriber: Transcriber,
    private val synthesizer: SpeechSynthesizer,
) {
    constructor(client: OpenAIClient) : this(Runner(client), OpenAITranscriber(client), OpenAISpeechSynthesizer(client))

    fun <C> stream(
        agent: Agent<C, String>,
        input: AudioInput,
        context: C,
        session: Session? = null,
        approve: VoiceApproval = { false },
    ): Flow<VoiceEvent> = stream(agent, flowOf(input), context, session, approve)

    fun <C> stream(
        agent: Agent<C, String>,
        input: Flow<AudioInput>,
        context: C,
        session: Session? = null,
        approve: VoiceApproval = { false },
    ): Flow<VoiceEvent> = streamTranscripts(agent, input.map { transcriber.transcribe(it) }, context, session, approve)

    /** Accept completed utterances, for example from a live transcription session. */
    fun <C> streamTranscripts(
        agent: Agent<C, String>,
        transcripts: Flow<String>,
        context: C,
        session: Session? = null,
        approve: VoiceApproval = { false },
    ): Flow<VoiceEvent> = flow {
        val conversation = VoiceConversation(runner, agent, context, session ?: InMemorySession(), approve)
        transcripts.collect { text ->
            emit(VoiceEvent.Transcribed(text))
            if (text.isNotBlank()) {
                val reply = conversation.reply(text)
                emit(VoiceEvent.Reply(reply))
                if (reply.isNotBlank()) synthesizer.speak(reply).collect { emit(VoiceEvent.Audio(it)) }
            }
            emit(VoiceEvent.TurnFinished)
        }
    }
}
