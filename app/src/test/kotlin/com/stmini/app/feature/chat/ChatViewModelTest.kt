package com.stmini.app.feature.chat

import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class ChatViewModelTest {
    @Test fun `stream drafts are isolated and lifecycle completion clears and refreshes`() = runBlocking {
        val dir = Files.createTempDirectory("chat-vm").toFile()
        try {
            val c = StminiAppContainer(dir); val character = (c.characterFacade.createCharacter("A") as DomainResult.Ok).value
            val chat = (c.chatFacade.createSession(character.summary.id) as DomainResult.Ok).value.summary.id
            val vm = ChatViewModel(c); vm.selectChat(chat)
            vm.onStream(GenerationStreamState.Streaming("old", ChatId("other"), "bad", "secret"))
            assertEquals("", vm.state.value.streamingDraftText)
            vm.onStream(GenerationStreamState.Streaming("now", chat, "draft", "thinking"))
            assertEquals("draft", vm.state.value.streamingDraftText)
            assertEquals("thinking", vm.state.value.streamingDraftThinking)
            vm.onStream(GenerationStreamState.Completed("now", chat, MessageId("done")))
            assertEquals("", vm.state.value.streamingDraftText)
            assertEquals(chat, c.chatFacade.activeSession.value?.summary?.id)
            vm.onStream(GenerationStreamState.Streaming("again", chat, "discard", ""))
            vm.onStream(GenerationStreamState.Failed("again", chat, DomainError.Validation("failed", "failed")))
            assertEquals("", vm.state.value.streamingDraftText)
            assertTrue(c.chatFacade.activeSession.value?.messages.orEmpty().isEmpty())
            vm.onStream(GenerationStreamState.Streaming("cancel", chat, "discard", ""))
            vm.onStream(GenerationStreamState.Cancelled("cancel", chat))
            assertEquals("", vm.state.value.streamingDraftText)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `blank text sends queued image and PDF attachments and clears queue`() = runBlocking {
        val dir = Files.createTempDirectory("chat-vm-attachments").toFile()
        try {
            val c = StminiAppContainer(dir)
            val character = (c.characterFacade.createCharacter("A") as DomainResult.Ok).value
            val vm = ChatViewModel(c)
            for ((index, attachment) in listOf(
                PendingUserAttachment.of(AttachmentKind.IMAGE, "image/png", "image.png", byteArrayOf(1, 2, 3), fallbackText = "Image attachment: image.png", width = 1, height = 1),
                PendingUserAttachment.of(AttachmentKind.PDF, "application/pdf", "file.pdf", byteArrayOf(0x25, 0x50, 0x44, 0x46), fallbackText = "PDF attachment: file.pdf"),
            ).withIndex()) {
                val chatId = (c.chatFacade.createSession(character.summary.id, "attachment-$index") as DomainResult.Ok).value.summary.id
                val stateField = ChatViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val state = stateField.get(vm) as MutableStateFlow<ChatUiState>
                vm.selectChat(chatId)
                state.value = state.value.copy(pendingAttachments = listOf(attachment))
                val result = vm.send(chatId, "   ", "attachment-request-$index")
                assertTrue(result is DomainResult.Ok)
                assertTrue(vm.state.value.pendingAttachments.isEmpty())
                val session = c.chatFacade.openSession(chatId) as DomainResult.Ok
                val message = session.value.messages.last()
                assertEquals("user", message.role)
                assertEquals("", message.text)
                assertTrue(message.extra.root.toString().contains(attachment.fileName))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun `conflict refresh and chat switch rebuild generation`() = runBlocking {
        val dir = Files.createTempDirectory("chat-vm").toFile()
        try {
            val c = StminiAppContainer(dir); val character = (c.characterFacade.createCharacter("A") as DomainResult.Ok).value
            val session = (c.chatFacade.createSession(character.summary.id) as DomainResult.Ok).value
            val message = (c.chatFacade.sendUserMessage(session.summary.id, "hello", "request") as DomainResult.Ok).value
            val result = ChatViewModel(c).editMessage(session.summary.id, message, -1, "changed")
            assertTrue(result is DomainResult.Err)
            val second = (c.chatFacade.createSession(character.summary.id, "second") as DomainResult.Ok).value
            val vm = ChatViewModel(c); vm.selectChat(session.summary.id)
            vm.switchChat(second.summary.id)
            assertEquals(1L, c.webViewHostCoordinator.hostGeneration.value)
        } finally { dir.deleteRecursively() }
    }
}
