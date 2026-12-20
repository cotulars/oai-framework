package dev.oai.client.chatgpt

import dev.oai.client.ResponsesEvent
import dev.oai.client.ResponsesSession
import dev.oai.client.finalResponse
import dev.oai.client.models.CreateResponse
import dev.oai.client.models.Response
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*

/**
 * A single authenticated Responses WebSocket, with one active request at a time.
 * Continuation uses only the last successful response on this socket. Interrupted turns close it.
 */
class ChatGPTResponsesSocket internal constructor(
    private val socket: ResponsesSession,
    private val checkSession: suspend () -> Unit,
) : AutoCloseable {
    private val turn = Mutex()
    private var lastResponseId: String? = null

    suspend fun respond(model: String, input: String, continuePrevious: Boolean = false): Response =
        stream(model, input, continuePrevious).finalResponse()

    suspend fun respond(request: CreateResponse, continuePrevious: Boolean = false): Response =
        stream(request, continuePrevious).finalResponse()

    suspend fun respond(request: JsonObject, continuePrevious: Boolean = false): Response =
        stream(request, continuePrevious).finalResponse()

    fun stream(model: String, input: String, continuePrevious: Boolean = false): Flow<ResponsesEvent> =
        stream(textInput(model, input), continuePrevious)

    fun stream(request: CreateResponse, continuePrevious: Boolean = false): Flow<ResponsesEvent> =
        stream(request.json, continuePrevious)

    fun stream(request: JsonObject, continuePrevious: Boolean = false): Flow<ResponsesEvent> = flow {
        require("stream_id" !in request && "type" !in request) { "Use a separate socket for parallel turns" }
        val fields = planRequest(request) - "stream"
        check(turn.tryLock()) { "Wait for the current ChatGPT response to complete" }
        try {
            val body = if (continuePrevious) {
                val previous = checkNotNull(lastResponseId) { "No previous response on this connection" }
                fields + ("previous_response_id" to JsonPrimitive(previous))
            } else fields
            var completed = false
            try {
                // Another process may have signed out or replaced the account since the handshake.
                checkSession()
                socket.create(JsonObject(body))
                while (!completed) {
                    val next = try {
                        socket.receive()
                    } catch (_: ClosedReceiveChannelException) {
                        throw ChatGPTStreamException("stream_interrupted", null, null)
                    }
                    val event = next.raw.checkedEvent(null)
                    if (event is ResponsesEvent.Completed) {
                        lastResponseId = event.response.string("id")
                        completed = true
                    }
                    emit(event)
                }
            } finally {
                if (!completed) close()
            }
        } finally {
            turn.unlock()
        }
    }

    override fun close() = socket.close()
}
