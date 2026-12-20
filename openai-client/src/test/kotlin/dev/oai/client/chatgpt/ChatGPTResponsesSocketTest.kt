package dev.oai.client.chatgpt

import dev.oai.client.ResponsesEvent
import dev.oai.client.SocketException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class ChatGPTResponsesSocketTest {
    private class Peer(api: MockWebServer) : WebSocketListener() {
        val messages = Channel<JsonObject>(8)
        val closed = CompletableDeferred<Unit>()
        private val socket = CompletableDeferred<WebSocket>()
        init { api.enqueue(MockResponse().withWebSocketUpgrade(this)) }

        override fun onOpen(webSocket: WebSocket, response: Response) { socket.complete(webSocket) }
        override fun onMessage(webSocket: WebSocket, text: String) {
            check(messages.trySend(Json.parseToJsonElement(text).jsonObject).isSuccess)
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.complete(Unit) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(Unit) }

        suspend fun emit(event: String) { assertTrue(socket.await().send(event)) }
        suspend fun done(id: String) {
            emit("""{"type":"response.completed","response":{"id":"$id","output_text":"ok"}}""")
        }
    }

    @Test fun continuationIsBoundToTheAuthenticatedSocket() = fixture {
        val session = login.signIn()
        val peer = Peer(api)
        session.connectResponses().use { socket ->
            val upgrade = api.takeRequest()
            assertEquals("/v1/responses", upgrade.path)
            assertEquals("Bearer oauth-access", upgrade.getHeader("Authorization"))
            assertNull(upgrade.getHeader("OpenAI-Project"))
            assertFailsWith<IllegalStateException> { socket.respond("m", "hello", continuePrevious = true) }
            assertFailsWith<IllegalArgumentException> {
                socket.respond(buildJsonObject {
                    put("model", "m")
                    put("input", "hi")
                    put("previous_response_id", "another_socket")
                })
            }
            coroutineScope {
                val first = async { socket.respond("m", "hello") }
                val request = peer.messages.receive()
                assertEquals(Json.parseToJsonElement(
                    """{"type":"response.create","store":false,"model":"m","input":[{"role":"user","content":"hello"}]}"""),
                    request)
                assertFailsWith<IllegalStateException> { socket.respond("m", "concurrent") }
                peer.done("resp_1")
                assertEquals("ok", first.await().outputText)
                val second = async { socket.stream("m", "again", continuePrevious = true).toList() }
                assertEquals("resp_1", peer.messages.receive().string("previous_response_id"))
                peer.emit("""{"type":"response.output_text.delta","delta":"ok"}""")
                peer.done("resp_2")
                val events = second.await()
                assertEquals("ok", assertIs<ResponsesEvent.TextDelta>(events.first()).delta)
                assertIs<ResponsesEvent.Completed>(events.last())
            }
        }
        assertEquals(1, api.requestCount)
    }

    @Test fun earlyCollectionExitAndTerminalErrorsCloseTheTransport() = fixture {
        val session = login.signIn()
        for (fail in listOf(false, true)) {
            val peer = Peer(api)
            session.connectResponses().use { socket ->
                coroutineScope {
                    val request = async {
                        if (fail) {
                            val error = assertFailsWith<ChatGPTStreamException> { socket.respond("m", "hello") }
                            assertEquals("subscription_sharing_usage_limit_exceeded", error.code)
                        } else assertIs<ResponsesEvent.TextDelta>(socket.stream("m", "hello").first())
                    }
                    peer.messages.receive()
                    if (fail) peer.emit("""{"type":"error","error":{"code":"subscription_sharing_usage_limit_exceeded"}}""")
                    else peer.emit("""{"type":"response.output_text.delta","delta":"partial"}""")
                    request.await()
                    peer.closed.await()
                    assertFailsWith<SocketException> { socket.respond("m", "again") }
                }
            }
        }
        assertEquals(2, api.requestCount)
    }

    @Test fun signOutClosesOnlyTheSelectedAccountAndCannotBeBypassedByAnOldSocket() = fixture {
        val first = login.signIn()
        clientId = "oaiapp_second"
        val other = login.signIn()
        val one = Peer(api)
        val two = Peer(api)
        first.connectResponses().use { original ->
            other.connectResponses().use { active ->
                auth.enqueue(MockResponse().setBody("{}"))
                assertEquals(ChatGPTSignOut.LOCAL_ONLY, login.signOut(first.account))
                one.closed.await()
                assertFailsWith<ChatGPTAuthException> { original.respond("m", "hello") }
                assertFalse(two.closed.isCompleted)
                coroutineScope {
                    val request = async { active.respond("m", "hello") }
                    two.messages.receive()
                    two.done("resp_2")
                    assertEquals("ok", request.await().outputText)
                }
                // Another instance can also sign out through the same protected store.
                auth.enqueue(MockResponse().setBody("{}"))
                newLogin().use { it.signOut(other.account) }
                assertFailsWith<ChatGPTAuthException> { active.respond("m", "again") }
                two.closed.await()
            }
        }
        assertTrue(one.messages.tryReceive().isFailure)
        assertTrue(two.messages.tryReceive().isFailure)
    }
}
