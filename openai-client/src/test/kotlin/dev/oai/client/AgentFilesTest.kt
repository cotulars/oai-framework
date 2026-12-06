package dev.oai.client

import dev.oai.client.models.TurnResource
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class AgentFilesTest {
    private fun fixture(block: suspend (OpenAIClient, MockWebServer, Path) -> Unit): Unit = runBlocking {
        val dir = Files.createTempDirectory("agent-files-")
        try {
            MockWebServer().use { server ->
                OpenAIClient("key", server.url("/").toString(), maxRetries = 0).use { client ->
                    block(client, server, dir)
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun prepareDirectoryPreservesPathsAndDeduplicatesMatches() = fixture { client, server, dir ->
        Files.writeString(dir.resolve("a.txt"), "a")
        Files.createDirectory(dir.resolve("src"))
        Files.writeString(dir.resolve("src/b.txt"), "b")
        Files.writeString(dir.resolve("skip.dat"), "skip")
        for (i in 1..2) server.enqueue(MockResponse().setBody("""{"id":"file-$i"}"""))
        val prepared = client.beta.agents.environments.files.prepareDirectory(
            dir, "/workspace/data", listOf("**/*.txt", "a.txt"),
        )
        assertEquals(listOf("file-1", "file-2"), prepared.uploadedFileIds)
        assertEquals(
            listOf("/workspace/data/a.txt", "/workspace/data/src/b.txt"),
            prepared.files.map { it.json.getValue("path").jsonPrimitive.content },
        )
        assertEquals(2, server.requestCount)
        assertContains(server.takeRequest().body.readUtf8(), "user_data")
    }

    @Test fun rejectsInvalidSelectionBeforeSending() = fixture { client, server, dir ->
        val resource = client.beta.agents.environments.files
        val file = Files.writeString(dir.resolve("a.txt"), "a")
        for (path in listOf("/other/a", "/workspace/../a", "/workspace/.codex/a", "/workspace/outputs")) {
            assertFailsWith<IllegalArgumentException> { resource.prepare(mapOf(path to file)) }
        }
        assertFailsWith<IllegalArgumentException> {
            resource.prepare(mapOf("/workspace/a" to file, "/workspace/a/b" to file))
        }
        assertFailsWith<IllegalArgumentException> {
            resource.prepareDirectory(dir, "/workspace", listOf("../*"))
        }
        Files.createSymbolicLink(dir.resolve("link"), file)
        assertFailsWith<IllegalArgumentException> { resource.prepareDirectory(dir, "/workspace", listOf("*")) }
        assertEquals(0, server.requestCount)
    }

    @Test fun partialFailureRetainsUploadIdsForCleanup() = fixture { client, server, dir ->
        val file = Files.writeString(dir.resolve("a.txt"), "a")
        val resource = client.beta.agents.environments.files
        repeat(2) {
            server.enqueue(MockResponse().setBody("""{"id":"file-1"}"""))
            server.enqueue(MockResponse().setResponseCode(400))
        }
        val preparation = assertFailsWith<AgentFilePreparationException> {
            resource.prepare(mapOf("/workspace/a" to file, "/workspace/b" to file))
        }
        assertEquals(listOf("file-1"), preparation.prepared.uploadedFileIds)
        val staging = assertFailsWith<AgentFileStagingException> {
            resource.upload("env-1", file, "/workspace/a")
        }
        assertEquals("file-1", staging.uploadedFileId)
        repeat(3) { server.takeRequest() }
        val request = server.takeRequest()
        assertEquals("/agents/environments/env-1/files", request.path)
        assertEquals(
            Json.parseToJsonElement("""{"type":"file_id","file_id":"file-1","path":"/workspace/a"}"""),
            Json.parseToJsonElement(request.body.readUtf8()),
        )
    }

    @Test fun artifactsRequireOneExactTurnAndPathAcrossPages() = fixture { client, server, dir ->
        val turn = TurnResource(buildJsonObject { put("session_id", "s"); put("id", "t") })
        val artifacts = client.beta.agents.sessions.artifacts.forResult(AgentTurnResult<Unit>(turn, emptyList()))
        val match = """{"id":"art","session_id":"s","turn_id":"t","path":"out"}"""
        val other = """{"id":"prev","session_id":"s","turn_id":"old","path":"out"}"""
        server.enqueue(MockResponse().setBody("""{"data":[$other],"has_more":true,"last_id":"prev"}"""))
        server.enqueue(MockResponse().setBody("""{"data":[$match],"has_more":false}"""))
        server.enqueue(MockResponse().setBody("contents"))
        val target = dir.resolve("out")
        assertEquals("art", artifacts.download("out", target).id)
        assertEquals("contents", Files.readString(target))
        server.takeRequest()
        assertContains(server.takeRequest().path.orEmpty(), "after=prev")
        assertEquals("/agents/sessions/s/artifacts/art/content", server.takeRequest().path)
        server.enqueue(MockResponse().setBody("""{"data":[$match,$match],"has_more":false}"""))
        assertFailsWith<IllegalArgumentException> { artifacts.content("out") }
        server.enqueue(MockResponse().setBody("""{"data":[$other],"has_more":false}"""))
        assertFailsWith<IllegalArgumentException> { artifacts.content("out") }
    }
}
