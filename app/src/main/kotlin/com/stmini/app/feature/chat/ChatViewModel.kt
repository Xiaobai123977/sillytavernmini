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
    val error: String? = null,
    val promptPreview: PromptPreviewSnapshot? = null,
)
sealed interface ChatEffect { data class Message(val text: String): ChatEffect }

class ChatViewModel(private val container: StminiAppContainer) {
    private val mutableState = MutableStateFlow(ChatUiState())
    val state = mutableState.asStateFlow()
    private val mutableEffects = MutableSharedFlow<ChatEffect>(extraBufferCapacity = 16)
    val effects = mutableEffects.asSharedFlow()

    fun selectChat(chatId: ChatId?) { mutableState.value = mutableState.value.copy(activeChatId = chatId, streamingDraftText = "", streamingDraftThinking = "", error = null) }
    suspend fun onStream(event: GenerationStreamState) {
        val current = mutableState.value
        when (event) {
            is GenerationStreamState.Streaming -> if (event.chatId == current.activeChatId) mutableState.value = current.copy(streamingDraftText = event.accumulatedText, streamingDraftThinking = event.accumulatedThinking)
            is GenerationStreamState.Completed -> if (event.chatId == current.activeChatId) { mutableState.value = current.copy(streamingDraftText = "", streamingDraftThinking = ""); container.chatFacade.openSession(event.chatId) }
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
        if (result is DomainResult.Err && result.error is DomainError.Conflict) container.chatFacade.openSession(chatId)
        return result
    }
    suspend fun send(chatId: ChatId, text: String, requestId: String): DomainResult<MessageId> = container.chatFacade.sendUserMessage(chatId, text, requestId)
    fun render(request: WebViewRenderRequest) = container.webViewHostCoordinator.submitRenderRequest(request)
    suspend fun preview(chatId: ChatId, input: String): DomainResult<PromptPreviewSnapshot> {
        val result = container.chatFacade.previewPrompt(chatId, input)
        if (result is DomainResult.Ok) mutableState.value = mutableState.value.copy(promptPreview = result.value)
        return result
    }
    suspend fun cancel(chatId: ChatId) = container.chatFacade.cancelGeneration(chatId)
    suspend fun regenerate(chatId: ChatId, messageId: MessageId? = null) = container.chatFacade.regenerate(chatId, messageId)
    suspend fun swipe(chatId: ChatId, messageId: MessageId, index: Int) = container.chatFacade.swipeMessage(chatId, messageId, index)
    suspend fun deleteMessage(chatId: ChatId, messageId: MessageId): DomainResult<Unit> = container.chatFacade.deleteMessage(chatId, messageId).also { container.chatFacade.openSession(chatId) }
    suspend fun fork(chatId: ChatId, messageId: MessageId) = container.chatFacade.forkBranch(chatId, messageId)
    suspend fun distill(chatId: ChatId) = container.memoryFacade.distillMemories(chatId)
    suspend fun openSession(chatId: ChatId) = container.chatFacade.openSession(chatId)
    suspend fun executeScript(source: String) = container.stscriptExecutor.execute(source)
    suspend fun approve(request: ExtensionApprovalRequest, allow: Boolean, persist: Boolean) = container.extensionFacade.resolveApproval(request.requestId, allow, persist, request.revision)
}
