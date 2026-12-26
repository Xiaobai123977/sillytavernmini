package com.stmini.app.feature.chat

import com.stmini.app.di.StminiAppContainer
import com.stmini.app.webview.WebViewRenderRequest
import com.stmini.core.engine.autocomplete.ChatAutocompleteEngine
import com.stmini.core.engine.autocomplete.ChatAutocompleteMacro
import com.stmini.core.engine.autocomplete.ChatAutocompleteCommand
import com.stmini.core.engine.autocomplete.ChatAutocompleteSuggestion
import com.stmini.core.engine.chat.ChatBookmark
import com.stmini.core.engine.chat.ChatProductivityHelpers
import com.stmini.core.engine.macro.MacroRegistry
import com.stmini.core.engine.stscript.StscriptCommandNames
import com.stmini.core.engine.stscript.StscriptCommandRegistry
import com.stmini.core.engine.stscript.StscriptButtonLabel
import com.stmini.core.runtime.tavernhelper.TavernAudioState
import com.stmini.core.runtime.xiaobaix.tasks.DetectedMessageTemplate
import com.stmini.core.runtime.xiaobaix.tasks.MessagePreview
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplate
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplateEngine
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplateScope
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiReplyProgressPhase
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiReplyProgressTracker
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTask
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTaskScope
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTaskTrigger
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTasksService
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiTaskExecution
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiTaskTriggerContext
import com.stmini.core.engine.stscript.StscriptButtonsRequest
import com.stmini.core.engine.stscript.StscriptInputRequest
import com.stmini.core.engine.stscript.StscriptPopupRequest
import com.stmini.core.engine.stscript.StscriptPopupResult
import com.stmini.core.engine.stscript.StscriptUiBroker
import com.stmini.core.engine.stscript.StscriptUiHost
import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

sealed interface StscriptUiPrompt {
    val id: Long
    data class Input(override val id: Long, val request: StscriptInputRequest) : StscriptUiPrompt
    data class Popup(override val id: Long, val request: StscriptPopupRequest) : StscriptUiPrompt
    data class Buttons(override val id: Long, val request: StscriptButtonsRequest) : StscriptUiPrompt
}

 data class ChatUiState(
    val activeChatId: ChatId? = null,
    val streamingDraftText: String = "",
    val streamingDraftThinking: String = "",
    val pendingAttachments: List<PendingUserAttachment> = emptyList(),
    val error: String? = null,
    val promptPreview: PromptPreviewSnapshot? = null,
    val authorsNote: AuthorsNoteConfig? = null,
    val authorsNoteLoading: Boolean = false,
    val scriptPrompt: StscriptUiPrompt? = null,
    val scriptNotice: String? = null,
    val scriptDraftText: String? = null,
    val scriptBackground: String? = null,
    val scriptBeepCount: Int = 0,
    val scriptChatJumpFloor: Int? = null,
    val scriptReloadTick: Int = 0,
    val scriptPanelsTick: Int = 0,
    val scriptChatDisplayMode: String = "flat",
    val xiaobaiTemplates: List<XiaobaiMessageTemplate> = emptyList(),
    val xiaobaiDetectedTemplates: List<DetectedMessageTemplate> = emptyList(),
    val xiaobaiMessagePreview: MessagePreview? = null,
    val xiaobaiScheduledTasks: List<XiaobaiScheduledTask> = emptyList(),
    val xiaobaiTasksScope: XiaobaiScheduledTaskScope = XiaobaiScheduledTaskScope.GLOBAL,
    val xiaobaiTasksOwnerId: String = "",
    val xiaobaiNotice: String? = null,
    val groupAutoModeActive: Boolean = false,
    val groupAutoModeTurnCount: Int = 0,
    val groupAutoModeMaxTurns: Int = 20,
)
sealed interface ChatEffect {
    data class Message(val text: String): ChatEffect
    data class InsertInput(val text: String): ChatEffect
}

class ChatViewModel(
    private val container: StminiAppContainer,
    private val scheduledTasksService: XiaobaiScheduledTasksService = container.xiaobaiScheduledTasksService,
    private val messageTemplateEngine: XiaobaiMessageTemplateEngine = container.xiaobaiMessageTemplateEngine,
    val replyProgress: XiaobaiReplyProgressTracker = XiaobaiReplyProgressTracker(),
    private val vmScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val autocompleteEngine: ChatAutocompleteEngine = ChatAutocompleteEngine(),
) : StscriptUiHost {
    private val mutableState = MutableStateFlow(ChatUiState())
    val state = mutableState.asStateFlow()
    private val mutableEffects = MutableSharedFlow<ChatEffect>(extraBufferCapacity = 16)
    val effects = mutableEffects.asSharedFlow()

    private val promptSequence = AtomicLong(0L)
    private val promptLock = Any()
    private var pendingPromptAnswer: CompletableDeferred<Any?>? = null
    private val backgrounds = ConcurrentHashMap<String, String>()
    private val clipboard = AtomicReference("")
    @Volatile
    var beepCallback: (() -> Unit)? = null

    @Volatile
    var completionChimeCallback: (() -> Unit)? = { container.completionChimePlayer.playCompletionChime() }

    @Volatile
    private var autoModeJob: Job? = null

    @Volatile
    private var autoModeChatId: ChatId? = null

    init {
        StscriptUiBroker.shared.installHost(this)
    }

    /** Generates ranked suggestions for the active token at [cursorIndex]. */
    suspend fun autocompleteSuggestions(
        input: String,
        cursorIndex: Int = input.length,
        quickReplyLabels: List<String> = emptyList(),
        chatId: ChatId? = mutableState.value.activeChatId,
    ): List<ChatAutocompleteSuggestion> {
        val commands = (StscriptCommandRegistry().commandNames() + StscriptCommandNames.internal).sorted()
        val macroRegistry = MacroRegistry.createDefault()
        val macros = macroRegistry.getAllMacros(excludeAliases = true)
            .map { it.name }
            .plus(listOf("xbgetvar::", "xbsetvar::", "xbgetvar_yaml::", "xbgetvar_yaml_idx::"))
            .distinct()
        val variables = loadAutocompleteVariableNames(chatId)
        return autocompleteEngine.suggest(
            input = input,
            cursorIndex = cursorIndex,
            slashCommands = commands,
            macroNames = macros,
            variableNames = variables,
            quickReplyLabels = quickReplyLabels,
        )
    }

    fun applyAutocomplete(input: String, suggestion: ChatAutocompleteSuggestion): Pair<String, Int> =
        autocompleteEngine.apply(input, suggestion)

    private suspend fun loadAutocompleteVariableNames(chatId: ChatId?): List<String> {
        val names = linkedSetOf<String>()
        if (chatId != null) {
            val key = ScopeKey.of(VariableScopeKind.CHAT, chatId = chatId)
            val epoch = runCatching { container.scopedVariableRepository.activeEpochFor(key) }.getOrDefault(0L)
            when (val snap = runCatching { container.scopedVariableRepository.read(key, epoch) }.getOrNull()) {
                is DomainResult.Ok -> names += jsonObjectKeys(snap.value.data)
                else -> Unit
            }
            val metaKey = chatId
            val activeSnap = container.chatFacade.activeSession.value?.takeIf { it.summary.id == metaKey }
                ?: (container.chatFacade.openSession(chatId) as? DomainResult.Ok)?.value
            if (activeSnap != null) {
                val ejsObj = runCatching {
                    ((activeSnap.chatMetadata.root as? kotlinx.serialization.json.JsonObject)?.get("chat_metadata") as? kotlinx.serialization.json.JsonObject
                        ?: activeSnap.chatMetadata.root as? kotlinx.serialization.json.JsonObject)?.get("stmini_ejs_variables") as? kotlinx.serialization.json.JsonObject
                }.getOrNull()
                val local = ejsObj?.get("local") as? kotlinx.serialization.json.JsonObject
                if (local != null) names += local.keys
            }
        }
        return names.toList().take(500)
    }

    private fun jsonObjectKeys(doc: RawJsonDocument): Set<String> =
        (doc.root as? kotlinx.serialization.json.JsonObject)?.keys.orEmpty().toSet()

    fun detachUiHost() {
        if (StscriptUiBroker.shared.activeHost() === this) StscriptUiBroker.shared.installHost(null)
    }

    fun close() {
        stopGroupAutoMode()
        autoModeJob = null
        vmScope.cancel()
        detachUiHost()
        replyProgress.reset()
    }

    fun onCleared() {
        close()
    }

    override suspend fun input(request: StscriptInputRequest): String? {
        val answer = awaitPrompt { id -> StscriptUiPrompt.Input(id, request) }
        return answer as? String
    }

    override suspend fun popup(request: StscriptPopupRequest): StscriptPopupResult? =
        awaitPrompt { id -> StscriptUiPrompt.Popup(id, request) } as? StscriptPopupResult

    override suspend fun buttons(request: StscriptButtonsRequest): List<String>? {
        val answer = awaitPrompt { id -> StscriptUiPrompt.Buttons(id, request) }
        return (answer as? List<*>)?.filterIsInstance<String>()
    }

    override suspend fun pickIcon(chatId: String?): String? {
        val labels = listOf("fa-star", "fa-heart", "fa-book", "fa-music", "fa-bolt", "fa-face-smile")
            .map { StscriptButtonLabel(it) }
        return buttons(StscriptButtonsRequest("选择图标", labels, multiple = false, chatId = chatId))?.firstOrNull()
    }

    private suspend fun awaitPrompt(create: (Long) -> StscriptUiPrompt): Any? {
        val deferred = CompletableDeferred<Any?>()
        val id = promptSequence.incrementAndGet()
        val prompt = create(id)
        synchronized(promptLock) {
            pendingPromptAnswer?.cancel()
            pendingPromptAnswer = deferred
            mutableState.value = mutableState.value.copy(scriptPrompt = prompt)
        }
        return try {
            deferred.await()
        } finally {
            synchronized(promptLock) {
                if (pendingPromptAnswer === deferred) pendingPromptAnswer = null
            }
            if (mutableState.value.scriptPrompt?.id == id) {
                mutableState.value = mutableState.value.copy(scriptPrompt = null)
            }
        }
    }

    /** Called by the Compose dialog host to resolve the active prompting request. */
    fun answerScriptPrompt(answer: Any?) {
        val deferred = synchronized(promptLock) {
            val current = pendingPromptAnswer
            pendingPromptAnswer = null
            mutableState.value = mutableState.value.copy(scriptPrompt = null)
            current
        }
        deferred?.complete(answer)
    }

    fun answerScriptInput(value: String?) = answerScriptPrompt(value)
    fun answerScriptPopup(result: StscriptPopupResult) = answerScriptPrompt(result)
    fun answerScriptButtons(labels: List<String>?) = answerScriptPrompt(labels)
    fun cancelScriptPrompt() = answerScriptPrompt(null)
    fun dismissScriptNotice() { mutableState.value = mutableState.value.copy(scriptNotice = null) }

    override suspend fun setInput(text: String, chatId: String?) {
        val target = chatId?.let(::ChatId) ?: mutableState.value.activeChatId
        if (target != null) ChatDraftStore.set(target, text)
        mutableState.value = mutableState.value.copy(scriptDraftText = text)
    }

    override suspend fun echo(title: String?, message: String, severity: String, timeoutMs: Long?, chatId: String?) {
        val notice = if (title.isNullOrBlank()) message else "${title}: $message"
        mutableState.value = mutableState.value.copy(scriptNotice = notice)
        mutableEffects.emit(ChatEffect.Message(message))
    }

    override suspend fun background(value: String?, chatId: String?): String {
        val key = chatId ?: mutableState.value.activeChatId?.value ?: "default"
        val result = if (value == null) {
            backgrounds[key].orEmpty()
        } else {
            if (value.isEmpty()) backgrounds.remove(key) else backgrounds[key] = value
            value
        }
        mutableState.value = mutableState.value.copy(scriptBackground = result)
        return result
    }

    override suspend fun beep(chatId: String?) {
        mutableState.value = mutableState.value.copy(scriptBeepCount = mutableState.value.scriptBeepCount + 1)
        beepCallback?.invoke()
    }

    override suspend fun clipboardGet(): String = clipboard.get()

    override suspend fun clipboardSet(text: String) {
        clipboard.set(text)
    }

    override suspend fun chatJump(chatId: String?, floor: Int) {
        mutableState.value = mutableState.value.copy(scriptChatJumpFloor = floor)
    }

    override suspend fun chatReload(chatId: String?) {
        mutableState.value = mutableState.value.copy(scriptReloadTick = mutableState.value.scriptReloadTick + 1)
        if (chatId != null) container.chatFacade.openSession(ChatId(chatId))
    }

    override suspend fun showPanels(chatId: String?) {
        mutableState.value = mutableState.value.copy(scriptPanelsTick = mutableState.value.scriptPanelsTick + 1)
    }

    override suspend fun setChatDisplayMode(mode: String, chatId: String?) {
        mutableState.value = mutableState.value.copy(scriptChatDisplayMode = mode)
    }

    fun selectChat(chatId: ChatId?) {
        val previous = mutableState.value.activeChatId
        if (previous != chatId) stopGroupAutoMode()
        if (previous != null && previous != chatId) container.speechFacade.stopChat(previous)
        if (previous != chatId) replyProgress.resetForChatSwitch(chatId)
        mutableState.value = mutableState.value.copy(
            activeChatId = chatId,
            streamingDraftText = "",
            streamingDraftThinking = "",
            error = null,
            authorsNote = null,
        )
    }
    suspend fun prepareAttachment(source: com.stmini.app.platform.SafByteSource, name: String, mime: String?) {
        when (val result = container.attachmentIngestService.prepareAttachment(source, name, mime)) {
            is DomainResult.Ok -> mutableState.value = mutableState.value.copy(pendingAttachments = mutableState.value.pendingAttachments + result.value)
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(error = result.error.message)
        }
    }
    fun removeAttachment(index: Int) { mutableState.value = mutableState.value.copy(pendingAttachments = mutableState.value.pendingAttachments.filterIndexed { i, _ -> i != index }) }
    suspend fun toggleSpeech(chatId: ChatId, message: ChatMessage) = container.speechFacade.toggleMessage(chatId, message.id, message.text, message.speakerCharacterId?.value, message.speakerName)
    fun stopSpeech(chatId: ChatId) = container.speechFacade.stopChat(chatId)
    suspend fun onStream(event: GenerationStreamState) {
        val current = mutableState.value
        when (event) {
            is GenerationStreamState.Streaming -> if (event.chatId == current.activeChatId) {
                mutableState.value = current.copy(streamingDraftText = event.accumulatedText, streamingDraftThinking = event.accumulatedThinking)
                if (!replyProgress.isActiveFor(event.chatId)) {
                    replyProgress.start(event.chatId, XiaobaiReplyProgressPhase.PREPARING, event.requestId)
                }
                replyProgress.onStream(event.chatId, event.accumulatedText, event.accumulatedThinking)
            }
            is GenerationStreamState.Completed -> if (event.chatId == current.activeChatId) {
                replyProgress.complete(event.chatId)
                mutableState.value = current.copy(streamingDraftText = "", streamingDraftThinking = "")
                if (container.chatGenPreferences.value.completionSoundEnabled) {
                    runCatching { completionChimeCallback?.invoke() }
                }
                val openedSnapshot = when (val opened = container.chatFacade.openSession(event.chatId)) {
                    is DomainResult.Ok -> opened.value
                    is DomainResult.Err -> null
                }
                container.xiaobaiContextBridge.publishAll("message_received", mapOf("chatId" to event.chatId.value, "messageId" to event.messageId.value))
                triggerScheduledTasks(event.chatId, XiaobaiScheduledTaskTrigger.AFTER_AI, openedSnapshot, event.messageId.value)
            }
            is GenerationStreamState.Failed -> {
                if (event.chatId == current.activeChatId) {
                    replyProgress.fail(event.chatId)
                    mutableState.value = current.copy(streamingDraftText = "", streamingDraftThinking = "", error = event.error.message)
                }
                stopGroupAutoMode()
            }
            is GenerationStreamState.Cancelled -> {
                if (event.chatId == current.activeChatId) {
                    replyProgress.cancel(event.chatId)
                    mutableState.value = current.copy(streamingDraftText = "", streamingDraftThinking = "")
                }
                stopGroupAutoMode()
            }
            GenerationStreamState.Idle -> Unit
        }
    }
    suspend fun switchChat(chatId: ChatId): DomainResult<ChatSessionSnapshot> {
        val previous = mutableState.value.activeChatId
        if (previous != chatId) container.webViewHostCoordinator.requestRebuild("chat_id_changed")
        selectChat(chatId)
        val result = container.chatFacade.openSession(chatId)
        if (result is DomainResult.Ok && previous != chatId) {
            triggerScheduledTasks(chatId, XiaobaiScheduledTaskTrigger.ON_CHAT_CHANGED, result.value)
            if (result.value.messages.size <= 1) {
                triggerScheduledTasks(chatId, XiaobaiScheduledTaskTrigger.ON_INIT, result.value)
            }
        }
        return result
    }
    suspend fun editMessage(chatId: ChatId, messageId: MessageId, baseRevision: Long, newText: String): DomainResult<Unit> {
        val result = container.chatFacade.editMessage(chatId, messageId, baseRevision, newText)
        if (result is DomainResult.Ok) container.xiaobaiContextBridge.publishAll("message_updated", mapOf("chatId" to chatId.value, "messageId" to messageId.value))
        if (result is DomainResult.Err && result.error is DomainError.Conflict) container.chatFacade.openSession(chatId)
        return result
    }
    suspend fun send(chatId: ChatId, text: String, requestId: String): DomainResult<MessageId> {
        stopGroupAutoMode()
        val attachments = mutableState.value.pendingAttachments
        val result = container.chatFacade.sendUserMessage(chatId, text, requestId, attachments)
        if (result is DomainResult.Ok) {
            mutableState.value = mutableState.value.copy(pendingAttachments = emptyList())
            container.xiaobaiContextBridge.publishAll("message_sent", mapOf("chatId" to chatId.value, "messageId" to result.value.value))
            val snapshot = container.chatFacade.activeSession.value?.takeIf { it.summary.id == chatId }
            triggerScheduledTasks(chatId, XiaobaiScheduledTaskTrigger.AFTER_USER, snapshot, result.value.value)
        }
        return result
    }
    fun render(request: WebViewRenderRequest) = container.webViewHostCoordinator.submitRenderRequest(request)
    suspend fun preview(chatId: ChatId, input: String): DomainResult<PromptPreviewSnapshot> {
        val result = container.chatFacade.previewPrompt(chatId, input)
        if (result is DomainResult.Ok) mutableState.value = mutableState.value.copy(promptPreview = result.value)
        return result
    }
    suspend fun loadAuthorsNote(chatId: ChatId): DomainResult<AuthorsNoteConfig> {
        mutableState.value = mutableState.value.copy(authorsNoteLoading = true)
        val result = container.chatFacade.getEffectiveAuthorsNote(chatId)
        mutableState.value = when (result) {
            is DomainResult.Ok -> mutableState.value.copy(authorsNote = result.value, authorsNoteLoading = false)
            is DomainResult.Err -> mutableState.value.copy(authorsNoteLoading = false, error = result.error.message)
        }
        return result
    }
    suspend fun saveAuthorsNote(chatId: ChatId, baseRevision: Long, config: AuthorsNoteConfig?): DomainResult<ChatSessionSnapshot> {
        val result = container.chatFacade.updateAuthorsNote(chatId, baseRevision, config)
        when (result) {
            is DomainResult.Ok -> {
                container.chatFacade.openSession(chatId)
                when (val effective = container.chatFacade.getEffectiveAuthorsNote(chatId)) {
                    is DomainResult.Ok -> mutableState.value = mutableState.value.copy(authorsNote = effective.value, error = null)
                    is DomainResult.Err -> mutableState.value = mutableState.value.copy(authorsNote = config, error = null)
                }
            }
            is DomainResult.Err -> {
                mutableState.value = mutableState.value.copy(error = result.error.message)
                if (result.error is DomainError.Conflict) container.chatFacade.openSession(chatId)
            }
        }
        return result
    }
    suspend fun cancel(chatId: ChatId): DomainResult<Unit> {
        stopGroupAutoMode()
        return container.chatFacade.cancelGeneration(chatId)
    }

    // ---- Group chat auto-mode & productivity ----

    fun toggleGroupAutoMode(chatId: ChatId? = mutableState.value.activeChatId) {
        if (mutableState.value.groupAutoModeActive) stopGroupAutoMode() else startGroupAutoMode(chatId)
    }

    fun startGroupAutoMode(chatId: ChatId? = mutableState.value.activeChatId) {
        val targetChat = chatId ?: return
        if (mutableState.value.activeChatId != targetChat) return
        val snapshot = container.chatFacade.activeSession.value?.takeIf { it.summary.id == targetChat } ?: return
        if (snapshot.summary.groupId == null) return
        val maxTurns = container.chatGenPreferences.value.groupAutoModeMaxTurns.coerceIn(1, 100)
        val delayMs = container.chatGenPreferences.value.groupAutoModeDelayMs.coerceIn(500L, 30000L)
        stopGroupAutoMode()
        autoModeChatId = targetChat
        mutableState.value = mutableState.value.copy(
            groupAutoModeActive = true,
            groupAutoModeTurnCount = 0,
            groupAutoModeMaxTurns = maxTurns,
        )
        val job = vmScope.launch {
            try {
                var turns = 0
                // Wait for any in-flight generation on this chat to settle first.
                while (isActive && container.chatFacade.isGenerationActive(targetChat)) {
                    kotlinx.coroutines.delay(100L)
                }
                while (isActive && turns < maxTurns && mutableState.value.activeChatId == targetChat) {
                    mutableState.value = mutableState.value.copy(groupAutoModeTurnCount = turns)
                    when (val triggered = container.chatFacade.triggerGroupTurn(targetChat, null, autoMode = true)) {
                        is DomainResult.Err -> break
                        is DomainResult.Ok -> Unit
                    }
                    // Wait until the launched generation actually starts or completes quickly.
                    var waited = 0
                    while (isActive && waited < 100) {
                        if (container.chatFacade.isGenerationActive(targetChat)) break
                        kotlinx.coroutines.delay(25L)
                        waited++
                    }
                    while (isActive && container.chatFacade.isGenerationActive(targetChat)) {
                        val streamState = container.chatFacade.streamState.value
                        if (streamState is GenerationStreamState.Failed && streamState.chatId == targetChat) break
                        if (streamState is GenerationStreamState.Cancelled && streamState.chatId == targetChat) break
                        if (mutableState.value.activeChatId != targetChat) return@launch
                        kotlinx.coroutines.delay(80L)
                    }
                    if (!isActive || mutableState.value.activeChatId != targetChat) break
                    when (val st = container.chatFacade.streamState.value) {
                        is GenerationStreamState.Failed -> if (st.chatId == targetChat) return@launch
                        is GenerationStreamState.Cancelled -> if (st.chatId == targetChat) return@launch
                        else -> Unit
                    }
                    turns += 1
                    mutableState.value = mutableState.value.copy(groupAutoModeTurnCount = turns)
                    if (turns >= maxTurns) break
                    kotlinx.coroutines.delay(delayMs)
                }
            } catch (_: CancellationException) {
                // Normal cancellation from stop / chat switch / close.
            } finally {
                if (autoModeChatId == targetChat) {
                    autoModeChatId = null
                    mutableState.value = mutableState.value.copy(groupAutoModeActive = false)
                }
            }
        }
        autoModeJob = job
        job.invokeOnCompletion {
            if (autoModeJob === job && autoModeChatId == targetChat) {
                autoModeChatId = null
                mutableState.value = mutableState.value.copy(groupAutoModeActive = false)
            }
        }
    }

    fun stopGroupAutoMode() {
        autoModeJob?.cancel()
        autoModeJob = null
        autoModeChatId = null
        if (mutableState.value.groupAutoModeActive || mutableState.value.groupAutoModeTurnCount != 0) {
            mutableState.value = mutableState.value.copy(groupAutoModeActive = false, groupAutoModeTurnCount = 0)
        }
    }

    private fun concreteChatFacade() = container.chatFacade

    suspend fun toggleMessageBookmark(chatId: ChatId, messageId: MessageId): DomainResult<Boolean> {
        val res = concreteChatFacade().toggleMessageBookmark(chatId, messageId)
        if (res is DomainResult.Ok) container.chatFacade.openSession(chatId)
        return res
    }

    suspend fun addChatBookmark(chatId: ChatId, messageId: MessageId, title: String, note: String): DomainResult<ChatBookmark> {
        val res = concreteChatFacade().addChatBookmark(chatId, messageId, title, note)
        if (res is DomainResult.Ok) container.chatFacade.openSession(chatId)
        return res
    }

    suspend fun removeChatBookmark(chatId: ChatId, bookmarkId: String): DomainResult<Unit> {
        val res = concreteChatFacade().removeChatBookmark(chatId, bookmarkId)
        if (res is DomainResult.Ok) container.chatFacade.openSession(chatId)
        return res
    }

    suspend fun listChatBookmarks(chatId: ChatId): List<ChatBookmark> = concreteChatFacade().listChatBookmarks(chatId)

    suspend fun createBookmarkBranch(chatId: ChatId, messageId: MessageId, newTitle: String?) =
        concreteChatFacade().createBookmarkBranch(chatId, messageId, newTitle)

    suspend fun createChatFromTemplate(sourceChatId: ChatId, newTitle: String? = null) =
        concreteChatFacade().createChatFromTemplate(sourceChatId, newTitle)
    suspend fun regenerate(chatId: ChatId, messageId: MessageId? = null) = container.chatFacade.regenerate(chatId, messageId)
    suspend fun swipe(chatId: ChatId, messageId: MessageId, index: Int): DomainResult<Unit> = container.chatFacade.swipeMessage(chatId, messageId, index).also {
        if (it is DomainResult.Ok) container.xiaobaiContextBridge.publishAll("message_swiped", mapOf("chatId" to chatId.value, "messageId" to messageId.value, "swipeIndex" to index.toString()))
    }
    suspend fun deleteMessage(chatId: ChatId, messageId: MessageId): DomainResult<Unit> = container.chatFacade.deleteMessage(chatId, messageId).also {
        if (it is DomainResult.Ok) container.xiaobaiContextBridge.publishAll("message_deleted", mapOf("chatId" to chatId.value, "messageId" to messageId.value))
        container.chatFacade.openSession(chatId)
    }
    suspend fun fork(chatId: ChatId, messageId: MessageId) = container.chatFacade.forkBranch(chatId, messageId)
    suspend fun distill(chatId: ChatId) = container.memoryFacade.distillMemories(chatId)
    suspend fun openSession(chatId: ChatId) = container.chatFacade.openSession(chatId)
    suspend fun executeScript(source: String) = container.stscriptExecutor.execute(source)
    suspend fun approve(request: ExtensionApprovalRequest, allow: Boolean, persist: Boolean) = container.extensionFacade.resolveApproval(request.requestId, allow, persist, request.revision)

    // ---- XiaobaiX 3-scope scheduled tasks ----

    suspend fun listXiaobaiScheduledTasks(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String = "",
    ): DomainResult<List<XiaobaiScheduledTask>> {
        val result = scheduledTasksService.listTasks(scope, ownerId)
        if (result is DomainResult.Ok) {
            mutableState.value = mutableState.value.copy(
                xiaobaiScheduledTasks = result.value,
                xiaobaiTasksScope = scope,
                xiaobaiTasksOwnerId = if (scope == XiaobaiScheduledTaskScope.GLOBAL) "" else ownerId.trim(),
            )
        }
        return result
    }

    suspend fun saveXiaobaiScheduledTask(task: XiaobaiScheduledTask): DomainResult<XiaobaiScheduledTask> {
        val result = scheduledTasksService.saveTask(task)
        when (result) {
            is DomainResult.Ok -> {
                mutableState.value = mutableState.value.copy(xiaobaiNotice = "循环任务已保存")
                listXiaobaiScheduledTasks(result.value.scope, result.value.ownerId)
            }
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(xiaobaiNotice = result.error.message)
        }
        return result
    }

    suspend fun deleteXiaobaiScheduledTask(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        taskId: String,
    ): DomainResult<Unit> {
        val result = scheduledTasksService.deleteTask(scope, ownerId, taskId)
        when (result) {
            is DomainResult.Ok -> {
                mutableState.value = mutableState.value.copy(xiaobaiNotice = "循环任务已删除")
                listXiaobaiScheduledTasks(scope, ownerId)
            }
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(xiaobaiNotice = result.error.message)
        }
        return result
    }

    suspend fun setXiaobaiScheduledTaskEnabled(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        taskId: String,
        enabled: Boolean,
    ): DomainResult<XiaobaiScheduledTask> {
        val result = scheduledTasksService.setTaskEnabled(scope, ownerId, taskId, enabled)
        when (result) {
            is DomainResult.Ok -> listXiaobaiScheduledTasks(scope, ownerId)
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(xiaobaiNotice = result.error.message)
        }
        return result
    }

    suspend fun runXiaobaiScheduledTaskNow(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        taskId: String,
        chatId: ChatId,
        characterId: CharacterId? = null,
        presetId: PresetId? = null,
    ): DomainResult<XiaobaiTaskExecution> {
        val result = scheduledTasksService.runTaskNow(
            scope = scope,
            ownerId = ownerId,
            taskId = taskId,
            chatId = chatId,
            characterId = characterId?.value,
            presetId = presetId?.value,
            runner = ::executeScheduledTaskCommand,
        )
        when (result) {
            is DomainResult.Ok -> {
                val error = result.value.error
                mutableState.value = mutableState.value.copy(
                    xiaobaiNotice = error?.let { "任务已执行但报错：" + it } ?: "任务已执行",
                )
                listXiaobaiScheduledTasks(scope, ownerId)
            }
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(xiaobaiNotice = result.error.message)
        }
        return result
    }

    suspend fun exportXiaobaiScheduledTasksJson(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String = "",
    ): DomainResult<String> = scheduledTasksService.exportScopeJson(scope, ownerId)

    suspend fun importXiaobaiScheduledTasksJson(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        jsonText: String,
        replace: Boolean = false,
    ): DomainResult<List<XiaobaiScheduledTask>> {
        val result = scheduledTasksService.importScopeJson(scope, ownerId, jsonText, replace)
        when (result) {
            is DomainResult.Ok -> {
                mutableState.value = mutableState.value.copy(xiaobaiNotice = "已导入 " + result.value.size + " 个循环任务")
                listXiaobaiScheduledTasks(scope, ownerId)
            }
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(xiaobaiNotice = result.error.message)
        }
        return result
    }

    private suspend fun triggerScheduledTasks(
        chatId: ChatId,
        trigger: XiaobaiScheduledTaskTrigger,
        snapshot: ChatSessionSnapshot?,
        messageId: String? = null,
    ) {
        try {
            val session = snapshot ?: container.chatFacade.activeSession.value?.takeIf { it.summary.id == chatId }
            val messages = session?.messages.orEmpty()
            val total = messages.size
            val user = messages.count { it.role.equals("user", true) && !it.isSystem }
            val ai = messages.count { !it.role.equals("user", true) && !it.isSystem }
            val floor = if (messages.isEmpty()) -1 else messages.lastIndex
            val context = XiaobaiTaskTriggerContext(
                chatId = chatId,
                trigger = trigger,
                floor = floor,
                totalFloors = total,
                userFloors = user,
                aiFloors = ai,
                characterId = session?.summary?.characterId?.value,
                presetId = container.resourceFacade.activePresetId.value?.value,
                messageId = messageId,
            )
            when (val report = scheduledTasksService.trigger(context, ::executeScheduledTaskCommand)) {
                is DomainResult.Ok -> {
                    val error = report.value.executions.firstOrNull { it.error != null }?.error
                    if (error != null) mutableState.value = mutableState.value.copy(xiaobaiNotice = "循环任务报错：" + error)
                }
                is DomainResult.Err -> Unit
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Scheduled task failures must never break the chat turn.
        }
    }

    private suspend fun executeScheduledTaskCommand(task: XiaobaiScheduledTask, commands: String): DomainResult<String?> {
        val trimmed = commands.trim()
        if (trimmed.isEmpty()) return DomainResult.Ok(null)
        val normalized = if (trimmed.startsWith("/")) trimmed else "/" + trimmed
        return when (val result = container.stscriptExecutor.execute(normalized)) {
            is DomainResult.Ok -> DomainResult.Ok(result.value.output)
            is DomainResult.Err -> result
        }
    }

    // ---- XiaobaiX message templates & preview ----

    suspend fun listXiaobaiTemplates(): DomainResult<List<XiaobaiMessageTemplate>> {
        val result = messageTemplateEngine.listTemplates()
        if (result is DomainResult.Ok) mutableState.value = mutableState.value.copy(xiaobaiTemplates = result.value)
        return result
    }

    suspend fun saveXiaobaiTemplate(template: XiaobaiMessageTemplate): DomainResult<XiaobaiMessageTemplate> {
        val result = messageTemplateEngine.saveTemplate(template)
        when (result) {
            is DomainResult.Ok -> {
                mutableState.value = mutableState.value.copy(xiaobaiNotice = "模板已保存")
                listXiaobaiTemplates()
            }
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(xiaobaiNotice = result.error.message)
        }
        return result
    }

    suspend fun deleteXiaobaiTemplate(templateId: String): DomainResult<Unit> {
        val result = messageTemplateEngine.deleteTemplate(templateId)
        when (result) {
            is DomainResult.Ok -> {
                mutableState.value = mutableState.value.copy(xiaobaiNotice = "模板已删除")
                listXiaobaiTemplates()
            }
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(xiaobaiNotice = result.error.message)
        }
        return result
    }

    suspend fun importXiaobaiTemplatesJson(jsonText: String, replace: Boolean = false): DomainResult<List<XiaobaiMessageTemplate>> {
        val result = messageTemplateEngine.importJson(jsonText, replace)
        when (result) {
            is DomainResult.Ok -> {
                mutableState.value = mutableState.value.copy(xiaobaiNotice = "已导入 " + result.value.size + " 个消息模板")
                listXiaobaiTemplates()
            }
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(xiaobaiNotice = result.error.message)
        }
        return result
    }

    suspend fun exportXiaobaiTemplatesJson(): DomainResult<String> = messageTemplateEngine.exportJson()

    fun detectXiaobaiTemplates(text: String): List<DetectedMessageTemplate> {
        val detected = messageTemplateEngine.detectTemplates(text)
        mutableState.value = mutableState.value.copy(xiaobaiDetectedTemplates = detected)
        return detected
    }

    suspend fun detectXiaobaiTemplatesFromCard(characterId: CharacterId?): List<DetectedMessageTemplate> {
        if (characterId == null) return emptyList()
        val detail = when (val result = container.characterFacade.getCharacter(characterId)) {
            is DomainResult.Ok -> result.value
            is DomainResult.Err -> null
        }
        val detected = detail?.let { messageTemplateEngine.detectFromCharacterCard(it.rawDocument) }.orEmpty()
        if (detected.isNotEmpty()) {
            val merged = (mutableState.value.xiaobaiDetectedTemplates + detected)
                .distinctBy { Triple(it.kind, it.title, it.raw) }
                .take(24)
            mutableState.value = mutableState.value.copy(xiaobaiDetectedTemplates = merged)
        }
        return detected
    }

    fun renderXiaobaiTemplate(content: String, fields: Map<String, String>, missingPlaceholder: String = ""): String =
        messageTemplateEngine.renderPreview(content, fields, missingPlaceholder)

    fun previewXiaobaiMessage(text: String, maxChars: Int = 160): MessagePreview {
        val preview = messageTemplateEngine.previewMessage(text, maxChars)
        mutableState.value = mutableState.value.copy(xiaobaiMessagePreview = preview)
        return preview
    }

    suspend fun emitXiaobaiInsertText(text: String) {
        mutableEffects.emit(ChatEffect.InsertInput(text))
    }

    fun dismissXiaobaiNotice() {
        mutableState.value = mutableState.value.copy(xiaobaiNotice = null)
    }

    // ---- XiaobaiX quick audio controls ----

    fun xiaobaiAudioQuickState(): XiaobaiAudioQuickState = buildXiaobaiAudioQuickState(
        speechState = container.speechFacade.playbackState.value,
        speechConfig = container.speechFacade.config.value,
        bgmState = container.tavernRuntimeApiService.getCurrentAudio("bgm"),
    )

    suspend fun toggleXiaobaiSpeech(chatId: ChatId, message: ChatMessage?): DomainResult<Unit> =
        if (message == null) container.speechFacade.preview("语音朗读测试")
        else container.speechFacade.toggleMessage(chatId, message.id, message.text, message.speakerCharacterId?.value, message.speakerName)

    fun stopXiaobaiSpeech(chatId: ChatId) {
        container.speechFacade.stopChat(chatId)
    }

    fun controlXiaobaiBgm(action: String): Boolean {
        val normalized = action.trim().lowercase()
        val current = container.tavernRuntimeApiService.getCurrentAudio("bgm")
        val updated: TavernAudioState = when (normalized) {
            "play", "resume" -> {
                val track = current.playlist.lastOrNull { it.url.isNotBlank() } ?: return false
                when (val result = container.tavernRuntimeApiService.playAudio("bgm", track.title, track.url)) {
                    is DomainResult.Ok -> result.value
                    is DomainResult.Err -> return false
                }
            }
            "pause" -> container.tavernRuntimeApiService.pauseAudio("bgm")
            "stop" -> container.tavernRuntimeApiService.stopAudio("bgm")
            else -> return false
        }
        container.webViewHostCoordinator.broadcastScriptEvent(
            "stmini:audio_control",
            buildJsonObject {
                put("type", "bgm")
                put("action", normalized)
                put("url", updated.src)
                put("title", updated.title)
                put("playing", updated.playing)
            },
        )
        return true
    }
}
