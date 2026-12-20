package dev.oai.client.chatgpt

import java.net.URI
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Identity-only OpenID Connect for a registered OpenAI web client.
 * Keep the client and the pending transaction on your server. Your application owns its session cookie.
 */
class ChatGPTWebLogin internal constructor(
    private val clientId: String,
    private val redirectUri: URI,
    private val secret: String?,
    private val clock: Clock,
    authOrigin: String,
) : AutoCloseable {
    init {
        require(clientId.isNotBlank() && clientId != "dynamic_agent_client")
        require(secret == null || secret.isNotBlank())
        require(redirectUri.scheme == "https" && redirectUri.host != null &&
            redirectUri.userInfo == null && redirectUri.fragment == null && redirectUri.query == null) {
            "Supply the registered HTTPS callback without credentials, a query or a fragment"
        }
    }

    private val auth = ChatGPTAuth(clock, authOrigin)

    companion object {
        fun publicClient(clientId: String, redirectUri: URI) =
            ChatGPTWebLogin(clientId, redirectUri, null, Clock.systemUTC(), ISSUER)

        fun confidentialClient(clientId: String, redirectUri: URI, clientSecret: String) =
            ChatGPTWebLogin(clientId, redirectUri, clientSecret, Clock.systemUTC(), ISSUER)
    }

    /** Bind the attempt to a server-generated browser session ID. Redirect to the returned URI. */
    fun begin(browserSessionId: String, timeoutMillis: Long = 600_000): ChatGPTWebAttempt {
        require(browserSessionId.isNotBlank() && timeoutMillis > 0)
        val deadline = clock.instant().plusMillis(timeoutMillis)
        val attempt = OAuthAttempt(clientId)
        val redirect = redirectUri.toASCIIString()
        return ChatGPTWebAttempt(attempt.url(redirect, IDENTITY_SCOPES)) { sessionId, rawQuery ->
            if (browserSessionId != sessionId) throw ChatGPTAuthException("invalid_browser_session")
            if (!clock.instant().isBefore(deadline)) throw ChatGPTAuthException("login_timeout")
            val params = callbackParameters(rawQuery) ?: throw ChatGPTAuthException("invalid_callback")
            auth.identity(attempt.validate(params, redirect), secret)
        }
    }

    override fun close() = auth.close()
}

/** One-use transaction. Do not send the transaction object or its server-side state to the browser. */
class ChatGPTWebAttempt internal constructor(
    val authorizationUri: URI,
    private val exchange: suspend (String, String) -> ChatGPTIdentity,
) {
    private val consumed = AtomicBoolean()

    /** Pass the original browser session ID from the server and the callback's undecoded query. */
    suspend fun complete(browserSessionId: String, rawQuery: String): ChatGPTIdentity {
        if (!consumed.compareAndSet(false, true)) throw ChatGPTAuthException("transaction_used")
        return exchange(browserSessionId, rawQuery)
    }
}
