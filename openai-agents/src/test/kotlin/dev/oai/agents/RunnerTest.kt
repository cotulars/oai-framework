package dev.oai.agents

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.test.*

private fun call(name: String, id: String = name, args: String = "{}") = buildJsonObject {
    put("type", "function_call")
    put("call_id", id)
    put("name", name)
    put("arguments", args)
}

private fun answer(text: String) = buildJsonObject {
    put("type", "message")
    put("role", "assistant")
    putJsonArray("content") { addJsonObject { put("type", "output_text"); put("text", text) } }
}

private fun reply(vararg items: JsonObject) = buildJsonObject {
    put("id", "r")
    put("output", JsonArray(items.toList()))
    putJsonObject("usage") {
        put("input_tokens", 10)
        put("output_tokens", 2)
        putJsonObject("input_tokens_details") { put("cached_tokens", 1) }
        putJsonObject("output_tokens_details") { put("reasoning_tokens", 1) }
    }
}

private class Script(vararg responses: JsonObject) : Model {
    private val pending = responses.iterator()
    val requests = mutableListOf<JsonObject>()
    override suspend fun generate(request: JsonObject, emit: (suspend (JsonObject) -> Unit)?): JsonObject {
        requests += request
        val response = pending.next()
        emit?.invoke(buildJsonObject { put("type", "response.completed"); put("response", response) })
        return response
    }
}

@Serializable
private data class Value(val score: Int)

class RunnerTest {
    @Test fun dynamicInstructionsTypedToolsOutputAndUsage() = runBlocking<Unit> {
        val bot = agent<Int, Value>("math", "mock", OutputType.structured("value", Value.serializer())) {
            settings = buildJsonObject { put("tool_choice", "required"); put("temperature", 0) }
            dynamicInstructions = { "factor=$it" }
            tool("multiply", "Multiply", Value.serializer()) { context, args -> (context * args.score).toString() }
        }
        val model = Script(reply(call("multiply", args = """{"score":2}""")), reply(answer("""{"score":6}""")))
        val result = Runner(model).run(bot, "hello", 3) as RunResult.Completed
        assertEquals(Value(6), result.output)
        assertEquals(Usage(2, 20, 4, 2, 2), result.usage)
        assertEquals(24L, result.usage.totalTokens)
        val first = model.requests.first()
        assertEquals("factor=3", first.str("instructions"))
        assertEquals("0", first.str("temperature"))
        assertEquals("required", first.str("tool_choice"))
        assertEquals("true", first.items("tools").single().str("strict"))
        assertEquals("json_schema", first.getValue("text").jsonObject.getValue("format").jsonObject.str("type"))
        assertEquals("6", model.requests.last().items("input").last().str("output"))
        assertFalse("tool_choice" in model.requests.last())
    }

    @Test fun batchApprovalRestoreRejectAndSessionHistory() = runBlocking<Unit> {
        var calls = 0
        val bot = agent<Unit>("bot", "mock") {
            tool("write", "Write", needsApproval = true) { _, _ -> calls++; "written" }
            tool("read", "Read") { _, _ -> calls++; "read" }
        }
        val model = Script(reply(call("read"), call("write", "ok"), call("write", "no")), reply(answer("ok")),
            reply(answer("bye")))
        val session = InMemorySession()
        val runner = Runner(model)
        val pending = runner.run(bot, "hi", Unit, session) as RunResult.Pending
        assertEquals(listOf("ok", "no"), pending.approvals.map { it.id })
        assertEquals(0, calls)
        assertTrue(session.getItems().isEmpty())
        val json = Json.parseToJsonElement(pending.snapshot().toString()).jsonObject
        assertFailsWith<IllegalArgumentException> { runner.restore(json, bot.copy(name = "other"), Unit, session) }
        val restored = runner.restore(json, bot, Unit, session)
        assertFailsWith<IllegalArgumentException> { runner.resume(restored, mapOf("ok" to true)) }
        val decisions = mapOf("ok" to true, "no" to false)
        val events = runner.resumeStream(restored, decisions).toList()
        val result = (events.last() as RunEvent.Finished).result as RunResult.Completed
        assertFailsWith<IllegalStateException> { runner.resume(restored, decisions) }
        assertEquals(2, calls)
        assertEquals(8, session.getItems().size)
        assertEquals(result.toInputList(), session.getItems())
        assertTrue(model.requests.last().items("input").last().requireStr("output").contains("rejected"))
        runner.run(bot, "bye", Unit, session)
        assertEquals(9, model.requests.last().items("input").size)
        assertEquals(session.getItems(1).single(), session.popItem())
        session.clearSession()
        assertNull(session.popItem())
    }

    @Test fun hostedMcpApprovalAndServerManagedHistory() = runBlocking<Unit> {
        val bot = agent<Unit>("bot", "mock") {
            settings = buildJsonObject { put("previous_response_id", "start") }
            hostedTools += buildJsonObject { put("type", "mcp"); put("server_label", "service") }
        }
        val remote = buildJsonObject {
            put("type", "mcp_approval_request"); put("server_label", "service"); put("id", "req")
            put("name", "push"); put("arguments", "{}")
        }
        val model = Script(reply(remote), reply(answer("denied")))
        val runner = Runner(model)
        val pending = runner.run(bot, "push", Unit) as RunResult.Pending
        assertEquals("service", pending.approvals.single().serverLabel)
        val result = runner.resume(pending, mapOf("req" to false))
        assertEquals("r", result.lastResponseId)
        assertEquals("r", model.requests.last().str("previous_response_id"))
        val item = model.requests.last().items("input").single()
        assertEquals(JsonPrimitive(false), item["approve"])
        assertEquals("req", item.str("approval_request_id"))
    }

    @Test fun handoffFilterHooksAndStream() = runBlocking<Unit> {
        val received = mutableListOf<RunEvent<*, *>>()
        val specialist = agent<Unit>("specialist", "other")
        var transferred = false
        val bot = agent<Unit>("router", "mock") {
            handoffs += Handoff("help", "help", { specialist }, filter = { it.take(1) }) { _, _ ->
                transferred = true
            }
        }
        val model = Script(reply(call("help")), reply(answer("solved")))
        val runner = Runner(model, hooks = listOf(RunHook { received += it }))
        val events = runner.stream(bot, "issue", Unit).toList()
        assertTrue(transferred)
        assertEquals<List<RunEvent<*, *>>>(received, events)
        assertEquals(2, events.filterIsInstance<RunEvent.Raw>().size)
        assertEquals(RunEvent.Transferred("router", "specialist"), events.filterIsInstance<RunEvent.Transferred>().single())
        assertSame(specialist, (events.last() as RunEvent.Finished).result.lastAgent)
        assertEquals("other", model.requests.last().str("model"))
        assertEquals("issue", model.requests.last().items("input").single().str("content"))
    }

    @Test fun nestedAgentAndStopOnTool() = runBlocking<Unit> {
        val model = Script(reply(call("child", args = """{"input":"nested"}""")), reply(answer("child result")))
        val runner = Runner(model)
        val bot = agent<Unit>("parent", "mock") {
            tools += agent<Unit>("child", "mock").asTool(runner, "child", "Delegate")
            stopOnTools += "child"
        }
        val result = runner.run(bot, "hello", Unit) as RunResult.Completed
        assertEquals("child result", result.output)
        assertEquals("nested", model.requests.last().items("input").single().str("content"))
    }

    @Test fun guardrailsBlockInputOutputAndToolCalls() = runBlocking<Unit> {
        val model = Script(reply(answer("forbidden")), reply(call("danger")), reply(call("danger")))
        val runner = Runner(model)
        val session = InMemorySession()
        val bot = agent<Unit>("test", "mock") {
            inputGuardrails += Guardrail("input") { _, items -> items.single().str("content") != "secret" }
            outputGuardrails += Guardrail("output") { _, output -> output != "forbidden" }
            tools += FunctionTool("danger", "danger", inputGuardrails = listOf(Guardrail("args") { _, _ -> false })) {
                _, _ -> error("must never run")
            }
        }
        suspend fun blocked(input: String, expected: String, target: Agent<Unit, String> = bot) {
            assertEquals(expected, assertFailsWith<GuardrailTriggered> { runner.run(target, input, Unit, session) }.name)
            assertTrue(session.getItems().isEmpty())
        }
        blocked("secret", "input")
        assertTrue(model.requests.isEmpty())
        blocked("question", "output")
        blocked("request", "args")
        val tool = FunctionTool<Unit>("danger", "danger", outputGuardrails = listOf(Guardrail("result") { _, _ -> false })) {
            _, _ -> "bad"
        }
        blocked("request", "result", bot.copy(tools = listOf(tool)))
    }

    @Test fun limitsDuplicateCallsDisabledToolsAndCancellation() = runBlocking<Unit> {
        var count = 0
        val bot = agent<Unit>("test", "mock") {
            tool("inc", "Increment") { _, _ -> (++count).toString() }
            tools += FunctionTool("hidden", "hidden", enabled = { false }) { _, _ -> error("disabled") }
        }
        val model = Script(reply(call("inc")), reply(call("inc"), call("inc")), reply(call("hidden")))
        val runner = Runner(model)
        assertFailsWith<MaxTurnsExceeded> { runner.run(bot, "go", Unit, maxTurns = 1) }
        repeat(2) { assertFailsWith<ModelBehaviorException> { runner.run(bot, "go", Unit) } }
        assertEquals(1, count)
        val started = CompletableDeferred<Unit>()
        val runner2 = Runner(Model { _, _ -> started.complete(Unit); awaitCancellation() })
        val session = InMemorySession()
        val job = launch { runner2.stream(bot, "go", Unit, session).toList() }
        started.await()
        job.cancelAndJoin()
        assertTrue(session.getItems().isEmpty())
    }

    @Test fun nativeToolsAreApplicationOwnedAndRequireApproval() = runBlocking<Unit> {
        for ((kind, type) in listOf("computer" to "computer_call", "shell" to "shell_call", "local_shell" to "local_shell_call",
            "apply_patch" to "apply_patch_call", "custom" to "custom_tool_call")) {
            val item = buildJsonObject { put("type", type); put("name", "action"); put("call_id", "c1") }
            val definition = buildJsonObject { put("type", kind); if (kind == "custom") put("name", "action") }
            var count = 0
            val bot = agent<Unit>("bot", "mock") {
                nativeTools += NativeTool(definition) { _, received ->
                    assertEquals(item, received)
                    count++
                    buildJsonObject { put("output", "opaque") }
                }
            }
            val model = Script(reply(item), reply(item), reply(answer("ok")))
            val runner = Runner(model)
            val pending = runner.run(bot, "go", Unit) as RunResult.Pending
            assertFailsWith<NativeToolRejected> { runner.resume(pending, mapOf("c1" to false)) }
            assertEquals(0, count)
            val retry = runner.run(bot, "go", Unit) as RunResult.Pending
            runner.resume(retry, mapOf("c1" to true))
            assertEquals(1, count)
            val output = model.requests.last().items("input").last()
            assertEquals(type + "_output", output.str("type"))
            assertEquals("c1", output.str("call_id"))
        }
    }

    @Test fun nestedApprovalsRequireExplicitDecision() = runBlocking<Unit> {
        val child = agent<Unit>("child", "mock") {
            tool("ask", "Ask", needsApproval = true) { _, _ -> error("must not run") }
        }
        val runner = Runner(Script(reply(call("ask")), reply(call("ask")), reply(answer("denied"))))
        val args = buildJsonObject { put("input", "request") }
        assertFailsWith<IllegalStateException> { child.asTool(runner, "child", "Run").execute(Unit, args) }
        val decision = child.asTool(runner, "child", "Run", decide = { _, _ -> false })
        assertEquals("denied", decision.execute(Unit, args))
    }

    @Test fun toolTimeout() = runBlocking<Unit> {
        val bot = agent<Unit>("bot", "mock") {
            tool("wait", "Wait", timeoutMillis = 20) { _, _ -> awaitCancellation() }
        }
        val error = assertFailsWith<ToolTimeout> { Runner(Script(reply(call("wait")))).run(bot, "wait", Unit) }
        assertEquals("wait", error.name)
    }

    @Test fun multimodalFunctionOutputAndFinalCallback() = runBlocking<Unit> {
        val bot = agent<Unit>("bot", "mock") {
            val function = functionDefinition("report", "report", noArguments, true)
            nativeTools += NativeTool(function, needsApproval = false) { _, _ ->
                buildJsonObject {
                    putJsonArray("output") {
                        addJsonObject { put("type", "input_text"); put("text", "figures") }
                        addJsonObject { put("type", "input_image"); put("image_url", "https://example.com/image.png") }
                        addJsonObject { put("type", "input_file"); put("file_id", "file_opaque") }
                    }
                }
            }
            toolsToFinalOutput = { _, calls -> calls.single().item.items("output").first().requireStr("text") }
        }
        val result = Runner(Script(reply(call("report")))).run(bot, "go", Unit) as RunResult.Completed
        assertEquals("figures", result.output)
        assertEquals(3, result.toInputList().last().items("output").size)
    }

    @Test fun customToolMetadataIsLocal() = runBlocking<Unit> {
        val bot = agent<Unit>("test", "mock") {
            tool("lookup", "Lookup") { _, _ -> "public" }
            tool("change", "Change", needsApproval = true) { _, _ -> error("must not run") }
            customToolData = { _, result -> JsonPrimitive("private:${result.call.id}") }
        }
        val model = Script(reply(call("lookup")), reply(call("change")), reply(answer("denied")))
        val runner = Runner(model)
        val pending = runner.run(bot, "go", Unit) as RunResult.Pending
        val result = runner.resume(runner.restore(pending.snapshot(), bot, Unit), mapOf("change" to false))
        assertEquals("function", result.toolResults.single().origin.type)
        assertEquals(JsonPrimitive("private:lookup"), result.toolResults.single().customData)
        assertFalse(model.requests.toString().contains("private:"))
        assertFalse(result.toInputList().toString().contains("private:"))
    }

    @Test fun programmaticToolsAndDiscovery() = runBlocking<Unit> {
        var calls = 0
        val bot = agent<Unit>("test", "mock") {
            hostedTools += buildJsonObject { put("type", "programmatic_tool_calling") }
            hostedTools += buildJsonObject { put("type", "tool_search") }
            tools += FunctionTool("stock", "Stock count", deferLoading = true, needsApproval = true,
                namespace = ToolNamespace("shop", "Inventory"), allowedCallers = setOf("programmatic"),
            ) { _, _ -> calls++; "2" }
        }
        val program = buildJsonObject { put("type", "program"); put("call_id", "p") }
        val done = buildJsonObject { put("type", "program_output"); put("call_id", "p"); put("output", "2") }
        val caller = buildJsonObject { put("type", "program"); put("caller_id", "p") }
        val direct = JsonObject(call("stock") + ("namespace" to JsonPrimitive("shop")))
        val child = JsonObject(direct + ("caller" to caller))
        val loaded = buildJsonObject { put("type", "tool_search_output"); put("execution", "server") }
        val model = Script(reply(loaded, program, child), reply(done, answer("2")))
        val runner = Runner(model)
        val pending = runner.run(bot, "lookup", Unit) as RunResult.Pending
        assertEquals(caller, pending.approvals.single().caller)
        val restored = runner.restore(pending.snapshot(), bot, Unit)
        runner.resume(restored, mapOf("stock" to true))
        val namespace = model.requests.first().items("tools").first()
        assertEquals("namespace", namespace.str("type"))
        assertEquals("true", namespace.items("tools").single().str("defer_loading"))
        val output = model.requests.last().items("input").last()
        assertEquals("shop", output.str("namespace"))
        assertEquals(caller, output["caller"])
        for (bad in listOf(reply(direct), reply(child), reply(program, done, child),
            reply(program, JsonObject(child - "namespace")))) {
            assertFailsWith<ModelBehaviorException> { Runner(Script(bad)).run(bot, "go", Unit) }
        }
        assertEquals(1, calls)
    }

    @Test fun nestedCheckpointsAndEvents() = runBlocking<Unit> {
        var writes = 0
        val specialist = agent<Unit>("specialist", "mock") {
            tool("write", "Write", needsApproval = true) { _, _ -> writes++; "ok" }
        }
        val child = agent<Unit>("child", "mock") { handoff("forward", "Review", specialist) }
        val invoke = call("ask", id = "same", args = """{"input":"hello"}""")
        val model = Script(reply(invoke), reply(call("forward")), reply(call("write", id = "same")),
            reply(answer("child result")), reply(answer("parent result")))
        val runner = Runner(model)
        val parent = agent<Unit>("parent", "mock") {
            tools += child.asTool(runner, "ask", "Ask", needsApproval = true)
        }
        val session = InMemorySession()
        val first = runner.run(parent, "go", Unit, session) as RunResult.Pending
        assertEquals(emptyList(), first.approvals.single().toolPath)
        val decision = mapOf("same" to true)
        val events = runner.resumeStream(first, decision).toList()
        assertTrue(events.filterIsInstance<RunEvent.Nested>().any { it.event is RunEvent.Transferred })
        val pending = (events.last() as RunEvent.Finished).result as RunResult.Pending
        assertEquals(listOf("ask"), pending.approvals.single().toolPath)
        assertEquals("write", pending.approvals.single().name)
        assertEquals(0, writes)
        val restored = runner.restore(pending.snapshot(), parent, Unit, session)
        val result = runner.resume(restored, decision) as RunResult.Completed
        assertEquals(1, writes)
        assertEquals("parent result", result.output)
        assertEquals("child result", result.toolResults.single().item.str("output"))
        assertEquals("agent_as_tool", result.toolResults.single().origin.type)
        assertEquals(4, session.getItems().size)
    }

    @Test fun namespaceCollisionsAreResolvedBeforeApproval() = runBlocking<Unit> {
        val bot = agent<Unit>("router", "mock") {
            toolSearch()
            tools += FunctionTool("read", "Public", namespace = ToolNamespace("public", "Public")) { _, _ -> "ok" }
            tools += FunctionTool("read", "Private", namespace = ToolNamespace("private", "Private"),
                needsApproval = true) { _, _ -> error("must be declined") }
            tools += FunctionTool("read", "General", deferLoading = true) { _, _ -> "general" }
            stopOnTools += "public.read"
        }
        fun read(ns: String) = JsonObject(call("read", ns) + ("namespace" to JsonPrimitive(ns)))
        val runner = Runner(Script(reply(read("private"), read("read"), read("public"))))
        val pending = runner.run(bot, "go", Unit) as RunResult.Pending
        assertEquals("private", pending.approvals.single().namespace)
        val restored = runner.restore(pending.snapshot(), bot, Unit)
        val result = runner.resume(restored, mapOf("private" to false)) as RunResult.Completed
        assertEquals("ok", result.output)
        assertEquals(listOf("general", "ok"), result.toolResults.map { it.item.str("output") })
        assertFailsWith<ModelBehaviorException> { Runner(Script(reply(read("missing")))).run(bot, "go", Unit) }
        assertFailsWith<IllegalArgumentException> {
            FunctionTool<Unit>("read", "Reserved", namespace = ToolNamespace("read", "Read")) { _, _ -> "bad" }
        }
    }

    @Test fun mixedSiblingCheckpointsKeepParentDecisionsAndUsage() = runBlocking<Unit> {
        val effects = mutableListOf<String>()
        val child = agent<Unit>("child", "mock") {
            tool("verify", "Verify", needsApproval = true) { _, _ -> effects += "verified"; "done" }
        }
        fun ask(id: String) = call("ask", id, """{"input":"hello"}""")
        val model = Script(
            reply(call("effect"), ask("first"), call("declined"), ask("second"), call("after")),
            reply(call("verify", "declined")), reply(answer("one")),
            reply(call("verify", "after")), reply(answer("two")),
        )
        val runner = Runner(model, toolConcurrency = 4)
        val parent = agent<Unit>("parent", "mock") {
            tool("effect", "Do something") { _, _ -> effects += "effect"; "before" }
            tools += child.asTool(runner, "ask", "Ask", needsApproval = true)
            tool("declined", "Decline", needsApproval = true) { _, _ -> error("must be declined") }
            tool("after", "After", needsApproval = true) { _, _ -> effects += "after"; "after" }
            customToolData = { _, result -> JsonPrimitive(result.call.id) }
            toolsToFinalOutput = { _, results -> results.joinToString { it.item.requireStr("output") } }
        }
        val session = InMemorySession()
        val first = runner.run(parent, "go", Unit, session) as RunResult.Pending
        val choices = mapOf("first" to true, "second" to true, "declined" to false, "after" to true)
        val a = runner.resume(first, choices) as RunResult.Pending
        assertEquals(listOf("effect"), effects)
        assertEquals(2, a.usage.requests)
        val restored = runner.restore(a.snapshot(), parent, Unit, session)
        val b = runner.resume(restored, mapOf("declined" to true)) as RunResult.Pending
        assertEquals(listOf("effect", "verified"), effects)
        assertEquals(4, b.usage.requests)
        val saved = Json.parseToJsonElement(b.snapshot().toString()).jsonObject
        val checkpoint = saved.getValue("child").jsonObject
        val cursor = checkpoint.getValue("batch").jsonObject
        val corrupt = JsonObject(cursor + ("index" to JsonPrimitive(1)))
        val changed = JsonObject(saved + ("child" to JsonObject(checkpoint + ("batch" to corrupt))))
        assertFailsWith<IllegalArgumentException> { runner.restore(changed, parent, Unit, session) }
        assertFailsWith<IllegalArgumentException> {
            runner.restore(JsonObject(saved + ("tool_results" to JsonArray(emptyList()))), parent, Unit, session)
        }
        val pending = runner.restore(saved, parent, Unit, session)
        val result = runner.resume(pending, mapOf("after" to false)) as RunResult.Completed
        assertEquals("before, one, two, after", result.output)
        assertEquals(listOf("effect", "verified", "after"), effects)
        assertEquals(Usage(5, 50, 10, 5, 5), result.usage)
        assertEquals(1, result.responses.size)
        assertEquals(listOf("effect", "first", "second", "after"),
            result.toolResults.map { it.customData!!.jsonPrimitive.content })
        assertEquals(11, session.getItems().size)
    }

    @Test fun nestedApprovalWithHandoffAndNativeSibling() = runBlocking<Unit> {
        val effects = mutableListOf<String>()
        val child = agent<Unit>("child", "mock") {
            tool("verify", "Verify", needsApproval = true) { _, _ -> effects += "verified"; "done" }
        }
        val native = buildJsonObject { put("type", "custom_tool_call"); put("name", "job"); put("call_id", "job") }
        val model = Script(
            reply(call("forward"), native, call("ask", args = """{"input":"hello"}""")),
            reply(call("verify")), reply(answer("ok")), reply(answer("finished")),
        )
        val runner = Runner(model)
        val next = agent<Unit>("next", "mock")
        val parent = agent<Unit>("parent", "mock") {
            tools += child.asTool(runner, "ask", "Ask")
            handoffs += Handoff("forward", "Transfer", { next }) { _, _ -> effects += "transfer" }
            val definition = buildJsonObject { put("type", "custom"); put("name", "job") }
            nativeTools += NativeTool(definition, needsApproval = false) { _, _ ->
                effects += "job"
                buildJsonObject { put("output", "done") }
            }
        }
        val first = runner.run(parent, "go", Unit) as RunResult.Pending
        assertEquals(listOf("job"), effects)
        val result = runner.resume(runner.restore(first.snapshot(), parent, Unit), mapOf("verify" to true))
        assertEquals(listOf("job", "verified", "transfer"), effects)
        assertSame(next, result.lastAgent)
        assertEquals(4, result.usage.requests)
    }
}
