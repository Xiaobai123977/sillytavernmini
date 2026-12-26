package com.stmini.core.llm

import com.stmini.core.model.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class ModelConfigResolverImpl(
    private val configRepository: AiConfigRepository,
    private val secretStore: SecretStore,
    private val clock: Clock,
    private val modelCatalogRegistry: ModelCatalogRegistry = ModelCatalogRegistry.defaultOffline(),
) : ModelConfigResolver {
    private val cooldownUntil = ConcurrentHashMap<PoolEntryId, Long>()

    override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> {
        val providers = configRepository.providers.value.filter { it.enabled }
        val routing = configRepository.routingConfig.value
        if (providers.isEmpty()) return DomainResult.Ok(GenerationPlan.of(PlanStatus.UNCONFIGURED, emptyList(), routing, "No enabled providers"))
        val byId = providers.associateBy { it.id }
        val entries = configRepository.poolEntries.value.filter { it.enabled && byId.containsKey(it.providerId) }
        if (entries.isEmpty()) return DomainResult.Ok(GenerationPlan.of(PlanStatus.MISSING_POOL_ENTRY, emptyList(), routing, "No enabled pool entries"))

        val now = clock.nowEpochMs()
        val candidates = entries.filter { cooldownUntil[it.id]?.let { until -> until > now } != true }
        val ordered = orderCandidates(candidates.ifEmpty { entries }, request)
        val targets = ArrayList<ResolvedExecutionTarget>()
        var missingKey = false
        for (entry in ordered) {
            val provider = byId.getValue(entry.providerId)
            val ref = entry.overrideSecretRef ?: provider.secretRef
            val key = secretStore.get(ref)
            targets += ResolvedExecutionTarget.of(
                poolEntryId = entry.id,
                providerId = provider.id,
                providerKind = provider.kind,
                baseUrl = provider.baseUrl,
                apiWireMode = provider.apiWireMode,
                modelId = entry.modelId,
                headers = provider.defaultHeaders,
                additionalSensitiveHeaderNames = provider.additionalSensitiveHeaderNames,
                apiKey = key ?: SecretMaterial.of(""),
                sampling = mergeSampling(
                    mergeSampling(request.globalDefaultSampling ?: SamplingConfig.of(), entry.sampling),
                    request.presetSamplingOverride,
                ),
                capabilities = ModelCapabilityResolver.resolve(provider.kind, provider.apiWireMode, entry.modelId, provider.id.value, modelCatalogRegistry, entry.capabilities),
            )
        }
        if (targets.isEmpty()) {
            val status = if (missingKey) PlanStatus.MISSING_API_KEY else PlanStatus.MISSING_POOL_ENTRY
            return DomainResult.Ok(GenerationPlan.of(status, emptyList(), routing, if (missingKey) "No API key is configured" else "No usable pool entry"))
        }
        return DomainResult.Ok(GenerationPlan.of(PlanStatus.READY, targets, routing))
    }

    fun markCooldown(poolEntryId: PoolEntryId, durationMs: Long = configRepository.routingConfig.value.cooldownSeconds * 1000L) {
        cooldownUntil[poolEntryId] = clock.nowEpochMs() + durationMs
    }

    fun clearCooldown(poolEntryId: PoolEntryId) { cooldownUntil.remove(poolEntryId) }

    private fun orderCandidates(entries: List<AiPoolEntry>, request: PlanResolveRequest): List<AiPoolEntry> {
        val grouped = entries.groupBy { it.priority }.toSortedMap()
        val result = ArrayList<AiPoolEntry>()
        for ((_, group) in grouped) {
            val preferred = request.preferredPoolEntryId?.let { id -> group.firstOrNull { it.id == id } }
            if (preferred != null) result += preferred
            val remaining = group.filterNot { it.id == preferred?.id }
            if (remaining.isEmpty()) continue
            val rotated = if (request.sessionKey == null || !configRepository.routingConfig.value.stickySessionEnabled) {
                remaining.sortedBy { it.id.value }
            } else {
                weightedOrder(remaining, request.sessionKey)
            }
            result += rotated
        }
        return result
    }

    private fun weightedOrder(entries: List<AiPoolEntry>, session: String?): List<AiPoolEntry> {
        val remaining = entries.toMutableList()
        val ordered = ArrayList<AiPoolEntry>(remaining.size)
        var seed = abs((session ?: "").hashCode().toLong())
        while (remaining.isNotEmpty()) {
            val total = remaining.sumOf { it.weight }
            val pick = Math.floorMod(seed, total.toLong()).toInt()
            var cursor = 0
            val selected = remaining.first { entry ->
                cursor += entry.weight
                pick < cursor
            }
            ordered += selected
            remaining.remove(selected)
            seed = seed * 1103515245L + 12345L
        }
        return ordered
    }

    private fun mergeSampling(base: SamplingConfig, override: SamplingConfig?): SamplingConfig {
        if (override == null) return base
        val stops = if (override.stopSequences is OptionalField.Explicit) override.stopSequences else base.stopSequences
        val caching = if (override.anthropicPromptCaching.enabled || override.anthropicPromptCaching != AnthropicPromptCachingConfig()) {
            override.anthropicPromptCaching
        } else base.anthropicPromptCaching
        val geminiSafety = if (override.geminiSafety != GeminiSafetyConfig()) override.geminiSafety else base.geminiSafety
        return SamplingConfig.of(
            temperature = override.temperature ?: base.temperature,
            topP = override.topP ?: base.topP,
            topK = override.topK ?: base.topK,
            maxOutputTokens = override.maxOutputTokens ?: base.maxOutputTokens,
            presencePenalty = override.presencePenalty ?: base.presencePenalty,
            frequencyPenalty = override.frequencyPenalty ?: base.frequencyPenalty,
            stopSequences = stops,
            logitBias = base.logitBias + override.logitBias,
            logprobs = base.logprobs || override.logprobs,
            topLogprobs = override.topLogprobs ?: base.topLogprobs,
            reasoningEffort = override.reasoningEffort ?: base.reasoningEffort,
            anthropicPromptCaching = caching,
            geminiSafety = geminiSafety,
            toolCallingEnabled = base.toolCallingEnabled && override.toolCallingEnabled,
        )
    }
}
