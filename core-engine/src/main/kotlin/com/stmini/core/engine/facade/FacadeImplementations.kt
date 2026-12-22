package com.stmini.core.engine.facade

import com.stmini.core.engine.group.GroupChatActivator
import com.stmini.core.engine.group.GroupMember
import com.stmini.core.engine.group.GroupMessage
import com.stmini.core.engine.group.GroupSettings
import com.stmini.core.engine.group.GroupActivationStrategy as EngineGroupActivationStrategy
import com.stmini.core.engine.macro.MacroContext
import com.stmini.core.engine.macro.MacroEngine
import com.stmini.core.engine.macro.MacroMessage
import com.stmini.core.engine.prompt.AssembledPrompt
import com.stmini.core.engine.prompt.OpenAiPreset
import com.stmini.core.engine.prompt.OpenAiPresetParser
import com.stmini.core.engine.prompt.OpenAiPrompt
import com.stmini.core.engine.prompt.OpenAiPromptOrderEntry
import com.stmini.core.engine.prompt.PromptInputs
import com.stmini.core.engine.prompt.PromptManager
import com.stmini.core.engine.prompt.PromptMessage
import com.stmini.core.engine.reasoning.ReasoningParser
import com.stmini.core.engine.regex.RegexApplyOptions
import com.stmini.core.engine.regex.RegexPlacement
import com.stmini.core.engine.regex.RegexScript
import com.stmini.core.engine.regex.RegexScriptParser
import com.stmini.core.engine.regex.RegexEngine
import com.stmini.core.engine.worldinfo.WorldInfoActivationRequest
import com.stmini.core.engine.worldinfo.WorldInfoEngine
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import com.stmini.core.engine.worldinfo.WorldInfoParser
import com.stmini.core.engine.worldinfo.WorldInfoPosition
import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean

class CharacterFacadeImpl(
    private val repository: CharacterRepository,
    private val settingsRepository: SettingsRepository,
    private val transactionRunner: AssetTransactionRunner,
) : CharacterFacade {
    override val characters: StateFlow<List<CharacterSummary>> = repository.characters
    override fun observeCharacter(id: CharacterId): Flow<CharacterDetail?> = repository.observe(id)
    override suspend fun listPage(page: PageRequest, query: String?): DomainResult<PageResult<CharacterSummary>> = repository.listPage(page, query)
    override suspend fun getCharacter(id: CharacterId): DomainResult<CharacterDetail> = repository.get(id)
    override suspend fun createCharacter(name: String, initialFields: Map<String, JsonElement>): DomainResult<CharacterDetail> = repository.create(name, initialFields)
    override suspend fun importCard(bytes: ByteArray, fileName: String): DomainResult<CardImportResult> = repository.importBytes(bytes, fileName)
    override suspend fun exportCard(id: CharacterId, format: CardContainerFormat): DomainResult<ByteArray> = repository.exportBytes(id, format)
    override suspend fun importCard(source: ByteSource, fileName: String): DomainResult<CardImportResult> = repository.importBytes(source, fileName)
    override suspend fun exportCard(id: CharacterId, format: CardContainerFormat, sink: ByteSink): DomainResult<Unit> = repository.exportBytes(id, format, sink)
    override suspend fun patchCharacter(id: CharacterId, patch: FieldPatch): DomainResult<CharacterDetail> = repository.patch(id, patch)
    override suspend fun deleteCharacter(id: CharacterId): DomainResult<Unit> = transactionRunner.inTransaction {
        when (val deleted = repository.delete(id)) {
            is DomainResult.Err -> deleted
            is DomainResult.Ok -> when (val references = settingsRepository.removeCharacterReferences(id)) {
                is DomainResult.Err -> references
                is DomainResult.Ok -> DomainResult.Ok(Unit)
            }
        }
    }
}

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

class GroupFacadeImpl(private val repository: GroupRepository) : GroupFacade {
    override val groups: StateFlow<List<GroupSummary>> = repository.groups
    override suspend fun listGroups(page: PageRequest) = repository.listPage(page)
    override suspend fun getGroup(id: GroupId) = repository.get(id)
    override suspend fun createGroup(name: String, memberIds: List<CharacterId>, strategy: GroupActivationStrategy) = repository.create(name, memberIds, strategy)
    override suspend fun patchGroup(id: GroupId, patch: FieldPatch) = repository.patch(id, patch)
    override suspend fun setGroupMembers(id: GroupId, baseRevision: Long, memberIds: List<CharacterId>, disabledMemberIds: Set<CharacterId>) = repository.setMembers(id, baseRevision, memberIds, disabledMemberIds)
    override suspend fun deleteGroup(id: GroupId) = repository.delete(id)
}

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

class ChatFacadeImpl(
    private val characters: CharacterRepository,
    private val worldbooks: WorldbookRepository,
    private val presets: PresetRepository,
    private val regex: RegexRepository,
    private val personas: PersonaRepository,
    private val groups: GroupRepository,
    private val chats: ChatRepository,
    private val settings: SettingsRepository,
    private val resolver: ModelConfigResolver,
    private val llm: LlmClient,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val promptManager: PromptManager = PromptManager(),
    private val macroEngine: MacroEngine = MacroEngine(),
    private val worldInfoEngine: WorldInfoEngine = WorldInfoEngine(random = { 0.0 }),
    private val groupActivator: GroupChatActivator = GroupChatActivator(kotlin.random.Random(0)),
) : ChatFacade {
    override val sessions: StateFlow<List<ChatSessionSummary>> = chats.sessions
    private val _activeSession = MutableStateFlow<ChatSessionSnapshot?>(null)
    override val activeSession: StateFlow<ChatSessionSnapshot?> = _activeSession.asStateFlow()
    private val _streamState = MutableStateFlow<GenerationStreamState>(GenerationStreamState.Idle)
    override val streamState: StateFlow<GenerationStreamState> = _streamState.asStateFlow()
    private val _events = MutableSharedFlow<ChatUiEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<ChatUiEvent> = _events.asSharedFlow()
    private val activeMutex = Mutex()
    private val messageMutex = Mutex()
    private val active = LinkedHashMap<ChatId, ActiveGeneration>()

    private data class ActiveGeneration(val requestId: String, val cancelled: AtomicBoolean, var job: Job? = null)
    private data class PromptBuild(val assembled: AssembledPrompt, val worldbookIds: List<WorldbookId>, val character: CharacterDetail?, val speaker: CharacterDetail?)

    override suspend fun listSessions(page: PageRequest, characterId: CharacterId?, groupId: GroupId?) = chats.listPage(page, characterId, groupId)

    override suspend fun createSession(characterId: CharacterId, title: String?): DomainResult<ChatSessionSnapshot> {
        val character = when (val result = characters.get(characterId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val id = ChatId(ids.nextId("chat"))
        val greeting = character.firstMessage.trim()
        val messages = if (greeting.isEmpty()) emptyList() else listOf(
            ChatMessage.of(MessageId(ids.nextId("message")), "assistant", character.summary.name, characterId, greeting, listOf(greeting), 0, false, clock.nowEpochMs(), RawJsonDocument.empty()),
        )
        val initial = ChatSessionSnapshot.of(
            ChatSessionSummary(id, characterId, null, title?.takeIf(String::isNotBlank) ?: character.summary.name, messages.size, 0L, clock.nowEpochMs()),
            messages, null, settings.activeWorldbookState.value.characterBindings[characterId].orEmpty(),
        )
        return when (val saved = chats.save(initial, null)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { _activeSession.value = saved.value; saved }
        }
    }

    override suspend fun createGroupSession(groupId: GroupId, title: String?): DomainResult<ChatSessionSnapshot> {
        val group = when (val result = groups.get(groupId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val id = ChatId(ids.nextId("chat"))
        val initial = ChatSessionSnapshot.of(
            ChatSessionSummary(id, null, groupId, title?.takeIf(String::isNotBlank) ?: group.summary.name, 0, 0L, clock.nowEpochMs()),
            emptyList(), null, emptyList(), chatMetadata = RawJsonDocument.fromJsonObject(buildJsonObject { put("groupId", JsonPrimitive(groupId.value)) }),
        )
        return when (val saved = chats.save(initial, null)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { _activeSession.value = saved.value; saved }
        }
    }

    override suspend fun openSession(chatId: ChatId): DomainResult<ChatSessionSnapshot> = when (val result = chats.get(chatId)) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> { _activeSession.value = result.value; result }
    }

    override suspend fun deleteSession(chatId: ChatId): DomainResult<Unit> {
        cancelGeneration(chatId)
        val result = chats.delete(chatId)
        if (result is DomainResult.Ok && _activeSession.value?.summary?.id == chatId) _activeSession.value = null
        return result
    }

    override suspend fun sendUserMessage(chatId: ChatId, text: String, clientMessageId: String): DomainResult<MessageId> = messageMutex.withLock {
        sendUserMessageLocked(chatId, text, clientMessageId)
    }

    private suspend fun sendUserMessageLocked(chatId: ChatId, text: String, clientMessageId: String): DomainResult<MessageId> {
        if (text.isBlank()) return DomainResult.Err(DomainError.Validation("empty_message", "Message cannot be blank"))
        if (clientMessageId.isBlank()) return DomainResult.Err(DomainError.Validation("empty_client_message_id", "Client message id cannot be blank"))
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val existing = current.messages.firstOrNull { it.extra.root.jsonObject["clientMessageId"]?.jsonPrimitive?.contentOrNull == clientMessageId }
        if (existing != null) return DomainResult.Ok(existing.id)
        if (hasActiveGeneration(chatId)) return DomainResult.Err(DomainError.Conflict.of("generation", chatId.value, setOf("active"), "A generation is already active"))
        val message = ChatMessage.of(MessageId(ids.nextId("message")), "user", "You", null, text, listOf(text), 0, false, clock.nowEpochMs(), RawJsonDocument.fromJsonObject(buildJsonObject { put("clientMessageId", JsonPrimitive(clientMessageId)) }))
        val saved = saveSnapshot(current, current.messages + message)
        if (saved is DomainResult.Err) return saved
        val result = saved as DomainResult.Ok
        _activeSession.value = result.value
        startGeneration(chatId, result.value, null)
        return DomainResult.Ok(message.id)
    }

    override suspend fun regenerate(chatId: ChatId, messageId: MessageId?): DomainResult<Unit> {
        if (hasActiveGeneration(chatId)) return generationConflict(chatId)
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val target = messageId?.let { id -> current.messages.firstOrNull { it.id == id } } ?: current.messages.lastOrNull { it.role.equals("assistant", true) }
            ?: return DomainResult.Err(DomainError.NotFound("message", messageId?.value ?: "last", "Assistant message not found"))
        val index = current.messages.indexOf(target)
        val trimmed = current.messages.take(index)
        val saved = saveSnapshot(current, trimmed)
        if (saved is DomainResult.Err) return saved
        val snapshot = (saved as DomainResult.Ok).value
        _activeSession.value = snapshot
        startGeneration(chatId, snapshot, target.speakerCharacterId ?: snapshot.summary.characterId)
        return DomainResult.Ok(Unit)
    }

    override suspend fun swipeMessage(chatId: ChatId, messageId: MessageId, swipeIndex: Int): DomainResult<Unit> {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val index = current.messages.indexOfFirst { it.id == messageId }
        if (index < 0) return DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val message = current.messages[index]
        if (swipeIndex !in message.swipes.indices) return DomainResult.Err(DomainError.Validation("invalid_swipe", "Swipe index is out of range"))
        val updated = ChatMessage.of(message.id, message.role, message.speakerName, message.speakerCharacterId, message.swipes[swipeIndex], message.swipes, swipeIndex, message.isSystem, message.createdAtEpochMs, message.extra)
        val messages = current.messages.toMutableList().also { it[index] = updated }
        return saveSnapshot(current, messages).mapUnit { _activeSession.value = it }
    }

    override suspend fun editMessage(chatId: ChatId, messageId: MessageId, baseRevision: Long, newText: String): DomainResult<Unit> {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        if (current.summary.revision != baseRevision) return generationConflict(chatId, setOf("revision"))
        val index = current.messages.indexOfFirst { it.id == messageId }
        if (index < 0) return DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val old = current.messages[index]
        val updated = ChatMessage.of(old.id, old.role, old.speakerName, old.speakerCharacterId, newText, listOf(newText), 0, old.isSystem, old.createdAtEpochMs, old.extra)
        val messages = current.messages.toMutableList().also { it[index] = updated }
        return saveSnapshot(current, messages).mapUnit { _activeSession.value = it }
    }

    override suspend fun deleteMessage(chatId: ChatId, messageId: MessageId): DomainResult<Unit> {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        if (current.messages.none { it.id == messageId }) return DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        return saveSnapshot(current, current.messages.filterNot { it.id == messageId }).mapUnit { _activeSession.value = it }
    }

    override suspend fun forkBranch(chatId: ChatId, fromMessageId: MessageId, title: String?): DomainResult<ChatSessionSnapshot> {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val index = current.messages.indexOfFirst { it.id == fromMessageId }
        if (index < 0) return DomainResult.Err(DomainError.NotFound("message", fromMessageId.value, "Message not found"))
        val id = ChatId(ids.nextId("chat"))
        val fork = ChatSessionSnapshot.of(
            ChatSessionSummary(id, current.summary.characterId, current.summary.groupId, title?.takeIf(String::isNotBlank) ?: "${current.summary.title} (branch)", index + 1, 0L, clock.nowEpochMs()),
            current.messages.take(index + 1), current.activePersonaId, current.boundWorldbookIds, current.integritySlug, current.chatMetadata,
        )
        return when (val saved = chats.save(fork, null)) { is DomainResult.Err -> saved; is DomainResult.Ok -> { _activeSession.value = saved.value; saved } }
    }

    override suspend fun triggerGroupTurn(chatId: ChatId, forcedSpeakerId: CharacterId?): DomainResult<Unit> {
        if (hasActiveGeneration(chatId)) return generationConflict(chatId)
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val groupId = current.summary.groupId ?: return DomainResult.Err(DomainError.Validation("not_group_session", "Session is not a group session"))
        val group = when (val result = groups.get(groupId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val members = group.summary.memberIds.mapNotNull { id ->
            val character = (characters.get(id) as? DomainResult.Ok)?.value ?: return@mapNotNull null
            GroupMember(id.value, character.summary.name, enabled = id !in group.disabledMemberIds)
        }
        val selected = forcedSpeakerId?.let { listOf(it.value) } ?: groupActivator.select(
            members,
            current.messages.map { GroupMessage(it.speakerCharacterId?.value, it.text, it.role.equals("user", true), it.isSystem) },
            current.messages.lastOrNull()?.text.orEmpty(),
            GroupSettings(group.summary.activationStrategy.toEngineStrategy(), group.disabledMemberIds.map { it.value }.toSet(), group.allowSelfResponses),
        )
        val speaker = selected.firstOrNull()?.let(::CharacterId) ?: return DomainResult.Err(DomainError.Validation("no_group_speaker", "No group member can speak"))
        startGeneration(chatId, current, speaker)
        return DomainResult.Ok(Unit)
    }

    override suspend fun bindSessionResources(chatId: ChatId, baseRevision: Long, personaId: OptionalField<PersonaId?>, worldbookIds: OptionalField<List<WorldbookId>>): DomainResult<ChatSessionSnapshot> {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        if (current.summary.revision != baseRevision) return generationConflict(chatId, setOf("revision"))
        val persona = when (personaId) { is OptionalField.Unset -> current.activePersonaId; is OptionalField.Explicit -> personaId.value }
        val books = when (worldbookIds) { is OptionalField.Unset -> current.boundWorldbookIds; is OptionalField.Explicit -> worldbookIds.value.distinct() }
        val next = ChatSessionSnapshot.of(current.summary, current.messages, persona, books, current.integritySlug, current.chatMetadata)
        return when (val saved = chats.save(next, baseRevision)) { is DomainResult.Err -> saved; is DomainResult.Ok -> { _activeSession.value = saved.value; saved } }
    }

    override suspend fun cancelGeneration(chatId: ChatId): DomainResult<Unit> {
        val generation = activeMutex.withLock { active[chatId] }
            ?: return DomainResult.Ok(Unit)
        generation.cancelled.set(true)
        generation.job?.cancel()
        withContext(NonCancellable) {
            _streamState.value = GenerationStreamState.Cancelled(generation.requestId, chatId)
            _events.emit(ChatUiEvent.GenerationCancelled(generation.requestId, chatId))
        }
        activeMutex.withLock { if (active[chatId] === generation) active.remove(chatId) }
        return DomainResult.Ok(Unit)
    }

    override suspend fun previewPrompt(chatId: ChatId, draftInput: String?): DomainResult<PromptPreviewSnapshot> {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        return when (val built = buildPrompt(current, draftInput, current.summary.characterId)) {
            is DomainResult.Err -> DomainResult.Err(built.error)
            is DomainResult.Ok -> DomainResult.Ok(PromptPreviewSnapshot.of(chatId, built.value.assembled.messages.filter { it.role == "system" }.map { it.toLlmMessage() }, built.value.assembled.toLlmMessages().filter { it.role != "system" }, built.value.worldbookIds, built.value.assembled.tokenCount))
        }
    }

    private suspend fun startGeneration(chatId: ChatId, snapshot: ChatSessionSnapshot, speakerId: CharacterId?) {
        val requestId = ids.nextId("generation")
        val generation = ActiveGeneration(requestId, AtomicBoolean(false))
        val accepted = activeMutex.withLock {
            if (active.containsKey(chatId)) false else { active[chatId] = generation; true }
        }
        if (!accepted) return
        generation.job = scope.launch { generate(chatId, snapshot, speakerId, generation) }
    }

    private suspend fun generate(chatId: ChatId, snapshot: ChatSessionSnapshot, speakerId: CharacterId?, generation: ActiveGeneration) {
        try {
            _events.emit(ChatUiEvent.GenerationStarted(generation.requestId, chatId))
            _streamState.value = GenerationStreamState.Streaming(generation.requestId, chatId, "", "")
            val built = when (val result = buildPrompt(snapshot, null, speakerId ?: snapshot.summary.characterId)) {
                is DomainResult.Err -> { finishFailure(generation, chatId, result.error); return }
                is DomainResult.Ok -> result.value
            }
            val plan = when (val result = resolver.resolvePlan(PlanResolveRequest(sessionKey = chatId.value))) {
                is DomainResult.Err -> { finishFailure(generation, chatId, result.error); return }
                is DomainResult.Ok -> result.value
            }
            if (plan.status != PlanStatus.READY) {
                finishFailure(generation, chatId, DomainError.AuthOrConfig(plan.status.name.lowercase(), plan.diagnosticMessage ?: "Generation is not configured"))
                return
            }
            val raw = StringBuilder()
            val thinking = StringBuilder()
            var lastPublish = 0L
            llm.stream(plan, LlmRequest.of(chatId.value, built.assembled.toLlmMessages(), SamplingConfig.of(), true)).collect { event ->
                when (event) {
                    is LlmStreamEvent.TextDelta -> raw.append(event.text)
                    is LlmStreamEvent.ThinkingDelta -> thinking.append(event.text)
                    is LlmStreamEvent.ToolCallDelta, is LlmStreamEvent.StructuredOutputDelta -> Unit
                    is LlmStreamEvent.Failed -> throw GenerationFailure(event.error)
                    is LlmStreamEvent.Completed -> Unit
                }
                val parsed = ReasoningParser.parseStreaming(raw.toString(), strict = false)
                val now = System.currentTimeMillis()
                if (now - lastPublish >= 25L || event is LlmStreamEvent.Completed) {
                    lastPublish = now
                    _streamState.value = GenerationStreamState.Streaming(generation.requestId, chatId, parsed.content, thinking.toString().ifBlank { parsed.reasoning })
                }
            }
            val finalParsed = ReasoningParser.parseStreaming(raw.toString(), strict = false)
            val text = applyRegex(finalParsed.content, built.character, RegexPlacement.AI_OUTPUT)
            val speaker = built.speaker ?: built.character
            val assistant = ChatMessage.of(
                MessageId(ids.nextId("message")), "assistant", speaker?.summary?.name ?: "Assistant", speaker?.summary?.id,
                text, listOf(text), 0, false, clock.nowEpochMs(), RawJsonDocument.fromJsonObject(buildJsonObject { put("thinking", JsonPrimitive(thinking.toString().ifBlank { finalParsed.reasoning })) }),
            )
            val saved = saveSnapshot(snapshot, snapshot.messages + assistant)
            when (saved) {
                is DomainResult.Err -> finishFailure(generation, chatId, saved.error)
                is DomainResult.Ok -> {
                    _activeSession.value = saved.value
                    _streamState.value = GenerationStreamState.Completed(generation.requestId, chatId, assistant.id)
                    _events.emit(ChatUiEvent.GenerationCompleted(generation.requestId, chatId, assistant.id))
                }
            }
        } catch (cancelled: CancellationException) {
            if (!generation.cancelled.get()) withContext(NonCancellable) { finishCancelled(generation, chatId) }
        } catch (failure: GenerationFailure) {
            finishFailure(generation, chatId, failure.error)
        } catch (failure: Throwable) {
            finishFailure(generation, chatId, DomainError.IntegrityFailed("generation_failed", failure.message ?: "Generation failed"))
        } finally {
            activeMutex.withLock { if (active[chatId] === generation) active.remove(chatId) }
        }
    }

    private suspend fun finishCancelled(generation: ActiveGeneration, chatId: ChatId) {
        _streamState.value = GenerationStreamState.Cancelled(generation.requestId, chatId)
        _events.emit(ChatUiEvent.GenerationCancelled(generation.requestId, chatId))
    }

    private suspend fun finishFailure(generation: ActiveGeneration, chatId: ChatId, error: DomainError) {
        _streamState.value = GenerationStreamState.Failed(generation.requestId, chatId, error)
        _events.emit(ChatUiEvent.GenerationFailed(generation.requestId, chatId, error))
    }

    private class GenerationFailure(val error: DomainError.LlmFailure) : RuntimeException()

    private suspend fun buildPrompt(snapshot: ChatSessionSnapshot, draftInput: String?, speakerId: CharacterId?): DomainResult<PromptBuild> {
        val characterId = speakerId ?: snapshot.summary.characterId
        val character = characterId?.let { when (val result = characters.get(it)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } }
        val speaker = speakerId?.let { when (val result = characters.get(it)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } }
        val persona = snapshot.activePersonaId?.let { when (val result = personas.get(it)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } }
        val cardData = character?.cardData() ?: JsonObject(emptyMap())
        val macroContext = MacroContext(
            char = speaker?.summary?.name ?: character?.summary?.name.orEmpty(), user = "You", original = draftInput.orEmpty(),
            description = cardData.string("description"), personality = cardData.string("personality"), scenario = cardData.string("scenario"),
            persona = persona?.description.orEmpty(), messages = snapshot.messages.map { MacroMessage(it.text, it.role.equals("user", true), it.isSystem) }, chatSeed = snapshot.summary.id.value,
        )
        val macro: (String) -> String = { value -> macroEngine.evaluate(value, macroContext).text }
        val draft = applyRegex(macro(draftInput.orEmpty()), character, RegexPlacement.USER_INPUT, macro)
        val activeIds = linkedSetOf<WorldbookId>()
        activeIds += settings.activeWorldbookState.value.globalEnabledIds
        characterId?.let { activeIds += settings.activeWorldbookState.value.characterBindings[it].orEmpty() }
        activeIds += snapshot.boundWorldbookIds
        val entries = mutableListOf<WorldInfoEntry>()
        character?.let { entries += WorldInfoParser.parse(it.rawDocument, "character:${it.summary.id.value}") }
        for (id in activeIds) {
            when (val result = worldbooks.get(id)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> entries += WorldInfoParser.parse(result.value.rawDocument, "worldbook:${id.value}")
            }
        }
        val wi = worldInfoEngine.activate(WorldInfoActivationRequest(
            entries = entries, chat = (snapshot.messages.map { it.text } + listOf(draft)).reversed(), turn = snapshot.messages.count { it.role.equals("user", true) },
            personaDescription = persona?.description.orEmpty(), characterDescription = character?.description.orEmpty(), characterPersonality = character?.personality.orEmpty(),
            scenario = character?.scenario.orEmpty(), creatorNotes = character?.creatorNotes.orEmpty(),
        ))
        val preset = presetWithMacros(activePreset(), macro)
        val values = linkedMapOf(
            "system" to macro("You are {{char}}."),
            "charName" to (speaker?.summary?.name ?: character?.summary?.name.orEmpty()), "userName" to "You", "description" to macro(character?.description.orEmpty()),
            "personality" to macro(character?.personality.orEmpty()), "scenario" to macro(character?.scenario.orEmpty()), "persona" to macro(persona?.description.orEmpty()),
            "char" to (speaker?.summary?.name ?: character?.summary?.name.orEmpty()), "user" to "You",
        )
        val history = snapshot.messages.map { message -> PromptMessage(if (message.role == "user") "user" else message.role, JsonPrimitive(applyRegex(macro(message.text), character, if (message.role == "user") RegexPlacement.USER_INPUT else RegexPlacement.AI_OUTPUT, macro)), message.speakerName.takeIf(String::isNotBlank)) }.toMutableList()
        if (draft.isNotEmpty()) history += PromptMessage("user", JsonPrimitive(draft), "You")
        val inputs = PromptInputs(values, history, wi.buckets.beforeChar.map(macro), wi.buckets.afterChar.map(macro), authorNote = "")
        val assembled = promptManager.assemble(preset, inputs)
        return DomainResult.Ok(PromptBuild(assembled, activeIds.toList(), character, speaker))
    }

    private fun presetWithMacros(preset: OpenAiPreset, macro: (String) -> String): OpenAiPreset = preset.copy(
        prompts = preset.prompts.map { it.copy(content = macro(it.content)) },
    )

    private suspend fun activePreset(): OpenAiPreset {
        val id = settings.activePresetId.value
        val document = id?.let { (presets.get(it) as? DomainResult.Ok)?.value?.rawDocument }
        return document?.let { OpenAiPresetParser.parse(it) } ?: defaultPreset()
    }

    private fun defaultPreset(): OpenAiPreset {
        val prompts = listOf(
            OpenAiPrompt("system", "System", "system", "You are {{char}}.", true, raw = JsonObject(emptyMap())),
            OpenAiPrompt("scenario", "Scenario", "system", "{{scenario}}", true, raw = JsonObject(emptyMap())),
            OpenAiPrompt("worldInfoBefore", "World Info", "system", "", true, raw = JsonObject(emptyMap())),
            OpenAiPrompt("chatHistory", "Chat History", "system", "", marker = true, raw = JsonObject(emptyMap())),
        )
        return OpenAiPreset(prompts, prompts.map { OpenAiPromptOrderEntry(it.identifier, true) }, JsonObject(emptyMap()), JsonObject(emptyMap()))
    }

    private suspend fun applyRegex(text: String, character: CharacterDetail?, placement: RegexPlacement, macro: (String) -> String = { it }): String {
        val scripts = regex.globalScripts.value.mapNotNull { (regex.get(it.id) as? DomainResult.Ok)?.value }.flatMap { RegexScriptParser.parseGlobal(it.rawDocument) }
        val card = character?.let { RegexScriptParser.parseCard(it.rawDocument) }.orEmpty()
        return RegexEngine.apply(scripts + card, text, RegexApplyOptions(placement), macro)
    }

    private suspend fun saveSnapshot(current: ChatSessionSnapshot, messages: List<ChatMessage>): DomainResult<ChatSessionSnapshot> {
        val next = ChatSessionSnapshot.of(current.summary, messages, current.activePersonaId, current.boundWorldbookIds, current.integritySlug, current.chatMetadata)
        return chats.save(next, current.summary.revision)
    }

    private suspend fun hasActiveGeneration(chatId: ChatId): Boolean = activeMutex.withLock { active.containsKey(chatId) }
    private fun generationConflict(chatId: ChatId, fields: Set<String> = setOf("active")): DomainResult.Err = DomainResult.Err(DomainError.Conflict.of("generation", chatId.value, fields, "Generation or revision conflict"))
}

private fun CharacterDetail.cardData(): JsonObject {
    val root = rawDocument.root as? JsonObject ?: return JsonObject(emptyMap())
    return (root["data"] as? JsonObject) ?: root
}

private fun JsonObject.string(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun GroupActivationStrategy.toEngineStrategy(): EngineGroupActivationStrategy = when (this) {
    GroupActivationStrategy.NATURAL -> EngineGroupActivationStrategy.NATURAL
    GroupActivationStrategy.LIST -> EngineGroupActivationStrategy.LIST
    GroupActivationStrategy.POOLED -> EngineGroupActivationStrategy.POOLED
    GroupActivationStrategy.MANUAL -> EngineGroupActivationStrategy.MANUAL
}
private fun PromptMessage.toLlmMessage(): LlmMessage = LlmMessage(role, if (content is JsonPrimitive) content.content else content.toString(), name)
private inline fun <T> DomainResult<T>.mapUnit(block: (T) -> Unit): DomainResult<Unit> = when (this) {
    is DomainResult.Err -> this
    is DomainResult.Ok -> { block(value); DomainResult.Ok(Unit) }
}
private val JsonPrimitive.contentOrNull: String? get() = runCatching { content }.getOrNull()
