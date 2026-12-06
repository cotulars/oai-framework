package dev.oai.client.models

import kotlinx.serialization.json.*
import java.io.File
import kotlin.test.*

class ModelTest {
    @Test fun omissionsAndExplicitNullRoundTripDifferently() {
        val request = CreateResponse(
            model = "custom-model",
            input = InputParam("hello"),
            additionalFields = buildJsonObject {
                put("instructions", JsonNull)
                put("future", true)
            }
        )
        assertEquals("hello", request.input?.asString())
        assertEquals("custom-model", request.model)
        assertTrue(request.has("instructions"))
        assertTrue(request.isNull("instructions"))
        assertNull(request.instructions)
        assertFalse(request.has("temperature"))
        assertFalse(request.isNull("temperature"))
        assertEquals(JsonPrimitive(true), request.json["future"])
        val roundTrip = CreateResponse(Json.parseToJsonElement(request.json.toString()).jsonObject)
        assertEquals(request, roundTrip)
    }

    @Test fun nestedModelsAndListUnionsSerializeWithWireNames() {
        val item = EasyInputMessage(role = "user", content = EasyInputMessageContent("hello"))
        val request = CreateResponse(previousResponseId = "resp_1", input = InputParam(listOf(InputItem(item))))
        assertEquals(JsonPrimitive("resp_1"), request.json["previous_response_id"])
        assertEquals(item.json, request.input?.asListOfInputItem()?.single()?.json)
        assertEquals("input_text", InputTextContent(text = "hello").type)
    }

    @Test fun unknownEventsAndFieldsRemainAvailable() {
        val event = buildJsonObject { put("type", "response.new"); put("details", "kept") }
        val parsed = ResponseStreamEvent(event)
        assertNull(parsed.variant)
        assertEquals("response.new", parsed.type)
        assertEquals(event, parsed.json)
    }

    @Test fun serverEventFamiliesDecodeTheirOwnVariants() {
        val event = buildJsonObject {
            put("type", "response.output_text.delta")
            put("delta", "hi")
            put("stream_id", "stream-1")
        }
        val sse = assertIs<ResponseTextDeltaEvent>(ResponseStreamEvent(event).variant)
        val ws = assertIs<ResponsesServerEventResponseTextWsDelta>(ResponsesServerEvent(event).variant)
        val realtime = assertIs<RealtimeServerEventResponseTextDelta>(RealtimeServerEvent(event).variant)
        assertEquals("stream-1", ws.streamId)
        assertEquals("hi", sse.delta)
        assertEquals("hi", realtime.delta)
        assertEquals(event, sse.json)
        val live = LiveServerEvent(LiveOutputAudioDelta(delta = "AAA="))
        assertEquals("AAA=", assertIs<LiveOutputAudioDelta>(live.variant).delta)
    }

    @Test fun allDeclaredSocketAndResponseEventTypesDispatch() {
        val file = listOf(File("spec/openapi.json"), File("../spec/openapi.json")).first { it.isFile }
        val schemas = Json.parseToJsonElement(file.readText()).jsonObject.getValue("components")
            .jsonObject.getValue("schemas").jsonObject

        // Find event type literals in the pinned spec independently of the model generator.
        fun tags(schema: JsonObject): List<JsonPrimitive> {
            val ref = schema["\$ref"]?.jsonPrimitive?.content?.substringAfterLast('/')
            if (ref != null) return tags(schemas.getValue(ref).jsonObject)
            schema["properties"]?.jsonObject?.get("type")?.let { return tags(it.jsonObject) }
            schema["const"]?.let { return listOf(it.jsonPrimitive) }
            schema["enum"]?.let { return it.jsonArray.map { item -> item.jsonPrimitive } }
            val options = schema["oneOf"] ?: schema["anyOf"] ?: schema["allOf"]
            return options?.jsonArray?.flatMap { tags(it.jsonObject) }.orEmpty()
        }

        for (name in listOf(
            "LiveClientEvent", "LiveServerEvent", "LiveSidebandServerEvent", "LiveSidebandClientEvent",
            "LiveForkClientEvent", "RealtimeClientEvent", "RealtimeServerEvent",
            "RealtimeTranslationClientEvent", "RealtimeTranslationServerEvent",
            "ResponsesClientEvent", "ResponsesServerEvent", "ResponseStreamEvent",
            "BetaResponsesClientEvent", "BetaResponsesServerEvent", "BetaResponseStreamEvent",
        )) {
            val types = tags(schemas.getValue(name).jsonObject).distinct()
            val model = Class.forName("dev.oai.client.models.$name")
            val constructor = model.getConstructor(JsonObject::class.java)
            val getter = model.getMethod("getVariant")
            assertEquals(types.size, model.constructors.size - 1, name)
            val variants = types.map { type ->
                val raw = buildJsonObject { put("type", type); put("extra", 1) }
                val variant = assertIs<ApiModel>(getter.invoke(constructor.newInstance(raw)), "$name $type")
                assertEquals(raw, variant.json)
                variant.javaClass
            }
            assertEquals(types.size, variants.distinct().size, name)
        }
    }
}
