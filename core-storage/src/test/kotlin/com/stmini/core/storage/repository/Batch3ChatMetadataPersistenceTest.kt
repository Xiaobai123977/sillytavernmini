package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class Batch3ChatMetadataPersistenceTest {
    private class TestClock(var now: Long = 100L) : Clock { override fun nowEpochMs() = now }
    private class TestIds : IdGenerator {
        private var next = 0
        override fun nextId(prefix: String) = "$prefix-${++next}"
        override fun nextToken(bytes: Int) = "token"
    }

    private fun pipelineMetadata(): JsonObject = buildJsonObject {
        put("chat_metadata", buildJsonObject {
            put("stmini_world_info_timed_state", buildJsonObject {
                put("version", JsonPrimitive(1))
                put("lastTurn", JsonPrimitive(3))
                put("stickyUntil", buildJsonObject { put("0", JsonPrimitive(5)) })
                put("cooldownUntil", buildJsonObject { put("1", JsonPrimitive(8)) })
                put("delayUntil", buildJsonObject {})
                put("activatedAt", buildJsonObject { put("0", JsonPrimitive(3)) })
                put("stickyRecords", buildJsonObject {
                    put("0", buildJsonObject { put("start", JsonPrimitive(3)); put("end", JsonPrimitive(5)); put("protected", JsonPrimitive(false)) })
                })
                put("cooldownRecords", buildJsonObject {})
            })
            put("stmini_authors_note", buildJsonObject {
                put("prompt", JsonPrimitive("CHAT_NOTE"))
                put("position", JsonPrimitive(1))
                put("depth", JsonPrimitive(2))
                put("role", JsonPrimitive("user"))
                put("interval", JsonPrimitive(2))
                put("enabled", JsonPrimitive(true))
            })
            put("stmini_ejs_variables", buildJsonObject {
                put("global", buildJsonObject { put("g", JsonPrimitive(1)) })
                put("local", buildJsonObject { put("visits", JsonPrimitive(4)); put("nested", buildJsonObject { put("ok", JsonPrimitive(true)) }) })
            })
        })
    }

    private fun snapshot(id: String, metadata: RawJsonDocument, message: ChatMessage? = null): ChatSessionSnapshot {
        val messages = listOfNotNull(message)
        val summary = ChatSessionSummary(ChatId(id), CharacterId("char-1"), null, "Pipeline chat", messages.size, 0L, 100L)
        return ChatSessionSnapshot.of(summary, messages, null, listOf(WorldbookId("wb-1")), null, metadata)
    }

    private fun message(id: String, text: String) = ChatMessage.of(
        MessageId(id), "user", "You", null, text, listOf(text), 0, false, 100L, RawJsonDocument.empty(),
    )

    @Test fun `pipeline metadata survives save reload and later message writes atomically`() = runBlocking {
        val dir = Files.createTempDirectory("batch3-chat-metadata").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(dir, clock)
            val repo = JvmChatRepository(store, clock, TestIds())
            val saved = repo.save(snapshot("chat-1", RawJsonDocument.fromJsonObject(pipelineMetadata()), message("m1", "first")), null)
            assertTrue(saved is DomainResult.Ok)
            val firstHeader = (saved as DomainResult.Ok).value.chatMetadata.root as JsonObject
            val firstMeta = firstHeader["chat_metadata"] as JsonObject
            assertEquals(JsonPrimitive("CHAT_NOTE"), firstMeta["stmini_authors_note"]!!.jsonObject["prompt"])
            assertEquals(JsonPrimitive(5), firstMeta["stmini_world_info_timed_state"]!!.jsonObject["stickyUntil"]!!.jsonObject["0"])

            val reopened = JvmChatRepository(RecoverableBlobStore(dir, clock), clock, TestIds())
            val loaded = (reopened.get(ChatId("chat-1")) as DomainResult.Ok).value
            val loadedMeta = ((loaded.chatMetadata.root as JsonObject)["chat_metadata"] as JsonObject)
            assertEquals(firstMeta["stmini_world_info_timed_state"], loadedMeta["stmini_world_info_timed_state"])
            assertEquals(firstMeta["stmini_authors_note"], loadedMeta["stmini_authors_note"])
            assertEquals(firstMeta["stmini_ejs_variables"], loadedMeta["stmini_ejs_variables"])
            assertEquals(JsonPrimitive(4), loadedMeta["stmini_ejs_variables"]!!.jsonObject["local"]!!.jsonObject["visits"])

            val second = reopened.save(
                ChatSessionSnapshot.of(
                    loaded.summary.copy(messageCount = 2, revision = loaded.summary.revision, updatedAtEpochMs = 100L),
                    loaded.messages + message("m2", "second"),
                    loaded.activePersonaId, loaded.boundWorldbookIds, loaded.integritySlug, loaded.chatMetadata,
                ),
                loaded.summary.revision,
            )
            assertTrue(second is DomainResult.Ok)
            val reloadedAgain = (JvmChatRepository(RecoverableBlobStore(dir, clock), clock, TestIds()).get(ChatId("chat-1")) as DomainResult.Ok).value
            val reloadedMeta = ((reloadedAgain.chatMetadata.root as JsonObject)["chat_metadata"] as JsonObject)
            assertEquals(loadedMeta["stmini_world_info_timed_state"], reloadedMeta["stmini_world_info_timed_state"])
            assertEquals(loadedMeta["stmini_authors_note"], reloadedMeta["stmini_authors_note"])
            assertEquals(loadedMeta["stmini_ejs_variables"], reloadedMeta["stmini_ejs_variables"])
            assertEquals(listOf("m1", "m2"), reloadedAgain.messages.map { it.id.value })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `native SillyTavern header keeps pipeline metadata keys across saves`() = runBlocking {
        val dir = Files.createTempDirectory("batch3-native-chat-metadata").toFile()
        try {
            val clock = TestClock()
            val nativeMetadata = buildJsonObject {
                put("user_name", JsonPrimitive("You"))
                put("character_name", JsonPrimitive("Ada"))
                put("create_date", JsonPrimitive("2026-01-01"))
                put("chat_metadata", buildJsonObject {
                    put("custom", JsonPrimitive("keep"))
                    put("stmini_world_info_timed_state", buildJsonObject { put("lastTurn", JsonPrimitive(7)) })
                    put("stmini_authors_note", buildJsonObject { put("prompt", JsonPrimitive("NATIVE_NOTE")) })
                })
            }
            val repo = JvmChatRepository(RecoverableBlobStore(dir, clock), clock, TestIds())
            val saved = (repo.save(
                ChatSessionSnapshot.of(
                    ChatSessionSummary(ChatId("native-1"), null, null, "Native", 1, 0L, 100L),
                    listOf(ChatMessage.of(MessageId("m1"), "assistant", "Ada", null, "Hi", listOf("Hi"), 0, false, 100L, RawJsonDocument.empty())),
                    null, emptyList(), null, RawJsonDocument.fromJsonObject(nativeMetadata),
                ), null,
            ) as DomainResult.Ok).value
            val loaded = (JvmChatRepository(RecoverableBlobStore(dir, clock), clock, TestIds()).get(ChatId("native-1")) as DomainResult.Ok).value
            val root = loaded.chatMetadata.root as JsonObject
            assertEquals(JsonPrimitive("You"), root["user_name"])
            val meta = root["chat_metadata"] as JsonObject
            assertEquals(JsonPrimitive("keep"), meta["custom"])
            assertEquals(JsonPrimitive(7), meta["stmini_world_info_timed_state"]!!.jsonObject["lastTurn"])
            assertEquals(JsonPrimitive("NATIVE_NOTE"), meta["stmini_authors_note"]!!.jsonObject["prompt"])
            // Saving again with a new message must keep the native header + pipeline keys intact.
            val updated = ChatSessionSnapshot.of(
                saved.summary.copy(messageCount = 2), saved.messages + ChatMessage.of(MessageId("m2"), "assistant", "Ada", null, "Again", listOf("Again"), 0, false, 100L, RawJsonDocument.empty()),
                saved.activePersonaId, saved.boundWorldbookIds, saved.integritySlug, loaded.chatMetadata,
            )
            assertTrue(repo.save(updated, loaded.summary.revision) is DomainResult.Ok)
            val again = (JvmChatRepository(RecoverableBlobStore(dir, clock), clock, TestIds()).get(ChatId("native-1")) as DomainResult.Ok).value
            val againRoot = again.chatMetadata.root as JsonObject
            assertEquals(JsonPrimitive("You"), againRoot["user_name"])
            val againMeta = againRoot["chat_metadata"] as JsonObject
            assertEquals(JsonPrimitive("NATIVE_NOTE"), againMeta["stmini_authors_note"]!!.jsonObject["prompt"])
            assertEquals(JsonPrimitive(7), againMeta["stmini_world_info_timed_state"]!!.jsonObject["lastTurn"])
        } finally {
            dir.deleteRecursively()
        }
    }
}

