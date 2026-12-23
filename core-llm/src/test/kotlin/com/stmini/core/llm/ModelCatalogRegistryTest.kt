package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class ModelCatalogRegistryTest {
    private class Cache(var raw: String? = null) : ModelCatalogCacheStore {
        var deletes = 0
        override suspend fun read() = raw
        override suspend fun write(serialized: String) { raw = serialized }
        override suspend fun delete() { deletes++; raw = null }
    }

    @Test fun v3NormalizationAndInvalidVersionsAreHandledExplicitly() = runBlocking {
        val cache = Cache("""{"v":3,"at":10,"data":{"gateway":{"name":"Gateway","models":{"legacy":{"attachment":true},"image":{"modalities":{"input":["image"]}},"paper":{"modalities":{"input":["pdf"]}}}}}}""")
        val registry = ModelCatalogRegistry(cache, clock = { 20 })
        registry.restoreFromCache()
        assertTrue(registry.lookup("gateway", "legacy")!!.vision)
        assertFalse(registry.lookup("gateway", "legacy")!!.pdf)
        assertTrue(registry.lookup("gateway", "image")!!.vision)
        assertTrue(registry.lookup("gateway", "paper")!!.pdf)
        cache.raw = """{"v":2,"at":1,"data":{}}"""
        registry.restoreFromCache()
        assertEquals(1, cache.deletes)
        cache.raw = "{"; registry.restoreFromCache()
        assertEquals(2, cache.deletes)
    }

    @Test fun remoteCatalogUsesTtlAndRetainsStaleCatalogOnRefreshFailure() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val cache = Cache()
            var now = 1000L
            val registry = ModelCatalogRegistry(cache, OkHttpClient(), PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false)), server.url("/api.json").toString(), { now })
            server.enqueue(MockResponse().setBody("""{"openai":{"name":"OpenAI","api":"https://api.openai.com/v1","models":{"sample":{"name":"Sample","limit":{"context":123,"output":45},"modalities":{"input":["image","pdf"]},"reasoning":true}}}}"""))
            registry.refresh()
            assertEquals(1, server.requestCount)
            assertTrue(registry.lookup("gateway", "openai/sample")!!.pdf)
            assertTrue(cache.raw!!.contains("\"v\":4"))
            registry.refresh()
            assertEquals(1, server.requestCount)
            now += ModelCatalogRegistry.TTL_MS + 1
            server.enqueue(MockResponse().setResponseCode(500))
            registry.refresh()
            assertTrue(registry.lookup("gateway", "sample")!!.vision)
            assertEquals("stale-cache", registry.status.value.source)
        } finally { server.shutdown() }
    }

    @Test fun automaticCapabilityTracksRemoteRefreshAndManualOverrideWins() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val registry = ModelCatalogRegistry(catalogUrl = server.url("/models").toString(), privateRequestFilter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false)))
            server.enqueue(MockResponse().setBody("""{"openai":{"models":{"moving":{"modalities":{"input":["image","pdf"]}}}}}"""))
            registry.refresh(force = true)
            assertTrue(ModelCapabilityResolver.resolve(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.CHAT_COMPLETIONS, "moving", "gateway", registry).pdf)
            server.enqueue(MockResponse().setBody("""{"openai":{"models":{"moving":{"modalities":{"input":["image"]}}}}}"""))
            registry.refresh(force = true)
            assertFalse(ModelCapabilityResolver.resolve(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.CHAT_COMPLETIONS, "moving", "gateway", registry).pdf)
            assertTrue(ModelCapabilityResolver.resolve(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.RESPONSES, "moving", "gateway", registry, ModelCapabilities(pdfOverride = true)).pdf)
            assertFalse(ModelCapabilityResolver.resolve(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.RESPONSES, "moving", "gateway", registry, ModelCapabilities(pdfOverride = false)).pdf)
        } finally { server.shutdown() }
    }

    @Test fun cancellationFromCacheStoreIsPropagated() = runBlocking {
        val cache = object : ModelCatalogCacheStore {
            override suspend fun read(): String? = throw kotlinx.coroutines.CancellationException("cancelled")
            override suspend fun write(serialized: String) = Unit
            override suspend fun delete() = Unit
        }
        val registry = ModelCatalogRegistry(cache)
        var propagated = false
        try { registry.restoreFromCache() } catch (_: kotlinx.coroutines.CancellationException) { propagated = true }
        assertTrue(propagated)
    }

    @Test fun authoritativeRelayMatchIsExactAndDoesNotGuessUnknownModels() = runBlocking {
        val registry = ModelCatalogRegistry()
        val raw = """{"v":4,"at":1,"data":{"openrouter":["Relay",null,{"deepseek-v4-flash":["Relay capped",100,10,false,false,false,false]}],"deepseek":["DeepSeek","https://api.deepseek.com/v1",{"deepseek-v4-flash":["Official",1000,100,true,false,true,false]}]}}"""
        val cache = object : ModelCatalogCacheStore { override suspend fun read() = raw; override suspend fun write(serialized: String) {}; override suspend fun delete() {} }
        val loaded = ModelCatalogRegistry(cache, clock = { 2 }); loaded.restoreFromCache()
        assertEquals("Official", loaded.lookup("relay", "deepseek/deepseek-v4-flash")!!.displayName)
        assertNull(loaded.lookup("gateway", "gpt-5-unknown"))
    }
}
