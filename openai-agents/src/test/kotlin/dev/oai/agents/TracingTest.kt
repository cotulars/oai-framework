package dev.oai.agents

import dev.oai.client.OpenAIClient
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class TracingTest {
    @Test fun processorSnapshotsAndRemoval() = runBlocking {
        data class Observer(val name: String) : TraceProcessor {
            var traces = 0
            override fun onTraceStart(trace: TraceScope) { traces++ }
        }
        val first = Observer("test")
        val second = Observer("test")
        val tracing = Tracing(first, second)
        tracing.addProcessor(first)
        val snapshot = tracing.processors
        tracing.removeProcessor(first)
        tracing.removeProcessor(first)
        assertEquals(3, snapshot.size)
        assertSame(second, tracing.processors.single())
        tracing.trace("demo") {}
        assertEquals(0, first.traces)
        assertEquals(1, second.traces)
    }

    @Test fun harnessConfigPrecedenceAndOptOut() = runBlocking<Unit> {
        val defaults = OpenAIAgentRegistration(" shared ")
        assertEquals("override", defaults.resolve(" override ", "env"))
        assertEquals("shared", defaults.resolve("   ", "env"))
        assertEquals("env", OpenAIAgentRegistration(" ").resolve(null, " env "))
        assertNull(OpenAIAgentRegistration().resolve(null, " "))
        val observer = object : TraceProcessor {}
        val tracing = Tracing(observer, harnessId = defaults.resolve())
        tracing.trace("workflow", metadata = buildJsonObject { put("agent_harness_id", "one-trace") }) {
            assertEquals("one-trace", it.metadata?.str("agent_harness_id"))
        }
        tracing.trace("workflow") { assertEquals("shared", it.metadata?.str("agent_harness_id")) }
        Tracing(observer, harnessId = null).trace("workflow") { assertNull(it.metadata) }
    }

    @Test fun harnessIdRoutesOnlySelectedMetadata() = runBlocking {
        val items = mutableListOf<TraceItem>()
        val tracing = Tracing(BatchTraceProcessor(TraceExporter { items.addAll(it) }), harnessId = "test")
        tracing.trace("workflow", metadata = buildJsonObject { put("extra", 123) }) {
            tracing.span(SpanData.task("demo")) {}
        }
        tracing.flush()
        for (item in items) assertEquals("test", item.toJson().getValue("metadata").jsonObject.str("agent_harness_id"))
        assertNull(items.last().toJson().getValue("metadata").jsonObject["extra"])
    }

    @Test fun periodicFlushAndSensitiveDataOptIn() = runBlocking {
        for (include in listOf(false, true)) {
            val batch = CompletableDeferred<List<TraceItem>>()
            val processor = BatchTraceProcessor(TraceExporter { batch.complete(it) })
            val tracing = Tracing(processor, includeSensitiveData = include)
            tracing.trace("test") {
                tracing.span(SpanData.function("tool")) { it.setSensitive("input", JsonPrimitive("private")) }
            }
            val sender = launch { tracing.flushPeriodically(1) { throw it } }
            val span = withTimeout(5_000) { batch.await().last() as TraceSpan }
            sender.cancelAndJoin()
            assertEquals(if (include) JsonPrimitive("private") else JsonNull, span.data["input"])
        }
    }

    @Test fun concurrentScopesAndErrors() = runBlocking {
        val items = mutableListOf<TraceItem>()
        val tracing = Tracing(BatchTraceProcessor(TraceExporter { items.addAll(it) }), object : TraceProcessor {
            override fun onTraceStart(trace: TraceScope) = error("processor failure")
        })
        coroutineScope {
            repeat(10) {
                launch(Dispatchers.Default) {
                    tracing.trace("job") { trace ->
                        tracing.span(SpanData.custom("parent")) { outer ->
                            tracing.trace("nested") {
                                assertSame(trace, it)
                                assertFailsWith<IllegalArgumentException> {
                                    tracing.span(SpanData.function("fail")) { inner ->
                                        yield()
                                        assertEquals(outer.id, inner.parentId)
                                        assertEquals(trace.id, inner.traceId)
                                        throw IllegalArgumentException("secret")
                                    }
                                }
                            }
                            assertSame(outer, tracing.currentSpan())
                        }
                    }
                }
            }
        }
        assertNull(tracing.currentTrace())
        tracing.flush()
        assertEquals(30, items.map { it.id }.toSet().size)
        assertEquals(10L, tracing.callbackFailures)
        assertEquals(10, items.filterIsInstance<TraceSpan>().count { it.error != null })
        assertFalse(items.toString().contains("secret"))
    }

    @Test fun exporterBatchesAndRetriesOnExplicitFlush() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setResponseCode(204))
            OpenAIClient("mock", server.url("/v1").toString(), maxRetries = 0).use { client ->
                val queue = BatchTraceProcessor(OpenAITraceExporter(client), capacity = 2)
                val tracing = Tracing(queue)
                tracing.trace("test") {
                    repeat(2) { tracing.span(SpanData.custom("step")) {} }
                }
                assertEquals(1L, queue.droppedItems)
                assertEquals(0, server.requestCount)
                assertFailsWith<dev.oai.client.ApiException.ServerError> { tracing.flush() }
                tracing.flush()
                tracing.flush()
                assertEquals(2, server.requestCount)
                val first = server.takeRequest()
                val second = server.takeRequest()
                assertEquals("/v1/traces/ingest", second.path)
                assertEquals("traces=v1", second.getHeader("OpenAI-Beta"))
                val body = second.body.readUtf8()
                assertEquals(first.body.readUtf8(), body)
                assertEquals(2, Json.parseToJsonElement(body).jsonObject.items("data").size)
            }
        }
    }
}
