package com.stmini.app.feature.settings

import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class SettingsUiState(val appearance: String = "跟随系统", val message: String? = null, val validationErrors: Map<String,String> = emptyMap(), val modelChoices: List<RemoteModelInfo> = emptyList())
sealed interface SettingsEffect { data class Message(val text: String): SettingsEffect }
interface AppearanceStore { fun read(): String; fun write(value: String) }
class SettingsViewModel(private val container: StminiAppContainer, private val appearanceStore: AppearanceStore) {
    private val mutableState = MutableStateFlow(SettingsUiState(appearance = appearanceStore.read()))
    val state = mutableState.asStateFlow()
    private val mutableEffects = MutableSharedFlow<SettingsEffect>(extraBufferCapacity = 8)
    val effects = mutableEffects.asSharedFlow()
    fun setAppearance(value: String) { require(value in setOf("跟随系统", "浅色", "深色")); appearanceStore.write(value); mutableState.value = mutableState.value.copy(appearance = value) }
    suspend fun saveQuickConnection(kind: ProviderKind, baseUrl: String, apiKey: String, model: String): DomainResult<AiProviderConfig> {
        val existing = container.aiGatewayFacade.providers.value.firstOrNull()
        return try {
            val id = existing?.id ?: ProviderId("provider-${UUID.randomUUID()}")
            val config = AiProviderConfig.of(id, existing?.name ?: "我的 AI", kind, baseUrl, secretRef = existing?.secretRef ?: "provider:${id.value}", hasApiKey = apiKey.isNotBlank() || existing?.hasApiKey == true, enabled = true, updatedAtEpochMs = System.currentTimeMillis())
            when (val saved = container.aiGatewayFacade.saveProvider(config, if (apiKey.isBlank()) SecretUpdate.Keep else SecretUpdate.Set(SecretMaterial.of(apiKey)))) {
                is DomainResult.Err -> saved.also { message(it.error.message) }
                is DomainResult.Ok -> {
                    when (val pool = savePoolEntry(saved.value.id, model, model, 0, 1, true, null)) {
                        is DomainResult.Err -> return pool.also { message("服务商已保存，但默认模型保存失败：${it.error.message}") }
                        is DomainResult.Ok -> Unit
                    }
                    val diagnostic = container.aiGatewayFacade.runDiagnostics(saved.value.id, model.takeIf { it.isNotBlank() })
                    val summary = when (diagnostic) {
                        is DomainResult.Ok -> if (diagnostic.value.allPassed) "配置已保存 · 模型已就绪 · 连通性通过" else {
                            val failed = diagnostic.value.steps.filterNot { it.passed }.joinToString("；") { "${it.step}：${it.detail}" }
                            "配置已保存 · 模型已就绪 · 连通性未通过：$failed"
                        }
                        is DomainResult.Err -> "配置已保存${if (model.isBlank()) "" else " · 模型已就绪"} · 连通性检查失败：${diagnostic.error.message}"
                    }
                    mutableState.value = mutableState.value.copy(message = summary, validationErrors = emptyMap())
                    saved
                }
            }
        } catch (failure: IllegalArgumentException) { validation("connection", failure.message ?: "连接配置无效") }
    }
    suspend fun saveAndFetchModels(kind: ProviderKind, baseUrl: String, apiKey: String): DomainResult<List<RemoteModelInfo>> {
        val saved = when (val provider = saveProviderOnly(kind, baseUrl, apiKey)) {
            is DomainResult.Err -> return provider
            is DomainResult.Ok -> provider.value
        }
        return fetchModels(saved.id)
    }
    private suspend fun saveProviderOnly(kind: ProviderKind, baseUrl: String, apiKey: String): DomainResult<AiProviderConfig> {
        val existing = container.aiGatewayFacade.providers.value.firstOrNull()
        return try {
            val id = existing?.id ?: ProviderId("provider-${UUID.randomUUID()}")
            val config = AiProviderConfig.of(id, existing?.name ?: "我的 AI", kind, baseUrl, secretRef = existing?.secretRef ?: "provider:${id.value}", hasApiKey = apiKey.isNotBlank() || existing?.hasApiKey == true, enabled = true, updatedAtEpochMs = System.currentTimeMillis())
            container.aiGatewayFacade.saveProvider(config, if (apiKey.isBlank()) SecretUpdate.Keep else SecretUpdate.Set(SecretMaterial.of(apiKey)))
        } catch (failure: IllegalArgumentException) { validation("connection", failure.message ?: "连接配置无效") }
    }
    suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> = container.aiGatewayFacade.fetchModels(providerId).also { result -> if (result is DomainResult.Ok) mutableState.value = mutableState.value.copy(modelChoices = result.value) else if (result is DomainResult.Err) message(result.error.message) }
    suspend fun savePoolEntry(providerId: ProviderId, modelId: String, displayName: String, priority: Int, weight: Int, enabled: Boolean, overrideApiKey: String?, existingId: PoolEntryId? = null, sampling: SamplingConfig = SamplingConfig.of(), clearOverride: Boolean = false, capabilities: ModelCapabilities = existingId?.let { id -> container.aiGatewayFacade.poolEntries.value.firstOrNull { it.id == id }?.capabilities } ?: ModelCapabilities()): DomainResult<AiPoolEntry> {
        if (modelId.isBlank() || weight < 1 || priority < 0) return validation("pool", "模型名不能为空，优先级需非负且权重至少为 1")
        val poolId = existingId ?: PoolEntryId("pool-${UUID.randomUUID()}")
        val previousRef = existingId?.let { id -> container.aiGatewayFacade.poolEntries.value.firstOrNull { it.id == id }?.overrideSecretRef }
        val overrideRef = previousRef ?: overrideApiKey?.takeIf { it.isNotBlank() }?.let { "pool:${poolId.value}" }
        val entry = AiPoolEntry.of(poolId, providerId, modelId.trim(), displayName, priority, weight, enabled, overrideRef, if (clearOverride) false else overrideApiKey?.isNotBlank() ?: (existingId?.let { id -> container.aiGatewayFacade.poolEntries.value.firstOrNull { it.id == id }?.hasOverrideApiKey } ?: false), sampling, capabilities)
        val secretUpdate = when { clearOverride -> SecretUpdate.Clear; !overrideApiKey.isNullOrBlank() -> SecretUpdate.Set(SecretMaterial.of(overrideApiKey)); else -> SecretUpdate.Keep }
        return container.aiGatewayFacade.savePoolEntry(entry, secretUpdate).also { if (it is DomainResult.Err) message(it.error.message) }
    }
    suspend fun deletePoolEntry(id: PoolEntryId) = container.aiGatewayFacade.deletePoolEntry(id)
    suspend fun updateRouting(config: AiRoutingConfig): DomainResult<AiRoutingConfig> {
        val errors = linkedMapOf<String,String>()
        if (config.cooldownSeconds < 0) errors["cooldownSeconds"] = "需大于或等于 0"
        if (config.maxFailoverAttempts < 0) errors["maxFailoverAttempts"] = "需大于或等于 0"
        if (config.connectTimeoutMs <= 0) errors["connectTimeoutMs"] = "需大于 0"
        if (config.readTimeoutMs <= 0) errors["readTimeoutMs"] = "需大于 0"
        if (errors.isNotEmpty()) { mutableState.value = mutableState.value.copy(validationErrors = errors); return DomainResult.Err(DomainError.Validation("invalid_routing_config", errors.values.joinToString())) }
        val result = container.aiGatewayFacade.updateRoutingConfig(config)
        mutableState.value = mutableState.value.copy(validationErrors = (result as? DomainResult.Err)?.let { mapOf("routing" to it.error.message) }.orEmpty(), message = (result as? DomainResult.Ok)?.value?.toString())
        return result
    }
    suspend fun updateCapabilities(entry: AiPoolEntry, vision: Boolean?, pdf: Boolean?): DomainResult<AiPoolEntry> = container.aiGatewayFacade.savePoolEntry(
        AiPoolEntry.of(entry.id, entry.providerId, entry.modelId, entry.displayName, entry.priority, entry.weight, entry.enabled, entry.overrideSecretRef, entry.hasOverrideApiKey, entry.sampling, ModelCapabilities(vision, pdf)), SecretUpdate.Keep)
    suspend fun saveSpeech(config: SpeechConfig, apiKey: String): DomainResult<SpeechConfig> = container.speechFacade.saveConfig(config, when { apiKey.isNotBlank() -> SecretUpdate.Set(SecretMaterial.of(apiKey)); config.engine == TtsEngineKind.SYSTEM -> SecretUpdate.Clear; else -> SecretUpdate.Keep })
    suspend fun previewSpeech(text: String = "语音朗读测试") = container.speechFacade.preview(text)
    suspend fun refreshCatalog() = container.modelCatalogRegistry.refresh(force = true)
    suspend fun updateSampling(entry: AiPoolEntry, sampling: SamplingConfig): DomainResult<AiPoolEntry> = container.aiGatewayFacade.savePoolEntry(AiPoolEntry.of(entry.id, entry.providerId, entry.modelId, entry.displayName, entry.priority, entry.weight, entry.enabled, entry.overrideSecretRef, entry.hasOverrideApiKey, sampling, entry.capabilities))
    suspend fun saveHeaders(provider: AiProviderConfig, headers: Map<String,String>, sensitiveNames: Set<String>): DomainResult<AiProviderConfig> = container.aiGatewayFacade.saveProvider(AiProviderConfig.of(provider.id, provider.name, provider.kind, provider.baseUrl, provider.apiWireMode, headers, sensitiveNames, provider.secretRef, provider.hasApiKey, provider.enabled, System.currentTimeMillis()))
    suspend fun resolvePlan() = container.aiGatewayFacade.resolvePlanSummary(PlanResolveRequest())
    suspend fun diagnostics(providerId: ProviderId) = container.aiGatewayFacade.runDiagnostics(providerId)
    fun requestLogs(): List<RedactedRequestLog> = container.aiGatewayFacade.requestLogs.value
    private fun message(text: String) { mutableState.value = mutableState.value.copy(message = text) }
    private fun validation(field: String, text: String): DomainResult.Err { mutableState.value = mutableState.value.copy(validationErrors = mapOf(field to text), message = text); return DomainResult.Err(DomainError.Validation("invalid_$field", text)) }
}
