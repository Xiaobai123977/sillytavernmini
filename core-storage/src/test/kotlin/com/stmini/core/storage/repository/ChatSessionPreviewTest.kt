package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class ChatSessionPreviewTest {
    private class TestClock(var now: Long = 100L) : Clock { override fun nowEpochMs() = now++ }
    private class TestIds : IdGenerator {
        private var seq = 0
        override fun nextId(prefix: String) = "$prefix-${++seq}"
        override fun nextToken(bytes: Int) = "tok"
    }

    private fun msg(id: String, text: String, hidden: Boolean = false) = ChatMessage.of(
        id = MessageId(id),
        role = "assistant",
        speakerName = "Hero",
        speakerCharacterId = CharacterId("char-1"),
        text = text,
        swipes = listOf(text),
        activeSwipeIndex = 0,
        isSystem = false,
        createdAtEpochMs = 1L,
        extra = RawJsonDocument.empty(),
        isHidden = hidden,
    )

    @Test
    fun `computeLastMessagePreview strips think tags, collapses whitespace, skips hidden, and truncates`() {
        assertEquals("", computeLastMessagePreview(emptyList()))
        assertEquals("", computeLastMessagePreview(listOf(msg("m1", "secret", hidden = true))))

        val withThink = listOf(
            msg("m1", "<think>inner\nreasoning</think>\nHello\n\n  world!"),
            msg("m2", "hidden tail", hidden = true),
        )
        assertEquals("Hello world!", computeLastMessagePreview(withThink))

        val withOpenThink = listOf(msg("m1", "Visible reply <think>unfinished reasoning"))
        assertEquals("Visible reply", computeLastMessagePreview(withOpenThink))

        val withMarkdownAndMacros = listOf(
            msg("m1", "*Your assistant {{char}} walks over to {{user}}* — **在线** `[查看](https://example.com)` `ok` ~~old~~"),
        )
        assertEquals("Your assistant Hero walks over to — 在线 查看 ok old", computeLastMessagePreview(withMarkdownAndMacros))

        val withHeading = listOf(msg("m1", "### 初始化完成\n> 准备就绪"))
        assertEquals("初始化完成 准备就绪", computeLastMessagePreview(withHeading))

        val longText = "a".repeat(120)
        val truncated = computeLastMessagePreview(listOf(msg("m1", longText)))
        assertEquals(80, truncated.length)
    }

    @Test
    fun `JvmChatRepository populates lastMessagePreview on save and reload`() = runBlocking {
        val dir = Files.createTempDirectory("chat-preview").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(dir, clock)
            val repo = JvmChatRepository(store, clock, TestIds())
            val messages = listOf(
                msg("m1", "First line"),
                msg("m2", "<think>plan carefully</think>\n雨夜灯火\n亮了起来"),
            )
            val snapshot = ChatSessionSnapshot.of(
                summary = ChatSessionSummary(ChatId("c1"), CharacterId("char-1"), null, "测试会话", messages.size, 0L, 1L),
                messages = messages,
                activePersonaId = null,
                boundWorldbookIds = emptyList(),
            )
            val saved = (repo.save(snapshot, null) as DomainResult.Ok).value
            assertEquals("雨夜灯火 亮了起来", saved.summary.lastMessagePreview)
            assertEquals("雨夜灯火 亮了起来", repo.sessions.value.single().lastMessagePreview)

            repo.reloadFromStore()
            assertEquals("雨夜灯火 亮了起来", repo.sessions.value.single().lastMessagePreview)
        } finally {
            dir.deleteRecursively()
        }
    }
}
