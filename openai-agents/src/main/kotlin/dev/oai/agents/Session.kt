package dev.oai.agents

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** Items use the Responses input format, in chronological order. Serialize runs sharing a session. */
interface Session {
    val sessionId: String
    suspend fun getItems(limit: Int? = null): List<JsonObject>
    suspend fun addItems(items: List<JsonObject>)
    suspend fun popItem(): JsonObject?
    suspend fun clearSession()
}

class InMemorySession(override val sessionId: String = UUID.randomUUID().toString()) : ReplaceableSession {
    private val history = mutableListOf<JsonObject>()
    private val mutex = Mutex()

    override suspend fun getItems(limit: Int?): List<JsonObject> = mutex.withLock {
        if (limit == null) history.toList() else history.takeLast(limit)
    }

    override suspend fun addItems(items: List<JsonObject>) = mutex.withLock { history += items }
    override suspend fun popItem(): JsonObject? = mutex.withLock { history.removeLastOrNull() }
    override suspend fun clearSession() = mutex.withLock { history.clear() }

    override suspend fun replaceItems(expected: List<JsonObject>, replacement: List<JsonObject>): Boolean =
        mutex.withLock {
            if (expected != history) return@withLock false
            history.clear()
            history.addAll(replacement)
            true
        }
}
