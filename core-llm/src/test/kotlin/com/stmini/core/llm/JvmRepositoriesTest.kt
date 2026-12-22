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
    @Test fun saveProviderRestoresSecretWhenPutMutatesThenThrows() = runBlocking {
        val store = TestSecretStore()
        val config = provider()
        store.values[config.secretRef] = SecretMaterial.of("old-key")
        val repository = JvmAiConfigRepository(store, listOf(config))
        store.failPutAfterWriteOnceRefs += config.secretRef

        val result = repository.saveProvider(config, SecretUpdate.Set(SecretMaterial.of("new-key")))

        assertEquals("config_save_failed", (result as DomainResult.Err).error.code)
        assertEquals("old-key", store.values[config.secretRef]?.unsafeReveal())
        assertEquals(listOf("put:${config.secretRef}", "put:${config.secretRef}"), store.operations)
    }

    @Test fun saveProviderReportsSecretRollbackFailure() = runBlocking {
        val store = TestSecretStore()
        val config = provider()
        store.values[config.secretRef] = SecretMaterial.of("old-key")
        val repository = JvmAiConfigRepository(store, listOf(config))
        store.failPutAfterWriteRefs += config.secretRef

        val result = repository.saveProvider(config, SecretUpdate.Set(SecretMaterial.of("new-key")))
        val error = (result as DomainResult.Err).error

        assertEquals("secret_rollback_failed", error.code)
        assertTrue(error.message.contains("put failed after write for ${config.secretRef}"))
        assertTrue(error.message.contains("Manual secret-store recovery"))
        assertEquals("old-key", store.values[config.secretRef]?.unsafeReveal())
    }

    @Test fun savePoolEntryRestoresSecretWhenPutMutatesThenThrows() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        val entry = AiPoolEntry.of(PoolEntryId("pool1"), p.id, "model", "model", priority = 0, overrideSecretRef = "override-pool", hasOverrideApiKey = true)
        store.values[entry.overrideSecretRef!!] = SecretMaterial.of("old-override")
        val repository = JvmAiConfigRepository(store, listOf(p), listOf(entry))
        store.failPutAfterWriteOnceRefs += entry.overrideSecretRef!!

        val result = repository.savePoolEntry(entry, SecretUpdate.Set(SecretMaterial.of("new-override")))

        assertEquals("pool_entry_save_failed", (result as DomainResult.Err).error.code)
        assertEquals("old-override", store.values[entry.overrideSecretRef!!]?.unsafeReveal())
        assertEquals(listOf("put:${entry.overrideSecretRef}", "put:${entry.overrideSecretRef}"), store.operations)
    }

    @Test fun savePoolEntryReportsSecretRollbackFailure() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        val entry = AiPoolEntry.of(PoolEntryId("pool1"), p.id, "model", "model", priority = 0, overrideSecretRef = "override-pool", hasOverrideApiKey = true)
        store.values[entry.overrideSecretRef!!] = SecretMaterial.of("old-override")
        val repository = JvmAiConfigRepository(store, listOf(p), listOf(entry))
        store.failPutAfterWriteRefs += entry.overrideSecretRef!!

        val result = repository.savePoolEntry(entry, SecretUpdate.Set(SecretMaterial.of("new-override")))
        val error = (result as DomainResult.Err).error

        assertEquals("secret_rollback_failed", error.code)
        assertTrue(error.message.contains("put failed after write for ${entry.overrideSecretRef}"))
        assertTrue(error.message.contains("Manual secret-store recovery"))
        assertEquals("old-override", store.values[entry.overrideSecretRef!!]?.unsafeReveal())
    }

    @Test fun deletePoolEntryRestoresSecretWhenDeleteMutatesThenThrows() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        val entry = AiPoolEntry.of(PoolEntryId("pool1"), p.id, "model", "model", priority = 0, overrideSecretRef = "override-pool", hasOverrideApiKey = true)
        store.values[entry.overrideSecretRef!!] = SecretMaterial.of("override-key")
        val repository = JvmAiConfigRepository(store, listOf(p), listOf(entry))
        store.failDeleteAfterRemoveRefs += entry.overrideSecretRef!!

        val result = repository.deletePoolEntry(entry.id)

        assertEquals("secret_cleanup_failed", (result as DomainResult.Err).error.code)
        assertEquals(1, repository.poolEntries.value.size)
        assertEquals("override-key", store.values[entry.overrideSecretRef!!]?.unsafeReveal())
        assertEquals(listOf("delete:${entry.overrideSecretRef}", "put:${entry.overrideSecretRef}"), store.operations)
    }

    @Test fun deletePoolEntryReportsSecretRollbackFailure() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        val entry = AiPoolEntry.of(PoolEntryId("pool1"), p.id, "model", "model", priority = 0, overrideSecretRef = "override-pool", hasOverrideApiKey = true)
        store.values[entry.overrideSecretRef!!] = SecretMaterial.of("override-key")
        val repository = JvmAiConfigRepository(store, listOf(p), listOf(entry))
        store.failDeleteAfterRemoveRefs += entry.overrideSecretRef!!
        store.failPutRefs += entry.overrideSecretRef!!

        val result = repository.deletePoolEntry(entry.id)
        val error = (result as DomainResult.Err).error

        assertEquals("secret_cleanup_rollback_failed", error.code)
        assertTrue(error.message.contains(entry.overrideSecretRef!!))
        assertTrue(error.message.contains("put failed for ${entry.overrideSecretRef}"))
        assertTrue(error.message.contains("Manual secret-store recovery"))
        assertEquals(1, repository.poolEntries.value.size)
        assertNull(store.values[entry.overrideSecretRef!!])
    }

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

    @Test fun deleteProviderRollsBackOnlyDeletedSecretsInReverseOrder() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        store.values[p.secretRef] = SecretMaterial.of("provider-key")
        store.values["override-a"] = SecretMaterial.of("override-key-a")
        store.values["override-b"] = SecretMaterial.of("override-key-b")
        val first = AiPoolEntry.of(PoolEntryId("pool-a"), p.id, "model-a", "A", priority = 0, overrideSecretRef = "override-a", hasOverrideApiKey = true)
        val second = AiPoolEntry.of(PoolEntryId("pool-b"), p.id, "model-b", "B", priority = 1, overrideSecretRef = "override-b", hasOverrideApiKey = true)
        val repository = JvmAiConfigRepository(store, listOf(p), listOf(first, second))
        store.failDeleteRefs += "override-b"

        val failed = repository.deleteProvider(p.id, true)

        assertEquals("secret_cleanup_failed", (failed as DomainResult.Err).error.code)
        assertEquals(
            listOf("delete:${p.secretRef}", "delete:override-a", "delete:override-b", "put:override-a", "put:${p.secretRef}"),
            store.operations,
        )
        assertEquals("provider-key", store.values[p.secretRef]?.unsafeReveal())
        assertEquals("override-key-a", store.values["override-a"]?.unsafeReveal())
        assertEquals("override-key-b", store.values["override-b"]?.unsafeReveal())
        assertEquals(1, repository.providers.value.size)
        assertEquals(2, repository.poolEntries.value.size)
    }

    @Test fun deleteProviderRestoresSecretRemovedByThrowingDelete() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        store.values[p.secretRef] = SecretMaterial.of("provider-key")
        store.values["override-a"] = SecretMaterial.of("override-key-a")
        store.values["override-b"] = SecretMaterial.of("override-key-b")
        val first = AiPoolEntry.of(PoolEntryId("pool-a"), p.id, "model-a", "A", priority = 0, overrideSecretRef = "override-a", hasOverrideApiKey = true)
        val second = AiPoolEntry.of(PoolEntryId("pool-b"), p.id, "model-b", "B", priority = 1, overrideSecretRef = "override-b", hasOverrideApiKey = true)
        val repository = JvmAiConfigRepository(store, listOf(p), listOf(first, second))
        store.failDeleteAfterRemoveRefs += "override-b"

        val failed = repository.deleteProvider(p.id, true)

        assertEquals("secret_cleanup_failed", (failed as DomainResult.Err).error.code)
        assertEquals(
            listOf("put:override-b", "put:override-a", "put:${p.secretRef}"),
            store.operations.filter { it.startsWith("put:") },
        )
        assertEquals("provider-key", store.values[p.secretRef]?.unsafeReveal())
        assertEquals("override-key-a", store.values["override-a"]?.unsafeReveal())
        assertEquals("override-key-b", store.values["override-b"]?.unsafeReveal())
        assertEquals(1, repository.providers.value.size)
        assertEquals(2, repository.poolEntries.value.size)
    }

    @Test fun deleteProviderReportsRollbackPutFailureAndContinuesRestoringOtherSecrets() = runBlocking {
        val store = TestSecretStore()
        val p = provider()
        store.values[p.secretRef] = SecretMaterial.of("provider-key")
        store.values["override-a"] = SecretMaterial.of("override-key-a")
        store.values["override-b"] = SecretMaterial.of("override-key-b")
        val first = AiPoolEntry.of(PoolEntryId("pool-a"), p.id, "model-a", "A", priority = 0, overrideSecretRef = "override-a", hasOverrideApiKey = true)
        val second = AiPoolEntry.of(PoolEntryId("pool-b"), p.id, "model-b", "B", priority = 1, overrideSecretRef = "override-b", hasOverrideApiKey = true)
        val repository = JvmAiConfigRepository(store, listOf(p), listOf(first, second))
        store.failDeleteRefs += "override-b"
        store.failPutRefs += "override-a"

        val failed = repository.deleteProvider(p.id, true)
        val error = (failed as DomainResult.Err).error

        assertEquals("secret_cleanup_rollback_failed", error.code)
        assertTrue(error.message.contains("override-a"))
        assertTrue(error.message.contains("put failed for override-a"))
        assertTrue(error.message.contains("Manual secret-store recovery"))
        assertEquals(listOf("put:override-a", "put:${p.secretRef}"), store.operations.filter { it.startsWith("put:") })
        assertNull(store.values["override-a"])
        assertEquals("provider-key", store.values[p.secretRef]?.unsafeReveal())
        assertEquals("override-key-b", store.values["override-b"]?.unsafeReveal())
        assertEquals(1, repository.providers.value.size)
        assertEquals(2, repository.poolEntries.value.size)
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
