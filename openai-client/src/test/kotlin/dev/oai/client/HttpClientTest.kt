package dev.oai.client

import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import kotlin.test.*

internal fun mockApi(test: suspend (MockWebServer, OpenAIClient) -> Unit) = runBlocking {
    MockWebServer().use { server ->
        OpenAIClient(
            apiKey = "test-secret", baseUrl = server.url("/v1/").toString(),
            organization = "org", project = "proj", adminApiKey = "test-admin",
            timeoutMillis = 3000,
        ).use { client -> test(server, client) }
    }
}

class HttpClientTest {
    @Test fun authQueryAndBinary() = mockApi { server, client ->
        val content = byteArrayOf(0, 1, 2, -1)
        server.enqueue(MockResponse().setBody(Buffer().write(content)).setHeader("X-Request-ID", "req-1"))
        val response = client.request("GET", "/files/${pathSegment("file/one ?#")}/content",
            query = buildJsonObject { putJsonArray("array") { add("a+b"); add("x=y") } })
        assertEquals("req-1", response.requestId)
        assertContentEquals(content, response.bytes)
        val sent = server.takeRequest()
        assertEquals("Bearer test-secret", sent.getHeader("Authorization"))
        assertEquals("org", sent.getHeader("OpenAI-Organization"))
        assertEquals("proj", sent.getHeader("OpenAI-Project"))
        assertEquals("/v1/files/file%2Fone%20%3F%23/content", sent.requestUrl!!.encodedPath)
        assertEquals(listOf("a+b", "x=y"), sent.requestUrl!!.queryParameterValues("array[]"))
        server.enqueue(MockResponse().setBody("{}"))
        client.request("GET", "/organization/users", options = RequestOptions(admin = true))
        assertEquals("Bearer test-admin", server.takeRequest().getHeader("Authorization"))
        assertFailsWith<IllegalArgumentException> { client.request("GET", "//other.test") }
    }

    @Test fun retryThenSurfaceTypedError() = mockApi { server, client ->
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After-Ms", 1))
        server.enqueue(MockResponse().setResponseCode(400).setHeader("x-request-id", "req-2")
            .setBody("""{"error":{"code":"wrong_model","param":"model","message":"Unknown"}}"""))
        val error = assertFailsWith<ApiException.BadRequest> {
            client.responses.create("test", "Hello", RequestOptions(headers = mapOf("Idempotency-Key" to "stable")))
        }
        assertEquals("wrong_model", error.code)
        assertEquals("model", error.param)
        assertEquals("Unknown", error.detail)
        assertEquals("req-2", error.requestId)
        repeat(2) {
            val sent = server.takeRequest()
            assertEquals("stable", sent.getHeader("Idempotency-Key"))
            assertEquals("""{"model":"test","input":"Hello"}""", sent.body.readUtf8())
        }
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setHeader("x-should-retry", "false"))
        assertFailsWith<ApiException.ServerError> { client.request("GET", "/models") }
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", 121))
        assertFailsWith<ApiException.RateLimit> { client.request("GET", "/models") }
        assertEquals(4, server.requestCount)
    }

    @Test fun timeoutDoesNotReplayWhenDisabled() = mockApi { server, client ->
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertFailsWith<RequestTimeoutException> {
            client.request("GET", "/models", options = RequestOptions(timeoutMillis = 200, maxRetries = 0))
        }
        assertEquals(1, server.requestCount)
    }

    @Test fun multipartAndSdp() = mockApi { server, client ->
        server.enqueue(MockResponse())
        client.request("POST", "/files", buildJsonObject { put("purpose", "assistants") },
            files = listOf(FilePart("file", "input.txt", "example".encodeToByteArray(), "text/plain")))
        val sent = server.takeRequest()
        assertContains(sent.getHeader("Content-Type")!!, "multipart/form-data")
        val payload = sent.body.readUtf8()
        listOf("assistants", "input.txt", "text/plain", "example").forEach { assertContains(payload, it) }
        server.enqueue(MockResponse())
        client.request("POST", "/realtime/calls", JsonPrimitive("v=0\r\n"),
            options = RequestOptions(headers = mapOf("Content-Type" to "application/sdp")))
        assertEquals("v=0\r\n", server.takeRequest().body.readUtf8())
    }

    @Test fun sseFramingAndEarlyStop() = mockApi { server, client ->
        server.enqueue(MockResponse().setChunkedBody(
            "\uFEFF:heartbeat\rid: 10\revent: hello\r\ndata: Привет\ndata: 😀\r\rdata: ok\n\ndata: [DONE]\n\ndata: extra\n\n", 1)
            .setHeader("x-request-id", "req-3"))
        val events = client.stream("GET", "/events").toList()
        assertEquals(listOf("Привет\n😀", "ok"), events.map { it.data })
        assertEquals("hello", events[0].event)
        assertEquals("10", events[1].id)
        assertEquals("req-3", events[0].requestId)
        server.enqueue(MockResponse().setBody("data: 1\n\ndata: 2\n\n"))
        assertEquals("1", client.stream("GET", "/events").first().data)
        server.enqueue(MockResponse().setBody("data: {\"error\":{\"message\":\"problem\"}}\n\n"))
        assertFailsWith<StreamException> { client.stream("GET", "/events").map { it.json() }.toList() }
        assertEquals(3, server.requestCount)
    }

    @Test fun binaryStreamAndUnknownEvents() = mockApi { server, client ->
        val bytes = ByteArray(50_000) { it.toByte() }
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(bytes), 99))
        val received = Buffer()
        client.files.contentBytes("file").collect { received.write(it) }
        assertContentEquals(bytes, received.readByteArray())

        val payload = """{"id":"run","error":{"new":"value"}}"""
        server.enqueue(MockResponse().setBody("event: thread.run.future\ndata: $payload\n\n"))
        val envelope = client.beta.threads.runs.stream("thread", JsonObject(emptyMap())).single()
        assertEquals(JsonPrimitive("thread.run.future"), envelope.json.jsonObject["event"])
        assertEquals(Json.parseToJsonElement(payload), envelope.json.jsonObject["data"])

        val future = """{"type":"response.future","extra":[3]}"""
        server.enqueue(MockResponse().setBody("data: $future\n\n"))
        val event = client.responses.stream("model", "input").single()
        assertIs<ResponsesEvent.Other>(event)
        assertEquals(Json.parseToJsonElement(future), event.raw)
    }

    @Test fun paginateCursorConversationNextAndToken() = mockApi { server, client ->
        for (rule in Pagination.entries.filter { it != Pagination.NONE }) {
            server.enqueue(MockResponse().setBody("""{"has_more":true,"data":[{"id":"item"}],"last_id":"last","next":"next"}"""))
            server.enqueue(MockResponse().setBody("""{"has_more":false,"data":[]}"""))
            val pages = client.pages("GET", "/pages", query = buildJsonObject { put("limit", 1) }, pagination = rule)
            assertEquals(2, pages.count())
            server.takeRequest()
            val sent = server.takeRequest().requestUrl!!
            assertEquals("1", sent.queryParameter("limit"))
            val key = if (rule == Pagination.TOKEN) "page" else "after"
            val value = when (rule) {
                Pagination.CURSOR -> "item"
                Pagination.CONVERSATION -> "last"
                else -> "next"
            }
            assertEquals(value, sent.queryParameter(key))
        }
        repeat(2) { server.enqueue(MockResponse().setBody("""{"data":[{"id":"loop"}]}""")) }
        assertFailsWith<IllegalStateException> { client.pages("GET", "/loop").collect() }
    }
}
