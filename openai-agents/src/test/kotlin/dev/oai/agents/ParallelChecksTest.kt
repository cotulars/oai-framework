package dev.oai.agents

import kotlin.test.*
import kotlinx.coroutines.*

class ParallelChecksTest {
    @Test fun rejectionCancelsModel() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val model = Model { _, _ ->
            started.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        }
        val bot = agent<Unit>("test", "m") {
            inputGuardrails += Guardrail("check", runInParallel = true) { _, _ ->
                started.await()
                false
            }
        }
        withTimeout(2000) {
            assertFailsWith<GuardrailTriggered> { Runner(model).run(bot, "test", Unit) }
            stopped.await()
        }
    }
}
