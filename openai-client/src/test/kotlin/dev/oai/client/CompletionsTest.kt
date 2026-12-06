package dev.oai.client

import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import kotlin.test.*

class CompletionsTest {
    @Serializable data class Value(val n: Int, val tags: List<String>? = null)

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private val completed = """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"{\"n\":7,\"tags\":null}"}]}]}"""

    @Test fun parseBothEndpoints() = mockApi { server, client ->
        server.enqueue(MockResponse().setBody(completed))
        val serializer = Value.serializer()
        val response = client.responses.parse(obj("""{"model":"m","input":"test"}"""), serializer)
        assertEquals(Value(7), response.value)
        val text = obj(server.takeRequest().body.readUtf8())["text"]!!.jsonObject
        val format = text["format"]!!.jsonObject
        assertEquals(JsonPrimitive(true), format["strict"])
        val schema = format["schema"]!!.jsonObject
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        assertEquals(Json.parseToJsonElement("""["n","tags"]"""), schema["required"])
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"{\"n\":3}"},"finish_reason":"stop"}]}"""))
        val chat = client.chat.completions.parse(obj("""{"model":"m","messages":[]}"""), serializer)
        assertEquals(listOf(Value(3)), chat.value)
        val chatFormat = obj(server.takeRequest().body.readUtf8())["response_format"]!!.jsonObject
        assertEquals(schema, chatFormat["json_schema"]!!.jsonObject["schema"])
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"refusal":"No"},"finish_reason":"stop"}]}"""))
        assertFailsWith<OutputRefusedException> { client.chat.completions.parse(obj("{}"), serializer) }
    }

    @Test fun collectResponses() = mockApi { server, client ->
        val lines = listOf(
            """{"type":"response.output_text.delta","delta":"partial"}""",
            """{"type":"response.completed","response":$completed}""",
        )
        server.enqueue(MockResponse().setBody(lines.joinToString("") { "data: $it\n\n" }))
        val deltas = mutableListOf<String>()
        val response = client.responses.stream("m", "test").onEach {
            if (it is ResponsesEvent.TextDelta) deltas.add(it.delta)
        }.finalResponse()
        assertEquals(listOf("partial"), deltas)
        assertEquals(Value(7), response.parseOutput(Value.serializer()))
        assertEquals(JsonPrimitive(true), obj(server.takeRequest().body.readUtf8())["stream"])
        server.enqueue(MockResponse().setBody("data: ${lines[0]}\n\n"))
        assertFailsWith<IncompleteOutputException> { client.responses.stream("m", "test").finalResponse() }
    }

    @Test fun accumulateChatToolCalls() = mockApi { server, client ->
        val chunks = listOf(
            """{"choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call","type":"function","function":{"name":"read","arguments":"{"}}]}}]}""",
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}""",
            """{"choices":[],"usage":{"total_tokens":13}}""",
        )
        server.enqueue(MockResponse().setBody(chunks.joinToString("") { "data: $it\n\n" }))
        val chat = client.chat.completions.stream("m", "call").finalCompletion()
        val message = chat.json["choices"]!!.jsonArray.single().jsonObject["message"]!!.jsonObject
        assertEquals(obj("""{"id":"call","type":"function","function":{"name":"read","arguments":"{}"}}"""),
            message["tool_calls"]!!.jsonArray.single())
        assertEquals(obj("""{"total_tokens":13}"""), chat.json["usage"])
    }
}
