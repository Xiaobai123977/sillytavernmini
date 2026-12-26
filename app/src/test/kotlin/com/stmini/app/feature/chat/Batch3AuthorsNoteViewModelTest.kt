package com.stmini.app.feature.chat

import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class Batch3AuthorsNoteViewModelTest {
    @Test fun `view model loads saves and clears author note override and preview exposes itemized breakdown`() = runBlocking {
        val dir = Files.createTempDirectory("batch3-an-vm").toFile()
        try {
            val container = StminiAppContainer(dir)
            val character = (container.characterFacade.createCharacter("Ada") as DomainResult.Ok).value
            val session = (container.chatFacade.createSession(character.summary.id, "an-vm") as DomainResult.Ok).value
            val chatId = session.summary.id
            val vm = ChatViewModel(container)
            vm.selectChat(chatId)

            val loaded = vm.loadAuthorsNote(chatId)
            assertTrue(loaded is DomainResult.Ok)
            assertNotNull(vm.state.value.authorsNote)
            assertFalse(vm.state.value.authorsNoteLoading)

            val current = (container.chatFacade.openSession(chatId) as DomainResult.Ok).value
            val config = AuthorsNoteConfig("VIEW_MODEL_NOTE", AuthorsNotePosition.IN_CHAT, 1, "user", 2, true)
            val saved = vm.saveAuthorsNote(chatId, current.summary.revision, config)
            assertTrue(saved is DomainResult.Ok, "save failed: $saved")
            val savedRevision = (saved as DomainResult.Ok).value.summary.revision
            assertEquals("VIEW_MODEL_NOTE", vm.state.value.authorsNote?.prompt)
            assertEquals(2, vm.state.value.authorsNote?.interval)
            val persisted = (container.chatFacade.openSession(chatId) as DomainResult.Ok).value
            assertTrue(persisted.chatMetadata.root.toString().contains("VIEW_MODEL_NOTE"))

            val cleared = vm.saveAuthorsNote(chatId, savedRevision, null)
            assertTrue(cleared is DomainResult.Ok)
            assertEquals("", vm.state.value.authorsNote?.prompt)

            val preview = vm.preview(chatId, "hello")
            assertTrue(preview is DomainResult.Ok, "preview failed: $preview")
            val snapshot = vm.state.value.promptPreview
            assertNotNull(snapshot)
            val itemized = snapshot?.itemized
            assertNotNull(itemized)
            assertTrue(itemized!!.totalTokens > 0)
            assertTrue(itemized.availableBudget > 0)
            assertTrue(itemized.tokenizerFamily.isNotBlank())
            assertTrue(itemized.items.isNotEmpty())
            assertTrue(itemized.categoryTotals.isNotEmpty())
            assertTrue(itemized.items.any { it.category == "System Prompt" })
        } finally {
            dir.deleteRecursively()
        }
    }
}
