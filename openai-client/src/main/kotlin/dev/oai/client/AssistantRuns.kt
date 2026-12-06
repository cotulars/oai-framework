package dev.oai.client

import dev.oai.client.models.AssistantStreamEvent
import dev.oai.client.models.MessageObject
import dev.oai.client.models.RunObject
import dev.oai.client.models.RunStepObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

data class AssistantRunResult(
    val run: RunObject,
    val messages: List<MessageObject>,
    val steps: List<RunStepObject>,
)

data class AssistantRunSnapshot(
    val event: AssistantStreamEvent,
    val run: RunObject?,
    val messages: List<MessageObject>,
    val steps: List<RunStepObject>,
)

/** Includes the original event and the state after merging its indexed deltas. */
fun Flow<AssistantStreamEvent>.snapshots(): Flow<AssistantRunSnapshot> = flow {
    val state = RunState()
    collect { event ->
        state.apply(event)
        emit(AssistantRunSnapshot(event, state.run, state.messages(), state.steps()))
    }
}

/** Collect a streamed run. Check run.status for required actions. */
suspend fun Flow<AssistantStreamEvent>.finalRun(): AssistantRunResult {
    val state = RunState()
    collect { state.apply(it) }
    if (!state.terminal) throw IncompleteOutputException("Stream ended before a terminal run state")
    return AssistantRunResult(requireNotNull(state.run), state.messages(), state.steps())
}

private class RunState {
    var run: RunObject? = null
    var terminal = false
    private val messages = linkedMapOf<String, JsonObject>()
    private val steps = linkedMapOf<String, JsonObject>()

    fun messages() = messages.values.map { MessageObject(it) }
    fun steps() = steps.values.map { RunStepObject(it) }

    fun apply(event: AssistantStreamEvent) {
        val name = event.json["event"]?.jsonPrimitive?.contentOrNull ?: return
        val data = event.json["data"]
        if (name == "error") throw StreamException(ServerEvent(data.toString(), name, null, null))
        if (data !is JsonObject) return
        when (name) {
            "thread.run.completed", "thread.run.requires_action", "thread.run.cancelled",
            "thread.run.expired", "thread.run.failed", "thread.run.incomplete" -> {
                run = RunObject(data)
                terminal = true
            }
            "thread.run.created", "thread.run.queued", "thread.run.in_progress", "thread.run.cancelling" ->
                run = RunObject(data)
            "thread.message.created", "thread.message.in_progress", "thread.message.completed",
            "thread.message.incomplete", "thread.message.delta" ->
                update(messages, data, name.endsWith(".delta"))
            "thread.run.step.created", "thread.run.step.in_progress", "thread.run.step.completed",
            "thread.run.step.failed", "thread.run.step.cancelled", "thread.run.step.expired", "thread.run.step.delta" ->
                update(steps, data, name.endsWith(".delta"))
        }
    }

    private fun update(records: MutableMap<String, JsonObject>, data: JsonObject, delta: Boolean) {
        val id = data.getValue("id").jsonPrimitive.content
        records[id] = if (delta) merge(records.getValue(id), data.getValue("delta")).jsonObject else data
    }
}

private fun merge(old: JsonElement?, change: JsonElement): JsonElement = when {
    old is JsonObject && change is JsonObject -> JsonObject(old + change.mapValues { (key, value) ->
        if (key == "index" || key == "type") value else merge(old[key], value)
    })
    old is JsonArray && change is JsonArray -> {
        val items = old.toMutableList()
        for (entry in change) {
            val index = (entry as? JsonObject)?.get("index")?.jsonPrimitive?.int
            if (index == null || index == items.size) items.add(entry)
            else items[index] = merge(items[index], entry)
        }
        JsonArray(items)
    }
    old is JsonPrimitive && change is JsonPrimitive && old.isString && change.isString ->
        JsonPrimitive(old.content + change.content)
    old is JsonPrimitive && change is JsonPrimitive && old.longOrNull != null && change.longOrNull != null ->
        JsonPrimitive(old.long + change.long)
    old is JsonPrimitive && change is JsonPrimitive && old.doubleOrNull != null && change.doubleOrNull != null ->
        JsonPrimitive(old.double + change.double)
    else -> change
}
