package dev.oai.agents

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.HttpRequestBuilder
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Adapts an already-connected MCP client. Ownership stays with the caller. */
class McpServer(val client: Client, private val timeout: Duration = 60.seconds) {
    private val lock = Mutex()
    private var cached: List<Tool>? = null

    init {
        require(timeout.isPositive())
    }

    /** Reads all pages. A fresh listing also refreshes the optional local snapshot. */
    suspend fun listTools(useCache: Boolean = false): List<Tool> = lock.withLock {
        if (useCache) cached?.let { return it }
        val tools = withTimeout(timeout) {
            val seen = mutableSetOf<String>()
            buildList {
                var cursor: String? = null
                do {
                    val page = client.listTools(
                        ListToolsRequest(cursor?.let { PaginatedRequestParams(cursor = it) }),
                        RequestOptions(timeout = timeout)
                    )
                    addAll(page.tools)
                    cursor = page.nextCursor
                    check(cursor == null || seen.add(cursor)) { "MCP server repeated a tools/list cursor" }
                } while (cursor != null)
            }
        }
        cached = tools
        tools
    }

    suspend fun invalidateToolsCache() = lock.withLock { cached = null }

    /**
     * Snapshots the tools exposed to an agent. Approval is required unless explicitly waived.
     * Aliases affect the public tool name only. A call always uses the original MCP name.
     */
    suspend fun <C> tools(
        useCache: Boolean = false,
        include: (Tool) -> Boolean = { true },
        name: (Tool) -> String = { it.name },
        needsApproval: (Tool) -> Boolean = { true },
        render: (CallToolResult) -> String = ::renderMcpResult
    ): List<FunctionTool<C>> {
        val names = mutableSetOf<String>()
        return listTools(useCache).filter(include).map { tool ->
            val alias = name(tool)
            require(names.add(alias)) { "Duplicate MCP function name: $alias" }
            FunctionTool<C>(
                name = alias,
                description = tool.description.orEmpty(),
                parameters = McpJson.encodeToJsonElement(tool.inputSchema).jsonObject,
                strict = false,
                origin = ToolOrigin("mcp", mcpServerName = client.serverVersion?.name),
                needsApproval = needsApproval(tool)
            ) { _, arguments ->
                val request = CallToolRequest(CallToolRequestParams(tool.name, arguments))
                val result = withTimeout(timeout) { client.callTool(request, RequestOptions(timeout = timeout)) }
                render(result)
            }
        }
    }

    companion object {
        /** Launch a trusted executable without a shell. Only a small environment allowlist is inherited. */
        suspend fun <T> withStdio(
            command: List<String>,
            environment: Map<String, String> = emptyMap(),
            directory: File? = null,
            timeout: Duration = 60.seconds,
            block: suspend (McpServer) -> T
        ): T = withContext(Dispatchers.IO) {
            require(command.isNotEmpty() && timeout.isPositive())
            val builder = ProcessBuilder(command.toList()).directory(directory)
            builder.environment().apply {
                keys.retainAll(setOf("PATH", "HOME", "USER", "USERPROFILE", "SystemRoot", "TEMP", "LANG", "TMPDIR"))
                putAll(environment)
            }
            val process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                val stdio = StdioClientTransport(
                    process.inputStream.asSource().buffered(),
                    process.outputStream.asSink().buffered()
                )
                val transport = object : Transport by stdio {
                    override suspend fun close() {
                        // The SDK waits for its blocking reader even when initialization fails.
                        // End the child first so read() reaches EOF on every close path.
                        stop(process)
                        stdio.close()
                    }
                }
                connected(transport, timeout, block)
            } finally {
                stop(process)
            }
        }

        /** Connect with Streamable HTTP or, when explicitly enabled, the deprecated SSE transport. */
        @Suppress("DEPRECATION")
        suspend fun <T> withHttp(
            url: String,
            headers: Map<String, String> = emptyMap(),
            legacySse: Boolean = false,
            timeout: Duration = 60.seconds,
            block: suspend (McpServer) -> T
        ): T {
            val uri = URI(url)
            require(timeout.isPositive())
            require(uri.scheme in setOf("https", "http") && uri.host != null && uri.userInfo == null) {
                "Expected an absolute HTTP(S) MCP URL without embedded credentials"
            }
            val extra = headers.toMap()
            val configure: HttpRequestBuilder.() -> Unit = {
                extra.forEach { (key, value) -> this.headers.append(key, value) }
            }
            return HttpClient(OkHttp) {
                install(SSE)
                followRedirects = false
                engine {
                    config {
                        retryOnConnectionFailure(false)
                        followRedirects(false)
                        readTimeout(0, TimeUnit.SECONDS)
                    }
                }
            }.use { http ->
                val transport = if (legacySse) {
                    io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport(http, url, requestBuilder = configure)
                } else {
                    StreamableHttpClientTransport(http, url, requestBuilder = configure)
                }
                connected(transport, timeout, block)
            }
        }

        private suspend fun <T> connected(
            transport: Transport,
            timeout: Duration,
            block: suspend (McpServer) -> T
        ): T {
            val client = Client(Implementation(name = "oai-framework", version = "0.1.0"))
            try {
                withTimeout(timeout) { client.connect(transport) }
                return coroutineScope { block(McpServer(client, timeout)) }
            } finally {
                withContext(NonCancellable) {
                    // A session DELETE is best effort. A broken server must not mask the run result.
                    if (transport is StreamableHttpClientTransport) {
                        try {
                            withTimeout(minOf(timeout, 5.seconds)) { transport.terminateSession() }
                        } catch (_: Exception) {
                            // Local disposal still proceeds.
                        }
                    }
                    client.close()
                }
            }
        }

        private fun stop(process: Process) {
            if (!process.isAlive) return
            val children = process.descendants().use { it.toList() }
            children.forEach { it.destroy() }
            process.toHandle().destroy()
            if (!process.waitFor(1, TimeUnit.SECONDS)) process.toHandle().destroyForcibly()
            children.filter { it.isAlive }.forEach { it.destroyForcibly() }
            process.waitFor(1, TimeUnit.SECONDS)
        }
    }
}

private fun renderMcpResult(result: CallToolResult): String {
    val text = result.content.singleOrNull() as? TextContent
    if (text != null && result.structuredContent == null && result.isError != true) return text.text
    val json = McpJson.encodeToJsonElement(result.copy(meta = null)).jsonObject
    val blocks = json.getValue("content").jsonArray.map { JsonObject(it.jsonObject - "_meta") }
    return JsonObject(json + ("content" to JsonArray(blocks))).toString()
}
