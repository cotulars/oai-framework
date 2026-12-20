# Running agents on the JVM

For a local app that uses an eligible user's ChatGPT plan, see [ChatGPTResponsesModel](chatgpt.html). For hosted session outcomes and evaluations, see [API updates](updates.html).

Add the `openai-agents` artifact and import `dev.oai.agents.*`. The transport comes from `dev.oai.client`. Agent runs suspend and inherit coroutine cancellation. Apply `kotlin("plugin.serialization") version "2.4.21"` in your Gradle `plugins` block to use generated serializers. The following example uses the Kotlin serialization plugin for the function arguments and the final answer.

```kotlin
import dev.oai.agents.*
import dev.oai.client.OpenAIClient
import kotlinx.serialization.Serializable

@Serializable data class Lookup(val sku: String)
@Serializable data class Stock(val count: Int)
data class Inventory(val stock: Map<String, Int>)

suspend fun checkStock(model: String): Stock {
    val inventory = Inventory(mapOf("book" to 4))
    val clerk = agent<Inventory, Stock>("Clerk", model, OutputType.structured("stock", Stock.serializer())) {
        instructions = "Use lookup to check stock. Return the exact count."
        tool("lookup", "Check current inventory", Lookup.serializer()) { ctx, query ->
            (ctx.stock[query.sku] ?: 0).toString()
        }
        outputGuardrails += Guardrail("Nonnegative count") { _, answer -> answer.count >= 0 }
    }
    return OpenAIClient().use { client ->
        when (val run = Runner(client).run(clerk, "Check book", inventory)) {
            is RunResult.Completed -> run.output
            is RunResult.Pending -> error("Unexpected approval request")
        }
    }
}
```

For text output use `agent<Unit>("Assistant", model)` and pass `Unit` as the context. Context stays in application code unless you expose it, for instance through `dynamicInstructions` or tool output. Set model options and hosted prompts in `settings`. Use `copy` to derive agent variants. The README describes the setup for a runnable example.

## Choosing a model and tracking a run

| Kotlin entry point | Behavior |
| --- | --- |
| `Runner(client)` | Uses Responses over HTTP and SSE. Accepts text or a list of Responses input items. |
| `Runner(ResponsesWebSocketModel(socket))` | Reuses a caller-owned `client.responses.connect()` socket. Give the adapter exclusive access. Errors close the socket. |
| `Runner(ChatCompletionsModel(client))` | Converts messages, function calls and structured output. Streaming exposes Chat chunks. Hosted tools and server-managed history require Responses. |
| `Runner(Model { request, emit -> … })` | Supplies a custom backend or local fixture. Return a Responses-shaped object with an output array. |

`run` returns a result. `stream` returns a cold Flow. **Each collection starts a new run**, including tool effects. Read raw deltas from `RunEvent.Raw` and the result from `RunEvent.Finished`. A `RunHook` on the agent or runner observes lifecycle events. Hooks receive sensitive data and their errors propagate.

Both results expose `lastAgent`, `lastResponseId`, `usage`, `responses`, `newItems`, `toolResults` and `toInputList()`. Counts come from the model's usage. Checkpointable child runs contribute usage to the parent, including work done before a pause. Their raw responses stay separate. The turn limit defaults to 10 model requests. An optional `RunErrorHandler` can provide a replacement answer after a refusal, invalid final output or exhaustion of the turn limit. Replacement output is parsed and checked.

## Tools and transfers

- `FunctionTool` supports a JSON schema, an enablement predicate, input and output guardrails, a cooperative timeout and approval. Tool exceptions propagate. Calls execute in sequence by default. Set `toolConcurrency` on the runner to allow simultaneous ordinary function calls. Results retain their original order. Ensure the callbacks and shared context support concurrent use. Forced tool choice resets after use by default.
- Use `stopOnTools` to return a function's output or `toolsToFinalOutput` to synthesize final text from successful local calls. The agent's output parser and checks still run. `customToolData` attaches local JSON metadata to a `ToolResult`. It stays out of model input and session history but is included in checkpoints.
- `handoff("route", "Transfer to support", specialist)` transfers control. Both agents use the same Kotlin context and output type. A `Handoff` can transform history for the recipient and run a transfer callback. A history filter affects the current run's model input. Session storage still receives the original transcript.
- `tools += specialist.asTool(runner, "ask", "Ask a specialist")` invokes an isolated child and returns its output to the parent. Child events arrive as `RunEvent.Nested`. Batches containing checkpointable children execute serially. The parent retains its original decisions, completed tool outputs and position in the batch while each child awaits approval. A handoff takes effect after the batch finishes. Supplying an explicit `decide` callback runs the child independently inside the tool, with separate usage and no forwarded child events.
- `NativeTool` accepts a protocol definition and a callback returning output fields. It supports custom, computer, shell and apply-patch calls, plus functions with multipart outputs. The callback receives the entire call. The runner supplies the result type and call ID. The application validates arguments, handles any safety checks and returns a valid output for the chosen tool. These calls require approval by default. Denial stops the batch. For legacy `local_shell`, the handler follows the Python runner by returning `call_id`. The schema specifies `id` instead, so check with your endpoint before relying on this legacy form.
- The DSL also offers typed `localShell { context, call -> ... }` and `applyPatch { context, call -> ... }` handlers. They return a string and an `ApplyPatchResult`, respectively. Both require approval by default. No command execution or file access is built in. `applyDiff(text, diff)` applies one V4A update in memory. Use `applyDiff("", diff, ApplyDiffMode.CREATE)` for a create operation. Matching tolerates differences in whitespace. Validate the target path, expected source and resulting text before writing anything.
- Use `webSearch()`, `fileSearch(…)`, `codeInterpreter(…)`, `imageGeneration()`, `hostedMcp(…)` or `hostedTools` for server-hosted tools. For client connections see [MCP](integrations.html).

For [hosted discovery and programmatic calls](https://openai.github.io/openai-agents-python/tools/), add `toolSearch()` and set `deferLoading` or `namespace` on function tools. Different namespaces can reuse function names. For `stopOnTools`, specify the qualified name (for example, `shop.stock`). Pair `programmaticToolCalling()` with tools that explicitly allow the `"programmatic"` caller. Direct invocation requires `"direct"`. The runner verifies the parent program and carries the caller through approvals and results. Requests with this host disable automatic retries. When you specify a raw `outputSchema`, validate returned JSON in the tool. Client-executed discovery requires manual orchestration.

## Approval and history

A run pauses before executing local calls in a batch if any needs approval. Inspect each call's arguments, namespace, caller, server label and nested `toolPath`. Supply a decision for every ID, then repeat until the run completes.

```kotlin
import dev.oai.agents.*

suspend fun <C, O> resolve(
    runner: Runner,
    initial: RunResult<C, O>,
    decide: suspend (Approval) -> Boolean,
): O {
    var result = initial
    while (result is RunResult.Pending) {
        val decisions = result.approvals.associate { it.id to decide(it) }
        result = runner.resume(result, decisions)
    }
    return (result as RunResult.Completed).output
}
```

Use `resumeStream` for streaming. For a process restart, store `pending.snapshot()` securely and rebind with `runner.restore(snapshot, pending.lastAgent, context, session)`. Keep the same agent definitions and unique names throughout each child handoff graph. Checkpoints contain raw conversations, tool data and pending decisions. The runner does not serialize the runtime context or function implementations. Raw data in a checkpoint may still contain secrets.

**Treat checkpoints as trusted server data.** Authenticate the user and atomically consume the stored checkpoint before resuming. A pending object is single-use in memory. A copied checkpoint can be restored again. Make side effects idempotent where necessary. Cancellation or a failed run cannot undo completed effects.

Choose one strategy for multi-turn history.

- Pass a `Session` such as `InMemorySession`, `SQLiteSession` or `ConversationsSession`. Serialize runs sharing an ID, including pauses. New items are committed on successful completion. SQLite needs a JDBC driver at runtime.
- Set `conversation` or `previous_response_id` in the starting agent's settings. Only new input is sent on subsequent steps. Server-managed history cannot be filtered locally.
- For manual replay, use `toInputList()` and append the next message. Continue with `lastAgent` to preserve transfers.

Agent input checks apply to the starting input. They run before the model request by default. Opting into parallel checks can expose input to the model before a check finishes. Final checks belong to the agent producing the answer. **Streaming deltas and hook events can precede final checks.** Buffer them until completion if your application must withhold unchecked content.

See [tracing](integrations.html), [voice](voice.html) and the [agent capability reference](capabilities.html) for further coverage and limits.

## Recovery and computer access

Pass an optional `RunErrorHandler` to `Runner` to handle a refusal, exhausted turn budget, or invalid final output. Return `null` to rethrow, or `RunRecovery(text, includeInHistory)` to finish with a replacement answer. The runner parses the replacement with the active output type and applies its output guardrails. The handler can see sensitive history and raw responses. It cannot bypass approval, cancellation, or guardrail failures.

The `computer` builder accepts a provider for an application-owned `Computer`. The provider should return a lease on an isolated environment. The runner handles call approval first, then asks `approveChecks` about any pending safety checks. The default denies pending checks. It performs the actions in order, obtains the final screenshot and closes the lease. The application validates action parameters and controls access to the environment.
