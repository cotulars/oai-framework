package dev.oai.client

import dev.oai.client.models.ApiModel
import dev.oai.client.models.ContentPartBufferAudio
import dev.oai.client.models.ContentPartBufferReference
import dev.oai.client.models.InputAudioFormat
import dev.oai.client.models.InputTextContentParam
import dev.oai.client.models.ResponseContentPartBufferAppendEvent
import dev.oai.client.models.ResponseContentPartBufferCreateEvent
import dev.oai.client.models.ResponseContentPartBufferDeleteEvent
import dev.oai.client.models.ResponsesClientEventResponseCreate
import dev.oai.client.models.ResponsesUserInputContent
import dev.oai.client.models.ResponsesWebSocketInput
import dev.oai.client.models.ResponsesWebSocketInputItem
import dev.oai.client.models.ResponsesWebSocketUserMessage
import dev.oai.client.models.ResponsesWebSocketUserMessageContent
import dev.oai.client.models.ResponsesWebSocketUserMessageContentOption2Item
import dev.oai.client.models.LiveSessionCreateParams
import dev.oai.client.models.LiveForkSessionConfigParam
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*

private fun eventId() = UUID.randomUUID().toString()
private fun ByteArray.encoded() = Base64.getEncoder().encodeToString(this)

private fun command(type: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("type", type)
    fields()
}

/**
 * Own with use {}. Collect events exactly once for the lifetime of the socket, or call receive()
 * repeatedly. Collecting with first() or take() closes the socket when collection stops.
 * send() enqueues one frame. It does not acknowledge delivery or retry after a disconnect.
 */
abstract class SocketSession<E : ProtocolEvent> internal constructor(
    internal val transport: SocketTransport,
    private val parse: (JsonObject) -> E,
) : AutoCloseable {
    val events: Flow<E> = transport.events.map { parse(it) }
    suspend fun receive(): E = parse(transport.receive())
    suspend fun send(event: JsonObject) = transport.send(event)
    suspend fun send(event: ApiModel) = send(event.json)
    final override fun close() = transport.close()
}

class LiveSession internal constructor(transport: SocketTransport) :
    SocketSession<LiveEvent>(transport, LiveEvent::parse) {

    suspend fun appendAudio(audio: ByteArray) = send(command("session.input_audio.append") {
        put("audio", audio.encoded())
    })
    suspend fun mute(muted: Boolean = true) =
        send(command(if (muted) "session.input_audio.mute" else "session.input_audio.unmute"))
    suspend fun update(session: JsonObject) = send(command("session.update") { put("session", session) })

    suspend fun appendCommentary(content: String, delegationId: String? = null, eventId: String = eventId()) =
        append("commentary", content, delegationId, eventId)
    suspend fun appendThinking(content: String, delegationId: String? = null, eventId: String = eventId()) =
        append("thinking", content, delegationId, eventId)
    suspend fun appendInstructions(content: String, delegationId: String? = null, eventId: String = eventId()) =
        append("instructions", content, delegationId, eventId)

    private suspend fun append(kind: String, content: String, delegationId: String?, eventId: String) =
        send(command("session.$kind.append") {
            put("event_id", eventId)
            put("delegation_id", delegationId)
            put("content", content)
        })

    suspend fun playFixture(audio: ByteArray) = send(command("session.output_audio.fixture.play") {
        put("audio", audio.encoded())
    })
    suspend fun createDecision(eventId: String = eventId()) =
        send(command("decision.create") { put("event_id", eventId) })
    suspend fun createDecisionItem(item: JsonObject) = send(command("decision.item.create") { put("item", item) })
    suspend fun deleteDecisionItem(itemId: String) = send(command("decision.item.delete") { put("item_id", itemId) })
    suspend fun createResponseItem(item: JsonObject) = send(command("response.item.create") { put("item", item) })
    suspend fun createResponse() = send(command("response.create"))

    /** Request session.close and wait for final usage. close() alone only disconnects the transport. */
    suspend fun finish(timeoutMillis: Long = 15_000): LiveEvent.Closed =
        LiveEvent.Closed(transport.finish(command("session.close"), timeoutMillis))
}

class RealtimeSession internal constructor(transport: SocketTransport) :
    SocketSession<RealtimeEvent>(transport, RealtimeEvent::parse) {

    suspend fun appendAudio(audio: ByteArray) =
        send(command("input_audio_buffer.append") { put("audio", audio.encoded()) })
    suspend fun commitAudio() = send(command("input_audio_buffer.commit"))
    suspend fun clearAudio() = send(command("input_audio_buffer.clear"))
    suspend fun clearOutputAudio() = send(command("output_audio_buffer.clear"))
    suspend fun update(session: JsonObject) = send(command("session.update") { put("session", session) })
    suspend fun createResponse(response: JsonObject? = null) =
        send(command("response.create") { response?.let { put("response", it) } })
    suspend fun cancelResponse(responseId: String? = null) =
        send(command("response.cancel") { responseId?.let { put("response_id", it) } })
    suspend fun createItem(item: JsonObject, previousItemId: String? = null) =
        send(command("conversation.item.create") {
            put("item", item)
            previousItemId?.let { put("previous_item_id", it) }
        })
    suspend fun deleteItem(itemId: String) =
        send(command("conversation.item.delete") { put("item_id", itemId) })
    suspend fun retrieveItem(itemId: String) =
        send(command("conversation.item.retrieve") { put("item_id", itemId) })
    suspend fun truncateItem(itemId: String, audioEndMs: Int, contentIndex: Int = 0) =
        send(command("conversation.item.truncate") {
            put("item_id", itemId)
            put("content_index", contentIndex)
            put("audio_end_ms", audioEndMs)
        })

    /**
     * Enqueue feedback and a replacement response if this primary socket's latest response
     * has ended and no newer turn is known. True indicates local enqueue, not server acceptance.
     */
    suspend fun correctIfCurrent(responseId: String, feedback: String): Boolean =
        transport.correctIfCurrent(responseId, command("conversation.item.create") {
            putJsonObject("item") {
                put("type", "message")
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject { put("type", "input_text"); put("text", feedback) }
                }
            }
        }, command("response.create"))
}

/** Build the user input for one response consuming a buffer on the same socket and lane. */
fun bufferedAudioInput(bufferId: String, text: String): ResponsesWebSocketInput {
    require(bufferId.length in 1..32)
    val content = ResponsesWebSocketUserMessageContent(listOf(
        ResponsesWebSocketUserMessageContentOption2Item(ResponsesUserInputContent(InputTextContentParam(text = text))),
        ResponsesWebSocketUserMessageContentOption2Item(ContentPartBufferReference(bufferId = bufferId)),
    ))
    val message = ResponsesWebSocketUserMessage(content = content)
    return ResponsesWebSocketInput.fromListOfResponsesWebSocketInputItem(listOf(ResponsesWebSocketInputItem(message)))
}

class ResponsesSession internal constructor(transport: SocketTransport) :
    SocketSession<ResponsesEvent>(transport, ResponsesEvent::parse) {

    /** Wait for content_part_buffer.created on the same lane before appending audio. */
    suspend fun createAudioBuffer(bufferId: String, format: InputAudioFormat, streamId: String? = null) {
        checkBuffer(bufferId, streamId)
        send(ResponseContentPartBufferCreateEvent(
            bufferId = bufferId, content = ContentPartBufferAudio(format = format), streamId = streamId,
        ))
    }

    /** One independent base64 chunk. Wait for content_part_buffer.appended before the next write. */
    suspend fun appendAudioBuffer(bufferId: String, data: ByteArray, streamId: String? = null) {
        checkBuffer(bufferId, streamId)
        require(data.size in 1..256 * 1024) { "Audio chunks must contain 1 to 262144 bytes" }
        send(ResponseContentPartBufferAppendEvent(bufferId = bufferId, data = data.encoded(), streamId = streamId))
    }

    suspend fun deleteAudioBuffer(bufferId: String, streamId: String? = null) {
        checkBuffer(bufferId, streamId)
        send(ResponseContentPartBufferDeleteEvent(bufferId = bufferId, streamId = streamId))
    }

    private fun checkBuffer(bufferId: String, streamId: String?) {
        require(bufferId.length in 1..32)
        require(streamId == null || streamId.matches(Regex("[A-Za-z0-9_.-]{1,256}")))
    }

    suspend fun create(request: ResponsesClientEventResponseCreate) = create(request.json)

    suspend fun create(request: JsonObject) {
        require("stream" !in request && "background" !in request) {
            "WebSocket response.create does not use stream or background"
        }
        send(JsonObject(request + ("type" to JsonPrimitive("response.create"))))
    }

    suspend fun create(model: String, input: String, previousResponseId: String? = null) =
        create(buildJsonObject {
            put("model", model)
            put("input", input)
            previousResponseId?.let { put("previous_response_id", it) }
        })

    suspend fun steer(input: JsonElement, previousResponseId: String) =
        send(command("response.steer") {
            put("input", input)
            put("previous_response_id", previousResponseId)
        })
}

private fun start(session: JsonObject) = command("session.start") {
    put("event_id", eventId())
    put("session", session)
}

suspend fun LiveResource.connect(
    session: LiveSessionCreateParams,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): LiveSession = connect(session.json, headers, options)

/** Returns after session.started. The startup event is also available to the application. */
suspend fun LiveResource.connect(
    session: JsonObject,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): LiveSession = LiveSession(client.connectSocket(
    listOf("live", "sessions"), headers, options, ready = "session.started", initial = start(session),
))

/** Secondary connection to an existing session. close() detaches, finish() ends the session. */
suspend fun LiveResource.attach(
    sessionId: String,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): LiveSession = LiveSession(client.connectSocket(
    listOf("live", "sessions", sessionId, "attach"), headers, options,
))

suspend fun LiveResource.fork(
    sessionId: String,
    session: LiveForkSessionConfigParam,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): LiveSession = fork(sessionId, session.json, headers, options)

suspend fun LiveResource.fork(
    sessionId: String,
    session: JsonObject,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): LiveSession = LiveSession(client.connectSocket(
    listOf("live", "sessions", sessionId, "fork"), headers, options,
    ready = "session.started", initial = start(session),
))

suspend fun RealtimeResource.connect(
    model: String,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): RealtimeSession = RealtimeSession(client.connectSocket(
    listOf("realtime"), headers, options, mapOf("model" to model), "session.created",
))

suspend fun RealtimeResource.attach(
    callId: String,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): RealtimeSession = RealtimeSession(client.connectSocket(
    listOf("realtime"), headers, options, mapOf("call_id" to callId),
))

suspend fun RealtimeResource.connectTranscription(
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): RealtimeSession = RealtimeSession(client.connectSocket(
    listOf("realtime"), headers, options, mapOf("intent" to "transcription"),
))

suspend fun ResponsesResource.connect(
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): ResponsesSession = ResponsesSession(client.connectSocket(listOf("responses"), headers, options))

class TranslationSession internal constructor(transport: SocketTransport) :
    SocketSession<TranslationEvent>(transport, ::TranslationEvent) {

    suspend fun appendAudio(audio: ByteArray) =
        send(command("session.input_audio_buffer.append") { put("audio", audio.encoded()) })
    suspend fun update(session: JsonObject) = send(command("session.update") { put("session", session) })
    suspend fun finish(timeoutMillis: Long = 15_000): TranslationEvent =
        TranslationEvent(transport.finish(command("session.close"), timeoutMillis))
}

suspend fun RealtimeTranslationsResource.connect(
    model: String,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): TranslationSession = TranslationSession(client.connectSocket(
    listOf("realtime", "translations"), headers, options, mapOf("model" to model), "session.created",
))

suspend fun BetaRealtimeResource.connect(
    model: String,
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): RealtimeSession = client.realtime.connect(model, mapOf("OpenAI-Beta" to "realtime=v1") + headers, options)

suspend fun BetaResponsesResource.connect(
    headers: Map<String, String> = emptyMap(),
    options: SocketOptions = SocketOptions(),
): ResponsesSession = client.responses.connect(headers, options)
