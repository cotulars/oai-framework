package dev.oai.client.chatgpt

import kotlinx.coroutines.delay
import okhttp3.mockwebserver.MockResponse
import java.net.URI
import java.time.Clock
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.*

class ChatGPTWebLoginTest {
    private val redirect = URI.create("https://example.org/auth/chatgpt/callback")

    private fun ChatGPTFixture.web(secret: String? = null, clock: Clock = Clock.fixed(now, ZoneOffset.UTC)) =
        ChatGPTWebLogin(clientId, redirect, secret, clock, auth.url("/").toString().trimEnd('/'))

    @Test fun publicAndConfidentialClientsExchangeOneCodeForIdentityOnly() = fixture {
        for (secret in listOf(null, "local secret+&")) {
            web(secret).use { web ->
                val pending = web.begin("browser")
                val params = decodeForm(pending.authorizationUri.rawQuery)
                assertEquals(IDENTITY_SCOPES, params["scope"])
                assertNull(params["resource"])
                assertNull(params["client_secret"])
                assertNull(params["ext_agent_host_id"])
                assertEquals(redirect.toString(), params["redirect_uri"])
                assertEquals(clientId, params["client_id"])
                val signed = jwt(params["nonce"]) { claim("sid", "session-123") }
                auth.enqueue(MockResponse().setBody("""{"id_token":"$signed"}"""))
                auth.enqueue(MockResponse().setBody(com.nimbusds.jose.jwk.JWKSet(ChatGPTFixture.key.toPublicJWK()).toString()))
                val query = "state=" + params["state"] + "&code=code%2Bvalue"
                val identity = pending.complete("browser", query)
                assertEquals(subject, identity.subject)
                assertEquals(clientId, identity.clientId)
                assertEquals(ISSUER, identity.issuer)
                assertEquals("session-123", identity.sessionId)
                assertEquals("user@example.org", identity.email)
                val request = auth.takeRequest()
                val form = decodeForm(request.body.readUtf8())
                assertEquals("code+value", form["code"])
                assertEquals(clientId, form["client_id"])
                assertEquals(redirect.toString(), form["redirect_uri"])
                assertNull(form["client_secret"])
                assertNull(form["resource"])
                assertNotNull(form["code_verifier"])
                val header = request.getHeader("Authorization")
                if (secret == null) assertNull(header)
                else {
                    val encoded = Base64.getEncoder().encodeToString((clientId + ":local+secret%2B%26").toByteArray())
                    assertEquals("Basic " + encoded, header)
                }
                keys()
                assertEquals("transaction_used", assertFailsWith<ChatGPTAuthException> {
                    pending.complete("browser", query)
                }.code)
            }
        }
        assertEquals(0, api.requestCount)
    }

    @Test fun mismatchAndExpiryConsumeAttemptsBeforeAnyExchange() = fixture {
        web(clock = Clock.systemUTC()).use { web ->
            val pending = web.begin("browser")
            val query = "state=" + decodeForm(pending.authorizationUri.rawQuery)["state"] + "&code=test"
            assertEquals("invalid_browser_session", assertFailsWith<ChatGPTAuthException> {
                pending.complete("other", query)
            }.code)
            assertFailsWith<ChatGPTAuthException> { pending.complete("browser", query) }
            assertFailsWith<ChatGPTAuthException> { web.begin("browser").complete("browser", query) }
            val expired = web.begin("browser", 1)
            delay(10)
            assertEquals("login_timeout", assertFailsWith<ChatGPTAuthException> {
                expired.complete("browser", query)
            }.code)
        }
        assertEquals(0, auth.requestCount)
    }

    @Test fun insecureCallbackAndMissingSecretAreRejected() {
        assertFailsWith<IllegalArgumentException> {
            ChatGPTWebLogin.publicClient("test", URI.create("http://example.org/callback"))
        }
        assertFailsWith<IllegalArgumentException> {
            ChatGPTWebLogin.confidentialClient("test", redirect, " ")
        }
    }
}
