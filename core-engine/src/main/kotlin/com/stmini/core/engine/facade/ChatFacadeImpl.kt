package com.stmini.core.engine.facade

import com.stmini.core.engine.ejs.EjsChatMessage
import com.stmini.core.engine.ejs.EjsCharacterInfo
import com.stmini.core.engine.ejs.EjsEvaluationContext
import com.stmini.core.engine.ejs.EjsFeatures
import com.stmini.core.engine.ejs.EjsInitialVariablesResult
import com.stmini.core.engine.ejs.EjsInjectionSession
import com.stmini.core.engine.ejs.EjsMacroExpander
import com.stmini.core.engine.ejs.EjsPresetPrompt
import com.stmini.core.engine.ejs.EjsPromptMessage
import com.stmini.core.engine.ejs.EjsRegexPlacement
import com.stmini.core.engine.ejs.EjsRegexRunner
import com.stmini.core.engine.ejs.EjsTempRegexManager
import com.stmini.core.engine.ejs.EjsTemplateEngine
import com.stmini.core.engine.ejs.EjsValue
import com.stmini.core.engine.ejs.EjsValues
import com.stmini.core.engine.ejs.EjsVariableSnapshot
import com.stmini.core.engine.ejs.EjsVariableStore
import com.stmini.core.engine.ejs.InMemoryEjsWorldInfoProvider
import com.stmini.core.engine.ejs.SimpleEjsHostDataProvider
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
import com.stmini.core.engine.prompt.PromptInjectionSpec
import com.stmini.core.engine.prompt.OpenAiPresetParser
import com.stmini.core.engine.prompt.OpenAiPrompt
import com.stmini.core.engine.prompt.OpenAiPromptOrderEntry
import com.stmini.core.engine.prompt.PromptInputs
import com.stmini.core.engine.prompt.PromptManager
import com.stmini.core.engine.prompt.PromptDepthInjection
import com.stmini.core.engine.prompt.PromptMessage
import com.stmini.core.engine.prompt.PromptConverters
import com.stmini.core.engine.prompt.PromptNames
import com.stmini.core.engine.tokenizer.ItemizedPromptBreakdown
import com.stmini.core.engine.tokenizer.PromptTokenCategory
import com.stmini.core.engine.tokenizer.TokenizerEngine
import com.stmini.core.engine.reasoning.ReasoningParser
import com.stmini.core.engine.reasoning.ReasoningTemplateCatalog
import com.stmini.core.engine.regex.RegexApplyOptions
import com.stmini.core.engine.regex.RegexPlacement
import com.stmini.core.engine.regex.RegexScript
import com.stmini.core.engine.regex.RegexScriptParser
import com.stmini.core.engine.regex.RegexEngine
import com.stmini.core.engine.regex.StreamRegexSession
import com.stmini.core.engine.stscript.StscriptClosure
import com.stmini.core.engine.stscript.StscriptExecutor
import com.stmini.core.engine.stscript.StscriptPromptInjection
import com.stmini.core.engine.stscript.StscriptPromptInjectionStore
import com.stmini.core.engine.worldinfo.WorldInfoActivationRequest
import com.stmini.core.engine.worldinfo.WorldInfoActivationTrace
import com.stmini.core.engine.worldinfo.WorldInfoTraceStore
import com.stmini.core.engine.worldinfo.WorldInfoEngine
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import com.stmini.core.engine.worldinfo.WorldInfoParser
import com.stmini.core.engine.worldinfo.WorldInfoSettings
import com.stmini.core.engine.worldinfo.WorldInfoTimedState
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
import kotlinx.serialization.json.contentOrNull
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
    private val worldInfoEngine: WorldInfoEngine? = null,
    private val groupActivator: GroupChatActivator = GroupChatActivator(kotlin.random.Random.Default),
    private val memoryHook: ChatMemoryHook? = null,
    private val chatMemoryCoordinator: ChatMemoryAtomicCoordinator? = null,
    private val mediaAttachmentStore: MediaAttachmentStore? = null,
    private val imageHook: ChatImageHook? = null,
    private val preferencesProvider: () -> ChatGenPreferences = { ChatGenPreferences() },
    private val forceRecommendedWorldbookProvider: () -> Boolean = { false },
    private val ejsEngine: EjsTemplateEngine = EjsTemplateEngine(),
    private val tokenizerEngine: TokenizerEngine = TokenizerEngine(),
    private val globalAuthorsNoteProvider: (() -> AuthorsNoteConfig?)? = null,
    private val injectionStore: StscriptPromptInjectionStore = StscriptPromptInjectionStore.shared,
    private val injectionFilterEvaluator: suspend (StscriptClosure) -> Boolean = { closure -> StscriptExecutor().evaluateFilter(closure) },
    val generationInterceptors: GenerationInterceptorRegistry = GenerationInterceptorRegistry(),
    private val eventSink: suspend (TavernEvent) -> Unit = {},
    private val swipeDeletionHook: suspend (SwipeDeletion) -> Unit = {},
    private val scheduledTaskHook: (suspend (ChatId, String, Int) -> Unit)? = null,
    private val traceStore: WorldInfoTraceStore = WorldInfoTraceStore.shared,
    private val imageCaptionHook: (suspend (attachmentId: String, mimeType: String, modelSupportsVision: Boolean) -> String?)? = null,
    private val dataBankInjectionHook: (suspend (queryText: String, characterId: String?, chatId: String?) -> String?)? = null,
    private val creativeInjectionHook: (suspend (chatId: String) -> String?)? = null,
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
        val planResult: DomainResult<GenerationPlan>,
        val updatedChatMetadata: RawJsonDocument,
        val worldInfoEntryIds: List<String> = emptyList(),
        val worldInfoTraces: List<WorldInfoActivationTrace> = emptyList(),
        val modelId: String = "",
    )

    private data class ActiveWorldInfo(
        val activeIds: List<WorldbookId>,
        val entries: List<WorldInfoEntry>,
        val entriesByBook: Map<String, List<WorldInfoEntry>>,
        val scanDepthOpt: Int?,
        val tokenBudgetOpt: Int?,
        val recursiveOpt: Boolean?,
        val caseSensitiveOpt: Boolean?,
        val matchWholeWordsOpt: Boolean?,
    )

    private data class EjsContextHolder(
        val context: EjsEvaluationContext,
        val initialVariables: EjsInitialVariablesResult,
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

    /** Emits a chat-scoped event to the injected runtime bridge; listener failures never break chat flow. */
    private suspend fun emitTavernEvent(type: String, chatId: ChatId, payload: Map<String, String> = emptyMap()) {
        try {
            eventSink(TavernEvent.of(type, chatId, payload))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Event observers must not break generation or persistence.
        }
    }

    /** Best-effort async hook for local scheduled task triggers; never blocks or breaks chat flow. */
    private fun notifyScheduledTaskHook(chatId: ChatId, event: String, floor: Int) {
        val hook = scheduledTaskHook ?: return
        scope.launch {
            try {
                hook(chatId, event, floor.coerceAtLeast(-1))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Scheduled task observers must never break generation or persistence.
            }
        }
    }

    private suspend fun emitSwipeDeletion(deletion: SwipeDeletion) {
        try {
            swipeDeletionHook(deletion)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // The persisted swipe deletion already succeeded; keep the chat state intact.
        }
    }

    /** Assembles a realtime SillyTavern.getContext() snapshot for [chatId]. */
    suspend fun tavernContextSnapshot(
        chatId: ChatId,
        model: String = "",
        variables: RawJsonDocument = RawJsonDocument.empty(),
        userName: String = "You",
    ): DomainResult<TavernContextSnapshot> {
        val snapshot = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val character = snapshot.summary.characterId?.let { id ->
            when (val result = characters.get(id)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
        }
        return DomainResult.Ok(TavernContextAssembler.assemble(
            snapshot = snapshot,
            character = character,
            userName = userName,
            model = model,
            variables = variables,
        ))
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
            is DomainResult.Ok -> {
                _activeSession.value = saved.value
                emitTavernEvent(TavernEventType.CHAT_CHANGED, id, mapOf("reason" to "created", "characterId" to characterId.value))
                notifyScheduledTaskHook(id, "character_init", saved.value.messages.lastIndex)
                saved
            }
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
            is DomainResult.Ok -> {
                _activeSession.value = saved.value
                emitTavernEvent(TavernEventType.CHAT_CHANGED, id, mapOf("reason" to "created", "groupId" to groupId.value))
                notifyScheduledTaskHook(id, "character_init", saved.value.messages.lastIndex)
                saved
            }
        }
    }

    override suspend fun openSession(chatId: ChatId): DomainResult<ChatSessionSnapshot> = when (val result = chats.get(chatId)) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> {
            val previous = _activeSession.value?.summary?.id?.value
            _activeSession.value = result.value
            emitTavernEvent(TavernEventType.CHAT_CHANGED, chatId, buildMap {
                put("reason", "opened")
                result.value.summary.characterId?.value?.let { put("characterId", it) }
                result.value.summary.groupId?.value?.let { put("groupId", it) }
                previous?.let { put("previousChatId", it) }
            })
            if (previous != chatId.value) notifyScheduledTaskHook(chatId, "chat_changed", result.value.messages.lastIndex)
            result
        }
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
            injectionStore.flush(chatId.value)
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
                emitTavernEvent(TavernEventType.MESSAGE_SENT, chatId, mapOf("messageId" to message.id.value, "role" to "user"))
                emitTavernEvent(TavernEventType.USER_MESSAGE_RENDERED, chatId, mapOf("messageId" to message.id.value))
                launchGeneration(chatId, snapshot, null, reserved)
                handedOff = true
                notifyScheduledTaskHook(chatId, "after_user", snapshot.messages.lastIndex)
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
            emitTavernEvent(TavernEventType.MESSAGE_SENT, chatId, mapOf("messageId" to message.id.value, "role" to "user"))
            emitTavernEvent(TavernEventType.USER_MESSAGE_RENDERED, chatId, mapOf("messageId" to message.id.value))
            launchGeneration(chatId, snapshot, null, reserved)
            handedOff = true
            notifyScheduledTaskHook(chatId, "after_user", snapshot.messages.lastIndex)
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
            val remaining = current.messages.take(current.messages.indexOf(target))
            val remainingTurn = remaining.count { it.role.equals("user", true) }
            val rolledMetadata = withTimedState(current.chatMetadata, readTimedState(current.chatMetadata).rollbackForRegenerate(remainingTurn))
            val snapshotResult = saveSnapshot(current, remaining, rolledMetadata)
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
        val turn = current.messages.count { it.role.equals("user", true) }
        val rolledMetadata = withTimedState(current.chatMetadata, readTimedState(current.chatMetadata).rollbackForRegenerate(turn))
        val saved = saveSnapshot(current, messages, rolledMetadata)
        if (saved is DomainResult.Ok) {
            updateActiveSession(chatId, saved.value)
            emitTavernEvent(TavernEventType.MESSAGE_SWIPED, chatId, mapOf("messageId" to messageId.value, "swipeIndex" to swipeIndex.toString()))
        }
        saved.mapUnit { }
    }

    override suspend fun deleteSwipe(chatId: ChatId, messageId: MessageId, swipeIndex: Int): DomainResult<Unit> {
        var deletion: SwipeDeletion? = null
        val result = chatMutex(chatId).withLock {
            val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
            val index = current.messages.indexOfFirst { it.id == messageId }
            if (index < 0) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
            val original = current.messages[index]
            val updated = when (val removed = original.withoutSwipe(swipeIndex)) {
                is DomainResult.Err -> return@withLock removed
                is DomainResult.Ok -> removed.value
            }
            val messages = current.messages.toMutableList().also { it[index] = updated }
            when (val saved = saveSnapshot(current, messages)) {
                is DomainResult.Err -> saved
                is DomainResult.Ok -> {
                    updateActiveSession(chatId, saved.value)
                    deletion = SwipeDeletion(chatId, messageId, swipeIndex, original.swipes.size, updated.swipes.size, updated.activeSwipeIndex)
                    DomainResult.Ok(Unit)
                }
            }
        }
        if (result is DomainResult.Ok) {
            deletion?.let { removed ->
                emitSwipeDeletion(removed)
                emitTavernEvent(TavernEventType.MESSAGE_SWIPE_DELETED, chatId, mapOf(
                    "messageId" to messageId.value,
                    "swipeIndex" to swipeIndex.toString(),
                    "previousSwipeCount" to removed.previousSwipeCount.toString(),
                    "remainingSwipeCount" to removed.remainingSwipeCount.toString(),
                    "activeSwipeIndex" to removed.activeSwipeIndex.toString(),
                ))
            }
        }
        return result
    }

    override suspend fun editMessage(chatId: ChatId, messageId: MessageId, baseRevision: Long, newText: String): DomainResult<Unit> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (current.summary.revision != baseRevision) return@withLock generationConflict(chatId, setOf("revision"))
        val index = current.messages.indexOfFirst { it.id == messageId }
        if (index < 0) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val old = current.messages[index]
        val updated = ChatMessage.of(old.id, old.role, old.speakerName, old.speakerCharacterId, newText, listOf(newText), 0, old.isSystem, old.createdAtEpochMs, old.extra)
        val messages = current.messages.toMutableList().also { it[index] = updated }
        val saved = saveSnapshot(current, messages)
        if (saved is DomainResult.Ok) {
            updateActiveSession(chatId, saved.value)
            emitTavernEvent(TavernEventType.MESSAGE_UPDATED, chatId, mapOf("messageId" to messageId.value))
        }
        saved.mapUnit { }
    }

    override suspend fun deleteMessage(chatId: ChatId, messageId: MessageId): DomainResult<Unit> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (current.messages.none { it.id == messageId }) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val removedMessage = current.messages.first { it.id == messageId }
        val removedIds = removedMessage.attachmentRefs().map(ChatAttachmentRef::attachmentId).toSet()
        val remaining = current.messages.filterNot { it.id == messageId }
        val remainingTurn = remaining.count { it.role.equals("user", true) }
        val rolledMetadata = withTimedState(
            current.chatMetadata,
            readTimedState(current.chatMetadata).rollbackToTurn(remainingTurn, inclusive = !removedMessage.role.equals("user", true)),
        )
        when (val saved = saveSnapshot(current, remaining, rolledMetadata)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> {
                updateActiveSession(chatId, saved.value)
                cleanupUnreferencedAttachments(removedIds)
                emitTavernEvent(TavernEventType.MESSAGE_DELETED, chatId, mapOf("messageId" to messageId.value))
                DomainResult.Ok(Unit)
            }
        }
    }

    suspend fun branchFromMessage(chatId: ChatId, messageId: MessageId, title: String? = null): DomainResult<ChatSessionSnapshot> =
        forkBranch(chatId, messageId, title)

    suspend fun createBookmarkBranch(chatId: ChatId, messageId: MessageId, newTitle: String?): DomainResult<ChatSessionSnapshot> =
        branchFromMessage(chatId, messageId, newTitle)

    suspend fun createChatFromTemplate(sourceChatId: ChatId, newTitle: String? = null): DomainResult<ChatSessionSnapshot> {
        val source = when (val loaded = chats.get(sourceChatId)) { is DomainResult.Err -> return loaded; is DomainResult.Ok -> loaded.value }
        val title = newTitle?.trim()?.takeIf(String::isNotBlank) ?: "${source.summary.title}（模板）"
        val groupId = source.summary.groupId
        val characterId = source.summary.characterId
        val created = when {
            groupId != null -> createGroupSession(groupId, title)
            characterId != null -> createSession(characterId, title)
            else -> return DomainResult.Err(DomainError.Validation("template_binding_missing", "模板会话缺少角色或群聊绑定"))
        }
        val base = when (created) { is DomainResult.Err -> return created; is DomainResult.Ok -> created.value }
        val templateMetadata = run {
            var meta = base.chatMetadata
            val authorsNote = metadataRead(source.chatMetadata, ChatMetadataKeys.AUTHORS_NOTE)
            if (authorsNote != null) meta = updateMetadataValue(meta, ChatMetadataKeys.AUTHORS_NOTE, authorsNote)
            meta
        }
        return chatMutex(base.summary.id).withLock {
            val fresh = when (val reloaded = chats.get(base.summary.id)) { is DomainResult.Err -> return@withLock reloaded; is DomainResult.Ok -> reloaded.value }
            val next = ChatSessionSnapshot.of(
                fresh.summary,
                fresh.messages,
                source.activePersonaId,
                source.boundWorldbookIds,
                fresh.integritySlug,
                templateMetadata,
            )
            when (val saved = chats.save(next, fresh.summary.revision)) {
                is DomainResult.Err -> saved
                is DomainResult.Ok -> {
                    _activeSession.value = saved.value
                    emitTavernEvent(TavernEventType.CHAT_CHANGED, saved.value.summary.id, mapOf("reason" to "template_created", "sourceChatId" to sourceChatId.value))
                    saved
                }
            }
        }
    }

    suspend fun setChatPinned(chatId: ChatId, pinned: Boolean): DomainResult<Boolean> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        val metadata = com.stmini.core.engine.chat.ChatProductivityHelpers.withPinned(current.chatMetadata, pinned)
        when (val saved = saveSnapshot(current, current.messages, metadata)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(pinned) }
        }
    }

    suspend fun isChatPinned(chatId: ChatId): Boolean {
        val current = (chats.get(chatId) as? DomainResult.Ok)?.value ?: return false
        return com.stmini.core.engine.chat.ChatProductivityHelpers.isPinned(current.chatMetadata)
    }

    suspend fun pinnedChatIds(): Set<ChatId> {
        val result = mutableSetOf<ChatId>()
        for (summary in chats.sessions.value) {
            val snapshot = (chats.get(summary.id) as? DomainResult.Ok)?.value ?: continue
            if (com.stmini.core.engine.chat.ChatProductivityHelpers.isPinned(snapshot.chatMetadata)) result += summary.id
        }
        return result
    }

    suspend fun toggleMessageBookmark(chatId: ChatId, messageId: MessageId): DomainResult<Boolean> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (current.messages.none { it.id == messageId }) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val helpers = com.stmini.core.engine.chat.ChatProductivityHelpers
        val wasBookmarked = messageId.value in helpers.bookmarkedMessageIds(current.chatMetadata)
        val metadata = helpers.withToggledBookmark(current.chatMetadata, messageId.value)
        when (val saved = saveSnapshot(current, current.messages, metadata)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(!wasBookmarked) }
        }
    }

    suspend fun addChatBookmark(chatId: ChatId, messageId: MessageId, title: String, note: String = ""): DomainResult<com.stmini.core.engine.chat.ChatBookmark> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (current.messages.none { it.id == messageId }) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val bookmark = com.stmini.core.engine.chat.ChatBookmark(
            id = ids.nextId("bookmark"),
            messageId = messageId.value,
            title = title.trim().ifBlank { messageId.value }.take(120),
            note = note.trim().take(500),
            createdAtEpochMs = clock.nowEpochMs(),
        )
        val metadata = com.stmini.core.engine.chat.ChatProductivityHelpers.withAddedBookmark(current.chatMetadata, bookmark)
        when (val saved = saveSnapshot(current, current.messages, metadata)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(bookmark) }
        }
    }

    suspend fun removeChatBookmark(chatId: ChatId, bookmarkId: String): DomainResult<Unit> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        val metadata = com.stmini.core.engine.chat.ChatProductivityHelpers.withRemovedBookmark(current.chatMetadata, bookmarkId)
        when (val saved = saveSnapshot(current, current.messages, metadata)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(Unit) }
        }
    }

    suspend fun listChatBookmarks(chatId: ChatId): List<com.stmini.core.engine.chat.ChatBookmark> {
        val current = (chats.get(chatId) as? DomainResult.Ok)?.value ?: return emptyList()
        return com.stmini.core.engine.chat.ChatProductivityHelpers.bookmarks(current.chatMetadata)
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
        when (val saved = chatMemoryCoordinator?.forkChatAndInvalidateMemory(chatId, fork) ?: chats.save(fork, null)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> {
                _activeSession.value = saved.value
                emitTavernEvent(TavernEventType.CHAT_CHANGED, id, mapOf("reason" to "branched", "previousChatId" to chatId.value))
                saved
            }
        }
    }

    override suspend fun triggerGroupTurn(chatId: ChatId, forcedSpeakerId: CharacterId?): DomainResult<Unit> =
        triggerGroupTurn(chatId, forcedSpeakerId, autoMode = false)

    suspend fun triggerGroupTurn(chatId: ChatId, forcedSpeakerId: CharacterId? = null, autoMode: Boolean): DomainResult<Unit> = chatMutex(chatId).withLock {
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
        val selected = forcedSpeakerId?.let { listOf(it.value) } ?: groupActivator.select(members, current.messages.map { GroupMessage(it.speakerCharacterId?.value, it.text, it.role.equals("user", true), it.isSystem) }, current.messages.lastOrNull()?.text.orEmpty(), GroupSettings(group.summary.activationStrategy.toEngineStrategy(), group.disabledMemberIds.map { it.value }.toSet(), group.allowSelfResponses, autoMode = autoMode), autoMode = autoMode)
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
            emitTavernEvent(TavernEventType.GENERATION_STOPPED, chatId, mapOf(
                "generationId" to generation.requestId,
                "reason" to "cancelled",
            ))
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
        val resolvedPersonaId = snapshot.activePersonaId ?: personas.personas.value.firstOrNull { it.isDefault }?.id
        val persona = resolvedPersonaId?.let { (personas.get(it) as? DomainResult.Ok)?.value }
        val macroContext = MacroContext(
            char = character?.summary?.name.orEmpty(), user = "You", original = "",
            description = cardData.string("description"), personality = cardData.string("personality"),
            scenario = cardData.string("scenario"), persona = persona?.description.orEmpty(),
            messages = snapshot.messages.map { MacroMessage(it.text, it.role.equals("user", true), it.isSystem) },
            chatSeed = snapshot.summary.id.value,
        )
        val macro: (String) -> String = { value -> macroEngine.evaluate(value, macroContext).text }
        val worldInfo = when (val loaded = loadActiveWorldInfo(snapshot, snapshot.summary.characterId, character, persona)) {
            is DomainResult.Err -> return loaded
            is DomainResult.Ok -> loaded.value
        }
        val regexScripts = loadRegexScripts(character)
        val ejsContext = createEjsContext(snapshot, character, character, persona, worldInfo, activePreset(), "", macro, regexScripts).context
        val rendered = linkedMapOf<MessageId, String>()
        snapshot.messages.forEachIndexed { index, message ->
            val depth = snapshot.messages.size - index - 1
            val displayed = evalEjsText(visibleTextWithoutReasoning(message.text), ejsContext, ejsEngine)
            rendered[message.id] = applyRegexSync(
                regexScripts,
                macro(displayed),
                RegexPlacement.AI_OUTPUT,
                macro,
                isMarkdown = true,
                depth = depth,
            )
        }
        return DomainResult.Ok(rendered)
    }

    override suspend fun previewPrompt(chatId: ChatId, draftInput: String?): DomainResult<PromptPreviewSnapshot> {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        return when (val built = buildPrompt(current, draftInput, current.summary.characterId)) {
            is DomainResult.Err -> DomainResult.Err(built.error)
            is DomainResult.Ok -> DomainResult.Ok(
                PromptPreviewSnapshot.of(
                    chatId,
                    built.value.assembled.messages.filter { it.role == "system" }.map { it.toLlmMessage() },
                    built.value.assembled.toLlmMessages().filter { it.role != "system" },
                    built.value.worldbookIds,
                    built.value.assembled.tokenCount,
                    built.value.assembled.breakdown?.toPromptItemizedSummary(),
                ),
            )
        }
    }

    data class CurrentModelTarget(
        val modelId: String,
        val providerId: String?,
        val providerKind: ProviderKind?,
        val baseUrl: String,
    )

    private suspend fun activePromptInjections(chatId: String): List<StscriptPromptInjection> {
        val raw = injectionStore.list(chatId)
        if (raw.isEmpty()) return emptyList()
        val result = ArrayList<StscriptPromptInjection>(raw.size)
        for (injection in raw) {
            val filter = injection.filter
            if (filter != null) {
                val allowed = try {
                    injectionFilterEvaluator(filter)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                if (!allowed) continue
            }
            result += injection
        }
        return result
    }

    private fun messageTextOf(message: PromptMessage): String = when (val content = message.content) {
        is JsonPrimitive -> content.content
        else -> content.toString()
    }

    private fun formatAssembledPrompt(assembled: AssembledPrompt): String =
        assembled.messages.joinToString("\n\n") { message -> "[${message.role}] ${messageTextOf(message)}" }

    private fun trimToLastSentence(text: String): String {
        val last = Regex("[.!?。！？…]").findAll(text).lastOrNull() ?: return text
        return text.substring(0, last.range.last + 1).trim()
    }

    private suspend fun resolvePlanFor(sessionKey: String): DomainResult<GenerationPlan> {
        val prefs = preferencesProvider()
        val presetSampling = extractPresetSampling(activePreset())
        val globalDefaultSampling = SamplingConfig.of(
            temperature = prefs.defaultTemperature,
            topP = prefs.defaultTopP,
            topK = prefs.defaultTopK,
            maxOutputTokens = prefs.defaultMaxResponseTokens,
            presencePenalty = prefs.defaultPresencePenalty,
            frequencyPenalty = prefs.defaultFrequencyPenalty,
        )
        return resolver.resolvePlan(
            PlanResolveRequest(
                sessionKey = sessionKey,
                presetSamplingOverride = presetSampling,
                globalDefaultSampling = globalDefaultSampling,
            ),
        )
    }

    private suspend fun collectGeneratedText(
        plan: GenerationPlan,
        messages: List<LlmMessage>,
        sessionKey: String?,
        responseLength: Int?,
    ): DomainResult<String> {
        if (plan.status != PlanStatus.READY || plan.targets.isEmpty()) {
            return DomainResult.Err(
                DomainError.AuthOrConfig(
                    plan.status.name.lowercase(),
                    plan.diagnosticMessage ?: "No AI configuration is ready for generation (${plan.status.name.lowercase()})",
                ),
            )
        }
        val sampling = SamplingConfig.of(maxOutputTokens = responseLength?.takeIf { it > 0 })
        val output = StringBuilder()
        var failure: DomainError? = null
        try {
            llm.stream(plan, LlmRequest.of(sessionKey, messages, sampling, false)).collect { event ->
                when (event) {
                    is LlmStreamEvent.TextDelta -> output.append(event.text)
                    is LlmStreamEvent.Failed -> failure = event.error
                    else -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failureThrowable: Throwable) {
            return DomainResult.Err(
                DomainError.LlmFailure(
                    llmCode = LlmErrorCode.PROVIDER_ERROR,
                    message = failureThrowable.message ?: "Generation request failed",
                    retryable = false,
                    allowCredentialFailover = false,
                ),
            )
        }
        failure?.let { return DomainResult.Err(it) }
        return DomainResult.Ok(output.toString())
    }

    /** Quiet chat-aware generation used by /gen and /impersonate. Does not persist a chat message. */
    suspend fun generateQuiet(
        chatId: ChatId,
        prompt: String,
        speakerName: String? = null,
        responseLength: Int? = null,
        trimToSentence: Boolean = false,
    ): DomainResult<String> {
        val snapshot = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val speakerId = speakerName?.takeIf { it.isNotBlank() }?.let { name ->
            characters.characters.value.firstOrNull { it.name.equals(name, true) || it.id.value == name }?.id
        } ?: snapshot.summary.characterId
        try {
            val built = when (val result = buildPrompt(snapshot, prompt.ifBlank { null }, speakerId)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            val plan = when (val result = built.planResult) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            val generated = collectGeneratedText(plan, built.assembled.toLlmMessages(), snapshot.summary.id.value, responseLength)
            return when (generated) {
                is DomainResult.Err -> generated
                is DomainResult.Ok -> DomainResult.Ok(if (trimToSentence) trimToLastSentence(generated.value) else generated.value)
            }
        } finally {
            injectionStore.removeEphemeral(chatId.value)
        }
    }

    /** Raw prompt generation for /genraw without chat history or character card. */
    suspend fun generateRaw(
        chatId: ChatId?,
        prompt: String,
        systemPrompt: String? = null,
        prefill: String? = null,
        responseLength: Int? = null,
        trimToSentence: Boolean = false,
    ): DomainResult<String> {
        val messages = buildList {
            if (!systemPrompt.isNullOrBlank()) add(LlmMessage("system", systemPrompt))
            if (prompt.isNotBlank()) add(LlmMessage("user", prompt))
            if (!prefill.isNullOrBlank()) add(LlmMessage("assistant", prefill))
        }
        if (messages.isEmpty()) return DomainResult.Err(DomainError.Validation("empty_prompt", "/genraw requires a prompt"))
        try {
            val plan = when (val result = resolvePlanFor(chatId?.value ?: "stscript-genraw")) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            val generated = collectGeneratedText(plan, messages, chatId?.value, responseLength)
            return when (generated) {
                is DomainResult.Err -> generated
                is DomainResult.Ok -> DomainResult.Ok(if (trimToSentence) trimToLastSentence(generated.value) else generated.value)
            }
        } finally {
            chatId?.let { injectionStore.removeEphemeral(it.value) }
        }
    }

    /** Generates a user impersonation message for /impersonate. */
    suspend fun impersonateUser(chatId: ChatId, prompt: String? = null): DomainResult<String> {
        val snapshot = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        try {
            val built = when (val result = buildPrompt(snapshot, prompt?.trim()?.takeIf { it.isNotBlank() }, snapshot.summary.characterId)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            val plan = when (val result = built.planResult) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            return collectGeneratedText(plan, built.assembled.toLlmMessages(), snapshot.summary.id.value, null)
        } finally {
            injectionStore.removeEphemeral(chatId.value)
        }
    }

    /** Quietly asks another character card a prompt without mutating the active chat. */
    suspend fun askCharacterProfile(
        characterId: CharacterId,
        chatId: ChatId?,
        prompt: String,
    ): DomainResult<String> {
        val snapshot = when {
            chatId != null -> when (val result = chats.get(chatId)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            else -> _activeSession.value ?: return DomainResult.Err(DomainError.Validation("chat_unavailable", "No active chat is available for /ask"))
        }
        val targetSnapshot = ChatSessionSnapshot.of(
            snapshot.summary.copy(characterId = characterId),
            snapshot.messages,
            snapshot.activePersonaId,
            snapshot.boundWorldbookIds,
            snapshot.integritySlug,
            snapshot.chatMetadata,
        )
        try {
            val built = when (val result = buildPrompt(targetSnapshot, prompt.trim().ifBlank { null }, characterId)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            val plan = when (val result = built.planResult) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            return collectGeneratedText(plan, built.assembled.toLlmMessages(), snapshot.summary.id.value, null)
        } finally {
            injectionStore.removeEphemeral(snapshot.summary.id.value)
        }
    }

    /** Generates a narrator/system message and saves it to the chat (used by /sysgen). */
    suspend fun generateSystemTurn(chatId: ChatId, prompt: String, trimToSentence: Boolean = false): DomainResult<String> {
        val generated = generateQuiet(chatId, prompt, trimToSentence = trimToSentence)
        if (generated is DomainResult.Err) return generated
        val text = (generated as DomainResult.Ok).value
        if (text.isBlank()) return generated
        val appended = appendChatMessage(chatId, "system", "System", text)
        return when (appended) {
            is DomainResult.Err -> appended
            is DomainResult.Ok -> generated
        }
    }

    /** Renders the assembled prompt as readable text (used by /pm-render). */
    suspend fun renderPromptText(chatId: ChatId, draftInput: String? = null): DomainResult<String> {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        return when (val built = buildPrompt(current, draftInput, current.summary.characterId)) {
            is DomainResult.Err -> built
            is DomainResult.Ok -> DomainResult.Ok(formatAssembledPrompt(built.value.assembled))
        }
    }

    /** Model-aware token count backed by TokenizerEngine (used by /tokens). */
    suspend fun countTokensForChat(chatId: ChatId?, text: String): Int {
        val target = (resolveCurrentModelTarget(chatId) as? DomainResult.Ok)?.value
        return if (target != null) {
            tokenizerEngine.countTokens(text, target.modelId.takeIf { it.isNotBlank() }, target.providerKind)
        } else {
            tokenizerEngine.countTokens(text)
        }
    }

    suspend fun resolveCurrentModelTarget(chatId: ChatId?): DomainResult<CurrentModelTarget> {
        val plan = when (val result = resolvePlanFor(chatId?.value ?: "stscript")) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        if (plan.status != PlanStatus.READY || plan.targets.isEmpty()) {
            return DomainResult.Err(DomainError.AuthOrConfig(plan.status.name.lowercase(), plan.diagnosticMessage ?: "No AI configuration is ready"))
        }
        val target = plan.targets.first()
        return DomainResult.Ok(CurrentModelTarget(target.modelId, target.providerId.value, target.providerKind, target.baseUrl))
    }

    suspend fun appendChatMessage(
        chatId: ChatId,
        role: String,
        speakerName: String,
        text: String,
        isSystem: Boolean = false,
        insertAt: Int? = null,
    ): DomainResult<MessageId> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return@withLock result
            is DomainResult.Ok -> result.value
        }
        val message = ChatMessage.of(
            MessageId(ids.nextId("message")), role, speakerName, null, text, listOf(text), 0, isSystem,
            clock.nowEpochMs(), RawJsonDocument.empty(),
        )
        val messages = current.messages.toMutableList()
        val index = insertAt?.let { normalizeInsertIndex(it, messages.size) } ?: messages.size
        messages.add(index.coerceIn(0, messages.size), message)
        when (val saved = saveSnapshot(current, messages)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> {
                updateActiveSession(chatId, saved.value)
                DomainResult.Ok(message.id)
            }
        }
    }

    private fun normalizeInsertIndex(index: Int, size: Int): Int =
        if (index < 0) (size + index).coerceIn(0, size) else index.coerceIn(0, size)

    suspend fun renameSession(chatId: ChatId, title: String): DomainResult<ChatSessionSnapshot> {
        val nextTitle = title.trim().take(200)
        if (nextTitle.isEmpty()) return DomainResult.Err(DomainError.Validation("empty_title", "Chat title cannot be blank"))
        return chatMutex(chatId).withLock {
            val current = when (val result = chats.get(chatId)) {
                is DomainResult.Err -> return@withLock result
                is DomainResult.Ok -> result.value
            }
            val updated = ChatSessionSnapshot.of(
                current.summary.copy(title = nextTitle), current.messages, current.activePersonaId,
                current.boundWorldbookIds, current.integritySlug, current.chatMetadata,
            )
            when (val saved = chats.save(updated, current.summary.revision)) {
                is DomainResult.Err -> saved
                is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); saved }
            }
        }
    }

    suspend fun createTemporaryChat(title: String? = null): DomainResult<ChatId> {
        val active = _activeSession.value
        val titleText = title?.takeIf(String::isNotBlank) ?: "临时聊天"
        val activeGroupId = active?.summary?.groupId
        val activeCharacterId = active?.summary?.characterId
        val created = when {
            activeGroupId != null -> createGroupSession(activeGroupId, titleText)
            activeCharacterId != null -> createSession(activeCharacterId, titleText)
            else -> characters.characters.value.firstOrNull()?.let { createSession(it.id, titleText) }
                ?: return DomainResult.Err(DomainError.Validation("stscript.character_required", "No character or group is available for /tempchat"))
        }
        val snapshot = when (created) {
            is DomainResult.Err -> return created
            is DomainResult.Ok -> created.value
        }
        val metadata = updateMetadataValue(snapshot.chatMetadata, TEMPORARY_CHAT_KEY, JsonPrimitive(true))
        val updated = ChatSessionSnapshot.of(
            snapshot.summary, snapshot.messages, snapshot.activePersonaId,
            snapshot.boundWorldbookIds, snapshot.integritySlug, metadata,
        )
        return when (val saved = chats.save(updated, snapshot.summary.revision)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> {
                _activeSession.value = saved.value
                DomainResult.Ok(saved.value.summary.id)
            }
        }
    }

    suspend fun updateMessages(chatId: ChatId, transform: (ChatMessage) -> ChatMessage): DomainResult<Int> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return@withLock result
            is DomainResult.Ok -> result.value
        }
        var changed = 0
        val updated = current.messages.map { message ->
            val next = transform(message)
            if (next !== message) changed += 1
            next
        }
        if (changed == 0) return@withLock DomainResult.Ok(0)
        when (val saved = saveSnapshot(current, updated)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(changed) }
        }
    }

    suspend fun setMessagesHidden(chatId: ChatId, messageIds: Set<MessageId>, hidden: Boolean): DomainResult<Int> =
        updateMessages(chatId) { message ->
            if (message.id in messageIds && message.isHidden != hidden) {
                ChatMessage.of(
                    message.id, message.role, message.speakerName, message.speakerCharacterId, message.text,
                    message.swipes, message.activeSwipeIndex, message.isSystem, message.createdAtEpochMs,
                    message.extra, message.swipesData, message.swipesInfo, hidden,
                )
            } else message
        }

    suspend fun updateMessageRole(chatId: ChatId, messageId: MessageId, role: String?): DomainResult<String> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return@withLock result
            is DomainResult.Ok -> result.value
        }
        val index = current.messages.indexOfFirst { it.id == messageId }
        if (index < 0) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val existing = current.messages[index]
        if (role.isNullOrBlank()) return@withLock DomainResult.Ok(existing.role)
        val normalized = role.trim().lowercase()
        if (normalized !in setOf("user", "assistant", "system")) {
            return@withLock DomainResult.Err(DomainError.Validation("invalid_role", "Role must be user, assistant or system"))
        }
        val updated = ChatMessage.of(
            existing.id, normalized, existing.speakerName, existing.speakerCharacterId, existing.text,
            existing.swipes, existing.activeSwipeIndex, existing.isSystem, existing.createdAtEpochMs,
            existing.extra, existing.swipesData, existing.swipesInfo, existing.isHidden,
        )
        val messages = current.messages.toMutableList().also { it[index] = updated }
        when (val saved = saveSnapshot(current, messages)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(normalized) }
        }
    }

    suspend fun updateMessageName(chatId: ChatId, messageId: MessageId, name: String?): DomainResult<String> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return@withLock result
            is DomainResult.Ok -> result.value
        }
        val index = current.messages.indexOfFirst { it.id == messageId }
        if (index < 0) return@withLock DomainResult.Err(DomainError.NotFound("message", messageId.value, "Message not found"))
        val existing = current.messages[index]
        if (name.isNullOrBlank()) return@withLock DomainResult.Ok(existing.speakerName)
        val updated = ChatMessage.of(
            existing.id, existing.role, name.trim().take(120), existing.speakerCharacterId, existing.text,
            existing.swipes, existing.activeSwipeIndex, existing.isSystem, existing.createdAtEpochMs,
            existing.extra, existing.swipesData, existing.swipesInfo, existing.isHidden,
        )
        val messages = current.messages.toMutableList().also { it[index] = updated }
        when (val saved = saveSnapshot(current, messages)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(updated.speakerName) }
        }
    }

    suspend fun deleteMessagesBySpeakerName(chatId: ChatId, speakerName: String): DomainResult<Int> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return@withLock result
            is DomainResult.Ok -> result.value
        }
        val remaining = current.messages.filterNot { it.speakerName.equals(speakerName, ignoreCase = true) }
        val removed = current.messages.size - remaining.size
        if (removed == 0) return@withLock DomainResult.Ok(0)
        when (val saved = saveSnapshot(current, remaining)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(removed) }
        }
    }

    suspend fun addSwipe(chatId: ChatId, text: String, switchToNew: Boolean): DomainResult<Int> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return@withLock result
            is DomainResult.Ok -> result.value
        }
        val last = current.messages.lastOrNull() ?: return@withLock DomainResult.Err(DomainError.Validation("empty_chat", "Chat has no messages"))
        if (text.isBlank()) return@withLock DomainResult.Err(DomainError.Validation("empty_swipe", "Swipe text cannot be blank"))
        val swipes = last.swipes + text
        val newIndex = swipes.lastIndex
        val activeIndex = if (switchToNew) newIndex else last.activeSwipeIndex
        val updated = ChatMessage.of(
            last.id, last.role, last.speakerName, last.speakerCharacterId, swipes[activeIndex], swipes, activeIndex,
            last.isSystem, last.createdAtEpochMs, last.extra,
            last.swipesData + RawJsonDocument.empty(), last.swipesInfo + RawJsonDocument.empty(), last.isHidden,
        )
        val messages = current.messages.toMutableList().also { it[it.lastIndex] = updated }
        when (val saved = saveSnapshot(current, messages)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(newIndex) }
        }
    }

    suspend fun getNarratorName(chatId: ChatId): DomainResult<String> {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        return DomainResult.Ok((readMetadataValue(current, NARRATOR_NAME_KEY) as? JsonPrimitive)?.contentOrNull.orEmpty())
    }

    suspend fun setNarratorName(chatId: ChatId, name: String?): DomainResult<String> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) {
            is DomainResult.Err -> return@withLock result
            is DomainResult.Ok -> result.value
        }
        val value = name?.trim()?.takeIf { it.isNotBlank() }
        val metadata = updateMetadataValue(current.chatMetadata, NARRATOR_NAME_KEY, value?.let(::JsonPrimitive))
        when (val saved = saveSnapshot(current, current.messages, metadata)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); DomainResult.Ok(value.orEmpty()) }
        }
    }

    override suspend fun getEffectiveAuthorsNote(chatId: ChatId): DomainResult<AuthorsNoteConfig> {
        val snapshot = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val character = snapshot.summary.characterId?.let { id -> when (val result = characters.get(id)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } }
        val resolved = resolveAuthorsNote(snapshot, character) ?: AuthorsNoteConfig(enabled = false)
        return DomainResult.Ok(resolved)
    }

    override suspend fun updateAuthorsNote(chatId: ChatId, baseRevision: Long, config: AuthorsNoteConfig?): DomainResult<ChatSessionSnapshot> = chatMutex(chatId).withLock {
        val current = when (val result = chats.get(chatId)) { is DomainResult.Err -> return@withLock result; is DomainResult.Ok -> result.value }
        if (current.summary.revision != baseRevision) return@withLock generationConflict(chatId, setOf("revision"))
        val metadata = updateMetadataValue(current.chatMetadata, ChatMetadataKeys.AUTHORS_NOTE, config?.toJson())
        val next = ChatSessionSnapshot.of(current.summary.copy(messageCount = current.messages.size), current.messages, current.activePersonaId, current.boundWorldbookIds, current.integritySlug, metadata)
        when (val saved = chats.save(next, baseRevision)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> { updateActiveSession(chatId, saved.value); saved }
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
            emitTavernEvent(TavernEventType.GENERATION_STARTED, chatId, mapOf("generationId" to generation.requestId, "source" to "chat"))
            emitTavernEvent(TavernEventType.GENERATION_AFTER_COMMANDS, chatId, mapOf("generationId" to generation.requestId, "type" to "generate"))
            var built = when (val result = buildPrompt(snapshot, null, speakerId ?: snapshot.summary.characterId)) {
                is DomainResult.Err -> { finishFailure(generation, chatId, result.error); return }
                is DomainResult.Ok -> result.value
            }
            emitTavernEvent(TavernEventType.WORLD_INFO_ACTIVATED, chatId, mapOf(
                "generationId" to generation.requestId,
                "worldbookIds" to built.worldbookIds.joinToString(",") { it.value },
                "entryIds" to built.worldInfoEntryIds.joinToString(","),
                "entryCount" to built.worldInfoEntryIds.size.toString(),
            ))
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
            val plan = when (val result = built.planResult) {
                is DomainResult.Err -> { finishFailure(generation, chatId, result.error); return }
                is DomainResult.Ok -> result.value
            }
            if (plan.status != PlanStatus.READY) {
                finishFailure(generation, chatId, DomainError.AuthOrConfig(plan.status.name.lowercase(), plan.diagnosticMessage ?: "Generation is not configured"))
                return
            }
            val reasoningTemplate = ReasoningTemplateCatalog.resolveByName(
                built.preferences.reasoningTemplateName,
                built.preferences.customReasoningTemplates,
            )
            val requestedPrompt = if (built.squashSystemMessages) {
                PromptConverters.squashSystemMessages(built.assembled.messages)
            } else {
                built.assembled.messages
            }
            val requestedMessages = requestedPrompt.map { it.toLlmMessage() }
            val resolvedModelId = plan.targets.firstOrNull()?.modelId.orEmpty()
            val interceptorOutcome = generationInterceptors.run(GenerationInterceptorRequest(
                chatId = chatId,
                sessionKey = chatId.value,
                generationId = generation.requestId,
                messages = requestedMessages,
                sampling = SamplingConfig.of(),
                modelId = resolvedModelId,
                characterId = snapshot.summary.characterId,
                metadata = mapOf(
                    "stream" to built.preferences.streamEnabled.toString(),
                    "worldInfoEntryCount" to built.worldInfoEntryIds.size.toString(),
                ),
            ))
            if (interceptorOutcome.aborted) {
                finishFailure(generation, chatId, DomainError.Validation("interceptor_aborted", interceptorOutcome.abortReason ?: "Generation aborted by interceptor"))
                return
            }
            val interceptedMessages = interceptorOutcome.request.messages
            val interceptedSampling = interceptorOutcome.request.sampling
            emitTavernEvent(TavernEventType.CHAT_COMPLETION_PROMPT_READY, chatId, mapOf(
                "generationId" to generation.requestId,
                "messageCount" to interceptedMessages.size.toString(),
                "modelId" to resolvedModelId,
                "interceptorExecuted" to interceptorOutcome.executed.toString(),
                "interceptorFailures" to interceptorOutcome.failures.size.toString(),
                "prompt" to formatAssembledPrompt(built.assembled).take(MAX_EVENT_PAYLOAD_CHARS),
            ))
            val retryPrefs = preferencesProvider()
            val maxRetryAttempts = if (retryPrefs.autoRetryEnabled) retryPrefs.autoRetryMaxAttempts.coerceIn(0, 5) else 0
            val retryDelayMs = retryPrefs.autoRetryDelayMs.coerceIn(200L, 10000L)
            var retryAttempt = 0
            var text = ""
            var reasoning = ""
            while (true) {
                if (generation.terminal.get() == TerminalState.CANCELLED) return
                val raw = StringBuilder()
                val thinking = StringBuilder()
                var lastPublish = 0L
                val streamRegex = StreamRegexSession(
                    built.preferences.streamRegexRules,
                    enabled = built.preferences.streamRegexEnabled,
                )
                val streamError: DomainError? = try {
                    llm.stream(plan, LlmRequest.of(chatId.value, interceptedMessages, interceptedSampling, built.preferences.streamEnabled)).collect { event ->
                        when (event) {
                            is LlmStreamEvent.TextDelta -> raw.append(event.text)
                            is LlmStreamEvent.ThinkingDelta -> thinking.append(event.text)
                            is LlmStreamEvent.ToolCallDelta, is LlmStreamEvent.StructuredOutputDelta -> Unit
                            is LlmStreamEvent.Failed -> throw GenerationFailure(event.error)
                            is LlmStreamEvent.Completed -> Unit
                        }
                        val parsed = ReasoningParser.parseStreamingAuto(
                            raw.toString(),
                            template = reasoningTemplate,
                            customTemplates = built.preferences.customReasoningTemplates,
                            autoParse = built.preferences.autoParseReasoning,
                            strict = false,
                        )
                        val visibleStream = if (built.preferences.streamRegexEnabled && built.preferences.streamRegexRules.isNotEmpty()) {
                            streamRegex.update(parsed.content).displayText
                        } else {
                            parsed.content
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastPublish >= 25L || event is LlmStreamEvent.Completed) {
                            lastPublish = now
                            _streamState.value = GenerationStreamState.Streaming(generation.requestId, chatId, visibleStream, thinking.toString().ifBlank { parsed.reasoning })
                        }
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: GenerationFailure) {
                    failure.error
                } catch (failure: Throwable) {
                    DomainError.LlmFailure(
                        llmCode = LlmErrorCode.PROVIDER_ERROR,
                        retryable = true,
                        allowCredentialFailover = false,
                        message = failure.message ?: "Provider stream failed",
                    )
                }
                if (streamError != null) {
                    if (retryAttempt < maxRetryAttempts && generation.terminal.get() == null && isRetryableGenerationError(streamError)) {
                        retryAttempt += 1
                        emitTavernEvent(TavernEventType.GENERATION_STOPPED, chatId, mapOf(
                            "generationId" to generation.requestId,
                            "reason" to "auto_retry_$retryAttempt",
                        ))
                        _streamState.value = GenerationStreamState.Streaming(generation.requestId, chatId, "", "")
                        kotlinx.coroutines.delay(retryDelayMs)
                        continue
                    }
                    finishFailure(generation, chatId, streamError)
                    return
                }
                val finalParsed = ReasoningParser.parseStreamingAuto(
                    raw.toString(),
                    template = reasoningTemplate,
                    customTemplates = built.preferences.customReasoningTemplates,
                    autoParse = built.preferences.autoParseReasoning,
                    strict = false,
                )
                text = applyRegex(finalParsed.content, built.character, RegexPlacement.AI_OUTPUT)
                reasoning = applyRegex(thinking.toString().ifBlank { finalParsed.reasoning }, built.character, RegexPlacement.REASONING)
                break
            }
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
                    when (val saved = saveSnapshot(snapshot, snapshot.messages + assistant, built.updatedChatMetadata)) {
                        is DomainResult.Err -> finishFailure(generation, chatId, saved.error)
                        is DomainResult.Ok -> if (generation.terminal.compareAndSet(null, TerminalState.COMPLETED)) {
                            updateActiveSession(chatId, saved.value)
                            activeMutex.withLock { if (active[chatId] === generation) active.remove(chatId) }
                            _streamState.value = GenerationStreamState.Completed(generation.requestId, chatId, assistant.id)
                            _events.emit(ChatUiEvent.GenerationCompleted(generation.requestId, chatId, assistant.id))
                            emitTavernEvent(TavernEventType.MESSAGE_RECEIVED, chatId, mapOf("messageId" to assistant.id.value, "role" to "assistant"))
                            emitTavernEvent(TavernEventType.CHARACTER_MESSAGE_RENDERED, chatId, mapOf(
                                "messageId" to assistant.id.value,
                                "characterId" to (speaker?.summary?.id?.value ?: snapshot.summary.characterId?.value.orEmpty()),
                            ))
                            emitTavernEvent(TavernEventType.GENERATION_ENDED, chatId, mapOf(
                                "generationId" to generation.requestId,
                                "messageId" to assistant.id.value,
                                "textLength" to text.length.toString(),
                            ))
                            notifyScheduledTaskHook(chatId, "after_ai", saved.value.messages.lastIndex)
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
            injectionStore.removeEphemeral(chatId.value)
        }
    }

    private suspend fun finishCancelled(generation: ActiveGeneration, chatId: ChatId) {
        _streamState.value = GenerationStreamState.Cancelled(generation.requestId, chatId)
        _events.emit(ChatUiEvent.GenerationCancelled(generation.requestId, chatId))
        emitTavernEvent(TavernEventType.GENERATION_STOPPED, chatId, mapOf(
            "generationId" to generation.requestId,
            "reason" to "cancelled",
        ))
    }

    private fun isRetryableGenerationError(error: DomainError): Boolean = when (error) {
        is DomainError.AuthOrConfig, is DomainError.Validation, is DomainError.Conflict, is DomainError.Cancelled -> false
        is DomainError.LlmFailure -> when (error.llmCode) {
            LlmErrorCode.RATE_LIMITED, LlmErrorCode.TIMEOUT, LlmErrorCode.DNS_FAILED,
            LlmErrorCode.PROXY_FAILED, LlmErrorCode.SERVER_ERROR, LlmErrorCode.INCOMPLETE_STREAM -> true
            LlmErrorCode.PROVIDER_ERROR -> error.retryable ||
                error.httpStatus == null || error.httpStatus == 408 || error.httpStatus == 429 ||
                (error.httpStatus in 500..599)
            else -> false
        }
        else -> false
    }

    private suspend fun finishFailure(generation: ActiveGeneration, chatId: ChatId, error: DomainError) {
        if (!generation.terminal.compareAndSet(null, TerminalState.FAILED)) return
        _streamState.value = GenerationStreamState.Failed(generation.requestId, chatId, error)
        _events.emit(ChatUiEvent.GenerationFailed(generation.requestId, chatId, error))
        emitTavernEvent(TavernEventType.GENERATION_STOPPED, chatId, mapOf(
            "generationId" to generation.requestId,
            "reason" to error.code,
            "message" to error.message,
        ))
    }

    private class GenerationFailure(val error: DomainError.LlmFailure) : RuntimeException()

    private suspend fun buildPrompt(snapshot: ChatSessionSnapshot, draftInput: String?, speakerId: CharacterId?): DomainResult<PromptBuild> {
        val characterId = speakerId ?: snapshot.summary.characterId
        val scriptInjections = activePromptInjections(snapshot.summary.id.value)
        val character = characterId?.let { when (val result = characters.get(it)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } }
        val speaker = speakerId?.let { when (val result = characters.get(it)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value } }
        val resolvedPersonaId = snapshot.activePersonaId ?: personas.personas.value.firstOrNull { it.isDefault }?.id
        val persona = resolvedPersonaId?.let { (personas.get(it) as? DomainResult.Ok)?.value }
        val cardData = character?.cardData() ?: JsonObject(emptyMap())
        val prefs = preferencesProvider()
        val macroContext = MacroContext(
            char = speaker?.summary?.name ?: character?.summary?.name.orEmpty(), user = "You", original = draftInput.orEmpty(),
            description = cardData.string("description"), personality = cardData.string("personality"), scenario = cardData.string("scenario"),
            persona = persona?.description.orEmpty(), messages = snapshot.messages.map { MacroMessage(it.text, it.role.equals("user", true), it.isSystem) }, chatSeed = snapshot.summary.id.value,
        )
        val macro: (String) -> String = { value -> macroEngine.evaluate(value, macroContext).text }
        val rawPreset = activePreset()
        val presetSampling = extractPresetSampling(rawPreset)
        val effectiveMaxResponse = (presetSampling.maxOutputTokens ?: prefs.defaultMaxResponseTokens ?: 0).coerceAtLeast(0)
        val globalDefaultSampling = SamplingConfig.of(
            temperature = prefs.defaultTemperature,
            topP = prefs.defaultTopP,
            topK = prefs.defaultTopK,
            maxOutputTokens = prefs.defaultMaxResponseTokens,
            presencePenalty = prefs.defaultPresencePenalty,
            frequencyPenalty = prefs.defaultFrequencyPenalty,
        )
        val planResult = resolver.resolvePlan(
            PlanResolveRequest(
                sessionKey = snapshot.summary.id.value,
                presetSamplingOverride = presetSampling,
                globalDefaultSampling = globalDefaultSampling,
            ),
        )
        val target = (planResult as? DomainResult.Ok)?.value?.targets?.firstOrNull()
        val modelId = target?.modelId.orEmpty()
        val providerKind = target?.providerKind
        val worldInfo = when (val loaded = loadActiveWorldInfo(snapshot, characterId, character, persona)) {
            is DomainResult.Err -> return loaded
            is DomainResult.Ok -> loaded.value
        }
        val regexScripts = loadRegexScripts(character)
        val ejsContext = createEjsContext(snapshot, character, speaker, persona, worldInfo, rawPreset, modelId, macro, regexScripts).context
        var ejsEvaluatedAny = false
        fun renderContent(text: String): String {
            var current = text
            if (current.indexOf("<%") >= 0) {
                ejsEvaluatedAny = true
                current = evalEjsText(current, ejsContext, ejsEngine)
            }
            val expanded = macro(current)
            if (expanded.indexOf("<%") >= 0 && expanded != current) {
                ejsEvaluatedAny = true
                return macro(evalEjsText(expanded, ejsContext, ejsEngine))
            }
            return expanded
        }
        val draft = applyRegex(renderContent(draftInput.orEmpty()), character, RegexPlacement.USER_INPUT, macro)
        val forceRecommended = forceRecommendedWorldbookProvider()
        var effectiveRecursive = worldInfo.recursiveOpt ?: prefs.worldInfoRecursive
        var effectiveScanDepth = worldInfo.scanDepthOpt ?: prefs.worldInfoScanDepth.coerceAtLeast(0)
        var effectiveMaxRecursionSteps = prefs.worldInfoMaxRecursionSteps.coerceAtLeast(0)
        if (forceRecommended) {
            effectiveRecursive = true
            effectiveScanDepth = maxOf(effectiveScanDepth, 4)
            effectiveMaxRecursionSteps = maxOf(effectiveMaxRecursionSteps, 4)
        }
        val wiSettings = WorldInfoSettings(
            recursive = effectiveRecursive,
            maxRecursionSteps = effectiveMaxRecursionSteps,
            budget = worldInfo.tokenBudgetOpt ?: prefs.worldInfoTokenBudget.coerceAtLeast(1),
            caseSensitive = worldInfo.caseSensitiveOpt ?: prefs.worldInfoCaseSensitive,
            matchWholeWords = worldInfo.matchWholeWordsOpt ?: prefs.worldInfoMatchWholeWords,
        )
        val chatForScan = snapshot.messages.map { message ->
            val visible = visibleTextWithoutReasoning(message.text)
            applyRegex(visible, character, RegexPlacement.WORLD_INFO, macro, isPrompt = true)
        }
        val scannedDraft = if (draft.isNotEmpty()) applyRegex(draft, character, RegexPlacement.WORLD_INFO, macro, isPrompt = true) else ""
        val scannedInjections = scriptInjections.filter { it.scan }.map { applyRegex(renderContent(it.value), character, RegexPlacement.WORLD_INFO, macro, isPrompt = true) }
        val scanChat = ((if (scannedDraft.isNotEmpty()) chatForScan + scannedDraft else chatForScan) + scannedInjections).reversed()
        val specialById = worldInfo.entries.associateWith { EjsFeatures.parseDecorators(it).isSpecialEntry(it) }
        val scanEntries = worldInfo.entries.filterNot { specialById[it] == true }.map { entry ->
            val evaluated = if (entry.content.indexOf("<%") >= 0) {
                ejsEvaluatedAny = true
                evalEjsText(entry.content, ejsContext, ejsEngine)
            } else entry.content
            entry.copy(content = applyRegex(evaluated, character, RegexPlacement.WORLD_INFO, macro, isPrompt = true))
        }
        val effectiveAN = resolveAuthorsNote(snapshot, character)
        val userTurn = snapshot.messages.count { it.role.equals("user", true) }
        val userCountForNote = userTurn + if (draft.isNotBlank()) 1 else 0
        val activeNote = effectiveAN?.takeIf { it.isActiveAt(userCountForNote) }?.let { config ->
            config.copy(prompt = renderContent(config.prompt))
        }?.takeIf { it.prompt.isNotBlank() }
        val wiEngine = worldInfoEngine ?: WorldInfoEngine(
            random = kotlin.random.Random.Default::nextDouble,
            tokenCounter = tokenizerEngine.asWorldInfoTokenCounter(modelId.takeIf { it.isNotBlank() }, providerKind),
        )
        val wi = wiEngine.activate(WorldInfoActivationRequest(
            entries = scanEntries, chat = scanChat, turn = userTurn,
            settings = wiSettings, timedState = readTimedState(snapshot.chatMetadata), scanDepth = effectiveScanDepth,
            personaDescription = persona?.description.orEmpty(), characterDescription = character?.description.orEmpty(), characterPersonality = character?.personality.orEmpty(),
            scenario = character?.scenario.orEmpty(), creatorNotes = character?.creatorNotes.orEmpty(),
            characterDepthPrompt = parseCardDepthPrompt(character)?.prompt.orEmpty(),
            authorsNote = activeNote?.prompt.orEmpty(),
        ))
        val charNameValue = speaker?.summary?.name ?: character?.summary?.name.orEmpty()
        var cachedDescription: String? = null
        var cachedPersonality: String? = null
        var cachedScenario: String? = null
        var cachedPersona: String? = null
        fun descriptionValue(): String = cachedDescription ?: renderContent(character?.description.orEmpty()).also { cachedDescription = it }
        fun personalityValue(): String = cachedPersonality ?: renderContent(character?.personality.orEmpty()).also { cachedPersonality = it }
        fun scenarioValue(): String = cachedScenario ?: renderContent(character?.scenario.orEmpty()).also { cachedScenario = it }
        fun personaValue(): String = cachedPersona ?: renderContent(persona?.description.orEmpty()).also { cachedPersona = it }
        val identifiers = rawPreset.prompts.map { it.identifier }.toSet()
        val values = linkedMapOf<String, String>()
        if ("system" in identifiers) values["system"] = renderContent("You are {{char}}.")
        if ("charName" in identifiers) values["charName"] = charNameValue
        if ("userName" in identifiers) values["userName"] = "You"
        if ("description" in identifiers) values["description"] = descriptionValue()
        if ("charDescription" in identifiers) values["charDescription"] = descriptionValue()
        if ("personality" in identifiers) values["personality"] = personalityValue()
        if ("charPersonality" in identifiers) values["charPersonality"] = personalityValue()
        if ("scenario" in identifiers) values["scenario"] = scenarioValue()
        if ("persona" in identifiers) values["persona"] = personaValue()
        if ("personaDescription" in identifiers) values["personaDescription"] = personaValue()
        if ("char" in identifiers) values["char"] = charNameValue
        if ("user" in identifiers) values["user"] = "You"
        val presetRendered = rawPreset.copy(prompts = rawPreset.prompts.map { prompt ->
            if (prompt.identifier in values) prompt.copy(content = values[prompt.identifier] ?: prompt.content) else prompt.copy(content = renderContent(prompt.content))
        })
        val modelSupportsVision = target?.capabilities?.vision != false
        val captionHook = imageCaptionHook
        val captionCache = LinkedHashMap<String, String?>()
        val history = snapshot.messages.mapIndexed { index, message ->
            val depth = snapshot.messages.size - index - 1
            var body = applyRegex(renderContent(visibleTextWithoutReasoning(message.text)), character,
                if (message.role == "user") RegexPlacement.USER_INPUT else RegexPlacement.AI_OUTPUT,
                macro, isPrompt = true, depth = depth)
            val refs = message.attachmentRefs()
            val parts = refs.map { ref ->
                var fallback = ref.fallbackText
                if (!modelSupportsVision && ref.kind == AttachmentKind.IMAGE && captionHook != null && fallback.isNullOrBlank()) {
                    val caption = if (captionCache.containsKey(ref.attachmentId)) {
                        captionCache[ref.attachmentId]
                    } else {
                        runCatching { captionHook.invoke(ref.attachmentId, ref.mimeType, false) }.getOrNull()
                            .also { captionCache[ref.attachmentId] = it }
                    }
                    if (!caption.isNullOrBlank()) {
                        fallback = caption
                        body = if (body.isBlank()) caption else "$body\n$caption"
                    }
                }
                LlmAttachmentPart.ofReference(ref.attachmentId, ref.kind, ref.mimeType, ref.fileName, ref.sizeBytes, fallback)
            }
            PromptMessage(if (message.role == "user") "user" else message.role, JsonPrimitive(body), message.speakerName.takeIf(String::isNotBlank), attachments = parts)
        }.toMutableList()
        if (draft.isNotEmpty()) history += PromptMessage("user", JsonPrimitive(draft), "You")
        val dataBankQuery = draft.ifBlank { snapshot.messages.lastOrNull { it.role.equals("user", true) }?.text.orEmpty() }
        val dataBankHook = dataBankInjectionHook
        val dataBankBlock = if (dataBankHook != null && dataBankQuery.isNotBlank()) {
            runCatching { dataBankHook.invoke(dataBankQuery, characterId?.value, snapshot.summary.id.value) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
        } else null
        val creativeHook = creativeInjectionHook
        val creativeBlock = if (creativeHook != null) {
            runCatching { creativeHook.invoke(snapshot.summary.id.value) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
        } else null
        val afterCharWithDataBank = wi.buckets.afterChar.map(macro) + listOfNotNull(dataBankBlock, creativeBlock)
        val inputs = PromptInputs(
            values, history, wi.buckets.beforeChar.map(macro), afterCharWithDataBank, authorNote = "",
            authorNoteConfig = activeNote,
            worldInfoDepth = wi.buckets.atDepth.flatMap { bucket -> bucket.contents.map { PromptDepthInjection(bucket.depth, bucket.role, macro(it)) } },
            worldInfoAnBefore = wi.buckets.beforeAn.map(macro), worldInfoAnAfter = wi.buckets.afterAn.map(macro),
            worldInfoEmBefore = wi.buckets.beforeEm.map(macro), worldInfoEmAfter = wi.buckets.afterEm.map(macro),
            promptInjections = scriptInjections.map { injection ->
                PromptInjectionSpec(injection.id, renderContent(injection.value), injection.position.wire, injection.depth, injection.role)
            },
        )
        val names = PromptNames(charName = speaker?.summary?.name ?: character?.summary?.name.orEmpty(), userName = "You", groupNames = emptyList())
        val baseAssembled = promptManager.assemble(
            presetRendered, inputs,
            maxContext = prefs.maxContextTokens.coerceAtLeast(1),
            maxResponse = effectiveMaxResponse,
            modelId = modelId,
            providerKind = providerKind,
            postProcessingMode = PromptPostProcessingMode.NONE,
            promptNames = names,
        )
        val (injectedMessages, injectedEvaluated) = applyEjsInject(baseAssembled.messages, ejsContext, worldInfo.entries)
        if (injectedEvaluated) ejsEvaluatedAny = true
        val postMode = PromptPostProcessingMode.fromWire(rawPreset.raw["custom_prompt_post_processing"]?.jsonPrimitive?.contentOrNull)
        val finalMessages = if (postMode == PromptPostProcessingMode.NONE) injectedMessages else PromptConverters.postProcessPrompt(injectedMessages, postMode, names)
        val assembled = baseAssembled.copy(messages = finalMessages, postProcessingMode = postMode)
        var updatedMetadata = withTimedState(snapshot.chatMetadata, wi.timedState)
        val existingEjsState = readMetadataValue(snapshot, ChatMetadataKeys.EJS_VARIABLES) != null
        if (ejsEvaluatedAny || existingEjsState) updatedMetadata = withEjsVariables(updatedMetadata, ejsContext.variables.snapshot())
        traceStore.record(
            chatId = snapshot.summary.id.value,
            worldbookNames = worldInfo.activeIds.map { it.value },
            trace = wi.traces.lastOrNull(),
            traces = wi.traces,
            promptSources = assembled.segmentSources,
            totalTokens = assembled.tokenCount,
        )
        return DomainResult.Ok(PromptBuild(
            assembled, worldInfo.activeIds, character, speaker,
            rawPreset.raw["squash_system_messages"]?.jsonPrimitive?.booleanOrNull == true,
            presetSampling, prefs, planResult, updatedMetadata,
            worldInfoEntryIds = wi.activated.map { it.uid },
            worldInfoTraces = wi.traces,
            modelId = modelId,
        ))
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
        val prefs = preferencesProvider()
        val template = ReasoningTemplateCatalog.resolveByName(prefs.reasoningTemplateName, prefs.customReasoningTemplates)
        var visible = text
        var guard = 0
        while (guard++ < 16) {
            val parsed = ReasoningParser.parseStreamingAuto(
                visible,
                template = template,
                customTemplates = prefs.customReasoningTemplates,
                autoParse = prefs.autoParseReasoning,
                strict = false,
            )
            if (!parsed.matched) break
            visible = parsed.content
        }
        return visible
    }

    private suspend fun activePresetRawDocument(): RawJsonDocument? {
        val id = settings.activePresetId.value ?: return null
        return (presets.get(id) as? DomainResult.Ok)?.value?.rawDocument
    }

    private suspend fun activePreset(): OpenAiPreset {
        return activePresetRawDocument()?.let { OpenAiPresetParser.parse(it) } ?: defaultPreset()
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
        val presetDoc = activePresetRawDocument()
        val card = character?.let { RegexScriptParser.parseCard(it.rawDocument) }.orEmpty()
        return RegexEngine.applyScoped(
            globalScripts = scripts,
            presetDocument = presetDoc,
            characterScripts = card,
            input = text,
            options = RegexApplyOptions(placement, isMarkdown, isPrompt, isEdit, depth),
            macroSubstitution = macro,
        )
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

    private suspend fun saveSnapshot(current: ChatSessionSnapshot, messages: List<ChatMessage>, chatMetadata: RawJsonDocument = current.chatMetadata): DomainResult<ChatSessionSnapshot> {
        val next = ChatSessionSnapshot.of(current.summary.copy(messageCount = messages.size), messages, current.activePersonaId, current.boundWorldbookIds, current.integritySlug, chatMetadata)
        return chats.save(next, current.summary.revision)
    }

    private fun metadataRead(raw: RawJsonDocument, key: String): JsonElement? {
        val root = raw.root as? JsonObject ?: return null
        val inner = root["chat_metadata"] as? JsonObject
        return inner?.get(key) ?: root[key]
    }

    private fun readMetadataValue(snapshot: ChatSessionSnapshot, key: String): JsonElement? = metadataRead(snapshot.chatMetadata, key)

    private fun updateMetadataValue(raw: RawJsonDocument, key: String, value: JsonElement?): RawJsonDocument {
        val root = raw.root as? JsonObject ?: JsonObject(emptyMap())
        val wrapper = root["chat_metadata"] as? JsonObject
        val nextRoot = LinkedHashMap<String, JsonElement>()
        if (wrapper != null) {
            val meta = LinkedHashMap<String, JsonElement>(wrapper)
            if (value == null) meta.remove(key) else meta[key] = value
            nextRoot.putAll(root)
            nextRoot["chat_metadata"] = JsonObject(meta)
        } else {
            nextRoot.putAll(root)
            if (value == null) nextRoot.remove(key) else nextRoot[key] = value
        }
        return RawJsonDocument.fromJsonObject(JsonObject(nextRoot))
    }

    private fun hasTimedEffects(state: WorldInfoTimedState): Boolean =
        state.stickyUntil.isNotEmpty() || state.cooldownUntil.isNotEmpty() || state.delayUntil.isNotEmpty() ||
            state.activatedAt.isNotEmpty() || state.stickyRecords.isNotEmpty() || state.cooldownRecords.isNotEmpty()

    private fun readTimedState(raw: RawJsonDocument): WorldInfoTimedState {
        val obj = metadataRead(raw, ChatMetadataKeys.WORLD_INFO_TIMED_STATE) as? JsonObject ?: return WorldInfoTimedState()
        return runCatching { WorldInfoTimedState.fromJson(obj) }.getOrDefault(WorldInfoTimedState())
    }

    private fun withTimedState(raw: RawJsonDocument, state: WorldInfoTimedState): RawJsonDocument {
        val existing = metadataRead(raw, ChatMetadataKeys.WORLD_INFO_TIMED_STATE) != null
        if (!hasTimedEffects(state) && !existing) return raw
        return updateMetadataValue(raw, ChatMetadataKeys.WORLD_INFO_TIMED_STATE, state.toJson())
    }

    private fun readEjsVariables(raw: RawJsonDocument): Pair<EjsValue.Obj, EjsValue.Obj> {
        val obj = metadataRead(raw, ChatMetadataKeys.EJS_VARIABLES) as? JsonObject ?: return EjsValue.Obj() to EjsValue.Obj()
        fun parse(key: String): EjsValue.Obj = obj[key]?.let { EjsValues.fromJsonElement(it) as? EjsValue.Obj } ?: EjsValue.Obj()
        return parse("global") to parse("local")
    }

    private fun withEjsVariables(raw: RawJsonDocument, snapshot: EjsVariableSnapshot): RawJsonDocument {
        val payload = buildJsonObject {
            put("global", EjsValues.toJsonElement(snapshot.global))
            put("local", EjsValues.toJsonElement(snapshot.local))
        }
        return updateMetadataValue(raw, ChatMetadataKeys.EJS_VARIABLES, payload)
    }

    private fun parseCardDepthPrompt(character: CharacterDetail?): AuthorsNoteConfig? {
        if (character == null) return null
        val root = character.rawDocument.root as? JsonObject ?: return null
        val data = root["data"] as? JsonObject ?: root
        val extensions = (data["extensions"] as? JsonObject) ?: (root["extensions"] as? JsonObject)
        val obj = (extensions?.get("depth_prompt") as? JsonObject) ?: (data["depth_prompt"] as? JsonObject) ?: return null
        return AuthorsNoteConfig.fromJson(obj)?.takeIf { it.prompt.isNotBlank() }
    }

    private fun globalAuthorsNote(): AuthorsNoteConfig? {
        globalAuthorsNoteProvider?.let { return it.invoke() }
        val raw = settings.settings.value.rawDocument.root as? JsonObject ?: return null
        val obj = (raw[ChatMetadataKeys.GLOBAL_AUTHORS_NOTE] as? JsonObject) ?: (raw["authors_note"] as? JsonObject) ?: return null
        return AuthorsNoteConfig.fromJson(obj)?.takeIf { it.prompt.isNotBlank() }
    }

    private fun resolveAuthorsNote(snapshot: ChatSessionSnapshot, character: CharacterDetail?): AuthorsNoteConfig? {
        val chatOverride = (readMetadataValue(snapshot, ChatMetadataKeys.AUTHORS_NOTE) as? JsonObject)?.let { AuthorsNoteConfig.fromJson(it) }
        if (chatOverride != null) return chatOverride
        return parseCardDepthPrompt(character) ?: globalAuthorsNote()
    }

    private suspend fun loadRegexScripts(character: CharacterDetail?): List<RegexScript> {
        val global = regex.globalScripts.value.mapNotNull { (regex.get(it.id) as? DomainResult.Ok)?.value }.flatMap { RegexScriptParser.parseGlobal(it.rawDocument) }
        val card = character?.let { RegexScriptParser.parseCard(it.rawDocument) }.orEmpty()
        return global + card
    }

    private fun applyRegexSync(
        scripts: List<RegexScript>,
        text: String,
        placement: RegexPlacement,
        macro: (String) -> String = { it },
        isMarkdown: Boolean = false,
        isPrompt: Boolean = false,
        isEdit: Boolean = false,
        depth: Int? = null,
    ): String = RegexEngine.apply(scripts, text, RegexApplyOptions(placement, isMarkdown, isPrompt, isEdit, depth), macro)

    private fun ejsRegexRunner(scripts: List<RegexScript>, macro: (String) -> String): EjsRegexRunner = EjsRegexRunner { text, placement, depth, isPrompt ->
        val mapped = when (placement) {
            EjsRegexPlacement.USER_INPUT -> RegexPlacement.USER_INPUT
            EjsRegexPlacement.AI_OUTPUT -> RegexPlacement.AI_OUTPUT
            EjsRegexPlacement.SLASH_COMMAND -> RegexPlacement.SLASH_COMMAND
            EjsRegexPlacement.WORLD_INFO -> RegexPlacement.WORLD_INFO
            EjsRegexPlacement.REASONING -> RegexPlacement.REASONING
        }
        applyRegexSync(scripts, text, mapped, macro, isPrompt = isPrompt, depth = depth)
    }

    private fun ejsFeatureEntries(entries: List<WorldInfoEntry>): List<WorldInfoEntry> = entries.map { entry ->
        val decorators = EjsFeatures.parseDecorators(entry)
        if (decorators.isSpecialEntry(entry) && entry.disabled) entry.copy(disabled = false) else entry
    }

    private fun evalEjsText(text: String, context: EjsEvaluationContext, engine: EjsTemplateEngine): String {
        if (text.indexOf("<%") < 0) return text
        return try {
            val result = engine.evalTemplateSafe(text, context)
            if (result.success) result.output else text
        } catch (_: Exception) { text }
    }

    private suspend fun loadActiveWorldInfo(
        snapshot: ChatSessionSnapshot,
        characterId: CharacterId?,
        character: CharacterDetail?,
        persona: PersonaDetail?,
    ): DomainResult<ActiveWorldInfo> {
        val activeIds = linkedSetOf<WorldbookId>()
        activeIds += settings.activeWorldbookState.value.globalEnabledIds
        characterId?.let { activeIds += settings.activeWorldbookState.value.characterBindings[it].orEmpty() }
        activeIds += snapshot.boundWorldbookIds
        val personaWorldbookId = (persona?.rawDocument?.root as? JsonObject)?.get("worldbookId")
            ?.let { it as? JsonPrimitive }?.contentOrNull?.takeIf(String::isNotBlank)?.let(::WorldbookId)
        if (personaWorldbookId != null && worldbooks.worldbooks.value.any { it.id == personaWorldbookId }) activeIds += personaWorldbookId
        val entries = mutableListOf<WorldInfoEntry>()
        val entriesByBook = LinkedHashMap<String, List<WorldInfoEntry>>()
        character?.let { detail ->
            val parsed = WorldInfoParser.parse(detail.rawDocument, "character:${detail.summary.id.value}")
            entries += parsed
            if (parsed.isNotEmpty()) entriesByBook[detail.summary.name.ifBlank { detail.summary.id.value }] = parsed
        }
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
                    val parsed = WorldInfoParser.parse(doc, "worldbook:${id.value}")
                    entries += parsed
                    entriesByBook[result.value.summary.name.ifBlank { id.value }] = parsed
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
        return DomainResult.Ok(ActiveWorldInfo(activeIds.toList(), entries, entriesByBook, scanDepthOpt, tokenBudgetOpt, recursiveOpt, caseSensitiveOpt, matchWholeWordsOpt))
    }

    private suspend fun createEjsContext(
        snapshot: ChatSessionSnapshot,
        character: CharacterDetail?,
        speaker: CharacterDetail?,
        persona: PersonaDetail?,
        worldInfo: ActiveWorldInfo,
        preset: OpenAiPreset?,
        modelId: String,
        macro: (String) -> String,
        regexScripts: List<RegexScript>,
    ): EjsContextHolder {
        val (globalVars, localVars) = readEjsVariables(snapshot.chatMetadata)
        fun characterInfo(detail: CharacterDetail): EjsCharacterInfo {
            val data = detail.cardData()
            return EjsCharacterInfo(
                name = detail.summary.name,
                description = detail.description,
                personality = detail.personality,
                scenario = detail.scenario,
                firstMessage = detail.firstMessage,
                messageExample = data.string("mes_example"),
                creatorNotes = detail.creatorNotes,
                creatorComment = data.string("creator_comment"),
                systemPrompt = detail.systemPrompt,
                postHistoryInstructions = detail.postHistoryInstructions,
                alternateGreetings = detail.alternateGreetings,
                depthPrompt = parseCardDepthPrompt(detail)?.prompt.orEmpty(),
                creator = data.string("creator"),
                worldName = detail.linkedWorldbookName.orEmpty(),
                tags = detail.summary.tags,
            )
        }
        val ejsMessages = snapshot.messages.mapIndexed { index, message ->
            EjsChatMessage(
                index = index,
                role = message.role,
                content = visibleTextWithoutReasoning(message.text),
                name = message.speakerName,
                isUser = message.role.equals("user", true),
                isSystem = message.isSystem || message.role.equals("system", true),
                swipeId = message.activeSwipeIndex,
                swipeCount = message.swipes.size.coerceAtLeast(1),
            )
        }
        val charactersList = buildList {
            character?.let { add(characterInfo(it)) }
            if (speaker != null && speaker.summary.id != character?.summary?.id) add(characterInfo(speaker))
        }
        val presetPrompts = preset?.prompts.orEmpty().map { EjsPresetPrompt(it.identifier, it.name, it.content, it.enabled) }
        val store = EjsVariableStore(globalVars = globalVars, localVars = localVars, chatMessages = ejsMessages)
        var contextRef: EjsEvaluationContext? = null
        val host = SimpleEjsHostDataProvider(
            userName = "You",
            charName = speaker?.summary?.name ?: character?.summary?.name.orEmpty(),
            chatId = snapshot.summary.id.value,
            characterId = if (charactersList.isEmpty()) -1 else 0,
            groupId = snapshot.summary.groupId?.value,
            generatingModel = modelId,
            charLoreBook = character?.linkedWorldbookName.orEmpty(),
            messages = ejsMessages,
            characters = charactersList,
            presetPrompts = presetPrompts,
            quickReplySets = emptyList(),
            slashCommandHandler = { command ->
                val trimmed = command.trim()
                if (trimmed.startsWith("/ejs")) {
                    val template = trimmed.removePrefix("/ejs").trim()
                    val ctx = contextRef
                    if (ctx != null && template.indexOf("<%") >= 0) {
                        ejsEngine.evalTemplateSafe(template, ctx).let { if (it.success) it.output else "" }
                    } else template
                } else ""
            },
        )
        val wiProvider = InMemoryEjsWorldInfoProvider(
            books = worldInfo.entriesByBook,
            defaultBook = character?.summary?.name?.takeIf { it in worldInfo.entriesByBook } ?: worldInfo.entriesByBook.keys.firstOrNull(),
            enabledBooks = worldInfo.entriesByBook.keys.toList(),
        )
        val context = EjsEvaluationContext(
            variables = store,
            hostData = host,
            worldInfo = wiProvider,
            macroExpander = EjsMacroExpander { value -> macro(value) },
            regexRunner = ejsRegexRunner(regexScripts, macro),
            injectionSession = EjsInjectionSession(),
            tempRegex = EjsTempRegexManager(),
        )
        contextRef = context
        val initial = EjsFeatures.handleInitialVariables(context, entries = ejsFeatureEntries(worldInfo.entries), engine = ejsEngine)
        return EjsContextHolder(context, initial)
    }

    private fun applyEjsInject(
        messages: List<PromptMessage>,
        context: EjsEvaluationContext,
        entries: List<WorldInfoEntry>,
    ): Pair<List<PromptMessage>, Boolean> {
        val hasInjectEntries = entries.any { entry ->
            val dec = EjsFeatures.parseDecorators(entry)
            dec.has("@@inject") || entry.comment.startsWith("@INJECT")
        }
        val hasOutletToken = messages.any { it.content.textContent().contains("{{outletPromptsInjected") }
        if (!hasInjectEntries && !hasOutletToken) return messages to false
        val originals = messages.map { EjsPromptMessage(it.role, it.content.textContent(), it.extra["identifier"]?.jsonPrimitive?.contentOrNull.orEmpty()) }
        val result = EjsFeatures.handleInjectPrompt(messages = originals, context = context, entries = ejsFeatureEntries(entries), engine = ejsEngine)
        val remaining = messages.toMutableList()
        val output = ArrayList<PromptMessage>(result.messages.size)
        fun resolveOutlets(text: String): String {
            var resolved = text
            for ((name, contents) in result.outlets) {
                resolved = resolved.replace("{{outletPromptsInjected:$name}}", contents.joinToString("\n"))
            }
            return resolved
        }
        for (message in result.messages) {
            val matchIndex = remaining.indexOfFirst { original ->
                original.role == message.role && (
                    original.content.textContent() == message.content ||
                        resolveOutlets(original.content.textContent()) == message.content
                    )
            }
            if (matchIndex >= 0) {
                val original = remaining.removeAt(matchIndex)
                val originalText = original.content.textContent()
                output += if (originalText == message.content) original else original.copy(content = JsonPrimitive(message.content))
            } else {
                output += PromptMessage(message.role, JsonPrimitive(message.content))
            }
        }
        output += remaining
        return output to true
    }



    private suspend fun hasActiveGeneration(chatId: ChatId): Boolean = activeMutex.withLock { active.containsKey(chatId) }
    suspend fun isGenerationActive(chatId: ChatId): Boolean = hasActiveGeneration(chatId)
    private fun generationConflict(chatId: ChatId, fields: Set<String> = setOf("active")): DomainResult.Err = DomainResult.Err(DomainError.Conflict.of("generation", chatId.value, fields, "Generation or revision conflict"))
    companion object {
        private const val ATTACHMENT_EXTRA_KEY = "stmini_attachments"
        private const val TEMPORARY_CHAT_KEY = "stmini_temporary"
        private const val NARRATOR_NAME_KEY = "stmini_narrator_name"
        private const val MAX_ATTACHMENT_BYTES = 64L * 1024L * 1024L
        private const val MAX_EVENT_PAYLOAD_CHARS = 2_000
    }
}

private fun ItemizedPromptBreakdown.toPromptItemizedSummary(): PromptItemizedSummary = PromptItemizedSummary(
    modelId = modelId,
    tokenizerFamily = tokenizerFamily.displayName,
    usedExactBpe = usedExactBpe,
    totalTokens = totalTokens,
    contextLimit = contextLimit,
    maxResponseTokens = maxResponseTokens,
    availableBudget = availableBudget,
    remainingTokens = remainingTokens,
    overflowTokens = overflowTokens,
    framingTokens = framingTokens,
    trimmedHistoryMessages = trimmedHistoryMessages,
    categoryTotals = PromptTokenCategory.entries.mapNotNull { category ->
        val count = categoryTotals[category] ?: 0
        if (count > 0) PromptTokenCategoryTotal(category.displayName, count, categoryPercentage(category)) else null
    },
    items = items.map { PromptTokenItemView(it.id, it.name, it.category.displayName, it.role, it.tokenCount, it.charCount) },
)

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
