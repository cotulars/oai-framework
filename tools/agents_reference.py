"""Reproduce the checked-in Kotlin reference fixture using only an in-process Python transport."""
import asyncio
import json
from pathlib import Path
import sys

import agents as a
import httpx2
from openai import AsyncOpenAI
from check_agents import check_exports

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / "openai-agents/src/test/resources/python-agents.json"
VERSION = "0.26.2"


def tracing():
    # Do not install the default network exporter, even if a key is in the environment.
    a.set_trace_processors([])
    a.set_tracing_disabled(False)
    with a.trace("workflow", trace_id="trace_" + "0" * 32, group_id="group", metadata={"team": "qa"}) as trace:
        spans = [
            a.agent_span("test"), a.function_span("tool"), a.generation_span(model="mock"),
            a.response_span(), a.handoff_span("from", "to"), a.guardrail_span("check"),
            a.custom_span("extra", data={"tag": "test"}), a.task_span("task"), a.turn_span(2, "test"),
            a.mcp_tools_span("demo"), a.speech_group_span(), a.transcription_span(model="stt"),
            a.speech_span(model="tts"),
        ]
        data = []
        for span in spans:
            with span:
                pass
            data.append({k: v for k, v in span.export().items() if k not in ("id", "started_at", "ended_at")})
    a.set_tracing_disabled(True)
    return {"trace": trace.export(), "spans": data}


def call(name):
    return {"type": "function_call", "name": name, "call_id": name, "arguments": "{}", "status": "completed"}


def chat_history():
    from agents.models.chatcmpl_converter import Converter
    items = [
        {"role": "user", "content": [
            {"type": "input_text", "text": "question"},
            {"type": "input_image", "image_url": "https://example.org/test", "detail": "original"},
            {"type": "input_file", "file_id": "file_1"},
            {"type": "input_audio", "input_audio": {"data": "Zm9v", "format": "wav"}},
        ]},
        {"type": "reasoning", "id": "reason", "summary": []},
        {"type": "file_search_call", "id": "search", "queries": ["example"], "status": "completed"},
        call("lookup"),
        {"type": "message", "id": "msg_1", "role": "assistant", "status": "completed",
         "content": [{"type": "output_text", "text": "searching", "annotations": []}]},
        {"type": "function_call_output", "call_id": "search", "output": "ok"},
        {"type": "function_call_output", "call_id": "lookup", "output": "Paris"},
    ]
    messages = Converter.items_to_messages(items)
    for message in messages:
        for tool in message.get("tool_calls", []):
            function = tool["function"]
            function["arguments"] = json.dumps(json.loads(function["arguments"]), separators=(",", ":"))
    return {"input": items, "messages": messages}


async def session_history():
    session = a.SQLiteSession("a")
    items = [{"role": "user", "content": "one"}, {"role": "assistant", "content": "two"}]
    await session.add_items(items)
    history = {"items": await session.get_items(), "recent": await session.get_items(limit=1),
               "pop": await session.pop_item(), "remaining": await session.get_items()}
    await session.clear_session()
    history["empty"] = await session.pop_item()
    session.close()
    return history


async def guardrails(responses):
    events = []
    phase = None

    def respond(request):
        events.append("generate")
        return httpx2.Response(200, json=responses[2 if phase == "output" else 0])

    @a.input_guardrail(run_in_parallel=False)
    def check_input(ctx, agent, input):
        return a.GuardrailFunctionOutput(None, phase == "input")

    @a.output_guardrail
    def check_output(ctx, agent, output):
        return a.GuardrailFunctionOutput(None, phase == "output")

    @a.tool_input_guardrail
    def check_tool_input(data):
        guard = a.ToolGuardrailFunctionOutput
        return guard.raise_exception() if phase == "args" else guard.allow()

    @a.tool_output_guardrail
    def check_tool_output(data):
        return a.ToolGuardrailFunctionOutput.raise_exception()

    @a.function_tool(tool_input_guardrails=[check_tool_input], tool_output_guardrails=[check_tool_output])
    def lookup() -> str:
        events.append("invoke")
        return "Paris"

    async with AsyncOpenAI(api_key="fake", base_url="https://mock.invalid/v1",
                           http_client=httpx2.AsyncClient(transport=httpx2.MockTransport(respond))) as client:
        agent = a.Agent(name="test", model=a.OpenAIResponsesModel("mock", client), tools=[lookup],
                        input_guardrails=[check_input], output_guardrails=[check_output])
        for phase, tripwire in (("input", a.InputGuardrailTripwireTriggered),
                                ("output", a.OutputGuardrailTripwireTriggered),
                                ("args", a.ToolInputGuardrailTripwireTriggered),
                                ("result", a.ToolOutputGuardrailTripwireTriggered)):
            try:
                await a.Runner.run(agent, phase)
            except tripwire:
                events.append(phase)
            else:
                raise AssertionError(f"Expected a tripwire at {phase}")
    return events


def patch_cases():
    cases = [
        ("ignored", "+a\r\n+b\r\n+\r\n", "create"),
        ("", "+x\n*** End Patch", "create"),
        ("", "no prefix", "create"),
        ("a\n", "", "default"),
        ("abc", "-abc\n+one\n+two", "default"),
        ("a\r\nb\r\nc\r\n", "@@\n a\n-b\n+B\n c\n", "default"),
        ("a\nb\nc", "@@\n-a\n+A\n@@\n-c\n+C", "default"),
        ("x\nold\nx\nold\n", "@@\n-old\n+new\n*** End of File", "default"),
        ("a\n", "@@\n+b\n*** End of File", "default"),
        ("a\nb", "@@\n-a\n+A\n*** End of File", "default"),
        ("a\nb", "@@\n-a\n+A\n@@\n-a\n+B\n*** End of File", "default"),
        (" class A\nf\nok\n class B\nf\nok", "@@ class B\n@@ f\n-ok\n+better", "default"),
        ("a\nb", "@@ omitted\n-b\n+c", "default"),
        ("a\nb", "@@ omitted\n@@ b\n+c", "default"),
        ("  keep\n  old \n", "@@\n keep\n-old\n+new", "default"),
        ("old \nold", "-old\n+new", "default"),
        ("a\n\nb", "@@\n a\n\n-b\n+B", "default"),
        ("abc", "@@\n-xyz\n+one", "default"),
        ("abc", "@@", "default"),
        ("abc", "bad prefix", "default"),
    ]
    results = []
    for text, diff, mode in cases:
        try:
            output = a.apply_diff(text, diff, mode=mode)
        except ValueError:
            output = None
        results.append({"text": text, "diff": diff, "mode": mode, "result": output})
    return results


async def hosted_tools(response):
    fixture = {}

    def respond(request):
        body = json.loads(request.content)
        fixture["tools"] = body["tools"]
        fixture["include"] = sorted(body["include"])
        return httpx2.Response(200, json=response)

    tools = [
        a.FileSearchTool(["vs_1"], max_num_results=0, include_search_results=True),
        a.WebSearchTool(filters={"allowed_domains": ["example.org"]},
                        user_location={"type": "approximate", "country": "US"},
                        search_content_types=["text", "image"], image_settings={"caption": True}),
        a.ImageGenerationTool({"type": "image_generation", "quality": "high"}),
        a.CodeInterpreterTool({"type": "code_interpreter", "container": {"type": "auto"}}),
        a.HostedMCPTool({"type": "mcp", "server_label": "demo", "server_url": "https://example.org/mcp",
                         "defer_loading": True, "allowed_callers": ["direct", "programmatic"]}),
        a.ToolSearchTool(),
        a.ProgrammaticToolCallingTool(),
    ]
    async with AsyncOpenAI(api_key="fake", base_url="https://mock.invalid/v1",
                           http_client=httpx2.AsyncClient(transport=httpx2.MockTransport(respond))) as client:
        agent = a.Agent(name="demo", model=a.OpenAIResponsesModel("mock", client), tools=tools)
        await a.Runner.run(agent, "hello")
    return fixture


async def workflow():
    outputs = [
        call("lookup"),
        call("forward"),
        {"type": "message", "id": "msg_1", "role": "assistant", "status": "completed",
         "content": [{"type": "output_text", "text": "done", "annotations": []}]},
    ]
    responses = [
        {"id": f"resp_{i}", "status": "completed", "object": "response", "model": "mock", "output": [output],
         "usage": {"input_tokens": 10, "output_tokens": 3, "total_tokens": 13,
                   "input_tokens_details": {"cached_tokens": 2}, "output_tokens_details": {"reasoning_tokens": 1}}}
        for i, output in enumerate(outputs)
    ]
    requests = []
    calls = []

    def respond(request):
        assert request.method == "POST" and request.url.path == "/v1/responses"
        body = json.loads(request.content)
        response = responses[len(requests)]
        requests.append({
            "instructions": body["instructions"], "model": body["model"],
            "tools": sorted(tool["name"] for tool in body.get("tools", [])),
            "input_types": [item.get("type", "message") for item in body["input"]],
            "lookup_results": [item["output"] for item in body["input"]
                               if item.get("type") == "function_call_output" and item["call_id"] == "lookup"],
        })
        return httpx2.Response(200, json=response)

    @a.function_tool(needs_approval=True)
    def lookup() -> str:
        calls.append("lookup")
        return "Paris"

    async with AsyncOpenAI(api_key="fake", base_url="https://mock.invalid/v1",
                           http_client=httpx2.AsyncClient(transport=httpx2.MockTransport(respond))) as client:
        model = a.OpenAIResponsesModel("mock", client)
        second = a.Agent(name="second", instructions="reply", model=model)
        first = a.Agent(name="first", instructions="route", model=model, tools=[lookup],
                        handoffs=[a.handoff(second, tool_name_override="forward")])
        pending = await a.Runner.run(first, "hello")
        assert not calls and len(pending.interruptions) == 1
        state = pending.to_state()
        state.approve(pending.interruptions[0])
        result = await a.Runner.run(first, state)
        return {"responses": responses, "requests": requests, "calls": calls, "agent": result.last_agent.name,
                "final": result.final_output, "total_tokens": result.context_wrapper.usage.total_tokens}


if __name__ == "__main__":
    if a.__version__ != VERSION:
        sys.exit(f"Install openai-agents=={VERSION}")
    check_exports(a.__all__)
    fixture = {"version": VERSION, "tracing": tracing(), "workflow": asyncio.run(workflow())}
    fixture["session"] = asyncio.run(session_history())
    fixture["chat"] = chat_history()
    fixture["guardrails"] = asyncio.run(guardrails(fixture["workflow"]["responses"]))
    fixture["hosted"] = asyncio.run(hosted_tools(fixture["workflow"]["responses"][-1]))
    fixture["patches"] = patch_cases()
    if sys.argv[1:] == ["--write"]:
        FIXTURE.write_text(json.dumps(fixture, indent=2) + "\n")
    elif fixture != json.loads(FIXTURE.read_text()):
        sys.exit("Agents SDK behavior differs from python-agents.json")
    print(f"Validated Python Agents {VERSION} tracing, approvals, handoffs, session, guardrails, Chat history, hosted tools and diffs")
