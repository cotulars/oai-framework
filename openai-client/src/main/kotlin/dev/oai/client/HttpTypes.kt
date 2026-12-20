package dev.oai.client

import kotlinx.serialization.json.*
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

data class RequestOptions(
    val headers: Map<String, String> = emptyMap(),
    val timeoutMillis: Long? = null,
    val maxRetries: Int? = null,
    val admin: Boolean = false,
) {
    init {
        require(timeoutMillis == null || timeoutMillis > 0)
        require(maxRetries == null || maxRetries >= 0)
    }

    override fun toString(): String =
        "RequestOptions(timeoutMillis=$timeoutMillis, maxRetries=$maxRetries, admin=$admin)"
}

class FilePart(
    val name: String,
    val filename: String?,
    val bytes: ByteArray,
    val contentType: String = "application/octet-stream",
)

class ApiResponse(
    val status: Int,
    val headers: Map<String, List<String>>,
    val bytes: ByteArray,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    val requestId: String? get() = header("x-request-id")
    fun text(): String = bytes.decodeToString()
    fun json(): JsonElement = if (bytes.isEmpty()) JsonNull else Json.parseToJsonElement(text())
}

sealed class OpenAIException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class ConnectionException(cause: IOException) : OpenAIException("Connection to OpenAI failed", cause)
class RequestTimeoutException(cause: IOException) : OpenAIException("OpenAI request timed out", cause)

sealed class ApiException(val response: ApiResponse) : OpenAIException("OpenAI HTTP ${response.status}") {
    val status: Int get() = response.status
    val requestId: String? get() = response.requestId
    val error: JsonObject? by lazy {
        val objectValue = try { response.json() as? JsonObject } catch (_: IllegalArgumentException) { null }
        objectValue?.get("error") as? JsonObject ?: objectValue
    }
    val code: String? get() = (error?.get("code") as? JsonPrimitive)?.contentOrNull
    val type: String? get() = (error?.get("type") as? JsonPrimitive)?.contentOrNull
    val param: String? get() = (error?.get("param") as? JsonPrimitive)?.contentOrNull
    val detail: String? get() = (error?.get("message") as? JsonPrimitive)?.contentOrNull
        ?: (error?.get("detail") as? JsonPrimitive)?.contentOrNull

    class BadRequest(response: ApiResponse) : ApiException(response)
    class Authentication(response: ApiResponse) : ApiException(response)
    class PermissionDenied(response: ApiResponse) : ApiException(response)
    class NotFound(response: ApiResponse) : ApiException(response)
    class Conflict(response: ApiResponse) : ApiException(response)
    class UnprocessableEntity(response: ApiResponse) : ApiException(response)
    class RateLimit(response: ApiResponse) : ApiException(response)
    class ServerError(response: ApiResponse) : ApiException(response)
    class Other(response: ApiResponse) : ApiException(response)
}

internal fun ApiResponse.exception() = when (status) {
    400 -> ApiException.BadRequest(this)
    401 -> ApiException.Authentication(this)
    403 -> ApiException.PermissionDenied(this)
    404 -> ApiException.NotFound(this)
    409 -> ApiException.Conflict(this)
    422 -> ApiException.UnprocessableEntity(this)
    429 -> ApiException.RateLimit(this)
    in 500..599 -> ApiException.ServerError(this)
    else -> ApiException.Other(this)
}

internal fun backoffMillis(attempt: Int): Long =
    ((500L shl attempt.coerceAtMost(4)) * Random.nextDouble(0.75, 1.0)).toLong()

/** Suggested delay in milliseconds for a zero-based retry attempt, or null to stop. */
fun ApiResponse.retryDelay(attempt: Int): Long? {
    require(attempt >= 0)
    val retry = when (header("x-should-retry")) {
        "true" -> true
        "false" -> false
        else -> status == 408 || status == 409 || status == 429 || status >= 500
    }
    if (!retry) return null
    val delay = header("retry-after-ms")?.toDoubleOrNull()
        ?: header("retry-after")?.let { value ->
            value.toDoubleOrNull()?.times(1000.0) ?: try {
                val date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                (date.toInstant().toEpochMilli() - System.currentTimeMillis()).toDouble()
            } catch (_: java.time.DateTimeException) {
                null
            }
        }
    return when {
        delay == null || !delay.isFinite() || delay <= 0 -> backoffMillis(attempt)
        delay > 120_000 -> null
        else -> delay.toLong()
    }
}
