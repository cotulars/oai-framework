package dev.oai.client.chatgpt

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

internal fun fixture(block: suspend ChatGPTFixture.() -> Unit) = runBlocking {
    ChatGPTFixture().use { withTimeout(15_000) { it.block() } }
}

internal fun decodeForm(query: String) = query.split("&").associate {
    it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8)
}

internal class ChatGPTFixture : AutoCloseable {
    companion object {
        val key: RSAKey by lazy { RSAKeyGenerator(2048).keyID("local-key").generate() }
        const val GRANTED = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
        const val MODELS = """{"models":[{"visibility":"hidden","slug":"private"},{"visibility":"list","display_name":"Test B","slug":"b"},{"visibility":"list","display_name":"Test A","slug":"a"}]}"""
    }

    val directory = Files.createTempDirectory("siwc-test-")
    val auth = MockWebServer()
    val api = MockWebServer()
    val now = Instant.parse("2026-12-18T12:00:00Z")
    val requests = mutableListOf<Map<String, String>>()
    var clientId = "oaiapp_test"
    var subject = "subject"
    var grant = GRANTED
    var lifetime = 3600L
    var browser: (Map<String, String>) -> Unit = { params -> approve(params) }
    val login = newLogin()

    fun newLogin(seconds: Long = 0, timeoutMillis: Long = 4000) = ChatGPTLogin(
        "Test & Demo", FileStorage(directory), timeoutMillis, { uri ->
            assertEquals("https://auth.openai.com/api/accounts/authorize", uri.toString().substringBefore('?'))
            val params = decodeForm(uri.rawQuery)
            requests.add(params)
            browser(params)
        }, Clock.fixed(now.plusSeconds(seconds), ZoneOffset.UTC),
        auth.url("/").toString().trimEnd('/'), api.url("/v1").toString(),
    )

    fun callback(params: Map<String, String>, query: String, status: Int = 200) {
        val url = URI(params.getValue("redirect_uri") + "?" + query).toURL()
        assertEquals("127.0.0.1", url.host)
        assertEquals("/auth/callback", url.path)
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 1_000
        connection.readTimeout = 2_000
        try {
            assertEquals(status, connection.responseCode)
            assertEquals("no-store", connection.getHeaderField("Cache-Control"))
        } finally {
            connection.disconnect()
        }
    }

    fun jwt(nonce: String?, modify: JWTClaimsSet.Builder.() -> Unit = {}): String {
        val claims = JWTClaimsSet.Builder().issuer(ISSUER).subject(subject).audience(clientId)
            .issueTime(Date.from(now.minusSeconds(5))).expirationTime(Date.from(now.plusSeconds(7_200)))
            .claim("email", "user@example.org").claim("email_verified", true).claim("name", "Demo")
        if (nonce != null) claims.claim("nonce", nonce)
        val token = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build(),
            claims.apply(modify).build())
        token.sign(RSASSASigner(key))
        return token.serialize()
    }

    fun token(idToken: String? = null, access: String = "oauth-access", refresh: String? = "rotate-1",
              expires: Long = lifetime, scopes: String? = grant, earliest: Long? = null) {
        val body = buildJsonObject {
            idToken?.let { put("id_token", it) }
            put("access_token", access)
            refresh?.let { put("refresh_token", it) }
            put("token_type", "Bearer")
            put("expires_in", expires)
            scopes?.let { put("scope", it) }
            earliest?.let { put("earliest_refresh_at", it) }
        }
        auth.enqueue(MockResponse().setBody(body.toString()))
        if (idToken != null) auth.enqueue(MockResponse().setBody(JWKSet(key.toPublicJWK()).toString()))
    }

    fun approve(params: Map<String, String>, idToken: String = jwt(params["nonce"])) {
        token(idToken)
        val suffix = if (params["client_id"] == "dynamic_agent_client") "&client_id=" + clientId else ""
        callback(params, "state=" + params["state"] + "&code=new%2Bcode&scope=openid" + suffix)
    }

    fun exchange(): Map<String, String> {
        val request = assertNotNull(auth.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/api/accounts/oauth/token", request.path)
        assertEquals("POST", request.method)
        assertEquals("application/x-www-form-urlencoded", request.getHeader("Content-Type")?.substringBefore(';'))
        assertEquals(null, request.getHeader("Authorization"))
        return decodeForm(request.body.readUtf8())
    }

    fun keys() = assertEquals("/.well-known/jwks.json", auth.takeRequest(2, TimeUnit.SECONDS)?.path)

    override fun close() {
        login.close()
        auth.close()
        api.close()
        directory.toFile().deleteRecursively()
    }
}
