package dev.oai.client.chatgpt

import dev.oai.client.openAIHttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import java.net.URLEncoder
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** Safe diagnostic fields. Token endpoint bodies and browser URLs are deliberately excluded. */
class ChatGPTAuthException internal constructor(
    val code: String,
    val status: Int? = null,
    val requestId: String? = null,
) : RuntimeException("ChatGPT authentication failed ($code)")

private val invalidRefresh = setOf(
    "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
    "refresh_token_invalidated", "refresh_token_reused",
)

internal fun ChatGPTAuthException.invalidatesSession(): Boolean = when (status) {
    null -> code == "account_mismatch" || code == "invalid_id_token"
    in 400..499 -> code in invalidRefresh
    else -> false
}

internal fun oauthError(value: String?): String =
    value?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,63}")) } ?: "oauth_error"

internal fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

internal class ChatGPTAuth(
    private val clock: Clock,
    private val origin: String = ISSUER,
) : AutoCloseable {
    init {
        require(origin == ISSUER || origin.isLoopbackServer())
    }

    private val http = openAIHttpClient()

    override fun close() = http.close()

    private fun grant(authorization: Authorization) = mapOf(
        "grant_type" to "authorization_code",
        "client_id" to authorization.clientId,
        "code" to authorization.code,
        "code_verifier" to authorization.verifier,
        "redirect_uri" to authorization.redirect,
    )

    suspend fun identity(authorization: Authorization, secret: String?): ChatGPTIdentity {
        val basic = secret?.let {
            val parts = listOf(authorization.clientId, it).joinToString(":") { value ->
                URLEncoder.encode(value, Charsets.UTF_8)
            }
            Base64.getEncoder().encodeToString(parts.toByteArray(Charsets.US_ASCII))
        }
        val response = request("/api/accounts/oauth/token", grant(authorization), basic = basic)
        val token = response.string("id_token") ?: throw ChatGPTAuthException("invalid_token_response")
        return verifyIdentity(token, keys(), authorization.clientId, authorization.nonce,
            clock.instant(), refreshing = false)
    }

    suspend fun exchange(authorization: Authorization): Registration {
        val fields = grant(authorization) + ("resource" to RESOURCE)
        val tokens = request("/api/accounts/oauth/token", fields).credentials(authorization.nonce)
        val identity = verifyIdentity(tokens.idToken, keys(), authorization.clientId,
            authorization.nonce, clock.instant(), refreshing = false)
        return Registration(authorization.clientId, identity.subject, identity.email,
            identity.emailVerified, identity.name, tokens, UUID.randomUUID().toString())
    }

    suspend fun refresh(registration: Registration, previous: Credentials): Credentials {
        val refresh = previous.refreshToken ?: throw ChatGPTAuthException("sign_in_required")
        val body = request("/api/accounts/oauth/token", mapOf(
            "grant_type" to "refresh_token",
            "client_id" to registration.clientId,
            "refresh_token" to refresh,
            "resource" to RESOURCE,
        ))
        val tokens = body.credentials(previous.nonce, previous)
        if ("id_token" in body) {
            val identity = verifyIdentity(tokens.idToken, keys(), registration.clientId,
                previous.nonce, clock.instant(), refreshing = true)
            if (identity.subject != registration.subject) throw ChatGPTAuthException("account_mismatch")
        }
        return tokens
    }

    private suspend fun keys() = request("/.well-known/jwks.json").toString()

    private fun JsonObject.credentials(nonce: String, previous: Credentials? = null): Credentials {
        val scope = if ("scope" in this) string("scope")?.split(Regex("\\s+"))?.toSet().orEmpty()
            else previous?.scopes.orEmpty()
        val idToken = if ("id_token" in this) string("id_token") else previous?.idToken
        val accessToken = string("access_token")
        val refreshToken = if ("refresh_token" in this) string("refresh_token") else previous?.refreshToken
        val lifetime = (get("expires_in") as? JsonPrimitive)?.longOrNull ?: 0L
        if (idToken == null || lifetime !in 0..Int.MAX_VALUE.toLong() ||
            (accessToken != null && !string("token_type").equals("Bearer", true)) ||
            ("chatgpt.tokens.use.direct" in scope && (accessToken == null || lifetime == 0L)) ||
            ("refresh_token" in this && refreshToken == null)) {
            throw ChatGPTAuthException("invalid_token_response")
        }
        val earliest = (get("earliest_refresh_at") as? JsonPrimitive)?.let { value ->
            value.longOrNull ?: value.contentOrNull?.let { runCatching { Instant.parse(it).epochSecond }.getOrNull() }
        }
        return Credentials(idToken, nonce, accessToken, refreshToken, scope, clock.instant().epochSecond + lifetime, earliest)
    }

    suspend fun revoke(clientId: String, token: String): Boolean {
        repeat(2) { index ->
            try {
                val discovery = request("/.well-known/openid-configuration")
                val endpoint = discovery.string("revocation_endpoint")
                if (discovery.string("issuer") != ISSUER || endpoint == null ||
                    !endpoint.startsWith(ISSUER + "/")) return false
                request(endpoint.removePrefix(ISSUER), mapOf(
                    "token" to token, "token_type_hint" to "refresh_token", "client_id" to clientId,
                ), revocation = true)
                return true
            } catch (error: ChatGPTAuthException) {
                if (error.code != "network_error" && (error.status ?: 0) < 500) return false
                if (index == 0) delay(500)
            }
        }
        return false
    }

    private suspend fun request(
        path: String, fields: Map<String, String>? = null, revocation: Boolean = false, basic: String? = null,
    ): JsonObject {
        try {
            val response = http.request(origin + path) {
                header("Accept", "application/json")
                if (basic != null) header("Authorization", "Basic " + basic)
                timeout {
                    connectTimeoutMillis = 5_000
                    requestTimeoutMillis = 20_000
                }
                if (fields != null) {
                    method = HttpMethod.Post
                    setBody(FormDataContent(parameters { fields.forEach { (key, value) -> append(key, value) } }))
                }
            }
            val status = response.status.value
            val requestId = response.headers["openai-request-id"] ?: response.headers["x-request-id"]
            if (status == 200 && revocation) return JsonObject(emptyMap())
            val body = response.bodyAsText()
            val data = try {
                Json.parseToJsonElement(body) as? JsonObject
            } catch (_: IllegalArgumentException) { null }
            if (status != 200) {
                val code = data?.string("error") ?: (data?.get("error") as? JsonObject)?.string("code")
                throw ChatGPTAuthException(oauthError(code), status, requestId)
            }
            return data ?: throw ChatGPTAuthException("invalid_response", status, requestId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ChatGPTAuthException) {
            throw error
        } catch (_: Exception) {
            throw ChatGPTAuthException("network_error")
        }
    }
}
