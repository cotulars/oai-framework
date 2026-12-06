package dev.oai.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.util.TreeMap
import java.util.concurrent.TimeUnit

/** Owned, reusable client. Close after all requests and sessions have finished. */
class OpenAIClient(
    apiKey: String = System.getenv("OPENAI_API_KEY").orEmpty(),
    baseUrl: String = System.getenv("OPENAI_BASE_URL") ?: "https://api.openai.com/v1",
    organization: String? = System.getenv("OPENAI_ORG_ID"),
    project: String? = System.getenv("OPENAI_PROJECT_ID"),
    val timeoutMillis: Long = 600_000,
    val maxRetries: Int = 2,
    defaultHeaders: Map<String, String> = emptyMap(),
    private val adminApiKey: String? = System.getenv("OPENAI_ADMIN_KEY"),
) : OpenAIResources, AutoCloseable {
    val baseUrl: String = baseUrl.trimEnd('/')

    init {
        val uri = URI(this.baseUrl)
        require(uri.scheme in listOf("http", "https") && uri.host != null &&
            uri.userInfo == null && uri.query == null && uri.fragment == null) {
            "Expected an HTTP(S) base URL without credentials, query, or fragment"
        }
        require(timeoutMillis > 0 && maxRetries >= 0)
    }

    internal val headers: Map<String, String> = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply {
        put("User-Agent", "oai-framework-kotlin/0.1")
        if (apiKey.isNotBlank()) put("Authorization", "Bearer $apiKey")
        if (organization != null) put("OpenAI-Organization", organization)
        if (project != null) put("OpenAI-Project", project)
        putAll(defaultHeaders)
    }

    internal val sockets = SocketRegistry()
    internal val socketHttp = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    private val http = HttpClient(OkHttp) {
        followRedirects = false
        engine {
            config {
                retryOnConnectionFailure(false)
                followRedirects(false)
                // OkHttp retries 503 + Retry-After: 0 even with connection retries disabled.
                // Preserve the numeric delay while leaving retries to the SDK policy.
                addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    if (response.code == 503 && response.header("Retry-After")?.toIntOrNull() == 0) {
                        response.newBuilder().header("Retry-After", "0.0").build()
                    } else response
                }
            }
        }
        install(HttpTimeout)
    }

    override fun close() {
        sockets.close()
        socketHttp.dispatcher.cancelAll()
        socketHttp.connectionPool.evictAll()
        socketHttp.dispatcher.executorService.shutdown()
        http.close()
    }

    /** Raw HTTP access, including headers, request ID, and binary content. */
    suspend fun request(
        method: String, path: String, body: JsonElement? = null, query: JsonObject? = null,
        options: RequestOptions = RequestOptions(), files: List<FilePart>? = null,
    ): ApiResponse = execute(method, path, body, query, options, files) { response -> response.buffered() }

    /** Cold SSE stream. The caller selects streaming in the request body or query. */
    fun stream(
        method: String, path: String, body: JsonElement? = null, query: JsonObject? = null,
        options: RequestOptions = RequestOptions(), files: List<FilePart>? = null,
    ): Flow<ServerEvent> = flow {
        execute(method, path, body, query, options, files) { response ->
            readEvents(response.bodyAsChannel(), response.headers["x-request-id"]) { emit(it) }
        }
    }

    internal fun subscribe(
        path: String, options: RequestOptions, onOpen: suspend () -> Unit,
    ): Flow<ServerEvent> = flow {
        execute("GET", path, null, null, options, null) { response ->
            onOpen()
            readEvents(response.bodyAsChannel(), response.headers["x-request-id"]) { emit(it) }
        }
    }

    /** Stream a large download without buffering it in memory. */
    fun bytes(
        method: String, path: String, body: JsonElement? = null, query: JsonObject? = null,
        options: RequestOptions = RequestOptions(), files: List<FilePart>? = null,
    ): Flow<ByteArray> = flow {
        execute(method, path, body, query, options, files) { response ->
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(8192)
            while (true) {
                val n = channel.readAvailable(buffer)
                if (n < 0) break
                if (n > 0) emit(buffer.copyOf(n))
            }
        }
    }

    private suspend fun <T> execute(
        method: String, path: String, body: JsonElement?, query: JsonObject?,
        options: RequestOptions, files: List<FilePart>?, read: suspend (HttpResponse) -> T,
    ): T {
        require(!path.startsWith("//") && !path.contains("://") && path.none { it in "?#\\" || it.isISOControl() })
        val endpoint = "$baseUrl/${path.trimStart('/')}"
        val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply {
            putAll(this@OpenAIClient.headers)
            if (options.admin && !adminApiKey.isNullOrBlank()) put("Authorization", "Bearer $adminApiKey")
            putAll(options.headers)
        }
        require(!headers["Authorization"].isNullOrBlank()) { "OpenAI API key required" }
        val limit = options.maxRetries ?: maxRetries
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            var started = false
            val wait = try {
                val statement = http.prepareRequest(endpoint) {
                    this.method = HttpMethod.parse(method.uppercase())
                    timeout {
                        socketTimeoutMillis = options.timeoutMillis ?: timeoutMillis
                        connectTimeoutMillis = minOf(5000, options.timeoutMillis ?: timeoutMillis)
                    }
                    headers.forEach { (key, value) ->
                        if (!(files != null && key.equals("Content-Type", true))) header(key, value)
                    }
                    query?.forEach { (key, value) -> flatten(key, value) { k, v -> parameter(k, v) } }
                    when {
                        files != null -> setBody(multipart(body, files))
                        body != null -> {
                            if (!headers.containsKey("Content-Type")) contentType(ContentType.Application.Json)
                            setBody(if (headers["Content-Type"] == "application/sdp") body.jsonPrimitive.content else body.toString())
                        }
                    }
                }
                return statement.execute { response ->
                    if (response.status.value !in 200..299) throw response.buffered().exception()
                    // Never replay a successful request, even if decoding, streaming or the caller fails.
                    started = true
                    read(response)
                }
            } catch (e: ApiException) {
                if (started || attempt >= limit) throw e
                e.response.retryDelay(attempt) ?: throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (started) throw e
                if (attempt >= limit) {
                    if (e is HttpRequestTimeoutException || e is SocketTimeoutException) throw RequestTimeoutException(e)
                    throw ConnectionException(e)
                }
                backoffMillis(attempt)
            }
            delay(wait)
            attempt++
        }
    }
}

private suspend fun HttpResponse.buffered() =
    ApiResponse(status.value, headers.entries().associate { it.key to it.value }, bodyAsBytes())

internal fun pathSegment(value: String): String {
    require(value.isNotEmpty() && value != "." && value != "..") { "Invalid path segment" }
    return URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
}

private fun flatten(name: String, value: JsonElement, append: (String, String) -> Unit) {
    when (value) {
        JsonNull -> Unit
        is JsonPrimitive -> append(name, value.content)
        is JsonObject -> value.forEach { (key, item) -> flatten("$name[$key]", item, append) }
        is JsonArray -> value.forEach { flatten(if (name.endsWith("[]")) name else "$name[]", it, append) }
    }
}

private fun multipart(body: JsonElement?, files: List<FilePart>) = MultiPartFormDataContent(formData {
    body?.jsonObject?.forEach { (name, value) ->
        flatten(name, value) { key, field -> append(checkName(key), field) }
    }
    files.forEach { file ->
        val partHeaders = Headers.build {
            append(HttpHeaders.ContentType, file.contentType)
            file.filename?.let { filename ->
                val safe = filename.replace("\\", "\\\\").replace("\"", "%22").replace("\r", "%0D").replace("\n", "%0A")
                append(HttpHeaders.ContentDisposition, "filename=\"$safe\"")
            }
        }
        append(checkName(file.name), file.bytes, partHeaders)
    }
})

private fun checkName(value: String): String {
    require(value.none { it.isISOControl() || it == '"' || it == '\\' }) { "Invalid multipart field name" }
    return value
}
