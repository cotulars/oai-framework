# WebSockets and voice

The examples below use an OpenAI project key. For a text conversation on an eligible user's plan, use [ChatGPTResponsesSocket](chatgpt.html). See [API updates](updates.html) for GPT-Live 1.2, delegated video frames and Responses audio buffers.

Own a session inside `use`. Collect `events` from a single coroutine or call `receive()` sequentially. A cancelled event collector closes the connection. Use `event.raw` and `event.variant` to inspect server-specific fields and generated payloads. The transport surfaces server errors and disconnects, and does not replay commands on another connection.

## Stream a response over WebSocket

```kotlin
import dev.oai.client.*
import kotlinx.coroutines.withTimeout

suspend fun ask(client: OpenAIClient) = withTimeout(30_000) {
    client.responses.connect().use { session ->
        session.create("gpt-4.1-mini", "Say hello.")
        while (true) {
            when (val event = session.receive()) {
                is ResponsesEvent.TextDelta -> print(event.delta)
                is ResponsesEvent.Completed -> break
                is ResponsesEvent.Failed, is ResponsesEvent.Incomplete, is ResponsesEvent.Error ->
                    error("Response ended with ${event.type}")
                else -> Unit
            }
        }
    }
}
```

The session can continue with `previousResponseId`. Use `Runner(ResponsesWebSocketModel(session))` for agents that should reuse it. Give the adapter exclusive use of the socket. See the [helper reference](helpers.html) for beta connections, sideband, fork, translation and the tested command sequences.

## Realtime agents

```kotlin
import dev.oai.agents.*
import dev.oai.client.*
import java.time.Instant

suspend fun clock(client: OpenAIClient, model: String) {
    val time = FunctionTool<Unit>("utc_time", "Read the UTC clock") { _, _ ->
        Instant.now().toString()
    }
    val clock = RealtimeAgent("Clock", "Use utc_time when asked for the time.", listOf(time))
    client.realtime.connect(model).use { session ->
        clock.stream(session, Unit).collect { event ->
            if (event is RealtimeAgentEvent.Active) session.createResponse()
            println(event)
        }
    }
}
```

For a conversation, append microphone frames from a separate coroutine and consume audio events concurrently. Configure the server's audio format before sending frames. Handle `ApprovalRequired` asynchronously when interactive approvals are enabled. Supply `RealtimePlaybackTracker` and report playback position with `played()` so the runner can truncate an interrupted item to the audio actually played. Stop playback when observing `AudioInterrupted`. Output checks can stop additional audio but cannot retract samples already played.

## GPT-Live delegation

Run the microphone example with `./gradlew :examples:voice --console=plain`. Its source shows session configuration, simultaneous audio capture and playback, and explicit shutdown. [Voice example source](https://github.com/cotulars/oai-framework/blob/release/examples/src/main/kotlin/dev/oai/examples/Voice.kt)

For application-side delegation, set `delegation.type` to `client` at session creation and consume `Runner(client).streamLive(session, agent, context)`. The runner builds agent input from transcript fragments around the delegation event. Provide the `input` callback if your application has more relevant context. It sends the result back as commentary linked to the original delegation. For server-side Responses delegation, set `delegation.type` to `responses`, register `VoiceTools.definitions()`, and consume `VoiceTools.stream(session)`. Define application cancellation for work already in flight.

## Transcription and speech synthesis

```kotlin
import dev.oai.agents.*
import dev.oai.client.OpenAIClient
import java.io.OutputStream
import kotlinx.coroutines.flow.Flow

suspend fun <C> speak(
    client: OpenAIClient, agent: Agent<C, String>, context: C,
    microphoneFrames: Flow<ByteArray>, outputStream: OutputStream,
) {
    val transcripts = StreamingTranscriber(client).streamVad(
        microphoneFrames, ServerVad(silenceDurationMillis = 700),
    )
    VoicePipeline(client).streamTranscripts(agent, transcripts, context).collect { event ->
        if (event is VoiceEvent.Audio) outputStream.write(event.bytes)
    }
}
```

Pass a `Flow<ByteArray>` of mono PCM16LE frames at 24 kHz, including silence, for server voice activity detection. Use `stream` with `TranscriptionInput.Audio` and `TranscriptionInput.Commit` when the application owns utterance boundaries. For a recorded WAV file use `VoicePipeline.stream(agent, AudioInput(wavBytes), context)`. The pipeline transcribes, runs the agent, checks the response, and then synthesizes speech. Its transcriber and synthesizer are replaceable. These sessions and delegated model requests are billable.
