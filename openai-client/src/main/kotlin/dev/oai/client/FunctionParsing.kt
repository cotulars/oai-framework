package dev.oai.client

import dev.oai.client.models.CreateChatCompletionResponse
import dev.oai.client.models.Response
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*

/** A strict function schema and its Kotlin argument decoder. Parsing never executes a tool. */
class FunctionSpec<T>(
    val name: String,
    val serializer: KSerializer<T>,
    val description: String? = null,
    val schema: JsonObject = strictSchema(serializer),
) {
    init { require(name.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) }

    private val definition = buildJsonObject {
        put("name", name)
        description?.let { put("description", it) }
        put("parameters", schema)
        put("strict", true)
    }

    fun responsesTool(): JsonObject = JsonObject(definition + ("type" to JsonPrimitive("function")))

    fun chatTool(): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", definition)
    }

    internal fun parse(callId: String, arguments: String, choiceIndex: Int?): ParsedCall<T> =
        ParsedCall(this, callId, Json.decodeFromString(serializer, arguments), choiceIndex)
}

class ParsedCall<T> internal constructor(
    val function: FunctionSpec<T>,
    val callId: String,
    val arguments: T,
    val choiceIndex: Int?,
) {
    /** Recover the typed arguments when processing a heterogeneous list of calls. */
    @Suppress("UNCHECKED_CAST")
    fun <A> argumentsFor(spec: FunctionSpec<A>): A {
        require(function === spec) { "Function does not match call" }
        return arguments as A
    }
}

private fun List<FunctionSpec<*>>.byName() = associateBy { it.name }.also {
    require(it.size == size) { "Duplicate function name" }
}

private fun JsonObject.requestTools(tools: List<FunctionSpec<*>>, chat: Boolean): JsonObject {
    val existing = this["tools"]?.jsonArray.orEmpty()
    require(existing.none { it.jsonObject["type"] == JsonPrimitive("function") }) {
        "Declare functions through FunctionSpec when using automatic argument parsing"
    }
    val definitions = tools.byName().values.map { if (chat) it.chatTool() else it.responsesTool() }
    return JsonObject(this - "stream" + ("tools" to JsonArray(existing + definitions)))
}

suspend fun ResponsesResource.parse(
    body: JsonObject, tools: List<FunctionSpec<*>>, options: RequestOptions = RequestOptions(),
): ParsedOutput<List<ParsedCall<*>>, Response> {
    val response = create(body.requestTools(tools, chat = false), options = options)
    return ParsedOutput(response.parseCalls(tools), response)
}

fun Response.parseCalls(tools: List<FunctionSpec<*>>): List<ParsedCall<*>> {
    val functions = tools.byName()
    val status = json["status"]?.jsonPrimitive?.contentOrNull
    if (status != null && status != "completed") throw IncompleteOutputException(status)
    return json.getValue("output").jsonArray.mapNotNull { item ->
        val call = item.jsonObject
        if (call["type"] != JsonPrimitive("function_call")) null
        else functions.getValue(call.field("name")).parse(call.field("call_id"), call.field("arguments"), null)
    }
}

suspend fun ChatCompletionsResource.parse(
    body: JsonObject, tools: List<FunctionSpec<*>>, options: RequestOptions = RequestOptions(),
): ParsedOutput<List<ParsedCall<*>>, CreateChatCompletionResponse> {
    val response = create(body.requestTools(tools, chat = true), options = options)
    return ParsedOutput(response.parseCalls(tools), response)
}

suspend fun BetaChatCompletionsResource.parse(
    body: JsonObject, tools: List<FunctionSpec<*>>, options: RequestOptions = RequestOptions(),
): ParsedOutput<List<ParsedCall<*>>, CreateChatCompletionResponse> =
    client.chat.completions.parse(body, tools, options)

fun CreateChatCompletionResponse.parseCalls(tools: List<FunctionSpec<*>>): List<ParsedCall<*>> {
    val functions = tools.byName()
    return json.getValue("choices").jsonArray.flatMap { value ->
        val choice = value.jsonObject
        val reason = choice.field("finish_reason")
        if (reason != "tool_calls" && reason != "stop") throw IncompleteOutputException(reason)
        val calls = choice.getValue("message").jsonObject["tool_calls"] as? JsonArray
        calls.orEmpty().mapNotNull { item ->
            val call = item.jsonObject
            if (call["type"] != JsonPrimitive("function")) return@mapNotNull null
            val function = call.getValue("function").jsonObject
            functions.getValue(function.field("name")).parse(
                call.field("id"), function.field("arguments"), choice.getValue("index").jsonPrimitive.int,
            )
        }
    }
}

private fun JsonObject.field(name: String) = getValue(name).jsonPrimitive.content
