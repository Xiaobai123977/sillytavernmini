package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class GoogleModelsParityTest {
    private lateinit var server: MockWebServer
    private lateinit var store: TestSecretStore

    @BeforeEach fun setUp() { server = MockWebServer(); server.start(); store = TestSecretStore() }
    @AfterEach fun tearDown() { server.shutdown() }

    private fun llmClient(repo: AiConfigRepository) = OkHttpLlmClient(
        repo, store,
    )

    @Test fun fetchesEveryPageAndOnlyGenerateContentModels() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"models":[{"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent","countTokens"]},{"name":"models/gemini-embedding-001","supportedGenerationMethods":["embedContent"]}],"nextPageToken":"second-page"}"""))
        server.enqueue(MockResponse().setBody("""{"models":[{"name":"models/gemini-2.5-pro","supportedGenerationMethods":["generateContent"]}]}"""))
        val p = provider("google", server.url("").toString(), ProviderKind.GEMINI, "google-key")
        store.values[p.secretRef] = SecretMaterial.of("google-key")
        val repo = JvmAiConfigRepository(store, listOf(p))
        val models = (llmClient(repo).fetchModels(p.id) as DomainResult.Ok).value
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), models.map { it.id })
        assertEquals(2, server.requestCount)
        val first = server.takeRequest(); val second = server.takeRequest()
        assertEquals("1000", first.requestUrl?.queryParameter("pageSize"))
        assertNull(first.requestUrl?.queryParameter("pageToken"))
        assertEquals("second-page", second.requestUrl?.queryParameter("pageToken"))
    }

    @Test fun preservesProxyQueryAndRejectsRepeatedPageToken() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"models":[],"nextPageToken":"repeat"}"""))
        server.enqueue(MockResponse().setBody("""{"models":[],"nextPageToken":"repeat"}"""))
        val url = server.url("/v1beta?tenant=test").toString()
        val result = runCatching { GoogleModels.fetch(url, okhttp3.OkHttpClient()) }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("repeated"))
        assertEquals("test", server.takeRequest().requestUrl?.queryParameter("tenant"))
    }

    @Test fun rejectsMalformedModelsAndInvalidName() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"models":null}"""))
        val p = provider("google", server.url("").toString(), ProviderKind.GEMINI, "google-key")
        store.values[p.secretRef] = SecretMaterial.of("google-key")
        val repo = JvmAiConfigRepository(store, listOf(p))
        val first = llmClient(repo).fetchModels(p.id)
        assertTrue(first is DomainResult.Err)
        server.enqueue(MockResponse().setBody("""{"models":[{"supportedGenerationMethods":["generateContent"]},{"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent"]}]}"""))
        val second = llmClient(repo).fetchModels(p.id) as DomainResult.Ok
        assertEquals(listOf("gemini-2.5-flash"), second.value.map { it.id })
        server.enqueue(MockResponse().setBody("not-json"))
        val malformed = llmClient(repo).fetchModels(p.id)
        assertTrue(malformed is DomainResult.Err)
    }

    @Test fun rejectsNumericAndBooleanModelNames() = runBlocking {
        val url = server.url("/v1beta").toString()
        listOf("17", "true").forEach { name ->
            server.enqueue(MockResponse().setBody("""{"models":[{"name":$name,"supportedGenerationMethods":["generateContent"]},{"name":"models/gemini-2.5-pro","supportedGenerationMethods":["generateContent"]}]}"""))
            val result = GoogleModels.fetch(url, okhttp3.OkHttpClient())
            assertEquals(listOf("gemini-2.5-pro"), result.map { it.id })
        }
        assertEquals(2, server.requestCount)
    }
    @Test fun rejectsNumericAndBooleanNextPageTokens() = runBlocking {
        val url = server.url("/v1beta").toString()
        listOf("17", "true").forEach { token ->
            server.enqueue(MockResponse().setBody("""{"models":[],"nextPageToken":$token}"""))
            val result = runCatching { GoogleModels.fetch(url, okhttp3.OkHttpClient()) }
            assertTrue(result.isFailure, "Expected nextPageToken $token to be rejected")
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("nextPageToken"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun fetchModelsMapsGoogleHttpFailure() = runBlocking {
        val p = provider("google", server.url("").toString(), ProviderKind.GEMINI, "google-key")
        store.values[p.secretRef] = SecretMaterial.of("google-key")
        val repo = JvmAiConfigRepository(store, listOf(p))
        server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))

        val result = llmClient(repo).fetchModels(p.id)

        val failure = (result as DomainResult.Err).error as DomainError.LlmFailure
        assertEquals(LlmErrorCode.SERVER_ERROR, failure.llmCode)
        assertEquals(503, failure.httpStatus)
    }
}
