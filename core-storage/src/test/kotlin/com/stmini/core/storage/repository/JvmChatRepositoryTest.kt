package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class JvmChatRepositoryTest {
    private class TestClock(var now: Long = 10L) : Clock { override fun nowEpochMs() = now }
    private class TestIds : IdGenerator {
        private var next = 0
        override fun nextId(prefix: String) = "$prefix-${++next}"
        override fun nextToken(bytes: Int) = "token"
    }

    private fun snapshot(id: String, revision: Long = 0L) = ChatSessionSnapshot.of(
        ChatSessionSummary(ChatId(id), CharacterId("char"), null, "Chat", 0, revision, 1),
        emptyList(), null, emptyList(),
    )

    @Test fun `chat expected revision permits only create or matching update`() = runBlocking {
        val directory = Files.createTempDirectory("chat-revision").toFile()
        val repository = JvmChatRepository(RecoverableBlobStore(directory, TestClock()), TestClock(), TestIds())
        assertTrue(repository.save(snapshot("one"), 1L) is DomainResult.Err)
        val created = repository.save(snapshot("one"), null) as DomainResult.Ok
        assertEquals(0L, created.value.summary.revision)
        assertTrue(repository.save(snapshot("one"), null) is DomainResult.Err)
        assertTrue(repository.save(snapshot("one"), 1L) is DomainResult.Err)
        val updated = repository.save(snapshot("one"), 0L) as DomainResult.Ok
        assertEquals(1L, updated.value.summary.revision)
        directory.deleteRecursively()
        Unit
    }

    @Test fun `chat storage accepts a UTF-8 BOM before a valid metadata header`() = runBlocking {
        val directory = Files.createTempDirectory("chat-bom").toFile()
        val clock = TestClock()
        val store = RecoverableBlobStore(directory, clock)
        val repository = JvmChatRepository(store, clock, TestIds())
        assertTrue(repository.save(snapshot("one"), null) is DomainResult.Ok)
        val original = store.read("repository.chats")!!
        store.put("repository.chats", byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + original)
        val reopened = JvmChatRepository(RecoverableBlobStore(directory, clock), clock, TestIds())
        assertEquals(1, reopened.sessions.value.size)
        directory.deleteRecursively()
        Unit
    }

    @Test fun `malformed chat first lines and truncated message records are rejected`() = runBlocking {
        val directory = Files.createTempDirectory("chat-malformed-headers").toFile()
        val clock = TestClock()
        val malformed = listOf(
            "42",
            "\n{\"chat_metadata\":{}}",
            "{\"chat_metadata\":{\"id\":\"one\",\"messageCount\":1}}",
        )
        malformed.forEachIndexed { index, content ->
            val store = RecoverableBlobStore(directory, clock)
            val bytes = content.toByteArray()
            store.put("repository.chats", bytes)
            val repository = JvmChatRepository(RecoverableBlobStore(directory, clock), clock, TestIds())
            assertTrue(repository.save(snapshot("new-$index"), null) is DomainResult.Err)
            assertArrayEquals(bytes, store.read("repository.chats"))
        }
        directory.deleteRecursively()
        Unit
    }

    @Test fun `chat storage rejects invalid header integrity without overwriting bytes`() = runBlocking {
        val directory = Files.createTempDirectory("chat-integrity").toFile()
        val store = RecoverableBlobStore(directory, TestClock())
        val original = "not-json{{{\n{\"orphan\":true}".toByteArray()
        store.put("repository.chats", original)
        val repository = JvmChatRepository(store, TestClock(), TestIds())
        assertTrue(repository.save(snapshot("one"), null) is DomainResult.Err)
        assertArrayEquals(original, store.read("repository.chats"))
        directory.deleteRecursively()
        Unit
    }
}
