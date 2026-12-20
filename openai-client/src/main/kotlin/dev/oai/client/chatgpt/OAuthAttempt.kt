package dev.oai.client.chatgpt

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal const val ISSUER = "https://auth.openai.com"
internal const val RESOURCE = "https://api.openai.com/v1"
private const val DYNAMIC_CLIENT = "dynamic_agent_client"
internal const val IDENTITY_SCOPES = "openid profile email"
private val random = SecureRandom()
private val base64Url = Base64.getUrlEncoder().withoutPadding()

// The internal clock and endpoint overrides are for in-process test servers only.
internal fun String.isLoopbackServer() = matches(Regex("""http://(localhost|127\.0\.0\.1|\[::1]):[0-9]{1,5}"""))

private fun randomValue() = base64Url.encodeToString(ByteArray(32).also(random::nextBytes))

internal class Authorization(
    val clientId: String,
    val code: String,
    val verifier: String,
    val redirect: String,
    val nonce: String,
)

internal class OAuthAttempt(private val clientId: String?) {
    val state = randomValue()
    private val nonce = randomValue()
    private val verifier = randomValue()

    fun url(redirect: String, scopes: String, extra: Map<String, String> = emptyMap()): URI {
        val challenge = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val parameters = linkedMapOf(
            "client_id" to (clientId ?: DYNAMIC_CLIENT),
            "response_type" to "code",
            "redirect_uri" to redirect,
            "scope" to scopes,
            "state" to state,
            "nonce" to nonce,
            "code_challenge_method" to "S256",
            "code_challenge" to base64Url.encodeToString(challenge),
        )
        parameters.putAll(extra)
        val query = parameters.entries.joinToString("&") { (name, value) ->
            name + "=" + URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
        }
        return URI.create(ISSUER + "/api/accounts/authorize?" + query)
    }

    fun validate(params: Map<String, String>, redirect: String): Authorization {
        if (params["state"] != state) throw ChatGPTAuthException("invalid_callback")
        if ("iss" in params && params["iss"] != ISSUER) throw ChatGPTAuthException("invalid_issuer")
        params["error"]?.let { throw ChatGPTAuthException(oauthError(it)) }
        val code = params["code"]
        val issued = params["client_id"] ?: clientId
        if (code.isNullOrBlank() || issued.isNullOrBlank() || issued == DYNAMIC_CLIENT ||
            (clientId != null && clientId != issued)) {
            throw ChatGPTAuthException("invalid_callback")
        }
        return Authorization(issued, code, verifier, redirect, nonce)
    }
}

internal fun callbackParameters(query: String?): Map<String, String>? {
    if (query == null || query.length > 16384) return null
    fun decode(value: String) = URLDecoder.decode(value, Charsets.UTF_8)
    val parameters = mutableMapOf<String, String>()
    try {
        for (field in query.split('&')) {
            val name = decode(field.substringBefore('='))
            val value = decode(field.substringAfter('=', ""))
            if (parameters.put(name, value) != null) return null
        }
    } catch (_: IllegalArgumentException) {
        return null
    }
    return parameters
}
