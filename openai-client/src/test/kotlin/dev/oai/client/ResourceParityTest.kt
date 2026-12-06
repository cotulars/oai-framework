package dev.oai.client

import dev.oai.client.models.ApiModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.*

/** Exercise every registered public method against a loopback HTTP server.
 * Inputs are the normalized wire examples captured by tools/reference.py.
 */
class ResourceParityTest {
    private val spec = listOf(File("spec"), File("../spec")).first { File(it, "python.json").isFile }
    private val python = Json.parseToJsonElement(File(spec, "python.json").readText()).jsonObject
    private val result = buildJsonObject { put("id", "item"); put("unknown", JsonNull) }

    @Test
    fun everyOperation() = runBlocking {
        val reference = python.getValue("operations").jsonObject
        val covered = mutableSetOf<String>()
        MockWebServer().use { server ->
            OpenAIClient("project", server.url("/").toString(), adminApiKey = "admin", maxRetries = 0).use { client ->
                for (line in File(spec, "operations.tsv").readLines().drop(1)) {
                    val (_, verb, path, name, kotlin) = line.split('\t')
                    val example = if (name == "-") buildJsonObject {
                        put("admin", true)
                        if (verb == "POST") put("body", JsonObject(emptyMap()))
                    } else {
                        assertTrue(covered.add(name), name)
                        reference.getValue(name).jsonObject.also {
                            assertEquals(verb, it.text("method"))
                            assertEquals(path, it.text("path"))
                        }
                    }
                    val events = example.text("accept") == "text/event-stream"
                    server.enqueue(MockResponse().setBody(if (events) "data: $result\n\n" else result.toString()))
                    val segments = mutableListOf<String>()
                    val expected = Regex("\\{(\\w+)}").replace(path.substringBefore('?')) {
                        ("sample_" + it.groupValues[1]).also(segments::add)
                    }
                    val reply = invoke(client, kotlin, segments, example)
                    val json = when (reply) {
                        is Flow<*> -> (reply.single() as ApiModel).json
                        is ApiModel -> reply.json
                        is ApiResponse -> reply.json()
                        else -> error("Unexpected result for $kotlin")
                    }
                    assertEquals<JsonElement>(result, json, kotlin)
                    val request = server.takeRequest()
                    assertEquals(verb, request.method, kotlin)
                    val url = request.requestUrl!!
                    assertEquals(expected, url.encodedPath, kotlin)
                    assertEquals(example["query"]?.jsonObject.orEmpty().mapValues { it.value.jsonPrimitive.content },
                        url.queryParameterNames.associateWith { url.queryParameter(it)!! }, kotlin)
                    val key = if (example.getValue("admin").jsonPrimitive.boolean) "admin" else "project"
                    assertEquals("Bearer $key", request.getHeader("Authorization"), kotlin)
                    assertEquals(example.text("beta"), request.getHeader("OpenAI-Beta"), kotlin)
                    example.text("accept")?.let { assertEquals(it, request.getHeader("Accept"), kotlin) }
                    checkBody(example, request, kotlin)
                }
            }
        }
        assertEquals(reference.keys, covered.toSet())
    }

    @Test
    fun responsesBehavior() = runBlocking {
        val reference = python.getValue("responses").jsonObject
        MockWebServer().use { server ->
            OpenAIClient("project", server.url("/").toString()).use { client ->
                val body = buildJsonObject { put("model", "test"); put("input", "hi") }
                server.enqueue(MockResponse().setBody(reference.getValue("response").toString()))
                assertEquals(reference.getValue("parsed"), client.responses.create(body).json)
                server.enqueue(MockResponse().setBody(reference.text("stream")!!))
                assertEquals(reference.getValue("ordered"), JsonArray(client.responses.stream(body).toList().map { it.json }))
                server.enqueue(MockResponse().setResponseCode(400).addHeader("x-request-id", "req_bad")
                    .setBody(reference.getValue("error").toString()))
                val failure = assertFailsWith<ApiException.BadRequest> { client.responses.create(body) }
                assertEquals(reference.text("status"), failure.status.toString())
                assertEquals(reference.text("code"), failure.code)
                assertEquals(reference.text("requestId"), failure.requestId)
            }
        }
    }

    @Test
    fun realtimeMultipartOffer() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("project", server.url("/").toString()).use { client ->
                val session = dev.oai.client.models.RealtimeCallCreateRequestSession(model = "test")
                val offer = dev.oai.client.models.RealtimeCallCreateRequest("v=0", session)
                server.enqueue(MockResponse().setBody("answer").addHeader("Location", "/realtime/calls/1"))
                val result = client.realtime.calls.create(offer)
                assertEquals("answer", result.text())
                assertEquals("/realtime/calls/1", result.header("Location"))
                val body = server.takeRequest().body.readUtf8()
                assertContains(body, "application/sdp")
                assertContains(body, "v=0")
                assertContains(body, "application/json")
                assertContains(body, session.json.toString())
            }
        }
    }

    private fun checkBody(example: JsonObject, request: RecordedRequest, name: String) {
        val content = request.body.readUtf8()
        val body = example["body"]
        val type = request.getHeader("Content-Type").orEmpty()
        when {
            "parts" in example -> {
                assertTrue(type.startsWith("multipart/form-data"), name)
                val parts = content.split("--" + type.substringAfter("boundary=").trim('"')).drop(1).dropLast(1)
                val files = example.getValue("parts").jsonArray
                assertEquals(files.size + (body?.jsonObject?.size ?: 0), parts.size, name)
                fun find(key: String, value: String): String {
                    val part = parts.single { it.contains("name=\"$key\"") || it.contains("name=$key") }
                    assertEquals(value, part.substringAfter("\r\n\r\n").removeSuffix("\r\n"), name)
                    return part
                }
                body?.jsonObject?.forEach { (k, v) -> find(k, v.jsonPrimitive.content) }
                for (file in files) {
                    val (field, filename, mime, bytes) = file.jsonArray.map { it.jsonPrimitive.content }
                    val part = find(field, bytes)
                    assertContains(part, filename)
                    assertContains(part, mime)
                }
            }
            body is JsonPrimitive -> {
                assertTrue(type.startsWith("application/sdp"), name)
                assertEquals(body.content, content, name)
            }
            body != null -> {
                assertTrue(type.startsWith("application/json"), name)
                assertEquals(body, Json.parseToJsonElement(content), name)
            }
            else -> assertEquals("", content, name)
        }
    }

    // Invoke the public JsonObject overload, without relying on method parameter names in JVM bytecode.
    private suspend fun invoke(client: OpenAIClient, name: String, path: List<String>, example: JsonObject): Any? {
        val parts = name.split('.')
        val target = parts.dropLast(1).fold(client as Any) { resource, key ->
            resource.javaClass.getMethod("get" + key.replaceFirstChar { it.uppercaseChar() }).invoke(resource)
        }
        val sdp = example["body"] is JsonPrimitive
        val method = target.javaClass.methods.single {
            it.name == parts.last() && it.parameterTypes.none(ApiModel::class.java::isAssignableFrom) &&
                (!sdp || it.parameterTypes.first() == String::class.java)
        }
        val params = method.parameterTypes
        val args = path.toMutableList<Any?>()
        if (sdp) args.add(example.text("body"))
        if (params.count { it == JsonObject::class.java } == 2) args.add(example["body"] ?: JsonObject(emptyMap()))
        if (List::class.java in params) args.add(example["parts"]?.jsonArray?.map {
            val (key, filename, type, content) = it.jsonArray.map { item -> item.jsonPrimitive.content }
            FilePart(key, filename, content.encodeToByteArray(), type)
        })
        args.add(example["query"]?.jsonObject?.let { JsonObject(it - "beta") })
        args.add(RequestOptions())
        if (params.last() != Continuation::class.java) return method.invoke(target, *args.toTypedArray())
        return suspendCoroutineUninterceptedOrReturn { continuation ->
            method.invoke(target, *args.toTypedArray(), continuation)
        }
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.content
}
