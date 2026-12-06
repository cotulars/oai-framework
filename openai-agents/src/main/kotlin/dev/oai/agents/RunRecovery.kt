package dev.oai.agents

import kotlinx.serialization.json.JsonObject

/** Sensitive run data. Recovery never retries a tool or model request. */
class RunFailure internal constructor(
    val kind: Kind,
    val cause: Exception,
    state: RunState<*, *>,
) {
    enum class Kind { MAX_TURNS, MODEL_REFUSAL, INVALID_FINAL_OUTPUT }
    val context = state.context
    val agent = state.agent
    val input = state.input.toList()
    val history = state.visible.toList()
    val newItems = state.additions.drop(input.size)
    val responses = state.responses.toList()
    val usage = state.usage()
}

/** Provide text or serialized structured output. Normal output parsing and guardrails still apply. */
data class RunRecovery(val output: String, val includeInHistory: Boolean = true)

fun interface RunErrorHandler {
    /** Return null to rethrow the original exception. */
    suspend fun recover(failure: RunFailure): RunRecovery?
}
