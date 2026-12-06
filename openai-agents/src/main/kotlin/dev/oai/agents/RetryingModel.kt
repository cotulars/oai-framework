package dev.oai.agents

import dev.oai.client.ApiException
import dev.oai.client.ConnectionException
import dev.oai.client.RequestTimeoutException
import dev.oai.client.retryDelay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

class ModelTimeout(val timeoutMillis: Long) : RuntimeException("Model did not complete within $timeoutMillis ms")

/** attempt is the number of attempts already made. Return null to stop or a delay in milliseconds. */
fun interface ModelRetryPolicy {
    suspend fun delayMillis(attempt: Int, request: JsonObject, failure: Exception): Long?

    companion object {
        val transient = ModelRetryPolicy { attempt, _, error ->
            when (error) {
                is ApiException -> error.response.retryDelay(attempt - 1)
                is RequestTimeoutException, is ConnectionException, is ModelTimeout ->
                    500L shl (attempt - 1).coerceIn(0, 4)
                else -> null
            }
        }
    }
}

/**
 * Opt-in model retry and per-attempt timeout. Set client.maxRetries to zero to avoid stacked
 * retries. Only retry if a duplicate remote generation (including hosted tools) is acceptable.
 */
class RetryingModel(
    private val model: Model,
    private val maxAttempts: Int,
    private val timeoutMillis: Long? = null,
    private val policy: ModelRetryPolicy = ModelRetryPolicy.transient
) : Model {
    internal val underlyingModel: Model get() = model
    init {
        require(maxAttempts > 0)
        require(timeoutMillis == null || timeoutMillis > 0)
        require(maxAttempts == 1 || model !is ResponsesWebSocketModel) {
            "WebSocket requests cannot be replayed safely"
        }
    }

    override suspend fun generate(request: JsonObject, emit: (suspend (JsonObject) -> Unit)?): JsonObject {
        var started = false
        val stream: (suspend (JsonObject) -> Unit)? = if (emit == null) null else { event ->
            started = true
            emit(event)
        }
        var attempt = 1
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                if (timeoutMillis == null) return model.generate(request, stream)
                return withTimeoutOrNull(timeoutMillis) { model.generate(request, stream) }
                    ?: throw ModelTimeout(timeoutMillis)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (started || attempt == maxAttempts || request.hasProgrammaticTools()) throw error
                val wait = policy.delayMillis(attempt, request, error) ?: throw error
                require(wait >= 0) { "Retry delay cannot be negative" }
                delay(wait)
                attempt++
            }
        }
    }
}
