# OpenAI SDK for Kotlin/JVM

Build with OpenAI from a Kotlin server or desktop application. Start with one model request, then add streamed output, tools, state, or bidirectional voice.

[Get started](start.html) · [Sign in with ChatGPT](chatgpt.html) · [What's new in 0.2.0](updates.html) · [Browse the API reference](api.html)

## Guides

| Goal | Guide |
| --- | --- |
| Install the SDK and send a request | [Quickstart](start.html) |
| Sign users in, select accounts and run eligible requests | [Sign in with ChatGPT](chatgpt.html) |
| Upgrade from 0.1.x and try new API features | [API updates](updates.html) |
| Handle streaming, files, pagination and errors | [HTTP client](http.html) |
| Run stateful agents with tools and approvals | [Agents](agents.html) |
| Connect tools from MCP and instrument a run | [MCP and tracing](integrations.html) |
| Implement a voice or streaming conversation | [WebSockets and voice](voice.html) |
| Build locally and understand release verification | [Project and releases](project.html) |

## Reference

The [operation reference](api.html) includes every HTTP operation and SDK alias in the compatibility registry. Each entry shows a Kotlin call and its available overloads. The [helper reference](helpers.html) and [agent capability reference](capabilities.html) include examples extracted from the tests for each supported entry. The [model catalog](models.html) lists generated request, response, and event types with construction examples and field signatures.

## Package distribution

Use Maven Central for `dev.sphere-ecosystems:openai-client` and `dev.sphere-ecosystems:openai-agents`. This site also hosts the [client](dev/sphere-ecosystems/openai-client/maven-metadata.xml) and [agents](dev/sphere-ecosystems/openai-agents/maven-metadata.xml) Maven metadata for the Pages mirror.
