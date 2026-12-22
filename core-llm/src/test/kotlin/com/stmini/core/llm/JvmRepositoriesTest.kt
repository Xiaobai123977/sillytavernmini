package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TestSecretStore : SecretStore {
    val values = LinkedHashMap<String, SecretMaterial>()
    var failPut = false
    var failDelete = false
    override suspend fun get(ref: String) = values[ref]
    override suspend fun put(ref: String, secret: SecretMaterial) { if (failPut) error("put failed"); values[ref] = secret }
    override suspend fun delete(ref: String) { if (failDelete) error("delete failed"); values.remove(ref) }
    override suspend fun has(ref: String) = values.containsKey(ref)
}

fun provider(id: String = "p1", baseUrl: String = "https://api.example.com/v1", kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE, secretRef: String = "secret-$id") =
    AiProviderConfig.of(ProviderId(id), id, kind, baseUrl, if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null, secretRef = secretRef, hasApiKey = true, enabled = true, updatedAtEpochMs = 1)

fun pool(id: String = "pool1", providerId: String = "p1", model: String = "model") =
    AiPoolEntry.of(PoolEntryId(id), ProviderId(providerId), model, model, priority = 0)

class JvmRepositoriesTest {
    @Test fun saveProviderWritesSecretAndRollbackOnSecretFailure() = runBlocking {
        val store = TestSecretStore()
        val repository = JvmAiConfigRepository(store)
        val config = provider()
        assertTrue(repository.saveProvider(config, SecretUpdate.Set(SecretMaterial.of("first-key"))) is DomainResult.Ok)
        store.failPut = true
        val result = repository.saveProvider(config, SecretUpdate.Set(SecretMaterial.of("second-key")))
        assertTrue(result is DomainResult.Err)
        assertEquals("first-key", store.values["secret-p1"]?.unsafeReveal())
        assertEquals("first-key", repository.providers.value.single().let { store.values[it.secretRef] }?.unsafeReveal())
    }

    @Test fun deleteProviderDetachesAndRestoresConfigWhenSecretCleanupFails() = runBlocking {
        val store = TestSecretStore()
        store.values["secret-p1"] = SecretMaterial.of("api-key")
        val repository = JvmAiConfigRepository(store, listOf(provider()), listOf(pool()))
        val conflict = repository.deleteProvider(ProviderId("p1"), false)
        assertEquals("conflict", (conflict as DomainResult.Err).error.code)
        store.failDelete = true
        val failed = repository.deleteProvider(ProviderId("p1"), true)
        assertEquals("secret_cleanup_failed", (failed as DomainResult.Err).error.code)
        assertEquals(1, repository.providers.value.size)
        assertEquals(1, repository.poolEntries.value.size)
        assertEquals("api-key", store.values["secret-p1"]?.unsafeReveal())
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
