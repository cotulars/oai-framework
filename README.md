# oai-framework for Kotlin/JVM

**oai-framework is an unofficial, community-maintained SDK for the OpenAI API.** It uses Kotlin coroutines and supports streaming, live voice sessions, application-managed agents, and Sign in with ChatGPT on Java 17 or later.

[Documentation](https://cotulars.github.io/oai-framework/) · [What's new in 0.2.0](https://cotulars.github.io/oai-framework/updates.html) · [Releases](https://github.com/cotulars/oai-framework/releases) · [MIT license](LICENSE)

| Module | Use it for |
| --- | --- |
| `openai-client` | Typed resources, uploads, pagination, SSE, webhooks, ChatGPT sign-in, and Responses, Realtime, and GPT-Live WebSockets |
| `openai-agents` | Agent loops, tools, handoffs, approvals, MCP, session history, tracing, and voice pipelines. Includes the client. |

## Installation

Add Maven Central and select a module. Version `0.2.0` is built with Kotlin 2.4.21. Recompile applications upgrading from 0.1.x because some generated model signatures have changed.

```kotlin
repositories { mavenCentral() }

dependencies {
    implementation("dev.sphere-ecosystems:openai-client:0.2.0")
    // To run agents, use implementation("dev.sphere-ecosystems:openai-agents:0.2.0")
}
```

## Choose how to authenticate

| Application | Entry point | Access |
| --- | --- | --- |
| Server or CLI using an OpenAI project | `OpenAIClient` | API resources allowed by the project's key, including Decisions and voice sessions |
| Locally running open-source app | `ChatGPTLogin` | Verified account and optional ChatGPT plan access to models and Responses |
| Website with a registered OAuth client | `ChatGPTWebLogin` | Verified identity for your own application session |

## First request with a project key

Set `OPENAI_API_KEY` in the application's environment. Requests use the billing and permissions of that project.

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

## Sign in with ChatGPT

Run the interactive example from a local checkout on macOS or Linux.

```sh
./gradlew :examples:chatgpt --console=plain
```

Choose a saved account or enter `new` to open the system browser. The example lists models for the selected account and asks before using its plan or credits. It works without an API key. Plan access depends on user consent, account eligibility, and workspace policy.

Use `session.respond(...)` for a single answer, `session.stream(...)` for HTTP streaming, or `session.connectResponses()` for a conversation over WebSocket. Pass `ChatGPTResponsesModel(session)` to `Runner` to run an agent with local tools. See the [sign-in guide](https://cotulars.github.io/oai-framework/chatgpt.html) for account selection, secure storage, sign-out, website callbacks, and supported requests.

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

## Compatibility and maintenance

For new integrations, start with the [Responses API](https://developers.openai.com/api/docs/guides/text). Version 0.2.0 retains some operations marked as deprecated in the [OpenAPI specification](spec/openapi.json) for compatibility with the Python SDK. Check [OpenAI's deprecation schedule](https://developers.openai.com/api/docs/deprecations) before using older endpoints.

[Pull requests](https://github.com/cotulars/oai-framework/pulls) are welcome. A link to the relevant specification and a test that runs without credentials help reviewers verify API changes.

The SDK is distributed under the [MIT license](LICENSE). The bundled OpenAPI specification retains its [upstream license](spec/LICENSE-openapi).
