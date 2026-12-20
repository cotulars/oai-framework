# HTTP client

This guide uses project credentials. See [Sign in with ChatGPT](chatgpt.html) for OAuth, or [API updates](updates.html) for Decisions, audio input, image edits and administrative resources.

Use `OpenAIClient` for typed resource methods and low-level requests. Configuration comes from constructor arguments or `OPENAI_API_KEY`, `OPENAI_BASE_URL`, `OPENAI_ORG_ID`, `OPENAI_PROJECT_ID`, and `OPENAI_ADMIN_KEY`. Send credentials only to an endpoint you trust. Redirect following is disabled.

## Typed requests and raw JSON

```kotlin
import dev.oai.client.OpenAIClient
import dev.oai.client.models.CreateResponse
import dev.oai.client.models.InputParam

suspend fun explain(client: OpenAIClient): String {
    val request = CreateResponse(model = "gpt-4.1-mini", input = InputParam("What is SSE?"))
    return client.responses.create(request).outputText
}
```

Generated wrappers expose the wire object through `json`. Use `has(name)` to check field presence and `isNull(name)` for explicit null. Nullable optional constructor values are omitted. Pass a wire field through `additionalFields` when you need to send explicit null or a field missing from the pinned schema. Union models expose known variants and retain the original data for unknown values. See the [model catalog](models.html).

## SSE and structured output

```kotlin
import dev.oai.client.*
import kotlinx.coroutines.flow.onEach

suspend fun streamText(client: OpenAIClient): String =
    client.responses.stream("gpt-4.1-mini", "Explain SSE.")
        .onEach { if (it is ResponsesEvent.TextDelta) print(it.delta) }
        .finalResponse()
        .outputText
```

Each collection of a cold `Flow` sends a request. Use `onEach` before `finalResponse()` to display deltas and obtain the terminal response in one pass. Check the terminal status before using the result. Chat streams offer `finalCompletion()`. Assistants streams offer `finalRun()`. The corresponding `snapshots()` adapters accumulate progress for presentation, including partial text or tool arguments.

```kotlin
import dev.oai.client.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class Answer(val summary: String, val keywords: List<String>)

suspend fun extract(client: OpenAIClient, text: String): Answer {
    val request = buildJsonObject {
        put("model", "gpt-4.1-mini")
        put("input", "Summarize and extract keywords: " + text)
    }
    return client.responses.parse(request, Answer.serializer()).value
}
```

Apply the Kotlin serialization plugin to your application, for example `kotlin("plugin.serialization") version "2.4.21"` in the Gradle `plugins` block. The strict schema builder supports records, primitives, lists and enums. For recursive or polymorphic data, pass an explicit `schema`. Handle `OutputRefusedException` and `IncompleteOutputException`. For typed tool arguments, register a `FunctionSpec`, pass it to the parsing overload, and use `argumentsFor(spec)`. Execute the application callback only after receiving and validating the complete call.

## Files, pages and long-running requests

```kotlin
import dev.oai.client.*
import kotlinx.serialization.json.*

suspend fun transfer(client: OpenAIClient, bytes: ByteArray) {
    val uploaded = client.files.create(
        body = buildJsonObject { put("purpose", "user_data") },
        files = listOf(FilePart("file", "notes.txt", bytes, "text/plain")),
    )
    client.files.listPages().collect { page -> println(page.json) }
    client.files.contentBytes(requireNotNull(uploaded.id)).collect { chunk ->
        println("Received ${chunk.size} bytes")
    }
}
```

Multipart parts hold bytes in memory. For large files, `client.uploads.uploadFileChunked(path, purpose, mimeType)` reads pieces in order. Pagination fetches the next page as collection advances. Use a `Bytes` variant to stream a download or the regular method to access buffered status, headers, and bytes. Polling helpers honor the server interval where available and can use an explicit `Polling` policy. Cancelling the local wait does not cancel server work.

## Retries, deadlines and webhooks

Connection failures and selected HTTP errors can be retried twice by default. The client observes `Retry-After` and `x-should-retry`. For an operation where replay could duplicate a side effect, set `RequestOptions(maxRetries = 0)` or use an endpoint-supported idempotency key. Use coroutine `withTimeout` for a total deadline. `timeoutMillis` controls network timeouts.

```kotlin
import dev.oai.client.*

suspend fun models(client: OpenAIClient) {
    val response = client.request("GET", "/models", options = RequestOptions(maxRetries = 0))
    println(response.requestId)
    println(response.json())
}
```

Inspect `ApiException.status`, `requestId`, and `code` when diagnosing an error. Response bodies may contain user data. For webhooks, call `client.webhooks.unwrapEvent(rawBytes, headers)` before interpreting the payload. Set `OPENAI_WEBHOOK_SECRET` or provide `secret` explicitly. Verify the original raw bytes and deduplicate deliveries by webhook ID in your application.

See the [API operations](api.html) and [SDK helpers](helpers.html) for individual calls, overloads and tested scenarios.
