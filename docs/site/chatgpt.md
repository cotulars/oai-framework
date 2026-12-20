# Sign in with ChatGPT

Choose a flow before adding a sign-in button. Both are in `dev.oai.client.chatgpt` in the [client module](start.html). Neither gives your application access to a user's private chats, memories, or project keys.

| Use case | Start with | What the user can authorize |
| --- | --- | --- |
| Locally running open-source desktop app or CLI | `ChatGPTLogin` | Identity and optional model access through an eligible ChatGPT plan |
| Website with an OpenAI-issued OAuth client ID | `ChatGPTWebLogin` | Identity for a session managed by your website |
| Project API, Decisions, Realtime, GPT-Live, Files or administration | [OpenAIClient](http.html) | Project or admin key permissions |

OpenAI controls availability by user, plan, workspace and app. For paid or remotely hosted applications, review the [participation requirements](https://developers.openai.com/siwc/token-sharing-open-source) before deploying. A registered website login alone cannot authorize model calls.

## Try the desktop example

From the repository on macOS or Linux, run the following command in a terminal.

```sh
./gradlew :examples:chatgpt --console=plain
```

1. Enter `new` for a first sign-in. The system browser opens OpenAI's authorization page. Review the permissions and return to the terminal.
2. Choose a model from the active account's list. Enter a prompt, then type `send` to make one request using that account's plan or credits. Leave a prompt blank to exit.
3. On the next run, select a saved account number and enter `use`, `sign-in`, or `sign-out`. To add another account, choose `new`. The example stores its record in `~/.config/oai-framework-example`.

The [complete example](https://github.com/cotulars/oai-framework/blob/release/examples/src/main/kotlin/dev/oai/examples/ChatGPT.kt) handles missing permission, explicit consent, multiple accounts and sign-out. It works without `OPENAI_API_KEY`.

## ChatGPTLogin and account selection

Create one login manager for the application. Give it your actual app name and a dedicated, stable storage location. Open a browser only in response to the user's sign-in action. The following function takes the client ID from a choice in your account picker. Pass `null` only when the user chooses to add an account.

```kotlin
import dev.oai.client.chatgpt.*
import java.nio.file.Path

suspend fun selectAccount(login: ChatGPTLogin, selectedId: String?): ChatGPTSession {
    if (selectedId == null) return login.signIn()
    val account = login.accounts().single { it.clientId == selectedId }
    return if (account.signedIn) login.resume(account) else login.signIn(account)
}

suspend fun listModels(selectedId: String?): List<ChatGPTModel> {
    val folder = Path.of(System.getProperty("user.home"), ".config", "my-kotlin-app")
    return ChatGPTLogin("My Kotlin App", folder).use { login ->
        val session = selectAccount(login, selectedId)
        if (session.account.planEnabled) session.models() else emptyList()
    }
}
```

- `accounts()` includes signed-out registrations. Display each with a distinct stable label, including the active account. Never merge registrations by email. Use the issuer, issued client ID and verified subject together.
- `signIn()` opens a fresh browser flow. `signIn(account)` reuses the selected registration. The SDK checks the identity before replacing its credentials. `resume(account)` opens a saved session without a browser. It can still require renewal on the next authenticated request.
- `account.planEnabled` is a snapshot of the granted scopes. A user may sign in without granting plan access. If the user explicitly opts in later, call `login.signIn(account, requestConsent = true)` and check the new session. Never silently switch to a project key.
- Closing the login manager releases its connections and pending loopback listener. It preserves saved registrations. Keep it open while using a session.

The browser callback binds to `127.0.0.1` on a free port. Each attempt uses a fresh state, nonce, and PKCE S256 challenge. The SDK checks the ID token against OpenAI's signing keys, issuer, audience, expiry and nonce. The default timeout is ten minutes. Cancel the coroutine to abandon the attempt. If the JVM cannot open a system browser, supply an `openBrowser: (URI) -> Unit` handler that launches the local browser. Treat the entire authorization URI as sensitive.

## ChatGPTSession, models and streaming

Refresh the model list on account changes. Display `displayName` in server order and send the selected `slug`. Show **Using ChatGPT plan** and a [Manage usage](https://chatgpt.com/settings/usage) link near the model picker. See OpenAI's [usage guidance](https://developers.openai.com/siwc/token-sharing-open-source/profiles-and-sessions).

```kotlin
import dev.oai.client.ResponsesEvent
import dev.oai.client.chatgpt.ChatGPTSession

suspend fun ask(session: ChatGPTSession, modelSlug: String, question: String) {
    require(session.account.planEnabled)
    session.stream(modelSlug, question).collect { event ->
        when (event) {
            is ResponsesEvent.TextDelta -> print(event.delta)
            is ResponsesEvent.Completed -> println()
            else -> Unit
        }
    }
}
```

For one complete answer, call `session.respond(modelSlug, question).outputText`. Both methods accept `CreateResponse` or a `JsonObject` for structured input. Each collection of a flow starts a new request. The HTTP transport converts plain text to an input array, sets `store = false` and `stream = true`, and waits for `response.completed`. Keep history locally and send the required input items on each turn.

## ChatGPTResponsesSocket and continuation

```kotlin
import dev.oai.client.chatgpt.ChatGPTSession
import kotlinx.coroutines.withTimeout

suspend fun conversation(session: ChatGPTSession, modelSlug: String) = withTimeout(60_000) {
    session.connectResponses().use { socket ->
        println(socket.respond(modelSlug, "Suggest a name for my recipe app.").outputText)
        val next = socket.respond(modelSlug, "Give it a tagline.", continuePrevious = true)
        println(next.outputText)
    }
}
```

One socket handles one turn at a time. `continuePrevious = true` references only the last completed response on that connection. You can also collect `socket.stream(...)`. A failed turn, early exit from collection, or disconnect ends the connection. Reconnect with the necessary local history. The SDK does not replay interrupted requests.

## ChatGPTResponsesModel for agents

Add [openai-agents](start.html). The adapter passes local function tools and handoffs through a developer `additional_tools` item. Give a runner its own history for each registration. Use local history for every turn, including tool outputs.

```kotlin
import dev.oai.agents.*
import dev.oai.client.chatgpt.ChatGPTSession
import java.time.Instant

suspend fun askClock(session: ChatGPTSession, modelSlug: String) {
    val clock = agent<Unit>("Clock", modelSlug) {
        instructions = "Read the UTC time using the clock tool."
        tool("clock", "Read UTC") { _, _ -> Instant.now().toString() }
    }
    val runner = Runner(ChatGPTResponsesModel(session))
    when (val run = runner.run(clock, "What time is it?", Unit, maxTurns = 3)) {
        is RunResult.Completed -> println(run.output)
        is RunResult.Pending -> println("Approval required.")
    }
}
```

For connection reuse, create `ChatGPTResponsesModel(socket)` inside `session.connectResponses().use { socket -> ... }`. The runner still sends its local history. Apply approvals to tools that act on behalf of the user. See the [agents guide](agents.html) for resuming a pending run.

## Supported inputs and errors

The [OpenAI plan preview](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations) supports text, compatible images and file inputs, local tools and permitted web search. Use developer instructions. Omit sampling overrides, output-token limits, background execution, remote conversation IDs and hosted tools such as file search or Code Interpreter. Audio and video require project credentials.

| Signal | Application behavior |
| --- | --- |
| `ChatGPTAuthException` | Inspect `code`, optional `status` and `requestId`. Offer sign-in on `sign_in_required` or a terminal refresh error. Respect `access_denied`. |
| `ApiException` | Inspect the HTTP status, error code, parameter, detail and request ID. Keep credentials on temporary server failures. |
| `ChatGPTStreamException` | Treat partial text as unfinished. Inspect `type`, `code`, `param` and `requestId` when present. The raw event may contain private content. |
| `subscription_sharing_usage_limit_exceeded` | Stop new requests. Direct the user to [Manage usage](https://chatgpt.com/settings/usage). |
| `subscription_sharing_user_not_eligible` | Explain the account or workspace restriction. Repeating sign-in cannot change it. |
| `SocketException` | The WebSocket failed. Close it and offer a fresh conversation using saved context. |

## ChatGPTStorage, refresh and sign-out

The default file storage uses a private POSIX directory (0700) and credential file (0600). It stores **unencrypted credentials** protected by the operating system's file permissions. Choose an app-specific directory outside the repository and shared or synced folders. For a keychain or a non-POSIX platform, implement `ChatGPTStorage` and pass it instead of a directory. Treat the record as opaque bytes. Serialize transactions across all processes, replace records atomically and preserve committed saves even if the enclosing transaction later fails.

Refresh runs near expiry under the storage lock and saves rotated credentials before releasing it. A terminal refresh failure clears unusable tokens. Temporary network failures preserve the account. Avoid logging secrets, authorization URLs, returned queries, tokens or full error payloads.

```kotlin
import dev.oai.client.chatgpt.*

suspend fun disconnect(session: ChatGPTSession): String = when (session.signOut()) {
    ChatGPTSignOut.REVOKED -> "OpenAI confirmed sign-out."
    ChatGPTSignOut.LOCAL_ONLY -> "Signed out locally. Check connected apps in ChatGPT settings."
    ChatGPTSignOut.NO_REFRESH_TOKEN -> "Signed out locally. There was no refresh token to revoke."
}
```

You can also call `login.signOut(account)` from the account picker. Stop the account's active work first. Local sign-out retains its registration, basic identity and installation ID for later sign-in. Explain any unconfirmed remote revocation and offer ChatGPT settings.

## ChatGPTWebLogin for registered websites

Obtain an OAuth client ID and register your exact HTTPS callback with OpenAI. Keep the following code on the server. Use `publicClient(clientId, redirectUri)` for a registered public client. A confidential client also needs its secret in a server-side secret manager.

```html
<a data-oai-siwc-button href="/auth/openai">Sign in with ChatGPT</a>
```

```kotlin
import dev.oai.client.chatgpt.*
import java.net.URI

fun createWebLogin(clientId: String, secret: String): ChatGPTWebLogin =
    ChatGPTWebLogin.confidentialClient(
        clientId,
        URI.create("https://app.example.org/auth/openai/callback"),
        secret,
    )

fun beginLogin(web: ChatGPTWebLogin, browserSessionId: String): ChatGPTWebAttempt =
    web.begin(browserSessionId)

suspend fun callback(
    pending: ChatGPTWebAttempt,
    browserSessionId: String,
    rawQuery: String,
): ChatGPTIdentity = pending.complete(browserSessionId, rawQuery)
```

1. Create a random pre-login browser session on the server. Set a secure, HTTP-only, SameSite=Lax cookie for the redirect flow. Keep the pending attempt in a server-side store keyed by that session, with a ten-minute expiry. Redirect the browser to `pending.authorizationUri`.
2. On return, resolve the original session from the cookie and atomically remove its pending attempt. Pass the callback's original undecoded query without `?`. Never accept the browser session ID from a query parameter. Each attempt is single-use, including rejected callbacks.
3. After success, identify the local user by `issuer`, `clientId` and `subject`. Rotate the application session ID. Treat email as verified only when `emailVerified` is true. Clear temporary state on every exit.
4. Close the web login client at shutdown. Pending attempts live in JVM memory. Route the callback to the owning instance and start a fresh sign-in if that instance restarts.

Review OpenAI's [website integration guide](https://developers.openai.com/siwc/website) and [quickstart](https://developers.openai.com/siwc/quickstart) for registration, approved branding, and eligibility.
