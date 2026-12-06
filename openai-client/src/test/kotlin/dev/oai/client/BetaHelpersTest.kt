package dev.oai.client

import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import kotlin.test.*

class BetaHelpersTest {
    private val empty = buildJsonObject {}

    @Test fun chatParseAndStream() = mockApi { server, client ->
        val chat = client.beta.chat.completions
        val serializer = CompletionsTest.Value.serializer()
        val value = CompletionsTest.Value(8)
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"{\"n\":8}"},"finish_reason":"stop"}]}"""))
        assertEquals(listOf(value), chat.parse(empty, serializer).value)
        server.enqueue(MockResponse().setBody(
            """data: {"choices":[{"index":0,"delta":{"content":"{\"n\":8}"},"finish_reason":"stop"}]}""" + "\n\n"
        ))
        assertEquals(listOf(value), chat.stream(empty).finalCompletion().parseOutputs(serializer))
        repeat(2) { assertEquals("/v1/chat/completions", server.takeRequest().path) }
    }

    @Test fun assistantRunStreams() = mockApi { server, client ->
        val threads = client.beta.threads
        val streams = mapOf(
            "/v1/threads/runs" to threads.createAndRunStream(empty),
            "/v1/threads/t/runs" to threads.runs.stream("t", empty),
            "/v1/threads/t/runs/r/submit_tool_outputs" to threads.runs.submitToolOutputsStream("t", "r", empty),
        )
        val events = listOf(
            "thread.run.step.created" to """{"id":"step","status":"in_progress"}""",
            "thread.message.completed" to """{"id":"msg","content":[]}""",
            "thread.run.step.completed" to """{"id":"step","status":"completed"}""",
            "thread.run.requires_action" to """{"id":"r","status":"requires_action"}""",
        )
        for ((path, stream) in streams) {
            server.enqueue(MockResponse().setBody(events.joinToString("") { (name, payload) ->
                "event: $name\ndata: $payload\n\n"
            }))
            val result = stream.finalRun()
            assertEquals("requires_action", result.run.status)
            assertEquals("msg", result.messages.single().id)
            assertEquals("completed", result.steps.single().status)
            val request = server.takeRequest()
            assertEquals(path, request.path)
            assertEquals("assistants=v2", request.getHeader("OpenAI-Beta"))
            assertEquals("""{"stream":true}""", request.body.readUtf8())
        }
    }
}
