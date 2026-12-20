package dev.oai.client.chatgpt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * Use a dedicated record for each application installation. The record contains credentials.
 * Implementations must serialize transactions across processes and replace the record atomically.
 * A committed save must survive an exception from [transaction], including an invalid refresh grant.
 */
interface ChatGPTStorage {
    suspend fun <T> transaction(block: suspend (Record) -> T): T

    interface Record {
        suspend fun load(): ByteArray?
        suspend fun save(bytes: ByteArray)
    }
}

/** A private directory and a separate lock file keep the lock valid across atomic replacements. */
internal class FileStorage(private val directory: Path) : ChatGPTStorage, ChatGPTStorage.Record {
    private val record = directory.resolve("chatgpt.json")
    private val lock = directory.resolve("chatgpt.lock")
    private val ownerOnly = PosixFilePermissions.fromString("rw-------")
    private val privateDirectory = PosixFilePermissions.fromString("rwx------")
    private val fileMode = PosixFilePermissions.asFileAttribute(ownerOnly)

    override suspend fun <T> transaction(block: suspend (ChatGPTStorage.Record) -> T): T =
        withContext(Dispatchers.IO) {
            require("posix" in directory.fileSystem.supportedFileAttributeViews()) {
                "Provide a protected ChatGPTStorage on non-POSIX systems"
            }
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(privateDirectory))
            val info = Files.readAttributes(directory, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
            require(info.isDirectory && info.permissions() == privateDirectory &&
                info.owner().name == System.getProperty("user.name")) {
                "ChatGPT requires a dedicated directory owned by the current user with permissions 0700"
            }
            FileChannel.open(lock, setOf(CREATE, WRITE, NOFOLLOW_LINKS), fileMode).use { channel ->
                acquire(channel).use { block(this@FileStorage) }
            }
        }

    private suspend fun acquire(channel: FileChannel): FileLock {
        while (true) {
            try {
                channel.tryLock()?.let { return it }
            } catch (_: OverlappingFileLockException) {
                // Another coroutine in this JVM owns the file lock.
            }
            delay(25)
        }
    }

    override suspend fun load(): ByteArray? {
        if (Files.notExists(record, NOFOLLOW_LINKS)) return null
        val info = Files.readAttributes(record, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
        require(info.isRegularFile && info.permissions() == ownerOnly &&
            info.owner().name == System.getProperty("user.name")) {
            "ChatGPT credentials must be a private file with permissions 0600"
        }
        return Files.newInputStream(record, NOFOLLOW_LINKS).use { it.readBytes() }
    }

    override suspend fun save(bytes: ByteArray) {
        val temp = Files.createTempFile(directory, ".chatgpt-", ".tmp", fileMode)
        try {
            FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { channel ->
                val data = ByteBuffer.wrap(bytes)
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            Files.move(temp, record, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

@Serializable
internal class Credentials(
    val idToken: String,
    val nonce: String,
    val accessToken: String?,
    val refreshToken: String?,
    val scopes: Set<String>,
    val expiresAt: Long,
    val earliestRefreshAt: Long?,
) {
    val planEnabled: Boolean get() = "chatgpt.tokens.use.direct" in scopes && "resource.invoke" in scopes
}

@Serializable
internal class Registration(
    val clientId: String,
    val subject: String,
    val email: String?,
    val emailVerified: Boolean,
    val name: String?,
    val credentials: Credentials?,
    val sessionId: String,
) {
    fun account(now: Long): ChatGPTAccount {
        val active = credentials != null && (!credentials.planEnabled ||
            credentials.refreshToken != null || credentials.expiresAt > now)
        return ChatGPTAccount(clientId, subject, email, emailVerified, name,
            signedIn = active, planEnabled = active && credentials.planEnabled)
    }

    fun updated(tokens: Credentials?) =
        Registration(clientId, subject, email, emailVerified, name, tokens, sessionId)
}

@Serializable
internal class ChatGPTVault(
    val hostId: String,
    val registrations: List<Registration> = emptyList(),
) {
    fun find(id: String): Registration? = registrations.singleOrNull { it.clientId == id }

    suspend fun save(record: ChatGPTStorage.Record, registration: Registration) {
        val entries = registrations.toMutableList()
        val index = entries.indexOfFirst { it.clientId == registration.clientId }
        if (index < 0) entries.add(registration) else entries[index] = registration
        record.save(Json.encodeToString(ChatGPTVault(hostId, entries)).encodeToByteArray())
    }
}

internal suspend fun ChatGPTStorage.Record.readVault(): ChatGPTVault {
    val bytes = load()
    if (bytes == null) {
        val vault = ChatGPTVault("urn:uuid:" + UUID.randomUUID())
        save(Json.encodeToString(vault).encodeToByteArray())
        return vault
    }
    return try {
        Json.decodeFromString<ChatGPTVault>(bytes.decodeToString())
    } catch (_: IllegalArgumentException) {
        // Serialization exceptions can include snippets from the credential record.
        throw ChatGPTAuthException("invalid_storage")
    }
}
