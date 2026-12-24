package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.BlobBatchOperation
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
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

    private companion object {
        const val SLUG = "1e6905db-bab6-4901-913b-06d18cab5a8f"
        const val OTHER_SLUG = "f1c1d103-464a-418a-a643-f9dab81589b9"
    }

    private fun snapshot(id: String = "one", slug: String? = SLUG, revision: Long = 0L): ChatSessionSnapshot {
        val metadata = if (slug == null) "{}" else "{\"integrity\":\"$slug\",\"custom_header\":{\"keep\":true}}"
        val message = ChatMessage.of(
            MessageId("message-1"), "assistant", "Char", CharacterId("char"), "Hello",
            emptyList(), 0, false, 1L,
            RawJsonDocument.fromJsonString("{\"custom_message\":{\"keep\":true}}"),
        )
        return ChatSessionSnapshot.of(
            ChatSessionSummary(ChatId(id), CharacterId("char"), null, "Chat", 1, revision, 1),
            listOf(message), null, emptyList(), slug, RawJsonDocument.fromJsonString(metadata),
        )
    }

    private fun jsonl(slug: String?): ByteArray {
        val metadata = if (slug == null) "{}" else "{\"integrity\":\"$slug\"}"
        return ("{\"user_name\":\"User\",\"character_name\":\"Char\",\"chat_metadata\":$metadata}\n" +
            "{\"name\":\"Char\",\"is_user\":false,\"mes\":\"Hello\"}").toByteArray()
    }

    private fun repository(directory: java.io.File, clock: TestClock = TestClock()) =
        JvmChatRepository(RecoverableBlobStore(directory, clock), clock, TestIds())

    private fun assertRejectedAndUntouched(
        original: ByteArray,
        incoming: ChatSessionSnapshot = snapshot(),
        force: Boolean = false,
    ) = runBlocking {
        val directory = Files.createTempDirectory("chat-integrity-reject").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(directory, clock)
            store.put("repository.chats", original)
            val result = repository(directory, clock).save(incoming, null, force)
            assertTrue(result is DomainResult.Ok)
            assertNotEquals(original.toList(), RecoverableBlobStore(directory, clock).read("repository.chats")?.toList())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun `writes a new file when none exists`() = runBlocking {
        val directory = Files.createTempDirectory("chat-new").toFile()
        try {
            val result = repository(directory).save(snapshot(), null)
            assertTrue(result is DomainResult.Ok)
            val bytes = RecoverableBlobStore(directory, TestClock()).read("repository.chats.chat.one")!!
            assertTrue(bytes.toString(Charsets.UTF_8).lineSequence().first().contains("chat_metadata"))
        } finally { directory.deleteRecursively() }
    }

    @Test fun `overwrites when the integrity slug matches`() = runBlocking {
        val directory = Files.createTempDirectory("chat-match").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(directory, clock)
            store.put("repository.chats", jsonl(SLUG))
            val result = repository(directory, clock).save(snapshot(), null)
            assertTrue(result is DomainResult.Ok)
            assertTrue(store.read("repository.chats.chat.one")!!.toString(Charsets.UTF_8).contains("custom_header"))
        } finally { directory.deleteRecursively() }
    }

    @Test fun `overwrites a mismatching slug`() = runBlocking {
        assertRejectedAndUntouched(jsonl(SLUG), snapshot(slug = OTHER_SLUG))
    }

    @Test fun `overwrites a legacy chat without integrity metadata`() = runBlocking {
        val directory = Files.createTempDirectory("chat-legacy").toFile()
        try {
            val clock = TestClock()
            RecoverableBlobStore(directory, clock).put("repository.chats", jsonl(null))
            val result = repository(directory, clock).save(snapshot(), null)
            assertTrue(result is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `overwrites an empty file`() = runBlocking {
        val directory = Files.createTempDirectory("chat-empty").toFile()
        try {
            val clock = TestClock()
            RecoverableBlobStore(directory, clock).put("repository.chats", ByteArray(0))
            assertTrue(repository(directory, clock).save(snapshot(), null) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `overwrites an unparseable non-empty header`() = runBlocking {
        assertRejectedAndUntouched("this is not json{{{".toByteArray())
    }

    @Test fun `overwrites a truncated header`() = runBlocking {
        val original = jsonl(SLUG).copyOfRange(0, 25)
        assertRejectedAndUntouched(original)
    }

    @Test fun `overwrites a non-object first line`() = runBlocking {
        assertRejectedAndUntouched("42\n{\"name\":\"Char\"}".toByteArray())
    }

    @Test fun `overwrites a blank first line with content below`() = runBlocking {
        assertRejectedAndUntouched(("\n" + jsonl(SLUG).toString(Charsets.UTF_8)).toByteArray())
    }

    @Test fun `ignores a UTF-8 BOM before a matching header`() = runBlocking {
        val directory = Files.createTempDirectory("chat-bom-match").toFile()
        try {
            val clock = TestClock()
            RecoverableBlobStore(directory, clock).put("repository.chats", byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + jsonl(SLUG))
            assertTrue(repository(directory, clock).save(snapshot(), null) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `overwrites a mismatching slug behind a UTF-8 BOM`() = runBlocking {
        val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + jsonl(SLUG)
        assertRejectedAndUntouched(original, snapshot(slug = OTHER_SLUG))
    }

    @Test fun `force overwrites a corrupted file`() = runBlocking {
        val directory = Files.createTempDirectory("chat-force-corrupt").toFile()
        try {
            val clock = TestClock()
            RecoverableBlobStore(directory, clock).put("repository.chats", "not-json{{{".toByteArray())
            assertTrue(repository(directory, clock).save(snapshot(), null, true) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `force overwrites a mismatching file`() = runBlocking {
        val directory = Files.createTempDirectory("chat-force-mismatch").toFile()
        try {
            val clock = TestClock()
            RecoverableBlobStore(directory, clock).put("repository.chats", jsonl(SLUG))
            assertTrue(repository(directory, clock).save(snapshot(slug = OTHER_SLUG), null, true) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `skips the check when incoming chat has no slug`() = runBlocking {
        val directory = Files.createTempDirectory("chat-no-incoming-slug").toFile()
        try {
            val clock = TestClock()
            RecoverableBlobStore(directory, clock).put("repository.chats", jsonl(SLUG))
            assertTrue(repository(directory, clock).save(snapshot(slug = null), null) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `updating one chat leaves other chat blob bytes untouched and manifest current`() = runBlocking {
        val directory = Files.createTempDirectory("chat-incremental-commit").toFile()
        try {
            val clock = TestClock()
            val repository = repository(directory, clock)
            val first = (repository.save(snapshot("one"), null) as DomainResult.Ok).value
            repository.save(snapshot("two"), null)
            val store = RecoverableBlobStore(directory, clock)
            val untouched = store.read("repository.chats.chat.two")!!.copyOf()
            val changed = ChatSessionSnapshot.of(first.summary, listOf(ChatMessage.of(
                first.messages.single().id, "assistant", "Char", CharacterId("char"), "Changed", emptyList(), 0,
                false, 2L, first.messages.single().extra,
            )), first.activePersonaId, first.boundWorldbookIds, first.integritySlug, first.chatMetadata)
            assertTrue(repository.save(changed, first.summary.revision) is DomainResult.Ok)
            assertArrayEquals(untouched, store.read("repository.chats.chat.two"))
            assertEquals(setOf("one", "two"), Json.parseToJsonElement(store.read("repository.chats")!!.decodeToString()).jsonArray.map { it.jsonPrimitive.content }.toSet())
        } finally { directory.deleteRecursively() }
    }

    @Test fun `each chat is stored as an independent SillyTavern JSONL document`() = runBlocking {
        val directory = Files.createTempDirectory("chat-independent-jsonl").toFile()
        try {
            val clock = TestClock()
            val repository = repository(directory, clock)
            assertTrue(repository.save(snapshot("one"), null) is DomainResult.Ok)
            assertTrue(repository.save(snapshot("two"), null) is DomainResult.Ok)
            val store = RecoverableBlobStore(directory, clock)
            listOf("one", "two").forEach { id ->
                val lines = store.read("repository.chats.chat.$id")!!.toString(Charsets.UTF_8).lines()
                assertTrue(lines.first().contains("chat_metadata"))
                assertTrue(lines.drop(1).all { !it.contains("chat_metadata") })
            }
            assertEquals(2, repository(directory, clock).sessions.value.size)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `round trips header and nested message fields losslessly`() = runBlocking {
        val directory = Files.createTempDirectory("chat-lossless").toFile()
        try {
            val clock = TestClock()
            val first = repository(directory, clock).save(snapshot(), null) as DomainResult.Ok
            val loaded = repository(directory, clock).get(first.value.summary.id) as DomainResult.Ok
            val header = loaded.value.chatMetadata.root as JsonObject
            assertEquals(JsonPrimitive(true), (header["chat_metadata"] as JsonObject)["custom_header"]!!.jsonObject["keep"])
            assertEquals(JsonPrimitive(true), (loaded.value.messages.single().extra.root as JsonObject)["custom_message"]!!.jsonObject["keep"])
        } finally { directory.deleteRecursively() }
    }
    @Test fun `native ST JSONL without internal metadata projects exact fields`() = runBlocking {
        val directory = Files.createTempDirectory("chat-native-jsonl").toFile()
        try {
            val clock = TestClock()
            val native = """{"user_name":"User","character_name":"Char","create_date":"2024-01-01","chat_metadata":{"custom":{"keep":true}}}
{"name":"Char","is_user":false,"mes":"Hello","swipes":["one","two"],"swipe_id":1,"is_system":true,"send_date":12345,"extra":{"nested":{"keep":true}}}""".toByteArray()
            val store = RecoverableBlobStore(directory, clock)
            store.commitBatch(listOf(
                BlobBatchOperation.put("repository.chats.chat.native", native),
                BlobBatchOperation.put("repository.chats", "[\"native\"]".toByteArray()),
            ))
            val loaded = repository(directory, clock).get(ChatId("native")) as DomainResult.Ok
            assertEquals(1, loaded.value.messages.single().activeSwipeIndex)
            assertTrue(loaded.value.messages.single().isSystem)
            assertEquals(12345L, loaded.value.messages.single().createdAtEpochMs)
            assertEquals(JsonPrimitive(true), (loaded.value.messages.single().extra.root as JsonObject)["extra"]!!.jsonObject["nested"]!!.jsonObject["keep"])
            assertEquals("User", (loaded.value.chatMetadata.root as JsonObject)["user_name"]!!.jsonPrimitive.content)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `projects SillyTavern flags with JavaScript truthiness`() = runBlocking {
        val cases = listOf(
            "false" to false,
            "\"false\"" to true,
            "\"\"" to false,
            "1" to true,
            "0" to false,
            "null" to false,
        )
        cases.forEachIndexed { index, (literal, expected) ->
            val directory = Files.createTempDirectory("chat-js-truthy-$index").toFile()
            try {
                val clock = TestClock()
                val native = """{"user_name":"User","character_name":"Char","chat_metadata":{"id":"truthy-$index"}}
{"name":"Char","is_user":$literal,"mes":"Hello","is_system":$literal}""".toByteArray()
                val store = RecoverableBlobStore(directory, clock)
                store.commitBatch(listOf(
                    BlobBatchOperation.put("repository.chats.chat.truthy-$index", native),
                    BlobBatchOperation.put("repository.chats", "[\"truthy-$index\"]".toByteArray()),
                ))
                val message = (repository(directory, clock).get(ChatId("truthy-$index")) as DomainResult.Ok).value.messages.single()
                assertEquals(if (expected) "user" else "assistant", message.role, literal)
                assertEquals(expected, message.isSystem, literal)
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test fun `corrupt chat B does not prevent creating C or alter healthy A`() = runBlocking {
        val directory = Files.createTempDirectory("chat-corrupt-isolation").toFile()
        try {
            val clock = TestClock()
            val first = repository(directory, clock)
            assertTrue(first.save(snapshot("a"), null) is DomainResult.Ok)
            assertTrue(first.save(snapshot("b"), null) is DomainResult.Ok)
            val store = RecoverableBlobStore(directory, clock)
            val healthyA = store.read("repository.chats.chat.a")!!
            val corruptB = store.read("repository.chats.chat.b")!!
            directory.listFiles { file -> file.extension == "blob" }!!.first { it.readBytes().contentEquals(corruptB) }.writeBytes("corrupt chat".toByteArray())
            val reopened = repository(directory, clock)
            assertTrue(reopened.get(ChatId("a")) is DomainResult.Ok)
            assertTrue(reopened.get(ChatId("b")) is DomainResult.Err)
            assertTrue(reopened.save(snapshot("c"), null) is DomainResult.Ok)
            assertArrayEquals(healthyA, RecoverableBlobStore(directory, clock).read("repository.chats.chat.a"))
            assertTrue(repository(directory, clock).get(ChatId("a")) is DomainResult.Ok)
            assertTrue(repository(directory, clock).get(ChatId("c")) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `JSONL accepts blank lines trailing newline and count mismatch`() = runBlocking {
        val directory = Files.createTempDirectory("chat-jsonl-tolerant").toFile()
        try {
            val clock = TestClock()
            val record = """{"chat_metadata":{"id":"loose","messageCount":99,"title":"Loose"}}""" + "\n\n" +
                """{"id":"duplicate","mes":"one"}""" + "\n" + """{"id":"duplicate","mes":"two"}""" + "\n\n"
            val store = RecoverableBlobStore(directory, clock)
            store.put("repository.chats", "[\"loose\"]".toByteArray())
            store.put("repository.chats.chat.loose", record.toByteArray())
            val loaded = repository(directory, clock).get(ChatId("loose")) as DomainResult.Ok
            assertEquals(2, loaded.value.messages.size)
            assertEquals(2, loaded.value.summary.messageCount)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `corrupt chat can be deleted`() = runBlocking {
        val directory = Files.createTempDirectory("chat-delete-corrupt").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(directory, clock)
            store.put("repository.chats", "[\"bad\"]".toByteArray())
            store.put("repository.chats.chat.bad", "not-json".toByteArray())
            val repo = repository(directory, clock)
            assertTrue(repo.delete(ChatId("bad")) is DomainResult.Ok)
            assertTrue(repo.get(ChatId("bad")) is DomainResult.Err)
            assertTrue(RecoverableBlobStore(directory, clock).read("repository.chats.chat.bad") == null)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `stale caller revision is accepted under repository mutex`() = runBlocking {
        val directory = Files.createTempDirectory("chat-revision-conflict").toFile()
        try {
            val clock = TestClock()
            val repo = repository(directory, clock)
            val saved = repo.save(snapshot("one"), null) as DomainResult.Ok
            val accepted = repo.save(snapshot("one", revision = saved.value.summary.revision), saved.value.summary.revision + 1)
            assertTrue(accepted is DomainResult.Ok)
            assertTrue(repo.get(ChatId("one")) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `round trips ChatMessage isHidden flag across reload`() = runBlocking {
        val directory = Files.createTempDirectory("chat-hidden-roundtrip").toFile()
        try {
            val clock = TestClock()
            val visible = ChatMessage.of(MessageId("vis"), "user", "You", null, "visible text", listOf("visible text"), 0, false, 1L, RawJsonDocument.empty(), isHidden = false)
            val hidden = ChatMessage.of(MessageId("hid"), "assistant", "Char", CharacterId("char"), "hidden text", listOf("hidden text"), 0, false, 2L, RawJsonDocument.empty(), isHidden = true)
            val chat = ChatSessionSnapshot.of(ChatSessionSummary(ChatId("hidden-chat"), CharacterId("char"), null, "Hidden Test", 2, 0L, 2L), listOf(visible, hidden), null, emptyList())
            assertTrue(repository(directory, clock).save(chat, null) is DomainResult.Ok)

            val reloaded = (repository(directory, clock).get(ChatId("hidden-chat")) as DomainResult.Ok).value
            assertFalse(reloaded.messages.first { it.id == MessageId("vis") }.isHidden)
            assertTrue(reloaded.messages.first { it.id == MessageId("hid") }.isHidden)
            assertEquals("visible text", reloaded.summary.lastMessagePreview)
        } finally { directory.deleteRecursively() }
    }
}
