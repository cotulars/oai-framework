package dev.oai.agents

import dev.oai.client.models.InputItem
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import kotlin.test.*

class HistoryTest {
    private val user = buildJsonObject { put("role", "user"); put("content", "hello") }

    @Test fun nestAndForward() {
        val filter = NestedHistory("<start>", "<end>")
        val call = buildJsonObject { put("type", "function_call") }
        val nested = filter(listOf(user, user, call, user))
        assertEquals(3, nested.size)
        assertEquals(call, nested[1])
        assertContains(nested[0].str("content")!!, "<start>\n1. user: hello\n2. user: hello\n<end>")
        assertEquals(nested, filter(nested))
    }

    @Test fun typedItems() = runBlocking {
        val model = Model { _, _ ->
            Json.parseToJsonElement("""{"id":"r","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}""").jsonObject
        }
        val runner = Runner(model)
        val bot = agent<Unit>("assistant", "m")
        val input = listOf(InputItem(user))
        val result = runner.run(bot, input, Unit)
        assertEquals("r", result.modelResponses.single().id)
        assertEquals(user, result.historyItems.first().json)
        assertEquals("message", result.addedItems.single().type)
        assertTrue(runner.stream(bot, input, Unit).toList().last() is RunEvent.Finished)
    }
}
