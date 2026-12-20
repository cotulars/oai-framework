# Quickstart

Use Java 17 or later and Kotlin 2.4.21. Add the dependency to your application's Gradle build.

```kotlin
repositories { mavenCentral() }

dependencies {
    implementation("dev.sphere-ecosystems:openai-client:0.2.0")
}
```

Use `dev.sphere-ecosystems:openai-agents:0.2.0` when you also need the agent runner. The Kotlin import namespaces are `dev.oai.client`, `dev.oai.client.models`, `dev.oai.client.chatgpt`, and `dev.oai.agents`. Recompile applications upgrading from 0.1.x. See the [migration notes](updates.html).

## Choose your credentials

For a local open-source application with optional plan access, run `./gradlew :examples:chatgpt --console=plain`. The [Sign in with ChatGPT guide](chatgpt.html) also covers website identity. The examples below use a project key.

Set `OPENAI_API_KEY` in the application's environment. Keep the key in a server-side secret store and out of source control. Set `OPENAI_MODEL` to a model available to your project when running the repository examples.

```kotlin
import dev.oai.client.OpenAIClient
import dev.oai.client.create

suspend fun main() {
    OpenAIClient().use { client ->
        val reply = client.responses.create("gpt-4.1-mini", "Give me a Kotlin coroutine tip.")
        println(reply.outputText)
    }
}
```

The SDK reads the environment when you construct the client. Keep a client open for the application's lifetime if it serves concurrent requests. Close it after its coroutines and sessions finish.

## Run the repository examples

```sh
./gradlew :examples:run
./gradlew :examples:run --args=agent
./gradlew :examples:voice --console=plain
```

These commands make billable API requests. The voice example also uses the microphone and speakers. See the [voice guide](voice.html) for audio format and session lifetime.
