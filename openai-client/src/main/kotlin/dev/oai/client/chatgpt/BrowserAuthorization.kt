package dev.oai.client.chatgpt

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Desktop
import java.net.InetSocketAddress
import java.net.URI

private const val CALLBACK = "/auth/callback"

internal fun browse(uri: URI) {
    check(Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
        "Supply an openBrowser callback for this desktop"
    }
    Desktop.getDesktop().browse(uri)
}

/** Each instance owns one loopback listener, one state, one nonce and one verifier. */
internal class BrowserAuthorization(
    private val appName: String,
    private val hostId: String,
    private val clientId: String?,
    private val idTokenHint: String?,
    private val requestConsent: Boolean,
) {
    private val attempt = OAuthAttempt(clientId)

    suspend fun authorize(timeoutMillis: Long, openBrowser: (URI) -> Unit, closed: Deferred<Unit>): Authorization {
        val result = CompletableDeferred<Authorization>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val authority = "127.0.0.1:" + server.address.port
        val redirect = "http://" + authority + CALLBACK
        try {
            server.createContext(CALLBACK) { exchange ->
                exchange.use {
                    if (exchange.requestMethod != "GET" || exchange.requestURI.rawPath != CALLBACK ||
                        exchange.requestURI.isAbsolute || exchange.requestHeaders.getFirst("Host") != authority) {
                        exchange.reply(400)
                        return@use
                    }
                    val params = callbackParameters(exchange.requestURI.rawQuery)
                    if (params == null || params["state"] != attempt.state || result.isCompleted) {
                        exchange.reply(400)
                        return@use
                    }
                    try {
                        val response = attempt.validate(params, redirect)
                        try {
                            exchange.reply(200)
                        } finally {
                            result.complete(response)
                        }
                    } catch (failure: ChatGPTAuthException) {
                        try {
                            exchange.reply(400)
                        } finally {
                            result.completeExceptionally(failure)
                        }
                    }
                }
            }
            server.start()
            return withTimeoutOrNull(timeoutMillis) {
                withContext(Dispatchers.IO) {
                    if (closed.isCompleted) throw ChatGPTAuthException("login_closed")
                    try {
                        openBrowser(url(redirect))
                    } catch (error: kotlinx.coroutines.CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // A browser exception may contain the authorization URL and an ID token hint.
                        throw ChatGPTAuthException("browser_unavailable")
                    }
                }
                select {
                    closed.onAwait { throw ChatGPTAuthException("login_closed") }
                    result.onAwait { it }
                }
            } ?: throw ChatGPTAuthException("login_timeout")
        } finally {
            server.stop(0)
            result.cancel()
        }
    }

    private fun url(redirect: String): URI {
        val extra = mutableMapOf("ext_agent_host_id" to hostId, "resource" to RESOURCE)
        if (clientId == null) extra["agent_name_hint"] = appName
        else if (idTokenHint != null) extra["id_token_hint"] = idTokenHint
        if (requestConsent) extra["prompt"] = "consent"
        return attempt.url(redirect, IDENTITY_SCOPES + " offline_access resource.invoke chatgpt.tokens.use.direct", extra)
    }
}

private fun HttpExchange.reply(status: Int) {
    val message = if (status == 200) "Return to the application to finish signing in. You can close this tab."
        else "This sign-in attempt could not be accepted. Return to the application."
    val body = message.encodeToByteArray()
    responseHeaders.set("Cache-Control", "no-store")
    responseHeaders.set("Referrer-Policy", "no-referrer")
    responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
    responseHeaders.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
    sendResponseHeaders(status, body.size.toLong())
    responseBody.use { it.write(body) }
}
