package dev.oai.agents

import dev.oai.client.chatgpt.ChatGPTSession
import dev.oai.client.chatgpt.ChatGPTResponsesSocket
import dev.oai.client.ResponsesEvent
import dev.oai.client.finalResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.*

/**
 * Run an agent with the selected user's ChatGPT plan. Keep history locally.
 * Flat functions, including handoffs, travel as developer-provided additional tools.
 */
class ChatGPTResponsesModel internal constructor(
    private val stream: (JsonObject) -> Flow<ResponsesEvent>,
) : Model {
    constructor(session: ChatGPTSession) : this(session::stream)
    constructor(socket: ChatGPTResponsesSocket) : this({ request -> socket.stream(request) })

    override suspend fun generate(request: JsonObject, emit: (suspend (JsonObject) -> Unit)?): JsonObject =
        stream(request.withLocalTools()).onEach { emit?.invoke(it.raw) }.finalResponse().json
}

internal fun JsonObject.withLocalTools(): JsonObject {
    val tools = this["tools"] as? JsonArray ?: return this
    val (local, other) = tools.partition { it.jsonObject.str("type") in setOf("function", "custom") }
    if (local.isEmpty()) return this
    val additional = buildJsonObject {
        put("role", "developer")
        put("type", "additional_tools")
        put("tools", JsonArray(local))
    }
    val input = getValue("input").jsonArray
    return buildJsonObject {
        for ((key, value) in this@withLocalTools) if (key != "tools") put(key, value)
        if (other.isNotEmpty()) put("tools", JsonArray(other))
        put("input", JsonArray(listOf(additional) + input))
    }
}
