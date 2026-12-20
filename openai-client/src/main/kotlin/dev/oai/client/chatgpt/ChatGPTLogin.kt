package dev.oai.client.chatgpt

import dev.oai.client.OpenAIClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/** A verified registration. Different workspaces can have the same subject and email. */
class ChatGPTAccount internal constructor(
    val clientId: String,
    val subject: String,
    val email: String?,
    val emailVerified: Boolean,
    val name: String?,
    val signedIn: Boolean,
    val planEnabled: Boolean,
) {
    val issuer: String get() = ISSUER
}

/** Only [REVOKED] confirms that OpenAI ended the renewable session. */
enum class ChatGPTSignOut { REVOKED, LOCAL_ONLY, NO_REFRESH_TOKEN }

/**
 * Sign in with ChatGPT for locally running open-source applications.
 * Use one storage location per app installation. Closing the client keeps saved sessions.
 */
class ChatGPTLogin internal constructor(
    private val appName: String,
    private val storage: ChatGPTStorage,
    private val timeoutMillis: Long,
    private val openBrowser: (URI) -> Unit,
    private val clock: Clock,
    authOrigin: String,
    private val apiOrigin: String,
) : AutoCloseable {
    constructor(
        appName: String, directory: Path, timeoutMillis: Long = 600_000, openBrowser: (URI) -> Unit = ::browse,
    ) : this(appName, FileStorage(directory), timeoutMillis, openBrowser)

    constructor(
        appName: String, storage: ChatGPTStorage, timeoutMillis: Long = 600_000, openBrowser: (URI) -> Unit = ::browse,
    ) : this(appName, storage, timeoutMillis, openBrowser, Clock.systemUTC(), ISSUER, RESOURCE)

    init {
        require(appName.isNotBlank() && appName.none(Char::isISOControl))
        require(timeoutMillis > 0)
        require(authOrigin == ISSUER && apiOrigin == RESOURCE ||
            authOrigin.isLoopbackServer() && apiOrigin.removeSuffix("/v1").isLoopbackServer())
    }

    private val closed = CompletableDeferred<Unit>()
    private val auth = ChatGPTAuth(clock, authOrigin)
    // Separate clients let sign-out disconnect just this registration's WebSockets.
    private val clients = ConcurrentHashMap<String, OpenAIClient>()

    private suspend fun <T> transaction(block: suspend (ChatGPTVault, ChatGPTStorage.Record) -> T): T {
        check(!closed.isCompleted) { "ChatGPTLogin is closed" }
        return storage.transaction { record ->
            check(!closed.isCompleted) { "ChatGPTLogin is closed" }
            block(record.readVault(), record)
        }
    }

    /** Includes signed-out registrations so that returning users can reuse their issued client ID. */
    suspend fun accounts(): List<ChatGPTAccount> = transaction { vault, _ ->
        val now = clock.instant().epochSecond
        vault.registrations.map { it.account(now) }
    }

    /** Open the system browser. Supply [account] to reauthorize it, or omit it to add an account.
     * Use [requestConsent] only when the user explicitly asks to enable plan usage again.
     */
    suspend fun signIn(account: ChatGPTAccount? = null, requestConsent: Boolean = false): ChatGPTSession {
        val (host, previous) = transaction { vault, _ ->
            vault.hostId to account?.let { vault.requireAccount(it) }
        }
        suspend fun authorize(clientId: String?) = BrowserAuthorization(
            appName, host, clientId, previous?.credentials?.idToken, requestConsent,
        ).authorize(timeoutMillis, openBrowser, closed)

        val attempt = authorize(previous?.clientId)
        val verified = try {
            auth.exchange(attempt)
        } catch (error: ChatGPTAuthException) {
            // A code is single use. Keep the issued registration when obtaining a new code.
            if (error.code != "invalid_grant" || !error.invalidatesSession()) throw error
            auth.exchange(authorize(attempt.clientId))
        }
        return transaction { vault, record ->
            val current = vault.find(verified.clientId)
            if (vault.hostId != host || previous?.sessionId != current?.sessionId ||
                previous?.credentials != null && current?.credentials == null ||
                current != null && current.subject != verified.subject) {
                throw ChatGPTAuthException("account_mismatch")
            }
            vault.save(record, verified)
            current?.let { disconnect(it.sessionId) }
            session(verified)
        }
    }

    /** Restore an explicit account without launching a browser or making an inference request. */
    suspend fun resume(account: ChatGPTAccount): ChatGPTSession = transaction { vault, record ->
        val current = vault.requireAccount(account)
        if (!current.account(clock.instant().epochSecond).signedIn) {
            disconnect(current.sessionId)
            if (current.credentials != null) vault.save(record, current.updated(null))
            throw ChatGPTAuthException("sign_in_required")
        }
        session(current)
    }

    private fun session(registration: Registration): ChatGPTSession {
        val id = registration.sessionId
        val api = clients.computeIfAbsent(id) {
            // Ignore API-key, base URL, project and organization environment defaults.
            OpenAIClient(apiKey = "", baseUrl = apiOrigin, organization = null, project = null,
                adminApiKey = null, maxRetries = 0)
        }
        if (closed.isCompleted) {
            disconnect(id)
            throw ChatGPTAuthException("login_closed")
        }
        val account = registration.account(clock.instant().epochSecond)
        return ChatGPTSession(account, api,
            accessToken = { accessToken(registration.clientId, id) },
            logout = { signOut(account, id) })
    }

    private fun disconnect(id: String) { clients.remove(id)?.close() }

    private suspend fun accessToken(clientId: String, sessionId: String): String = transaction { vault, record ->
        val registration = vault.find(clientId)?.takeIf { it.sessionId == sessionId }
            ?: throw ChatGPTAuthException("sign_in_required")
        var tokens = registration.credentials ?: throw ChatGPTAuthException("sign_in_required")
        if (!tokens.planEnabled) throw ChatGPTAuthException("plan_permission_required")
        val now = clock.instant().epochSecond
        if (now >= tokens.expiresAt - 60 && now >= (tokens.earliestRefreshAt ?: 0) && tokens.refreshToken != null) {
            // A successful refresh can invalidate the previous refresh token. Commit its replacement
            // under the same process lock even if the caller cancels during the HTTP request.
            tokens = withContext(NonCancellable) {
                val replacement = try {
                    auth.refresh(registration, tokens)
                } catch (error: ChatGPTAuthException) {
                    if (error.invalidatesSession()) {
                        disconnect(sessionId)
                        vault.save(record, registration.updated(null))
                    }
                    throw error
                }
                vault.save(record, registration.updated(replacement))
                replacement
            }
        }
        if (!tokens.planEnabled) {
            disconnect(sessionId)
            throw ChatGPTAuthException("plan_permission_required")
        }
        if (tokens.expiresAt <= clock.instant().epochSecond) {
            disconnect(sessionId)
            if (tokens.refreshToken == null) vault.save(record, registration.updated(null))
            throw ChatGPTAuthException("sign_in_required")
        }
        tokens.accessToken ?: throw ChatGPTAuthException("sign_in_required")
    }

    /** Forget this account's tokens, retaining its client ID, identity and host for the next sign-in. */
    suspend fun signOut(account: ChatGPTAccount): ChatGPTSignOut = signOut(account, null)

    private suspend fun signOut(account: ChatGPTAccount, sessionId: String?): ChatGPTSignOut =
        transaction { vault, record ->
            val registration = vault.requireAccount(account)
            if (sessionId != null && registration.sessionId != sessionId) {
                throw ChatGPTAuthException("sign_in_required")
            }
            disconnect(registration.sessionId)
            val token = registration.credentials?.refreshToken
            try {
                when {
                    token == null -> ChatGPTSignOut.NO_REFRESH_TOKEN
                    auth.revoke(registration.clientId, token) -> ChatGPTSignOut.REVOKED
                    else -> ChatGPTSignOut.LOCAL_ONLY
                }
            } finally {
                withContext(NonCancellable) { vault.save(record, registration.updated(null)) }
            }
        }

    override fun close() {
        if (closed.complete(Unit)) {
            auth.close()
            clients.keys.forEach(::disconnect)
        }
    }
}

private fun ChatGPTVault.requireAccount(account: ChatGPTAccount): Registration =
    find(account.clientId)?.takeIf { it.subject == account.subject }
        ?: throw ChatGPTAuthException("unknown_account")
