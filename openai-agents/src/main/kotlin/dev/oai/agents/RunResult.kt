package dev.oai.agents

import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean

internal fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.requireStr(key: String): String =
    str(key) ?: throw ModelBehaviorException("Missing '$key'")
internal fun JsonObject.items(key: String): List<JsonObject> = getValue(key).jsonArray.map { it.jsonObject }

class MaxTurnsExceeded(val limit: Int) : RuntimeException("Agent turn limit ($limit) exceeded")
class ModelBehaviorException(message: String) : RuntimeException(message)
class ModelRefusal(val refusal: String) : RuntimeException("The model refused the request")

@kotlinx.serialization.Serializable
data class Usage(
    val requests: Int, val inputTokens: Long, val outputTokens: Long,
    val cachedTokens: Long, val reasoningTokens: Long,
) {
    val totalTokens: Long get() = inputTokens + outputTokens

    internal operator fun plus(other: Usage) = Usage(requests + other.requests, inputTokens + other.inputTokens,
        outputTokens + other.outputTokens, cachedTokens + other.cachedTokens, reasoningTokens + other.reasoningTokens)

    companion object {
        internal val zero = Usage(0, 0, 0, 0, 0)

        internal fun from(responses: List<JsonObject>): Usage {
            val usages = responses.mapNotNull { it["usage"] as? JsonObject }
            fun count(field: String, parent: String? = null) = usages.sumOf { usage ->
                val obj = if (parent == null) usage else usage[parent] as? JsonObject
                obj?.str(field)?.toLongOrNull() ?: 0L
            }
            return Usage(responses.size, count("input_tokens"), count("output_tokens"),
                count("cached_tokens", "input_tokens_details"), count("reasoning_tokens", "output_tokens_details"))
        }
    }
}

@kotlinx.serialization.Serializable
data class Approval(
    val id: String, val name: String, val arguments: JsonObject, val serverLabel: String? = null,
    val toolPath: List<String> = emptyList(),
    val native: Boolean = false, val caller: JsonObject? = null, val namespace: String? = null,
)

sealed interface RunEvent<out C, out O> {
    data class AgentStarted(val name: String) : RunEvent<Nothing, Nothing>
    data class ModelStarted(val request: JsonObject) : RunEvent<Nothing, Nothing>
    data class Raw(val event: JsonObject) : RunEvent<Nothing, Nothing>
    data class ModelFinished(val response: JsonObject) : RunEvent<Nothing, Nothing>
    data class ToolStarted(val call: Approval) : RunEvent<Nothing, Nothing>
    data class ToolFinished(val call: Approval, val output: String) : RunEvent<Nothing, Nothing>
    data class Nested(val call: Approval, val event: RunEvent<*, *>) : RunEvent<Nothing, Nothing>
    data class Transferred(val from: String, val to: String) : RunEvent<Nothing, Nothing>
    data class Finished<C, O>(val result: RunResult<C, O>) : RunEvent<C, O>
}

sealed class RunResult<C, O> private constructor(state: RunState<C, O>) {
    val lastAgent: Agent<C, O> = state.agent
    val responses: List<JsonObject> = state.responses.toList()
    val usage: Usage = state.usage()
    val lastResponseId: String? get() = responses.lastOrNull()?.str("id")
    val toolResults: List<ToolResult> = state.toolResults.toList()
    val newItems: List<JsonObject> = state.additions.drop(state.input.size)
    private val history = state.visible.toList()
    fun toInputList(): List<JsonObject> = history

    class Completed<C, O> internal constructor(state: RunState<C, O>, val output: O) : RunResult<C, O>(state)

    /** Single use in memory. The caller is responsible for durable replay protection after restore. */
    class Pending<C, O> internal constructor(
        internal val state: RunState<C, O>,
        val approvals: List<Approval>,
    ) : RunResult<C, O>(state) {
        private val claimed = AtomicBoolean()
        internal fun claim() {
            check(claimed.compareAndSet(false, true)) { "Pending run has already been resumed" }
        }

        /** Sensitive, trusted application data. Never accept a snapshot supplied by an end user. */
        fun snapshot(): JsonObject {
            check(!claimed.get()) { "Pending run has already been resumed" }
            return JsonObject(state.snapshot() + ("approval_ids" to JsonArray(approvals.map { JsonPrimitive(it.id) })))
        }
    }
}

internal class RunState<C, O>(
    var agent: Agent<C, O>,
    val context: C,
    val session: Session?,
    val input: List<JsonObject>,
    val maxTurns: Int,
    var visible: List<JsonObject>,
    val conversation: JsonElement? = agent.settings["conversation"]?.takeUnless { it == JsonNull },
    var previousResponseId: String? = agent.settings.str("previous_response_id"),
) {
    val serverManaged get() = conversation != null || previousResponseId != null
    val toolResults = mutableListOf<ToolResult>()
    val additions = input.toMutableList()
    val responses = mutableListOf<JsonObject>()
    var compactionUsage: JsonObject? = null
    var child: ChildCheckpoint? = null
    var completedChildren = Usage.zero
    var nextInput = 0
    var usedTools = false

    fun usage(): Usage {
        val compact = compactionUsage?.let { buildJsonObject { put("usage", it) } }
        return Usage.from(responses + listOfNotNull(compact)) + completedChildren + (child?.usage ?: Usage.zero)
    }

    fun append(items: List<JsonObject>) {
        additions.addAll(items)
        visible = visible + items
    }

    fun snapshot() = buildJsonObject {
        put("version", 1)
        put("agent", agent.name)
        session?.let { put("session", it.sessionId) }
        put("input", JsonArray(input))
        put("max_turns", maxTurns)
        put("completed_children", Json.encodeToJsonElement(completedChildren))
        child?.let { put("child", Json.encodeToJsonElement(it)) }
        put("tool_results", Json.encodeToJsonElement(toolResults.toList()))
        put("visible", JsonArray(visible))
        conversation?.let { put("conversation", it) }
        previousResponseId?.let { put("previous_response_id", it) }
        put("additions", JsonArray(additions.toList()))
        put("responses", JsonArray(responses.toList()))
        put("next_input", nextInput)
        put("used_tools", usedTools)
    }

    companion object {
        fun <C, O> restore(value: JsonObject, agent: Agent<C, O>, context: C, session: Session?): RunState<C, O> {
            require(value["version"] == JsonPrimitive(1)) { "Unsupported checkpoint version" }
            require(value.str("agent") == agent.name && value.str("session") == session?.sessionId)
            return RunState(agent, context, session, value.items("input"), value.getValue("max_turns").jsonPrimitive.int,
                value.items("visible"), value["conversation"], value.str("previous_response_id")).apply {
                completedChildren = Json.decodeFromJsonElement<Usage>(value.getValue("completed_children"))
                child = value["child"]?.let { Json.decodeFromJsonElement<ChildCheckpoint>(it) }
                toolResults.addAll(Json.decodeFromJsonElement<List<ToolResult>>(value.getValue("tool_results")))
                additions.clear()
                additions.addAll(value.items("additions"))
                responses.addAll(value.items("responses"))
                nextInput = value.getValue("next_input").jsonPrimitive.int
                usedTools = value.getValue("used_tools").jsonPrimitive.boolean
            }
        }
    }
}
