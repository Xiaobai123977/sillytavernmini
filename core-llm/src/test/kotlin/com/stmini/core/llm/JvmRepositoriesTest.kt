package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TestSecretStore : SecretStore {
    val values = LinkedHashMap<String, SecretMaterial>()
    var failPut = false
    var failDelete = false
    val failPutRefs = mutableSetOf<String>()
    val failDeleteRefs = mutableSetOf<String>()
    val failDeleteAfterRemoveRefs = mutableSetOf<String>()
    val failPutAfterWriteRefs = mutableSetOf<String>()
    val failPutAfterWriteOnceRefs = mutableSetOf<String>()
    val operations = mutableListOf<String>()
    override suspend fun get(ref: String) = values[ref]
    override suspend fun put(ref: String, secret: SecretMaterial) {
        operations += "put:$ref"
        if (failPut || ref in failPutRefs) error("put failed for $ref")
        values[ref] = secret
        if (ref in failPutAfterWriteOnceRefs) {
            failPutAfterWriteOnceRefs.remove(ref)
            error("put failed after write for $ref")
        }
        if (ref in failPutAfterWriteRefs) error("put failed after write for $ref")
    }
    override suspend fun delete(ref: String) {
        operations += "delete:$ref"
        if (failDelete || ref in failDeleteRefs) error("delete failed for $ref")
        values.remove(ref)
        if (ref in failDeleteAfterRemoveRefs) error("delete failed after removal for $ref")
    }
    override suspend fun has(ref: String) = values.containsKey(ref)
}

fun provider(id: String = "p1", baseUrl: String = "https://api.example.com/v1", kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE, secretRef: String = "secret-$id") =
    AiProviderConfig.of(ProviderId(id), id, kind, baseUrl, if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null, secretRef = secretRef, hasApiKey = true, enabled = true, updatedAtEpochMs = 1)

fun pool(id: String = "pool1", providerId: String = "p1", model: String = "model") =
    AiPoolEntry.of(PoolEntryId(id), ProviderId(providerId), model, model, priority = 0)

class JvmRepositoriesTest {
    @Test fun saveProviderWritesSecretAndReturnsUnderlyingStoreFailure() = runBlocking {
        val store = TestSecretStore()
        val repository = JvmAiConfigRepository(store)
        val config = provider()
        assertTrue(repository.saveProvider(config, SecretUpdate.Set(SecretMaterial.of("first-key"))) is DomainResult.Ok)
        store.failPut = true
        val failed = repository.saveProvider(config, SecretUpdate.Set(SecretMaterial.of("second-key"))) as DomainResult.Err
        assertEquals("config_save_failed", failed.error.code)
        assertTrue(failed.error.message.contains("put failed"))
        assertEquals("first-key", store.values[config.secretRef]?.unsafeReveal())
        assertTrue(repository.providers.value.single().hasApiKey)
    }

    @Test fun poolEntrySaveAndDeleteUseDirectSecretWrites() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        val entry = AiPoolEntry.of(PoolEntryId("pool1"), p.id, "model", "model", priority = 0, overrideSecretRef = "override")
        val repository = JvmAiConfigRepository(store, listOf(p))
        val saved = repository.savePoolEntry(entry, SecretUpdate.Set(SecretMaterial.of("override-key")))
        assertTrue(saved is DomainResult.Ok)
        assertEquals("override-key", store.values["override"]?.unsafeReveal())
        assertTrue(repository.deletePoolEntry(entry.id) is DomainResult.Ok)
        assertNull(store.values["override"])
    }

    @Test fun providerDeleteKeepsReferentialConflictAndExposesCleanupFailure() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        store.values[p.secretRef] = SecretMaterial.of("api-key")
        val repository = JvmAiConfigRepository(store, listOf(p), listOf(pool()))
        assertEquals("conflict", ((repository.deleteProvider(p.id, false) as DomainResult.Err).error).code)
        store.failDelete = true
        val failed = repository.deleteProvider(p.id, true) as DomainResult.Err
        assertEquals("secret_cleanup_failed", failed.error.code)
        assertTrue(failed.error.message.contains("delete failed"))
    }

    @Test fun requestLogsPaginateAndRedactBuiltInAndCustomHeaders() = runBlocking {
        val repository = JvmRequestLogRepository()
        val log = RedactedRequestLog("1", 1, ProviderId("p1"), null, "m", 200, 2, true, null, "Authorization: Bearer secret-key, X-Private: custom-value")
        repository.append(log.copy(redactedSummary = RequestLogRedactor.redactSummary(log.redactedSummary, setOf("X-Private"), listOf("secret-key"))))
        val stored = repository.recentLogs.value.single()
        assertFalse(stored.redactedSummary.contains("secret-key"))
        assertFalse(stored.redactedSummary.contains("custom-value"))
        assertFalse(stored.toString().contains("secret-key"))
        assertEquals(1, (repository.listPage(PageRequest(10)).getOk().value.items.size))
    }

    @Test fun headerRedactionIsCaseInsensitive() {
        val headers = RequestLogRedactor.redactHeaders(mapOf("authorization" to "Bearer a", "X-CUSTOM" to "b"), setOf("x-custom"))
        assertEquals("[REDACTED]", headers["authorization"])
        assertEquals("[REDACTED]", headers["X-CUSTOM"])
    }
}

private fun <T> DomainResult<T>.getOk(): DomainResult.Ok<T> = this as DomainResult.Ok<T>
