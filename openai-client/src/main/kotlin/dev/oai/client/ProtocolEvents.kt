package dev.oai.client

import dev.oai.client.models.ApiModel
import dev.oai.client.models.BetaResponsesServerEvent
import dev.oai.client.models.RealtimeTranslationServerEvent
import dev.oai.client.models.LiveServerEvent
import dev.oai.client.models.LiveSidebandServerEvent
import dev.oai.client.models.RealtimeServerEvent
import dev.oai.client.models.ResponsesServerEvent
import kotlinx.serialization.json.*
import java.util.Base64

/** Original fields are retained for forward compatibility, including unknown event types. */
sealed interface ProtocolEvent {
    val raw: JsonObject
    val variant: ApiModel?
    val type: String get() = raw.string("type")
    val eventId: String? get() = raw.optionalString("event_id")
}

private fun JsonObject.optionalString(key: String) = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

sealed class LiveEvent(final override val raw: JsonObject) : ProtocolEvent {
    final override val variant get() = LiveServerEvent(raw).variant ?: LiveSidebandServerEvent(raw).variant
    val clientEventId: String? get() = raw.optionalString("client_event_id")

    class Started(raw: JsonObject) : LiveEvent(raw) {
        val session get() = raw.getValue("session").jsonObject
    }
    class AudioDelta(raw: JsonObject) : LiveEvent(raw) {
        val audio: ByteArray get() = Base64.getDecoder().decode(raw.string("delta"))
    }
    class TranscriptDelta(raw: JsonObject) : LiveEvent(raw) {
        val delta get() = raw.string("delta")
        val input get() = type == "session.input_transcript.delta"
        val startMs get() = raw.getValue("start_ms").jsonPrimitive.long
        val endMs get() = raw.getValue("end_ms").jsonPrimitive.long
    }
    class DelegationCreated(raw: JsonObject) : LiveEvent(raw) {
        val delegation get() = raw.getValue("delegation").jsonObject
        val id get() = delegation.string("id")
        val target get() = delegation.string("target")
        val responseId get() = delegation.optionalString("response_id")
        val videoFrameCount get() = delegation["video_frame_count"]?.jsonPrimitive?.intOrNull
    }
    /** Join all chunks for the same delegation and frame before decoding the base64 payload. */
    class DelegationVideoDelta(raw: JsonObject) : LiveEvent(raw) {
        val delegationId get() = raw.string("delegation_id")
        val frameIndex get() = raw.getValue("frame_index").jsonPrimitive.long
        val offsetMs get() = raw.getValue("offset_ms").jsonPrimitive.long
        val mimeType get() = raw.string("mime_type")
        val chunkIndex get() = raw.getValue("chunk_index").jsonPrimitive.int
        val chunkCount get() = raw.getValue("chunk_count").jsonPrimitive.int
        val delta get() = raw.string("delta")

        companion object {
            /** Decode exactly one frame, rejecting incomplete, duplicate or mixed chunks. */
            fun decodeFrame(chunks: Collection<DelegationVideoDelta>): ByteArray {
                val sorted = chunks.sortedBy { it.chunkIndex }
                val frame = requireNotNull(sorted.firstOrNull()) { "No video chunks" }
                require(sorted.size == frame.chunkCount) { "Incomplete video frame" }
                sorted.forEachIndexed { index, part ->
                    require(part.chunkIndex == index && part.chunkCount == frame.chunkCount &&
                        part.delegationId == frame.delegationId && part.frameIndex == frame.frameIndex &&
                        part.mimeType == frame.mimeType && part.offsetMs == frame.offsetMs) {
                        "Duplicate or mismatched video chunks"
                    }
                }
                return Base64.getDecoder().decode(sorted.joinToString("") { it.delta })
            }
        }
    }
    class Response(raw: JsonObject) : LiveEvent(raw) {
        val delegationId get() = raw.optionalString("delegation_id")
        val event get() = ResponsesEvent.parse(raw.getValue("event").jsonObject)
    }
    class Decision(raw: JsonObject) : LiveEvent(raw) {
        val delegationId get() = raw.optionalString("delegation_id")
        val event get() = raw.getValue("event").jsonObject
    }
    class Closed(raw: JsonObject) : LiveEvent(raw) {
        val reason get() = raw.string("reason")
        val usage get() = raw.getValue("usage").jsonObject
    }
    class Error(raw: JsonObject) : LiveEvent(raw) {
        val error get() = raw.getValue("error").jsonObject
    }
    class Other(raw: JsonObject) : LiveEvent(raw)

    companion object {
        fun parse(raw: JsonObject): LiveEvent = when (raw.string("type")) {
            "session.started" -> Started(raw)
            "session.closed" -> Closed(raw)
            "session.output_audio.delta" -> AudioDelta(raw)
            "session.input_transcript.delta", "session.output_transcript.delta" -> TranscriptDelta(raw)
            "session.delegation.created" -> DelegationCreated(raw)
            "session.delegation.video.delta" -> DelegationVideoDelta(raw)
            "response.event" -> Response(raw)
            "decision.event" -> Decision(raw)
            "error" -> Error(raw)
            else -> Other(raw)
        }
    }
}

sealed class RealtimeEvent(final override val raw: JsonObject) : ProtocolEvent {
    final override val variant get() = RealtimeServerEvent(raw).variant
    val itemId: String? get() = raw.optionalString("item_id")

    class AudioDelta(raw: JsonObject) : RealtimeEvent(raw) {
        val audio: ByteArray get() = Base64.getDecoder().decode(raw.string("delta"))
    }
    class TranscriptDelta(raw: JsonObject) : RealtimeEvent(raw) {
        val delta get() = raw.string("delta")
    }
    class SpeechStarted(raw: JsonObject) : RealtimeEvent(raw) {
        val audioStartMs get() = raw.getValue("audio_start_ms").jsonPrimitive.long
    }
    class FunctionCall(raw: JsonObject) : RealtimeEvent(raw) {
        val callId get() = raw.string("call_id")
        val arguments get() = raw.string("arguments")
    }
    class ResponseDone(raw: JsonObject) : RealtimeEvent(raw) {
        val response get() = raw.getValue("response").jsonObject
    }
    class Error(raw: JsonObject) : RealtimeEvent(raw) {
        val error get() = raw.getValue("error").jsonObject
    }
    class Other(raw: JsonObject) : RealtimeEvent(raw)

    companion object {
        fun parse(raw: JsonObject): RealtimeEvent = when (raw.string("type")) {
            "response.output_audio.delta", "response.audio.delta" -> AudioDelta(raw)
            "conversation.item.input_audio_transcription.delta",
            "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> TranscriptDelta(raw)
            "input_audio_buffer.speech_started" -> SpeechStarted(raw)
            "response.function_call_arguments.done" -> FunctionCall(raw)
            "response.done" -> ResponseDone(raw)
            "error" -> Error(raw)
            else -> Other(raw)
        }
    }
}

sealed class ResponsesEvent(final override val raw: JsonObject) : ProtocolEvent {
    final override val variant get() = ResponsesServerEvent(raw).variant ?: BetaResponsesServerEvent(raw).variant
    val streamId: String? get() = raw.optionalString("stream_id")

    class TextDelta(raw: JsonObject) : ResponsesEvent(raw) {
        val delta get() = raw.string("delta")
    }
    class Completed(raw: JsonObject) : ResponsesEvent(raw) {
        val response get() = raw.getValue("response").jsonObject
    }
    class Incomplete(raw: JsonObject) : ResponsesEvent(raw) {
        val response get() = raw.getValue("response").jsonObject
    }
    class Failed(raw: JsonObject) : ResponsesEvent(raw) {
        val response get() = raw.getValue("response").jsonObject
    }
    class OutputItemDone(raw: JsonObject) : ResponsesEvent(raw) {
        val item get() = raw.getValue("item").jsonObject
    }
    class Error(raw: JsonObject) : ResponsesEvent(raw) {
        val error get() = raw["error"] as? JsonObject ?: raw
    }
    class Other(raw: JsonObject) : ResponsesEvent(raw)

    companion object {
        fun parse(raw: JsonObject): ResponsesEvent = when (raw.string("type")) {
            "response.output_text.delta" -> TextDelta(raw)
            "response.output_item.done" -> OutputItemDone(raw)
            "response.completed" -> Completed(raw)
            "response.failed" -> Failed(raw)
            "response.incomplete" -> Incomplete(raw)
            "error" -> Error(raw)
            else -> Other(raw)
        }
    }
}

class TranslationEvent(override val raw: JsonObject) : ProtocolEvent {
    override val variant get() = RealtimeTranslationServerEvent(raw).variant
    val audio: ByteArray? get() = if (type == "session.output_audio.delta") {
        Base64.getDecoder().decode(raw.string("delta"))
    } else null
    val transcript: String? get() = when (type) {
        "session.input_transcript.delta", "session.output_transcript.delta" -> raw.string("delta")
        else -> null
    }
}
