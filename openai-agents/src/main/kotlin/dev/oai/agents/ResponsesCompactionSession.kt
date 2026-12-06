package dev.oai.agents

import dev.oai.client.OpenAIClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Local stores must compare and replace the full history atomically. */
interface ReplaceableSession : Session {
    suspend fun replaceItems(expected: List<JsonObject>, replacement: List<JsonObject>): Boolean
}

enum class CompactionMode { AUTO, INPUT, PREVIOUS_RESPONSE_ID }

internal suspend fun RunState<*, *>.saveSession(model: Model) {
    val destination = session ?: return
    if (destination !is ResponsesCompactionSession) {
        destination.addItems(additions.toList())
        return
    }
    val adapter = (model as? RetryingModel)?.underlyingModel ?: model
    val response = responses.lastOrNull()
    val output = response?.items("output").orEmpty()
    // A recovery or stop-on-tool may append items absent from the stored response.
    val id = if ((adapter is ResponsesModel || adapter is ResponsesWebSocketModel) &&
        output.isNotEmpty() && visible.takeLast(output.size) == output) response?.str("id") else null
    val stored = agent.settings["store"] != JsonPrimitive(false) && response?.get("store") != JsonPrimitive(false)
    compactionUsage = destination.append(additions.toList(), visible, id, stored)
}

/** Compacts a local store using responses.compact. Automatic compaction is opt-in. */
class ResponsesCompactionSession(
    private val store: ReplaceableSession,
    private val client: OpenAIClient,
    private val model: String,
    private val maxHistoryItems: Int = 10_000,
    private val mode: CompactionMode = CompactionMode.AUTO,
    private val shouldCompact: ((List<JsonObject>) -> Boolean)? = null
) : Session by store {
    private val compactionLock = Mutex()
    private data class ResponseLink(val id: String, val stored: Boolean, val items: List<JsonObject>)
    private var lastResponse: ResponseLink? = null

    companion object {
        /** Python's default threshold excludes user messages and prior compaction items. */
        fun threshold(minimum: Int = 10): (List<JsonObject>) -> Boolean {
            require(minimum > 0)
            return { items -> items.count { it.str("role") != "user" && it.str("type") != "compaction" } >= minimum }
        }
    }

    init {
        require(maxHistoryItems in 1 until Int.MAX_VALUE)
        require(model.isNotBlank())
    }

    @Volatile var lastUsage: JsonObject? = null
        private set
    @Volatile var lastAutomaticError: Exception? = null
        private set

    override suspend fun addItems(items: List<JsonObject>) {
        append(items, null, null, false)
    }

    override suspend fun clearSession() = compactionLock.withLock {
        lastResponse = null
        store.clearSession()
    }

    override suspend fun popItem() = compactionLock.withLock {
        lastResponse = null
        store.popItem()
    }

    internal suspend fun append(
        items: List<JsonObject>, visible: List<JsonObject>?, responseId: String?, stored: Boolean
    ): JsonObject? = compactionLock.withLock {
        store.addItems(items)
        lastResponse = if (responseId != null && visible != null && visible.size <= maxHistoryItems)
            ResponseLink(responseId, stored, visible.toList()) else null
        if (shouldCompact == null) return@withLock null
        lastAutomaticError = null
        var usage: JsonObject? = null
        // addItems has committed. Do not report a failed compaction as a failed append.
        try {
            compactHistory(null, mode, null, false, visible) { usage = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            lastAutomaticError = exception
        }
        usage
    }

    /**
     * Returns false for empty history, pending calls or a concurrent change.
     * Only pass a stored response id when its chain represents the complete local history.
     */
    suspend fun compact(
        previousResponseId: String? = null,
        mode: CompactionMode = this.mode,
        stored: Boolean? = null,
        force: Boolean = true
    ): Boolean = compactionLock.withLock {
        compactHistory(previousResponseId, mode, stored, force, null) {}
    }

    private suspend fun compactHistory(
        previousResponseId: String?,
        mode: CompactionMode,
        stored: Boolean?,
        force: Boolean,
        visible: List<JsonObject>?,
        onUsage: (JsonObject?) -> Unit
    ): Boolean {
        val history = store.getItems(maxHistoryItems + 1)
        check(history.size <= maxHistoryItems) { "Session exceeds the compaction snapshot budget" }
        // For filtered history, only summarize a contiguous matching suffix from a user turn.
        val start = if (visible == null || visible == history) 0 else {
            if (mode == CompactionMode.PREVIOUS_RESPONSE_ID) return false
            var count = 0
            while (count < minOf(history.size, visible.size) &&
                history[history.lastIndex - count] == visible[visible.lastIndex - count]) count++
            (history.size - count until history.size).firstOrNull { history[it].str("role") == "user" }
                ?: return false
        }
        val candidates = history.drop(start)
        if (candidates.isEmpty() || !balanced(history) || !balanced(candidates)) return false
        if (!force && !(shouldCompact ?: threshold())(candidates)) return false
        val linked = lastResponse?.takeIf { it.items == history }
        val id = previousResponseId ?: linked?.id
        val available = stored ?: linked?.takeIf { it.id == id }?.stored
        val useId = when (mode) {
            CompactionMode.AUTO -> start == 0 && id != null && available != false
            CompactionMode.INPUT -> false
            CompactionMode.PREVIOUS_RESPONSE_ID -> true
        }
        require(!useId || !id.isNullOrBlank()) { "Compaction requires a response id" }
        val body = buildJsonObject {
            put("model", model)
            if (useId) put("previous_response_id", id)
            else put("input", JsonArray(candidates))
        }
        val result = client.request("POST", "/responses/compact", body).json().jsonObject
        lastUsage = result["usage"] as? JsonObject
        onUsage(lastUsage)
        val replacement = result.items("output")
        check(replacement.any { it.str("type") == "compaction" && !it.str("encrypted_content").isNullOrEmpty() }) {
            "Compaction response is missing encrypted content"
        }
        check(balanced(replacement)) { "Compaction response contains unmatched tool calls" }
        return store.replaceItems(history, history.take(start) + replacement).also {
            if (it) lastResponse = null
        }
    }

    private fun balanced(items: List<JsonObject>): Boolean {
        val pending = mutableSetOf<Pair<String, String>>()
        for (item in items) {
            val type = item.str("type") ?: continue
            val kind = if (type == "tool_search_output") "tool_search_call" else type.removeSuffix("_output")
            when {
                type == "mcp_approval_request" ->
                    if (!pending.add("approval" to item.requireStr("id"))) return false
                type == "mcp_approval_response" ->
                    if (!pending.remove("approval" to item.requireStr("approval_request_id"))) return false
                (kind == "program" || kind.endsWith("_call")) && item.str("call_id") != null -> {
                    val key = kind to item.requireStr("call_id")
                    if (kind == type) {
                        if (!pending.add(key)) return false
                    } else if (!pending.remove(key)) return false
                }
            }
        }
        return pending.isEmpty()
    }
}
