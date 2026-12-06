package dev.oai.agents

import dev.oai.client.OpenAIClient
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class PersistentSessionTest {
    private val one = buildJsonObject { put("id", "one") }
    private val two = buildJsonObject { put("id", "two") }
    private val both = listOf(one, two)

    @Test fun sqliteRoundTrip() = runBlocking {
        val file = Files.createTempFile("history", ".db")
        try {
            SQLiteSession("a", file).addItems(both)
            val session = SQLiteSession("a", file)
            val other = SQLiteSession("b", file)
            other.addItems(both)
            assertEquals(both, session.getItems())
            assertEquals(listOf(two), session.getItems(1))
            assertFalse(session.replaceItems(listOf(one), emptyList()))
            assertTrue(session.replaceItems(both, listOf(one)))
            assertEquals(one, session.popItem())
            assertNull(session.popItem())
            assertEquals(both, other.getItems())
            other.clearSession()
            assertTrue(other.getItems().isEmpty())
        } finally { Files.deleteIfExists(file) }
    }

    @Test fun conversationRoundTrip() = runBlocking {
        MockWebServer().use { server ->
            fun reply(data: String) = server.enqueue(MockResponse().setBody(data))
            OpenAIClient("test", server.url("/v1/").toString(), timeoutMillis = 3000).use { client ->
                reply("""{"id":"conversation"}""")
                val session = ConversationsSession.create(client)
                assertEquals("/v1/conversations", server.takeRequest().path)
                reply("{}")
                session.addItems(both)
                assertEquals(JsonArray(both), Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["items"])
                reply("""{"data":[$two,$one],"has_more":false}""")
                assertEquals(both, session.getItems())
                assertContains(server.takeRequest().path!!, "order=desc")
                reply("""{"data":[$two],"has_more":true,"last_id":"two"}""")
                reply("{}")
                assertEquals(two, session.popItem())
                assertContains(server.takeRequest().path!!, "limit=1")
                assertEquals("/v1/conversations/conversation/items/two", server.takeRequest().path)
                reply("""{"data":[$one],"has_more":false}""")
                reply("{}")
                session.clearSession()
                server.takeRequest()
                assertEquals("DELETE", server.takeRequest().method)
            }
        }
    }
}
