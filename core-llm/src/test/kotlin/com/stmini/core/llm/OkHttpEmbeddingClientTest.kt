package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private fun runBlocking(block: suspend CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block() } }

class OkHttpEmbeddingClientTest {
    private lateinit var server: MockWebServer
    private lateinit var store: TestSecretStore
    private lateinit var logs: JvmRequestLogRepository

    @BeforeEach fun setUp() {
        server = MockWebServer()
        server.start()
        store = TestSecretStore()
        logs = JvmRequestLogRepository()
    }

    @AfterEach fun tearDown() { server.shutdown() }

    private fun client(kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE, baseUrl: String = server.url(if (kind == ProviderKind.OPENAI_COMPATIBLE) "/v1" else "/").toString(), http: OkHttpClient = OkHttpClient.Builder().build()): OkHttpEmbeddingClient {
        val configured = provider("embedding-provider", baseUrl, kind)
        store.values[configured.secretRef] = SecretMaterial.of("embedding-secret-123")
        return OkHttpEmbeddingClient(
            JvmAiConfigRepository(store, listOf(configured)), store, logs, http,
            privateRequestFilter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false)),
        )
    }

    private val identity get() = EmbeddingModelIdentity("embed-model", 2, 2)
    private fun vectorResult(result: DomainResult<EmbeddingBatch>) = result as? DomainResult.Ok<EmbeddingBatch>

    @Test fun openAiBatchSortsByIndexDeduplicatesV1AndRedactsLog() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"index":1,"embedding":[3,4]},{"index":0,"embedding":[1,2]}]}"""))
        val result = client().embed(listOf("first", "second"), identity)
        assertEquals(listOf(1f, 2f), vectorResult(result)?.value?.vectors?.get(0)?.copyValues()?.toList())
        assertEquals(listOf(3f, 4f), vectorResult(result)?.value?.vectors?.get(1)?.copyValues()?.toList())
        val request = server.takeRequest()
        assertEquals("/v1/embeddings", request.path)
        assertEquals("Bearer embedding-secret-123", request.getHeader("Authorization"))
        val log = logs.recentLogs.value.single()
        assertFalse(log.redactedSummary.contains("embedding-secret-123"))
        assertFalse(log.toString().contains("embedding-secret-123"))
        assertTrue(log.succeeded)
    }

    @Test fun openAiRejectsDuplicateAndOutOfRangeEmbeddingIndices() = runBlocking {
        listOf(
            """{"data":[{"index":0,"embedding":[1,2]},{"index":0,"embedding":[3,4]}]}""",
            """{"data":[{"index":0,"embedding":[1,2]},{"index":2,"embedding":[3,4]}]}""",
        ).forEach { payload ->
            server.enqueue(MockResponse().setBody(payload))
            val result = client().embed(listOf("first", "second"), identity)
            assertEquals(LlmErrorCode.INVALID_RESPONSE_FORMAT, ((result as DomainResult.Err).error as DomainError.LlmFailure).llmCode)
        }
    }

    @Test fun geminiBatchEmbeddingsParseValues() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"embeddings":[{"values":[1,2]},{"values":[3,4]}]}"""))
        val result = client(ProviderKind.GEMINI).embed(listOf("a", "b"), identity)
        assertEquals(listOf(1f, 2f), vectorResult(result)?.value?.vectors?.first()?.copyValues()?.toList())
        val request = server.takeRequest()
        assertEquals("/v1beta/models/embed-model:batchEmbedContents?key=embedding-secret-123", request.path)
    }

    @Test fun anthropicIsExplicitlyUnsupported() = runBlocking {
        val configured = provider("anthropic-provider", server.url("/").toString(), ProviderKind.ANTHROPIC)
        store.values[configured.secretRef] = SecretMaterial.of("key")
        val result = OkHttpEmbeddingClient(JvmAiConfigRepository(store, listOf(configured)), store, logs,
            privateRequestFilter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false))).embed(listOf("a"), identity)
        assertEquals(LlmErrorCode.UNSUPPORTED_WIRE_MODE, ((result as DomainResult.Err).error as DomainError.LlmFailure).llmCode)
        assertEquals(0, server.requestCount)
    }

    @Test fun invalidDimensionsCountNanAndEmptyVectorsAreCleanErrors() = runBlocking {
        val payloads = listOf(
            """{"data":[{"index":0,"embedding":[1]}]}""",
            """{"data":[{"index":0,"embedding":[1,2]}]}""",
            """{"data":[{"index":0,"embedding":[1,"NaN"]}]}""",
            """{"data":[{"index":0,"embedding":[]}]}""",
        )
        val inputs = listOf(listOf("a"), listOf("a", "b"), listOf("a"), listOf("a"))
        payloads.forEachIndexed { index, payload ->
            server.enqueue(MockResponse().setBody(payload))
            val result = client().embed(inputs[index], identity)
            assertEquals(LlmErrorCode.INVALID_RESPONSE_FORMAT, ((result as DomainResult.Err).error as DomainError.LlmFailure).llmCode)
        }
    }

    @Test fun httpFailuresAreClassifiedAndLoggedWithoutCredentials() = runBlocking {
        listOf(401 to LlmErrorCode.AUTH_FAILED, 429 to LlmErrorCode.RATE_LIMITED, 500 to LlmErrorCode.SERVER_ERROR).forEach { (status, code) ->
            server.enqueue(MockResponse().setResponseCode(status).setBody("credential echo embedding-secret-123"))
            val result = client().embed(listOf("a"), identity)
            val failure = (((result as DomainResult.Err).error) as DomainError.LlmFailure)
            assertEquals(code, failure.llmCode)
            assertTrue(failure.message.contains("credential echo embedding-secret-123"))
        }
        assertEquals(3, logs.recentLogs.value.size)
        assertTrue(logs.recentLogs.value.all { !it.redactedSummary.contains("embedding-secret-123") })
    }

    @Test fun cancellationCancelsOkHttpCallAndPropagatesCancellationException() = runBlocking {
        val cancelled = CountDownLatch(1)
        val listener = object : EventListener() {
            override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) {
                if (call.isCanceled()) cancelled.countDown()
            }
        }
        val calls = AtomicInteger()
        val http = OkHttpClient.Builder().eventListenerFactory {
            calls.incrementAndGet()
            listener
        }.build()
        server.enqueue(MockResponse().setHeadersDelay(5, TimeUnit.SECONDS).setBody("""{"data":[{"index":0,"embedding":[1,2]}]}"""))
        val job = launch {
            try { client(http = http).embed(listOf("a"), identity); fail("Expected cancellation") }
            catch (_: CancellationException) { }
        }
        withTimeout(2_000) { while (calls.get() == 0) yield() }
        job.cancelAndJoin()
        assertTrue(cancelled.await(2, TimeUnit.SECONDS))
    }
}
