package dev.oai.agents

import dev.oai.client.models.ComputerAction
import dev.oai.client.models.ComputerScreenshotImage
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

class ComputerTest {
    @Test fun leaseAndSafetyChecks() = runBlocking {
        val call = Json.parseToJsonElement("""
            {"type":"computer_call","call_id":"c","actions":[{"type":"wait"},{"type":"screenshot"}],
             "pending_safety_checks":[{"id":"review"}]}
        """).jsonObject
        val actions = mutableListOf<String>()
        val runner = Runner(Model { request, _ ->
            val last = request.items("input").last()
            if (last.str("type") == "computer_call_output") {
                assertEquals(call["pending_safety_checks"], last["acknowledged_safety_checks"])
                assertEquals("file", last.getValue("output").jsonObject.str("file_id"))
                Json.parseToJsonElement("""{"output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}""").jsonObject
            } else buildJsonObject { put("output", JsonArray(listOf(call))) }
        })
        val bot = agent<Boolean>("test", "m") {
            computer(approveChecks = { allow, _, _ -> allow }) {
                actions += "open"
                object : Computer {
                    override suspend fun perform(action: ComputerAction) { actions += action.type!! }
                    override suspend fun screenshot() = ComputerScreenshotImage(fileId = "file")
                    override fun close() { actions += "close" }
                }
            }
        }
        val denied = runner.run(bot, "test", false) as RunResult.Pending
        assertFailsWith<SecurityException> { runner.resume(denied, mapOf("c" to true)) }
        val accepted = runner.run(bot, "test", true) as RunResult.Pending
        assertTrue(actions.isEmpty())
        val result = runner.resume(accepted, mapOf("c" to true)) as RunResult.Completed
        assertEquals("ok", result.output)
        assertEquals(listOf("open", "wait", "screenshot", "close"), actions)
    }
}
