package dev.oai.client

import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse

class HelpersTest {
    private val empty = buildJsonObject {}

    @Test fun webhookVerification() = mockApi { _, client ->
        // Generated with Python hmac.digest(b"secret", b"id.123.{}", "sha256").
        val headers = mapOf("Webhook-Id" to "id", "webhook-timestamp" to "123",
            "webhook-signature" to "v1,bad v1,5cgPY04KjZQI89BeJ4SpEZQ3w2jwC71V7rdwtlUFnKM=")
        fun verify(body: String, now: Long) = client.webhooks.unwrap(body.encodeToByteArray(),
            headers, "whsec_c2VjcmV0", 20, Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC))
        assertEquals(empty, verify("{}", 143))
        val event = client.webhooks.unwrapEvent("""{"type":"response.completed","data":{"id":"r"}}""".encodeToByteArray(),
            headers + ("webhook-signature" to "v1,hOMGohHQA4hn8MSMrqfCigXJ8ckXJqyVseFdpvEUacQ="), "secret", 20,
            Clock.fixed(Instant.ofEpochSecond(123), ZoneOffset.UTC))
        assertIs<dev.oai.client.models.WebhookResponseCompleted>(event.variant)

        assertFailsWith<InvalidWebhookSignature> { verify("{ }", 123) }
        assertFailsWith<InvalidWebhookSignature> { verify("{}", 144) }
        assertFailsWith<InvalidWebhookSignature> { verify("{}", 102) }
    }

    @Test fun orderedParts() = mockApi { server, client ->
        val file = Files.createTempFile("parts", ".txt")
        try {
            Files.writeString(file, "ABC")
            for (id in listOf("upload", "a", "b", "done"))
                server.enqueue(MockResponse().setBody("""{"id":"$id"}"""))
            assertEquals("done", client.uploads.uploadFileChunked(file, "user_data", "text/plain", 2).id)
            assertEquals("/v1/uploads", server.takeRequest().path)
            assertContains(server.takeRequest().body.readUtf8(), "\r\nAB\r\n")
            assertContains(server.takeRequest().body.readUtf8(), "\r\nC\r\n")
            assertEquals("""{"part_ids":["a","b"]}""", server.takeRequest().body.readUtf8())
        } finally { Files.deleteIfExists(file) }
    }

    @Test fun pollingHelpers() = mockApi { server, client ->
        fun reply(status: String = "completed") = server.enqueue(MockResponse()
            .setHeader("openai-poll-after-ms", "1")
            .setBody("""{"id":"f","thread_id":"t","status":"$status"}"""))
        reply("processing"); reply("processed")
        assertEquals("processed", client.files.waitForProcessing("f").status)
        reply(); reply("queued"); reply("failed")
        assertEquals("failed", client.videos.createAndPoll(empty).status)
        reply(); reply("requires_action")
        assertEquals("requires_action", client.beta.threads.createAndRunPoll(empty).status)
        reply(); reply()
        client.beta.threads.runs.createAndPoll("t", empty)
        reply(); reply()
        client.beta.threads.runs.submitToolOutputsAndPoll("t", "f", empty)
        val file = FilePart("file", "a.txt", byteArrayOf(65))
        reply(); reply()
        client.vectorStores.files.createAndPoll("v", empty)
        reply(); reply(); reply()
        client.vectorStores.files.uploadAndPoll("v", file)
        reply(); reply(); reply("in_progress"); reply()
        assertEquals("completed", client.vectorStores.fileBatches.uploadAndPoll("v", listOf(file)).status)
        val requests = List(server.requestCount) { server.takeRequest() }
        assertEquals("/v1/vector_stores/v/file_batches/f", requests.last().path)
        assertEquals("true", requests.last().getHeader("X-Stainless-Poll-Helper"))
        assertEquals("""{"file_ids":["f"]}""", requests[requests.lastIndex - 2].body.readUtf8())
    }
}
