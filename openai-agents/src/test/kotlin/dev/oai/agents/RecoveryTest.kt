package dev.oai.agents

import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

class RecoveryTest {
    private fun model(item: String) = Model { _, _ ->
        Json.parseToJsonElement("""{"output":[$item],"usage":{"output_tokens":2}}""").jsonObject
    }

    @Test fun refusalAndTurnLimit() = runBlocking {
        var calls = 0
        val agent = agent<Unit>("test", "m") {
            tool("read", "Read") { _, _ -> calls++; "done" }
        }
        val session = InMemorySession()
        val handler = RunErrorHandler {
            assertEquals(2L, it.usage.outputTokens)
            assertEquals("test", it.agent.name)
            RunRecovery(it.kind.name, it.kind != RunFailure.Kind.MODEL_REFUSAL)
        }
        val refusal = model("""{"type":"message","content":[{"type":"refusal","refusal":"no"}]}""")
        val a = Runner(refusal, errorHandler = handler).run(agent, "request", Unit, session)
        assertEquals("MODEL_REFUSAL", (a as RunResult.Completed).output)
        assertEquals(2, session.getItems().size)
        val tool = model("""{"type":"function_call","arguments":"{}","call_id":"c","name":"read"}""")
        val b = Runner(tool, errorHandler = handler).run(agent, "request", Unit, session, maxTurns = 1)
        assertEquals("MAX_TURNS", (b as RunResult.Completed).output)
        assertEquals(1, calls)
        assertEquals(JsonPrimitive("MAX_TURNS"), session.getItems().last()["content"])
    }

    @Test fun invalidOutputStillRunsGuardrails() = runBlocking {
        val model = model("""{"type":"message","content":[{"type":"output_text","text":"NaN"}]}""")
        val runner = Runner(model, errorHandler = RunErrorHandler {
            assertEquals(RunFailure.Kind.INVALID_FINAL_OUTPUT, it.kind)
            RunRecovery("42")
        })
        val bot = agent<Unit, Int>("a", "m", OutputType { it.toInt() }) {
            outputGuardrails += Guardrail("small") { _, number -> number < 10 }
        }
        val session = InMemorySession()
        assertFailsWith<GuardrailTriggered> { runner.run(bot, "test", Unit, session) }
        assertTrue(session.getItems().isEmpty())
    }
}
