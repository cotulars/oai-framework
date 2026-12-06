package dev.oai.agents

import dev.oai.client.OpenAIClient
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.json.*

private fun user(text: String) = listOf(buildJsonObject {
    put("role", "user")
    put("content", text)
})

class Runner(
    private val model: Model,
    val tracing: Tracing = Tracing.disabled(),
    private val hooks: List<RunHook> = emptyList(),
    private val errorHandler: RunErrorHandler? = null,
    private val toolConcurrency: Int = 1,
) {
    init { require(toolConcurrency > 0) }

    constructor(client: OpenAIClient, tracing: Tracing = Tracing.disabled(), hooks: List<RunHook> = emptyList(),
                errorHandler: RunErrorHandler? = null, toolConcurrency: Int = 1) :
        this(ResponsesModel(client), tracing, hooks, errorHandler, toolConcurrency)

    suspend fun <C, O> run(
        agent: Agent<C, O>, input: String, context: C, session: Session? = null, maxTurns: Int = 10,
    ): RunResult<C, O> = run(agent, user(input), context, session, maxTurns)

    suspend fun <C, O> run(
        agent: Agent<C, O>, input: List<JsonObject>, context: C, session: Session? = null, maxTurns: Int = 10,
    ): RunResult<C, O> = start(agent, input, context, session, maxTurns, null)

    fun <C, O> stream(
        agent: Agent<C, O>, input: String, context: C, session: Session? = null, maxTurns: Int = 10,
    ): Flow<RunEvent<C, O>> = stream(agent, user(input), context, session, maxTurns)

    /** Cold flow. Every collection starts a fresh run. Raw deltas precede final output guardrails. */
    fun <C, O> stream(
        agent: Agent<C, O>, input: List<JsonObject>, context: C, session: Session? = null, maxTurns: Int = 10,
    ): Flow<RunEvent<C, O>> = channelFlow {
        start(agent, input, context, session, maxTurns) { send(it) }
    }

    suspend fun <C, O> resume(
        pending: RunResult.Pending<C, O>, decisions: Map<String, Boolean>,
    ): RunResult<C, O> = continueRun(pending, decisions, null)

    fun <C, O> resumeStream(
        pending: RunResult.Pending<C, O>, decisions: Map<String, Boolean>,
    ): Flow<RunEvent<C, O>> = channelFlow {
        continueRun(pending, decisions) { send(it) }
    }

    /** Rebind a trusted snapshot to the same active agent definition, application context and session. */
    fun <C, O> restore(
        snapshot: JsonObject, agent: Agent<C, O>, context: C, session: Session? = null,
    ): RunResult.Pending<C, O> {
        val state = RunState.restore(snapshot, agent, context, session)
        val pending = requireNotNull(pause(state, calls(state))) { "Snapshot has no pending approvals" }
        require(snapshot["approval_ids"] == JsonArray(pending.approvals.map { JsonPrimitive(it.id) })) {
            "Approval requirements changed since this checkpoint was created"
        }
        return pending
    }

    private suspend fun <C, O> start(
        agent: Agent<C, O>, input: List<JsonObject>, context: C, session: Session?, maxTurns: Int,
        send: (suspend (RunEvent<C, O>) -> Unit)?,
    ): RunResult<C, O> {
        require(maxTurns > 0)
        val state = RunState(agent, context, session, input.toList(), maxTurns, session?.getItems().orEmpty() + input)
        require(!state.serverManaged || session == null) { "Choose a session or server-managed history" }
        require(state.conversation == null || state.previousResponseId == null)
        return Loop(state, send).run(null)
    }

    private suspend fun <C, O> continueRun(
        pending: RunResult.Pending<C, O>, decisions: Map<String, Boolean>,
        send: (suspend (RunEvent<C, O>) -> Unit)?,
    ): RunResult<C, O> {
        val choices = decisions.toMap()
        require(choices.keys == pending.approvals.map { it.id }.toSet()) { "Decide every pending ID exactly once" }
        currentCoroutineContext().ensureActive()
        pending.claim()
        return Loop(pending.state, send).run(choices)
    }

    private inner class Loop<C, O>(
        val state: RunState<C, O>,
        val send: (suspend (RunEvent<C, O>) -> Unit)?,
    ) {
        val agent get() = state.agent
        val context get() = state.context

        private suspend fun event(event: RunEvent<C, O>) {
            for (hook in hooks + agent.hooks) hook.onEvent(event)
            send?.invoke(event)
        }

        suspend fun run(decisions: Map<String, Boolean>?): RunResult<C, O> = tracing.trace("Agent workflow") {
            if (decisions == null) {
                event(RunEvent.AgentStarted(agent.name))
                agent.inputGuardrails.filterNot { it.runInParallel }.check(context, state.input, tracing)
            }
            var choices = decisions
            var result: RunResult<C, O>?
            do {
                currentCoroutineContext().ensureActive()
                result = tracing.span(SpanData.agent(agent.name)) { turn(choices) }
                choices = null
            } while (result == null)
            event(RunEvent.Finished(result))
            result
        }

        private suspend fun request(): JsonObject {
            val instructions = agent.dynamicInstructions?.invoke(context) ?: agent.instructions
            val tools = agent.definitions(context)
            val body = agent.settings.toMutableMap()
            listOf("stream", "tools", "previous_response_id", "conversation").forEach { body.remove(it) }
            state.previousResponseId?.let { body["previous_response_id"] = JsonPrimitive(it) }
            state.conversation?.let { body["conversation"] = it }
            if (state.usedTools && agent.resetToolChoice) body.remove("tool_choice")
            body["model"] = JsonPrimitive(agent.model)
            if (instructions.isNotEmpty()) body["instructions"] = JsonPrimitive(instructions)
            body["input"] = JsonArray(state.visible.drop(state.nextInput))
            if (tools.isNotEmpty()) body["tools"] = JsonArray(tools)
            agent.outputType.format?.let {
                body["text"] = JsonObject((body["text"] as? JsonObject).orEmpty() + ("format" to it))
            }
            return JsonObject(body)
        }

        private suspend fun generate(): RunResult.Completed<C, O>? {
            if (state.responses.size >= state.maxTurns)
                return recover(RunFailure.Kind.MAX_TURNS, MaxTurnsExceeded(state.maxTurns))
            val request = request()
            event(RunEvent.ModelStarted(request))
            val stream: (suspend (JsonObject) -> Unit)? = if (send == null) null else { raw -> event(RunEvent.Raw(raw)) }
            val response = tracing.span(SpanData.generation(agent.model)) { span ->
                span.setSensitive("input", request.getValue("input"))
                val parallelChecks = if (state.responses.isEmpty()) agent.inputGuardrails.filter { it.runInParallel }
                                     else emptyList()
                coroutineScope {
                    val check = if (parallelChecks.isEmpty()) null else async {
                        parallelChecks.check(context, state.input, tracing)
                    }
                    val value = model.generate(request, stream)
                    check?.await()
                    value
                }.also { result ->
                    result["output"]?.let { span.setSensitive("output", it) }
                    (result["usage"] as? JsonObject)?.let { usage ->
                        span.set("usage", JsonObject(usage.filterKeys { it == "input_tokens" || it == "output_tokens" }))
                    }
                }
            }
            event(RunEvent.ModelFinished(response))
            if (response.str("status")?.let { it != "completed" } == true ||
                response["error"]?.let { it != JsonNull } == true) throw ModelBehaviorException("Response did not complete")
            val output = response.items("output")
            val advertised = request.advertisedFunctions()
            for (item in output) {
                if (item.str("type") == "function_call" &&
                    (item.str("namespace") to item.requireStr("name")) !in advertised)
                    throw ModelBehaviorException("Model requested an unavailable tool")
                if (item.str("type") in setOf("program", "program_output") && !request.hasProgrammaticTools())
                    throw ModelBehaviorException("Program without programmatic tooling")
                if (item.str("type") == "tool_search_call" && item.str("execution") == "client")
                    throw ModelBehaviorException("Client tool search requires manual Responses orchestration")
                if (item.str("type") == "message") item.items("content").firstOrNull { it.str("type") == "refusal" }
                    ?.let {
                        state.responses += response
                        state.append(listOf(item))
                        return recover(RunFailure.Kind.MODEL_REFUSAL, ModelRefusal(it.str("refusal").orEmpty()))
                    }
            }
            state.responses += response
            state.append(output)
            if (state.serverManaged) state.nextInput = state.visible.size
            if (state.previousResponseId != null) state.previousResponseId = response.requireStr("id")
            return null
        }

        private suspend fun turn(decisions: Map<String, Boolean>?): RunResult<C, O>? {
            if (decisions == null) generate()?.let { return it }
            val calls = calls(state)
            if (calls.isEmpty()) {
                val parts = state.responses.last().items("output").filter { it.str("type") == "message" }
                    .flatMap { it.items("content") }.filter { it.str("type") == "output_text" }
                if (parts.isEmpty()) return recover(RunFailure.Kind.INVALID_FINAL_OUTPUT,
                    ModelBehaviorException("No final text or callable tool in response"))
                return complete(parts.joinToString("") { it.requireStr("text") })
            }
            if (decisions == null) pause(state, calls)?.let { return it }

            val cursor = state.child?.batch ?: BatchCursor(0, state.additions.size, decisions.orEmpty())
            val executed = state.validateBatch(calls).toMutableList()
            // A child decision is scoped to that interruption, even if a parent call has the same ID.
            val parentDecisions = cursor.decisions
            for (call in calls) if (call.native && parentDecisions[call.id] == false) throw NativeToolRejected(call)
            val transfer = calls.firstOrNull { agent.handoffFor(it) != null }
            val parallel = parallelResults(calls, parentDecisions)
            for (index in cursor.index until calls.size) {
                currentCoroutineContext().ensureActive()
                val call = calls[index]
                val decision = parentDecisions[call.id]
                if (call.serverLabel != null) {
                    state.append(listOf(buildJsonObject {
                        put("type", "mcp_approval_response")
                        put("approval_request_id", call.id)
                        put("approve", requireNotNull(decision))
                    }))
                    continue
                }
                if (call.native) {
                    val tool = agent.nativeTools.single { it.matches(call.arguments) }
                    check(!tool.needsApproval || decision == true)
                    event(RunEvent.ToolStarted(call))
                    val output = tracing.span(SpanData.function(call.name)) { call.linkOutput(tool.result(context, call)) }
                    event(RunEvent.ToolFinished(call, output.toString()))
                    state.append(listOf(output))
                    executed += annotate(call, output, ToolOrigin(tool.type))
                    continue
                }
                val handoff = agent.handoffFor(call)
                if (call == transfer) continue
                val output = when {
                    handoff != null -> "Multiple handoffs requested. Ignored."
                    decision == false -> "Tool call rejected by user."
                    else -> {
                        val tool = agent.tools.single { it.matches(call) }
                        if (state.child == null && call.id !in parallel) event(RunEvent.ToolStarted(call))
                        val child = tool.child
                        val result = if (child == null) parallel[call.id]
                            ?: tool.execute(context, call.arguments, decision == true, tracing)
                        else {
                            check(tool.enabled(context) && (!tool.needsApproval || decision == true))
                            val forward: (suspend (RunEvent.Nested) -> Unit)? =
                                if (send == null) null else { nested -> event(nested) }
                            val childResult = tracing.span(SpanData.function(tool.name)) {
                                child.invoke(context, call, cursor.copy(index = index), state.child, decisions, forward)
                            }
                            when (childResult) {
                                is ChildAgent.Result.Paused -> {
                                    state.child = childResult.checkpoint
                                    return RunResult.Pending(state, childResult.checkpoint.approvals)
                                }
                                is ChildAgent.Result.Completed -> {
                                    state.child = null
                                    state.completedChildren += childResult.usage
                                    childResult.output
                                }
                            }
                        }
                        event(RunEvent.ToolFinished(call, result))
                        result
                    }
                }
                val result = record(call, output)
                if (decision != false && handoff == null) {
                    executed += annotate(call, result, agent.tools.single { it.matches(call) }.origin)
                }
            }
            state.usedTools = true
            if (transfer != null) handoff(checkNotNull(agent.handoffFor(transfer)), transfer)
            else if (executed.isNotEmpty() && calls.none { it.caller?.str("type") == "program" }) {
                val stop = executed.firstOrNull { result ->
                    agent.tools.any { it.matches(result.call) && it.qualifiedName in agent.stopOnTools }
                }
                val final = agent.toolsToFinalOutput?.invoke(context, executed) ?: stop?.item?.requireStr("output")
                if (final != null) return complete(final)
            }
            return null
        }

        // Commit history and notify hooks in request order, regardless of completion order.
        private suspend fun parallelResults(calls: List<Approval>, decisions: Map<String, Boolean>?): Map<String, String> {
            if (toolConcurrency == 1 || calls.size < 2) return emptyMap()
            val batch = calls.map { call ->
                val tool = agent.tools.singleOrNull { it.matches(call) } ?: return emptyMap()
                if (tool.child != null || call.caller?.str("type") == "program") return emptyMap()
                call to tool
            }.filter { (call, _) -> decisions?.get(call.id) != false }
            return batch.chunked(toolConcurrency).flatMap { group ->
                group.forEach { (call, _) -> event(RunEvent.ToolStarted(call)) }
                coroutineScope {
                    group.map { (call, tool) -> async {
                        call.id to tool.execute(context, call.arguments, decisions?.get(call.id) == true, tracing)
                    } }.awaitAll()
                }
            }.toMap()
        }

        private suspend fun annotate(call: Approval, item: JsonObject, origin: ToolOrigin): ToolResult {
            val result = ToolResult(call, item, origin)
            val annotated = result.copy(customData = agent.customToolData?.invoke(context, result))
            state.toolResults += annotated
            return annotated
        }

        private fun record(call: Approval, output: String): JsonObject {
            val item = call.linkOutput(buildJsonObject {
                put("type", "function_call_output")
                put("call_id", call.id)
                put("output", output)
            })
            state.append(listOf(item))
            return item
        }

        private suspend fun handoff(transfer: Handoff<C, O>, call: Approval) {
            val next = transfer.target()
            tracing.span(SpanData.handoff(agent.name, next.name)) {
                record(call, "Transferred to ${next.name}")
                val filtered = transfer.filter(state.visible)
                require(!state.serverManaged || filtered == state.visible) { "Cannot filter server-managed history" }
                transfer.onTransfer(context, call.arguments)
                state.visible = filtered
                event(RunEvent.Transferred(agent.name, next.name))
                state.agent = next
                state.usedTools = false
                event(RunEvent.AgentStarted(next.name))
            }
        }

        private suspend fun recover(kind: RunFailure.Kind, error: Exception): RunResult.Completed<C, O> {
            currentCoroutineContext().ensureActive()
            val recovery = errorHandler?.recover(RunFailure(kind, error, state)) ?: throw error
            val output = agent.outputType.parse(recovery.output)
            if (recovery.includeInHistory) state.append(listOf(buildJsonObject {
                put("role", "assistant")
                put("content", recovery.output)
            }))
            return finishOutput(output)
        }

        private suspend fun complete(text: String): RunResult.Completed<C, O> {
            val output = try {
                agent.outputType.parse(text)
            } catch (e: IllegalArgumentException) {
                return recover(RunFailure.Kind.INVALID_FINAL_OUTPUT, e)
            }
            return finishOutput(output)
        }

        private suspend fun finishOutput(output: O): RunResult.Completed<C, O> {
            agent.outputGuardrails.check(context, output, tracing)
            currentCoroutineContext().ensureActive()
            state.saveSession(model)
            return RunResult.Completed(state, output)
        }
    }
}

private fun <C, O> pause(state: RunState<C, O>, calls: List<Approval>): RunResult.Pending<C, O>? {
    state.child?.let { checkpoint ->
        state.validateBatch(calls)
        checkNotNull(state.agent.tools.single { it.matches(checkpoint.parentCall) }.child).restore(checkpoint, state.context)
        return RunResult.Pending(state, checkpoint.approvals)
    }
    val approvals = state.agent.approvalsFor(calls)
    return if (approvals.isEmpty()) null else RunResult.Pending(state, approvals)
}

// Validate the entire batch before performing any local side effects.
private fun <C, O> calls(state: RunState<C, O>): List<Approval> {
    val prior = state.child?.let { state.additions.take(it.batch.outputStart) } ?: state.additions
    val ids = prior.mapNotNull { item ->
        when (item.str("type")) {
            "function_call_output", "custom_tool_call_output", "computer_call_output", "shell_call_output",
            "local_shell_call_output", "apply_patch_call_output" -> item.str("call_id")
            "mcp_approval_response" -> item.str("approval_request_id")
            else -> null
        }
    }.toMutableSet()
    val batch = state.responses.last().items("output")
    return batch.mapNotNull { item ->
        if (item.str("type") == "shell_call" && batch.any {
            it.str("type") == "shell_call_output" && it.str("call_id") == item.str("call_id")
        }) return@mapNotNull null // Executed by a hosted shell.
        val handler = state.agent.nativeTools.singleOrNull { item.str("namespace") == null && it.matches(item) }
        if (handler != null) {
            val id = item.requireStr("call_id")
            if (!ids.add(id)) throw ModelBehaviorException("Duplicate tool call ID")
            state.validateCaller(item, handler.definition)
            return@mapNotNull Approval(id, handler.name, item, native = true, caller = item["caller"] as? JsonObject)
        }
        val remote = when (item.str("type")) {
            "mcp_approval_request" -> true
            "function_call" -> false
            "computer_call", "custom_tool_call", "shell_call", "local_shell_call", "apply_patch_call" ->
                throw ModelBehaviorException("Unsupported local tool type")
            else -> return@mapNotNull null
        }
        val id = item.requireStr(if (remote) "id" else "call_id")
        if (!ids.add(id)) throw ModelBehaviorException("Duplicate tool call ID")
        val name = item.requireStr("name")
        val args = Json.parseToJsonElement(item.requireStr("arguments")).jsonObject
        val label = if (remote) item.requireStr("server_label") else null
        val call = Approval(id, name, args, label, caller = item["caller"] as? JsonObject, namespace = item.str("namespace"))
        val function = state.agent.tools.singleOrNull { it.matches(call) }
        if (!remote && function == null && (call.namespace != null || state.agent.handoffs.none { it.name == name }))
            throw ModelBehaviorException("Unknown tool or namespace")
        val definition = if (remote) state.agent.hostedTools.find { it.str("server_label") == label }
            else function?.definition()
        state.validateCaller(item, definition ?: JsonObject(emptyMap()))
        call
    }
}
