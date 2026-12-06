package dev.oai.agents

import dev.oai.client.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import java.util.UUID

/**
 * Kotlin functions shared by Realtime and Responses-backed GPT-Live. For a multi-agent
 * workflow register an [Agent.asTool], or use [Runner.streamLive] with client delegation.
 */
class VoiceTools<C>(
    tools: List<FunctionTool<C>>,
    private val context: C,
    private val approve: VoiceApproval = { false },
) {
    private val registry = tools.associateBy { it.name }

    init {
        require(registry.size == tools.size) { "Duplicate voice tool name" }
        require(tools.all { it.namespace == null && !it.deferLoading && it.allowedCallers == setOf("direct") }) {
            "VoiceTools requires direct functions without namespaces or deferred loading"
        }
    }

    /** Include as session.delegation.responses.tools in the startup configuration. */
    suspend fun definitions(): JsonArray =
        JsonArray(registry.values.filter { it.enabled(context) }.map { it.definition() })

    /** Strip settings specific to Responses before updating Realtime session tools. */
    suspend fun realtimeDefinitions(): JsonArray =
        JsonArray(definitions().map { JsonObject(it.jsonObject - "strict" - "output_schema") })

    /** Use after configuring the session with [realtimeDefinitions]. */
    fun stream(session: RealtimeSession): Flow<RealtimeEvent> = flow {
        val seen = VoiceIds()
        session.events.processWork { event, submit ->
            // Arguments-done events are also sent for interrupted responses. Only
            // a completed response can authorize submission of a batch.
            if (event is RealtimeEvent.ResponseDone && event.response.requireStr("status") == "completed") {
                submitRealtime(event.response.items("output"), seen, session, submit = submit)
            }
            emit(event)
        }
    }

    internal fun submitRealtime(
        items: List<JsonObject>, seen: VoiceIds, session: RealtimeSession,
        notify: suspend (RealtimeAgentEvent) -> Unit = {}, submit: SubmitVoiceWork,
    ) {
        val calls = calls(items, seen)
        if (calls.isNotEmpty()) submit {
            execute(calls, "conversation.item.create", notify) { session.send(it) }
        }
    }

    /** Use with Responses delegation and Kotlin function tools on the Live backend. */
    fun stream(session: LiveSession): Flow<LiveEvent> = flow {
        val seen = VoiceIds()
        val responses = mutableMapOf<String?, Batch>()
        session.events.processWork { event, submit ->
            if (event is LiveEvent.DelegationCreated) require(event.target == "responses") {
                "VoiceTools requires Responses delegation"
            }
            if (event is LiveEvent.Response) {
                val id = event.delegationId
                val nested = event.event
                when (nested.type) {
                    "response.created" -> {
                        val response = nested.raw.getValue("response").jsonObject.requireStr("id")
                        check(responses.size < 128 && id !in responses) { "Unexpected concurrent Live responses" }
                        responses[id] = Batch(response)
                    }
                    "response.output_item.done" -> {
                        val item = nested.raw.getValue("item").jsonObject
                        if (item.requireStr("type") == "function_call") {
                            val items = responses.getValue(id).items
                            check(items.size < 256) { "Too many pending Live calls" }
                            items += item
                        }
                    }
                    "response.completed" -> {
                        val batch = responses.remove(id)
                        if (batch != null) {
                            check(batch.id == nested.raw.getValue("response").jsonObject.requireStr("id")) {
                                "Mismatched Live response"
                            }
                            // Lifecycle snapshots have empty output even if tool results are required.
                            val calls = calls(batch.items, seen)
                            if (calls.isNotEmpty()) submit {
                                execute(calls, "response.item.create") { session.send(it) }
                            }
                        }
                    }
                    "response.failed", "response.incomplete", "response.cancelled" -> responses.remove(id)
                }
            }
            emit(event)
        }
    }

    private class Batch(val id: String, val items: MutableList<JsonObject> = mutableListOf())
    private class Call<C>(val id: String, val tool: FunctionTool<C>, val args: JsonObject)

    private fun calls(items: List<JsonObject>, seen: VoiceIds): List<Call<C>> = items.mapNotNull { item ->
        if (item.requireStr("type") != "function_call") return@mapNotNull null
        require(item["namespace"] == null || item["namespace"] == JsonNull) { "Unexpected tool namespace" }
        item["caller"]?.takeUnless { it == JsonNull }?.let {
            require(it.jsonObject.requireStr("type") == "direct") { "Unexpected voice tool caller" }
        }
        val id = item.requireStr("call_id")
        if (!seen.add(id)) return@mapNotNull null
        val tool = registry[item.requireStr("name")] ?: error("Unknown voice tool")
        Call(id, tool, Json.parseToJsonElement(item.requireStr("arguments")).jsonObject)
    }

    private suspend fun execute(
        calls: List<Call<C>>, command: String, notify: suspend (RealtimeAgentEvent) -> Unit = {},
        send: suspend (JsonObject) -> Unit,
    ) {
        for (call in calls) {
            currentCoroutineContext().ensureActive()
            val request = Approval(call.id, call.tool.name, call.args)
            val result = if (call.tool.needsApproval && !approve(request)) {
                notify(RealtimeAgentEvent.ToolDenied(request))
                "Tool call denied."
            } else {
                notify(RealtimeAgentEvent.ToolStarted(request))
                currentCoroutineContext().ensureActive()
                call.tool.execute(context, call.args, approved = true).also {
                    notify(RealtimeAgentEvent.ToolFinished(request, it))
                }
            }
            send(buildJsonObject {
                put("type", command)
                put("event_id", UUID.randomUUID().toString())
                putJsonObject("item") {
                    put("type", "function_call_output")
                    put("call_id", call.id)
                    put("output", result)
                }
            })
        }
        send(buildJsonObject {
            put("type", "response.create")
            put("event_id", UUID.randomUUID().toString())
        })
    }
}
