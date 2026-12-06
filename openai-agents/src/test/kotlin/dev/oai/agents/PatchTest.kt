package dev.oai.agents

import dev.oai.client.models.ApplyPatchUpdateFileOperation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class PatchTest {
    @Test fun v4aMatchesPython() {
        val fixture = Json.parseToJsonElement(javaClass.getResource("/python-agents.json")!!.readText()).jsonObject
        for (case in fixture.getValue("patches").jsonArray.map { it.jsonObject }) {
            val mode = if (case.str("mode") == "create") ApplyDiffMode.CREATE else ApplyDiffMode.UPDATE
            fun apply() = applyDiff(case.requireStr("text"), case.requireStr("diff"), mode)
            val expected = case.getValue("result")
            if (expected == JsonNull) assertFailsWith<IllegalArgumentException> { apply() }
            else assertEquals(expected.jsonPrimitive.content, apply(), case.toString())
        }
    }

    @Test fun legacyShellRequiresExplicitApproval() = runBlocking<Unit> {
        val item = Json.parseToJsonElement(
            """{"type":"local_shell_call","id":"s1","call_id":"c1","status":"completed","action":{"type":"exec","command":["mock"],"env":{}}}"""
        ).jsonObject
        var called = false
        val assistant = agent<Unit>("bot", "mock") {
            localShell { _, call ->
                assertEquals(listOf("mock"), call.action?.command)
                called = true
                "simulated"
            }
        }
        val runner = Runner(Model { request, _ ->
            if (called) {
                val output = request.items("input").last()
                assertEquals("local_shell_call_output", output.str("type"))
                assertEquals("c1", output.str("call_id"))
                assertEquals("simulated", output.str("output"))
                Json.parseToJsonElement(
                    """{"output":[{"type":"message","content":[{"type":"output_text","text":"done"}]}]}"""
                ).jsonObject
            } else buildJsonObject { put("output", JsonArray(listOf(item))) }
        })
        val denied = assertIs<RunResult.Pending<Unit, String>>(runner.run(assistant, "go", Unit))
        assertFailsWith<NativeToolRejected> { runner.resume(denied, mapOf("c1" to false)) }
        val pending = assertIs<RunResult.Pending<Unit, String>>(runner.run(assistant, "go", Unit))
        assertFalse(called)
        assertIs<RunResult.Completed<Unit, String>>(runner.resume(pending, mapOf("c1" to true)))
        assertTrue(called)
    }

    @Test fun applyPatchCallbackOwnsPersistence() = runBlocking<Unit> {
        val item = Json.parseToJsonElement(
            """{"type":"apply_patch_call","call_id":"c1","operation":{"type":"update_file","path":"note","diff":"-old\n+new"}}"""
        ).jsonObject
        val bot = agent<Unit>("bot", "mock") {
            applyPatch { _, call ->
                val edit = assertIs<ApplyPatchUpdateFileOperation>(call.operation?.variant)
                assertEquals("note", edit.path)
                ApplyPatchResult(true, applyDiff("old", requireNotNull(edit.diff)))
            }
        }
        val handler = bot.nativeTools.single()
        assertTrue(handler.needsApproval)
        val output = handler.result(Unit, Approval("c1", "apply_patch", item, native = true))
        assertEquals("new", output.str("output"))
        assertEquals("apply_patch_call_output", output.str("type"))
        assertEquals("completed", output.str("status"))
    }
}
