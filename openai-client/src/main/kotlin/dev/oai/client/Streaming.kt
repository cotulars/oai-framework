package dev.oai.client

import io.ktor.utils.io.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream

data class ServerEvent(val data: String, val event: String?, val id: String?, val requestId: String?) {
    fun json(): JsonElement {
        val result = Json.parseToJsonElement(data)
        if (result is JsonObject && result["error"] != null && result["error"] != JsonNull &&
            (event == null || event == "error") &&
            (result["type"] == null || result["type"] == JsonPrimitive("error"))
        ) {
            throw StreamException(this)
        }
        return result
    }
}

class StreamException(val event: ServerEvent) : OpenAIException("OpenAI stream error") {
    val requestId: String? get() = event.requestId
}

// Split at ASCII line endings before decoding, so UTF-8 characters and CRLF may span reads.
internal suspend fun readEvents(channel: ByteReadChannel, requestId: String?, emit: suspend (ServerEvent) -> Unit) {
    val buffer = ByteArray(8192)
    val line = ByteArrayOutputStream()
    val data = StringBuilder()
    var event: String? = null
    var id: String? = null
    var skipLf = false
    var firstLine = true
    var size = 0
    while (true) {
        val count = channel.readAvailable(buffer)
        if (count < 0) return // SSE discards an event that has no terminating blank line.
        for (i in 0 until count) {
            val byte = buffer[i].toInt()
            if (skipLf && byte == 10) {
                skipLf = false
                continue
            }
            skipLf = byte == 13
            check(++size <= 64 * 1024 * 1024) { "SSE event exceeds 64 MiB" }
            if (byte != 10 && byte != 13) {
                line.write(byte)
                continue
            }
            val text = line.toString(Charsets.UTF_8).let { if (firstLine) it.removePrefix("\uFEFF") else it }
            firstLine = false
            line.reset()
            if (text.isEmpty()) {
                if (data.isNotEmpty()) {
                    data.setLength(data.length - 1)
                    val payload = data.toString()
                    if (payload == "[DONE]") return
                    emit(ServerEvent(payload, event, id, requestId))
                }
                data.setLength(0)
                event = null
                size = 0
            } else {
                val value = text.substringAfter(':', "").removePrefix(" ")
                when (text.substringBefore(':')) {
                    "data" -> data.append(value).append('\n')
                    "event" -> event = value
                    "id" -> if ('\u0000' !in value) id = value
                }
            }
        }
    }
}

enum class Pagination { NONE, CURSOR, CONVERSATION, NEXT_CURSOR, TOKEN }

/** Cold stream of entire pages, including metadata. No prefetch, so take(1) needs only one request. */
fun OpenAIClient.pages(
    method: String, path: String, body: JsonElement? = null, query: JsonObject? = null,
    options: RequestOptions = RequestOptions(), files: List<FilePart>? = null,
    pagination: Pagination = Pagination.CURSOR,
): Flow<JsonObject> = flow {
    val key = if (pagination == Pagination.TOKEN) "page" else "after"
    var params = query ?: JsonObject(emptyMap())
    val seen = mutableSetOf<JsonElement>()
    params[key]?.let { seen.add(it) }
    while (true) {
        val page = request(method, path, body, params, options, files).json().jsonObject
        emit(page)
        if (page["has_more"] == JsonPrimitive(false)) break
        val items = page["data"] as? JsonArray
        val next = when (pagination) {
            Pagination.NONE -> null
            Pagination.CURSOR -> (items?.lastOrNull() as? JsonObject)?.get("id")
            Pagination.CONVERSATION -> page["last_id"]
            Pagination.NEXT_CURSOR -> page["next"]
            Pagination.TOKEN -> page["next"] ?: page["next_page"]
        }
        if (next !is JsonPrimitive || next.contentOrNull.isNullOrEmpty()) break
        check(seen.add(next)) { "API returned a repeated pagination cursor" }
        params = JsonObject(params + (key to next))
    }
}
