package com.stmini.core.engine.facade

import com.stmini.core.engine.group.GroupChatActivator
import com.stmini.core.engine.group.GroupMember
import com.stmini.core.engine.group.GroupMessage
import com.stmini.core.engine.group.GroupSettings
import com.stmini.core.engine.group.GroupActivationStrategy as EngineGroupActivationStrategy
import com.stmini.core.engine.image.ChatImageHook
import com.stmini.core.engine.macro.MacroContext
import com.stmini.core.engine.macro.MacroEngine
import com.stmini.core.engine.macro.MacroMessage
import com.stmini.core.engine.memory.ChatMemoryHook
import com.stmini.core.engine.prompt.AssembledPrompt
import com.stmini.core.engine.prompt.OpenAiPreset
import com.stmini.core.engine.prompt.OpenAiPresetParser
import com.stmini.core.engine.prompt.OpenAiPrompt
import com.stmini.core.engine.prompt.OpenAiPromptOrderEntry
import com.stmini.core.engine.prompt.PromptInputs
import com.stmini.core.engine.prompt.PromptManager
import com.stmini.core.engine.prompt.PromptDepthInjection
import com.stmini.core.engine.prompt.PromptMessage
import com.stmini.core.engine.prompt.PromptConverters
import com.stmini.core.engine.reasoning.ReasoningParser
import com.stmini.core.engine.regex.RegexApplyOptions
import com.stmini.core.engine.regex.RegexPlacement
import com.stmini.core.engine.regex.RegexScriptParser
import com.stmini.core.engine.regex.RegexEngine
import com.stmini.core.engine.worldinfo.WorldInfoActivationRequest
import com.stmini.core.engine.worldinfo.WorldInfoEngine
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import com.stmini.core.engine.worldinfo.WorldInfoParser
import com.stmini.core.engine.worldinfo.WorldInfoSettings
import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.atomic.AtomicReference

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
    private val worldInfoEngine: WorldInfoEngine = WorldInfoEngine(random = kotlin.random.Random.Default::nextDouble),
    private val groupActivator: GroupChatActivator = GroupChatActivator(kotlin.random.Random.Default),
    private val memoryHook: ChatMemoryHook? = null,
    private val chatMemoryCoordinator: ChatMemoryAtomicCoordinator? = null,
    private val mediaAttachmentStore: MediaAttachmentStore? = null,
    private val imageHook: ChatImageHook? = null,
    private val preferencesProvider: () -> ChatGenPreferences = { ChatGenPreferences() },
    private val forceRecommendedWorldbookProvider: () -> Boolean = { false },
) : ChatFacade {
    override val sessions: StateFlow<List<ChatSessionSummary>> = chats.sessions
    private val _activeSession = MutableStateFlow<ChatSessionSnapshot?>(null)
    override val activeSession: StateFlow<ChatSessionSnapshot?> = _activeSession.asStateFlow()
    private val _streamState = MutableStateFlow<GenerationStreamState>(GenerationStreamState.Idle)
    override val streamState: StateFlow<GenerationStreamState> = _streamState.asStateFlow()
    private val _events = MutableSharedFlow<ChatUiEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<ChatUiEvent> = _events.asSharedFlow()
    private val activeMutex = Mutex()
    private val mediaReferenceMutex = Mutex()
    private val chatMutexes = java.util.concurrent.ConcurrentHashMap<ChatId, Mutex>()
    private val active = LinkedHashMap<ChatId, ActiveGeneration>()

    private enum class TerminalState { COMPLETED, FAILED, CANCELLED }
    private data class ActiveGeneration(val requestId: String, val terminal: AtomicReference<TerminalState?> = AtomicReference(null), var job: Job? = null)
    private data class PromptBuild(
        val assembled: AssembledPrompt,
        val worldbookIds: List<WorldbookId>,
        val character: CharacterDetail?,
        val speaker: CharacterDetail?,
        val squashSystemMessages: Boolean,
        val presetSampling: SamplingConfig,
        val preferences: ChatGenPreferences,
    )

    private fun chatMutex(chatId: ChatId): Mutex = chatMutexes.computeIfAbsent(chatId) { Mutex() }
    private suspend fun reserveGeneration(chatId: ChatId): ActiveGeneration? = activeMutex.withLock {
        if (active.containsKey(chatId)) null else ActiveGeneration(ids.nextId("generation")).also { active[chatId] = it }
    }
    private suspend fun releaseReservation(chatId: ChatId, generation: ActiveGeneration) = withContext(NonCancellable) {
        activeMutex.withLock {
            if (active[chatId] === generation) active.remove(chatId)
        }
    }
    private fun updateActiveSession(chatId: ChatId, snapshot: ChatSessionSnapshot) {
        if (_activeSession.value?.summary?.id == chatId) _activeSession.value = snapshot
    }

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
        var attachmentIds = emptySet<String>()
        val result = chatMutex(chatId).withLock {
            val before = (chats.get(chatId) as? DomainResult.Ok)?.value
            attachmentIds = before?.messages.orEmpty().flatMap { it.attachmentRefs().map(ChatAttachmentRef::attachmentId) }.toSet()
            cancelGenerationLocked(chatId)
            val deleted = chatMemoryCoordinator?.deleteChatAndClearMemory(chatId) ?: chats.delete(chatId)
            if (deleted is DomainResult.Ok && _activeSession.value?.summary?.id == chatId) _activeSession.value = null
            deleted
        }
        if (result is DomainResult.Ok) {
            if (!hasActiveGeneration(chatId)) chatMutexes.remove(chatId)
            cleanupUnreferencedAttachments(attachmentIds)
            runCatching { imageHook?.onChatDeleted(chatId) }
        }
        return result
    }

    override suspend fun sendUserMessage(chatId: ChatId, text: String, clientMessageId: String, attachments: List<PendingUserAttachment>): DomainResult<MessageId> {
        if (attachments.isEmpty()) return sendUserMessage(chatId, text, clientMessageId)
        return chatMutex(chatId).withLock {
            if (clientMessageId.isBlank()) return@withLock DomainResult.Err(DomainError.Validation("empty_client_message_id", "Client message id cannot be blank"))
            val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
            val existing = current.messages.firstOrNull { it.extra.root.jsonObject["clientMessageId"]?.jsonPrimitive?.contentOrNull == clientMessageId }
            if (existing != null) return@withLock DomainResult.Ok(existing.id)
            for (attachment in attachments) {
                if (attachment.kind == AttachmentKind.DOCUMENT_TEXT && attachment.extractedText.isNullOrBlank()) {
                    return@withLock DomainResult.Err(DomainError.Validation("empty_document_text", "Document has no extracted text"))
                }
            }
            if (attachments.any { it.kind == AttachmentKind.IMAGE || it.kind == AttachmentKind.PDF } && mediaAttachmentStore == null) {
                return@withLock DomainResult.Err(DomainError.Validation("media_store_unavailable", "Media attachment storage is unavailable"))
            }
            val checkedMedia = attachments.map { attachment ->
                if (attachment.kind == AttachmentKind.DOCUMENT_TEXT) null else attachment.copyBytes()?.takeIf { it.isNotEmpty() && it.size.toLong() <= MAX_ATTACHMENT_BYTES }
            }
            if (attachments.indices.any { index -> attachments[index].kind != AttachmentKind.DOCUMENT_TEXT && checkedMedia[index] == null }) {
                val tooLarge = attachments.indices.any { index -> attachments[index].kind != AttachmentKind.DOCUMENT_TEXT && (attachments[index].copyBytes()?.size?.toLong() ?: 0L) > MAX_ATTACHMENT_BYTES }
                val code = if (tooLarge) "attachment_too_large" else "empty_attachment"
                val message = if (tooLarge) "Media attachment exceeds the 20 MiB limit" else "Media attachment bytes must not be empty"
                return@withLock DomainResult.Err(DomainError.Validation(code, message))
            }
            val bodyParts = mutableListOf(text.trim())
            val refs = mutableListOf<ChatAttachmentRef>()
            val storedIds = mutableListOf<String>()
            for ((index, attachment) in attachments.withIndex()) {
                when (attachment.kind) {
                    AttachmentKind.DOCUMENT_TEXT -> {
                        val extracted = attachment.extractedText.orEmpty()
                        bodyParts += "[Attachment: ${attachment.fileName}]\n$extracted"
                    }
                    AttachmentKind.IMAGE, AttachmentKind.PDF -> {
                        val store = mediaAttachmentStore!!
                        val bytes = checkedMedia[index]!!
                        val id = ids.nextId("attachment")
                        val stored = try {
                            store.put(id, bytes)
                        } catch (cancelled: CancellationException) {
                            cleanupUnreferencedAttachments(storedIds.toSet())
                            throw cancelled
                        } catch (failure: Error) {
                            cleanupUnreferencedAttachments(storedIds.toSet())
                            throw failure
                        } catch (failure: Exception) {
                            cleanupUnreferencedAttachments(storedIds.toSet())
                            return@withLock DomainResult.Err(DomainError.Validation("media_store_write_failed", failure.message ?: "Could not persist attachment"))
                        }
                        when (stored) {
                            is DomainResult.Err -> { cleanupUnreferencedAttachments(storedIds.toSet()); return@withLock stored }
                            is DomainResult.Ok -> storedIds += id
                        }
                        val fallback = when (attachment.kind) {
                            AttachmentKind.IMAGE -> attachment.fallbackText.ifBlank { "Image attachment: ${attachment.fileName}" }
                            AttachmentKind.PDF -> attachment.fallbackText.ifBlank { "PDF attachment: ${attachment.fileName}" }
                            AttachmentKind.DOCUMENT_TEXT -> error("unreachable")
                        }
                        refs += ChatAttachmentRef(id, attachment.kind, attachment.mimeType, attachment.fileName, bytes.size.toLong(), fallback, attachment.width, attachment.height)
                    }
                }
            }
            val messageText = bodyParts.filter(String::isNotBlank).joinToString("\n\n")
            if (messageText.isBlank() && refs.isEmpty()) {
                cleanupUnreferencedAttachments(storedIds.toSet())
                return@withLock DomainResult.Err(DomainError.Validation("empty_message", "Message cannot be blank"))
            }
            val reserved = reserveGeneration(chatId) ?: run { cleanupUnreferencedAttachments(storedIds.toSet()); return@withLock generationConflict(chatId) }
            var handedOff = false
            try {
                val extra = attachmentExtra(refs, clientMessageId)
                val message = ChatMessage.of(MessageId(ids.nextId("message")), "user", "You", null, messageText, listOf(messageText), 0, false, clock.nowEpochMs(), extra)
                val saved = saveSnapshot(current, current.messages + message)
                if (saved is DomainResult.Err) { cleanupUnreferencedAttachments(storedIds.toSet()); return@withLock saved }
                val snapshot = (saved as DomainResult.Ok).value
                updateActiveSession(chatId, snapshot)
                launchGeneration(chatId, snapshot, null, reserved)
                handedOff = true
                DomainResult.Ok(message.id)
            } finally {
                if (!handedOff) {
                    releaseReservation(chatId, reserved)
                    cleanupUnreferencedAttachments(storedIds.toSet())
                }
            }
        }
    }

    override suspend fun sendUserMessage(chatId: ChatId, text: String, clientMessageId: String): DomainResult<MessageId> = chatMutex(chatId).withLock {
        if (text.isBlank()) return@withLock DomainResult.Err(DomainError.Validation("empty_message", "Message cannot be blank"))
        if (clientMessageId.isBlank()) return@withLock DomainResult.Err(DomainError.Validation("empty_client_message_id", "Client message id cannot be blank"))
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        val existing = current.messages.firstOrNull { it.extra.root.jsonObject["clientMessageId"]?.jsonPrimitive?.contentOrNull == clientMessageId }
        if (existing != null) return@withLock DomainResult.Ok(existing.id)
        val reserved = reserveGeneration(chatId) ?: return@withLock generationConflict(chatId)
        var handedOff = false
        try {
            val message = ChatMessage.of(MessageId(ids.nextId("message")), "user", "You", null, text, listOf(text), 0, false, clock.nowEpochMs(), RawJsonDocument.fromJsonObject(buildJsonObject { put("clientMessageId", JsonPrimitive(clientMessageId)) }))
            val saved = saveSnapshot(current, current.messages + message)
            if (saved is DomainResult.Err) return@withLock saved
            val snapshot = (saved as DomainResult.Ok).value
            updateActiveSession(chatId, snapshot)
            launchGeneration(chatId, snapshot, null, reserved)
            handedOff = true
            DomainResult.Ok(message.id)
        } finally {
            if (!handedOff) releaseReservation(chatId, reserved)
        }
    }

    override suspend fun regenerate(chatId: ChatId, messageId: MessageId?): DomainResult<Unit> = chatMutex(chatId).withLock {
        val reserved = reserveGeneration(chatId) ?: return@withLock generationConflict(chatId)
        var handedOff = false
        try {
            val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
            val target = messageId?.let { id -> current.messages.firstOrNull { it.id == id } } ?: current.messages.lastOrNull { it.role.equals("assistant", true) }
                ?: return@withLock DomainResult.Err(DomainError.NotFound("message", messageId?.value ?: "last", "Assistant message not found"))
            val snapshotResult = saveSnapshot(current, current.messages.take(current.messages.indexOf(target)))
            if (snapshotResult is DomainResult.Err) return@withLock snapshotResult
            val snapshot = (snapshotResult as DomainResult.Ok).value
            updateActiveSession(chatId, snapshot)
            launchGeneration(chatId, snapshot, target.speakerCharacterId ?: snapshot.summary.characterId, reserved)
            handedOff = true
            DomainResult.Ok(Unit)
        } finally {
            if (!handedOff) releaseReservation(chatId, reserved)
        }
    }

    override suspend fun swipeMessage(chatId: ChatId, messageId: MessageId, swipeIndex: Int): DomainResult<Unit> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        val index = current.messages.indexOfFirst { it.id == messageId }
        if (index < 0) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val message = current.messages[index]
        if (swipeIndex !in message.swipes.indices) return@withLock DomainResult.Err(DomainError.Validation("invalid_swipe", "Swipe index is out of range"))
        val updated = ChatMessage.of(message.id, message.role, message.speakerName, message.speakerCharacterId, message.swipes[swipeIndex], message.swipes, swipeIndex, message.isSystem, message.createdAtEpochMs, message.extra)
        val messages = current.messages.toMutableList().also { it[index] = updated }
        saveSnapshot(current, messages).mapUnit { updateActiveSession(chatId, it) }
    }

    override suspend fun deleteSwipe(chatId: ChatId, messageId: MessageId, swipeIndex: Int): DomainResult<Unit> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        val index = current.messages.indexOfFirst { it.id == messageId }
        if (index < 0) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val updated = when (val removed = current.messages[index].withoutSwipe(swipeIndex)) {
            is DomainResult.Err -> return@withLock removed
            is DomainResult.Ok -> removed.value
        }
        val messages = current.messages.toMutableList().also { it[index] = updated }
        saveSnapshot(current, messages).mapUnit { updateActiveSession(chatId, it) }
    }

    override suspend fun editMessage(chatId: ChatId, messageId: MessageId, baseRevision: Long, newText: String): DomainResult<Unit> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (current.summary.revision != baseRevision) return@withLock generationConflict(chatId, setOf("revision"))
        val index = current.messages.indexOfFirst { it.id == messageId }
        if (index < 0) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val old = current.messages[index]
        val updated = ChatMessage.of(old.id, old.role, old.speakerName, old.speakerCharacterId, newText, listOf(newText), 0, old.isSystem, old.createdAtEpochMs, old.extra)
        val messages = current.messages.toMutableList().also { it[index] = updated }
        saveSnapshot(current, messages).mapUnit { updateActiveSession(chatId, it) }
    }

    override suspend fun deleteMessage(chatId: ChatId, messageId: MessageId): DomainResult<Unit> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (current.messages.none { it.id == messageId }) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val removedIds = current.messages.first { it.id == messageId }.attachmentRefs().map(ChatAttachmentRef::attachmentId).toSet()
        when (val saved = saveSnapshot(current, current.messages.filterNot { it.id == messageId })) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> {
                updateActiveSession(chatId, saved.value)
                cleanupUnreferencedAttachments(removedIds)
                DomainResult.Ok(Unit)
            }
        }
    }

    override suspend fun forkBranch(chatId: ChatId, fromMessageId: MessageId, title: String?): DomainResult<ChatSessionSnapshot> = mediaReferenceMutex.withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        val index = current.messages.indexOfFirst { it.id == fromMessageId }
        if (index < 0) return@withLock DomainResult.Err(DomainError.NotFound("message", fromMessageId.value, "Message not found"))
        val id = ChatId(ids.nextId("chat"))
        val fork = ChatSessionSnapshot.of(
            ChatSessionSummary(id, current.summary.characterId, current.summary.groupId, title?.takeIf(String::isNotBlank) ?: "${current.summary.title} (branch)", index + 1, 0L, clock.nowEpochMs()),
            current.messages.take(index + 1), current.activePersonaId, current.boundWorldbookIds, current.integritySlug, current.chatMetadata,
        )
        when (val saved = chatMemoryCoordinator?.forkChatAndInvalidateMemory(chatId, fork) ?: chats.save(fork, null)) { is DomainResult.Err -> saved; is DomainResult.Ok -> { _activeSession.value = saved.value; saved } }
    }

    override suspend fun triggerGroupTurn(chatId: ChatId, forcedSpeakerId: CharacterId?): DomainResult<Unit> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        val groupId = current.summary.groupId ?: return@withLock DomainResult.Err(DomainError.Validation("not_group_session", "Session is not a group session"))
        val group = when (val result = groups.get(groupId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (forcedSpeakerId != null && forcedSpeakerId !in group.summary.memberIds) {
            return@withLock DomainResult.Err(DomainError.Validation("invalid_group_speaker", "Forced speaker must be a group member"))
        }
        val members = group.summary.memberIds.mapNotNull { id ->
            val character = (characters.get(id) as? DomainResult.Ok)?.value ?: return@mapNotNull null
            GroupMember(id.value, character.summary.name, enabled = id !in group.disabledMemberIds)
        }
        val selected = forcedSpeakerId?.let { listOf(it.value) } ?: groupActivator.select(members, current.messages.map { GroupMessage(it.speakerCharacterId?.value, it.text, it.role.equals("user", true), it.isSystem) }, current.messages.lastOrNull()?.text.orEmpty(), GroupSettings(group.summary.activationStrategy.toEngineStrategy(), group.disabledMemberIds.map { it.value }.toSet(), group.allowSelfResponses))
        val speaker = selected.firstOrNull()?.let(::CharacterId) ?: return@withLock DomainResult.Err(DomainError.Validation("no_group_speaker", "No group member can speak"))
        val reserved = reserveGeneration(chatId) ?: return@withLock generationConflict(chatId)
        var handedOff = false
        try {
            launchGeneration(chatId, current, speaker, reserved)
            handedOff = true
            DomainResult.Ok(Unit)
        } finally {
            if (!handedOff) releaseReservation(chatId, reserved)
        }
    }

    override suspend fun bindSessionResources(chatId: ChatId, baseRevision: Long, personaId: OptionalField<PersonaId?>, worldbookIds: OptionalField<List<WorldbookId>>): DomainResult<ChatSessionSnapshot> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (current.summary.revision != baseRevision) return@withLock generationConflict(chatId, setOf("revision"))
        val persona = when (personaId) { is OptionalField.Unset -> current.activePersonaId; is OptionalField.Explicit -> personaId.value }
        val books = when (worldbookIds) { is OptionalField.Unset -> current.boundWorldbookIds; is OptionalField.Explicit -> worldbookIds.value.distinct() }
        val next = ChatSessionSnapshot.of(current.summary, current.messages, persona, books, current.integritySlug, current.chatMetadata)
        when (val saved = chats.save(next, baseRevision)) { is DomainResult.Err -> saved; is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); saved } }
    }

    override suspend fun cancelGeneration(chatId: ChatId): DomainResult<Unit> = chatMutex(chatId).withLock {
        cancelGenerationLocked(chatId)
        DomainResult.Ok(Unit)
    }

    private suspend fun cancelGenerationLocked(chatId: ChatId) {
        val generation = activeMutex.withLock { active[chatId] } ?: return
        if (!generation.terminal.compareAndSet(null, TerminalState.CANCELLED)) return
        generation.job?.cancelAndJoin()
        activeMutex.withLock { if (active[chatId] === generation) active.remove(chatId) }
        withContext(NonCancellable) {
            _streamState.value = GenerationStreamState.Cancelled(generation.requestId, chatId)
            _events.emit(ChatUiEvent.GenerationCancelled(generation.requestId, chatId))
        }
    }

    override suspend fun renderMessagesForDisplay(chatId: ChatId): DomainResult<Map<MessageId, String>> {
        val snapshot = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val character = snapshot.summary.characterId?.let { id ->
            when (val result = characters.get(id)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        }
        val cardData = character?.cardData() ?: JsonObject(emptyMap())
        val persona = snapshot.activePersonaId?.let { (personas.get(it) as? DomainResult.Ok)?.value }
        val macroContext = MacroContext(
            char = character?.summary?.name.orEmpty(), user = "You", original = "",
            description = cardData.string("description"), personality = cardData.string("personality"),
            scenario = cardData.string("scenario"), persona = persona?.description.orEmpty(),
            messages = snapshot.messages.map { MacroMessage(it.text, it.role.equals("user", true), it.isSystem) },
            chatSeed = snapshot.summary.id.value,
        )
        val macro: (String) -> String = { value -> macroEngine.evaluate(value, macroContext).text }
        val rendered = linkedMapOf<MessageId, String>()
        snapshot.messages.forEachIndexed { index, message ->
            val depth = snapshot.messages.size - index - 1
            rendered[message.id] = applyRegex(
                macro(visibleTextWithoutReasoning(message.text)), character, RegexPlacement.AI_OUTPUT, macro,
                isMarkdown = true, depth = depth,
            )
        }
        return DomainResult.Ok(rendered)
    }

    override suspend fun previewPrompt(chatId: ChatId, draftInput: String?): DomainResult<PromptPreviewSnapshot> {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        return when (val built = buildPrompt(current, draftInput, current.summary.characterId)) {
            is DomainResult.Err -> DomainResult.Err(built.error)
            is DomainResult.Ok -> DomainResult.Ok(PromptPreviewSnapshot.of(chatId, built.value.assembled.messages.filter { it.role == "system" }.map { it.toLlmMessage() }, built.value.assembled.toLlmMessages().filter { it.role != "system" }, built.value.worldbookIds, built.value.assembled.tokenCount))
        }
    }

    private suspend fun launchGeneration(chatId: ChatId, snapshot: ChatSessionSnapshot, speakerId: CharacterId?, generation: ActiveGeneration) {
        generation.job = scope.launch(start = CoroutineStart.LAZY) { generate(chatId, snapshot, speakerId, generation) }
        generation.job?.start()
    }


    private suspend fun generate(chatId: ChatId, snapshot: ChatSessionSnapshot, speakerId: CharacterId?, generation: ActiveGeneration) {
        try {
            _events.emit(ChatUiEvent.GenerationStarted(generation.requestId, chatId))
            _streamState.value = GenerationStreamState.Streaming(generation.requestId, chatId, "", "")
            var built = when (val result = buildPrompt(snapshot, null, speakerId ?: snapshot.summary.characterId)) {
                is DomainResult.Err -> { finishFailure(generation, chatId, result.error); return }
                is DomainResult.Ok -> result.value
            }
            val query = snapshot.messages.lastOrNull { it.role.equals("user", true) }?.text.orEmpty()
            if (memoryHook != null && query.isNotBlank()) {
                try {
                    when (val recalled = memoryHook.recallContext(chatId, snapshot.summary.characterId, query)) {
                        is DomainResult.Ok -> if (recalled.value.isNotBlank()) {
                            val block = PromptMessage("system", JsonPrimitive("Relevant long-term memories\n${recalled.value}"))
                            built = built.copy(assembled = built.assembled.copy(messages = listOf(block) + built.assembled.messages))
                        }
                        is DomainResult.Err -> System.err.println("Memory recall failed for ${chatId.value}: ${recalled.error.message}")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    System.err.println("Memory recall failed for ${chatId.value}: ${failure.message ?: failure::class.simpleName}")
                }
            }
            val globalDefaultSampling = SamplingConfig.of(
                temperature = built.preferences.defaultTemperature,
                topP = built.preferences.defaultTopP,
                topK = built.preferences.defaultTopK,
                maxOutputTokens = built.preferences.defaultMaxResponseTokens,
                presencePenalty = built.preferences.defaultPresencePenalty,
                frequencyPenalty = built.preferences.defaultFrequencyPenalty,
            )
            val plan = when (val result = resolver.resolvePlan(
                PlanResolveRequest(
                    sessionKey = chatId.value,
                    presetSamplingOverride = built.presetSampling,
                    globalDefaultSampling = globalDefaultSampling,
                ),
            )) {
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
            val requestedPrompt = if (built.squashSystemMessages) {
                PromptConverters.squashSystemMessages(built.assembled.messages)
            } else {
                built.assembled.messages
            }
            val requestedMessages = requestedPrompt.map { it.toLlmMessage() }
            llm.stream(plan, LlmRequest.of(chatId.value, requestedMessages, SamplingConfig.of(), built.preferences.streamEnabled)).collect { event ->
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
            val reasoning = applyRegex(thinking.toString().ifBlank { finalParsed.reasoning }, built.character, RegexPlacement.REASONING)
            val speaker = built.speaker ?: built.character
            val assistant = ChatMessage.of(
                MessageId(ids.nextId("message")), "assistant", speaker?.summary?.name ?: "Assistant", speaker?.summary?.id,
                text, listOf(text), 0, false, clock.nowEpochMs(), RawJsonDocument.fromJsonObject(buildJsonObject {
                    put("thinking", JsonPrimitive(reasoning))
                    put("reasoning", JsonPrimitive(reasoning))
                }),
            )
            var memorySnapshot: ChatSessionSnapshot? = null
            chatMutex(chatId).withLock {
                if (generation.terminal.get() != TerminalState.CANCELLED) {
                    when (val saved = saveSnapshot(snapshot, snapshot.messages + assistant)) {
                        is DomainResult.Err -> finishFailure(generation, chatId, saved.error)
                        is DomainResult.Ok -> if (generation.terminal.compareAndSet(null, TerminalState.COMPLETED)) {
                            updateActiveSession(chatId, saved.value)
                            activeMutex.withLock { if (active[chatId] === generation) active.remove(chatId) }
                            _streamState.value = GenerationStreamState.Completed(generation.requestId, chatId, assistant.id)
                            _events.emit(ChatUiEvent.GenerationCompleted(generation.requestId, chatId, assistant.id))
                            memorySnapshot = saved.value
                        }
                    }
                }
            }
            memorySnapshot?.let { completedSnapshot ->
                scope.launch {
                    try {
                        memoryHook?.onTurnCompleted(chatId, completedSnapshot.summary.characterId, completedSnapshot)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        System.err.println("Post-turn memory distillation failed for ${chatId.value}: ${failure.message ?: failure::class.simpleName}")
                    }
                }
                scope.launch {
                    try {
                        imageHook?.onAssistantReply(chatId, assistant)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        System.err.println("Post-turn image planning failed for ${chatId.value}: ${failure.message ?: failure::class.simpleName}")
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            if (generation.terminal.compareAndSet(null, TerminalState.CANCELLED)) withContext(NonCancellable) { finishCancelled(generation, chatId) }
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
        if (!generation.terminal.compareAndSet(null, TerminalState.FAILED)) return
        _streamState.value = GenerationStreamState.Failed(generation.requestId, chatId, error)
        _events.emit(ChatUiEvent.GenerationFailed(generation.requestId, chatId, error))
    }

    private class GenerationFailure(val error: DomainError.LlmFailure) : RuntimeException()

    private suspend fun buildPrompt(snapshot: ChatSessionSnapshot, draftInput: String?, speakerId: CharacterId?): DomainResult<PromptBuild> {
        val characterId = speakerId ?: snapshot.summary.characterId
        val character = characterId?.let { when (val result = characters.get(it)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } }
        val speaker = speakerId?.let { when (val result = characters.get(it)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } }
        val resolvedPersonaId = snapshot.activePersonaId ?: personas.personas.value.firstOrNull { it.isDefault }?.id
        val persona = resolvedPersonaId?.let { (personas.get(it) as? DomainResult.Ok)?.value }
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
        val personaWorldbookId = (persona?.rawDocument?.root as? JsonObject)?.get("worldbookId")
            ?.let { it as? JsonPrimitive }?.contentOrNull?.takeIf(String::isNotBlank)?.let(::WorldbookId)
        if (personaWorldbookId != null && worldbooks.worldbooks.value.any { it.id == personaWorldbookId }) {
            activeIds += personaWorldbookId
        }
        val entries = mutableListOf<WorldInfoEntry>()
        character?.let { entries += WorldInfoParser.parse(it.rawDocument, "character:${it.summary.id.value}") }
        val prefs = preferencesProvider()
        var scanDepthOpt: Int? = null
        var tokenBudgetOpt: Int? = null
        var recursiveOpt: Boolean? = null
        var caseSensitiveOpt: Boolean? = null
        var matchWholeWordsOpt: Boolean? = null
        for (id in activeIds) {
            when (val result = worldbooks.get(id)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> {
                    val doc = result.value.rawDocument
                    entries += WorldInfoParser.parse(doc, "worldbook:${id.value}")
                    val wbRoot = doc.root as? JsonObject
                    if (wbRoot != null) {
                        val sd = (wbRoot["scan_depth"] ?: wbRoot["scanDepth"])?.let { it as? JsonPrimitive }?.intOrNull
                        if (sd != null && sd >= 0) scanDepthOpt = if (scanDepthOpt == null) sd else maxOf(scanDepthOpt, sd)
                        val tb = (wbRoot["token_budget"] ?: wbRoot["tokenBudget"])?.let { it as? JsonPrimitive }?.intOrNull
                        if (tb != null && tb > 0) tokenBudgetOpt = if (tokenBudgetOpt == null) tb else minOf(tokenBudgetOpt, tb)
                        val rec = (wbRoot["recursive_scanning"] ?: wbRoot["recursiveScanning"])?.let { it as? JsonPrimitive }?.booleanOrNull
                        if (rec != null) recursiveOpt = if (recursiveOpt == true) true else rec
                        val cs = (wbRoot["case_sensitive"] ?: wbRoot["caseSensitive"])?.let { it as? JsonPrimitive }?.booleanOrNull
                        if (cs != null) caseSensitiveOpt = if (caseSensitiveOpt == true) true else cs
                        val mww = (wbRoot["match_whole_words"] ?: wbRoot["matchWholeWords"])?.let { it as? JsonPrimitive }?.booleanOrNull
                        if (mww != null) matchWholeWordsOpt = if (matchWholeWordsOpt == true) true else mww
                    }
                }
            }
        }
        val forceRecommended = forceRecommendedWorldbookProvider()
        var effectiveRecursive = recursiveOpt ?: prefs.worldInfoRecursive
        var effectiveScanDepth = scanDepthOpt ?: prefs.worldInfoScanDepth.coerceAtLeast(0)
        var effectiveMaxRecursionSteps = prefs.worldInfoMaxRecursionSteps.coerceAtLeast(0)
        if (forceRecommended) {
            effectiveRecursive = true
            effectiveScanDepth = maxOf(effectiveScanDepth, 4)
            effectiveMaxRecursionSteps = maxOf(effectiveMaxRecursionSteps, 4)
        }
        val wiSettings = WorldInfoSettings(
            recursive = effectiveRecursive,
            maxRecursionSteps = effectiveMaxRecursionSteps,
            budget = tokenBudgetOpt ?: prefs.worldInfoTokenBudget.coerceAtLeast(1),
            caseSensitive = caseSensitiveOpt ?: prefs.worldInfoCaseSensitive,
            matchWholeWords = matchWholeWordsOpt ?: prefs.worldInfoMatchWholeWords,
        )
        val chatForScan = snapshot.messages.map { message ->
            val visible = visibleTextWithoutReasoning(message.text)
            applyRegex(visible, character, RegexPlacement.WORLD_INFO, macro, isPrompt = true)
        }
        val scannedDraft = if (draft.isNotEmpty()) applyRegex(draft, character, RegexPlacement.WORLD_INFO, macro, isPrompt = true) else ""
        val scanChat = (if (scannedDraft.isNotEmpty()) chatForScan + scannedDraft else chatForScan).reversed()
        val scanEntries = entries.map { entry -> entry.copy(content = applyRegex(entry.content, character, RegexPlacement.WORLD_INFO, macro, isPrompt = true)) }
        val wi = worldInfoEngine.activate(WorldInfoActivationRequest(
            entries = scanEntries, chat = scanChat, turn = snapshot.messages.count { it.role.equals("user", true) },
            settings = wiSettings, scanDepth = effectiveScanDepth,
            personaDescription = persona?.description.orEmpty(), characterDescription = character?.description.orEmpty(), characterPersonality = character?.personality.orEmpty(),
            scenario = character?.scenario.orEmpty(), creatorNotes = character?.creatorNotes.orEmpty(),
        ))
        val rawPreset = activePreset()
        val presetSampling = extractPresetSampling(rawPreset)
        val effectiveMaxResponse = (presetSampling.maxOutputTokens ?: prefs.defaultMaxResponseTokens ?: 0).coerceAtLeast(0)
        val preset = presetWithMacros(rawPreset, macro)
        val values = linkedMapOf(
            "system" to macro("You are {{char}}."),
            "charName" to (speaker?.summary?.name ?: character?.summary?.name.orEmpty()), "userName" to "You", "description" to macro(character?.description.orEmpty()),
            "personality" to macro(character?.personality.orEmpty()), "scenario" to macro(character?.scenario.orEmpty()), "persona" to macro(persona?.description.orEmpty()),
            "char" to (speaker?.summary?.name ?: character?.summary?.name.orEmpty()), "user" to "You",
        )
        val history = snapshot.messages.mapIndexed { index, message ->
            val depth = snapshot.messages.size - index - 1
            val body = applyRegex(macro(visibleTextWithoutReasoning(message.text)), character,
                if (message.role == "user") RegexPlacement.USER_INPUT else RegexPlacement.AI_OUTPUT,
                macro, isPrompt = true, depth = depth)
            PromptMessage(if (message.role == "user") "user" else message.role, JsonPrimitive(body), message.speakerName.takeIf(String::isNotBlank), attachments = message.attachmentRefs().map { ref ->
                LlmAttachmentPart.ofReference(ref.attachmentId, ref.kind, ref.mimeType, ref.fileName, ref.sizeBytes, ref.fallbackText)
            })
        }.toMutableList()
        if (draft.isNotEmpty()) history += PromptMessage("user", JsonPrimitive(draft), "You")
        val inputs = PromptInputs(
            values, history, wi.buckets.beforeChar.map(macro), wi.buckets.afterChar.map(macro), authorNote = "",
            worldInfoDepth = wi.buckets.atDepth.flatMap { bucket -> bucket.contents.map { PromptDepthInjection(bucket.depth, bucket.role, macro(it)) } },
            worldInfoAnBefore = wi.buckets.beforeAn.map(macro), worldInfoAnAfter = wi.buckets.afterAn.map(macro),
            worldInfoEmBefore = wi.buckets.beforeEm.map(macro), worldInfoEmAfter = wi.buckets.afterEm.map(macro),
        )
        val assembled = promptManager.assemble(preset, inputs, maxContext = prefs.maxContextTokens.coerceAtLeast(1), maxResponse = effectiveMaxResponse)
        return DomainResult.Ok(PromptBuild(assembled, activeIds.toList(), character, speaker, preset.raw["squash_system_messages"]?.jsonPrimitive?.booleanOrNull == true, presetSampling, prefs))
    }

    private fun extractPresetSampling(preset: OpenAiPreset): SamplingConfig {
        val raw = preset.raw
        fun numDouble(key: String): Double? = (raw[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
            ?: (raw[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        fun numInt(key: String): Int? = (raw[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: (raw[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        return SamplingConfig.of(
            temperature = numDouble("temperature"),
            topP = numDouble("top_p"),
            topK = numInt("top_k"),
            maxOutputTokens = numInt("openai_max_tokens"),
            presencePenalty = numDouble("presence_penalty"),
            frequencyPenalty = numDouble("frequency_penalty"),
        )
    }

    private fun presetWithMacros(preset: OpenAiPreset, macro: (String) -> String): OpenAiPreset = preset.copy(
        prompts = preset.prompts.map { it.copy(content = macro(it.content)) },
    )

    private fun visibleTextWithoutReasoning(text: String): String {
        var visible = text
        while (true) {
            val parsed = ReasoningParser.parseStreaming(visible, strict = false)
            if (!parsed.matched) break
            visible = parsed.content
        }
        return visible
    }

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

    private suspend fun applyRegex(
        text: String,
        character: CharacterDetail?,
        placement: RegexPlacement,
        macro: (String) -> String = { it },
        isMarkdown: Boolean = false,
        isPrompt: Boolean = false,
        isEdit: Boolean = false,
        depth: Int? = null,
    ): String {
        val scripts = regex.globalScripts.value.mapNotNull { (regex.get(it.id) as? DomainResult.Ok)?.value }.flatMap { RegexScriptParser.parseGlobal(it.rawDocument) }
        val card = character?.let { RegexScriptParser.parseCard(it.rawDocument) }.orEmpty()
        return RegexEngine.apply(scripts + card, text, RegexApplyOptions(placement, isMarkdown, isPrompt, isEdit, depth), macro)
    }

    private suspend fun cleanupUnreferencedAttachments(attachmentIds: Set<String>): Unit = mediaReferenceMutex.withLock {
        val store = mediaAttachmentStore ?: return@withLock
        if (attachmentIds.isEmpty()) return@withLock
        val liveIds = mutableSetOf<String>()
        var cursor: String? = null
        try {
            do {
                val page = when (val result = chats.listPage(PageRequest(limit = 200, cursor = cursor))) {
                    is DomainResult.Err -> return
                    is DomainResult.Ok -> result.value
                }
                for (summary in page.items) {
                    val snapshot = when (val result = chats.get(summary.id)) {
                        is DomainResult.Err -> return
                        is DomainResult.Ok -> result.value
                    }
                    snapshot.messages.forEach { message -> liveIds += message.attachmentRefs().map(ChatAttachmentRef::attachmentId) }
                }
                cursor = page.nextCursor
            } while (cursor != null)
            for (id in attachmentIds - liveIds) {
                try {
                    store.delete(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Error) {
                    throw failure
                } catch (_: Exception) {
                    // Blob cleanup is best effort and must not interrupt chat deletion.
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Error) {
            throw failure
        } catch (_: Exception) {
            // Preserve the primary chat operation when reference scanning is unavailable.
        }
    }

    private fun attachmentExtra(refs: List<ChatAttachmentRef>, clientMessageId: String): RawJsonDocument {
        val fields = LinkedHashMap((RawJsonDocument.empty().root as JsonObject).toMap())
        fields["clientMessageId"] = JsonPrimitive(clientMessageId)
        if (refs.isNotEmpty()) fields[ATTACHMENT_EXTRA_KEY] = JsonArray(refs.map(::encodeAttachmentRef))
        return RawJsonDocument.fromJsonObject(JsonObject(fields))
    }

    private fun encodeAttachmentRef(ref: ChatAttachmentRef): JsonObject = buildJsonObject {
        put("attachmentId", JsonPrimitive(ref.attachmentId)); put("kind", JsonPrimitive(ref.kind.name)); put("mimeType", JsonPrimitive(ref.mimeType))
        put("fileName", JsonPrimitive(ref.fileName)); put("sizeBytes", JsonPrimitive(ref.sizeBytes)); put("fallbackText", JsonPrimitive(ref.fallbackText))
        ref.width?.let { put("width", JsonPrimitive(it)) }; ref.height?.let { put("height", JsonPrimitive(it)) }
    }

    private fun ChatMessage.attachmentRefs(): List<ChatAttachmentRef> = try {
        val items = (extra.root as? JsonObject)?.get(ATTACHMENT_EXTRA_KEY) as? JsonArray ?: return emptyList()
        items.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val kind = obj["kind"]?.jsonPrimitive?.contentOrNull?.let { runCatching { AttachmentKind.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
            val id = obj["attachmentId"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            ChatAttachmentRef(id, kind, obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty(), obj["fileName"]?.jsonPrimitive?.contentOrNull.orEmpty(), obj["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L, obj["fallbackText"]?.jsonPrimitive?.contentOrNull.orEmpty(), obj["width"]?.jsonPrimitive?.intOrNull, obj["height"]?.jsonPrimitive?.intOrNull)
        }
    } catch (_: Exception) { emptyList() }

    private suspend fun saveSnapshot(current: ChatSessionSnapshot, messages: List<ChatMessage>): DomainResult<ChatSessionSnapshot> {
        val next = ChatSessionSnapshot.of(current.summary.copy(messageCount = messages.size), messages, current.activePersonaId, current.boundWorldbookIds, current.integritySlug, current.chatMetadata)
        return chats.save(next, current.summary.revision)
    }

    private suspend fun hasActiveGeneration(chatId: ChatId): Boolean = activeMutex.withLock { active.containsKey(chatId) }
    private fun generationConflict(chatId: ChatId, fields: Set<String> = setOf("active")): DomainResult.Err = DomainResult.Err(DomainError.Conflict.of("generation", chatId.value, fields, "Generation or revision conflict"))
    companion object {
        private const val ATTACHMENT_EXTRA_KEY = "stmini_attachments"
        private const val MAX_ATTACHMENT_BYTES = 64L * 1024L * 1024L
    }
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
private fun PromptMessage.toLlmMessage(): LlmMessage = LlmMessage(role, content.textContent(), name, attachments)
private fun JsonElement.textContent(): String = when (this) {
    is JsonPrimitive -> content
    is JsonObject -> this["text"]?.let { if (it is JsonPrimitive) it.content else "" }.orEmpty()
    is JsonArray -> joinToString("\n\n") { it.textContent() }
}
private inline fun <T> DomainResult<T>.mapUnit(block: (T) -> Unit): DomainResult<Unit> = when (this) {
    is DomainResult.Err -> this
    is DomainResult.Ok -> { block(value); DomainResult.Ok(Unit) }
}
private val JsonPrimitive.contentOrNull: String? get() = runCatching { content }.getOrNull()
