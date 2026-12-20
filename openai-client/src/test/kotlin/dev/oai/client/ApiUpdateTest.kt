package dev.oai.client

import dev.oai.client.models.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class ApiUpdateTest {
    @Test fun hostedOutcomesUseTheSessionEventsApi() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("project", server.url("/v1").toString()).use { client ->
                val sessions = client.beta.agents.sessions
                assertFailsWith<IllegalArgumentException> { sessions.setOutcome("s", "m", "criteria", 11) }
                server.enqueue(MockResponse().setResponseCode(204))
                sessions.setOutcome("s", "m", "criteria", 2)
                val request = server.takeRequest()
                assertEquals("/v1/agents/sessions/s/events", request.path)
                assertEquals("agents=v1", request.getHeader("OpenAI-Beta"))
                val body = CreateSessionEventsParams(Json.parseToJsonElement(request.body.readUtf8()).jsonObject)
                val set = assertIs<SessionInputParamAgentSessionInputSetOutcome>(body.events!!.single().variant)
                assertEquals(2L, set.outcome?.maxIterations)
                assertEquals("criteria", set.outcome?.input?.asString())
                server.enqueue(MockResponse().setBody("""{"data":[{"verdict":"needs_revision"}]}"""))
                val evaluations = sessions.outcomeEvaluations.list("s", "o")
                assertEquals("needs_revision", evaluations.data?.single()?.verdict)
                assertEquals("/v1/agents/sessions/s/outcomes/o/evaluations", server.takeRequest().path)
                server.enqueue(MockResponse().setResponseCode(204))
                sessions.clearOutcome("s")
                assertEquals("""{"events":[{"type":"agent.session.input.clear_outcome"}]}""",
                    server.takeRequest().body.readUtf8())
            }
        }
    }

    @Test fun expiredSessionStopsObservation() = runBlocking {
        val events = flowOf(SessionEvent(Json.parseToJsonElement(
            """{"type":"agent.session.expired","session":{"id":"s"}}""").jsonObject))
        val error = assertFailsWith<AgentTurnException> { events.finalResult() }
        assertEquals("expired", error.reason)
        assertEquals("s", error.sessionId)
    }

    @Test fun adminEndpointsPreserveStatusAndReadEffectiveExpiry() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("project", server.url("/v1").toString(), adminApiKey = "admin").use { client ->
                val org = client.admin.organization
                server.enqueue(MockResponse().setBody("""{"success":true,"status_code":500}"""))
                val result = org.webhooks.test("wh", OrganizationTestEndpointBody("response.completed"))
                assertTrue(result.success!!)
                assertEquals(500L, result.statusCode)
                val request = server.takeRequest()
                assertEquals("/v1/organization/webhook_endpoints/wh/test", request.path)
                assertEquals("Bearer admin", request.getHeader("Authorization"))
                server.enqueue(MockResponse().setBody("""{"effective_max_expiry_seconds":{"value":1234,"source":"organization"}}"""))
                val policy = org.projects.apiKeyExpiryPolicy.retrieve("p")
                assertEquals(1234L, policy.effectiveMaxExpirySeconds?.value)
                assertEquals("/v1/organization/projects/p/api_key_expiry_policy", server.takeRequest().path)
                server.enqueue(MockResponse().setBody("""{"enabled_model_ids":["a"]}"""))
                assertEquals(listOf("a"), org.textWatermarking.retrieve().enabledModelIds)
                assertEquals("Bearer admin", server.takeRequest().getHeader("Authorization"))
            }
        }
    }

    @Test fun imageEditsCanPassRequestIdsWithoutResendingImages() = runBlocking {
        MockWebServer().use { server ->
            OpenAIClient("project", server.url("/v1").toString()).use { client ->
                server.enqueue(MockResponse().setHeader("X-Request-Id", "req_first").setBody("""{"created":23}"""))
                val first = client.images.editWithRequestId(EditImageBodyJsonParam(
                    prompt = "Add sky", images = listOf(ImageRefParam(fileId = "file")), store = true,
                ))
                assertEquals(23L, first.response.created)
                assertEquals("req_first", first.requestId)
                assertEquals("/v1/images/edits", server.takeRequest().path)
                server.enqueue(MockResponse().setBody("{}"))
                client.images.edit(EditImageBodyJsonParam(prompt = "Add clouds", previousRequestId = first.requestId))
                val second = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                assertEquals(JsonPrimitive("req_first"), second["previous_request_id"])
                assertFalse("images" in second)
            }
        }
    }

    @Test fun liveSettingsAndDelegatedVideoRetainWireFields() {
        val configuration = LiveSessionCreateParams(
            model = "gpt-live-1.2", speechEagerness = "low",
            delegation = LiveSessionCreateParamsDelegation(LiveResponsesDelegationParam(
                responses = LiveResponsesDelegationSettingsInputParam("gpt-6.3-astra", includeInputAudio = true),
            )),
        )
        assertEquals(JsonPrimitive("low"), configuration.json["speech_eagerness"])
        val settings = configuration.json.getValue("delegation").jsonObject.getValue("responses").jsonObject
        assertEquals(JsonPrimitive(true), settings["include_input_audio"])
        val created = LiveEvent.parse(Json.parseToJsonElement(
            """{"type":"session.delegation.created","delegation":{"id":"d","target":"client","video_frame_count":1}}"""
        ).jsonObject)
        assertEquals(1, assertIs<LiveEvent.DelegationCreated>(created).videoFrameCount)
        fun part(index: Long, text: String, id: String = "d") = assertIs<LiveEvent.DelegationVideoDelta>(
            LiveEvent.parse(LiveDelegationVideoDelta(eventId = "e", delegationId = id, frameIndex = 0,
                offsetMs = 55, mimeType = "image/jpeg", chunkIndex = index, chunkCount = 2, delta = text).json),
        )
        val first = part(0, "AQI")
        val second = part(1, "DBA==")
        assertIs<LiveDelegationVideoDelta>(first.variant)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), LiveEvent.DelegationVideoDelta.decodeFrame(listOf(second, first)))
        for (invalid in listOf(listOf(first), listOf(first, first), listOf(first, part(1, "DBA==", "wrong")))) {
            assertFailsWith<IllegalArgumentException> { LiveEvent.DelegationVideoDelta.decodeFrame(invalid) }
        }
    }

    @Test fun audioAndVideoVariantsAreDistinguishedByFieldsAndExecution() {
        val url = InputAudioUrlParam(audioUrl = "data:audio/wav;base64,AA==")
        val file = InputAudioFileParam(fileId = "file")
        assertEquals(url, ResponsesUserInputContent(InputAudioParam(url)).variant)
        assertEquals(file, ResponsesUserInputContent(InputAudioParam(file)).variant)
        assertNull(InputAudioParam(JsonObject(url.json + file.json)).variant)
        val video = HostedVideoReferenceParam(fileId = "video")
        val local = ClientVideoReferenceParam(videoId = "clip")
        assertEquals(video, ResponsesUserInputContent(VideoReferenceParam(video)).variant)
        assertEquals(local, ResponsesUserInputContent(VideoReferenceParam(local)).variant)
        val request = CreateResponse(model = "gpt-6.3-astra", input = InputParam("Check the video"),
            tools = listOf(Tool(ResponseVideoReadTool(execution = "server"))),
            reasoning = Reasoning(experimental = ExperimentalReasoningParam(PersistentReasoningParam())))
        assertEquals("24h", request.reasoning?.experimental?.persistent?.deadline)
        assertEquals("video_read", request.tools!!.single().type)
    }

    @Test fun asyncActionWebhookMapsToTheTypedPayload() {
        val action = AgentSessionRequestedActionPayloadResource(turnId = "turn", callId = "call")
        val event = WebhookAgentSessionAsyncActionRequested(id = "evt", createdAt = 100,
            data = AgentSessionAsyncActionRequestedPayloadResource("session", action))
        val decoded = assertIs<WebhookAgentSessionAsyncActionRequested>(WebhookEvent(event.json).variant)
        assertEquals("call", decoded.data?.requestedAction?.callId)
    }
}
