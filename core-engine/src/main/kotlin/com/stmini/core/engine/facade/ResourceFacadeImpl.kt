package com.stmini.core.engine.facade

import com.stmini.core.model.*
import kotlinx.coroutines.flow.StateFlow

class ResourceFacadeImpl(
    private val worldbookRepository: WorldbookRepository,
    private val presetRepository: PresetRepository,
    private val regexRepository: RegexRepository,
    private val quickReplyRepository: QuickReplyRepository,
    private val personaRepository: PersonaRepository,
    private val settingsRepository: SettingsRepository,
    private val transactionRunner: AssetTransactionRunner,
) : ResourceFacade {
    override val worldbooks: StateFlow<List<WorldbookSummary>> = worldbookRepository.worldbooks
    override val presets: StateFlow<List<PresetSummary>> = presetRepository.presets
    override val globalRegexScripts: StateFlow<List<RegexScriptSummary>> = regexRepository.globalScripts
    override val quickReplySets: StateFlow<List<QuickReplySetSummary>> = quickReplyRepository.sets
    override val personas: StateFlow<List<PersonaSummary>> = personaRepository.personas
    override val activeWorldbookState: StateFlow<ActiveWorldbookState> = settingsRepository.activeWorldbookState
    override val activePresetId: StateFlow<PresetId?> = settingsRepository.activePresetId

    override suspend fun listWorldbooks(page: PageRequest) = worldbookRepository.listPage(page)
    override suspend fun getWorldbook(id: WorldbookId) = worldbookRepository.get(id)
    override suspend fun createWorldbook(name: String) = worldbookRepository.create(name)
    override suspend fun importWorldbook(rawJson: String, nameHint: String?) = worldbookRepository.importJson(rawJson, nameHint)
    override suspend fun exportWorldbook(id: WorldbookId) = worldbookRepository.exportJson(id)
    override suspend fun patchWorldbook(id: WorldbookId, patch: FieldPatch) = worldbookRepository.patch(id, patch)
    override suspend fun setGlobalWorldbookEnabled(id: WorldbookId, enabled: Boolean, baseRevision: Long) = settingsRepository.setGlobalWorldbookEnabled(id, enabled, baseRevision)
    override suspend fun setCharacterWorldbookBindings(characterId: CharacterId, worldbookIds: List<WorldbookId>, baseRevision: Long) = settingsRepository.setCharacterWorldbookBindings(characterId, worldbookIds, baseRevision)
    override suspend fun setChatWorldbookBindings(chatId: ChatId, worldbookIds: List<WorldbookId>, baseRevision: Long) = settingsRepository.setChatWorldbookBindings(chatId, worldbookIds, baseRevision)
    override suspend fun deleteWorldbook(id: WorldbookId): DomainResult<Unit> = transactionRunner.inTransaction {
        when (val deleted = worldbookRepository.delete(id)) {
            is DomainResult.Err -> deleted
            is DomainResult.Ok -> when (val references = settingsRepository.removeWorldbookReferences(id)) {
                is DomainResult.Err -> references
                is DomainResult.Ok -> DomainResult.Ok(Unit)
            }
        }
    }

    override suspend fun listPresets(page: PageRequest) = presetRepository.listPage(page)
    override suspend fun getPreset(id: PresetId) = presetRepository.get(id)
    override suspend fun createPreset(name: String, kind: PresetKind) = presetRepository.create(name, kind)
    override suspend fun importPreset(rawJson: String, kind: PresetKind) = presetRepository.importJson(rawJson, kind)
    override suspend fun exportPreset(id: PresetId) = presetRepository.exportJson(id)
    override suspend fun patchPreset(id: PresetId, patch: FieldPatch) = presetRepository.patch(id, patch)
    override suspend fun setActivePreset(id: PresetId?) = settingsRepository.setActivePreset(id)
    override suspend fun deletePreset(id: PresetId) = presetRepository.delete(id)

    override suspend fun listGlobalRegex(page: PageRequest) = regexRepository.listPage(page)
    override suspend fun getGlobalRegex(id: RegexScriptId) = regexRepository.get(id)
    override suspend fun createGlobalRegex(name: String) = regexRepository.create(name)
    override suspend fun patchGlobalRegex(id: RegexScriptId, patch: FieldPatch) = regexRepository.patch(id, patch)
    override suspend fun deleteGlobalRegex(id: RegexScriptId) = regexRepository.delete(id)

    override suspend fun listQuickReplySets(page: PageRequest) = quickReplyRepository.listPage(page)
    override suspend fun getQuickReplySet(id: QuickReplySetId) = quickReplyRepository.get(id)
    override suspend fun createQuickReplySet(name: String) = quickReplyRepository.create(name)
    override suspend fun importQuickReplySet(rawJson: String) = quickReplyRepository.importJson(rawJson)
    override suspend fun exportQuickReplySet(id: QuickReplySetId) = quickReplyRepository.exportJson(id)
    override suspend fun patchQuickReplySet(id: QuickReplySetId, patch: FieldPatch) = quickReplyRepository.patch(id, patch)
    override suspend fun deleteQuickReplySet(id: QuickReplySetId) = quickReplyRepository.delete(id)

    override suspend fun listPersonas(page: PageRequest) = personaRepository.listPage(page)
    override suspend fun getPersona(id: PersonaId) = personaRepository.get(id)
    override suspend fun createPersona(name: String) = personaRepository.create(name)
    override suspend fun patchPersona(id: PersonaId, patch: FieldPatch) = personaRepository.patch(id, patch)
    override suspend fun deletePersona(id: PersonaId) = personaRepository.delete(id)
}
