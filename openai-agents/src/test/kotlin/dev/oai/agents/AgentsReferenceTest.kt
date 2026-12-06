package dev.oai.agents

import dev.oai.client.OpenAIClient
import dev.oai.client.models.FileSearchTool
import dev.oai.client.models.ImageGenTool
import dev.oai.client.models.MCPTool
import dev.oai.client.models.WebSearchApproximateLocation
import dev.oai.client.models.WebSearchTool
import dev.oai.client.models.WebSearchToolFilters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

/** The Python runner and transport generate this fixture via tools/agents_reference.py. */
class AgentsReferenceTest {
    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/python-agents.json")!!.readText()
    ).jsonObject

    @Test fun chatHistoryConversion() = runBlocking<Unit> {
        val chat = fixture.getValue("chat").jsonObject
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
            OpenAIClient("mock", server.url("/v1").toString(), timeoutMillis = 5000, maxRetries = 0).use { client ->
                ChatCompletionsModel(client).generate(buildJsonObject {
                    put("model", "mock")
                    put("input", chat.getValue("input"))
                }, null)
                val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                assertEquals(chat["messages"], body["messages"])
            }
        }
    }

    @Test fun hostedToolDefinitions() = runBlocking<Unit> {
        val expected = fixture.getValue("hosted").jsonObject
        val assistant = agent<Unit>("demo", "mock") {
            fileSearch(FileSearchTool(vectorStoreIds = listOf("vs_1"), maxNumResults = 0), includeSearchResults = true)
            webSearch(
                WebSearchTool(
                    "web_search", filters = WebSearchToolFilters(allowedDomains = listOf("example.org")),
                    userLocation = WebSearchApproximateLocation(type = "approximate", country = "US")
                ),
                searchContentTypes = listOf("text", "image"),
                imageSettings = WebSearchImageSettings(caption = true)
            )
            imageGeneration(ImageGenTool(quality = "high"))
            codeInterpreter()
            hostedMcp(MCPTool(serverLabel = "demo", serverUrl = "https://example.org/mcp",
                deferLoading = true, allowedCallers = listOf("direct", "programmatic")))
            toolSearch()
            programmaticToolCalling()
            // The explicit include must neither erase nor duplicate those added by the search tools.
            settings = buildJsonObject { putJsonArray("include") { add("file_search_call.results") } }
        }
        MockWebServer().use { server ->
            val response = fixture.getValue("workflow").jsonObject.items("responses").last()
            server.enqueue(MockResponse().setBody(response.toString()))
            OpenAIClient("fake", server.url("/v1").toString(), maxRetries = 0).use { client ->
                Runner(client).run(assistant, "hello", Unit)
                val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                assertEquals(expected["tools"], body["tools"])
                assertEquals(expected["include"], body["include"])
            }
        }
        assertFailsWith<IllegalArgumentException> {
            agent<Unit>("demo", "mock") { fileSearch(FileSearchTool(vectorStoreIds = listOf("vs_1"), maxNumResults = 51)) }
        }
    }

    @Test fun sessionHistory() = runBlocking {
        val expected = fixture.getValue("session").jsonObject
        val path = java.nio.file.Files.createTempFile("oai-history", ".sqlite")
        try {
            for (session in listOf(SQLiteSession("a", path), InMemorySession())) {
                session.addItems(expected.items("items"))
                assertEquals(expected.items("items"), session.getItems())
                assertEquals(expected.items("recent"), session.getItems(1))
                assertEquals(expected["pop"], session.popItem())
                assertEquals(expected.items("remaining"), session.getItems())
                session.clearSession()
                assertEquals(expected["empty"], session.popItem() ?: JsonNull)
            }
        } finally {
            java.nio.file.Files.deleteIfExists(path)
        }
    }

    @Test fun fourBlockingGuardrails() = runBlocking {
        val responses = fixture.getValue("workflow").jsonObject.items("responses")
        val events = mutableListOf<String>()
        val agent = agent<String>("test", "mock") {
            inputGuardrails += Guardrail("input") { phase, _ -> phase != "input" }
            outputGuardrails += Guardrail("output") { phase, _ -> phase != "output" }
            tools += FunctionTool<String>("lookup", "lookup",
                inputGuardrails = listOf(Guardrail("args") { phase, _ -> phase != "args" }),
                outputGuardrails = listOf(Guardrail("result") { _, _ -> false })
            ) { _, _ -> events.add("invoke"); "Paris" }
        }
        for (phase in listOf("input", "output", "args", "result")) {
            val runner = Runner(Model { _, _ ->
                events.add("generate")
                responses[if (phase == "output") 2 else 0]
            })
            val error = assertFailsWith<GuardrailTriggered> { runner.run(agent, phase, phase) }
            events.add(error.name)
        }
        assertEquals(fixture["guardrails"], JsonArray(events.map { JsonPrimitive(it) }))
    }

    @Test fun allSpanPayloads() = runBlocking {
        val reference = fixture.getValue("tracing").jsonObject
        val records = mutableListOf<TraceItem>()
        val tracing = Tracing(BatchTraceProcessor(TraceExporter { records.addAll(it) }), harnessId = null)
        tracing.trace("workflow", "group", buildJsonObject { put("team", "qa") }, "trace_" + "0".repeat(32)) {
            for (data in listOf(
                SpanData.agent("test"), SpanData.function("tool"), SpanData.generation("mock"),
                SpanData.response(null), SpanData.handoff("from", "to"), SpanData.guardrail("check"),
                SpanData.custom("extra", buildJsonObject { put("tag", "test") }),
                SpanData.task("task"), SpanData.turn(2, "test"),
                SpanData.mcpTools("demo"), SpanData.speechGroup(), SpanData.transcription("stt", "pcm"),
                SpanData.speech("tts", "pcm")
            )) tracing.span(data) {}
        }
        tracing.flush()
        assertEquals(reference["trace"], records.first().toJson())
        val normalized = records.drop(1).map { JsonObject(it.toJson() - setOf("id", "started_at", "ended_at")) }
        assertEquals(reference["spans"], JsonArray(normalized))
    }

    @Test fun approvedToolAndHandoff() = runBlocking {
        val workflow = fixture.getValue("workflow").jsonObject
        MockWebServer().use { server ->
            for (response in workflow.items("responses")) server.enqueue(MockResponse().setBody(response.toString()))
            OpenAIClient("mock", server.url("/v1").toString(), timeoutMillis = 5000, maxRetries = 0).use { client ->
                val calls = mutableListOf<JsonPrimitive>()
                val second = agent<Unit>("second", "mock") { instructions = "reply" }
                val first = agent<Unit>("first", "mock") {
                    instructions = "route"
                    tool("lookup", "", needsApproval = true) { _, _ ->
                        calls.add(JsonPrimitive("lookup"))
                        "Paris"
                    }
                    handoff("forward", "", second)
                }
                val exported = mutableListOf<TraceItem>()
                val tracing = Tracing(BatchTraceProcessor(TraceExporter { exported.addAll(it) }))
                val runner = Runner(client, tracing)
                val pending = runner.run(first, "hello", Unit) as RunResult.Pending
                assertTrue(calls.isEmpty())
                val result = runner.resume(pending, mapOf(pending.approvals.single().id to true)) as RunResult.Completed
                tracing.flush()
                val kinds = exported.filterIsInstance<TraceSpan>().map { it.data.str("type") }
                assertTrue(kinds.containsAll(listOf("agent", "function", "generation", "handoff")))
                assertFalse(exported.toString().contains("Paris"))
                assertEquals(workflow.str("agent"), result.lastAgent.name)
                assertEquals(workflow.str("final"), result.output)
                assertEquals(workflow["total_tokens"], JsonPrimitive(result.usage.totalTokens))
                assertEquals(workflow["calls"], JsonArray(calls))
                val requests = workflow.items("requests")
                assertEquals(requests.size, server.requestCount)
                for (expected in requests) {
                    val request = server.takeRequest()
                    assertEquals("POST", request.method)
                    assertEquals("/v1/responses", request.path)
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val input = body.items("input")
                    val tools = body["tools"]?.jsonArray.orEmpty().map { it.jsonObject.requireStr("name") }
                    val normalized = buildJsonObject {
                        put("instructions", body["instructions"]!!)
                        put("model", body["model"]!!)
                        put("tools", JsonArray(tools.sorted().map { JsonPrimitive(it) }))
                        put("input_types", JsonArray(input.map { it["type"] ?: JsonPrimitive("message") }))
                        put("lookup_results", JsonArray(input.filter {
                            it.str("type") == "function_call_output" && it.str("call_id") == "lookup"
                        }.map { it.getValue("output") }))
                    }
                    assertEquals(expected, normalized)
                }
            }
        }
    }
}
