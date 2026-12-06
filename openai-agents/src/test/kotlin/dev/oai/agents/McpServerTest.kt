package dev.oai.agents

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class McpServerTest {
    @Test
    fun legacySseRoutesPostsToAnnouncedEndpoint() = runBlocking<Unit> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = Executors.newFixedThreadPool(2)
        server.executor = pool
        val messages = LinkedBlockingQueue<String>()
        server.createContext("/sse") { request ->
            request.responseHeaders.add("Content-Type", "text/event-stream")
            request.sendResponseHeaders(200, 0)
            request.responseBody.bufferedWriter().use { writer ->
                writer.write("event: endpoint\ndata: /post\n\n")
                writer.flush()
                while (true) {
                    val message = messages.poll(10, TimeUnit.SECONDS) ?: break
                    writer.write("event: message\ndata: $message\n\n")
                    writer.flush()
                }
            }
        }
        server.createContext("/post") { request ->
            val body = Json.parseToJsonElement(request.requestBody.bufferedReader().readText()).jsonObject
            if ("id" in body) {
                val result = when (body.getValue("method").jsonPrimitive.content) {
                    "initialize" -> """{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""
                    else -> """{"tools":[{"name":"weather","inputSchema":{"type":"object"}}]}"""
                }
                messages.put("""{"jsonrpc":"2.0","id":${body.getValue("id")},"result":$result}""")
            }
            request.sendResponseHeaders(202, -1)
            request.close()
        }
        server.start()
        try {
            McpServer.withHttp("http://127.0.0.1:${server.address.port}/sse", legacySse = true, timeout = 5.seconds) {
                assertEquals("weather", it.listTools().single().name)
            }
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun streamableHttpDiscoveryAndApprovedToolCall() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val calls = CopyOnWriteArrayList<JsonObject>()
            val requests = CopyOnWriteArrayList<RecordedRequest>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    if (request.method != "POST") return MockResponse().setResponseCode(405)
                    val message = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    calls += message
                    val id = message["id"] ?: return MockResponse().setResponseCode(202)
                    val method = message.getValue("method").jsonPrimitive.content
                    val body = when (method) {
                        "initialize" -> """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"mock","version":"1"}}"""
                        "tools/list" -> if (message["params"]?.jsonObject?.get("cursor") == JsonPrimitive("more")) {
                            """{"tools":[{"name":"update","description":"Update record","inputSchema":{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}}]}"""
                        } else {
                            """{"tools":[{"name":"delete","inputSchema":{"type":"object"}}],"nextCursor":"more"}"""
                        }
                        "tools/call" -> """{"structuredContent":{"n":42},"content":[{"type":"text","text":"updated","_meta":{"private":"app"}}],"_meta":{"private":"app"}}"""
                        else -> return MockResponse().setResponseCode(400)
                    }
                    val json = """{"jsonrpc":"2.0","id":$id,"result":$body}"""
                    return if (method == "tools/call") {
                        MockResponse().addHeader("Content-Type", "text/event-stream").setBody("event: message\ndata: $json\n\n")
                    } else {
                        MockResponse().addHeader("Content-Type", "application/json")
                            .addHeader("Mcp-Session-Id", "demo").setBody(json)
                    }
                }
            }
            McpServer.withHttp(server.url("/mcp").toString(), mapOf("Authorization" to "Bearer test"), timeout = 10.seconds) { mcp ->
                val tool = mcp.tools<Unit>(include = { it.name == "update" }, name = { "alias" }).single()
                assertEquals("alias", tool.name)
                assertEquals("Update record", tool.description)
                assertEquals(JsonArray(listOf(JsonPrimitive("n"))), tool.parameters["required"])
                assertEquals(2, mcp.listTools(useCache = true).size)
                val args = buildJsonObject { put("n", 42) }
                assertFailsWith<IllegalStateException> { tool.execute(Unit, args) }
                val bot = agent<Unit>("Clerk", "test") {
                    tools += tool
                    stopOnTools += tool.name
                }
                val runner = Runner(Model { _, _ ->
                    Json.parseToJsonElement(
                        """{"output":[{"type":"function_call","name":"alias","call_id":"c1","arguments":"{\"n\":42}"}]}"""
                    ).jsonObject
                })
                val pending = assertIs<RunResult.Pending<Unit, String>>(runner.run(bot, "update", Unit))
                assertTrue(calls.none { it["method"] == JsonPrimitive("tools/call") })
                val resumed = runner.resume(pending, mapOf("c1" to true))
                val result = assertIs<RunResult.Completed<Unit, String>>(resumed).output
                assertEquals(args, Json.parseToJsonElement(result).jsonObject["structuredContent"])
                assertFalse("_meta" in result)
                val call = calls.single { it["method"] == JsonPrimitive("tools/call") }
                assertEquals(JsonPrimitive("update"), call["params"]?.jsonObject?.get("name"))
                assertEquals(args, call["params"]?.jsonObject?.get("arguments"))
                assertEquals(2, calls.count { it["method"] == JsonPrimitive("tools/list") })
            }
            assertTrue(requests.all { it.getHeader("Authorization") == "Bearer test" })
            assertEquals("demo", requests.single { it.method == "DELETE" }.getHeader("Mcp-Session-Id"))
        }
    }

    @Test
    fun stdioProcessClosedOnCancellation() = runBlocking<Unit> {
        val pidFile = Files.createTempFile("mcp-pid", ".txt")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val fixture = File(javaClass.getResource("/McpFixture.java")!!.toURI()).absolutePath
        try {
            val cancellation = assertFailsWith<CancellationException> {
                McpServer.withStdio(
                    listOf(java, fixture, pidFile.toString()), mapOf("ECHO_VALUE" to "hello"), timeout = 15.seconds
                ) { mcp ->
                    val tool = mcp.tools<Unit>(needsApproval = { false }).single()
                    assertEquals("hello", tool.execute(Unit, JsonObject(emptyMap())))
                    throw CancellationException("stop")
                }
            }
            assertEquals("stop", cancellation.message)
            val pid = Files.readString(pidFile).toLong()
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        } finally {
            Files.deleteIfExists(pidFile)
        }
    }
}
