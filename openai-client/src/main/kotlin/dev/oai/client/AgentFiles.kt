package dev.oai.client

import dev.oai.client.models.CreateFileRequest
import dev.oai.client.models.EnvironmentFileResource
import dev.oai.client.models.HostedEnvironmentFileParam
import dev.oai.client.models.HostedEnvironmentFileParamFileId
import dev.oai.client.models.SessionArtifactResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes

/** Files API uploads remain caller-owned even if staging or later uploads fail. */
data class PreparedAgentFiles(val files: List<HostedEnvironmentFileParam>, val uploadedFileIds: List<String>)
data class StagedAgentFile(val uploadedFileId: String, val file: EnvironmentFileResource)

class AgentFilePreparationException(val prepared: PreparedAgentFiles, cause: Throwable? = null) :
    OpenAIException("Could not prepare all agent files. Successful uploads remain caller-owned.", cause)

class AgentFileStagingException(val uploadedFileId: String, cause: Throwable? = null) :
    OpenAIException("Could not stage the agent file. The upload remains caller-owned.", cause)

private fun destination(path: String) {
    require(path.startsWith("/workspace/") && '\u0000' !in path && '\\' !in path) {
        "Expected an absolute POSIX file path under /workspace"
    }
    val parts = path.substringAfter("/workspace/").split('/')
    require(parts.none { it.isEmpty() || it == "." || it == ".." }) { "Invalid path component" }
    require(parts.first() !in setOf(".codex", ".managed-agents") &&
        !parts.first().startsWith(".managed-agents-") && path != "/workspace/outputs") {
        "Reserved environment path"
    }
}

private fun attributes(path: Path): BasicFileAttributes =
    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

private class LocalFile(val source: Path, val expected: BasicFileAttributes = attributes(source)) {
    init {
        require(expected.isRegularFile) { "Selected file must be a regular file" }
    }
    private val canonical = source.toRealPath()

    private fun verify() {
        val current = attributes(source)
        require(current.isRegularFile && expected.fileKey() == current.fileKey() &&
            expected.size() == current.size() && expected.lastModifiedTime() == current.lastModifiedTime() &&
            source.toRealPath() == canonical) { "Selected file changed during preparation" }
    }

    fun snapshot(): FilePart {
        verify()
        require(expected.size() < Int.MAX_VALUE) { "File is too large" }
        val bytes = Files.newInputStream(canonical, NOFOLLOW_LINKS).use { input ->
            input.readNBytes(expected.size().toInt() + 1)
        }
        require(bytes.size.toLong() == expected.size()) { "Selected file changed during preparation" }
        verify()
        return FilePart("file", source.fileName.toString(), bytes)
    }
}

private fun fileRef(id: String, path: String) =
    HostedEnvironmentFileParam(HostedEnvironmentFileParamFileId(fileId = id, path = path))

private suspend fun OpenAIClient.uploadUserData(file: FilePart, query: JsonObject?, options: RequestOptions): String {
    require(file.name == "file") { "Expected a multipart field named file" }
    return checkNotNull(files.create(CreateFileRequest(purpose = "user_data"), listOf(file), query, options).id)
}

private suspend fun BetaAgentsEnvironmentsFilesResource.prepareSelected(
    files: Map<String, LocalFile>, query: JsonObject?, options: RequestOptions,
): PreparedAgentFiles {
    require(files.size < 2 || (client.headers.keys + options.headers.keys).none { it.equals("Idempotency-Key", true) }) {
        "Cannot share an idempotency key across uploads"
    }
    for (path in files.keys) {
        destination(path)
        var parent = path.substringBeforeLast('/')
        while (parent.isNotEmpty()) {
            require(parent !in files) { "Conflicting file destinations" }
            parent = parent.substringBeforeLast('/')
        }
    }
    val refs = mutableListOf<HostedEnvironmentFileParam>()
    val ids = mutableListOf<String>()
    val prepared = PreparedAgentFiles(refs, ids)
    try {
        for ((path, local) in files) {
            val content = withContext(Dispatchers.IO) { local.snapshot() }
            val id = client.uploadUserData(content, query, options)
            ids += id
            refs += fileRef(id, path)
        }
    } catch (cancel: CancellationException) {
        cancel.addSuppressed(AgentFilePreparationException(prepared))
        throw cancel
    } catch (failure: Exception) {
        throw AgentFilePreparationException(prepared, failure)
    }
    return prepared
}

/** Map absolute destinations under /workspace to local files. Validate all paths before uploading. */
suspend fun BetaAgentsEnvironmentsFilesResource.prepare(
    files: Map<String, Path>, query: JsonObject? = null, options: RequestOptions = RequestOptions(),
): PreparedAgentFiles {
    val selection = withContext(Dispatchers.IO) { files.mapValues { LocalFile(it.value) } }
    return prepareSelected(selection, query, options)
}

// Match glob segments independently so **/ also matches zero directories.
private fun selectDirectory(root: Path, target: String, include: List<String>): Map<String, LocalFile> {
    destination("$target/a")
    require(include.isNotEmpty()) { "Provide explicit include patterns" }
    val rootStat = attributes(root)
    require(rootStat.isDirectory) { "Expected a regular directory" }
    val directory = root.toRealPath()
    require(rootStat.fileKey() == attributes(directory).fileKey()) { "Directory changed during selection" }
    val selected = linkedMapOf<String, LocalFile>()
    for (pattern in include) {
        val segments = pattern.split('/')
        require(segments.none { it == ".." || it.isEmpty() } && '\\' !in pattern) {
            "Include patterns must be relative to the selected directory"
        }
        val matchers = segments.filter { it != "." }.map {
            if (it == "**") null else directory.fileSystem.getPathMatcher("glob:$it")
        }
        val matches = sortedMapOf<Path, LocalFile>()
        val visited = mutableSetOf<Pair<Path, Int>>()
        fun visit(path: Path, index: Int) {
            if (!visited.add(path to index)) return
            val stat = attributes(path)
            require(!stat.isSymbolicLink && path.toRealPath() == path) { "Symlinks are not allowed in selections" }
            if (index == matchers.size) {
                if (!stat.isDirectory) matches[path] = LocalFile(path, stat)
                return
            }
            val matcher = matchers[index]
            if (matcher == null) visit(path, index + 1)
            if (!stat.isDirectory) return
            val children = Files.newDirectoryStream(path).use { it.toList() }
            for (child in children) {
                if (matcher == null) {
                    if (index == matchers.lastIndex || Files.isDirectory(child, NOFOLLOW_LINKS)) visit(child, index)
                } else if (matcher.matches(child.fileName)) visit(child, index + 1)
            }
        }
        visit(directory, 0)
        for ((path, source) in matches) {
            val relative = directory.relativize(path).joinToString("/")
            selected["$target/$relative"] = source
        }
    }
    require(selected.isNotEmpty()) { "No files matched the include patterns" }
    return selected
}

suspend fun BetaAgentsEnvironmentsFilesResource.prepareDirectory(
    root: Path, destination: String, include: List<String>,
    query: JsonObject? = null, options: RequestOptions = RequestOptions(),
): PreparedAgentFiles {
    val selection = withContext(Dispatchers.IO) { selectDirectory(root, destination, include) }
    return prepareSelected(selection, query, options)
}

suspend fun BetaAgentsEnvironmentsFilesResource.upload(
    environmentId: String, file: Path, path: String,
    query: JsonObject? = null, options: RequestOptions = RequestOptions(),
): StagedAgentFile {
    require(environmentId.isNotBlank())
    destination(path)
    val part = withContext(Dispatchers.IO) { LocalFile(file).snapshot() }
    return upload(environmentId, part, path, query, options)
}

suspend fun BetaAgentsEnvironmentsFilesResource.upload(
    environmentId: String, file: FilePart, path: String,
    query: JsonObject? = null, options: RequestOptions = RequestOptions(),
): StagedAgentFile {
    require(environmentId.isNotBlank())
    destination(path)
    val id = client.uploadUserData(file, query, options)
    try {
        return StagedAgentFile(id, create(environmentId, fileRef(id, path), query, options))
    } catch (cancel: CancellationException) {
        cancel.addSuppressed(AgentFileStagingException(id))
        throw cancel
    } catch (failure: Exception) {
        throw AgentFileStagingException(id, failure)
    }
}

/** Lookup by exact session, turn, and remote path. Local download paths are always explicit. */
class AgentResultArtifacts internal constructor(
    private val resource: BetaAgentsSessionsArtifactsResource,
    private val sessionId: String,
    private val turnId: String,
) {
    private suspend fun find(path: String, query: JsonObject?, options: RequestOptions): SessionArtifactResource {
        var selected: SessionArtifactResource? = null
        resource.listPages(sessionId, query, options).collect { page ->
            for (item in page.data.orEmpty()) {
                if (item.sessionId == sessionId && item.turnId == turnId && item.path == path) {
                    require(selected == null) { "More than one artifact matches this turn and path" }
                    selected = item
                }
            }
        }
        return requireNotNull(selected) { "No artifact matches this turn and path" }
    }

    suspend fun content(
        path: String, query: JsonObject? = null, options: RequestOptions = RequestOptions(),
    ): ApiResponse {
        val item = find(path, query, options)
        return resource.content(sessionId, checkNotNull(item.id), query, options)
    }

    suspend fun download(
        path: String, to: Path, query: JsonObject? = null, options: RequestOptions = RequestOptions(),
    ): SessionArtifactResource {
        val item = find(path, query, options)
        withContext(Dispatchers.IO) {
            val temp = Files.createTempFile(to.toAbsolutePath().parent, ".oai-", ".part")
            try {
                Files.newOutputStream(temp).use { out ->
                    resource.contentBytes(sessionId, checkNotNull(item.id), query, options)
                        .collect { out.write(it) }
                }
                Files.move(temp, to, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
        return item
    }
}

fun BetaAgentsSessionsArtifactsResource.forResult(sessionId: String, turnId: String): AgentResultArtifacts =
    AgentResultArtifacts(this, sessionId, turnId)

