package dev.oai.client

import dev.oai.client.models.OpenAIFile
import dev.oai.client.models.RunObject
import dev.oai.client.models.Upload
import dev.oai.client.models.VideoResource
import dev.oai.client.models.VectorStoreFileBatchObject
import dev.oai.client.models.VectorStoreFileObject
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Use the server's suggested interval by default. Wrap in withTimeout to bound the entire job. */
data class Polling(val intervalMillis: Long? = null, val request: RequestOptions = RequestOptions()) {
    init { require(intervalMillis == null || intervalMillis > 0) }
}

private fun JsonObject.field(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.id() = field("id")
private fun fileRef(id: String) = buildJsonObject { put("file_id", id) }

private suspend fun OpenAIClient.pollJob(
    path: String, polling: Polling, active: Set<String>, beta: Boolean = false,
): JsonObject {
    val headers = buildMap {
        if (beta) put("OpenAI-Beta", "assistants=v2")
        put("X-Stainless-Poll-Helper", "true")
        polling.intervalMillis?.let { put("X-Stainless-Custom-Poll-Interval", it.toString()) }
        putAll(polling.request.headers)
    }
    while (true) {
        val result = request("GET", path, options = polling.request.copy(headers = headers))
        val job = result.json().jsonObject
        if (job.field("status") !in active) return job
        delay(polling.intervalMillis ?: result.header("openai-poll-after-ms")?.toLongOrNull()?.coerceAtLeast(1) ?: 1000L)
    }
}

suspend fun FilesResource.waitForProcessing(fileId: String, polling: Polling = Polling(), timeoutMillis: Long = 1_800_000) =
    withTimeout(timeoutMillis) {
        OpenAIFile(client.pollJob("/files/${pathSegment(fileId)}", polling, setOf("uploaded", "pending", "processing")))
    }

suspend fun VideosResource.poll(videoId: String, polling: Polling = Polling()) =
    VideoResource(client.pollJob("/videos/${pathSegment(videoId)}", polling, setOf("queued", "in_progress")))

suspend fun VideosResource.createAndPoll(body: JsonObject, files: List<FilePart>? = null, polling: Polling = Polling()) =
    poll(create(body, files, options = polling.request).json.id(), polling)

suspend fun BetaThreadsRunsResource.poll(threadId: String, runId: String, polling: Polling = Polling()) =
    RunObject(client.pollJob("/threads/${pathSegment(threadId)}/runs/${pathSegment(runId)}",
        polling, setOf("queued", "in_progress", "cancelling"), true))

suspend fun BetaThreadsRunsResource.createAndPoll(threadId: String, body: JsonObject, polling: Polling = Polling()) =
    poll(threadId, create(threadId, body, options = polling.request).json.id(), polling)

suspend fun BetaThreadsRunsResource.submitToolOutputsAndPoll(
    threadId: String, runId: String, body: JsonObject, polling: Polling = Polling(),
): RunObject {
    submitToolOutputs(threadId, runId, body, options = polling.request)
    return poll(threadId, runId, polling)
}

suspend fun BetaThreadsResource.createAndRunPoll(body: JsonObject, polling: Polling = Polling()): RunObject {
    val job = createAndRun(body, options = polling.request).json
    return runs.poll(job.field("thread_id"), job.id(), polling)
}

suspend fun VectorStoresFilesResource.poll(vectorStoreId: String, fileId: String, polling: Polling = Polling()) =
    VectorStoreFileObject(client.pollJob("/vector_stores/${pathSegment(vectorStoreId)}/files/${pathSegment(fileId)}",
        polling, setOf("in_progress"), true))

suspend fun VectorStoresFilesResource.createAndPoll(vectorStoreId: String, body: JsonObject, polling: Polling = Polling()) =
    poll(vectorStoreId, create(vectorStoreId, body, options = polling.request).json.id(), polling)

private suspend fun OpenAIClient.uploadAssistantFile(file: FilePart, options: RequestOptions): String {
    require(file.name == "file")
    return files.create(buildJsonObject { put("purpose", "assistants") }, listOf(file), options = options).json.id()
}

suspend fun VectorStoresFilesResource.upload(
    vectorStoreId: String, file: FilePart, body: JsonObject = buildJsonObject {}, options: RequestOptions = RequestOptions(),
) = create(vectorStoreId, JsonObject(body + fileRef(client.uploadAssistantFile(file, options))), options = options)

suspend fun VectorStoresFilesResource.uploadAndPoll(
    vectorStoreId: String, file: FilePart, body: JsonObject = buildJsonObject {}, polling: Polling = Polling(),
) = poll(vectorStoreId, upload(vectorStoreId, file, body, polling.request).json.id(), polling)

suspend fun VectorStoresFileBatchesResource.poll(vectorStoreId: String, batchId: String, polling: Polling = Polling()) =
    VectorStoreFileBatchObject(client.pollJob("/vector_stores/${pathSegment(vectorStoreId)}/file_batches/${pathSegment(batchId)}",
        polling, setOf("in_progress"), true))

suspend fun VectorStoresFileBatchesResource.createAndPoll(vectorStoreId: String, body: JsonObject, polling: Polling = Polling()) =
    poll(vectorStoreId, create(vectorStoreId, body, options = polling.request).json.id(), polling)

suspend fun VectorStoresFileBatchesResource.uploadAndPoll(
    vectorStoreId: String, files: List<FilePart>, body: JsonObject = buildJsonObject {},
    polling: Polling = Polling(), concurrency: Int = 5,
): VectorStoreFileBatchObject {
    require(concurrency > 0 && files.isNotEmpty() && files.all { it.name == "file" })
    val ids = body["file_ids"]?.jsonArray.orEmpty() + files.chunked(concurrency).flatMap { batch ->
        coroutineScope { batch.map { async { JsonPrimitive(client.uploadAssistantFile(it, polling.request)) } }.awaitAll() }
    }
    return createAndPoll(vectorStoreId, JsonObject(body + ("file_ids" to JsonArray(ids))), polling)
}

/** Sends parts in order with bounded memory. On failure the incomplete upload expires server-side. */
suspend fun UploadsResource.uploadFileChunked(
    file: Path, purpose: String, mimeType: String, chunkSize: Int = 64 * 1024 * 1024,
    md5: String? = null, options: RequestOptions = RequestOptions(),
): Upload = withContext(Dispatchers.IO) {
    require(chunkSize in 1..64 * 1024 * 1024)
    val size = Files.size(file)
    Files.newInputStream(file).use { input ->
        val uploadId = create(buildJsonObject {
            put("purpose", purpose)
            put("mime_type", mimeType)
            put("filename", file.fileName.toString())
            put("bytes", size)
        }, options = options).json.id()
        val ids = mutableListOf<JsonElement>()
        var remaining = size
        while (remaining > 0) {
            ensureActive()
            val count = minOf(remaining, chunkSize.toLong()).toInt()
            val bytes = input.readNBytes(count)
            check(bytes.size == count) { "Upload file shrank" }
            val part = FilePart("data", file.fileName.toString(), bytes)
            ids.add(JsonPrimitive(parts.create(uploadId, files = listOf(part), options = options).json.id()))
            remaining -= count
        }
        check(input.read() == -1) { "Upload file grew" }
        complete(uploadId, buildJsonObject {
            put("part_ids", JsonArray(ids))
            md5?.let { put("md5", it) }
        }, options = options)
    }
}
