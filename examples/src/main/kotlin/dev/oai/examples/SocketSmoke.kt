package dev.oai.examples

import dev.oai.client.*
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

suspend fun checkRealtime(client: OpenAIClient) {
    withTimeout(15_000) {
        client.realtime.connect("gpt-realtime-mini").use { session ->
            session.createResponse(buildJsonObject {
                putJsonArray("output_modalities") { add("text") }
                put("max_output_tokens", 32)
                put("instructions", "Say OK.")
            })
            var receivedText = false
            while (true) {
                when (val event = session.receive()) {
                    is RealtimeEvent.Error -> error("Realtime error code ${event.error["code"]}")
                    is RealtimeEvent.ResponseDone -> {
                        println("Realtime usage ${event.response["usage"]}")
                        check(event.response["status"] == JsonPrimitive("completed") && receivedText) {
                            "Realtime did not complete a text response"
                        }
                        break
                    }
                    else -> if (event.type == "response.output_text.delta") {
                        receivedText = receivedText || event.raw.getValue("delta").jsonPrimitive.content.isNotBlank()
                    }
                }
            }
        }
    }
}

suspend fun checkResponsesSocket(client: OpenAIClient) {
    withTimeout(15_000) {
        client.responses.connect().use { session ->
            session.create(buildJsonObject {
                put("model", "gpt-4.1-mini")
                put("input", "Say OK.")
                put("max_output_tokens", 32)
                put("store", false)
            })
            var receivedText = false
            while (true) {
                when (val event = session.receive()) {
                    is ResponsesEvent.TextDelta -> receivedText = receivedText || event.delta.isNotBlank()
                    is ResponsesEvent.Completed -> {
                        println("Responses WebSocket usage ${event.response["usage"]}")
                        check(receivedText) { "Responses WebSocket returned no text" }
                        break
                    }
                    is ResponsesEvent.Error -> error("Responses WebSocket error code ${event.error["code"]}")
                    is ResponsesEvent.Incomplete, is ResponsesEvent.Failed -> error(event.type)
                    else -> Unit
                }
            }
        }
    }
}
