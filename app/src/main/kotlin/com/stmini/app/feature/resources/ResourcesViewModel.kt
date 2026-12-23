package com.stmini.app.feature.resources

import android.net.Uri
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.jsonObject

data class ResourcesUiState(val output: String = "", val query: String = "", val script: String = "", val error: String? = null)
sealed interface ResourcesEffect { data class Message(val text: String): ResourcesEffect }
class ResourcesViewModel(private val container: StminiAppContainer) {
    private val mutableState = MutableStateFlow(ResourcesUiState())
    val state = mutableState.asStateFlow()
    private val mutableEffects = MutableSharedFlow<ResourcesEffect>(extraBufferCapacity = 8)
    val effects = mutableEffects.asSharedFlow()
    fun setQuery(query: String) { mutableState.value = mutableState.value.copy(query = query) }
    fun setScript(script: String) { mutableState.value = mutableState.value.copy(script = script) }
    suspend fun setWorldbookEnabled(id: WorldbookId, enabled: Boolean): DomainResult<ActiveWorldbookState> {
        val baseRevision = container.resourceFacade.activeWorldbookState.value.revision
        return container.resourceFacade.setGlobalWorldbookEnabled(id, enabled, baseRevision).also { report(it) }
    }
    suspend fun importWorldbook(uri: Uri) = container.safAssetTransferCoordinator.importWorldbook(uri).also { report(it) }
    suspend fun exportWorldbook(id: WorldbookId, uri: Uri) = container.safAssetTransferCoordinator.exportWorldbook(id, uri).also { report(it) }
    suspend fun importPreset(uri: Uri, kind: PresetKind) = container.safAssetTransferCoordinator.importPreset(uri, kind).also { report(it) }
    suspend fun exportPreset(id: PresetId, uri: Uri) = container.safAssetTransferCoordinator.exportPreset(id, uri).also { report(it) }
    suspend fun importQuickReply(uri: Uri) = container.safAssetTransferCoordinator.importQuickReplySet(uri).also { report(it) }
    suspend fun exportQuickReply(id: QuickReplySetId, uri: Uri) = container.safAssetTransferCoordinator.exportQuickReplySet(id, uri).also { report(it) }
    suspend fun recall(query: String): DomainResult<List<MemoryRecallHit>> = container.memoryFacade.previewRecall("global", query).also { report(it) }
    suspend fun loadAtoms(): DomainResult<PageResult<RecallAtom>> = container.memoryFacade.listRecallAtoms(MemoryScopeKind.GLOBAL, "global", PageRequest()).also { report(it) }
    suspend fun loadProfile(): DomainResult<RecallProfile> = container.memoryFacade.getRecallProfile(MemoryScopeKind.GLOBAL, "global").also { report(it) }
    suspend fun loadCheckpoint(chatId: ChatId): DomainResult<MemoryCheckpoint?> = container.memoryFacade.getMemoryCheckpoint(chatId).also { report(it) }
    suspend fun compact(): DomainResult<CompactionReport> = container.memoryFacade.triggerCompaction("global").also { report(it) }
    suspend fun distill(chatId: ChatId): DomainResult<MemoryCheckpoint> = container.memoryFacade.distillMemories(chatId).also { report(it) }
    suspend fun toggleExternalHttps(enabled: Boolean): DomainResult<BridgeSecurityPolicy> = container.extensionFacade.updateBridgeSecurityPolicy(container.extensionFacade.runtimeState.value.securityPolicy.withAllowExternalHttps(enabled)).also { report(it) }
    suspend fun rebuildSandbox() = container.webViewHostCoordinator.requestRebuild("resources_manual_epoch_revoke")
    suspend fun executeScript(source: String): DomainResult<ScriptExecutionResult> = container.stscriptExecutor.execute(source).also { report(it) }
    suspend fun createRegex(name: String) = container.resourceFacade.createGlobalRegex(name).also { report(it) }
    suspend fun patchRegex(id: RegexScriptId, patch: FieldPatch) = container.resourceFacade.patchGlobalRegex(id, patch).also { report(it) }
    suspend fun deleteRegex(id: RegexScriptId) = container.resourceFacade.deleteGlobalRegex(id).also { report(it) }
    suspend fun renameRegex(id: RegexScriptId, name: String): DomainResult<RegexScriptDetail> = patchNamedRegex(id, name)
    private suspend fun patchNamedRegex(id: RegexScriptId, name: String): DomainResult<RegexScriptDetail> {
        val result = container.resourceFacade.getGlobalRegex(id)
        if (result is DomainResult.Err) return result
        val detail = (result as DomainResult.Ok).value
        val current = detail.rawDocument.root.jsonObject["name"] ?: kotlinx.serialization.json.JsonPrimitive(detail.summary.name)
        return container.resourceFacade.patchGlobalRegex(id, FieldPatch.of(detail.summary.revision, listOf(FieldPatchOp.of(listOf("name"), PatchExpected.Present.of(current), PatchValue.Set.of(kotlinx.serialization.json.JsonPrimitive(name)))))).also { report(it) }
    }
    suspend fun setRegexDisabled(id: RegexScriptId, disabled: Boolean): DomainResult<RegexScriptDetail> {
        val current = container.resourceFacade.getGlobalRegex(id)
        if (current is DomainResult.Err) return current
        val detail = (current as DomainResult.Ok).value
        val currentValue = detail.rawDocument.root.jsonObject["disabled"] ?: kotlinx.serialization.json.JsonPrimitive(detail.summary.disabled)
        val patch = FieldPatch.of(detail.summary.revision, listOf(FieldPatchOp.of(listOf("disabled"), PatchExpected.Present.of(currentValue), PatchValue.Set.of(kotlinx.serialization.json.JsonPrimitive(disabled)))))
        return container.resourceFacade.patchGlobalRegex(id, patch).also { report(it) }
    }
    suspend fun createQuickReply(name: String) = container.resourceFacade.createQuickReplySet(name).also { report(it) }
    suspend fun deleteQuickReply(id: QuickReplySetId) = container.resourceFacade.deleteQuickReplySet(id).also { report(it) }
    suspend fun createWorldbook(name: String) = container.resourceFacade.createWorldbook(name).also { report(it) }
    suspend fun deleteWorldbook(id: WorldbookId) = container.resourceFacade.deleteWorldbook(id).also { report(it) }
    suspend fun createPreset(name: String) = container.resourceFacade.createPreset(name, PresetKind.OPENAI).also { report(it) }
    suspend fun activatePreset(id: PresetId) = container.resourceFacade.setActivePreset(id).also { report(it) }
    suspend fun deletePreset(id: PresetId) = container.resourceFacade.deletePreset(id).also { report(it) }
    suspend fun createPersona(name: String) = container.resourceFacade.createPersona(name).also { report(it) }
    suspend fun patchPersona(id: PersonaId, patch: FieldPatch) = container.resourceFacade.patchPersona(id, patch).also { report(it) }
    suspend fun renamePersona(id: PersonaId, name: String): DomainResult<PersonaDetail> {
        val result = container.resourceFacade.getPersona(id)
        if (result is DomainResult.Err) return result
        val detail = (result as DomainResult.Ok).value
        val current = detail.rawDocument.root.jsonObject["name"] ?: kotlinx.serialization.json.JsonPrimitive(detail.summary.name)
        return container.resourceFacade.patchPersona(id, FieldPatch.of(detail.summary.revision, listOf(FieldPatchOp.of(listOf("name"), PatchExpected.Present.of(current), PatchValue.Set.of(kotlinx.serialization.json.JsonPrimitive(name)))))).also { report(it) }
    }
    suspend fun setPersonaDefault(id: PersonaId, enabled: Boolean): DomainResult<PersonaDetail> {
        if (enabled) for (persona in container.resourceFacade.personas.value.filter { it.isDefault && it.id != id }) {
            val detailResult = container.resourceFacade.getPersona(persona.id)
            if (detailResult is DomainResult.Ok) {
                val detail = detailResult.value
                val raw = detail.rawDocument.root.jsonObject["isDefault"] ?: kotlinx.serialization.json.JsonPrimitive(true)
                val cleared = container.resourceFacade.patchPersona(persona.id, FieldPatch.of(detail.summary.revision, listOf(FieldPatchOp.of(listOf("isDefault"), PatchExpected.Present.of(raw), PatchValue.Set.of(kotlinx.serialization.json.JsonPrimitive(false))))))
                if (cleared is DomainResult.Err) return cleared
            }
        }
        val current = container.resourceFacade.getPersona(id)
        if (current is DomainResult.Err) return current
        val detail = (current as DomainResult.Ok).value
        if (detail.summary.isDefault == enabled) return DomainResult.Ok(detail)
        val currentValue = detail.rawDocument.root.jsonObject["isDefault"]
        val expected = currentValue?.let(PatchExpected.Present::of) ?: PatchExpected.Absent()
        val patch = FieldPatch.of(detail.summary.revision, listOf(FieldPatchOp.of(listOf("isDefault"), expected, PatchValue.Set.of(kotlinx.serialization.json.JsonPrimitive(enabled)))))
        return container.resourceFacade.patchPersona(id, patch).also { report(it) }
    }
    suspend fun deletePersona(id: PersonaId) = container.resourceFacade.deletePersona(id).also { report(it) }
    private fun report(result: DomainResult<*>) { mutableState.value = when (result) { is DomainResult.Ok -> mutableState.value.copy(output = result.value.toString(), error = null); is DomainResult.Err -> mutableState.value.copy(error = result.error.message) } }
}
