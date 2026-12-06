package dev.oai.agents

import dev.oai.client.strictSchema
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

class GuardrailTriggered(val name: String) : RuntimeException("Guardrail '$name' blocked the run")

/** Only agent input checks may overlap a model request. Opt in only if sending unchecked input is safe. */
class Guardrail<C, T>(
    val name: String,
    val runInParallel: Boolean = false,
    val allows: suspend (C, T) -> Boolean,
)

internal suspend fun <C, T> List<Guardrail<C, T>>.check(context: C, value: T, tracing: Tracing) {
    for (guard in this) tracing.span(SpanData.guardrail(guard.name)) { span ->
        val allowed = guard.allows(context, value)
        span.set("triggered", JsonPrimitive(!allowed))
        if (!allowed) throw GuardrailTriggered(guard.name)
    }
}

class OutputType<O>(val format: JsonObject? = null, val parse: (String) -> O) {
    companion object {
        val Text = OutputType { text -> text }

        fun <O> structured(name: String, serializer: KSerializer<O>): OutputType<O> =
            structured(name, strictSchema(serializer), serializer)

        fun <O> structured(name: String, schema: JsonObject, serializer: KSerializer<O>): OutputType<O> =
            OutputType(buildJsonObject {
                put("type", "json_schema")
                put("name", name)
                put("schema", schema)
                put("strict", true)
            }) { Json.decodeFromString(serializer, it) }
    }
}

internal val noArguments = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {}
    put("additionalProperties", false)
}

internal fun functionDefinition(name: String, description: String, parameters: JsonObject, strict: Boolean) =
    buildJsonObject {
        put("type", "function")
        put("name", name)
        put("description", description)
        put("parameters", parameters)
        put("strict", strict)
    }

class ToolTimeout(val name: String, val timeoutMillis: Long) : RuntimeException("Tool '$name' timed out")

internal suspend fun <T : Any> callWithTimeout(name: String, timeoutMillis: Long?, action: suspend () -> T): T {
    if (timeoutMillis == null) return action()
    require(timeoutMillis > 0)
    return withTimeoutOrNull(timeoutMillis) { action() } ?: throw ToolTimeout(name, timeoutMillis)
}

class FunctionTool<C>(
    val name: String,
    val description: String,
    val parameters: JsonObject = noArguments,
    val strict: Boolean = false,
    val needsApproval: Boolean = false,
    val enabled: suspend (C) -> Boolean = { true },
    val inputGuardrails: List<Guardrail<C, JsonObject>> = emptyList(),
    val outputGuardrails: List<Guardrail<C, String>> = emptyList(),
    val timeoutMillis: Long? = null,
    val origin: ToolOrigin = ToolOrigin("function"),
    val namespace: ToolNamespace? = null,
    val deferLoading: Boolean = false,
    val allowedCallers: Set<String> = setOf("direct"),
    val outputSchema: JsonObject? = null,
    private val invoke: suspend (C, JsonObject) -> String,
) {
    init {
        require(namespace == null || (namespace.name.isNotBlank() && namespace.name != name)) {
            "A function's own name is reserved for its deferred top-level namespace"
        }
        require(allowedCallers.isNotEmpty() && setOf("direct", "programmatic").containsAll(allowedCallers))
    }

    internal var child: ChildAgent<C, *>? = null

    fun definition(): JsonObject = JsonObject(functionDefinition(name, description, parameters, strict) +
        buildJsonObject {
            if (deferLoading) put("defer_loading", true)
            if ("programmatic" in allowedCallers) put("allowed_callers", JsonArray(allowedCallers.map { JsonPrimitive(it) }))
            outputSchema?.let { put("output_schema", it) }
        })

    suspend fun execute(
        context: C,
        arguments: JsonObject,
        approved: Boolean = false,
        tracing: Tracing = Tracing.disabled(),
    ): String = tracing.span(SpanData.function(qualifiedName)) { span ->
        check(enabled(context)) { "Tool '$name' is disabled" }
        check(!needsApproval || approved) { "Tool '$name' requires approval" }
        inputGuardrails.check(context, arguments, tracing)
        span.setSensitive("input", JsonPrimitive(arguments.toString()))
        val result = callWithTimeout(name, timeoutMillis) { invoke(context, arguments) }
        span.setSensitive("output", JsonPrimitive(result))
        outputGuardrails.check(context, result, tracing)
        result
    }
}

class Handoff<C, O>(
    val name: String,
    val description: String,
    val target: () -> Agent<C, O>,
    val parameters: JsonObject = noArguments,
    val filter: (List<JsonObject>) -> List<JsonObject> = { it },
    val onTransfer: suspend (C, JsonObject) -> Unit = { _, _ -> },
)

/** Hook callbacks are awaited and propagate failures. They can observe sensitive raw data. */
fun interface RunHook {
    suspend fun onEvent(event: RunEvent<*, *>)
}

@Serializable
data class ToolOrigin(
    val type: String, val mcpServerName: String? = null, val agentName: String? = null, val agentToolName: String? = null,
)

@Serializable
data class ToolResult(
    val call: Approval,
    val item: JsonObject,
    val origin: ToolOrigin,
    val customData: JsonElement? = null,
)

data class Agent<C, O>(
    val name: String,
    val model: String,
    val outputType: OutputType<O>,
    val instructions: String = "",
    val dynamicInstructions: (suspend (C) -> String)? = null,
    val settings: JsonObject = JsonObject(emptyMap()),
    val tools: List<FunctionTool<C>> = emptyList(),
    val hostedTools: List<JsonObject> = emptyList(),
    val handoffs: List<Handoff<C, O>> = emptyList(),
    val inputGuardrails: List<Guardrail<C, List<JsonObject>>> = emptyList(),
    val outputGuardrails: List<Guardrail<C, O>> = emptyList(),
    val hooks: List<RunHook> = emptyList(),
    val stopOnTools: Set<String> = emptySet(),
    val resetToolChoice: Boolean = true,
    val nativeTools: List<NativeTool<C>> = emptyList(),
    val customToolData: (suspend (C, ToolResult) -> JsonElement?)? = null,
    val toolsToFinalOutput: (suspend (C, List<ToolResult>) -> String?)? = null,
) {
    init {
        require(name.isNotBlank() && model.isNotBlank())
        val names = tools.map { it.qualifiedName } + handoffs.map { it.name } + nativeTools.map { it.name }
        require(names.distinct().size == names.size) { "Duplicate callable on '$name'" }
        require(tools.map { it.qualifiedName }.containsAll(stopOnTools)) { "Unknown stopOnTools name" }
    }

    /** Runs an isolated child agent. A pending child run is never implicitly authorized. */
    fun asTool(
        runner: Runner,
        name: String,
        description: String,
        needsApproval: Boolean = false,
        maxTurns: Int = 10,
        decide: (suspend (C, Approval) -> Boolean)? = null,
        render: (O) -> String = { it.toString() },
    ): FunctionTool<C> {
        val schema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("input") { put("type", "string") } }
            putJsonArray("required") { add("input") }
            put("additionalProperties", false)
        }
        return FunctionTool<C>(name, description, schema, strict = true, needsApproval = needsApproval,
            origin = ToolOrigin("agent_as_tool", agentName = this.name, agentToolName = name)) { ctx, args ->
            var result = runner.run(this, args.getValue("input").jsonPrimitive.content, ctx, maxTurns = maxTurns)
            while (result is RunResult.Pending) {
                val decideChild = checkNotNull(decide) { "Child agent '${this.name}' requires its own approval handler" }
                val decisions = result.approvals.associate { it.id to decideChild(ctx, it) }
                result = runner.resume(result, decisions)
            }
            render((result as RunResult.Completed).output)
        }.also { tool ->
            if (decide == null) tool.child = ChildAgent(runner, this, maxTurns, render)
        }
    }
}

class AgentBuilder<C, O> internal constructor() {
    var instructions = ""
    var dynamicInstructions: (suspend (C) -> String)? = null
    var settings = JsonObject(emptyMap())
    val tools = mutableListOf<FunctionTool<C>>()
    val hostedTools = mutableListOf<JsonObject>()
    internal val toolIncludes = mutableSetOf<String>()
    val handoffs = mutableListOf<Handoff<C, O>>()
    val inputGuardrails = mutableListOf<Guardrail<C, List<JsonObject>>>()
    val outputGuardrails = mutableListOf<Guardrail<C, O>>()
    val hooks = mutableListOf<RunHook>()
    val stopOnTools = mutableSetOf<String>()
    val nativeTools = mutableListOf<NativeTool<C>>()
    var customToolData: (suspend (C, ToolResult) -> JsonElement?)? = null
    var toolsToFinalOutput: (suspend (C, List<ToolResult>) -> String?)? = null
    var resetToolChoice = true

    fun tool(
        name: String, description: String, parameters: JsonObject = noArguments,
        strict: Boolean = false, needsApproval: Boolean = false, timeoutMillis: Long? = null,
        execute: suspend (C, JsonObject) -> String,
    ) {
        tools += FunctionTool(name, description, parameters, strict, needsApproval, timeoutMillis = timeoutMillis, invoke = execute)
    }

    fun <A> tool(
        name: String, description: String, serializer: KSerializer<A>, needsApproval: Boolean = false,
        timeoutMillis: Long? = null, execute: suspend (C, A) -> String,
    ) {
        tool(name, description, strictSchema(serializer), strict = true, needsApproval = needsApproval, timeoutMillis = timeoutMillis) { ctx, args ->
            execute(ctx, Json.decodeFromJsonElement(serializer, args))
        }
    }

    fun handoff(name: String, description: String, target: Agent<C, O>) {
        handoffs += Handoff(name, description, { target })
    }
}

fun <C> agent(name: String, model: String, build: AgentBuilder<C, String>.() -> Unit = {}) =
    agent(name, model, OutputType.Text, build)

fun <C, O> agent(
    name: String, model: String, outputType: OutputType<O>, build: AgentBuilder<C, O>.() -> Unit = {},
): Agent<C, O> = with(AgentBuilder<C, O>().apply(build)) {
    Agent(name, model, outputType, instructions, dynamicInstructions, includingToolResults(), tools.toList(), hostedTools.toList(),
        handoffs.toList(), inputGuardrails.toList(), outputGuardrails.toList(), hooks.toList(), stopOnTools.toSet(),
        resetToolChoice, nativeTools.toList(), customToolData, toolsToFinalOutput)
}
