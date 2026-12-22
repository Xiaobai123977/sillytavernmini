package com.stmini.core.engine.facade

import com.stmini.core.model.*
import kotlinx.coroutines.flow.StateFlow

class AiGatewayFacadeImpl(
    private val repository: AiConfigRepository,
    private val requestLogRepository: RequestLogRepository,
    private val resolver: ModelConfigResolver,
    private val client: LlmClient,
) : AiGatewayFacade {
    override val providers: StateFlow<List<AiProviderConfig>> = repository.providers
    override val poolEntries: StateFlow<List<AiPoolEntry>> = repository.poolEntries
    override val routingConfig: StateFlow<AiRoutingConfig> = repository.routingConfig
    override val requestLogs: StateFlow<List<RedactedRequestLog>> = requestLogRepository.recentLogs
    override suspend fun saveProvider(config: AiProviderConfig, secretUpdate: SecretUpdate) = repository.saveProvider(config, secretUpdate)
    override suspend fun deleteProvider(id: ProviderId, forceDetach: Boolean) = repository.deleteProvider(id, forceDetach)
    override suspend fun savePoolEntry(entry: AiPoolEntry, overrideSecretUpdate: SecretUpdate) = repository.savePoolEntry(entry, overrideSecretUpdate)
    override suspend fun deletePoolEntry(id: PoolEntryId) = repository.deletePoolEntry(id)
    override suspend fun updateRoutingConfig(config: AiRoutingConfig) = repository.updateRoutingConfig(config)
    override suspend fun listRequestLogs(page: PageRequest) = requestLogRepository.listPage(page)
    override suspend fun clearRequestLogs() = requestLogRepository.clear()
    override suspend fun fetchModels(providerId: ProviderId) = client.fetchModels(providerId)
    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = client.runDiagnostics(providerId, modelId)
    override suspend fun resolvePlanSummary(request: PlanResolveRequest): DomainResult<GenerationPlanSummary> = when (val result = resolver.resolvePlan(request)) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> DomainResult.Ok(result.value.toSummary())
    }
}
