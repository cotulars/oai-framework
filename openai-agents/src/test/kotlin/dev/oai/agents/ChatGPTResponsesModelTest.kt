package dev.oai.agents

import dev.oai.client.ResponsesEvent
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class ChatGPTResponsesModelTest {
    @Test fun agentToolsAreSentWithLocalHistoryOnEveryTurn() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val model = ChatGPTResponsesModel { request ->
            requests += request
            val output = if (requests.size == 1) {
                """{"type":"function_call","name":"stock","call_id":"call","arguments":"{}"}"""
            } else {
                """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Four left"}]}"""
            }
            val event = """{"type":"response.completed","response":{"status":"completed","output":[$output]}}"""
            flowOf(ResponsesEvent.parse(Json.parseToJsonElement(event).jsonObject))
        }
        var calls = 0
        val agent = agent<Unit>("inventory", "demo") {
            instructions = "Check inventory"
            tool("stock", "Read stock") { _, _ -> calls++; "4" }
        }
        val events = Runner(model).stream(agent, "In stock?", Unit).toList()
        val result = assertIs<RunEvent.Finished<Unit, String>>(events.last()).result
        assertEquals("Four left", assertIs<RunResult.Completed<Unit, String>>(result).output)
        assertEquals(2, events.filterIsInstance<RunEvent.Raw>().size)
        assertEquals(1, calls)
        assertEquals(2, requests.size)
        requests.forEach { request ->
            assertFalse("tools" in request || "previous_response_id" in request)
            val local = request.items("input").first()
            assertEquals("developer", local.str("role"))
            assertEquals("additional_tools", local.str("type"))
            assertEquals("stock", local.items("tools").single().str("name"))
        }
        val history = requests.last().items("input").drop(1)
        assertEquals("In stock?", history[0].str("content"))
        assertEquals("function_call", history[1].str("type"))
        assertEquals("function_call_output", history[2].str("type"))
        assertEquals("4", history[2].str("output"))
    }

    @Test fun namespacedToolsAndWebSearchRemainTopLevel() {
        val request = Json.parseToJsonElement("""
            {"input":[{"role":"user","content":"hi"}],"tools":[
                {"type":"web_search"},{"type":"namespace","name":"local","tools":[]},
                {"type":"function","name":"hand_off"}]}
        """).jsonObject
        val result = request.withLocalTools()
        assertEquals(listOf("web_search", "namespace"), result.items("tools").map { it.str("type") })
        assertEquals("hand_off", result.items("input").first().items("tools").single().str("name"))
        assertEquals(3, request.items("tools").size)
    }
}
