package dev.oai.agents

import dev.oai.client.ApiException
import dev.oai.client.ApiResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class RetryingModelTest {
    private val request = buildJsonObject { put("model", "mock") }

    @Test fun statusPolicyAndAttemptLimit() = runBlocking<Unit> {
        var calls = 0
        val error = ApiException.RateLimit(ApiResponse(429, mapOf("retry-after-ms" to listOf("1")), byteArrayOf()))
        val model = Model { _, _ ->
            calls++
            if (calls < 3) throw error
            request
        }
        assertSame(error, assertFailsWith<ApiException> { RetryingModel(model, 2).generate(request, null) })
        assertEquals(2, calls)
        calls = 0
        assertSame(request, RetryingModel(model, 3).generate(request, null))
        assertEquals(3, calls)
    }

    @Test fun noReplayAfterEmissionOrCancellation() = runBlocking<Unit> {
        val policy = ModelRetryPolicy { _, _, _ -> error("Must not retry") }
        val stream = Model { _, emit -> emit!!(request); throw IllegalArgumentException("broken") }
        assertFailsWith<IllegalArgumentException> { RetryingModel(stream, 2, policy = policy).generate(request) {} }
        val cancelled = Model { _, _ -> throw CancellationException() }
        assertFailsWith<CancellationException> { RetryingModel(cancelled, 2, policy = policy).generate(request, null) }
        val program = buildJsonObject {
            putJsonArray("tools") { addJsonObject { put("type", "programmatic_tool_calling") } }
        }
        val broken = Model { _, _ -> throw IllegalArgumentException("broken") }
        assertFailsWith<IllegalArgumentException> { RetryingModel(broken, 2, policy = policy).generate(program, null) }
        val slow = Model { _, _ -> awaitCancellation() }
        val retry = ModelRetryPolicy { attempt, _, error ->
            assertIs<ModelTimeout>(error)
            assertEquals(1, attempt)
            0L
        }
        assertFailsWith<ModelTimeout> { RetryingModel(slow, 2, 5, retry).generate(request, null) }
    }
}
