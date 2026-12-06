# OpenAI SDK for Kotlin/JVM

A coroutine-based SDK for the public OpenAI API and application-managed agents. Use it for HTTP requests, streamed model output, or bidirectional voice sessions. The SDK runs on Java 17 or later.

[Documentation](https://cotulars.github.io/oai-framework/) · [Releases](https://github.com/cotulars/oai-framework/releases) · [MIT license](LICENSE)

| Module | Use it for |
| --- | --- |
| `openai-client` | Typed OpenAI resources, multipart uploads, pagination, SSE, webhooks, and Responses, Realtime, and GPT-Live WebSockets |
| `openai-agents` | Agent loops, tools, handoffs, approvals, MCP, session history, tracing, and voice pipelines. Includes the client. |

## Installation

Add Maven Central and select a module. Version `0.1.1` is built with Kotlin 2.4.21.

```kotlin
repositories { mavenCentral() }

dependencies {
    implementation("dev.sphere-ecosystems:openai-client:0.1.1")
    // To run agents, use implementation("dev.sphere-ecosystems:openai-agents:0.1.1")
}
```

Set `OPENAI_API_KEY` in the application's environment. The key authorizes access to the public OpenAI API. API requests use the billing and permissions of its OpenAI project.

## First request

```kotlin
import dev.oai.client.OpenAIClient
import dev.oai.client.create

suspend fun main() {
    OpenAIClient().use { client ->
        val response = client.responses.create("gpt-4.1-mini", "Explain SSE in one sentence.")
        println(response.outputText)
    }
}
```

Reuse one client across application requests and close it during shutdown. For incremental output, use `client.responses.stream(model, input)` and collect the returned `Flow` once per request.

## An agent with a Kotlin tool

Use the `openai-agents` module for this example.

```kotlin
import dev.oai.agents.*
import dev.oai.client.OpenAIClient
import java.time.Instant

suspend fun main() {
    OpenAIClient().use { client ->
        val clock = agent<Unit>("Clock", "gpt-4.1-mini") {
            instructions = "Use utc_time to answer questions about the current time."
            tool("utc_time", "Read the current time in UTC") { _, _ -> Instant.now().toString() }
        }
        when (val result = Runner(client).run(clock, "What time is it?", Unit)) {
            is RunResult.Completed -> println(result.output)
            is RunResult.Pending -> println("Operator approval required.")
        }
    }
}
```

The [documentation site](https://cotulars.github.io/oai-framework/) includes tutorials, an API operation reference with Kotlin calls and signatures, a model catalog, and executable test examples for helpers and agent capabilities.

## Build and verify

```sh
./gradlew build checkKotlinAbi
```

The test suite uses local servers and does not require credentials. See [the release and verification guide](docs/site/project.md) for the pinned specifications, Python parity fixtures, documentation preview, and release process. Use [GitHub Issues](https://github.com/cotulars/oai-framework/issues) to report an issue and include the SDK version and a redacted reproduction.

This is an independent library distributed under the [MIT license](LICENSE). The bundled OpenAPI specification retains its [upstream license](spec/LICENSE-openapi).
