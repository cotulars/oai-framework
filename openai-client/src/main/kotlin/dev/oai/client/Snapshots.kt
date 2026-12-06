package dev.oai.client

import dev.oai.client.models.CreateChatCompletionResponse
import dev.oai.client.models.CreateChatCompletionStreamResponse
import dev.oai.client.models.Response
import dev.oai.client.models.ResponseStreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*

/** Partial JSON views are for display only. Validate the completed output before acting on it. */
data class ChatSnapshot(val chunk: CreateChatCompletionStreamResponse, val completion: CreateChatCompletionResponse) {
    private fun message(choice: Int): JsonObject? = completion.json.getValue("choices").jsonArray
        .firstOrNull { it.jsonObject["index"] == JsonPrimitive(choice) }?.jsonObject?.get("message")?.jsonObject

    fun partialOutput(choice: Int = 0): JsonObject? =
        partialJson(message(choice)?.get("content")?.jsonPrimitive?.contentOrNull)

    fun partialArguments(toolIndex: Int, choice: Int = 0): JsonObject? {
        val calls = message(choice)?.get("tool_calls") as? JsonArray ?: return null
        val function = calls.getOrNull(toolIndex)?.jsonObject?.get("function") as? JsonObject
        return partialJson(function?.get("arguments")?.jsonPrimitive?.contentOrNull)
    }
}

@JvmName("chatSnapshots")
fun Flow<CreateChatCompletionStreamResponse>.snapshots(): Flow<ChatSnapshot> = flow {
    val state = ChatState()
    collect { chunk ->
        state.apply(chunk)
        emit(ChatSnapshot(chunk, state.snapshot()))
    }
}

/** The original event and accumulated output. Server snapshots supersede accumulated deltas. */
data class ResponseSnapshot(val event: ResponsesEvent, val response: Response) {
    fun partialOutput(): JsonObject? = partialJson(response.outputText)
    fun partialArguments(outputIndex: Int): JsonObject? {
        val item = (response.json["output"] as? JsonArray)?.getOrNull(outputIndex) as? JsonObject
        return partialJson(item?.get("arguments")?.jsonPrimitive?.contentOrNull)
    }
}

@JvmName("schemaResponseSnapshots")
fun Flow<ResponseStreamEvent>.snapshots(): Flow<ResponseSnapshot> =
    map { ResponsesEvent.parse(it.json) }.snapshots()

@JvmName("responseSnapshots")
fun Flow<ResponsesEvent>.snapshots(): Flow<ResponseSnapshot> = flow {
    val state = ResponseState()
    collect { event ->
        state.apply(event)
        emit(ResponseSnapshot(event, Response(state.response)))
    }
}

private class ResponseState {
    var response = JsonObject(emptyMap())

    fun apply(event: ResponsesEvent) {
        val raw = event.raw
        when (event.type) {
            "response.created", "response.in_progress", "response.queued",
            "response.completed", "response.failed", "response.incomplete" -> {
                response = raw.getValue("response").jsonObject
                return
            }
        }
        val index = raw["output_index"]?.jsonPrimitive?.intOrNull ?: return
        val output = response["output"] as? JsonArray
        val item = output?.getOrNull(index) as? JsonObject ?: JsonObject(emptyMap())
        val updated = when (event.type) {
            "response.output_item.added", "response.output_item.done" -> raw.getValue("item")
            "response.function_call_arguments.delta", "response.function_call_arguments.done" ->
                item.updateText("arguments", raw)
            "response.content_part.added", "response.content_part.done",
            "response.output_text.delta", "response.output_text.done",
            "response.refusal.delta", "response.refusal.done" -> {
                val position = raw.getValue("content_index").jsonPrimitive.int
                val content = item["content"] as? JsonArray
                val part = content?.getOrNull(position) as? JsonObject ?: JsonObject(emptyMap())
                val field = if (event.type.startsWith("response.refusal.")) "refusal" else "text"
                val value = raw["part"] ?: part.updateText(field, raw)
                JsonObject(item + ("content" to content.update(position, value)))
            }
            else -> return
        }
        response = JsonObject(response - "output_text" + ("output" to output.update(index, updated)))
    }

    private fun JsonObject.updateText(key: String, event: JsonObject): JsonObject {
        val text = event[key] ?: JsonPrimitive(
            this[key]?.jsonPrimitive?.contentOrNull.orEmpty() + event.getValue("delta").jsonPrimitive.content,
        )
        return JsonObject(this + (key to text))
    }

    private fun JsonArray?.update(index: Int, value: JsonElement): JsonArray {
        val items = orEmpty().toMutableList()
        if (index == items.size) items.add(value) else items[index] = value
        return JsonArray(items)
    }
}

// Only publish fields ending at a delimiter or closing quote. Never guess unfinished numbers,
// names, or strings. Close any still-open containers at the last complete field.
private fun partialJson(text: String?): JsonObject? {
    if (text == null || !text.trimStart().startsWith('{')) return null
    val closers = StringBuilder()
    var string = false
    var escape = false
    var previous = ' '
    var key = false
    var end = 0
    for ((i, c) in text.withIndex()) {
        if (string) {
            if (escape) escape = false
            else if (c == '\\') escape = true
            else if (c == '"') {
                string = false
                if (!key) end = i + 1
            }
            continue
        }
        when (c) {
            '"' -> {
                string = true
                key = closers.lastOrNull() == '}' && (previous == '{' || previous == ',')
            }
            '{', '[' -> {
                if (closers.length >= 128) return null
                closers.append(if (c == '{') '}' else ']')
                end = i + 1
            }
            '}', ']' -> {
                if (closers.lastOrNull() != c) return null
                closers.setLength(closers.length - 1)
                end = i + 1
            }
            ',' -> end = i
        }
        if (!c.isWhitespace()) previous = c
    }
    return try {
        Json.parseToJsonElement(text.substring(0, end) + closers.reverse()) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}
