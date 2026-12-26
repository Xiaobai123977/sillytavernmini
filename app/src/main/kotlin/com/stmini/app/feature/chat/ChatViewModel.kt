package com.stmini.app.feature.chat

import com.stmini.app.di.StminiAppContainer
import com.stmini.app.webview.WebViewRenderRequest
import com.stmini.core.model.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

 data class ChatUiState(
    val activeChatId: ChatId? = null,
    val streamingDraftText: String = "",
    val streamingDraftThinking: String = "",
    val pendingAttachments: List<PendingUserAttachment> = emptyList(),
    val error: String? = null,
    val promptPreview: PromptPreviewSnapshot? = null,
    val authorsNote: AuthorsNoteConfig? = null,
    val authorsNoteLoading: Boolean = false,
)
sealed interface ChatEffect { data class Message(val text: String): ChatEffect }

class ChatViewModel(private val container: StminiAppContainer) {
    private val mutableState = MutableStateFlow(ChatUiState())
    val state = mutableState.asStateFlow()
    private val mutableEffects = MutableSharedFlow<ChatEffect>(extraBufferCapacity = 16)
    val effects = mutableEffects.asSharedFlow()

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
