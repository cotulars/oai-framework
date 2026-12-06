package dev.oai.agents

import dev.oai.client.models.InputItem
import dev.oai.client.models.Response
import kotlinx.serialization.json.*

suspend fun <C, O> Runner.run(
    agent: Agent<C, O>, input: Iterable<InputItem>, context: C, session: Session? = null, maxTurns: Int = 10,
) = run(agent, input.map { it.json }, context, session, maxTurns)

fun <C, O> Runner.stream(
    agent: Agent<C, O>, input: Iterable<InputItem>, context: C, session: Session? = null, maxTurns: Int = 10,
) = stream(agent, input.map { it.json }, context, session, maxTurns)

val RunResult<*, *>.modelResponses: List<Response> get() = responses.map(::Response)
val RunResult<*, *>.historyItems: List<InputItem> get() = toInputList().map(::InputItem)
val RunResult<*, *>.addedItems: List<InputItem> get() = newItems.map(::InputItem)

/**
 * Handoff filter grouping adjacent text messages. Tool calls, results, reasoning and
 * multimodal messages retain their original order and shape. Redact before applying this filter.
 */
class NestedHistory(
    val start: String = "<CONVERSATION HISTORY>",
    val end: String = "</CONVERSATION HISTORY>",
) : (List<JsonObject>) -> List<JsonObject> {
    init {
        require(start.isNotBlank() && end.isNotBlank() && start != end)
        require(listOf(start, end).all { '\n' !in it && '\r' !in it })
    }

    private val prefix = "For context, here is the conversation so far between the user and the previous agent:\n$start\n"
    private val suffix = "\n$end"

    override fun invoke(items: List<JsonObject>): List<JsonObject> = buildList {
        val lines = mutableListOf<String>()
        fun flush() {
            if (lines.isEmpty()) return
            val numbered = lines.mapIndexed { i, text -> "${i + 1}. $text" }.joinToString("\n")
            add(buildJsonObject { put("role", "assistant"); put("content", prefix + numbered + suffix) })
            lines.clear()
        }
        for (item in items) {
            val role = item.str("role")
            val content = item["content"]
            val text = (content as? JsonPrimitive)?.contentOrNull
            val textParts = content is JsonArray && content.all {
                (it as? JsonObject)?.str("type") in setOf("input_text", "output_text", "text")
            }
            if (role !in setOf("user", "assistant") || (text == null && !textParts) ||
                item.str("type") !in setOf(null, "message")) {
                flush()
                add(item)
                continue
            }
            if (role == "assistant" && text != null && text.startsWith(prefix) && text.endsWith(suffix)) {
                val nested = text.removePrefix(prefix).removeSuffix(suffix).lines()
                if (nested.withIndex().all { (i, line) -> line.startsWith("${i + 1}. ") }) {
                    lines.addAll(nested.map { it.substringAfter(". ") })
                    continue
                }
            }
            lines += if (text != null && '\n' !in text && '\r' !in text && item["name"] == null)
                "$role: $text"
            else JsonObject(item - "provider_data").toString()
        }
        flush()
    }
}
