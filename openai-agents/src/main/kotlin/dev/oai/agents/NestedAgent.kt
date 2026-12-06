package dev.oai.agents

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Earlier siblings have committed their output items to the run. Later siblings have not started. */
@Serializable
internal data class BatchCursor(
    val index: Int,
    val outputStart: Int,
    val decisions: Map<String, Boolean>,
)


@Serializable
internal data class ChildCheckpoint(
    val parentCall: Approval,
    val batch: BatchCursor,
    val usage: Usage,
    val child: JsonObject,
    val approvals: List<Approval>,
)

internal class ChildAgent<C, O>(
    private val runner: Runner,
    private val root: Agent<C, O>,
    private val maxTurns: Int,
    private val render: (O) -> String,
) {
    sealed interface Result {
        class Completed(val output: String, val usage: Usage) : Result
        class Paused(val checkpoint: ChildCheckpoint) : Result
    }

    suspend fun invoke(
        context: C,
        call: Approval,
        batch: BatchCursor,
        previous: ChildCheckpoint?,
        decisions: Map<String, Boolean>?,
        emit: (suspend (RunEvent.Nested) -> Unit)?,
    ): Result {
        val result = if (previous == null) {
            val input = call.arguments.requireStr("input")
            if (emit == null) runner.run(root, input, context, maxTurns = maxTurns)
            else collect(call, runner.stream(root, input, context, maxTurns = maxTurns), emit)
        } else {
            require(previous.parentCall == call)
            val pending = restore(previous, context)
            requireNotNull(decisions)
            if (emit == null) runner.resume(pending, decisions)
            else collect(call, runner.resumeStream(pending, decisions), emit)
        }
        return when (result) {
            is RunResult.Completed -> Result.Completed(render(result.output), result.usage)
            is RunResult.Pending -> {
                val snapshot = result.snapshot()
                result.claim() // Subsequent decisions must go through the parent.
                Result.Paused(ChildCheckpoint(call, batch, result.usage, snapshot, path(call, result.approvals)))
            }
        }
    }

    fun restore(checkpoint: ChildCheckpoint, context: C): RunResult.Pending<C, O> {
        val target = findAgent(checkpoint.child.requireStr("agent"))
        val pending = runner.restore(checkpoint.child, target, context)
        require(path(checkpoint.parentCall, pending.approvals) == checkpoint.approvals && pending.usage == checkpoint.usage) {
            "Child approvals or usage changed"
        }
        return pending
    }

    private fun path(call: Approval, approvals: List<Approval>) =
        approvals.map { it.copy(toolPath = listOf(call.name) + it.toolPath) }

    private suspend fun collect(
        call: Approval, events: Flow<RunEvent<C, O>>, emit: suspend (RunEvent.Nested) -> Unit,
    ): RunResult<C, O> {
        var result: RunResult<C, O>? = null
        events.collect { event ->
            if (event is RunEvent.Finished) result = event.result
            else emit(RunEvent.Nested(call, event))
        }
        return checkNotNull(result)
    }

    private fun findAgent(name: String): Agent<C, O> {
        val seen = mutableMapOf<String, Agent<C, O>>()
        val pending = ArrayDeque(listOf(root))
        while (pending.isNotEmpty()) {
            val agent = pending.removeFirst()
            val previous = seen.putIfAbsent(agent.name, agent)
            require(previous == null || previous === agent) { "Nested checkpoint requires unique agent names" }
            if (previous == null) pending.addAll(agent.handoffs.map { it.target() })
        }
        return requireNotNull(seen[name]) { "Child agent is no longer reachable" }
    }
}

internal fun <C, O> Agent<C, O>.handoffFor(call: Approval): Handoff<C, O>? =
    if (call.native || call.serverLabel != null || call.namespace != null) null
    else handoffs.find { it.name == call.name }

internal fun <C, O> Agent<C, O>.approvalsFor(calls: List<Approval>) = calls.filter { call ->
    when {
        call.serverLabel != null -> true
        call.native -> nativeTools.single { it.matches(call.arguments) }.needsApproval
        else -> tools.any { it.matches(call) && it.needsApproval }
    }
}

/** Verify that the transcript, cursor and tool metadata agree before skipping prior effects. */
internal fun <C, O> RunState<C, O>.validateBatch(calls: List<Approval>): List<ToolResult> {
    val checkpoint = child ?: return emptyList()
    val batch = checkpoint.batch
    require(calls.getOrNull(batch.index) == checkpoint.parentCall)
    require(agent.tools.single { it.matches(checkpoint.parentCall) }.child != null)
    require(agent.approvalsFor(calls).map { it.id }.toSet() == batch.decisions.keys)
    require(batch.decisions[checkpoint.parentCall.id] != false)
    require(batch.outputStart in 0..additions.size)
    val response = responses.last().items("output")
    require(additions.take(batch.outputStart).takeLast(response.size) == response)
    val records = additions.drop(batch.outputStart)
    require(visible.takeLast(response.size + records.size) == response + records)

    // The first handoff, if present, is deferred until the entire tool batch has finished.
    val transfer = calls.firstOrNull { agent.handoffFor(it) != null }
    val processed = calls.take(batch.index).filter { it != transfer }
    require(records.size == processed.size)
    val ids = calls.map { it.id }.toSet()
    val executed = toolResults.filter { it.call.id in ids }
    val successful = processed.filter {
        batch.decisions[it.id] != false && it.serverLabel == null && agent.handoffFor(it) == null
    }
    require(executed.map { it.call } == successful)
    val outputs = executed.associate { it.call.id to it.item }
    for ((call, item) in processed.zip(records)) {
        val remote = call.serverLabel != null
        require(item.str(if (remote) "approval_request_id" else "call_id") == call.id)
        val type = when {
            remote -> "mcp_approval_response"
            call.native -> "${call.arguments.requireStr("type")}_output"
            else -> "function_call_output"
        }
        require(item.str("type") == type)
        if (remote) require(item.str("approve") == batch.decisions.getValue(call.id).toString())
        outputs[call.id]?.let { require(it == item) }
    }
    return executed
}
