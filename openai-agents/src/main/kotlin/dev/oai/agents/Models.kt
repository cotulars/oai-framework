package dev.oai.agents

import dev.oai.client.OpenAIClient
import dev.oai.client.RequestOptions
import dev.oai.client.ResponsesSession
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Exchange Responses-shaped requests and final responses. When emit is provided, stream raw events. */
fun interface Model {
    suspend fun generate(request: JsonObject, emit: (suspend (JsonObject) -> Unit)?): JsonObject
}

class ResponsesModel(private val client: OpenAIClient) : Model {
    override suspend fun generate(request: JsonObject, emit: (suspend (JsonObject) -> Unit)?): JsonObject {
        val options = RequestOptions(maxRetries = if (request.hasProgrammaticTools()) 0 else null)
        if (emit == null) return client.request("POST", "/responses", request, options = options).json().jsonObject
        var response: JsonObject? = null
        client.stream("POST", "/responses", JsonObject(request + ("stream" to JsonPrimitive(true))), options = options).collect {
            val raw = it.json().jsonObject
            emit(raw)
            when (raw.str("type")) {
                "response.completed" -> response = raw.getValue("response").jsonObject
                "response.incomplete", "response.failed", "error" -> throw ModelBehaviorException("Failed Responses stream")
            }
        }
        return response ?: throw ModelBehaviorException("Responses stream ended without completion")
    }
}

/** Give this adapter exclusive use of one caller-owned socket. Failure invalidates the session. */
class ResponsesWebSocketModel(private val session: ResponsesSession) : Model {
    private val gate = Mutex()

    override suspend fun generate(request: JsonObject, emit: (suspend (JsonObject) -> Unit)?): JsonObject =
        gate.withLock {
            try {
                session.create(request)
                receive(emit)
            } catch (e: Exception) {
                session.close()
                throw e
            }
        }

    private suspend fun receive(emit: (suspend (JsonObject) -> Unit)?): JsonObject {
        while (true) {
            val event = session.receive()
            emit?.invoke(event.raw)
            when (event.type) {
                "response.completed" -> return event.raw.getValue("response").jsonObject
                "response.incomplete", "response.failed", "response.cancelled", "error" ->
                    throw ModelBehaviorException("Failed Responses WebSocket turn")
            }
        }
    }
}

/** Chat adapter for messages, function calls and structured output. Raw stream events are Chat chunks. */
class ChatCompletionsModel(
    private val client: OpenAIClient,
    private val preserveToolOutputAllContent: Boolean = false,
    private val strictFeatureValidation: Boolean = true,
) : Model {
    override suspend fun generate(request: JsonObject, emit: (suspend (JsonObject) -> Unit)?): JsonObject {
        val body = chatRequest(request, emit != null, preserveToolOutputAllContent, strictFeatureValidation)
        if (emit == null) {
            val raw = client.request("POST", "/chat/completions", body).json().jsonObject
            val choice = raw.items("choices").single()
            return response(raw, choice.getValue("message").jsonObject, choice.str("finish_reason"))
        }

        val stream = ChatStream()
        client.stream("POST", "/chat/completions", body).collect {
            val raw = it.json().jsonObject
            emit(raw)
            stream.add(raw)
        }
        return stream.result()
    }
}

private fun chatRequest(request: JsonObject, streaming: Boolean, preserve: Boolean, strict: Boolean): JsonObject {
    require("previous_response_id" !in request && "conversation" !in request) {
        "Server-managed history requires ResponsesModel"
    }
    val body = request.toMutableMap()
    body.remove("input")
    body.remove("instructions")
    body["messages"] = JsonArray(chatMessages(request, preserve, strict))
    if ("tools" in request) body["tools"] = JsonArray(request.items("tools").map {
        require(it.str("type") == "function") { "Hosted tools require ResponsesModel" }
        chatFunction(it)
    })
    (request["tool_choice"] as? JsonObject)?.let { body["tool_choice"] = chatFunction(it) }
    body.remove("max_output_tokens")?.let { body["max_completion_tokens"] = it }
    body.remove("reasoning")?.jsonObject?.get("effort")?.let { body["reasoning_effort"] = it }
    (body.remove("text") as? JsonObject)?.let { text ->
        text["verbosity"]?.let { body["verbosity"] = it }
        (text["format"] as? JsonObject)?.let { format ->
            body["response_format"] = if (format.str("type") == "json_schema") buildJsonObject {
                put("type", "json_schema")
                put("json_schema", JsonObject(format - "type"))
            } else format
        }
    }
    if (streaming) {
        body["stream"] = JsonPrimitive(true)
        body.putIfAbsent("stream_options", buildJsonObject { put("include_usage", true) })
    }
    return JsonObject(body)
}

private fun chatFunction(tool: JsonObject) = buildJsonObject {
    put("type", "function")
    put("function", JsonObject(tool - "type"))
}

private fun chatMessages(request: JsonObject, preserve: Boolean, strict: Boolean): List<JsonObject> {
    val messages = mutableListOf<JsonObject>()
    request.str("instructions")?.let {
        messages += buildJsonObject { put("role", "system"); put("content", it) }
    }
    for (item in request.items("input")) when (item.str("type")) {
        "reasoning" -> Unit // OpenAI Chat does not accept Responses reasoning items.
        null, "message" -> {
            val role = item.requireStr("role")
            require(role in setOf("user", "assistant", "developer", "system")) { "Unsupported message role" }
            val content = item.getValue("content")
            val output = role == "assistant" && content is JsonArray &&
                content.any { it.jsonObject.str("type") in setOf("output_text", "refusal") }
            val previous = messages.lastOrNull()
            // A streamed output can order calls before the same turn's assistant message.
            val pending = if (output && previous?.containsKey("tool_calls") == true &&
                "content" !in previous && "refusal" !in previous) messages.removeLast() else null
            messages += buildJsonObject {
                put("role", role)
                item["name"]?.let { put("name", it) }
                pending?.get("tool_calls")?.let { put("tool_calls", it) }
                if (output) {
                    val segments = mutableListOf<String>()
                    for (part in content.jsonArray.map { it.jsonObject }) when (part.str("type")) {
                        "output_text" -> segments += part.requireStr("text")
                        "refusal" -> put("refusal", part.requireStr("refusal"))
                        else -> throw IllegalArgumentException("Unsupported assistant output part")
                    }
                    if (segments.isNotEmpty()) put("content", segments.joinToString("\n"))
                } else if (content is JsonArray) {
                    val parts = content.map { chatPart(it.jsonObject) }
                    put("content", JsonArray(if (role == "user") parts else parts.filter { it.str("type") == "text" }))
                } else put("content", content)
            }
        }
        "file_search_call", "function_call" -> {
            val search = item.str("type") == "file_search_call"
            val call = buildJsonObject {
                put("type", "function")
                put("id", item.requireStr(if (search) "id" else "call_id"))
                putJsonObject("function") {
                    put("name", if (search) "file_search_call" else item.requireStr("name"))
                    val arguments = if (search) buildJsonObject {
                        put("queries", item["queries"] ?: JsonArray(emptyList()))
                        put("status", item["status"] ?: JsonNull)
                    }.toString() else item.requireStr("arguments").ifEmpty { "{}" }
                    put("arguments", arguments)
                }
            }
            val assistant = if (messages.lastOrNull()?.str("role") == "assistant") messages.removeLast()
                else buildJsonObject { put("role", "assistant") }
            val calls = (assistant["tool_calls"] as? JsonArray).orEmpty() + call
            messages += JsonObject(assistant + ("tool_calls" to JsonArray(calls)))
        }
        "function_call_output" -> messages += buildJsonObject {
            put("role", "tool")
            put("tool_call_id", item.requireStr("call_id"))
            val output = item.getValue("output")
            if (output is JsonArray) {
                val parts = output.map { chatPart(it.jsonObject) }.filter { preserve || it.str("type") == "text" }
                if (parts.isEmpty()) {
                    require(!strict) { "No text in tool result. Opt in to multimodal tool content or use Responses." }
                    put("content", "[tool output omitted]")
                } else put("content", JsonArray(parts))
            } else put("content", item.requireStr("output"))
        }
        else -> throw IllegalArgumentException("Unsupported history item for Chat Completions")
    }
    return messages
}

private fun chatPart(part: JsonObject): JsonObject = when (part.str("type")) {
    "input_text", "output_text" -> buildJsonObject { put("type", "text"); put("text", part.requireStr("text")) }
    "input_image" -> buildJsonObject {
        put("type", "image_url")
        putJsonObject("image_url") {
            put("url", part.requireStr("image_url"))
            val detail = part.str("detail") ?: "auto"
            put("detail", if (detail == "original") "high" else detail)
        }
    }
    "input_file" -> buildJsonObject {
        put("type", "file")
        putJsonObject("file") {
            val field = if (!part.str("file_data").isNullOrEmpty()) "file_data" else "file_id"
            require(!part.str(field).isNullOrEmpty()) { "Chat requires file_data or file_id" }
            put(field, part.requireStr(field))
            part.str("filename")?.let { put("filename", it) }
        }
    }
    "input_audio" -> part.also {
        val audio = it["input_audio"] as? JsonObject
        require(!audio?.str("data").isNullOrEmpty() && !audio.str("format").isNullOrEmpty()) {
            "Chat requires audio data and format"
        }
    }
    "output_audio" -> throw IllegalArgumentException("Chat cannot replay Responses output_audio")
    else -> part
}.let { converted ->
    part["prompt_cache_breakpoint"]?.let { JsonObject(converted + ("prompt_cache_breakpoint" to it)) } ?: converted
}

private fun response(raw: JsonObject, message: JsonObject, finish: String?): JsonObject {
    if (finish !in listOf("stop", "tool_calls")) throw ModelBehaviorException("Chat Completion did not finish")
    return buildJsonObject {
        put("status", "completed")
        raw["id"]?.let { put("id", it) }
        raw["model"]?.let { put("model", it) }
        (raw["usage"] as? JsonObject)?.let { usage ->
            putJsonObject("usage") {
                for ((key, value) in usage) put(key.replace("prompt_", "input_").replace("completion_", "output_"), value)
            }
        }
        putJsonArray("output") {
            message.str("refusal")?.let { reason ->
                addJsonObject {
                    put("type", "message")
                    put("role", "assistant")
                    putJsonArray("content") { addJsonObject { put("type", "refusal"); put("refusal", reason) } }
                }
            }
            message.str("content")?.let { text ->
                addJsonObject {
                    put("type", "message")
                    put("role", "assistant")
                    putJsonArray("content") { addJsonObject { put("type", "output_text"); put("text", text) } }
                }
            }
            (message["tool_calls"] as? JsonArray)?.forEach {
                val call = it.jsonObject
                val function = call.getValue("function").jsonObject
                addJsonObject {
                    put("type", "function_call")
                    put("call_id", call.requireStr("id"))
                    put("name", function.requireStr("name"))
                    put("arguments", function.requireStr("arguments"))
                }
            }
        }
    }
}

private class ChatStream {
    private val metadata = mutableMapOf<String, JsonElement>()
    private var finish: String? = null
    private val text = StringBuilder()
    private val refusal = StringBuilder()
    private val calls = sortedMapOf<Int, Call>()

    private class Call {
        var id: String? = null
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    fun add(chunk: JsonObject) {
        for (field in listOf("id", "model", "usage")) chunk[field]?.let { metadata[field] = it }
        for (choice in chunk.items("choices")) {
            require(choice.str("index") == "0" && finish == null) { "Expected a single Chat choice" }
            finish = choice.str("finish_reason")
            val delta = choice.getValue("delta").jsonObject
            delta.str("content")?.let(text::append)
            delta.str("refusal")?.let(refusal::append)
            (delta["tool_calls"] as? JsonArray)?.forEach { element ->
                val item = element.jsonObject
                val call = calls.getOrPut(item.getValue("index").jsonPrimitive.int) { Call() }
                item.str("id")?.let { call.id = it }
                (item["function"] as? JsonObject)?.let {
                    it.str("name")?.let(call.name::append)
                    it.str("arguments")?.let(call.arguments::append)
                }
            }
        }
    }

    fun result() = response(JsonObject(metadata), buildJsonObject {
        if (text.isNotEmpty()) put("content", text.toString())
        if (refusal.isNotEmpty()) put("refusal", refusal.toString())
        putJsonArray("tool_calls") {
            for (call in calls.values) addJsonObject {
                put("id", requireNotNull(call.id))
                putJsonObject("function") {
                    put("name", call.name.toString())
                    put("arguments", call.arguments.toString())
                }
            }
        }
    }, finish)
}
