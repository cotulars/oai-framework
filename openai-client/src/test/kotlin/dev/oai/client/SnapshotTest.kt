package dev.oai.client

import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import kotlin.test.*

class SnapshotTest {
    @Serializable data class Args(val n: Int)
    private val spec = FunctionSpec("check", Args.serializer())
    private val empty = JsonObject(emptyMap())

    @Test fun parseFunctionsOnAllEndpoints() = mockApi { server, client ->
        val tools = listOf(spec)
        server.enqueue(MockResponse().setBody(
            """{"output":[{"type":"function_call","name":"check","call_id":"call","arguments":"{\"n\":2}"}]}"""
        ))
        val parsed = client.responses.parse(empty, tools).value.single()
        assertEquals(2, parsed.argumentsFor(spec).n)
        assertEquals("call", parsed.callId)
        assertFailsWith<IllegalArgumentException> { parsed.argumentsFor(FunctionSpec("other", Args.serializer())) }
        fun definition() = Json.parseToJsonElement(server.takeRequest().body.readUtf8())
            .jsonObject.getValue("tools").jsonArray.single().jsonObject
        assertEquals(spec.responsesTool(), definition())
        for (beta in listOf(false, true)) {
            server.enqueue(MockResponse().setBody(
                """{"choices":[{"index":1,"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"call","type":"function","function":{"name":"check","arguments":"{\"n\":3}"}}]}}]}"""
            ))
            val chat = if (beta) client.beta.chat.completions.parse(empty, tools) else client.chat.completions.parse(empty, tools)
            assertEquals(1, chat.value.single().choiceIndex)
            assertEquals(3, chat.value.single().argumentsFor(spec).n)
            assertEquals(spec.chatTool(), definition())
        }
        assertFailsWith<IllegalArgumentException> { client.responses.parse(empty, listOf(spec, spec)) }
    }

    private fun sse(vararg items: String) = MockResponse().setBody(items.joinToString("") { "data: $it\n\n" })

    @Test fun chatSnapshots() = mockApi { server, client ->
        for (beta in listOf(false, true)) {
            server.enqueue(sse(
                """{"choices":[{"index":0,"delta":{"content":"{\"n\":1,\"name\":\"x","tool_calls":[{"index":0,"function":{"arguments":"{\"n\":"}}]}}]}""",
                """{"choices":[{"index":0,"delta":{"content":"y\"}","tool_calls":[{"index":0,"function":{"arguments":"2}"}}]},"finish_reason":"stop"}]}""",
            ))
            val stream = if (beta) client.beta.chat.completions.stream(empty) else client.chat.completions.stream(empty)
            val states = stream.snapshots().toList()
            assertEquals(buildJsonObject { put("n", 1) }, states[0].partialOutput())
            assertEquals(empty, states[0].partialArguments(0))
            assertEquals(JsonPrimitive("xy"), states[1].partialOutput()!!["name"])
            assertEquals(JsonPrimitive(2), states[1].partialArguments(0)!!["n"])
        }
    }

    @Test fun responseSnapshots() = mockApi { server, client ->
        server.enqueue(sse(
            """{"type":"response.created","response":{"id":"resp","output":[]}}""",
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","content":[]}}""",
            """{"type":"response.content_part.added","output_index":0,"content_index":0,"part":{"type":"output_text","text":""}}""",
            """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"{\"a\":[\"a,b\","}""",
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{\"n\":2}"}""",
            """{"type":"response.completed","response":{"id":"resp","output":[]}}""",
        ))
        val snapshots = client.responses.stream(empty).snapshots().toList()
        assertEquals(Json.parseToJsonElement("""{"a":["a,b"]}""").jsonObject, snapshots[3].partialOutput())
        assertEquals(JsonPrimitive(2), snapshots[5].partialArguments(1)!!["n"])
        assertNull(snapshots.last().partialOutput())
        assertEquals("resp", snapshots.last().response.id)
    }

    @Test fun assistantIndexedDeltas() = mockApi { server, client ->
        val events = listOf(
            "thread.message.created" to """{"id":"msg","content":[]}""",
            "thread.message.delta" to """{"id":"msg","delta":{"content":[{"index":0,"type":"text","text":{"value":"one"}}]}}""",
            "thread.message.delta" to """{"id":"msg","delta":{"content":[{"index":0,"type":"text","text":{"value":"two"}}]}}""",
        )
        server.enqueue(MockResponse().setBody(events.joinToString("") { (name, value) -> "event: $name\ndata: $value\n\n" }))
        val states = client.beta.threads.runs.stream("t", empty).snapshots().toList()
        fun text(index: Int) = states[index].messages.single().json.getValue("content").jsonArray
            .single().jsonObject.getValue("text").jsonObject.getValue("value").jsonPrimitive.content
        assertEquals("one", text(1))
        assertEquals("onetwo", text(2))
    }
}
