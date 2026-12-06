package dev.oai.agents

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

class ParallelToolsTest {
    @Test fun approvalBeforeConcurrentCallsOrderedHistory() = runBlocking {
        val model = Model { _, _ ->
            buildJsonObject {
                putJsonArray("output") {
                    for (name in listOf("a", "b", "c")) addJsonObject {
                        put("type", "function_call"); put("arguments", "{}"); put("call_id", name); put("name", name)
                    }
                }
            }
        }
        val b = CompletableDeferred<Unit>()
        val bot = agent<Unit>("bot", "m") {
            tool("a", "a") { _, _ -> b.await(); "A" }
            tool("b", "b", needsApproval = true) { _, _ -> b.complete(Unit); "B" }
            tool("c", "c", needsApproval = true) { _, _ -> error("Denied tool ran") }
            stopOnTools += "a"
        }
        val runner = Runner(model, toolConcurrency = 2)
        val pending = runner.run(bot, "hi", Unit) as RunResult.Pending
        assertFalse(b.isCompleted)
        val result = withTimeout(2000) { runner.resume(pending, mapOf("b" to true, "c" to false)) }
        assertEquals("A", (result as RunResult.Completed).output)
        assertEquals(listOf("a", "b", "c"), result.newItems.takeLast(3).map { it.str("call_id") })
    }
}
