package com.stmini.core.model

import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonElement

interface Clock { fun nowEpochMs(): Long }
interface IdGenerator { fun nextId(prefix: String): String; fun nextToken(bytes: Int = 32): String }
interface SecretStore {
    suspend fun get(ref: String): SecretMaterial?
    suspend fun put(ref: String, secret: SecretMaterial)
    suspend fun delete(ref: String)
    suspend fun has(ref: String): Boolean
}

/** Small runtime-owned persistence boundary. Implementations may use files or another durable store. */
interface RuntimeStatePersistencePort {
    suspend fun load(key: String): ByteArray?
    suspend fun save(key: String, bytes: ByteArray)
    suspend fun delete(key: String)
}

interface AssetTransactionRunner {
    suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>): DomainResult<T>
}

interface CharacterRepository {
    val characters: StateFlow<List<CharacterSummary>>
    fun observe(id: CharacterId): Flow<CharacterDetail?>
    suspend fun listPage(page: PageRequest, query: String? = null): DomainResult<PageResult<CharacterSummary>>
    suspend fun get(id: CharacterId): DomainResult<CharacterDetail>
    suspend fun create(name: String, initialFields: Map<String, JsonElement>): DomainResult<CharacterDetail>
    suspend fun importBytes(bytes: ByteArray, fileName: String): DomainResult<CardImportResult>
    suspend fun importBytes(source: ByteSource, fileName: String): DomainResult<CardImportResult>
    suspend fun exportBytes(id: CharacterId, format: CardContainerFormat): DomainResult<ByteArray>
    suspend fun exportBytes(id: CharacterId, format: CardContainerFormat, sink: ByteSink): DomainResult<Unit>
    suspend fun patch(id: CharacterId, patch: FieldPatch): DomainResult<CharacterDetail>
    suspend fun delete(id: CharacterId): DomainResult<Unit>
    suspend fun getAvatarBytes(id: CharacterId): DomainResult<ByteArray?> = DomainResult.Ok(null)
    suspend fun setAvatarBytes(id: CharacterId, bytes: ByteArray?): DomainResult<CharacterDetail> =
        DomainResult.Err(DomainError.Validation("unsupported", "Avatar update unsupported"))
}

interface WorldbookRepository {
    val worldbooks: StateFlow<List<WorldbookSummary>>
    suspend fun listPage(page: PageRequest): DomainResult<PageResult<WorldbookSummary>>
    suspend fun get(id: WorldbookId): DomainResult<WorldbookDetail>
    suspend fun create(name: String): DomainResult<WorldbookDetail>
    suspend fun importJson(rawJson: String, nameHint: String? = null): DomainResult<WorldbookDetail>
    suspend fun exportJson(id: WorldbookId): DomainResult<String>
    suspend fun patch(id: WorldbookId, patch: FieldPatch): DomainResult<WorldbookDetail>
    suspend fun delete(id: WorldbookId): DomainResult<Unit>
}

interface PresetRepository {
    val presets: StateFlow<List<PresetSummary>>
    suspend fun listPage(page: PageRequest): DomainResult<PageResult<PresetSummary>>
    suspend fun get(id: PresetId): DomainResult<PresetDetail>
    suspend fun create(name: String, kind: PresetKind): DomainResult<PresetDetail>
    suspend fun importJson(rawJson: String, kind: PresetKind): DomainResult<PresetDetail>
    suspend fun exportJson(id: PresetId): DomainResult<String>
    suspend fun patch(id: PresetId, patch: FieldPatch): DomainResult<PresetDetail>
    suspend fun delete(id: PresetId): DomainResult<Unit>
}

interface RegexRepository {
    val globalScripts: StateFlow<List<RegexScriptSummary>>
    suspend fun listPage(page: PageRequest): DomainResult<PageResult<RegexScriptSummary>>
    suspend fun get(id: RegexScriptId): DomainResult<RegexScriptDetail>
    suspend fun create(name: String): DomainResult<RegexScriptDetail>
    suspend fun patch(id: RegexScriptId, patch: FieldPatch): DomainResult<RegexScriptDetail>
    suspend fun delete(id: RegexScriptId): DomainResult<Unit>
}

interface QuickReplyRepository {
    val sets: StateFlow<List<QuickReplySetSummary>>
    suspend fun listPage(page: PageRequest): DomainResult<PageResult<QuickReplySetSummary>>
    suspend fun get(id: QuickReplySetId): DomainResult<QuickReplySetDetail>
    suspend fun create(name: String): DomainResult<QuickReplySetDetail>
    suspend fun importJson(rawJson: String): DomainResult<QuickReplySetDetail>
    suspend fun exportJson(id: QuickReplySetId): DomainResult<String>
    suspend fun patch(id: QuickReplySetId, patch: FieldPatch): DomainResult<QuickReplySetDetail>
    suspend fun delete(id: QuickReplySetId): DomainResult<Unit>
}

interface PersonaRepository {
    val personas: StateFlow<List<PersonaSummary>>
    suspend fun listPage(page: PageRequest): DomainResult<PageResult<PersonaSummary>>
    suspend fun get(id: PersonaId): DomainResult<PersonaDetail>
    suspend fun create(name: String): DomainResult<PersonaDetail>
    suspend fun patch(id: PersonaId, patch: FieldPatch): DomainResult<PersonaDetail>
    suspend fun delete(id: PersonaId): DomainResult<Unit>
}

interface GroupRepository {
    val groups: StateFlow<List<GroupSummary>>
    suspend fun listPage(page: PageRequest): DomainResult<PageResult<GroupSummary>>
    suspend fun get(id: GroupId): DomainResult<GroupDetail>
    suspend fun create(name: String, memberIds: List<CharacterId>, strategy: GroupActivationStrategy): DomainResult<GroupDetail>
    suspend fun patch(id: GroupId, patch: FieldPatch): DomainResult<GroupDetail>
    suspend fun setMembers(id: GroupId, baseRevision: Long, memberIds: List<CharacterId>, disabledMemberIds: Set<CharacterId>): DomainResult<GroupDetail>
    suspend fun delete(id: GroupId): DomainResult<Unit>
}

interface ChatRepository {
    val sessions: StateFlow<List<ChatSessionSummary>>
    suspend fun listPage(page: PageRequest, characterId: CharacterId? = null, groupId: GroupId? = null): DomainResult<PageResult<ChatSessionSummary>>
    suspend fun get(id: ChatId): DomainResult<ChatSessionSnapshot>
    suspend fun save(
        snapshot: ChatSessionSnapshot,
        expectedRevision: Long?,
        forceOverwrite: Boolean = false,
    ): DomainResult<ChatSessionSnapshot>
    suspend fun delete(id: ChatId): DomainResult<Unit>
}

interface SettingsRepository {
    val settings: StateFlow<SettingsSnapshot>
    val activeWorldbookState: StateFlow<ActiveWorldbookState>
    val activePresetId: StateFlow<PresetId?>
    suspend fun patchSettings(patch: FieldPatch): DomainResult<SettingsSnapshot>
    suspend fun setGlobalWorldbookEnabled(id: WorldbookId, enabled: Boolean, baseRevision: Long): DomainResult<ActiveWorldbookState>
    suspend fun setCharacterWorldbookBindings(characterId: CharacterId, worldbookIds: List<WorldbookId>, baseRevision: Long): DomainResult<ActiveWorldbookState>
    suspend fun setChatWorldbookBindings(chatId: ChatId, worldbookIds: List<WorldbookId>, baseRevision: Long): DomainResult<ActiveWorldbookState>
    suspend fun removeWorldbookReferences(id: WorldbookId): DomainResult<ActiveWorldbookState>
    suspend fun removeCharacterReferences(id: CharacterId): DomainResult<Unit>
    suspend fun setActivePreset(id: PresetId?): DomainResult<Unit>
}

interface AiConfigRepository {
    val providers: StateFlow<List<AiProviderConfig>>
    val poolEntries: StateFlow<List<AiPoolEntry>>
    val routingConfig: StateFlow<AiRoutingConfig>
    suspend fun getProvider(id: ProviderId): DomainResult<AiProviderConfig>
    suspend fun saveProvider(config: AiProviderConfig, secretUpdate: SecretUpdate): DomainResult<AiProviderConfig>
    suspend fun deleteProvider(id: ProviderId, forceDetach: Boolean): DomainResult<Unit>
    suspend fun savePoolEntry(entry: AiPoolEntry, overrideSecretUpdate: SecretUpdate): DomainResult<AiPoolEntry>
    suspend fun deletePoolEntry(id: PoolEntryId): DomainResult<Unit>
    suspend fun updateRoutingConfig(config: AiRoutingConfig): DomainResult<AiRoutingConfig>
}

interface RequestLogRepository {
    val recentLogs: StateFlow<List<RedactedRequestLog>>
    suspend fun append(log: RedactedRequestLog)
    suspend fun listPage(page: PageRequest): DomainResult<PageResult<RedactedRequestLog>>
    suspend fun clear(): DomainResult<Unit>
}

interface ModelCatalogCacheStore {
    suspend fun read(): String?
    suspend fun write(serialized: String)
    suspend fun delete()
}

data class ModelCatalogStatus(
    val source: String,
    val providerCount: Int,
    val modelCount: Int,
    val updatedAtEpochMs: Long?,
    val lastError: String? = null,
)

interface ModelConfigResolver {
    suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan>
}

interface LlmClient {
    fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent>
    suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>>
    suspend fun runDiagnostics(providerId: ProviderId, modelId: String? = null): DomainResult<ConnectivityDiagnosticReport>
}

interface ImagePlatformTranscoder {
    suspend fun decodeAndEncodeJpeg(sourceBytes: ByteArray, maxEdge: Int, maxOutputBytes: Int, qualities: List<Int>): SafeImageAttachment?
    /** Returns true only after explicitly validating the first frame. Without this validation, the original image must not pass through unchanged. */
    suspend fun isValidFirstFrame(sourceBytes: ByteArray): Boolean = false
}

enum class SlashPermissionTier { READ, WRITE_CHAT, FORBIDDEN }

data class SlashClassification(
    val tier: SlashPermissionTier,
    val requiredCapability: String?,
    val forbiddenCommand: String? = null,
)

interface SlashCommandPort {
    fun classify(script: String): DomainResult<SlashClassification>
    suspend fun execute(
        script: String,
        chatId: ChatId?,
        messageId: MessageId?,
        swipeIndex: Int?,
        extensionId: String?,
        scopeEpoch: Long,
    ): DomainResult<String>
}

interface ImageSanitizerPort { suspend fun sanitize(source: BoundedByteSource, fileName: String): DomainResult<SafeImageAttachment> }
interface DocumentExtractorPort { suspend fun extract(source: BoundedByteSource, fileName: String, maxChars: Int = 24_000): DomainResult<ExtractedDocumentSample> }
interface MediaAttachmentStore { suspend fun put(attachmentId: String, bytes: ByteArray): DomainResult<Unit>; suspend fun get(attachmentId: String): DomainResult<ByteArray?>; suspend fun delete(attachmentId: String): DomainResult<Unit> }
interface SpeechClient {
    suspend fun synthesize(config: SpeechConfig, text: String, voiceOverride: String? = null): DomainResult<SpeechAudioPayload>
    suspend fun listVoices(config: SpeechConfig): DomainResult<List<VoiceInfo>> = DomainResult.Ok(emptyList())
    suspend fun transcribe(config: SpeechConfig, audio: SttAudioInput): DomainResult<SttTranscriptResult> =
        DomainResult.Err(DomainError.Validation("stt_unsupported", "当前语音客户端不支持语音转文字"))
}
interface SpeechConfigRepository { val config: StateFlow<SpeechConfig>; suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig>; suspend fun clearEndpoint(): DomainResult<SpeechConfig> }
interface SpeechOutputAdapter { suspend fun stop(); suspend fun speakSystem(text: String, voice: String, speed: Double); suspend fun playAudioBytes(audio: SpeechAudioPayload); fun release() {} }
interface SpeechFacade {
    val config: StateFlow<SpeechConfig>
    val playbackState: StateFlow<SpeechPlaybackState>
    suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig>
    suspend fun clearEndpoint(): DomainResult<SpeechConfig>
    suspend fun preview(text: String): DomainResult<Unit>
    suspend fun toggleMessage(chatId: ChatId, messageId: MessageId, text: String): DomainResult<Unit>
    suspend fun toggleMessage(chatId: ChatId, messageId: MessageId, text: String, characterId: String?, speakerName: String?): DomainResult<Unit> =
        toggleMessage(chatId, messageId, text)
    suspend fun setCharacterVoice(key: String, voice: String?): DomainResult<SpeechConfig> =
        DomainResult.Err(DomainError.Validation("voice_map_unsupported", "当前语音门面不支持角色音色映射"))
    suspend fun listVoices(): DomainResult<List<VoiceInfo>> = DomainResult.Ok(emptyList())
    suspend fun transcribe(audio: SttAudioInput): DomainResult<SttTranscriptResult> =
        DomainResult.Err(DomainError.Validation("stt_unsupported", "当前语音门面不支持语音转文字"))
    suspend fun stop(): DomainResult<Unit>
    fun stopChat(chatId: ChatId)
}

interface WebViewBridgePort {
    suspend fun registerFrame(spec: FrameRegistration): DomainResult<FrameHandle>
    suspend fun unregisterFrame(frameId: String): DomainResult<Unit>
    suspend fun revokeEpoch(scopeEpoch: Long): DomainResult<Unit>
    @Deprecated("Use handleAuthenticatedMessage(auth, rawUtf8Bytes) instead")
    suspend fun handleRawMessage(frameId: String, frameToken: String, sourceOrigin: String, rawUtf8Bytes: ByteArray): BridgeResponseEnvelope =
        throw UnsupportedOperationException("Authenticated bridge context is required")
    suspend fun handleAuthenticatedMessage(auth: BridgeAuthContext, rawUtf8Bytes: ByteArray): BridgeResponseEnvelope
}

interface ScopedVariableRepository {
    suspend fun read(scopeKey: ScopeKey, scopeEpoch: Long): DomainResult<VariableSnapshot>
    suspend fun write(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, data: RawJsonDocument): DomainResult<VariableCommitResult>
    suspend fun patch(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, patch: RawJsonDocument): DomainResult<VariableCommitResult>
}

interface ExtensionDocumentStore {
    suspend fun read(extensionId: String, namespace: String, scopeEpoch: Long): DomainResult<RawJsonDocument?>
    suspend fun readSnapshot(extensionId: String, namespace: String, scopeEpoch: Long): DomainResult<ExtensionDocumentSnapshot> = when (val result = read(extensionId, namespace, scopeEpoch)) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> DomainResult.Ok(ExtensionDocumentSnapshot(result.value, scopeEpoch, 0L))
    }
    suspend fun write(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long, document: RawJsonDocument): DomainResult<VariableCommitResult>
    suspend fun delete(extensionId: String, namespace: String, scopeEpoch: Long, baseRevision: Long): DomainResult<VariableCommitResult>
}

interface ExtensionApprovalStore {
    val approvals: StateFlow<List<ExtensionApprovalRequest>>
    suspend fun create(request: ExtensionApprovalRequest): DomainResult<ExtensionApprovalRequest>
    suspend fun get(requestId: String): DomainResult<ExtensionApprovalRequest?>
    suspend fun listPending(): DomainResult<List<ExtensionApprovalRequest>>
    suspend fun listPersisted(): DomainResult<List<ExtensionApprovalRequest>>
    suspend fun findGrant(frameId: String, runtimeId: String, capability: String, scopeEpoch: Long): DomainResult<ExtensionApprovalRequest?> = DomainResult.Ok(null)
    suspend fun resolve(requestId: String, allow: Boolean, persist: Boolean, expectedRevision: Long, resolvedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest>
    /** Expires all pending requests and approved requests with persist=false for this epoch. Persisted grants survive. */
    suspend fun revokeEpoch(scopeEpoch: Long, revokedAtEpochMs: Long): DomainResult<Int>
    /** Explicitly revokes one durable user grant after an atomic revision check. */
    suspend fun revokePersistedGrant(requestId: String, expectedRevision: Long, revokedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest>
    suspend fun consumeOneTimeGrant(requestId: String, expectedRevision: Long, consumedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> =
        DomainResult.Err(DomainError.Validation("one_time_approval_unsupported", "One-time approvals are not supported by this store"))
    suspend fun delete(requestId: String): DomainResult<Unit>
}

/** A model-bound result guarantees every vector has the declared identity dimensions. */
class EmbeddingBatch private constructor(val identity: EmbeddingModelIdentity, vectors: List<EmbeddingVector>) {
    val vectors: List<EmbeddingVector> = freezeList(vectors.map { it.validateAgainst(identity) })
    companion object {
        fun of(identity: EmbeddingModelIdentity, vectors: List<EmbeddingVector>) = EmbeddingBatch(identity, vectors)
    }
}

interface EmbeddingClient {
    suspend fun embed(texts: List<String>, identity: EmbeddingModelIdentity): DomainResult<EmbeddingBatch>
}

interface MemoryStore {
    suspend fun list(scopeKind: MemoryScopeKind, scopeId: String, page: PageRequest): DomainResult<PageResult<RecallAtom>>
    suspend fun get(atomId: String): DomainResult<RecallAtom>
    suspend fun save(atom: RecallAtom, expectedRevision: Long?): DomainResult<RecallAtom>
    suspend fun delete(atomId: String, expectedRevision: Long?): DomainResult<Unit>
    suspend fun listAtoms(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<List<RecallAtom>>
    suspend fun getProfile(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<RecallProfile>
    suspend fun saveProfile(profile: RecallProfile, expectedRevision: Long?): DomainResult<RecallProfile>
    suspend fun getCheckpoint(chatId: ChatId): DomainResult<MemoryCheckpoint?>
    suspend fun saveCheckpoint(checkpoint: MemoryCheckpoint, expectedRevision: Long?): DomainResult<MemoryCheckpoint>
    suspend fun commitCheckpoint(checkpoint: MemoryCheckpoint, expectedRevision: Long?): DomainResult<MemoryCheckpoint>
    /** Atom/profile/checkpoint writes and optional global writes are one durable transaction with expectedGlobalVersion checked when globalProfile is supplied. */
    suspend fun commitDistillation(profile: RecallProfile, expectedProfileVersion: Long?, expectedAtoms: List<RecallAtom>, upsertAtoms: List<RecallAtom>, deleteAtomIds: List<String>, checkpoint: MemoryCheckpoint, expectedCheckpointRevision: Long?, globalProfile: RecallProfile? = null, expectedGlobalVersion: Long? = null, globalUpsertAtoms: List<RecallAtom> = emptyList(), globalDeleteAtomIds: Set<String> = emptySet()): DomainResult<MemoryCheckpoint>
    suspend fun clearHistory(chatId: ChatId): DomainResult<Unit>
    suspend fun deleteScope(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<Unit>
    suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>): DomainResult<T>
}

/** Implementations execute chat mutation and checkpoint cursor invalidation together in one durable asset transaction. */
interface ChatMemoryAtomicCoordinator : AssetTransactionRunner {
    suspend fun deleteChatAndClearMemory(chatId: ChatId): DomainResult<Unit>
    suspend fun forkChatAndInvalidateMemory(sourceChatId: ChatId, targetSnapshot: ChatSessionSnapshot): DomainResult<ChatSessionSnapshot>
}

class ScriptCommandContext private constructor(
    val commandName: String, val arguments: List<String>, val input: String?, val scopeKey: ScopeKey?,
    val variables: RawJsonDocument, val scopeEpoch: Long,
    val chatId: ChatId? = null, val messageId: MessageId? = null, val swipeIndex: Int? = null, val extensionId: String? = null,
) {
    companion object {
        fun of(commandName: String, arguments: List<String> = emptyList(), input: String? = null,
               scopeKey: ScopeKey? = null, variables: RawJsonDocument = RawJsonDocument.empty(), scopeEpoch: Long = 0L,
               chatId: ChatId? = null, messageId: MessageId? = null, swipeIndex: Int? = null, extensionId: String? = null) =
            ScriptCommandContext(commandName, freezeList(arguments), input, scopeKey, variables, scopeEpoch,
                chatId, messageId, swipeIndex, extensionId)
    }
}

data class ScriptExecutionResult(val output: String?, val value: RawJsonDocument?, val stopExecution: Boolean = false)

interface ScriptCommandExecutor {
    suspend fun execute(context: ScriptCommandContext): DomainResult<ScriptExecutionResult>
}

interface ScriptCommandRegistry {
    fun commandNames(): Set<String>
    fun executor(commandName: String): ScriptCommandExecutor?
}
