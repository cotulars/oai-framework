package dev.oai.client.chatgpt

import dev.oai.client.ApiException
import dev.oai.client.ResponsesEvent
import dev.oai.client.models.CreateResponse
import dev.oai.client.models.InputParam
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import kotlin.test.*

class ChatGPTSessionTest {
    private fun events(vararg payloads: String) = MockResponse().setHeader("x-request-id", "r-stream")
        .setHeader("Content-Type", "text/event-stream")
        .setBody(payloads.joinToString("") { "data: " + it + "\n\n" } + "data: [DONE]\n\n")

    private val delta = """{"type":"response.output_text.delta","delta":"hello"}"""
    private val done = """{"type":"response.completed","response":{"status":"completed","output_text":"hello"}}"""

    @Test fun discoveryAndStreamingUseOnlyPlanCredentials() = fixture {
        val session = login.signIn()
        api.enqueue(MockResponse().setBody(ChatGPTFixture.MODELS))
        val models = session.models()
        assertEquals(listOf("b", "a"), models.map { it.slug })
        assertEquals("Test B", models.first().displayName)
        val catalog = api.takeRequest()
        assertEquals("/v1/models", catalog.path)
        assertEquals("Bearer oauth-access", catalog.getHeader("Authorization"))
        api.enqueue(events(delta, done))
        val response = session.respond(CreateResponse(
            input = InputParam("hi"), model = models.first().slug, stream = false, store = true,
        ))
        assertEquals("hello", response.outputText)
        val request = api.takeRequest()
        assertEquals("/v1/responses", request.path)
        assertEquals("POST", request.method)
        assertEquals("text/event-stream", request.getHeader("Accept"))
        assertEquals("Bearer oauth-access", request.getHeader("Authorization"))
        assertNull(request.getHeader("OpenAI-Organization"))
        assertNull(request.getHeader("OpenAI-Project"))
        val json = Json.parseToJsonElement(request.body.readUtf8())
        assertEquals(Json.parseToJsonElement(
            """{"model":"b","input":[{"role":"user","content":"hi"}],"store":false,"stream":true}"""), json)
        api.enqueue(events(delta, done))
        val streamed = session.stream("a", "hi").toList()
        assertEquals("hello", assertIs<ResponsesEvent.TextDelta>(streamed.first()).delta)
        assertIs<ResponsesEvent.Completed>(streamed.last())
    }

    @Test fun identityOnlyNeverFallsBackToAProjectKey() = fixture {
        grant = "openid profile email"
        val session = login.signIn()
        assertTrue(session.account.signedIn)
        assertFalse(session.account.planEnabled)
        assertEquals("plan_permission_required", assertFailsWith<ChatGPTAuthException> { session.models() }.code)
        assertFailsWith<ChatGPTAuthException> { session.respond("model", "input") }
        grant = ChatGPTFixture.GRANTED
        browser = { params ->
            token(jwt(params["nonce"]), scopes = null)
            callback(params, "code=accepted&state=" + params["state"] + "&scope=chatgpt.tokens.use.direct")
        }
        val restricted = login.signIn(session.account, requestConsent = true)
        assertFalse(restricted.account.planEnabled)
        assertEquals(0, api.requestCount)
    }

    @Test fun unsupportedPlanOptionsFailBeforeNetworking() = fixture {
        val session = login.signIn()
        for (fields in listOf(
            """"previous_response_id":"r"""", """"max_output_tokens":64""", """"temperature":0""",
            """"tools":[{"type":"function","name":"test"}]""", """"tools":[{"type":"file_search"}]""",
            """"input":[{"type":"message","role":"system","content":"hi"}]""",
            """"input":[{"role":"user","content":[{"type":"input_audio"}]}]""",
            """"input":[{"type":"additional_tools","tools":[{"type":"mcp"}]}]""",
        )) {
            val options = Json.parseToJsonElement("{" + fields + "}").jsonObject
            val request = buildJsonObject {
                put("model", "m")
                put("input", "hello")
                options.forEach { (k, v) -> put(k, v) }
            }
            assertFailsWith<IllegalArgumentException> { session.respond(request) }
        }
        assertEquals(0, api.requestCount)
    }

    @Test fun interruptedStreamsAndUsageLimitsNeverCountAsCompleted() = fixture {
        val session = login.signIn()
        for (type in listOf("response.failed", "response.incomplete", "response.cancelled", "error")) {
            val error = """{"code":"subscription_sharing_usage_limit_exceeded","param":"model"}"""
            val event = if (type == "error") """{"type":"error","error":$error}""" else
                """{"type":"$type","response":{"error":$error}}"""
            api.enqueue(events(delta, event))
            val failure = assertFailsWith<ChatGPTStreamException> { session.respond("m", "hi") }
            assertEquals(type, failure.type)
            assertEquals("r-stream", failure.requestId)
            assertEquals("subscription_sharing_usage_limit_exceeded", failure.code)
            assertEquals("model", failure.param)
        }
        api.enqueue(events(delta))
        assertEquals("stream_interrupted", assertFailsWith<ChatGPTStreamException> {
            session.respond("m", "hi")
        }.type)
        api.enqueue(MockResponse().setResponseCode(503).setHeader("x-request-id", "r")
            .setBody("""{"detail":"not currently available"}"""))
        val error = assertFailsWith<ApiException.ServerError> { session.respond("m", "hi") }
        assertEquals("not currently available", error.detail)
        assertEquals("r", error.requestId)
        assertEquals(6, api.requestCount)
        assertTrue(login.accounts().single().signedIn)
    }

    @Test fun refreshIsSerializedAcrossClientsAndRotationSurvivesRestart() = fixture {
        val account = login.signIn().account
        exchange()
        keys()
        token(access = "next", refresh = "rotate-2", scopes = null)
        repeat(4) { api.enqueue(MockResponse().setBody(ChatGPTFixture.MODELS)) }
        newLogin(seconds = 3550).use { one ->
            newLogin(seconds = 3550).use { two ->
                coroutineScope {
                    listOf(one, two, one, two).map { async { it.resume(account).models() } }.awaitAll()
                }
            }
        }
        val grant = exchange()
        assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to "rotate-1",
            "client_id" to clientId, "resource" to RESOURCE), grant)
        assertEquals(3, auth.requestCount)
        repeat(4) { assertEquals("Bearer next", api.takeRequest().getHeader("Authorization")) }
        token(idToken = jwt(null), access = "last", refresh = "rotate-3")
        api.enqueue(MockResponse().setBody(ChatGPTFixture.MODELS))
        newLogin(seconds = 7100).use { it.resume(account).models() }
        assertEquals("rotate-2", exchange()["refresh_token"])
        keys()
        assertEquals("Bearer last", api.takeRequest().getHeader("Authorization"))
    }

    @Test fun malformedEventsKeepTheRequestIdAndNeverReportSuccess() = fixture {
        val session = login.signIn()
        for (payload in listOf("{broken", "[]", "{}", """{"type":"response.completed"}""",
            """{"type":"response.output_text.delta","delta":42}""")) {
            api.enqueue(events(payload, done))
            val error = assertFailsWith<ChatGPTStreamException> { session.respond("m", "hi") }
            assertEquals("invalid_event", error.type)
            assertEquals("r-stream", error.requestId)
        }
        api.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody("event: response.completed\ndata: {\"response\":{\"output_text\":\"ok\"}}\n\n"))
        assertEquals("ok", session.respond("m", "hi").outputText)
    }

    @Test fun transientRevocationFailureRetriesOnlyWhileSigningOut() = fixture {
        val session = login.signIn()
        exchange()
        keys()
        repeat(2) { attempt ->
            auth.enqueue(MockResponse().setBody(
                """{"issuer":"$ISSUER","revocation_endpoint":"$ISSUER/api/accounts/oauth/revoke"}"""))
            auth.enqueue(MockResponse().setResponseCode(if (attempt == 0) 503 else 200))
        }
        assertEquals(ChatGPTSignOut.REVOKED, session.signOut())
        repeat(2) {
            assertEquals("/.well-known/openid-configuration", auth.takeRequest().path)
            assertEquals("rotate-1", decodeForm(auth.takeRequest().body.readUtf8())["token"])
        }
        assertFalse(login.accounts().single().signedIn)
    }

    @Test fun refreshRespectsEarliestTimeAndRevokedScopes() = fixture {
        browser = { params ->
            token(jwt(params["nonce"]), expires = 100, earliest = now.epochSecond + 95)
            callback(params, "code=test&client_id=" + clientId + "&state=" + params["state"])
        }
        val account = login.signIn().account
        api.enqueue(MockResponse().setBody(ChatGPTFixture.MODELS))
        newLogin(seconds = 70).use { it.resume(account).models() }
        assertEquals(2, auth.requestCount)
        token(access = "restricted", scopes = "openid profile email")
        newLogin(seconds = 98).use {
            assertEquals("plan_permission_required", assertFailsWith<ChatGPTAuthException> {
                it.resume(account).models()
            }.code)
        }
        assertFalse(login.accounts().single().planEnabled)
        assertEquals(1, api.requestCount)
    }

    @Test fun nonRenewableTokenExpiresWithoutSilentBrowserOrNetworkAccess() = fixture {
        browser = { params ->
            token(jwt(params["nonce"]), refresh = null, expires = 60)
            callback(params, "code=test&client_id=" + clientId + "&state=" + params["state"])
        }
        val account = login.signIn().account
        assertTrue(account.signedIn)
        newLogin(seconds = 60).use { later ->
            val expired = later.accounts().single()
            assertFalse(expired.signedIn)
            assertFalse(expired.planEnabled)
            assertEquals("sign_in_required", assertFailsWith<ChatGPTAuthException> { later.resume(account) }.code)
        }
        assertEquals(1, requests.size)
        assertEquals(2, auth.requestCount)
        assertEquals(0, api.requestCount)
    }

    @Test fun aChangedRefreshIdentityIsNeverUsedForInference() = fixture {
        val account = login.signIn().account
        token(idToken = jwt(null) { subject("different") }, access = "unauthorized")
        newLogin(seconds = 3600).use { later ->
            val session = later.resume(account)
            assertEquals("account_mismatch", assertFailsWith<ChatGPTAuthException> { session.models() }.code)
            val saved = later.accounts().single()
            assertEquals(account.subject, saved.subject)
            assertFalse(saved.signedIn)
        }
        assertEquals(0, api.requestCount)
    }

    @Test fun temporaryRefreshFailurePreservesSessionButInvalidGrantClearsTokens() = fixture {
        val account = login.signIn().account
        newLogin(seconds = 4000).use { resume ->
            val session = resume.resume(account)
            for ((status, code) in listOf(503 to "temporarily_unavailable", 503 to "invalid_grant", 400 to "invalid_grant")) {
                auth.enqueue(MockResponse().setResponseCode(status).setBody("""{"error":"$code"}"""))
                val error = assertFailsWith<ChatGPTAuthException> { session.models() }
                assertEquals(code, error.code)
                assertEquals(status, error.status)
                assertEquals(status == 503, login.accounts().single().signedIn)
            }
            assertFailsWith<ChatGPTAuthException> { resume.resume(account) }
        }
        assertEquals(0, api.requestCount)
        assertTrue(login.signIn(account).account.signedIn)
        assertEquals(clientId, requests.last()["client_id"])
        assertNull(requests.last()["id_token_hint"])
    }

    @Test fun signOutRevokesAndInvalidatesSavedAndOpenSessions() = fixture {
        val session = login.signIn()
        exchange()
        keys()
        auth.enqueue(MockResponse().setBody(
            """{"issuer":"$ISSUER","revocation_endpoint":"$ISSUER/api/accounts/oauth/revoke"}"""))
        auth.enqueue(MockResponse().setResponseCode(200))
        assertEquals(ChatGPTSignOut.REVOKED, session.signOut())
        assertEquals("/.well-known/openid-configuration", auth.takeRequest().path)
        val revoke = auth.takeRequest()
        assertEquals("/api/accounts/oauth/revoke", revoke.path)
        assertEquals(mapOf("client_id" to clientId, "token" to "rotate-1", "token_type_hint" to "refresh_token"),
            decodeForm(revoke.body.readUtf8()))
        assertFalse(login.accounts().single().signedIn)
        assertFailsWith<ChatGPTAuthException> { session.models() }
        assertFailsWith<ChatGPTAuthException> { login.resume(session.account) }
        val renewed = login.signIn(session.account)
        assertEquals(session.account.subject, renewed.account.subject)
        assertNull(requests.last()["id_token_hint"])
        assertFailsWith<ChatGPTAuthException> { session.signOut() }
        assertTrue(login.accounts().single().signedIn)
    }

    @Test fun failedRevocationStillClearsLocalTokensAndNeverFollowsRedirects() = fixture {
        val session = login.signIn()
        auth.enqueue(MockResponse().setBody(
            """{"issuer":"$ISSUER","revocation_endpoint":"$ISSUER/api/accounts/oauth/revoke"}"""))
        auth.enqueue(MockResponse().setResponseCode(307).setHeader("Location", api.url("/other").toString()))
        assertEquals(ChatGPTSignOut.LOCAL_ONLY, session.signOut())
        assertEquals(0, api.requestCount)
        assertFalse(login.accounts().single().signedIn)
    }
}
