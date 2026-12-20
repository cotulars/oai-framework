package dev.oai.client.chatgpt

import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Base64
import java.util.Date
import kotlin.test.*

class ChatGPTLoginTest {
    @Test fun firstLoginValidatesStatePkceAndIdentity() = fixture {
        browser = { params ->
            assertTrue(Files.exists(directory.resolve("chatgpt.json")))
            callback(params, "code=ignored&state=wrong&client_id=other", 400)
            callback(params, "code=A&code=B&state=" + params["state"], 400)
            approve(params)
        }
        val session = login.signIn()
        val start = requests.single()
        assertEquals("dynamic_agent_client", start["client_id"])
        assertEquals("Test & Demo", start["agent_name_hint"])
        assertTrue(start.getValue("ext_agent_host_id").matches(Regex("urn:uuid:[a-f0-9-]{36}")))
        assertEquals("code", start["response_type"])
        assertEquals("S256", start["code_challenge_method"])
        assertEquals(RESOURCE, start["resource"])
        assertEquals(ChatGPTFixture.GRANTED, start["scope"])
        assertNotEquals(start["nonce"], start["state"])
        val form = exchange()
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("new+code", form["code"])
        assertEquals(clientId, form["client_id"])
        assertEquals(RESOURCE, form["resource"])
        assertEquals(start["redirect_uri"], form["redirect_uri"])
        assertFalse("client_secret" in form)
        val challenge = MessageDigest.getInstance("SHA-256").digest(form.getValue("code_verifier").toByteArray())
        assertEquals(start["code_challenge"], Base64.getUrlEncoder().withoutPadding().encodeToString(challenge))
        keys()
        assertEquals(2, auth.requestCount)
        assertEquals(subject, session.account.subject)
        assertEquals("user@example.org", session.account.email)
        assertTrue(session.account.emailVerified)
        assertTrue(session.account.planEnabled)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve("chatgpt.json"))))
        assertFalse(session.toString().contains("oauth-access"))
        assertFalse(session.account.toString().contains("user@example.org"))
    }

    @Test fun denialMalformedCallbacksAndWrongIssuerNeverExchangeCodes() = fixture {
        for ((query, code) in listOf(
            "error=access_denied&code=ignored" to "access_denied",
            "code=test" to "invalid_callback",
            "code=test&client_id=dynamic_agent_client" to "invalid_callback",
            "code=test&client_id=app&iss=https%3A%2F%2Fother.invalid" to "invalid_issuer",
        )) {
            browser = { params -> callback(params, "state=" + params["state"] + "&" + query, 400) }
            assertEquals(code, assertFailsWith<ChatGPTAuthException> { login.signIn() }.code)
        }
        assertTrue(login.accounts().isEmpty())
        assertEquals(0, auth.requestCount)
        assertEquals(4, requests.map { it["state"] }.distinct().size)
        assertEquals(4, requests.map { it["nonce"] }.distinct().size)
        assertEquals(4, requests.map { it["code_challenge"] }.distinct().size)
    }

    @Test fun invalidIdTokensAreRejectedWithoutExposingCredentials() = fixture {
        val jwks = JWKSet(ChatGPTFixture.key.toPublicJWK()).toString()
        val other = RSAKeyGenerator(2048).keyID(ChatGPTFixture.key.keyID).generate()
        val cases = listOf(
            jwt("wrong"), jwt(null), jwt("nonce") { issuer("https://evil.invalid") },
            jwt("nonce") { audience("other") }, jwt("nonce") { claim("azp", "other") },
            jwt("nonce") { subject("") }, jwt("nonce") { issueTime(Date.from(now.plusSeconds(120))) },
            jwt("nonce") { expirationTime(Date.from(now.minusSeconds(60))) },
            jwt("nonce") { notBeforeTime(Date.from(now.plusSeconds(100))) },
            "not-a-token",
        ).map { it to jwks } + (jwt("nonce") to JWKSet(other.toPublicJWK()).toString())
        for ((token, keys) in cases) {
            val error = assertFailsWith<ChatGPTAuthException> {
                verifyIdentity(token, keys, clientId, "nonce", now, refreshing = false)
            }
            assertEquals("invalid_id_token", error.code)
            assertFalse(error.toString().contains(token))
        }
        browser = { params -> approve(params, jwt("wrong")) }
        assertFailsWith<ChatGPTAuthException> { login.signIn() }
        assertTrue(login.accounts().isEmpty())
    }

    @Test fun reauthorizationAndAccountSwitchingStayBoundToVerifiedRegistration() = fixture {
        val original = login.signIn()
        val first = requests.single()
        val again = login.signIn(original.account, requestConsent = true)
        val second = requests.last()
        assertEquals(first["ext_agent_host_id"], second["ext_agent_host_id"])
        assertEquals(clientId, second["client_id"])
        assertEquals("consent", second["prompt"])
        assertFalse("agent_name_hint" in second)
        assertNotNull(second["id_token_hint"])
        assertEquals("sign_in_required", assertFailsWith<ChatGPTAuthException> { original.models() }.code)
        browser = { callback(it, "state=" + it["state"] + "&client_id=other&code=test", 400) }
        assertFailsWith<ChatGPTAuthException> { login.signIn(again.account) }
        subject = "wrong-account"
        browser = { approve(it) }
        assertEquals("account_mismatch", assertFailsWith<ChatGPTAuthException> { login.signIn(again.account) }.code)
        assertEquals(again.account.subject, login.accounts().single().subject)
        clientId = "oaiapp_second"
        val other = login.signIn()
        assertEquals(2, login.accounts().size)
        assertEquals(again.account.email, other.account.email)
        assertNotEquals(again.account.clientId, other.account.clientId)
        assertEquals(1, requests.map { it["ext_agent_host_id"] }.distinct().size)
        assertNull(requests.last()["id_token_hint"])
        assertEquals("dynamic_agent_client", requests.last()["client_id"])
    }

    @Test fun expiredCodeUsesIssuedIdAndFreshBrowserFlow() = fixture {
        browser = { params ->
            if (requests.size == 1) {
                auth.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}"""))
                callback(params, "state=" + params["state"] + "&client_id=" + clientId + "&code=expired")
            } else approve(params)
        }
        val session = login.signIn()
        assertTrue(session.account.planEnabled)
        assertEquals(2, requests.size)
        assertEquals(clientId, requests.last()["client_id"])
        assertNotEquals(requests.first()["state"], requests.last()["state"])
        assertNotEquals(requests.first()["code_challenge"], requests.last()["code_challenge"])
        assertEquals("expired", exchange()["code"])
        assertEquals("new+code", exchange()["code"])
    }

    @Test fun cancelledAndTimedOutAttemptsCloseTheListener() = fixture {
        browser = {}
        newLogin(timeoutMillis = 250).use { short ->
            assertEquals("login_timeout", assertFailsWith<ChatGPTAuthException> { short.signIn() }.code)
        }
        coroutineScope {
            val ready = CompletableDeferred<Unit>()
            browser = { ready.complete(Unit) }
            val pending = launch { login.signIn() }
            ready.await()
            pending.cancelAndJoin()
        }
        requests.forEach { params ->
            val uri = URI(params.getValue("redirect_uri"))
            assertFailsWith<java.io.IOException> { uri.toURL().openStream().close() }
        }
        assertEquals(0, auth.requestCount)
    }

    @Test fun closingTheLoginReleasesThePendingCallback() = fixture {
        val opened = CompletableDeferred<Unit>()
        browser = { opened.complete(Unit) }
        coroutineScope {
            val pending = async { assertFailsWith<ChatGPTAuthException> { login.signIn() } }
            opened.await()
            login.close()
            assertEquals("login_closed", pending.await().code)
        }
        val uri = URI(requests.single().getValue("redirect_uri"))
        assertFailsWith<java.io.IOException> { uri.toURL().openStream().close() }
        assertEquals(0, auth.requestCount)
    }

    @Test fun storageRejectsUnsafeDirectoriesSymlinksAndLeakyParseErrors() = fixture {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        assertFailsWith<IllegalArgumentException> { login.accounts() }
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        login.accounts()
        val file = directory.resolve("chatgpt.json")
        Files.writeString(file, "broken record with secret")
        val error = assertFailsWith<ChatGPTAuthException> { login.accounts() }
        assertFalse(error.stackTraceToString().contains("secret"))
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
        assertFailsWith<IllegalArgumentException> { login.accounts() }
        val target = Files.move(file, directory.resolve("old.json"))
        Files.createSymbolicLink(file, target)
        assertFailsWith<IllegalArgumentException> { login.accounts() }
    }
}
