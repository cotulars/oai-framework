package dev.oai.client.chatgpt

import dev.oai.client.OpenAIClient
import dev.oai.client.RequestOptions
import dev.oai.client.ResponsesEvent
import dev.oai.client.ServerEvent
import dev.oai.client.connect
import dev.oai.client.finalResponse
import dev.oai.client.models.CreateResponse
import dev.oai.client.models.Response
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.*
import java.io.IOException

/** Show [displayName] in the picker and send [slug] as the model. */
data class ChatGPTModel(val slug: String, val displayName: String)

/** A terminal stream error or premature EOF. Request IDs are available on HTTP streams. */
class ChatGPTStreamException internal constructor(
    val type: String,
    val requestId: String?,
    val event: JsonObject?,
) : RuntimeException("ChatGPT response did not complete") {
    val error: JsonObject? = (event?.get("response") as? JsonObject)?.get("error") as? JsonObject
        ?: event?.get("error") as? JsonObject ?: event
    val code: String? get() = error?.string("code")
    val param: String? get() = error?.string("param")
}

/**
 * Account-bound access to the ChatGPT model catalog and Responses API.
 * No raw credentials, arbitrary endpoints, API-key fallback, or automatic inference retries.
 */
class ChatGPTSession internal constructor(
    val account: ChatGPTAccount,
    private val api: OpenAIClient,
    private val accessToken: suspend () -> String,
    private val logout: suspend () -> ChatGPTSignOut,
) {
    companion object {
        const val MANAGE_USAGE_URL = "https://chatgpt.com/settings/usage"
    }

    private suspend fun options(accept: String) = RequestOptions(headers = mapOf(
        "Authorization" to "Bearer " + accessToken(), "Accept" to accept,
    ), maxRetries = 0)

    /** Fetch visible choices in server order for this registration. */
    suspend fun models(): List<ChatGPTModel> {
        val body = api.request("GET", "/models", options = options("application/json")).json().jsonObject
        return body.getValue("models").jsonArray.mapNotNull {
            val model = it.jsonObject
            if (model.string("visibility") != "list") return@mapNotNull null
            val slug = model.string("slug") ?: return@mapNotNull null
            ChatGPTModel(slug, model.string("display_name") ?: slug)
        }
    }

    suspend fun respond(model: String, input: String): Response = stream(model, input).finalResponse()
    suspend fun respond(request: CreateResponse): Response = respond(request.json)
    suspend fun respond(request: JsonObject): Response = stream(request).finalResponse()

    fun stream(model: String, input: String): Flow<ResponsesEvent> = stream(textInput(model, input))

    fun stream(request: CreateResponse): Flow<ResponsesEvent> = stream(request.json)

    /** Collect once per request. A normal return always includes a response.completed event. */
    fun stream(request: JsonObject): Flow<ResponsesEvent> = flow {
        val body = planRequest(request)
        var requestId: String? = null
        var completed = false
        api.stream("POST", "/responses", body, options = options("text/event-stream")).catch { failure ->
            if (failure is IOException) throw ChatGPTStreamException("stream_interrupted", requestId, null)
            throw failure
        }.takeWhile { frame ->
            requestId = frame.requestId
            val event = frame.checkedEvent()
            emit(event)
            completed = event is ResponsesEvent.Completed
            return@takeWhile !completed
        }.collect {}
        if (!completed) throw ChatGPTStreamException("stream_interrupted", requestId, null)
    }

    /** One connection for sequential turns. Close it when the conversation ends. */
    suspend fun connectResponses(): ChatGPTResponsesSocket {
        val socket = api.responses.connect(headers = mapOf("Authorization" to "Bearer " + accessToken()))
        return ChatGPTResponsesSocket(socket) { accessToken() }
    }

    suspend fun signOut(): ChatGPTSignOut = logout()
}

internal fun textInput(model: String, input: String) = buildJsonObject {
    put("model", model)
    put("input", input)
}

private fun ServerEvent.checkedEvent(): ResponsesEvent {
    val raw = try {
        Json.parseToJsonElement(data) as? JsonObject
    } catch (_: IllegalArgumentException) { null }
        ?: throw ChatGPTStreamException("invalid_event", requestId, null)
    val body = if ("type" !in raw && event != null) JsonObject(raw + ("type" to JsonPrimitive(event))) else raw
    return body.checkedEvent(requestId)
}

internal fun JsonObject.checkedEvent(requestId: String?): ResponsesEvent {
    val type = string("type")
    if (type in setOf("response.failed", "response.incomplete", "response.cancelled", "error") ||
        this["error"] is JsonObject) {
        throw ChatGPTStreamException(type ?: "error", requestId, this)
    }
    if (type == null || type == "response.completed" && this["response"] !is JsonObject ||
        type == "response.output_text.delta" && (this["delta"] as? JsonPrimitive)?.isString != true) {
        throw ChatGPTStreamException("invalid_event", requestId, this)
    }
    return ResponsesEvent.parse(this)
}

private val unsupportedFields = setOf(
    "background", "background_options", "conversation", "max_output_tokens", "max_tool_calls",
    "metadata", "moderation", "multi_agent", "previous_response_id", "prompt", "prompt_cache_retention",
    "safety_identifier", "temperature", "top_logprobs", "top_p", "truncation", "user",
)

private fun checkTool(tool: JsonObject, topLevel: Boolean) {
    when (val type = tool.string("type")) {
        "namespace" -> tool.getValue("tools").jsonArray.forEach { checkTool(it.jsonObject, false) }
        "function", "custom" -> require(!topLevel) { "Put local tools in a namespace or an additional_tools item" }
        "web_search", "web_search_preview" -> Unit
        else -> throw IllegalArgumentException("Unsupported ChatGPT plan tool: " + type)
    }
}

private fun checkInput(item: JsonObject) {
    require(item.string("role") != "system") { "Use instructions or a developer message" }
    when (item.string("type")) {
        "input_audio", "input_video", "input_video_reference", "content_part_buffer_reference" ->
            throw IllegalArgumentException("Audio and video inputs require a project API key")
        "additional_tools" -> item.getValue("tools").jsonArray.forEach { checkTool(it.jsonObject, false) }
    }
    for (key in listOf("content", "output")) {
        (item[key] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach(::checkInput)
    }
}

internal fun planRequest(request: JsonObject): JsonObject {
    val invalid = request.keys.intersect(unsupportedFields)
    require(invalid.isEmpty()) { "Unsupported ChatGPT plan fields: " + invalid.joinToString() }
    require(request.string("model") != null) { "Choose a ChatGPT model" }
    val input = when (val value = request["input"]) {
        is JsonArray -> value
        is JsonPrimitive if value.isString -> buildJsonArray {
            addJsonObject { put("role", "user"); put("content", value) }
        }
        else -> throw IllegalArgumentException("Supply text or a list of input items")
    }
    input.forEach { checkInput(it.jsonObject) }
    request["tools"]?.jsonArray?.forEach { checkTool(it.jsonObject, true) }
    return buildJsonObject {
        request.forEach { (key, value) -> put(key, value) }
        put("input", input)
        put("store", false)
        put("stream", true)
    }
}
