package com.stmini.app.feature.chat

import com.stmini.app.di.StminiAppContainer
import com.stmini.app.webview.WebViewRenderRequest
import com.stmini.core.engine.stscript.StscriptButtonLabel
import com.stmini.core.engine.stscript.StscriptButtonsRequest
import com.stmini.core.engine.stscript.StscriptInputRequest
import com.stmini.core.engine.stscript.StscriptPopupRequest
import com.stmini.core.engine.stscript.StscriptPopupResult
import com.stmini.core.engine.stscript.StscriptUiBroker
import com.stmini.core.engine.stscript.StscriptUiHost
import com.stmini.core.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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
)
sealed interface ChatEffect { data class Message(val text: String): ChatEffect }

class ChatViewModel(private val container: StminiAppContainer) : StscriptUiHost {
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

    init {
        StscriptUiBroker.shared.installHost(this)
    }

    fun detachUiHost() {
        if (StscriptUiBroker.shared.activeHost() === this) StscriptUiBroker.shared.installHost(null)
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

    fun selectChat(chatId: ChatId?) { val previous = mutableState.value.activeChatId; if (previous != null && previous != chatId) container.speechFacade.stopChat(previous); mutableState.value = mutableState.value.copy(activeChatId = chatId, streamingDraftText = "", streamingDraftThinking = "", error = null, authorsNote = null) }
    suspend fun prepareAttachment(source: com.stmini.app.platform.SafByteSource, name: String, mime: String?) {
        when (val result = container.attachmentIngestService.prepareAttachment(source, name, mime)) {
            is DomainResult.Ok -> mutableState.value = mutableState.value.copy(pendingAttachments = mutableState.value.pendingAttachments + result.value)
            is DomainResult.Err -> mutableState.value = mutableState.value.copy(error = result.error.message)
        }
    }
    fun removeAttachment(index: Int) { mutableState.value = mutableState.value.copy(pendingAttachments = mutableState.value.pendingAttachments.filterIndexed { i, _ -> i != index }) }
    suspend fun toggleSpeech(chatId: ChatId, message: ChatMessage) = container.speechFacade.toggleMessage(chatId, message.id, message.text)
    fun stopSpeech(chatId: ChatId) = container.speechFacade.stopChat(chatId)
    suspend fun onStream(event: GenerationStreamState) {
        val current = mutableState.value
        when (event) {
            is GenerationStreamState.Streaming -> if (event.chatId == current.activeChatId) mutableState.value = current.copy(streamingDraftText = event.accumulatedText, streamingDraftThinking = event.accumulatedThinking)
            is GenerationStreamState.Completed -> if (event.chatId == current.activeChatId) {
                mutableState.value = current.copy(streamingDraftText = "", streamingDraftThinking = "")
                container.chatFacade.openSession(event.chatId)
                container.xiaobaiContextBridge.publishAll("message_received", mapOf("chatId" to event.chatId.value, "messageId" to event.messageId.value))
            }
            is GenerationStreamState.Failed -> if (event.chatId == current.activeChatId) mutableState.value = current.copy(streamingDraftText = "", streamingDraftThinking = "", error = event.error.message)
            is GenerationStreamState.Cancelled -> if (event.chatId == current.activeChatId) mutableState.value = current.copy(streamingDraftText = "", streamingDraftThinking = "")
            GenerationStreamState.Idle -> Unit
        }
    }
    suspend fun switchChat(chatId: ChatId): DomainResult<ChatSessionSnapshot> {
        val previous = mutableState.value.activeChatId
        if (previous != chatId) container.webViewHostCoordinator.requestRebuild("chat_id_changed")
        selectChat(chatId)
        return container.chatFacade.openSession(chatId)
    }
    suspend fun editMessage(chatId: ChatId, messageId: MessageId, baseRevision: Long, newText: String): DomainResult<Unit> {
        val result = container.chatFacade.editMessage(chatId, messageId, baseRevision, newText)
        if (result is DomainResult.Ok) container.xiaobaiContextBridge.publishAll("message_updated", mapOf("chatId" to chatId.value, "messageId" to messageId.value))
        if (result is DomainResult.Err && result.error is DomainError.Conflict) container.chatFacade.openSession(chatId)
        return result
    }
    suspend fun send(chatId: ChatId, text: String, requestId: String): DomainResult<MessageId> {
        val attachments = mutableState.value.pendingAttachments
        val result = container.chatFacade.sendUserMessage(chatId, text, requestId, attachments)
        if (result is DomainResult.Ok) {
            mutableState.value = mutableState.value.copy(pendingAttachments = emptyList())
            container.xiaobaiContextBridge.publishAll("message_sent", mapOf("chatId" to chatId.value, "messageId" to result.value.value))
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
    suspend fun cancel(chatId: ChatId) = container.chatFacade.cancelGeneration(chatId)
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
}
