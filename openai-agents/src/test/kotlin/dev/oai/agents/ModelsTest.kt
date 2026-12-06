package dev.oai.agents

import dev.oai.client.OpenAIClient
import dev.oai.client.connect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class ModelsTest {
    private val bot = agent<Unit>("bot", "example") {
        instructions = "Be brief"
        tool("time", "Read clock") { _, _ -> "noon" }
    }
    private val answer = """{"output":[{"type":"message","content":[{"type":"output_text","text":"success"}]}]}"""

    private fun server(test: suspend (MockWebServer, OpenAIClient) -> Unit) = runBlocking<Unit> {
        MockWebServer().use { server ->
            OpenAIClient("fake", server.url("/v1").toString(), maxRetries = 0).use { client ->
                withTimeout(10000) { test(server, client) }
            }
        }
    }

    private fun MockWebServer.sse(vararg lines: String) =
        enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(lines.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"))

    @Test fun chatToolContentPolicies() = server { server, client ->
        val image = buildJsonObject { put("type", "input_image"); put("image_url", "https://example.org/icon") }
        val text = buildJsonObject { put("type", "input_text"); put("text", "Caption") }
        fun request(vararg parts: JsonObject) = buildJsonObject {
            put("model", "m")
            putJsonArray("input") {
                addJsonObject {
                    put("type", "function_call_output")
                    put("call_id", "c")
                    put("output", JsonArray(parts.toList()))
                }
            }
        }
        val strict = ChatCompletionsModel(client)
        assertFailsWith<IllegalArgumentException> { strict.generate(request(image), null) }
        suspend fun send(model: Model, input: JsonObject): JsonElement {
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
            model.generate(input, null)
            return Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                .items("messages").single().getValue("content")
        }
        assertEquals("text", send(strict, request(image, text)).jsonArray.single().jsonObject.str("type"))
        val all = ChatCompletionsModel(client, preserveToolOutputAllContent = true)
        assertEquals("image_url", send(all, request(image)).jsonArray.single().jsonObject.str("type"))
        assertEquals(JsonPrimitive("[tool output omitted]"),
            send(ChatCompletionsModel(client, strictFeatureValidation = false), request(image)))
    }

    @Test fun responsesBlockingAndStreaming() = server { server, client ->
        server.enqueue(MockResponse().setBody(answer))
        val runner = Runner(client)
        assertEquals("success", (runner.run(bot, "ok", Unit) as RunResult.Completed).output)
        assertEquals("/v1/responses", server.takeRequest().path)
        server.sse("""{"type":"response.output_text.delta","delta":"success"}""",
            """{"type":"response.completed","response":$answer}""")
        val events = runner.stream(bot, "ok", Unit).toList()
        assertEquals(2, events.filterIsInstance<RunEvent.Raw>().size)
        val request = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(JsonPrimitive(true), request["stream"])
        server.sse("""{"type":"response.output_text.delta","delta":"partial"}""")
        assertFailsWith<ModelBehaviorException> { runner.stream(bot, "ok", Unit).toList() }
    }

    @Test fun responsesWebSocketReusesSession() = server { server, client ->
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                webSocket.send("""{"type":"response.completed","response":$answer}""")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }))
        client.responses.connect().use { socket ->
            val runner = Runner(ResponsesWebSocketModel(socket))
            repeat(2) {
                assertEquals("success", (runner.run(bot, "ok", Unit) as RunResult.Completed).output)
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun chatRefusalAndStreamingToolLoop() = server { server, client ->
        val runner = Runner(ChatCompletionsModel(client))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"refusal":"No"},"finish_reason":"stop"}]}"""))
        assertFailsWith<ModelRefusal> { runner.run(bot, "bad", Unit) }
        assertEquals("/v1/chat/completions", server.takeRequest().path)

        server.sse(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"time","arguments":"{"}}]}}]}""",
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}""")
        server.sse("""{"choices":[{"index":0,"delta":{"content":"noon"},"finish_reason":"stop"}]}""",
            """{"choices":[],"usage":{"prompt_tokens":11,"completion_tokens":3}}""")
        val events = runner.stream(bot, "time?", Unit).toList()
        val result = (events.last() as RunEvent.Finished).result as RunResult.Completed
        assertEquals("noon", result.output)
        assertEquals(14L, result.usage.totalTokens)
        val tools = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.items("tools")
        assertEquals("time", tools.single().getValue("function").jsonObject.str("name"))
        val history = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.items("messages")
        assertEquals(listOf("system", "user", "assistant", "tool"), history.map { it.str("role") })
        assertEquals("c1", history.last().str("tool_call_id"))
    }
}
