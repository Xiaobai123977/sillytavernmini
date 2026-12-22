package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

private class ResolverStore(private val values: Map<String, SecretMaterial>) : SecretStore {
    override suspend fun get(ref: String) = values[ref]
    override suspend fun put(ref: String, secret: SecretMaterial) = Unit
    override suspend fun delete(ref: String) = Unit
    override suspend fun has(ref: String) = values.containsKey(ref)
}

private class FixedClock : Clock { override fun nowEpochMs() = 1_000L }

class ModelConfigResolverImplTest {
    @Test fun resolvesImmutableTargetsByPriorityAndNeverLeaksSecretInSummary() = runBlocking {
        val p = provider("p1")
        val e1 = AiPoolEntry.of(PoolEntryId("pool-a"), p.id, "model-a", "A", priority = 0, weight = 1)
        val e2 = AiPoolEntry.of(PoolEntryId("pool-b"), p.id, "model-b", "B", priority = 1)
        val store = ResolverStore(mapOf(p.secretRef to SecretMaterial.of("super-secret")))
        val repo = JvmAiConfigRepository(store, listOf(p), listOf(e2, e1))
        val plan = (ModelConfigResolverImpl(repo, store, FixedClock()).resolvePlan(PlanResolveRequest("session")) as DomainResult.Ok).value
        assertEquals(PlanStatus.READY, plan.status)
        assertEquals(listOf(PoolEntryId("pool-a"), PoolEntryId("pool-b")), plan.targets.map { it.poolEntryId })
        assertFalse(plan.toSummary().toString().contains("super-secret"))
        assertFalse(plan.toString().contains("super-secret"))
    }

    @Test fun reportsMissingConfigurationStatuses() = runBlocking {
        val store = ResolverStore(emptyMap())
        val emptyRepo = JvmAiConfigRepository(store)
        val unconfigured = (ModelConfigResolverImpl(emptyRepo, store, FixedClock()).resolvePlan(PlanResolveRequest()) as DomainResult.Ok).value
        assertEquals(PlanStatus.UNCONFIGURED, unconfigured.status)
        val p = provider()
        val noPool = JvmAiConfigRepository(store, listOf(p))
        assertEquals(PlanStatus.MISSING_POOL_ENTRY, ((ModelConfigResolverImpl(noPool, store, FixedClock()).resolvePlan(PlanResolveRequest()) as DomainResult.Ok).value.status))
        val noKey = JvmAiConfigRepository(store, listOf(p), listOf(pool()))
        assertEquals(PlanStatus.MISSING_API_KEY, ((ModelConfigResolverImpl(noKey, store, FixedClock()).resolvePlan(PlanResolveRequest()) as DomainResult.Ok).value.status))
    }

    @Test fun cooldownSkipsFailedTargetAndSamplingOverrideMerges() = runBlocking {
        val p = provider()
        val first = AiPoolEntry.of(PoolEntryId("first"), p.id, "one", "one", priority = 0, sampling = SamplingConfig.of(temperature = 0.2, maxOutputTokens = 10))
        val second = AiPoolEntry.of(PoolEntryId("second"), p.id, "two", "two", priority = 0)
        val store = ResolverStore(mapOf(p.secretRef to SecretMaterial.of("key")))
        val repo = JvmAiConfigRepository(store, listOf(p), listOf(first, second))
        val resolver = ModelConfigResolverImpl(repo, store, FixedClock())
        resolver.markCooldown(first.id, 10_000)
        val override = SamplingConfig.of(temperature = 0.8)
        val plan = (resolver.resolvePlan(PlanResolveRequest(presetSamplingOverride = override)) as DomainResult.Ok).value
        assertEquals(second.id, plan.targets.first().poolEntryId)
        assertEquals(0.8, plan.targets.first().sampling.temperature)
    }
}
