package com.stmini.core.model

import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonElement

interface CharacterFacade {
    val characters: StateFlow<List<CharacterSummary>>
    fun observeCharacter(id: CharacterId): Flow<CharacterDetail?>
    suspend fun listPage(page: PageRequest, query: String? = null): DomainResult<PageResult<CharacterSummary>>
    suspend fun getCharacter(id: CharacterId): DomainResult<CharacterDetail>
    suspend fun createCharacter(name: String, initialFields: Map<String, JsonElement> = emptyMap()): DomainResult<CharacterDetail>
    suspend fun importCard(bytes: ByteArray, fileName: String): DomainResult<CardImportResult>
    suspend fun exportCard(id: CharacterId, format: CardContainerFormat): DomainResult<ByteArray>
    suspend fun importCard(source: ByteSource, fileName: String): DomainResult<CardImportResult>
    suspend fun exportCard(id: CharacterId, format: CardContainerFormat, sink: ByteSink): DomainResult<Unit>
    suspend fun patchCharacter(id: CharacterId, patch: FieldPatch): DomainResult<CharacterDetail>
    suspend fun deleteCharacter(id: CharacterId): DomainResult<Unit>
    suspend fun getAvatarBytes(id: CharacterId): DomainResult<ByteArray?> = DomainResult.Ok(null)
    suspend fun setAvatarBytes(id: CharacterId, bytes: ByteArray?): DomainResult<CharacterDetail> =
        DomainResult.Err(DomainError.Validation("unsupported", "Avatar update unsupported"))
}

interface ResourceFacade {
    val worldbooks: StateFlow<List<WorldbookSummary>>
    val presets: StateFlow<List<PresetSummary>>
    val globalRegexScripts: StateFlow<List<RegexScriptSummary>>
    val quickReplySets: StateFlow<List<QuickReplySetSummary>>
    val personas: StateFlow<List<PersonaSummary>>
    val activeWorldbookState: StateFlow<ActiveWorldbookState>
    val activePresetId: StateFlow<PresetId?>

    suspend fun listWorldbooks(page: PageRequest): DomainResult<PageResult<WorldbookSummary>>
    suspend fun getWorldbook(id: WorldbookId): DomainResult<WorldbookDetail>
    suspend fun createWorldbook(name: String): DomainResult<WorldbookDetail>
    suspend fun importWorldbook(rawJson: String, nameHint: String? = null): DomainResult<WorldbookDetail>
    suspend fun exportWorldbook(id: WorldbookId): DomainResult<String>
    suspend fun patchWorldbook(id: WorldbookId, patch: FieldPatch): DomainResult<WorldbookDetail>
    suspend fun setGlobalWorldbookEnabled(id: WorldbookId, enabled: Boolean, baseRevision: Long): DomainResult<ActiveWorldbookState>
    suspend fun setCharacterWorldbookBindings(characterId: CharacterId, worldbookIds: List<WorldbookId>, baseRevision: Long): DomainResult<ActiveWorldbookState>
    suspend fun setChatWorldbookBindings(chatId: ChatId, worldbookIds: List<WorldbookId>, baseRevision: Long): DomainResult<ActiveWorldbookState>
    /** 通过 AssetTransactionRunner 在单事务内原子删除世界书本体并清理全局/角色/会话引用，任一步失败全量回滚 */
    suspend fun deleteWorldbook(id: WorldbookId): DomainResult<Unit>

    suspend fun listPresets(page: PageRequest): DomainResult<PageResult<PresetSummary>>
    suspend fun getPreset(id: PresetId): DomainResult<PresetDetail>
    suspend fun createPreset(name: String, kind: PresetKind): DomainResult<PresetDetail>
    suspend fun importPreset(rawJson: String, kind: PresetKind): DomainResult<PresetDetail>
    suspend fun exportPreset(id: PresetId): DomainResult<String>
    suspend fun patchPreset(id: PresetId, patch: FieldPatch): DomainResult<PresetDetail>
    suspend fun setActivePreset(id: PresetId?): DomainResult<Unit>
    suspend fun deletePreset(id: PresetId): DomainResult<Unit>

    suspend fun listGlobalRegex(page: PageRequest): DomainResult<PageResult<RegexScriptSummary>>
    suspend fun getGlobalRegex(id: RegexScriptId): DomainResult<RegexScriptDetail>
    suspend fun createGlobalRegex(name: String): DomainResult<RegexScriptDetail>
    suspend fun patchGlobalRegex(id: RegexScriptId, patch: FieldPatch): DomainResult<RegexScriptDetail>
    suspend fun deleteGlobalRegex(id: RegexScriptId): DomainResult<Unit>

    suspend fun listQuickReplySets(page: PageRequest): DomainResult<PageResult<QuickReplySetSummary>>
    suspend fun getQuickReplySet(id: QuickReplySetId): DomainResult<QuickReplySetDetail>
    suspend fun createQuickReplySet(name: String): DomainResult<QuickReplySetDetail>
    suspend fun importQuickReplySet(rawJson: String): DomainResult<QuickReplySetDetail>
    suspend fun exportQuickReplySet(id: QuickReplySetId): DomainResult<String>
    suspend fun patchQuickReplySet(id: QuickReplySetId, patch: FieldPatch): DomainResult<QuickReplySetDetail>
    suspend fun deleteQuickReplySet(id: QuickReplySetId): DomainResult<Unit>

    suspend fun listPersonas(page: PageRequest): DomainResult<PageResult<PersonaSummary>>
    suspend fun getPersona(id: PersonaId): DomainResult<PersonaDetail>
    suspend fun createPersona(name: String): DomainResult<PersonaDetail>
    suspend fun patchPersona(id: PersonaId, patch: FieldPatch): DomainResult<PersonaDetail>
    suspend fun deletePersona(id: PersonaId): DomainResult<Unit>
}

interface GroupFacade {
    val groups: StateFlow<List<GroupSummary>>
    suspend fun listGroups(page: PageRequest): DomainResult<PageResult<GroupSummary>>
    suspend fun getGroup(id: GroupId): DomainResult<GroupDetail>
    suspend fun createGroup(name: String, memberIds: List<CharacterId>, strategy: GroupActivationStrategy = GroupActivationStrategy.NATURAL): DomainResult<GroupDetail>
    suspend fun patchGroup(id: GroupId, patch: FieldPatch): DomainResult<GroupDetail>
    suspend fun setGroupMembers(id: GroupId, baseRevision: Long, memberIds: List<CharacterId>, disabledMemberIds: Set<CharacterId> = emptySet()): DomainResult<GroupDetail>
    suspend fun deleteGroup(id: GroupId): DomainResult<Unit>
}

interface AiGatewayFacade {
    val providers: StateFlow<List<AiProviderConfig>>
    val poolEntries: StateFlow<List<AiPoolEntry>>
    val routingConfig: StateFlow<AiRoutingConfig>
    val requestLogs: StateFlow<List<RedactedRequestLog>>
    suspend fun saveProvider(config: AiProviderConfig, secretUpdate: SecretUpdate = SecretUpdate.Keep): DomainResult<AiProviderConfig>
    suspend fun deleteProvider(id: ProviderId, forceDetach: Boolean = false): DomainResult<Unit>
    suspend fun savePoolEntry(entry: AiPoolEntry, overrideSecretUpdate: SecretUpdate = SecretUpdate.Keep): DomainResult<AiPoolEntry>
    suspend fun deletePoolEntry(id: PoolEntryId): DomainResult<Unit>
    suspend fun updateRoutingConfig(config: AiRoutingConfig): DomainResult<AiRoutingConfig>
    suspend fun listRequestLogs(page: PageRequest): DomainResult<PageResult<RedactedRequestLog>>
    suspend fun clearRequestLogs(): DomainResult<Unit>
    suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>>
    suspend fun runDiagnostics(providerId: ProviderId, modelId: String? = null): DomainResult<ConnectivityDiagnosticReport>
    suspend fun resolvePlanSummary(request: PlanResolveRequest): DomainResult<GenerationPlanSummary>
}

sealed interface GenerationStreamSnapshot {
    data object Idle : GenerationStreamSnapshot
    data class Streaming(val requestId: String, val chatId: ChatId, val accumulatedText: String, val accumulatedThinking: String) : GenerationStreamSnapshot
}

sealed interface GenerationStreamLifecycle {
    data class Completed(val requestId: String, val chatId: ChatId, val messageId: MessageId) : GenerationStreamLifecycle
    data class Failed(val requestId: String, val chatId: ChatId, val error: DomainError) : GenerationStreamLifecycle
    data class Cancelled(val requestId: String, val chatId: ChatId) : GenerationStreamLifecycle
}

sealed interface GenerationStreamState {
    data object Idle : GenerationStreamState
    data class Streaming(val requestId: String, val chatId: ChatId, val accumulatedText: String, val accumulatedThinking: String) : GenerationStreamState
    data class Completed(val requestId: String, val chatId: ChatId, val messageId: MessageId) : GenerationStreamState
    data class Failed(val requestId: String, val chatId: ChatId, val error: DomainError) : GenerationStreamState
    data class Cancelled(val requestId: String, val chatId: ChatId) : GenerationStreamState
}

sealed interface ChatUiEvent {
    data class GenerationStarted(val requestId: String, val chatId: ChatId) : ChatUiEvent
    data class GenerationCompleted(val requestId: String, val chatId: ChatId, val messageId: MessageId) : ChatUiEvent
    data class GenerationFailed(val requestId: String, val chatId: ChatId, val error: DomainError) : ChatUiEvent
    data class GenerationCancelled(val requestId: String, val chatId: ChatId) : ChatUiEvent
}

class PromptPreviewSnapshot private constructor(
    val chatId: ChatId,
    val systemMessages: List<LlmMessage>,
    val conversationMessages: List<LlmMessage>,
    val activeWorldbookIds: List<WorldbookId>,
    val estimatedTokens: Int,
    val itemized: PromptItemizedSummary? = null,
) {
    companion object {
        fun of(
            chatId: ChatId,
            systemMessages: List<LlmMessage>,
            conversationMessages: List<LlmMessage>,
            activeWorldbookIds: List<WorldbookId>,
            estimatedTokens: Int,
            itemized: PromptItemizedSummary? = null,
        ) = PromptPreviewSnapshot(
            chatId, freezeList(systemMessages), freezeList(conversationMessages),
            freezeList(activeWorldbookIds), estimatedTokens, itemized,
        )
    }
}


interface ChatFacade {
    val sessions: StateFlow<List<ChatSessionSummary>>
    val activeSession: StateFlow<ChatSessionSnapshot?>
    val streamState: StateFlow<GenerationStreamState>
    val events: SharedFlow<ChatUiEvent>
    suspend fun listSessions(page: PageRequest, characterId: CharacterId? = null, groupId: GroupId? = null): DomainResult<PageResult<ChatSessionSummary>>
    suspend fun createSession(characterId: CharacterId, title: String? = null): DomainResult<ChatSessionSnapshot>
    suspend fun createGroupSession(groupId: GroupId, title: String? = null): DomainResult<ChatSessionSnapshot>
    suspend fun openSession(chatId: ChatId): DomainResult<ChatSessionSnapshot>
    suspend fun deleteSession(chatId: ChatId): DomainResult<Unit>
    suspend fun sendUserMessage(chatId: ChatId, text: String, clientMessageId: String): DomainResult<MessageId>
    suspend fun sendUserMessage(chatId: ChatId, text: String, clientMessageId: String, attachments: List<PendingUserAttachment>): DomainResult<MessageId> = sendUserMessage(chatId, text, clientMessageId)
    suspend fun regenerate(chatId: ChatId, messageId: MessageId? = null): DomainResult<Unit>
    suspend fun swipeMessage(chatId: ChatId, messageId: MessageId, swipeIndex: Int): DomainResult<Unit>
    suspend fun deleteSwipe(chatId: ChatId, messageId: MessageId, swipeIndex: Int): DomainResult<Unit> =
        DomainResult.Err(DomainError.Validation("unsupported", "Swipe deletion is not supported"))
    suspend fun editMessage(chatId: ChatId, messageId: MessageId, baseRevision: Long, newText: String): DomainResult<Unit>
    suspend fun deleteMessage(chatId: ChatId, messageId: MessageId): DomainResult<Unit>
    suspend fun forkBranch(chatId: ChatId, fromMessageId: MessageId, title: String? = null): DomainResult<ChatSessionSnapshot>
    suspend fun triggerGroupTurn(chatId: ChatId, forcedSpeakerId: CharacterId? = null): DomainResult<Unit>
    /** 严格乐观并发：要求 baseRevision == current.revision，否则返回 Conflict */
    suspend fun bindSessionResources(chatId: ChatId, baseRevision: Long, personaId: OptionalField<PersonaId?> = OptionalField.Unset, worldbookIds: OptionalField<List<WorldbookId>> = OptionalField.Unset): DomainResult<ChatSessionSnapshot>
    suspend fun cancelGeneration(chatId: ChatId): DomainResult<Unit>
    suspend fun previewPrompt(chatId: ChatId, draftInput: String? = null): DomainResult<PromptPreviewSnapshot>
    /** Resolves the effective Author's Note (chat override > card depth_prompt > global default). */
    suspend fun getEffectiveAuthorsNote(chatId: ChatId): DomainResult<AuthorsNoteConfig> =
        DomainResult.Err(DomainError.Validation("unsupported", "Author's Note resolution is not supported"))
    /** Saves or clears (config == null) the per-chat Author's Note override with optimistic revision checking. */
    suspend fun updateAuthorsNote(chatId: ChatId, baseRevision: Long, config: AuthorsNoteConfig?): DomainResult<ChatSessionSnapshot> =
        DomainResult.Err(DomainError.Validation("unsupported", "Author's Note update is not supported"))
    /** Applies SillyTavern's markdown/display regex pipeline without mutating persisted chat text. */
    suspend fun renderMessagesForDisplay(chatId: ChatId): DomainResult<Map<MessageId, String>>
}

class ExtensionApprovalRequest private constructor(
    val requestId: String, val frameId: String, val runtimeId: String, val capability: String, val summary: String,
    val createdAtEpochMs: Long, val scopeEpoch: Long, val status: ExtensionApprovalStatus,
    val revision: Long, val persist: Boolean, val resolvedAtEpochMs: Long?,
) {
    private fun transition(next: ExtensionApprovalStatus, persist: Boolean, resolvedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> {
        if (status != ExtensionApprovalStatus.PENDING) return DomainResult.Err(
            DomainError.Conflict.of("extension_approval", requestId, setOf("status", "revision"), "Approval request is already resolved"))
        return DomainResult.Ok(ExtensionApprovalRequest(requestId, frameId, runtimeId, capability, summary, createdAtEpochMs,
            scopeEpoch, next, revision + 1, persist, resolvedAtEpochMs))
    }
    fun approve(persist: Boolean, resolvedAtEpochMs: Long) = transition(ExtensionApprovalStatus.APPROVED, persist, resolvedAtEpochMs)
    fun deny(resolvedAtEpochMs: Long) = transition(ExtensionApprovalStatus.DENIED, false, resolvedAtEpochMs)
    fun expire(resolvedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> {
        if (status != ExtensionApprovalStatus.PENDING && !(status == ExtensionApprovalStatus.APPROVED && !persist)) {
            return DomainResult.Err(DomainError.Conflict.of("extension_approval", requestId,
                setOf("status", "revision"), "Only pending or non-persisted approvals can expire"))
        }
        return DomainResult.Ok(ExtensionApprovalRequest(requestId, frameId, runtimeId, capability, summary, createdAtEpochMs,
            scopeEpoch, ExtensionApprovalStatus.EXPIRED, revision + 1, false, resolvedAtEpochMs))
    }
    fun revokePersistedGrant(resolvedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> {
        if (status != ExtensionApprovalStatus.APPROVED || !persist) return DomainResult.Err(
            DomainError.Conflict.of("extension_approval", requestId, setOf("status", "revision"), "Approval is not a persisted grant"))
        return DomainResult.Ok(ExtensionApprovalRequest(requestId, frameId, runtimeId, capability, summary, createdAtEpochMs,
            scopeEpoch, ExtensionApprovalStatus.EXPIRED, revision + 1, false, resolvedAtEpochMs))
    }
    /** Consumes a persist=false approval exactly once. */
    fun consume(resolvedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> {
        if (status != ExtensionApprovalStatus.APPROVED || persist) return DomainResult.Err(
            DomainError.Conflict.of("extension_approval", requestId, setOf("status", "revision"), "Approval is not a one-time grant"))
        return DomainResult.Ok(ExtensionApprovalRequest(requestId, frameId, runtimeId, capability, summary, createdAtEpochMs,
            scopeEpoch, ExtensionApprovalStatus.EXPIRED, revision + 1, false, resolvedAtEpochMs))
    }
    companion object {
        fun createPending(requestId: String, frameId: String, capability: String, summary: String,
                          createdAtEpochMs: Long, scopeEpoch: Long = 0, runtimeId: String = "default"): ExtensionApprovalRequest {
            require(requestId.isNotBlank() && frameId.isNotBlank() && capability.isNotBlank() && runtimeId.isNotBlank())
            return ExtensionApprovalRequest(requestId, frameId, runtimeId, capability, summary, createdAtEpochMs,
                scopeEpoch, ExtensionApprovalStatus.PENDING, 1, false, null)
        }
    }
}
enum class ExtensionApprovalStatus { PENDING, APPROVED, DENIED, EXPIRED }
data class ExtensionRuntimeSnapshot(val activeFrameCount: Int, val securityPolicy: BridgeSecurityPolicy, val settings: RawJsonDocument)

interface ExtensionFacade {
    val runtimeState: StateFlow<ExtensionRuntimeSnapshot>
    val pendingApprovals: StateFlow<List<ExtensionApprovalRequest>>
    val bridgePort: WebViewBridgePort
    suspend fun updateSettings(patch: FieldPatch): DomainResult<ExtensionRuntimeSnapshot>
    suspend fun updateSettings(patch: FieldPatch, expectedRevision: Long?): DomainResult<ExtensionRuntimeSnapshot> = updateSettings(patch)
    suspend fun resolveApproval(requestId: String, allow: Boolean, persist: Boolean = false): DomainResult<Unit> {
        val request = pendingApprovals.value.firstOrNull { it.requestId == requestId }
            ?: return DomainResult.Err(DomainError.NotFound("extension_approval", requestId, "Approval request was not found"))
        return resolveApproval(requestId, allow, persist, request.revision)
    }
    /** Implementations must check this revision atomically with the state transition. */
    suspend fun resolveApproval(requestId: String, allow: Boolean, persist: Boolean, expectedRevision: Long): DomainResult<Unit>
    suspend fun updateBridgeSecurityPolicy(policy: BridgeSecurityPolicy): DomainResult<BridgeSecurityPolicy>
    suspend fun updateBridgeSecurityPolicy(policy: BridgeSecurityPolicy, expectedRevision: Long?): DomainResult<BridgeSecurityPolicy> = updateBridgeSecurityPolicy(policy)
}

data class MemoryEntrySummary(val id: String, val scopeId: String, val summary: String, val updatedAtEpochMs: Long)
data class MemoryRecallHit(val entryId: String, val score: Double, val snippet: String)
data class CompactionReport(val scopeId: String, val compactedCount: Int, val createdEntryId: String?)
data class MemoryCenterSnapshot(val totalEntries: Int, val embeddingEnabled: Boolean, val config: RawJsonDocument)

interface MemoryFacade : RecallMemoryFacade {
    val summary: StateFlow<MemoryCenterSnapshot>
    suspend fun listMemories(scopeId: String, page: PageRequest): DomainResult<PageResult<MemoryEntrySummary>>
    suspend fun previewRecall(scopeId: String, query: String, topK: Int = 8): DomainResult<List<MemoryRecallHit>>
    suspend fun triggerCompaction(scopeId: String): DomainResult<CompactionReport>
    suspend fun deleteMemory(entryId: String): DomainResult<Unit>
    suspend fun updateMemoryConfig(patch: FieldPatch): DomainResult<MemoryCenterSnapshot>

    /** Batch backfills floor summaries for a chat in bounded sequential chunks. */
    suspend fun backfillSummaries(
        chatId: ChatId,
        messages: List<ChatMessage>,
        batchSize: Int = 6,
        forceReDistill: Boolean = false,
        onProgress: suspend (BatchBackfillProgress) -> Unit = {},
    ): DomainResult<BatchBackfillResult>

    /** Floor-anchored inline summaries derived from chat-scoped recall atoms. */
    suspend fun floorSummaries(chatId: ChatId, page: PageRequest = PageRequest(limit = 200)): DomainResult<List<FloorInlineSummary>>

    /** Structured entity view over recall atoms grouped by category. */
    suspend fun structuredEntities(scopeKind: MemoryScopeKind, scopeId: String, page: PageRequest = PageRequest(limit = 200)): DomainResult<Map<MemoryEntityCategory, List<MemoryStructuredEntity>>>
}

interface RecallMemoryFacade {
    suspend fun listRecallAtoms(scopeKind: MemoryScopeKind, scopeId: String, page: PageRequest): DomainResult<PageResult<RecallAtom>>
    suspend fun saveRecallAtom(atom: RecallAtom, expectedRevision: Long? = null): DomainResult<RecallAtom>
    suspend fun deleteRecallAtom(atomId: String, expectedRevision: Long? = null): DomainResult<Unit>
    suspend fun getRecallProfile(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<RecallProfile>
    suspend fun saveRecallProfile(profile: RecallProfile, expectedRevision: Long? = null): DomainResult<RecallProfile>
    suspend fun getMemoryCheckpoint(chatId: ChatId): DomainResult<MemoryCheckpoint?>
    suspend fun distillMemories(chatId: ChatId, throughMessageId: MessageId? = null): DomainResult<MemoryCheckpoint>
}
