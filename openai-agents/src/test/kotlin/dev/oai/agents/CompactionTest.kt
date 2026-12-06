package dev.oai.agents

import dev.oai.client.OpenAIClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class CompactionTest {
    private val message = buildJsonObject { put("role", "user"); put("content", "hello") }
    private val summary = buildJsonObject { put("type", "compaction"); put("encrypted_content", "opaque") }
    private val response = """{"output":[$summary],"usage":{"input_tokens":8,"output_tokens":2,"total_tokens":10}}"""
    private val reply = """{"id":"resp_1","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":2,"output_tokens":3}}"""

    @Test fun autoSelectsStoredResponsesAndAccountsForUsage() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("mock", server.url("/v1").toString()).use { client ->
                for (stored in listOf(true, false)) {
                    server.enqueue(MockResponse().setBody(reply))
                    server.enqueue(MockResponse().setBody(response))
                    val session = ResponsesCompactionSession(InMemorySession(), client, "mock",
                        shouldCompact = ResponsesCompactionSession.threshold(1))
                    val bot = agent<Unit>("test", "mock") { settings = buildJsonObject { put("store", stored) } }
                    val result = Runner(client).run(bot, "hello", Unit, session)
                    assertEquals(2, result.usage.requests)
                    assertEquals(15L, result.usage.totalTokens)
                    assertEquals("resp_1", result.lastResponseId)
                    assertEquals(listOf(summary), session.getItems())
                    assertEquals("/v1/responses", server.takeRequest().path)
                    val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                    assertEquals(!stored, "input" in body)
                    assertEquals(if (stored) "resp_1" else null, body.str("previous_response_id"))
                }
            }
        }
    }

    @Test fun manualModesAndFilteredSuffix() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("mock", server.url("/v1").toString()).use { client ->
                val store = InMemorySession()
                val session = ResponsesCompactionSession(store, client, "mock")
                session.addItems(listOf(message))
                assertFalse(session.compact(force = false))
                assertFailsWith<IllegalArgumentException> { session.compact(mode = CompactionMode.PREVIOUS_RESPONSE_ID) }
                server.enqueue(MockResponse().setBody(response))
                assertTrue(session.compact("resp", mode = CompactionMode.INPUT))
                assertNull(Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["previous_response_id"])
                server.enqueue(MockResponse().setBody(response))
                assertTrue(session.compact("resp", mode = CompactionMode.PREVIOUS_RESPONSE_ID, stored = false))
                assertEquals("resp", Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.str("previous_response_id"))
                val automatic = ResponsesCompactionSession(store, client, "mock") { true }
                server.enqueue(MockResponse().setBody(response))
                automatic.append(listOf(message), listOf(message), "id", true)
                val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                assertEquals(listOf(message), body.items("input"))
                assertEquals(listOf(summary, summary), store.getItems())
            }
        }
    }

    @Test fun incompleteProtocolsAndOversizedSnapshotsMakeNoRequest() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("mock", server.url("/v1").toString(), timeoutMillis = 1000, maxRetries = 0).use { client ->
                val session = ResponsesCompactionSession(InMemorySession(), client, "mock", maxHistoryItems = 2)
                for (kind in listOf("program", "tool_search_call", "mcp_approval_request")) {
                    val item = buildJsonObject { put("type", kind); put("call_id", "1"); put("id", "req") }
                    session.addItems(listOf(item))
                    assertFalse(session.compact())
                    assertEquals(item, session.popItem())
                }
                session.addItems(List(3) { message })
                assertFailsWith<IllegalStateException> { session.compact() }
                assertEquals(3, session.getItems().size)
                assertEquals(0, server.requestCount)
            }
        }
    }

    @Test fun automaticCompactionAndFailure() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(response))
            server.enqueue(MockResponse().setBody("""{"output":[]}"""))
            OpenAIClient("mock", server.url("/v1").toString()).use { client ->
                val store = InMemorySession()
                val session = ResponsesCompactionSession(store, client, "mock") { it.size >= 2 }
                session.addItems(listOf(message))
                assertEquals(0, server.requestCount)
                session.addItems(listOf(message))
                assertEquals(listOf(summary), store.getItems())
                assertEquals("10", session.lastUsage?.str("total_tokens"))
                val request = server.takeRequest()
                assertEquals("/v1/responses/compact", request.path)
                val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                assertEquals(listOf(message, message), body.items("input"))
                session.addItems(listOf(message))
                assertNotNull(session.lastAutomaticError)
                assertEquals(listOf(summary, message), store.getItems())
            }
        }
    }

    @Test fun pendingCallsAndStaleSnapshotsArePreserved() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(response))
            OpenAIClient("mock", server.url("/v1").toString()).use { client ->
                val store = InMemorySession()
                val racing = object : ReplaceableSession by store {
                    override suspend fun replaceItems(expected: List<JsonObject>, replacement: List<JsonObject>): Boolean {
                        store.addItems(listOf(message))
                        return store.replaceItems(expected, replacement)
                    }
                }
                val session = ResponsesCompactionSession(racing, client, "mock")
                val call = buildJsonObject { put("type", "function_call"); put("call_id", "1") }
                val output = buildJsonObject { put("type", "function_call_output"); put("call_id", "1") }
                session.addItems(listOf(call))
                assertFalse(session.compact())
                assertEquals(0, server.requestCount)
                session.addItems(listOf(output))
                assertFalse(session.compact("resp_1"))
                assertEquals(listOf(call, output, message), session.getItems())
                val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                assertEquals("resp_1", body.str("previous_response_id"))
                assertNull(body["input"])
            }
        }
    }
}
