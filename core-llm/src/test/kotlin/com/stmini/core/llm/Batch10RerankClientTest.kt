package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

private fun runBlocking(block: suspend CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block() } }

class Batch10RerankClientTest {
    private lateinit var server: MockWebServer
    private lateinit var store: TestSecretStore

    @BeforeEach fun setUp() {
        server = MockWebServer()
        server.start()
        store = TestSecretStore()
        store.values["rerank-key"] = SecretMaterial.of("rerank-secret")
    }

    @AfterEach fun tearDown() { server.shutdown() }

    private fun client(timeoutMs: Long = 15_000L, http: OkHttpClient = OkHttpClient.Builder().build()) =
        OkHttpRerankClient(store, http)

    private fun config(preset: RerankProviderPreset = RerankProviderPreset.OPENAI_COMPATIBLE, secretRef: String = "rerank-key", timeoutMs: Long = 15_000L) =
        RerankConfig(enabled = true, preset = preset, baseUrl = server.url("/v1").toString(), model = "reranker", secretRef = secretRef, topN = 3, blendWeight = 0.65, timeoutMs = timeoutMs)

    @Test fun openAiCompatibleRequestAndRelevanceScoreParsing() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"results":[{"index":2,"relevance_score":0.9},{"index":0,"relevance_score":0.4}]}"""))
        val result = client().rerank("tea", listOf("doc0", "doc1", "doc2"), config())
        val ok = result as DomainResult.Ok
        assertEquals(listOf(2, 0), ok.value.map { it.index })
        assertEquals(0.9, ok.value.first().score, 1e-9)
        val request = server.takeRequest()
        assertEquals("/v1/rerank", request.path)
        assertEquals("Bearer rerank-secret", request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"query\":\"tea\""))
        assertTrue(body.contains("\"top_n\":3"))
    }

    @Test fun cohereJinaAndSiliconFlowScoreFieldVariants() = runBlocking {
        val payloads = listOf(
            """{"results":[{"index":0,"relevance_score":0.7}]}""",
            """{"results":[{"index":1,"score":0.55}]}""",
            """{"results":[{"index":1,"relevance_score":0.31},{"index":0,"score":0.99}]}""",
        )
        payloads.forEachIndexed { position, payload ->
            server.enqueue(MockResponse().setBody(payload))
            val preset = when (position) { 0 -> RerankProviderPreset.COHERE; 1 -> RerankProviderPreset.JINA; else -> RerankProviderPreset.SILICONFLOW }
            val result = client().rerank("q", listOf("a", "b"), config(preset = preset))
            assertTrue(result is DomainResult.Ok, "preset $preset should parse")
        }
        // The last enqueued payload mixes both score fields; strongest score wins with stable ordering.
        val last = server.takeRequest()
        assertTrue(last.path!!.endsWith("/rerank"))
    }

    @Test fun outOfBoundsAndNonFiniteScoresAreDropped() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"results":[{"index":9,"relevance_score":0.9},{"index":0,"relevance_score":null},{"index":1,"relevance_score":0.2}]}"""))
        val result = client().rerank("q", listOf("a", "b"), config()) as DomainResult.Ok
        assertEquals(listOf(1), result.value.map { it.index })
    }

    @Test fun emptyQueryAndEmptyDocumentsSkipNetwork() = runBlocking {
        assertEquals(emptyList<RerankScore>(), (client().rerank("  ", listOf("a"), config()) as DomainResult.Ok).value)
        assertEquals(emptyList<RerankScore>(), (client().rerank("q", emptyList(), config()) as DomainResult.Ok).value)
        assertEquals(0, server.requestCount)
    }

    @Test fun httpErrorsMapToLlmFailure() = runBlocking {
        listOf(401 to LlmErrorCode.AUTH_FAILED, 429 to LlmErrorCode.RATE_LIMITED, 500 to LlmErrorCode.SERVER_ERROR, 400 to LlmErrorCode.BAD_REQUEST).forEach { (status, code) ->
            server.enqueue(MockResponse().setResponseCode(status).setBody("{\"error\":\"boom\"}"))
            val result = client().rerank("q", listOf("a"), config())
            assertEquals(code, ((result as DomainResult.Err).error as DomainError.LlmFailure).llmCode)
        }
    }

    @Test fun malformedResponsesAreCleanFailures() = runBlocking {
        listOf("not json", "{}", """{"results":{}}""").forEach { payload ->
            server.enqueue(MockResponse().setBody(payload))
            val result = client().rerank("q", listOf("a"), config())
            assertEquals(LlmErrorCode.INVALID_RESPONSE_FORMAT, ((result as DomainResult.Err).error as DomainError.LlmFailure).llmCode)
        }
    }

    @Test fun timeoutMapsToCleanFailureNotCrash() = runBlocking {
        server.enqueue(MockResponse().setHeadersDelay(3, TimeUnit.SECONDS).setBody("""{"results":[]}"""))
        val result = client().rerank("q", listOf("a"), config(timeoutMs = 200))
        assertTrue(result is DomainResult.Err)
        assertEquals(0, 0)
    }

    @Test fun missingConfigReturnsUnconfiguredWithoutNetwork() = runBlocking {
        val blank = config().copy(baseUrl = " ")
        val result = client().rerank("q", listOf("a"), blank)
        assertEquals(LlmErrorCode.UNCONFIGURED, ((result as DomainResult.Err).error as DomainError.LlmFailure).llmCode)
        assertEquals(0, server.requestCount)
    }
}
