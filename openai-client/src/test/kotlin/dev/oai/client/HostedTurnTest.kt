package dev.oai.client

import dev.oai.client.models.SessionEvent
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class HostedTurnTest {
    private fun event(type: String, fields: String = "") =
        """{"type":"agent.session.$type","session_id":"s"$fields}"""
    private val created = event("turn.created", ""","turn_id":"t","turn":{"session_id":"s","id":"t","status":"in_progress"}""")
    private val call = event("turn.item.added", ""","item":{"type":"function_call","name":"test","turn_id":"t","call_id":"a","arguments":"{}"}""")
    private val message = event("turn.item.done", ""","output_index":1,"item":{"id":"m","turn_id":"t","type":"message","status":"completed","content":[{"type":"output_text","text":"42"}]}""")
    private val completed = event("turn.completed", ""","turn_id":"t","turn":{"id":"t","session_id":"s","status":"completed"}""")
    private val idle = event("idle")

    @Test
    fun subscribeSubmitDispatchOnceCollectAndParse() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("project", server.url("/").toString()).use { client ->
                server.enqueue(MockResponse().setBody("""{"status":"idle"}"""))
                val events = listOf(idle, created, call, call, message, completed, idle)
                server.enqueue(MockResponse().setBody(events.joinToString("") { "data: $it\n\n" }))
                server.enqueue(MockResponse().setResponseCode(204))
                server.enqueue(MockResponse().setResponseCode(400)
                    .setBody("""{"error":{"code":"invalid_request_error","message":"Unknown pending tool call: a"}}"""))
                server.enqueue(MockResponse().setResponseCode(204))
                var called = 0
                val tool: HostedTool = { called++; JsonPrimitive("ok") }
                val sessions = client.beta.agents.sessions
                val stream = sessions.stream("s", "hi", mapOf("test" to tool))
                val observed = mutableListOf<SessionEvent>()
                val result = stream.finalResult { observed.add(it) }
                assertEquals(events.size, observed.size)
                assertEquals(1, called)
                assertEquals("42", result.outputText)
                assertEquals(42, result.parse(Int.serializer()).outputParsed)
                assertEquals("t", result.turnId)
                assertEquals("s", result.sessionId)
                sessions.artifacts.forResult(result)
                assertEquals("/agents/sessions/s", server.takeRequest().path)
                assertEquals("GET", server.takeRequest().method)
                val input = server.takeRequest()
                val reply = server.takeRequest()
                assertEquals("POST", input.method)
                assertContains(input.body.readUtf8(), "agent.session.input.message")
                assertContains(reply.body.readUtf8(), "agent.session.input.tool_result")
                val key = assertNotNull(reply.getHeader("Idempotency-Key"))
                assertNotEquals(key, input.getHeader("Idempotency-Key"))
                assertEquals(key, server.takeRequest().getHeader("Idempotency-Key"))
                assertFailsWith<AgentTurnException> { stream.finalResult() }
                assertEquals(5, server.requestCount)
            }
        }
    }

    @Test
    fun localFailureStaysPrivate() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("project", server.url("/").toString()).use { client ->
                val sessions = client.beta.agents.sessions
                server.enqueue(MockResponse().setBody("""{"status":"in_progress"}"""))
                assertFailsWith<AgentTurnException> { sessions.stream("s", "hi").finalResult() }
                assertEquals(1, server.requestCount)
                server.enqueue(MockResponse().setBody("""{"status":"idle"}"""))
                val events = listOf(created, call, completed, idle)
                server.enqueue(MockResponse().setBody(events.joinToString("") { "data: $it\n\n" }))
                server.enqueue(MockResponse().setResponseCode(204))
                server.enqueue(MockResponse().setResponseCode(204))
                val tool: HostedTool = { error("private details") }
                var failure: HostedToolFailure? = null
                sessions.stream("s", "hi", mapOf("test" to tool)) { failure = it }.finalResult()
                assertEquals("execution", failure?.stage)
                assertEquals("private details", failure?.cause?.message)
                repeat(4) { server.takeRequest() }
                val body = server.takeRequest().body.readUtf8()
                assertContains(body, "Tool handler failed.")
                assertFalse(body.contains("private details"))
            }
        }
    }

    @Test
    fun incompleteAndActionRequiredAreDistinct() = runBlocking {
        fun events(vararg records: String) = flowOf(*records.map {
            SessionEvent(Json.parseToJsonElement(it).jsonObject)
        }.toTypedArray())
        val action = event("requires_action", ""","session":{"required_actions":[{"type":"approval"}]}""")
        assertEquals("requires_action", assertFailsWith<AgentTurnException> {
            events(created, action).finalResult()
        }.reason)
        val incomplete = assertFailsWith<AgentTurnException> { events(created, message, completed).finalResult() }
        assertEquals("incomplete", incomplete.reason)
        assertEquals("m", incomplete.messages.single().id)
    }
}
