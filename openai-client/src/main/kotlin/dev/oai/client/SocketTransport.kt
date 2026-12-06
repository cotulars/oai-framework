package dev.oai.client

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

data class SocketOptions(
    val connectTimeoutMillis: Long = 30_000,
    val receiveCapacity: Int = 128,
    val sendQueueBytes: Long = 16L * 1024 * 1024,
    val query: Map<String, String> = emptyMap(),
) {
    init {
        require(connectTimeoutMillis > 0)
        require(receiveCapacity in 1 until Channel.UNLIMITED)
        require(sendQueueBytes in 1..(16L * 1024 * 1024))
    }
}

class SocketException internal constructor(
    message: String,
    val closeCode: Int? = null,
    val statusCode: Int? = null,
    val requestId: String? = null,
    val event: JsonObject? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

internal class SocketRegistry {
    private val active = mutableSetOf<SocketTransport>()
    private var closed = false

    @Synchronized fun add(socket: SocketTransport) {
        check(!closed) { "Client closed" }
        active.add(socket)
    }

    @Synchronized fun remove(socket: SocketTransport) {
        active.remove(socket)
    }

    fun close() {
        val remaining = synchronized(this) {
            closed = true
            active.toList()
        }
        remaining.forEach { it.close() }
    }
}

/** Listener callbacks run in frame order on OkHttp's reader. Never block that reader on collectors. */
internal class SocketTransport(
    private val registry: SocketRegistry,
    private val options: SocketOptions,
    private val readyType: String?,
    private val needsFinalization: Boolean,
) : WebSocketListener(), AutoCloseable {
    private val opened = CompletableDeferred<Unit>()
    private val ready = CompletableDeferred<Unit>()
    private val finalized = CompletableDeferred<JsonObject>()
    private val incoming = Channel<JsonObject>(options.receiveCapacity)
    private val collecting = AtomicBoolean()
    private val stopped = AtomicBoolean()
    private val finishing = AtomicBoolean()
    @Volatile private var socket: WebSocket? = null
    private var latestResponse: String? = null
    private var latestDone = false

    // A single collector owns the connection. Exiting the collection releases it.
    val events: Flow<JsonObject> = flow {
        check(collecting.compareAndSet(false, true)) { "A session supports only one event collector" }
        try {
            for (event in incoming) emit(event)
        } finally {
            close()
        }
    }

    suspend fun receive(): JsonObject {
        check(collecting.compareAndSet(false, true)) { "Another receiver owns this session" }
        try {
            return incoming.receive()
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } finally {
            collecting.set(false)
        }
    }

    suspend fun connect(client: OpenAIClient, request: Request, initial: JsonObject?) {
        registry.add(this)
        try {
            withTimeout(options.connectTimeoutMillis) {
                val ws = client.socketHttp.newWebSocket(request, this@SocketTransport)
                socket = ws
                if (stopped.get()) ws.cancel()
                opened.await()
                if (initial != null) send(initial)
                if (readyType != null) ready.await()
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        opened.complete(Unit)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        onMessage(webSocket, bytes.utf8())
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (stopped.get()) return
        try {
            val raw = Json.parseToJsonElement(text).jsonObject
            val type = raw.getValue("type").jsonPrimitive.content
            if (readyType != null && !ready.isCompleted && type == "error") {
                stop(SocketException("Session setup rejected", event = raw))
                return
            }
            if (needsFinalization && type == "session.closed") {
                webSocket.close(1000, null)
                stop(cancel = false, finalEvent = raw)
                return
            }
            trackRealtime(type, raw)
            if (incoming.trySend(raw).isFailure) {
                stop(SocketException("WebSocket receive buffer full"))
                return
            }
            if (type == readyType) ready.complete(Unit)
        } catch (error: Exception) {
            stop(SocketException("Invalid WebSocket event", cause = error))
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        val error = when {
            needsFinalization && !finalized.isCompleted ->
                SocketException("Connection closed before session.closed", closeCode = code)
            code != 1000 -> SocketException("WebSocket closed with code $code", closeCode = code)
            else -> null
        }
        stop(error, cancel = false)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        stop(SocketException(
            "WebSocket connection failed", statusCode = response?.code,
            requestId = response?.header("x-request-id"), cause = t,
        ))
    }

    suspend fun send(event: JsonObject) {
        currentCoroutineContext().ensureActive()
        enqueue(event)
    }

    // Track at receipt, before a slow guardrail or event consumer sees the frame.
    @Synchronized private fun trackRealtime(type: String, raw: JsonObject) {
        if (readyType != "session.created") return
        when (type) {
            "response.created" -> {
                latestResponse = raw["response"]?.jsonObject?.get("id")?.jsonPrimitive?.content
                latestDone = false
            }
            "response.done" -> {
                if (latestResponse == raw["response"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
                    latestDone = true
            }
            "input_audio_buffer.speech_started", "input_audio_buffer.committed" -> latestResponse = null
        }
    }

    suspend fun correctIfCurrent(responseId: String, feedback: JsonObject, resume: JsonObject): Boolean {
        currentCoroutineContext().ensureActive()
        return synchronized(this) {
            if (responseId != latestResponse || !latestDone) false else {
                enqueue(feedback)
                enqueue(resume)
                true
            }
        }
    }

    @Synchronized private fun enqueue(event: JsonObject) {
        val ws = checkNotNull(socket)
        if (stopped.get() || finishing.get()) throw SocketException("Connection closed or closing")
        val text = event.toString()
        if (ws.queueSize() + text.toByteArray().size > options.sendQueueBytes) {
            throw SocketException("WebSocket send queue full")
        }
        if (!ws.send(text)) throw SocketException("WebSocket rejected the message")
        when (event["type"]?.jsonPrimitive?.content) {
            "response.create", "conversation.item.create", "input_audio_buffer.commit", "session.update" ->
                latestResponse = null
        }
        if (needsFinalization && event["type"]?.jsonPrimitive?.content == "session.close") finishing.set(true)
    }

    suspend fun finish(event: JsonObject, timeoutMillis: Long): JsonObject {
        require(timeoutMillis > 0)
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (!finishing.get() && !finalized.isCompleted && !stopped.get()) enqueue(event)
        }
        return try {
            withTimeout(timeoutMillis) { finalized.await() }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    override fun close() = stop()

    private fun stop(error: Throwable? = null, cancel: Boolean = true, finalEvent: JsonObject? = null) {
        if (!stopped.compareAndSet(false, true)) return
        registry.remove(this)
        if (cancel) socket?.cancel()
        val closed = error ?: SocketException("Connection closed")
        opened.completeExceptionally(closed)
        ready.completeExceptionally(closed)
        if (finalEvent != null) {
            // Claim the terminal state before waking collectors that may themselves call close().
            finalized.complete(finalEvent)
            if (incoming.trySend(finalEvent).isFailure) {
                incoming.close(SocketException("WebSocket receive buffer full", event = finalEvent))
                return
            }
        } else {
            finalized.completeExceptionally(closed)
        }
        incoming.close(error)
    }
}

internal suspend fun OpenAIClient.connectSocket(
    path: List<String>,
    headers: Map<String, String>,
    options: SocketOptions,
    query: Map<String, String> = emptyMap(),
    ready: String? = null,
    initial: JsonObject? = null,
): SocketTransport {
    val url = baseUrl.toHttpUrl().newBuilder().apply {
        path.forEach {
            require(it.isNotBlank() && it != "." && it != "..")
            addPathSegment(it)
        }
        (options.query + query).forEach { (k, v) -> addQueryParameter(k, v) }
    }.build()
    val request = Request.Builder().url(url).apply {
        (this@connectSocket.headers + headers).forEach { (k, v) -> header(k, v) }
    }.build()
    return SocketTransport(sockets, options, ready, path.first() == "live" || path.last() == "translations").also {
        it.connect(this, request, initial)
    }
}
