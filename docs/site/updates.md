# API updates in 0.2.0

Version 0.2.0 adds [Sign in with ChatGPT](chatgpt.html), 16 HTTP operations, new Responses inputs, and GPT-Live 1.2 events. The API snapshot covers updates through December 18, 2026. Check the [OpenAI changelog](https://developers.openai.com/api/docs/changelog) for availability and account restrictions.

## Migration from 0.1.x

Keep both modules at the same version and **recompile every consumer**, including any JVM libraries that wrap generated models. Some constructors and getters have new JVM signatures. Existing imports under `dev.oai` still work.

| Code in 0.1.x | Change in 0.2.0 |
| --- | --- |
| `CompactResponseMethodPublicBodyInput` | Replace the deprecated Kotlin alias with `InputParam`. The beta equivalent is `BetaInputParam`. |
| `ResponsesClientEventResponseCreate(input = ...)` | Supply `ResponsesWebSocketInput`. Use `bufferedAudioInput` for a buffered recording. |
| `Response.reasoning` | Read `ResolvedReasoning` on the result. Continue sending `Reasoning` in requests. |
| `ResponseWsError.error` | Read the new endpoint-specific error object. Use `error?.json` for raw fields. |
| `CreateAgentSessionParams.agent` | Use `BetaSessionAgentParam` for the hosted agent configuration. |
| `CreateSessionInputParam` with a list | Wrap each message as a `CreateSessionItemParam`. The corresponding accessor is `asListOfCreateSessionItemParam()`. |
| `TokenCountsBodyInput` with a list | Wrap each `InputItem` in `TokenCountsBodyInputOption2Item`. The beta path has matching beta types. |

The model generator preserves the original `InputParam(List<InputItem>)` constructor and adds named factories for list variants. The [model catalog](models.html) shows constructors, companion factories and accessors. Legacy local-shell models remain available for applications replaying older runs. They are outside the current tool unions.

OpenAI retired self-serve fine-tuning on December 15, 2026. Some legacy operations remain in the schema for compatibility. Use `client.models.list()` to discover previously trained models that are still available for inference.

## Decisions API

Use a project key. The example asks one yes-or-no question and reads the model's probability. For typed choice and score questions, see the [working example](https://github.com/cotulars/oai-framework/blob/release/examples/src/main/kotlin/dev/oai/examples/ApiUpdateSmoke.kt) and the [Decisions reference](api-decisions.html).

```kotlin
import dev.oai.client.OpenAIClient
import dev.oai.client.models.*

suspend fun damageProbability(client: OpenAIClient, description: String): Double {
    val question = QuestionParamPredicate(
        name = "damaged",
        instructions = QuestionParamPredicateInstructions("Did the item arrive damaged?"),
    )
    val result = client.decisions.create(DecisionRequest(
        model = "gpt-6-luna",
        input = DecisionInput(description),
        questions = listOf(QuestionParam(question)),
    ))
    val answer = result.answers?.single()?.variant as AnswerResourcePredicate
    return requireNotNull(answer.probability)
}
```

## GPT-6.3 Astra audio input and video_read

For direct audio, provide a file ID or an audio URL with its source format. The example expects signed 16-bit little-endian mono PCM at 24 kHz. It sends one clip through the project Responses API.

```kotlin
import dev.oai.client.OpenAIClient
import dev.oai.client.models.*
import java.util.Base64

suspend fun describeAudio(client: OpenAIClient, pcm: ByteArray): String {
    val clip = InputAudioUrlParam(
        audioUrl = "data:audio/pcm;base64," + Base64.getEncoder().encodeToString(pcm),
        format = InputAudioFormat(RawAudioFormatParam(sampleRate = 24_000)),
    )
    val message = ResponsesAudioUserMessage(content = listOf(
        ResponsesUserInputContent(InputTextContentParam(text = "Describe this recording.")),
        ResponsesUserInputContent(InputAudioParam(clip)),
    ))
    val input = InputParam.fromListOfResponsesAudioInputItem(listOf(ResponsesAudioInputItem(message)))
    return client.responses.create(CreateResponse(
        model = "gpt-6.3-astra", input = input, store = false,
    )).outputText
}
```

For a hosted video, pair a compatible video file ID with server-side `video_read`. A client-side reference uses `ClientVideoReferenceParam` and requires your own implementation to supply the requested segments.

```kotlin
import dev.oai.client.models.*

fun inspectVideo(fileId: String): CreateResponse {
    val video = VideoReferenceParam(HostedVideoReferenceParam(fileId = fileId))
    val message = ResponsesAudioUserMessage(content = listOf(
        ResponsesUserInputContent(InputTextContentParam(text = "When does the light switch on?")),
        ResponsesUserInputContent(video),
    ))
    return CreateResponse(
        model = "gpt-6.3-astra",
        input = InputParam.fromListOfResponsesAudioInputItem(listOf(ResponsesAudioInputItem(message))),
        tools = listOf(Tool(ResponseVideoReadTool(execution = "server"))),
    )
}
```

**Persistent reasoning** is opt-in. Set `reasoning = Reasoning(experimental = ExperimentalReasoningParam(PersistentReasoningParam()))` in a compatible request. The beta supports a 24-hour deadline. Review the cost and execution limits before starting a long task.

## Responses WebSocket audio buffers

Send individual chunks of up to 256 KiB and wait for each acknowledgement. The example uses the default lane, a single consumer and one short clip. A successful response creation consumes its buffer once. Call `deleteAudioBuffer` to discard an unused buffer. Never replay a chunk after an uncertain disconnect.

```kotlin
import dev.oai.client.*
import dev.oai.client.models.*
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

suspend fun askAboutClip(client: OpenAIClient, pcm: ByteArray) = withTimeout(60_000) {
    client.responses.connect().use { socket ->
        suspend fun expect(type: String) {
            val event = socket.receive()
            check(event.type == type && event.raw["buffer_id"] == JsonPrimitive("clip"))
        }
        socket.createAudioBuffer("clip", InputAudioFormat(RawAudioFormatParam(sampleRate = 24_000)))
        expect("content_part_buffer.created")
        socket.appendAudioBuffer("clip", pcm)
        expect("content_part_buffer.appended")
        socket.create(ResponsesClientEventResponseCreate(
            model = "gpt-6.3-astra", store = false,
            input = bufferedAudioInput("clip", "What do you hear?"),
        ))
        while (true) {
            when (val event = socket.receive()) {
                is ResponsesEvent.TextDelta -> print(event.delta)
                is ResponsesEvent.Completed -> break
                is ResponsesEvent.Failed, is ResponsesEvent.Incomplete, is ResponsesEvent.Error ->
                    error("Response stopped at ${event.type}")
                else -> Unit
            }
        }
    }
}
```

When multiplexing, use the same `streamId` on every buffer command and on `ResponsesClientEventResponseCreate`. Route acknowledgements by both stream ID and buffer ID from a single reader.

## GPT-Live 1.2 and delegated video

Choose `speechEagerness` on startup. Use `low` to give the caller more time or `high` to respond earlier. Omit it for the service default. To give a Responses delegate the latest caller audio with its transcript, set `includeInputAudio`. The Live session and backend requests have separate costs.

```kotlin
import dev.oai.client.models.*

fun liveSettings() = LiveSessionCreateParams(
    model = "gpt-live-1.2",
    speechEagerness = "low",
    audio = LiveInitialSessionAudioParam(
        format = LiveAudioFormat(LiveSessionAudioFormatPCMParam(rate = 24_000)),
        output = LiveInitialSessionAudioOutputParam(LiveInitialSessionAudioOutputParamVoice("lino")),
    ),
    delegation = LiveSessionCreateParamsDelegation(LiveResponsesDelegationParam(
        responses = LiveResponsesDelegationSettingsInputParam("gpt-6.3-astra", includeInputAudio = true),
    )),
)
```

Pass the settings to `client.live.connect(liveSettings())` and call `session.finish()` for final usage. The [voice guide](voice.html) covers the audio loop. Camera capture requires the application's WebRTC video track and SDP negotiation. The WebSocket API can receive delegated frames. Group parts by `delegationId` and `frameIndex`, limit pending memory, and drop abandoned batches on cancellation.

```kotlin
import dev.oai.client.LiveEvent

fun decodeFrame(parts: List<LiveEvent.DelegationVideoDelta>): ByteArray =
    LiveEvent.DelegationVideoDelta.decodeFrame(parts)
```

Use `LiveEvent.DelegationCreated.videoFrameCount` for the expected number of frames. The decoder checks chunk indexes, count, timestamp, MIME type and frame identity before decoding the combined base64.

## Hosted agent outcomes and evaluations

Attach criteria to an existing hosted session. With two iterations, the writer gets one revision if the first evaluation requests changes. Evaluations can incur additional model charges. Get the outcome ID from the session events before listing verdicts.

```kotlin
import dev.oai.client.*

suspend fun setCriteria(client: OpenAIClient, sessionId: String, evaluator: String) {
    client.beta.agents.sessions.setOutcome(
        sessionId, evaluator, "Confirm the patch includes a passing regression test.", maxIterations = 2,
    )
}

suspend fun readVerdicts(client: OpenAIClient, sessionId: String, outcomeId: String) {
    val evaluations = client.beta.agents.sessions.outcomeEvaluations.list(sessionId, outcomeId)
    evaluations.data.orEmpty().forEach { println(it.verdict) }
}
```

Use `outcomeEvaluations.retrieve(sessionId, outcomeId, evaluationId)` for one record, or `sessions.clearOutcome(sessionId)` to stop checking. Waiting for a hosted turn now stops on `agent.session.expired`. The [beta API reference](api-beta.html) includes all four identifiers used by the surrounding session, turn, outcome and evaluation APIs.

## Administrative webhooks, watermarking and key expiry

Use a protected server with an admin key. The example only reads configuration. Permissions and feature access depend on the organization.

```kotlin
import dev.oai.client.OpenAIClient

suspend fun inspectOrg(projectId: String, adminKey: String) {
    OpenAIClient(apiKey = "", adminApiKey = adminKey).use { client ->
        val org = client.admin.organization
        val policy = org.projects.apiKeyExpiryPolicy.retrieve(projectId)
        println(policy.effectiveMaxExpirySeconds?.value)
        println(org.textWatermarking.retrieve().enabledModelIds)
        println(org.webhooks.eventTypes.list().data?.size)
    }
}
```

See [admin operations](api-admin.html) to create, update, list, test or delete an endpoint, rotate signing secrets, or configure text watermarking. A test can return `success = true` even when the receiving server returns HTTP 500. Inspect `statusCode` as well. Verify incoming payload signatures before using a `WebhookAgentSessionAsyncActionRequested` event.

## Image edits and request IDs

For supported models, request storage on the first edit and pass its request ID to the next one. This example makes two billable edits and stores the first result. Confirm that storage is appropriate for the image.

```kotlin
import dev.oai.client.*
import dev.oai.client.models.*

suspend fun reviseImage(client: OpenAIClient, sourceFileId: String) {
    val first = client.images.editWithRequestId(EditImageBodyJsonParam(
        prompt = "Add a clear blue sky.",
        images = listOf(ImageRefParam(fileId = sourceFileId)),
        store = true,
    ))
    client.images.edit(EditImageBodyJsonParam(
        prompt = "Add a few clouds.", previousRequestId = requireNotNull(first.requestId),
    ))
}
```

## Trace processors

Use `Tracing.processors` to inspect the current snapshot. `addProcessor` registers an instance and `removeProcessor` detaches every registration of that same instance. Change processors between traces and flush detached batch processors explicitly. See [MCP and tracing](integrations.html).

## Reference versions and verification

The [OpenAPI snapshot](https://github.com/openai/openai-openapi/blob/a87fd4c77133a1d3142804403c8c277d9bfe85e4/openapi.json), [openai-python 3.74.1](https://github.com/openai/openai-python/releases/tag/v3.74.1) and [openai-agents 0.28.0](https://github.com/openai/openai-agents-python/releases/tag/v0.28.0) are the inputs for this update. The [API reference](api.html) covers 437 distinct method and path pairs and 445 named calls including aliases. Eight administrative operations come directly from the schema. The catalog includes 3,381 generated types, including the legacy shell types.

The test suite uses local HTTP, WebSocket and OAuth fixtures. Real project-key checks also covered Decisions, direct and buffered audio, and GPT-Live voice delegation. The OAuth tests used a local issuer and test accounts. No user sign-in is required to run the suite.
