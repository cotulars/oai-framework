package dev.oai.agents

import kotlinx.serialization.json.*

data class ToolNamespace(val name: String, val description: String)

internal fun JsonObject.hasProgrammaticTools() = (get("tools") as? JsonArray)
    ?.any { it.jsonObject.str("type") == "programmatic_tool_calling" } == true

internal fun JsonObject.callers(): Set<String> =
    (get("allowed_callers") as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet() ?: setOf("direct")

internal fun List<JsonObject>.flattenNamespaces(): List<JsonObject> =
    flatMap { if (it.str("type") == "namespace") it.items("tools") else listOf(it) }

internal suspend fun <C, O> Agent<C, O>.definitions(context: C): List<JsonObject> {
    val groups = tools.filter { it.enabled(context) }.groupBy { it.namespace }
    val namespaces = groups.keys.filterNotNull()
    require(namespaces.distinctBy { it.name }.size == namespaces.size) { "Conflicting tool namespaces" }
    val functions = groups.flatMap { (namespace, members) ->
        val definitions = members.map { it.definition() }
        if (namespace == null) definitions else listOf(buildJsonObject {
            put("type", "namespace")
            put("name", namespace.name)
            put("description", namespace.description)
            put("tools", JsonArray(definitions))
        })
    }
    val entries = functions + handoffs.map { functionDefinition(it.name, it.description, it.parameters, false) } +
        hostedTools + nativeTools.map { it.definition }
    val flat = entries.flattenNamespaces()
    val search = entries.count { it.str("type") == "tool_search" }
    val programs = entries.count { it.str("type") == "programmatic_tool_calling" }
    val deferred = flat.any { it["defer_loading"] == JsonPrimitive(true) }
    val callable = flat.any { "programmatic" in it.callers() }
    require(search <= 1 && (!deferred || search == 1)) { "Deferred tools require exactly one tool_search" }
    require(programs <= 1 && (!callable || programs == 1)) { "Programmatic tools require one program host" }
    require(programs == 0 || callable || "prompt" in settings ||
        (search == 1 && (deferred || namespaces.isNotEmpty()))) { "No tools callable from programs" }
    return entries
}

internal fun <C, O> RunState<C, O>.validateCaller(item: JsonObject, definition: JsonObject) {
    val caller = item["caller"]?.takeUnless { it == JsonNull }?.jsonObject
    val mode = when (caller?.requireStr("type")) {
        null, "direct" -> "direct"
        "program" -> {
            val id = caller.requireStr("caller_id")
            val parent = visible.any { it.str("type") == "program" && it.str("call_id") == id }
            val done = visible.any { it.str("type") == "program_output" && it.str("call_id") == id }
            val enabled = agent.hostedTools.any { it.str("type") == "programmatic_tool_calling" }
            if (!enabled || !parent || done) throw ModelBehaviorException("Tool call has no active parent program")
            "programmatic"
        }
        else -> throw ModelBehaviorException("Unknown tool caller")
    }
    if (mode !in definition.callers()) throw ModelBehaviorException("Tool does not permit this caller")
}

internal fun Approval.linkOutput(output: JsonObject): JsonObject = buildJsonObject {
    output.forEach { (k, v) -> put(k, v) }
    caller?.let { put("caller", it) }
    namespace?.let { put("namespace", it) }
}

internal val FunctionTool<*>.qualifiedName: String get() = namespace?.let { "${it.name}.$name" } ?: name

internal fun FunctionTool<*>.matches(call: Approval): Boolean {
    if (call.native || call.serverLabel != null || name != call.name) return false
    return namespace?.name == call.namespace || (namespace == null && deferLoading && call.namespace == name)
}

// Identity uses separate fields. A disabled function must not become callable just because
// an enabled tool in a different namespace has the same name.
internal fun JsonObject.advertisedFunctions(): Set<Pair<String?, String>> = buildSet {
    for (entry in (this@advertisedFunctions["tools"] as? JsonArray).orEmpty()) {
        val tool = entry.jsonObject
        when (tool.str("type")) {
            "namespace" -> for (child in tool.items("tools")) {
                if (child.str("type") == "function") add(tool.requireStr("name") to child.requireStr("name"))
            }
            "function" -> {
                val name = tool.requireStr("name")
                add(null to name)
                if (tool["defer_loading"] == JsonPrimitive(true)) add(name to name)
            }
        }
    }
}
