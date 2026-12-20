package dev.oai.client

import dev.oai.client.models.AssistantMessageItemResource
import dev.oai.client.models.SessionEvent
import dev.oai.client.models.TurnResource
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.*

data class AgentTurnResult<T>(
    val turn: TurnResource,
    val messages: List<AssistantMessageItemResource>,
    val outputParsed: T? = null,
) {
    val sessionId: String get() = requireNotNull(turn.sessionId)
    val turnId: String get() = requireNotNull(turn.id)
    private val texts: List<String> get() = messages.flatMap { message ->
        message.json.getValue("content").jsonArray.mapNotNull { part ->
            if (part.jsonObject.stringField("type") == "output_text") part.jsonObject.stringField("text") else null
        }
    }
    val outputText: String get() = texts.joinToString("")

    fun <R> parse(type: DeserializationStrategy<R>, json: Json = Json): AgentTurnResult<R> = try {
        val parsed = texts.map { json.decodeFromString(type, it) }
        AgentTurnResult(turn, messages, parsed.first())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw AgentOutputParseException(this)
    }
}

class AgentOutputParseException(val result: AgentTurnResult<*>) :
    OpenAIException("Could not parse the completed agent output")

class AgentTurnException(
    val reason: String,
    val sessionId: String?,
    val turn: TurnResource?,
    val messages: List<AssistantMessageItemResource>,
    val requiredActions: List<JsonElement>,
    cause: Exception? = null,
) : OpenAIException("Could not collect agent turn ($reason)", cause)

typealias HostedTool = suspend (JsonObject) -> JsonElement

data class HostedToolFailure(
    val sessionId: String,
    val turnId: String,
    val callId: String,
    val name: String,
    val stage: String,
    val cause: Exception,
)

private fun JsonObject.stringField(name: String) = this[name]?.jsonPrimitive?.contentOrNull

fun BetaAgentsSessionsResource.stream(
    sessionId: String, input: String, handlers: Map<String, HostedTool> = emptyMap(),
    options: RequestOptions = RequestOptions(), onToolError: suspend (HostedToolFailure) -> Unit = {},
): HostedTurn {
    require(input.isNotEmpty())
    val messages = buildJsonArray {
        addJsonObject {
            put("role", "user")
            putJsonArray("content") { addJsonObject { put("type", "input_text"); put("text", input) } }
        }
    }
    return stream(sessionId, messages, handlers, options, onToolError)
}

/** Requires exclusive write access to an idle hosted session. Cancelling collection closes
 * the subscription without cancelling the backend turn. Collect each turn only once.
 */
fun BetaAgentsSessionsResource.stream(
    sessionId: String, input: JsonArray, handlers: Map<String, HostedTool> = emptyMap(),
    options: RequestOptions = RequestOptions(), onToolError: suspend (HostedToolFailure) -> Unit = {},
): HostedTurn {
    require(input.isNotEmpty())
    val tools = handlers.toMap()
    val request = options.copy(headers = options.headers.filterKeys { !it.equals("Idempotency-Key", true) })
    val inputKey = options.headers.entries.firstOrNull { it.key.equals("Idempotency-Key", true) }?.value
    val started = AtomicBoolean()
    val stream = flow {
        check(started.compareAndSet(false, true)) { "A hosted turn can only be consumed once" }
        require(retrieve(sessionId, options = request).status == "idle") { "Session is not idle" }
        val subscription = request.copy(headers = mapOf(
            "OpenAI-Beta" to "agents=v1", "Accept" to "text/event-stream"
        ) + request.headers)
        val state = TurnState(sessionId, retainMessages = false)
        val calls = mutableSetOf<Pair<String, String>>()
        val recent = LinkedHashSet<String>()
        val source = client.subscribe("/agents/sessions/${pathSegment(sessionId)}/events", subscription) {
            submit(sessionId, buildJsonObject {
                put("type", "agent.session.input.message")
                put("input", input)
            }, request, inputKey)
        }
        source.takeWhile { frame ->
            val event = SessionEvent(Json.parseToJsonElement(frame.data).jsonObject)
            val id = event.json.stringField("event_id")
            if (id != null && !recent.add(id)) return@takeWhile true
            if (recent.size > 1024) recent.remove(recent.first())
            state.accept(event)
            emit(event)
            if (event.type == "agent.session.turn.item.added") {
                val call = event.json.getValue("item").jsonObject
                val handler = tools[call.stringField("name")]
                if (handler != null && call.stringField("type") == "function_call") {
                    val turn = requireNotNull(call.stringField("turn_id"))
                    val callId = requireNotNull(call.stringField("call_id"))
                    if (calls.add(turn to callId)) {
                        val result = invokeTool(sessionId, turn, callId, call, handler, onToolError)
                        submit(sessionId, result, request)
                    }
                }
            }
            !state.done
        }.collect {}
        check(state.done) { "Session event stream ended before the end of the turn" }
    }
    return HostedTurn(sessionId, stream, tools.keys)
}

private suspend fun BetaAgentsSessionsResource.submit(
    id: String, item: JsonObject, options: RequestOptions, key: String? = null,
) {
    val request = options.copy(headers = options.headers + ("Idempotency-Key" to (key ?: UUID.randomUUID().toString())))
    val body = buildJsonObject { putJsonArray("events") { add(item) } }
    val call = item.stringField("call_id")
    val delays = listOf(100L, 300L, 600L).iterator()
    while (true) {
        try {
            events.create(id, body, options = request)
            return
        } catch (e: ApiException.BadRequest) {
            // The item may arrive just before the server registers the pending call.
            if (call == null || e.code != "invalid_request_error" || e.detail != "Unknown pending tool call: $call" ||
                !delays.hasNext()) throw e
            delay(delays.next())
        }
    }
}

private suspend fun invokeTool(
    session: String, turn: String, id: String, call: JsonObject, handler: HostedTool,
    onError: suspend (HostedToolFailure) -> Unit,
): JsonObject = buildJsonObject {
    put("type", "agent.session.input.tool_result")
    put("turn_id", turn)
    put("call_id", id)
    var stage = "arguments"
    try {
        val raw = call.getValue("arguments")
        val args = (if (raw is JsonPrimitive) Json.parseToJsonElement(raw.content) else raw).jsonObject
        requireJsonNumbers(args)
        stage = "execution"
        val output = handler(args)
        stage = "output"
        require(output !is JsonPrimitive || output.isString || output == JsonNull) {
            "Expected text, a JSON object, a content array, or null"
        }
        requireJsonNumbers(output)
        put("output", if (output is JsonObject) JsonPrimitive(output.toString()) else output)
        put("success", true)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        put("success", false)
        put("error", "Tool handler failed.")
        try {
            onError(HostedToolFailure(session, turn, id, call.stringField("name")!!, stage, e))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Observers must not prevent submission of a failure result.
        }
    }
}

private fun requireJsonNumbers(value: JsonElement) {
    when (value) {
        is JsonObject -> value.values.forEach(::requireJsonNumbers)
        is JsonArray -> value.forEach(::requireJsonNumbers)
        is JsonPrimitive -> if (!value.isString && value != JsonNull && value.booleanOrNull == null)
            require(value.doubleOrNull?.isFinite() == true)
    }
}

class HostedTurn internal constructor(
    val sessionId: String,
    val events: Flow<SessionEvent>,
    private val handlers: Set<String>,
) {
    /** Collect final messages, optionally observing each event before tool execution. */
    suspend fun finalResult(onEvent: suspend (SessionEvent) -> Unit = {}): AgentTurnResult<Unit> =
        collectTurn(events, sessionId, handlers, onEvent)
}

/** Collect the initial turn from a streaming hosted session creation request. */
suspend fun Flow<SessionEvent>.finalResult(
    onEvent: suspend (SessionEvent) -> Unit = {},
): AgentTurnResult<Unit> = collectTurn(this, null, emptySet(), onEvent)

private suspend fun collectTurn(
    source: Flow<SessionEvent>, id: String?, handlers: Set<String>, onEvent: suspend (SessionEvent) -> Unit,
): AgentTurnResult<Unit> {
    val state = TurnState(id, retainMessages = true)
    try {
        source.takeWhile { event ->
            state.accept(event)
            onEvent(event)
            when {
                event.type == "agent.session.expired" -> throw state.error("expired")
                event.type == "agent.session.failed" || state.turn?.status == "failed" -> throw state.error("failed")
                state.turn?.status == "cancelled" -> throw state.error("cancelled")
                state.actions.any {
                    it.jsonObject.stringField("type") != "function_call" || it.jsonObject.stringField("name") !in handlers
                } -> throw state.error("requires_action")
            }
            !state.done
        }.collect {}
    } catch (e: CancellationException) {
        throw e
    } catch (e: AgentTurnException) {
        throw e
    } catch (e: Exception) {
        throw state.error("observation_failed", e)
    }
    val turn = state.turn
    if (!state.done || turn?.status != "completed") throw state.error("incomplete")
    return AgentTurnResult(turn, state.messages())
}

private class TurnState(private var session: String?, private val retainMessages: Boolean) {
    var turn: TurnResource? = null
    var actions: List<JsonElement> = emptyList()
    var done = false
    private val items = mutableMapOf<String, Pair<Int, AssistantMessageItemResource>>()
    fun messages() = items.values.sortedBy { it.first }.map { it.second }
    fun error(reason: String, cause: Exception? = null) =
        AgentTurnException(reason, session, turn, messages(), actions, cause)

    fun accept(event: SessionEvent) {
        val json = event.json
        val snapshot = json["session"] as? JsonObject
        val id = json.stringField("session_id") ?: snapshot?.stringField("id")
        require(id == null || session == null || session == id) { "Unexpected session in event stream" }
        if (session == null) session = id
        val ended = turn?.status in setOf("completed", "failed", "cancelled")
        when (event.type) {
            "agent.session.turn.created" -> if (turn == null) {
                val root = TurnResource(json.getValue("turn").jsonObject)
                if (root.subagentId == null) {
                    require(!root.id.isNullOrBlank() && root.sessionId == session && session != null)
                    turn = root
                }
            }
            "agent.session.turn.completed", "agent.session.turn.cancelled", "agent.session.turn.failed" ->
                if (turn != null && json.stringField("turn_id") == turn?.id) {
                    val terminal = TurnResource(json.getValue("turn").jsonObject)
                    require(terminal.id == turn?.id && terminal.sessionId == session &&
                        terminal.status == event.type?.substringAfterLast('.'))
                    turn = terminal
                    actions = emptyList()
                }
            "agent.session.turn.item.done" -> if (retainMessages && turn != null) {
                val item = AssistantMessageItemResource(json.getValue("item").jsonObject)
                if (item.turnId == turn?.id && item.type == "message" && item.phase != "commentary" &&
                    item.status == "completed") {
                    items[requireNotNull(item.id)] = json.getValue("output_index").jsonPrimitive.int to item
                }
            }
            "agent.session.requires_action" -> actions = requireNotNull(snapshot).getValue("required_actions").jsonArray
            "agent.session.in_progress" -> actions = emptyList()
            "agent.session.failed", "agent.session.expired" -> done = true
            "agent.session.idle" -> done = ended
            "agent.session.budget_reached" -> done = id != null && (turn == null || ended)
        }
    }
}

fun BetaAgentsSessionsArtifactsResource.forResult(result: AgentTurnResult<*>): AgentResultArtifacts =
    forResult(result.sessionId, result.turnId)
