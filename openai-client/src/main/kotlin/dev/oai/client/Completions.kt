package dev.oai.client

import dev.oai.client.models.CreateChatCompletionResponse
import dev.oai.client.models.CreateChatCompletionStreamResponse
import dev.oai.client.models.EditImageBodyJsonParam
import dev.oai.client.models.ImagesResponse
import dev.oai.client.models.Response
import dev.oai.client.models.ResponseStreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*

/** The request ID can be passed to the next JSON edit when the project supports stored edits. */
class ImageEditResult(val response: ImagesResponse, val requestId: String?)

suspend fun ImagesResource.editWithRequestId(
    body: EditImageBodyJsonParam, options: RequestOptions = RequestOptions(),
): ImageEditResult {
    require(body.stream != true) { "Use editStream for streamed edits" }
    val response = client.request("POST", "/images/edits", body.json, options = options)
    return ImageEditResult(ImagesResponse(response.json().jsonObject), response.requestId)
}

private fun textRequest(model: String, input: String) = buildJsonObject {
    put("model", model)
    put("input", input)
}

suspend fun ResponsesResource.create(
    model: String, input: String, options: RequestOptions = RequestOptions(),
): Response = create(textRequest(model, input), options = options)

fun ResponsesResource.stream(
    model: String, input: String, options: RequestOptions = RequestOptions(),
): Flow<ResponsesEvent> = stream(textRequest(model, input), options = options)
    .map { ResponsesEvent.parse(it.json.jsonObject) }

private fun Response.parts(): Sequence<JsonObject> =
    (json["output"] as? JsonArray).orEmpty().asSequence()
        .filterIsInstance<JsonObject>().filter { it["type"] == JsonPrimitive("message") }
        .flatMap { (it["content"] as? JsonArray).orEmpty() }.filterIsInstance<JsonObject>()

internal fun collectText(response: Response): String =
    response.parts().filter { it["type"] == JsonPrimitive("output_text") }
        .joinToString("") { it["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }

@JvmName("finalResponseFromSchemaEvents")
suspend fun Flow<ResponseStreamEvent>.finalResponse(): Response =
    map { ResponsesEvent.parse(it.json) }.finalResponse()

/** A Responses stream carries the authoritative response in the final event. */
suspend fun Flow<ResponsesEvent>.finalResponse(): Response {
    var final: Response? = null
    collect { event ->
        when (event) {
            is ResponsesEvent.Completed -> final = Response(event.response)
            is ResponsesEvent.Incomplete -> final = Response(event.response)
            is ResponsesEvent.Failed -> final = Response(event.response)
            is ResponsesEvent.Error -> throw StreamException(ServerEvent(event.raw.toString(), event.type, null, null))
            else -> Unit
        }
    }
    return final ?: throw IncompleteOutputException("Stream ended without a terminal event")
}

suspend fun <T> ResponsesResource.parse(
    body: JsonObject, serializer: KSerializer<T>, schema: JsonObject = strictSchema(serializer),
    name: String = "result", options: RequestOptions = RequestOptions(),
): ParsedOutput<T, Response> {
    val format = JsonObject(strictFormat(name, schema) + ("type" to JsonPrimitive("json_schema")))
    val text = JsonObject((body["text"] as? JsonObject).orEmpty() + ("format" to format))
    val response = create(JsonObject(body + ("text" to text) - "stream"), options = options)
    return ParsedOutput(response.parseOutput(serializer), response)
}

fun <T> Response.parseOutput(serializer: KSerializer<T>): T {
    val status = json["status"]?.jsonPrimitive?.contentOrNull
    if (status != null && status != "completed") throw IncompleteOutputException(status)
    parts().firstOrNull { it["type"] == JsonPrimitive("refusal") }?.let {
        throw OutputRefusedException(it["refusal"]?.jsonPrimitive?.contentOrNull.orEmpty())
    }
    return Json.decodeFromString(serializer, outputText)
}

private fun chatRequest(model: String, input: String) = buildJsonObject {
    put("model", model)
    putJsonArray("messages") {
        addJsonObject { put("role", "user"); put("content", input) }
    }
}

suspend fun ChatCompletionsResource.create(
    model: String, input: String, options: RequestOptions = RequestOptions(),
): CreateChatCompletionResponse = create(chatRequest(model, input), options = options)

fun ChatCompletionsResource.stream(
    model: String, input: String, options: RequestOptions = RequestOptions(),
): Flow<CreateChatCompletionStreamResponse> = stream(chatRequest(model, input), options = options)

suspend fun <T> ChatCompletionsResource.parse(
    body: JsonObject, serializer: KSerializer<T>, schema: JsonObject = strictSchema(serializer),
    name: String = "result", options: RequestOptions = RequestOptions(),
): ParsedOutput<List<T>, CreateChatCompletionResponse> {
    val format = buildJsonObject {
        put("type", "json_schema")
        put("json_schema", strictFormat(name, schema))
    }
    val response = create(JsonObject(body + ("response_format" to format) - "stream"), options = options)
    return ParsedOutput(response.parseOutputs(serializer), response)
}

fun <T> CreateChatCompletionResponse.parseOutputs(serializer: KSerializer<T>): List<T> =
    json.getValue("choices").jsonArray.map { choice ->
        val reason = choice.jsonObject.getValue("finish_reason").jsonPrimitive.content
        if (reason != "stop") throw IncompleteOutputException(reason)
        val message = choice.jsonObject.getValue("message").jsonObject
        message["refusal"]?.jsonPrimitive?.contentOrNull?.let { throw OutputRefusedException(it) }
        Json.decodeFromString(serializer, message.getValue("content").jsonPrimitive.content)
    }

/** Merge interleaved choices, function arguments and usage from a Chat Completions SSE stream. */
suspend fun Flow<CreateChatCompletionStreamResponse>.finalCompletion(): CreateChatCompletionResponse {
    val state = ChatState()
    collect(state::apply)
    return state.snapshot(final = true)
}

internal class ChatState {
    private val choices = sortedMapOf<Int, ChatDelta>()
    private val metadata = mutableMapOf<String, JsonElement>()

    fun apply(chunk: CreateChatCompletionStreamResponse) {
        metadata.putAll(chunk.json - "choices")
        for (item in chunk.json.getValue("choices").jsonArray) {
            val fields = item.jsonObject
            val index = fields.getValue("index").jsonPrimitive.int
            val delta = fields["delta"] ?: JsonObject(emptyMap())
            choices.getOrPut(index) { ChatDelta() }.merge(fields - "delta" + ("message" to delta))
        }
    }

    fun snapshot(final: Boolean = false): CreateChatCompletionResponse {
        val result = choices.values.map { it.snapshot() }
        if (final && (result.isEmpty() || result.any { it["finish_reason"]?.jsonPrimitive?.contentOrNull == null })) {
            throw IncompleteOutputException("Stream ended before all choices finished")
        }
        val fields = metadata + ("object" to JsonPrimitive("chat.completion")) + ("choices" to JsonArray(result))
        return CreateChatCompletionResponse(JsonObject(fields))
    }
}

private class ChatDelta {
    private val single = mutableMapOf<String, JsonElement>()
    private val strings = mutableMapOf<String, StringBuilder>()
    private val objects = mutableMapOf<String, ChatDelta>()
    private val arrays = mutableMapOf<String, MutableList<JsonElement>>()
    private val tools = sortedMapOf<Int, ChatDelta>()

    fun merge(fields: Map<String, JsonElement>) {
        for ((key, value) in fields) {
            when {
                value == JsonNull -> single.putIfAbsent(key, value)
                key == "tool_calls" && value is JsonArray -> value.forEach {
                    val index = it.jsonObject.getValue("index").jsonPrimitive.int
                    tools.getOrPut(index) { ChatDelta() }.merge(it.jsonObject - "index")
                }
                value is JsonObject -> objects.getOrPut(key) { ChatDelta() }.merge(value)
                value is JsonArray -> arrays.getOrPut(key) { mutableListOf() }.addAll(value)
                value is JsonPrimitive && value.isString && key in fragments ->
                    strings.getOrPut(key) { StringBuilder() }.append(value.content)
                else -> single[key] = value
            }
        }
    }

    fun snapshot(): JsonObject = buildJsonObject {
        single.forEach { (k, v) -> put(k, v) }
        strings.forEach { (k, v) -> put(k, v.toString()) }
        objects.forEach { (k, v) -> put(k, v.snapshot()) }
        arrays.forEach { (k, v) -> put(k, JsonArray(v.toList())) }
        if (tools.isNotEmpty()) put("tool_calls", JsonArray(tools.values.map { it.snapshot() }))
    }

    companion object {
        private val fragments = setOf("content", "refusal", "name", "arguments", "reasoning_content", "data", "transcript")
    }
}

suspend fun <T> BetaChatCompletionsResource.parse(
    body: JsonObject, serializer: KSerializer<T>, schema: JsonObject = strictSchema(serializer),
    name: String = "result", options: RequestOptions = RequestOptions(),
): ParsedOutput<List<T>, CreateChatCompletionResponse> =
    client.chat.completions.parse(body, serializer, schema, name, options)
