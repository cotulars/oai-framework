package dev.oai.agents

import dev.oai.client.OpenAIClient
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** File-backed history. Add org.xerial:sqlite-jdbc at runtime to use this backend. */
class SQLiteSession(override val sessionId: String, file: Path) : ReplaceableSession {
    private val url = "jdbc:sqlite:${file.toAbsolutePath()}"

    private suspend fun <T> transaction(write: Boolean, action: Connection.() -> T): T =
        withContext(Dispatchers.IO) {
            DriverManager.getConnection(url).use { db ->
                db.createStatement().use { sql ->
                    sql.execute("PRAGMA busy_timeout = 5000")
                    sql.execute("CREATE TABLE IF NOT EXISTS oai_history (seq INTEGER PRIMARY KEY, session TEXT NOT NULL, item TEXT NOT NULL)")
                    sql.execute("CREATE INDEX IF NOT EXISTS oai_session ON oai_history(session,seq)")
                    sql.execute(if (write) "BEGIN IMMEDIATE" else "BEGIN")
                    try {
                        db.action().also { sql.execute("COMMIT") }
                    } catch (t: Throwable) {
                        runCatching { sql.execute("ROLLBACK") }
                        throw t
                    }
                }
            }
        }

    private fun Connection.read(limit: Int? = null): List<JsonObject> =
        prepareStatement("SELECT item FROM oai_history WHERE session=? ORDER BY seq DESC LIMIT ?").use {
            it.setString(1, sessionId)
            it.setInt(2, limit ?: -1)
            it.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(Json.parseToJsonElement(rows.getString(1)).jsonObject)
                }.asReversed()
            }
        }

    private fun Connection.append(items: List<JsonObject>) {
        prepareStatement("INSERT INTO oai_history(session,item) VALUES (?,?)").use {
            it.setString(1, sessionId)
            for (item in items) {
                it.setString(2, item.toString())
                it.addBatch()
            }
            it.executeBatch()
        }
    }

    private fun Connection.remove(lastOnly: Boolean) {
        val where = if (lastOnly) "seq=(SELECT MAX(seq) FROM oai_history WHERE session=?)" else "session=?"
        prepareStatement("DELETE FROM oai_history WHERE $where").use {
            it.setString(1, sessionId)
            it.executeUpdate()
        }
    }

    override suspend fun getItems(limit: Int?): List<JsonObject> {
        require(limit == null || limit >= 0)
        return transaction(false) { read(limit) }
    }
    override suspend fun addItems(items: List<JsonObject>) = transaction(true) { append(items) }
    override suspend fun clearSession() = transaction(true) { remove(false) }
    override suspend fun popItem() = transaction(true) { read(1).firstOrNull()?.also { remove(true) } }
    override suspend fun replaceItems(expected: List<JsonObject>, replacement: List<JsonObject>) =
        transaction(true) {
            if (read() != expected) false else {
                remove(false)
                append(replacement)
                true
            }
        }
}

/** Remote history. Serialize access to a conversation. Multi-request mutations are not atomic. */
class ConversationsSession(private val client: OpenAIClient, override val sessionId: String) : Session {
    private val itemsApi get() = client.conversations.items

    companion object {
        suspend fun create(client: OpenAIClient): ConversationsSession {
            val conversation = client.conversations.create(buildJsonObject {})
            return ConversationsSession(client, conversation.json.getValue("id").jsonPrimitive.content)
        }
    }

    override suspend fun getItems(limit: Int?): List<JsonObject> {
        require(limit == null || limit >= 0)
        if (limit == 0) return emptyList()
        val recent = itemsApi.listPages(sessionId, query = buildJsonObject {
            put("order", "desc")
            put("limit", minOf(limit ?: 100, 100))
        }).transform { page -> page.json.getValue("data").jsonArray.forEach { emit(it.jsonObject) } }
        return (if (limit == null) recent else recent.take(limit)).toList().asReversed()
    }

    override suspend fun addItems(items: List<JsonObject>) {
        items.chunked(20).forEach { chunk ->
            itemsApi.create(sessionId, buildJsonObject { put("items", JsonArray(chunk)) })
        }
    }

    override suspend fun popItem() = getItems(1).firstOrNull()?.also {
        itemsApi.delete(sessionId, it.getValue("id").jsonPrimitive.content)
    }

    override suspend fun clearSession() {
        getItems().forEach { itemsApi.delete(sessionId, it.getValue("id").jsonPrimitive.content) }
    }
}
