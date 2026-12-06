package dev.oai.agents

import dev.oai.client.LiveEvent
import dev.oai.client.LiveSession
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

/** Called outside the audio receive loop. Never infer approval from a transcript. */
typealias VoiceApproval = suspend (Approval) -> Boolean

internal class VoiceConversation<C>(
    private val runner: Runner,
    private var agent: Agent<C, String>,
    private val context: C,
    private val history: Session,
    private val approve: VoiceApproval,
) {
    suspend fun reply(text: String): String {
        var result = runner.run(agent, text, context, history)
        while (true) {
            when (val current = result) {
                is RunResult.Completed -> {
                    agent = current.lastAgent
                    return current.output
                }
                is RunResult.Pending -> result = runner.resume(
                    current, current.approvals.associate { it.id to approve(it) },
                )
            }
        }
    }
}

data class TranscriptFragment(val role: String, val text: String, val startMillis: Long, val endMillis: Long)

/** Newly observed fragments through the delegation's offset. Previous runs belong to session history. */
data class LiveTask(val id: String, val offsetMillis: Long, val transcript: List<TranscriptFragment>) {
    /** Keep exact spacing inside each speaker's text and provide it to the backend as user data. */
    fun asInput(): String {
        val user = transcript.filter { it.role == "user" }.joinToString("") { it.text }
        if (user.isBlank()) return ""
        return buildJsonObject {
            put("user_transcript", user)
            put("assistant_transcript", transcript.filter { it.role == "assistant" }.joinToString("") { it.text })
        }.toString()
    }
}

/**
 * Collect this instead of [LiveSession.events] for client delegation. One worker serializes
 * backend runs while audio keeps flowing. Speaker interruption does not cancel authorized work.
 * [input] may combine the latest transcript with app state or return blank to request clarification.
 */
fun <C> Runner.streamLive(
    session: LiveSession,
    agent: Agent<C, String>,
    context: C,
    history: Session = InMemorySession(),
    approve: VoiceApproval = { false },
    input: suspend (LiveTask) -> String = { it.asInput() },
): Flow<LiveEvent> = flow {
    val conversation = VoiceConversation(this@streamLive, agent, context, history, approve)
    val fragments = ArrayDeque<TranscriptFragment>()
    val handled = VoiceIds()
    session.events.processWork { event, submit ->
        when (event) {
            is LiveEvent.TranscriptDelta -> {
                val role = if (event.input) "user" else "assistant"
                if (fragments.size == 1024) fragments.removeFirst()
                fragments.addLast(TranscriptFragment(role, event.delta, event.startMs, event.endMs))
            }
            is LiveEvent.DelegationCreated -> {
                require(event.target == "client") {
                    "streamLive requires client delegation"
                }
                val id = event.id
                if (handled.add(id)) {
                    val offset = event.raw.getValue("offset_ms").jsonPrimitive.long
                    val current = fragments.filter { it.startMillis <= offset }
                    fragments.removeAll { it.startMillis <= offset }
                    val task = LiveTask(id, offset, current.sortedBy { it.startMillis })
                    submit {
                        val request = input(task)
                        val reply = if (request.isBlank()) "Please ask the user to clarify the request."
                            else conversation.reply(request)
                        session.appendCommentary(reply, id)
                    }
                }
            }
            else -> Unit
        }
        emit(event)
    }
}

// Never evict old IDs: a replay after eviction could repeat a side effect.
internal class VoiceIds {
    private val ids = HashSet<String>()
    fun add(id: String): Boolean {
        require(id.isNotBlank()) { "Missing voice task ID" }
        if (!ids.add(id)) return false
        check(ids.size <= 10_000) { "Voice task limit exceeded" }
        return true
    }
}

internal typealias SubmitVoiceWork = (suspend () -> Unit) -> Unit

internal suspend fun <E> Flow<E>.processWork(onEvent: suspend (E, SubmitVoiceWork) -> Unit) = coroutineScope {
    val pending = Channel<suspend () -> Unit>(16)
    val worker = launch(Dispatchers.Default) {
        for (action in pending) {
            ensureActive()
            try {
                action()
            } catch (e: CancellationException) {
                // A tool's own timeout must not silently kill only the worker.
                ensureActive()
                throw IllegalStateException("Voice task cancelled", e)
            }
        }
    }
    try {
        collect { event ->
            onEvent(event) { task ->
                check(pending.trySend(task).isSuccess) { "Voice task queue full" }
            }
        }
    } finally {
        worker.cancel()
        pending.cancel()
    }
}
