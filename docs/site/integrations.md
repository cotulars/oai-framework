# MCP and tracing

## Remote and local MCP servers

Use the official MCP transport integration to discover tools from a trusted server and attach them to an agent.

```kotlin
import dev.oai.agents.*

suspend fun runWithMcp(runner: Runner, url: String): RunResult<Unit, String> =
    McpServer.withHttp(url) { server ->
        val available = server.tools<Unit>()
        val assistant = agent<Unit>("Assistant", "gpt-4.1-mini") {
            tools += available
        }
        runner.run(assistant, "Find my upcoming appointments.", Unit)
    }
```

Keep the server scope open while handling approvals and calling `runner.resume`. Use `withStdio` for an application-owned process and `withHttp(..., legacySse = true)` only for servers that require the legacy SSE transport. Inspect advertised tools before exposing them and apply operator decisions to individual calls. For remote tools executed by OpenAI, use the agent builder's `hostedMcp` definition.

## Tracing and usage

Runner tracing is opt-in. Provide a `Tracing` instance to `Runner` with a processor for your application or use `OpenAITraceExporter` and `BatchTraceProcessor`. Use a coroutine-scoped trace for related runs, and flush pending batches before shutdown. Sensitive span fields are opt-in. Do not put private conversation text into trace names or ordinary metadata.

```kotlin
import dev.oai.agents.*
import dev.oai.client.OpenAIClient

suspend fun usage(client: OpenAIClient, assistant: Agent<Unit, String>) {
    val result = Runner(client).run(assistant, "Summarize the notes.", Unit)
    println("Requests: ${result.usage.requests}")
    println("Input tokens: ${result.usage.inputTokens}")
    println("Output tokens: ${result.usage.outputTokens}")
}
```

Attach and remove a processor between runs. Detaching a processor leaves its lifetime and any pending batches under the caller's control.

```kotlin
import dev.oai.agents.TraceProcessor
import dev.oai.agents.Tracing

suspend fun traceRun(tracing: Tracing, processor: TraceProcessor, run: suspend () -> Unit) {
    tracing.addProcessor(processor)
    try {
        check(tracing.processors.any { it === processor })
        run()
    } finally {
        tracing.removeProcessor(processor)
    }
}
```

Use `OpenAIAgentRegistration` and `Tracing.harnessId` for explicit association with a harness. The [capability reference](capabilities.html) shows tested examples for remote, stdio and hosted MCP, trace processors, span payloads and export.
