package dev.oai.agents

import dev.oai.client.RealtimeEvent
import dev.oai.client.RealtimeSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicReference

/** Switches instructions and callable tools on the existing Realtime conversation. */
class RealtimeHandoff<C>(
    val name: String,
    val description: String,
    val parameters: JsonObject = noArguments,
    val needsApproval: Boolean = false,
    val enabled: suspend (C) -> Boolean = { true },
    val inputGuardrails: List<Guardrail<C, JsonObject>> = emptyList(),
    val target: suspend (C, JsonObject) -> RealtimeAgent<C>,
)

class RealtimeAgent<C>(
    val name: String,
    val instructions: String = "",
    val tools: List<FunctionTool<C>> = emptyList(),
    val handoffs: List<RealtimeHandoff<C>> = emptyList(),
    val outputGuardrails: List<Guardrail<C, String>> = emptyList(),
    val dynamicInstructions: (suspend (C) -> String)? = null,
)

sealed interface RealtimeAgentEvent {
    data class Raw(val event: RealtimeEvent) : RealtimeAgentEvent
    data class Active(val agentName: String) : RealtimeAgentEvent
    data class ToolStarted(val call: Approval) : RealtimeAgentEvent
    data class ToolFinished(val call: Approval, val result: String) : RealtimeAgentEvent
    data class ToolDenied(val call: Approval) : RealtimeAgentEvent
    /** Exactly one decision is accepted. The decision expires with the running session. */
    class ApprovalRequired internal constructor(val call: Approval) : RealtimeAgentEvent {
        private val decision = CompletableDeferred<Boolean>()
        fun approve() = decision.complete(true)
        fun reject() = decision.complete(false)
        internal suspend fun waitForDecision() = decision.await()
        internal fun expire() = decision.cancel()
    }
    data class AudioInterrupted(val responseId: String) : RealtimeAgentEvent
    /** Discard any locally buffered audio for this response. Some speech may already be audible. */
    data class Blocked(val responseId: String, val guardrail: String) : RealtimeAgentEvent
}

private class Binding<C>(val agent: RealtimeAgent<C>, val tools: VoiceTools<C>) {
    val installed = CompletableDeferred<Unit>()
}

private class RealtimeTurn<C>(val binding: Binding<C>) {
    val transcript = StringBuilder()
    var checked = 0
    var violation: String? = null
    val blocked get() = violation != null
    var hasAudio = false
    var interrupted = false
}

/**
 * Owns session updates for the duration of collection. Begin input on [RealtimeAgentEvent.Active].
 * Guardrails inspect accumulated text/audio transcript every [checkInterval] characters and on
 * completion. Keep checks quick as they suspend event collection. Already emitted audio cannot
 * be recalled. Failed session updates and malformed calls end the run without replay.
 */
fun <C> RealtimeAgent<C>.stream(
    session: RealtimeSession,
    context: C,
    checkInterval: Int = 64,
    playback: RealtimePlaybackTracker? = null,
    interactiveApprovals: Boolean = false,
    preApprovalChecks: Boolean = false,
    maxGuardrailCorrections: Int = 0,
    approve: VoiceApproval? = null,
): Flow<RealtimeAgentEvent> = channelFlow {
    require(checkInterval > 0)
    require(maxGuardrailCorrections >= 0)
    var corrections = 0
    require(!interactiveApprovals || approve == null) { "Choose interactive approvals or an approval callback" }
    val seen = VoiceIds()
    val turns = mutableMapOf<String, RealtimeTurn<C>>()
    val active = AtomicReference<Binding<C>?>()
    val pending = AtomicReference<Binding<C>?>()

    suspend fun install(agent: RealtimeAgent<C>) {
        val transfers = agent.handoffs.map { handoff ->
            FunctionTool<C>(handoff.name, handoff.description, handoff.parameters,
                needsApproval = handoff.needsApproval, enabled = handoff.enabled,
                inputGuardrails = handoff.inputGuardrails) { ctx, args ->
                val next = handoff.target(ctx, args)
                install(next)
                "Transferred to ${next.name}."
            }
        }
        val functions = agent.tools + transfers
        val tools = VoiceTools(functions, context) { call ->
            val tool = functions.first { it.name == call.name }
            if (!tool.enabled(context)) false
            else if (preApprovalChecks && tool.inputGuardrails.any { !it.allows(context, call.arguments) }) false
            else if (interactiveApprovals) {
                val request = RealtimeAgentEvent.ApprovalRequired(call)
                try {
                    send(request)
                    request.waitForDecision()
                } finally {
                    request.expire()
                }
            } else approve?.invoke(call) ?: false
        }
        val definitions = tools.realtimeDefinitions()
        val instructions = agent.dynamicInstructions?.invoke(context) ?: agent.instructions
        val next = Binding(agent, tools)
        check(pending.compareAndSet(null, next))
        session.update(buildJsonObject {
            put("type", "realtime")
            put("instructions", instructions)
            put("tools", definitions)
        })
        withTimeout(30_000) { next.installed.await() }
    }

    suspend fun interrupt(id: String, turn: RealtimeTurn<C>?) {
        if (turn?.interrupted == true) return
        if (turn?.hasAudio != true && id !in playback?.responses().orEmpty()) return
        turn?.interrupted = true
        send(RealtimeAgentEvent.AudioInterrupted(id))
        playback?.truncate(session, id)
    }

    suspend fun checkOutput(id: String, turn: RealtimeTurn<C>, completed: Boolean) {
        val size = turn.transcript.length
        if (turn.blocked || size == turn.checked || (!completed && size - turn.checked < checkInterval)) return
        val text = turn.transcript.toString()
        turn.checked = size
        for (guard in turn.binding.agent.outputGuardrails) {
            if (!guard.allows(context, text)) {
                turn.violation = guard.name
                if (!completed) session.cancelResponse(id)
                interrupt(id, turn)
                send(RealtimeAgentEvent.Blocked(id, guard.name))
                return
            }
        }
    }

    session.events.processWork { event, submit ->
        when (event.type) {
            "session.created" -> submit { install(this@stream) }
            "session.updated" -> {
                val next = checkNotNull(pending.getAndSet(null)) { "Unexpected session update" }
                active.set(next)
                next.installed.complete(Unit)
                send(RealtimeAgentEvent.Active(next.agent.name))
            }
            "error" -> check(pending.get() == null) { "Realtime agent configuration failed" }
            "response.created" -> {
                val id = event.raw.getValue("response").jsonObject.requireStr("id")
                check(turns.size < 128 && id !in turns)
                turns[id] = RealtimeTurn(checkNotNull(active.get()) { "Wait for the agent before requesting output" })
            }
            "input_audio_buffer.speech_started" -> {
                val queued = playback?.responses().orEmpty() + turns.filterValues { it.hasAudio }.keys
                for (id in queued) interrupt(id, turns[id])
            }
            "response.output_audio.delta", "response.audio.delta" -> {
                val turn = turns.getValue(event.raw.requireStr("response_id"))
                if (turn.interrupted || turn.blocked) return@processWork
                turn.hasAudio = true
                playback?.received(event as RealtimeEvent.AudioDelta)
            }
            "response.output_text.delta", "response.text.delta",
            "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> {
                val id = event.raw.requireStr("response_id")
                val turn = turns.getValue(id)
                if (event is RealtimeEvent.TranscriptDelta) turn.hasAudio = true
                if (!turn.blocked && turn.binding.agent.outputGuardrails.isNotEmpty()) {
                    turn.transcript.append(event.raw.requireStr("delta"))
                    check(turn.transcript.length <= 1_000_000)
                    checkOutput(id, turn, completed = false)
                }
            }
            "response.done" -> {
                val response = (event as RealtimeEvent.ResponseDone).response
                val id = response.requireStr("id")
                val turn = turns.remove(id) ?: return@processWork
                if (response.str("status") == "cancelled") interrupt(id, turn)
                checkOutput(id, turn, completed = true)
                if (turn.blocked) {
                    if (corrections < maxGuardrailCorrections && session.correctIfCurrent(id,
                            "The ${turn.violation} guardrail blocked your response. Provide a safe replacement.")) {
                        corrections++
                    }
                    return@processWork
                }
                if (response.requireStr("status") == "completed") {
                    val calls = response.items("output").filter { it.str("type") == "function_call" }
                    val binding = turn.binding
                    val hasTransfer = calls.any { call -> binding.agent.handoffs.any { it.name == call.str("name") } }
                    check(!hasTransfer || calls.size == 1) { "A handoff must be the only call in a response" }
                    binding.tools.submitRealtime(calls, seen, session, notify = { send(it) }) { action ->
                        submit {
                            check(active.get() === binding) { "Stale tool call after handoff" }
                            action()
                        }
                    }
                }
            }
        }
        if (event.raw.str("response_id")?.let { turns[it]?.blocked } != true) {
            send(RealtimeAgentEvent.Raw(event))
        }
    }
}.buffer(0)
