package dev.oai.agents

import dev.oai.client.OpenAIClient
import dev.oai.client.RequestOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private fun randomId(): String = UUID.randomUUID().toString().replace("-", "")

sealed interface TraceItem {
    val id: String
    fun toJson(): JsonObject
}

data class TraceScope(
    override val id: String,
    val name: String,
    val groupId: String?,
    val metadata: JsonObject?
) : TraceItem {
    override fun toJson() = buildJsonObject {
        put("object", "trace")
        put("id", id)
        put("workflow_name", name)
        put("group_id", groupId)
        put("metadata", metadata ?: JsonNull)
    }
}

/** Attributes explicitly supplied by the application are exported verbatim. */
class SpanData(val type: String, val attributes: JsonObject = JsonObject(emptyMap())) {
    companion object {
        fun agent(name: String) = SpanData("agent", buildJsonObject {
            put("name", name)
            put("handoffs", JsonNull)
            put("tools", JsonNull)
            put("output_type", JsonNull)
        })
        fun function(name: String) = SpanData("function", buildJsonObject {
            put("name", name)
            put("input", JsonNull)
            put("output", JsonNull)
            put("mcp_data", JsonNull)
        })
        fun generation(model: String?) = SpanData("generation", buildJsonObject {
            put("model", model)
            put("input", JsonNull)
            put("output", JsonNull)
            put("model_config", JsonNull)
            put("usage", JsonNull)
        })
        fun response(id: String?) = SpanData("response", buildJsonObject {
            put("response_id", id)
            put("usage", JsonNull)
        })
        fun handoff(from: String, to: String) = SpanData("handoff", buildJsonObject {
            put("from_agent", from)
            put("to_agent", to)
        })
        fun guardrail(name: String) = SpanData("guardrail", buildJsonObject {
            put("name", name)
            put("triggered", false)
        })
        fun custom(name: String, data: JsonObject = JsonObject(emptyMap())) = SpanData("custom", buildJsonObject {
            put("name", name)
            put("data", data)
        })
        fun task(name: String) = custom("task", buildJsonObject {
            put("sdk_span_type", "task")
            put("name", name)
        })
        fun turn(turn: Int, agent: String) = custom("turn", buildJsonObject {
            put("sdk_span_type", "turn")
            put("turn", turn)
            put("agent_name", agent)
        })
        fun mcpTools(server: String) = SpanData("mcp_tools", buildJsonObject {
            put("server", server)
            put("result", JsonNull)
        })
        fun speechGroup() = SpanData("speech_group", buildJsonObject { put("input", JsonNull) })
        fun transcription(model: String, format: String) = SpanData("transcription", buildJsonObject {
            put("model", model)
            put("model_config", JsonNull)
            putJsonObject("input") { put("format", format); put("data", "") }
            put("output", JsonNull)
        })
        fun speech(model: String, format: String) = SpanData("speech", buildJsonObject {
            put("model", model)
            put("model_config", JsonNull)
            put("input", JsonNull)
            putJsonObject("output") { put("format", format); put("data", "") }
            put("first_content_at", JsonNull)
        })
    }
}

data class TraceSpan(
    override val id: String,
    val traceId: String,
    val parentId: String?,
    val startedAt: Instant,
    val endedAt: Instant?,
    val data: JsonObject,
    val error: JsonObject?,
    val metadata: JsonObject? = null
) : TraceItem {
    override fun toJson() = buildJsonObject {
        put("object", "trace.span")
        put("id", id)
        put("trace_id", traceId)
        put("parent_id", parentId)
        put("started_at", startedAt.toString())
        put("ended_at", endedAt?.toString())
        put("span_data", data)
        put("error", error ?: JsonNull)
        metadata?.let { put("metadata", it) }
    }
}

class SpanScope internal constructor(
    val id: String,
    val traceId: String,
    val parentId: String?,
    private val data: SpanData,
    val includeSensitiveData: Boolean = false,
    private val metadata: JsonObject? = null
) {
    private val start = Instant.now()
    private val attributes = data.attributes.toMutableMap()
    private var failure: JsonObject? = null

    @Synchronized
    fun set(key: String, value: JsonElement) {
        attributes[key] = value
    }

    fun setSensitive(key: String, value: JsonElement) {
        if (includeSensitiveData) set(key, value)
    }

    @Synchronized
    fun error(message: String, details: JsonObject? = null) {
        failure = buildJsonObject {
            put("message", message)
            put("data", details ?: JsonNull)
        }
    }

    @Synchronized
    internal fun snapshot(end: Instant? = null): TraceSpan = TraceSpan(
        id, traceId, parentId, start, end,
        JsonObject(attributes + ("type" to JsonPrimitive(data.type))), failure, metadata
    )
}

/** Callbacks run synchronously and may run on different threads. Use flush for blocking I/O. */
interface TraceProcessor {
    fun onTraceStart(trace: TraceScope) {}
    fun onSpanStart(span: TraceSpan) {}
    fun onSpanEnd(span: TraceSpan) {}
    fun onTraceEnd(trace: TraceScope) {}
    suspend fun flush() {}
}

private class TraceContext(
    val provider: Tracing,
    val trace: TraceScope,
    val span: SpanScope?
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TraceContext>
}

/** Reusable application defaults for associating traces with an existing OpenAI agent harness. */
data class OpenAIAgentRegistration(val harnessId: String? = null) {
    fun resolve(overrideId: String? = null): String? =
        resolve(overrideId, System.getenv("OPENAI_AGENT_HARNESS_ID"))

    internal fun resolve(overrideId: String?, environmentId: String?): String? =
        listOf(overrideId, harnessId, environmentId).firstNotNullOfOrNull { it?.trim()?.ifEmpty { null } }
}

/** Coroutine-scoped tracing. Nested runs share their enclosing trace on the same provider. */
class Tracing(
    vararg processors: TraceProcessor,
    val includeSensitiveData: Boolean = false,
    harnessId: String? = OpenAIAgentRegistration().resolve()
) {
    val harnessId: String? = harnessId?.trim()?.ifEmpty { null }
    private val registered = CopyOnWriteArrayList(processors)
    /** Snapshot in registration order. Changes affect subsequent callbacks. */
    val processors: List<TraceProcessor> get() = java.util.List.copyOf(registered)

    fun addProcessor(processor: TraceProcessor) {
        registered.add(processor)
    }

    /** Remove all registrations of this instance. The owner remains responsible for flushing it. */
    fun removeProcessor(processor: TraceProcessor) {
        registered.removeIf { it === processor }
    }

    private val failures = AtomicLong()
    val callbackFailures: Long get() = failures.get()

    companion object {
        private const val HARNESS = "agent_harness_id"
        fun disabled() = Tracing(harnessId = null)
        fun traceId() = "trace_" + randomId()
        fun spanId() = "span_" + randomId().take(24)
        fun groupId() = "group_" + randomId().take(24)
    }

    private suspend fun context() = currentCoroutineContext()[TraceContext]?.takeIf { it.provider === this }
    suspend fun currentTrace(): TraceScope? = context()?.trace
    suspend fun currentSpan(): SpanScope? = context()?.span

    suspend fun <T> trace(
        name: String,
        groupId: String? = null,
        metadata: JsonObject? = null,
        id: String? = null,
        block: suspend (TraceScope) -> T
    ): T {
        currentTrace()?.let { return block(it) }
        if (registered.isEmpty()) return block(TraceScope("", name, groupId, metadata))
        val attributes = if (harnessId == null || metadata?.containsKey(HARNESS) == true) metadata
            else JsonObject(metadata.orEmpty() + (HARNESS to JsonPrimitive(harnessId)))
        val trace = TraceScope(id ?: traceId(), name, groupId, attributes)
        notify { onTraceStart(trace) }
        try {
            return withContext(TraceContext(this, trace, null)) { block(trace) }
        } finally {
            notify { onTraceEnd(trace) }
        }
    }

    suspend fun <T> span(data: SpanData, block: suspend (SpanScope) -> T): T {
        val parent = context() ?: return block(SpanScope("", "", null, data))
        val metadata = parent.trace.metadata?.get(HARNESS)?.let { JsonObject(mapOf(HARNESS to it)) }
        val scope = SpanScope(spanId(), parent.trace.id, parent.span?.id, data, includeSensitiveData, metadata)
        val start = scope.snapshot()
        notify { onSpanStart(start) }
        try {
            return withContext(TraceContext(this, parent.trace, scope)) { block(scope) }
        } catch (failure: Throwable) {
            // Exception messages can contain tool arguments, prompts or secrets.
            scope.error(if (failure is CancellationException) "cancelled" else failure.javaClass.simpleName)
            throw failure
        } finally {
            val end = scope.snapshot(Instant.now())
            notify { onSpanEnd(end) }
        }
    }

    /** Sends buffered records. Delivery failures propagate to this explicit call only. */
    suspend fun flush() {
        for (processor in registered) processor.flush()
    }

    /** Launch in an application coroutine. Cancel and join it, then flush once before shutdown. */
    suspend fun flushPeriodically(
        intervalMillis: Long = 5_000,
        onFailure: (Exception) -> Unit
    ): Nothing {
        require(intervalMillis > 0)
        while (true) {
            delay(intervalMillis)
            try {
                flush()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onFailure(error)
            }
        }
    }

    private fun notify(block: TraceProcessor.() -> Unit) {
        for (processor in registered) {
            try {
                processor.block()
            } catch (_: Exception) {
                failures.incrementAndGet()
            }
        }
    }
}

fun interface TraceExporter {
    suspend fun export(items: List<TraceItem>)
}

/** Bounded in-memory queue. Failed batches remain queued for a later explicit flush. */
class BatchTraceProcessor(
    private val exporter: TraceExporter,
    private val capacity: Int = 8192,
    private val batchSize: Int = 128
) : TraceProcessor {
    init {
        require(capacity > 0 && batchSize > 0)
    }
    private val queue = ArrayDeque<TraceItem>()
    private val flushLock = Mutex()
    private val dropped = AtomicLong()
    val droppedItems: Long get() = dropped.get()

    private fun enqueue(item: TraceItem) {
        synchronized(queue) {
            if (queue.size < capacity) queue.addLast(item) else dropped.incrementAndGet()
        }
    }

    override fun onTraceStart(trace: TraceScope) = enqueue(trace)
    override fun onSpanEnd(span: TraceSpan) = enqueue(span)

    override suspend fun flush() {
        flushLock.withLock {
            var remaining = synchronized(queue) { queue.size }
            while (remaining > 0) {
                val count = minOf(remaining, batchSize)
                val batch = synchronized(queue) { queue.take(count) }
                exporter.export(batch)
                synchronized(queue) { repeat(count) { queue.removeFirst() } }
                remaining -= count
            }
        }
    }
}

class OpenAITraceExporter(private val client: OpenAIClient) : TraceExporter {
    override suspend fun export(items: List<TraceItem>) {
        if (items.isEmpty()) return
        client.request(
            "POST", "/traces/ingest",
            buildJsonObject { put("data", JsonArray(items.map { it.toJson() })) },
            options = RequestOptions(headers = mapOf("OpenAI-Beta" to "traces=v1"))
        )
    }
}
