package dev.oai.agents

import dev.oai.client.RealtimeEvent
import dev.oai.client.RealtimeSession
import kotlinx.serialization.json.*

/**
 * One tracker per conversation. Positions are absolute milliseconds of audio heard, not
 * received. Report finished items to avoid truncating them on a later interruption.
 */
class RealtimePlaybackTracker {
    private data class Part(val item: String, val index: Int)
    private data class Position(val response: String, var millis: Int = 0)
    private val queued = mutableMapOf<Part, Position>()

    @Synchronized internal fun received(event: RealtimeEvent.AudioDelta) {
        val part = Part(event.raw.requireStr("item_id"), event.raw.getValue("content_index").jsonPrimitive.int)
        val response = event.raw.requireStr("response_id")
        queued.getOrPut(part) {
            check(queued.size < 256) { "Too many unplayed audio parts. Report finished items." }
            Position(response)
        }
    }

    /** Returns false for a stale update after interruption or release. */
    @Synchronized fun played(itemId: String, audioEndMs: Int, contentIndex: Int = 0): Boolean {
        val position = queued[Part(itemId, contentIndex)] ?: return false
        require(audioEndMs >= position.millis)
        position.millis = audioEndMs
        return true
    }

    /** Call only after generation has ended AND playback of this part is complete. */
    @Synchronized fun finished(itemId: String, contentIndex: Int = 0) {
        queued.remove(Part(itemId, contentIndex))
    }

    @Synchronized internal fun responses(): Set<String> = queued.values.map { it.response }.toSet()

    /**
     * Removes the unheard suffix of buffered audio from the server's conversation.
     * Use for a local stop after generation has completed. For active generation, call
     * session.cancelResponse(responseId) and let RealtimeAgent handle the cancelled event.
     */
    suspend fun truncate(session: RealtimeSession, responseId: String) {
        val parts = synchronized(this) {
            queued.filterValues { it.response == responseId }.also { queued.keys.removeAll(it.keys) }
        }
        for ((part, position) in parts) session.truncateItem(part.item, position.millis, part.index)
    }
}
