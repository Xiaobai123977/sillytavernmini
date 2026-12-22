package com.stmini.core.storage.memory

import com.stmini.core.model.*
import com.stmini.core.storage.repository.JvmAssetTransactionRunner
import com.stmini.core.storage.repository.JvmChatRepository
import com.stmini.core.storage.store.BlobFaultInjector
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

private fun runBlocking(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block(this) } }

class JvmMemoryStorageTest {
    private class TestClock : Clock { override fun nowEpochMs() = 100L }
    private class TestIds : IdGenerator { override fun nextId(prefix: String) = "$prefix-1"; override fun nextToken(bytes: Int) = "token" }
    private val clock = TestClock()

    private fun atom(id: String, scope: String = "raw:scope", text: String = id, version: Long = 1) =
        RecallAtom.of(id, scope, RecallKind.FACT, text, version = version, createdAtEpochMs = 1, updatedAtEpochMs = 2)
    private fun profile(scope: String, version: Long, core: String = "core") = RecallProfile.of(scope, version = version, core = core)
    private fun okUnit(result: DomainResult<Unit>) = assertTrue(result is DomainResult.Ok, result.toString())

    @Test fun `independent memory write waits for failed asset transaction rollback and survives`() = runBlocking {
        val dir = Files.createTempDirectory("memory-independent-write-isolation").toFile()
        try {
            val runner = JvmAssetTransactionRunner()
            val memory = JvmMemoryStore(RecoverableBlobStore(dir, clock), runner, clock)
            val staged = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            val transaction = this.launch {
                memory.inTransaction {
                    assertTrue(memory.save(atom("rolled-back", "chat:tx"), null) is DomainResult.Ok)
                    staged.complete(Unit)
                    release.await()
                    DomainResult.Err(DomainError.Validation("injected_failure", "rollback"))
                }
            }
            staged.await()
            val independent = this.async { memory.save(atom("independent", "chat:outside"), null) }
            kotlinx.coroutines.yield()
            release.complete(Unit)
            transaction.join()
            assertTrue(independent.await() is DomainResult.Ok)
            assertTrue(memory.get("rolled-back") is DomainResult.Err)
            assertTrue(memory.get("independent") is DomainResult.Ok)
            val reloaded = JvmMemoryStore(RecoverableBlobStore(dir, clock), JvmAssetTransactionRunner(), clock)
            assertTrue(reloaded.get("independent") is DomainResult.Ok)
            assertTrue(reloaded.get("rolled-back") is DomainResult.Err)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `memory atoms profiles and checkpoints survive fresh store instances`() = runBlocking {
        val dir = Files.createTempDirectory("memory-reload").toFile()
        try {
            val runner = JvmAssetTransactionRunner()
            val memory = JvmMemoryStore(RecoverableBlobStore(dir, clock), runner, clock)
            assertTrue(memory.save(atom("a"), null) is DomainResult.Ok)
            assertTrue(memory.saveProfile(profile("raw:scope", 1), null) is DomainResult.Ok)
            val checkpoint = MemoryCheckpoint(ChatId("chat-a"), "summary", "m1", 3, 4)
            assertTrue(memory.commitCheckpoint(checkpoint, null) is DomainResult.Ok)
            val reloaded = JvmMemoryStore(RecoverableBlobStore(dir, clock), JvmAssetTransactionRunner(), clock)
            assertEquals("raw:scope", (reloaded.get("a") as DomainResult.Ok).value.scope)
            assertEquals("core", ((reloaded.getProfile(MemoryScopeKind.CHAT, "raw:scope") as DomainResult.Ok).value).core)
            assertEquals(checkpoint, (reloaded.getCheckpoint(ChatId("chat-a")) as DomainResult.Ok).value)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `profile version conflict leaves all distillation state unchanged`() = runBlocking {
        assertDistillationConflict(expectedProfile = 99, expectedGlobal = 1)
    }

    @Test fun `global profile version conflict leaves all distillation state unchanged`() = runBlocking {
        assertDistillationConflict(expectedProfile = 1, expectedGlobal = 99)
    }

    private suspend fun assertDistillationConflict(expectedProfile: Long, expectedGlobal: Long) {
        val dir = Files.createTempDirectory("memory-distill-conflict").toFile()
        try {
            val runner = JvmAssetTransactionRunner()
            val memory = JvmMemoryStore(RecoverableBlobStore(dir, clock), runner, clock)
            val oldAtom = atom("old", "chat:chat-a")
            val oldGlobal = atom("g-old", "global")
            assertTrue(memory.save(oldAtom, null) is DomainResult.Ok)
            assertTrue(memory.save(oldGlobal, null) is DomainResult.Ok)
            assertTrue(memory.saveProfile(profile("chat:chat-a", 1, "before"), null) is DomainResult.Ok)
            assertTrue(memory.saveProfile(profile("global", 1, "global-before"), null) is DomainResult.Ok)
            val cp = MemoryCheckpoint(ChatId("chat-a"), "before", "m1", 1, 2)
            assertTrue(memory.commitCheckpoint(cp, null) is DomainResult.Ok)
            val result = memory.commitDistillation(
                profile("chat:chat-a", 2, "after"), expectedProfile, listOf(oldAtom), listOf(atom("new", "chat:chat-a")), listOf("old"),
                cp.copy(summary = "after", createdAtEpochMs = 3), 2, profile("global", 2, "global-after"), expectedGlobal,
                listOf(atom("g-new", "global")), setOf("g-old"),
            )
            assertTrue(result is DomainResult.Err)
            val reloaded = JvmMemoryStore(RecoverableBlobStore(dir, clock), JvmAssetTransactionRunner(), clock)
            assertEquals(setOf("old"), (reloaded.listAtoms(MemoryScopeKind.CHAT, "chat-a") as DomainResult.Ok).value.map { it.id }.toSet())
            assertEquals(setOf("g-old"), (reloaded.listAtoms(MemoryScopeKind.GLOBAL, "global") as DomainResult.Ok).value.map { it.id }.toSet())
            assertEquals("before", ((reloaded.getProfile(MemoryScopeKind.CHAT, "chat-a") as DomainResult.Ok).value).core)
            assertEquals("global-before", ((reloaded.getProfile(MemoryScopeKind.GLOBAL, "global") as DomainResult.Ok).value).core)
            assertEquals(cp, (reloaded.getCheckpoint(ChatId("chat-a")) as DomainResult.Ok).value)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `distillation rejects unchanged versions for existing upserts`() = runBlocking {
        val dir = Files.createTempDirectory("memory-version-conflict").toFile()
        try {
            val memory = JvmMemoryStore(RecoverableBlobStore(dir, clock), JvmAssetTransactionRunner(), clock)
            val oldAtom = atom("old", "chat:chat-a")
            assertTrue(memory.save(oldAtom, null) is DomainResult.Ok)
            assertTrue(memory.saveProfile(profile("chat:chat-a", 1), null) is DomainResult.Ok)
            val checkpoint = MemoryCheckpoint(ChatId("chat-a"), "before", "m1", 1, 2)
            assertTrue(memory.commitCheckpoint(checkpoint, null) is DomainResult.Ok)
            val result = memory.commitDistillation(
                profile("chat:chat-a", 2), 1, listOf(oldAtom), listOf(oldAtom), emptyList(),
                checkpoint.copy(summary = "after", createdAtEpochMs = 3), 2, null, null, emptyList(), emptySet(),
            )
            assertTrue(result is DomainResult.Err)
            assertTrue((result as DomainResult.Err).error is DomainError.Conflict)
            assertEquals("old", (memory.get("old") as DomainResult.Ok).value.text)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `concurrent global deletion detects a stale expected snapshot`() = runBlocking {
        assertConcurrentGlobalConflict(delete = true)
    }

    @Test fun `concurrent global upsert detects a stale expected snapshot`() = runBlocking {
        assertConcurrentGlobalConflict(delete = false)
    }

    private suspend fun assertConcurrentGlobalConflict(delete: Boolean) {
        val dir = Files.createTempDirectory("memory-global-conflict").toFile()
        try {
            val memory = JvmMemoryStore(RecoverableBlobStore(dir, clock), JvmAssetTransactionRunner(), clock)
            val expectedGlobal = atom("global-1", "global", "before")
            assertTrue(memory.save(expectedGlobal, null) is DomainResult.Ok)
            assertTrue(memory.save(atom("global-1", "global", "concurrent", version = 2), 1) is DomainResult.Ok)
            assertTrue(memory.saveProfile(profile("chat:chat-a", 1), null) is DomainResult.Ok)
            val checkpoint = MemoryCheckpoint(ChatId("chat-a"), "before", "m1", 1, 2)
            val result = memory.commitDistillation(
                profile("chat:chat-a", 2), 1, listOf(expectedGlobal), emptyList(), emptyList(),
                checkpoint, null, null, null,
                if (delete) emptyList() else listOf(atom("global-1", "global", "model", version = 2)),
                if (delete) setOf("global-1") else emptySet(),
            )
            assertTrue(result is DomainResult.Err)
            assertTrue((result as DomainResult.Err).error is DomainError.Conflict)
            assertEquals("concurrent", (memory.get("global-1") as DomainResult.Ok).value.text)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `distillation crash recovery reload keeps all state unchanged`() = runBlocking {
        val dir = Files.createTempDirectory("memory-distill-crash").toFile()
        try {
            val armed = AtomicBoolean(false)
            val failed = AtomicBoolean(false)
            val store = RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
                if (armed.get() && point == "beforeIndexCommit" && failed.compareAndSet(false, true)) error("injected crash")
            })
            val memory = JvmMemoryStore(store, JvmAssetTransactionRunner(), clock)
            val oldAtom = atom("old", "chat:chat-a", "before")
            assertTrue(memory.save(oldAtom, null) is DomainResult.Ok)
            assertTrue(memory.saveProfile(profile("chat:chat-a", 1, "before"), null) is DomainResult.Ok)
            val checkpoint = MemoryCheckpoint(ChatId("chat-a"), "before", "m1", 1, 2)
            assertTrue(memory.commitCheckpoint(checkpoint, null) is DomainResult.Ok)
            armed.set(true)
            val result = memory.commitDistillation(
                profile("chat:chat-a", 2, "after"), 1, listOf(oldAtom), listOf(atom("new", "chat:chat-a")), listOf("old"),
                checkpoint.copy(summary = "after", createdAtEpochMs = 3), 2, null, null, emptyList(), emptySet(),
            )
            assertTrue(result is DomainResult.Err)
            val reloaded = JvmMemoryStore(RecoverableBlobStore(dir, clock), JvmAssetTransactionRunner(), clock)
            assertEquals(setOf("old"), (reloaded.listAtoms(MemoryScopeKind.CHAT, "chat-a") as DomainResult.Ok).value.map { it.id }.toSet())
            assertEquals("before", (reloaded.get("old") as DomainResult.Ok).value.text)
            assertEquals("before", (reloaded.getProfile(MemoryScopeKind.CHAT, "chat-a") as DomainResult.Ok).value.core)
            assertEquals(checkpoint, (reloaded.getCheckpoint(ChatId("chat-a")) as DomainResult.Ok).value)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `chat deletion and checkpoint clear rollback as one durable transaction`() = runBlocking {
        assertCoordinatorRollback(fork = false)
    }

    @Test fun `chat fork and source checkpoint invalidation rollback as one durable transaction`() = runBlocking {
        assertCoordinatorRollback(fork = true)
    }

    private suspend fun assertCoordinatorRollback(fork: Boolean) {
        val dir = Files.createTempDirectory("chat-memory-rollback").toFile()
        try {
            val armed = AtomicBoolean(false)
            val failed = AtomicBoolean(false)
            val store = RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
                if (armed.get() && point == "beforeIndexCommit" && failed.compareAndSet(false, true)) error("injected failure")
            })
            val runner = JvmAssetTransactionRunner()
            val chats = JvmChatRepository(store, clock, TestIds(), runner)
            val memory = JvmMemoryStore(store, runner, clock)
            val source = snapshot("source")
            assertTrue(chats.save(source, null) is DomainResult.Ok)
            val checkpoint = MemoryCheckpoint(ChatId("source"), "cursor", "m1", 1, 1)
            assertTrue(memory.commitCheckpoint(checkpoint, null) is DomainResult.Ok)
            armed.set(true)
            val coordinator = JvmChatMemoryAtomicCoordinator(chats, memory, runner)
            val result = if (fork) coordinator.forkChatAndInvalidateMemory(ChatId("source"), snapshot("target"))
                else coordinator.deleteChatAndClearMemory(ChatId("source"))
            assertTrue(result is DomainResult.Err)
            val reloadedChats = JvmChatRepository(RecoverableBlobStore(dir, clock), clock, TestIds())
            val reloadedMemory = JvmMemoryStore(RecoverableBlobStore(dir, clock), JvmAssetTransactionRunner(), clock)
            assertTrue(reloadedChats.get(ChatId("source")) is DomainResult.Ok)
            assertEquals(checkpoint, (reloadedMemory.getCheckpoint(ChatId("source")) as DomainResult.Ok).value)
            if (fork) assertTrue(reloadedChats.get(ChatId("target")) is DomainResult.Err)
            else assertTrue(reloadedChats.get(ChatId("source")) is DomainResult.Ok)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `vector search ranks cosine similarity and rejects identity and dimension mismatches`() = runBlocking {
        val dir = Files.createTempDirectory("vector-search").toFile()
        try {
            val index = JvmDerivedVectorIndex(File(dir, "derived-vectors.json"))
            val identity = EmbeddingModelIdentity("model-a", 1, 2)
            assertTrue(index.upsert(atom("close", "chat:x", "close snippet"), EmbeddingVector.of(floatArrayOf(1f, 0.1f)), identity) is DomainResult.Ok)
            assertTrue(index.upsert(atom("far", "chat:x"), EmbeddingVector.of(floatArrayOf(0f, 1f)), identity) is DomainResult.Ok)
            val badItem = index.upsert(atom("wrong", "chat:x"), EmbeddingVector.of(floatArrayOf(1f)), identity) as DomainResult.Ok
            assertEquals("Embedding dimensions do not match model identity", badItem.value.failedItems["wrong"])
            val ranked = (index.search(MemoryScopeKind.CHAT, "x", EmbeddingVector.of(floatArrayOf(1f, 0f)), identity, 2) as DomainResult.Ok).value
            assertEquals(listOf("close", "far"), ranked.map { it.entryId })
            assertEquals("close snippet", ranked.first().snippet)
            assertTrue(index.search(MemoryScopeKind.CHAT, "x", EmbeddingVector.of(floatArrayOf(1f, 0f)), EmbeddingModelIdentity("other", 1, 2), 2) is DomainResult.Err)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `vector rebuild continues after bad item and repairs corrupt derived data`() = runBlocking {
        val dir = Files.createTempDirectory("vector-rebuild").toFile()
        try {
            val file = File(dir, "derived-vectors.json")
            val identity = EmbeddingModelIdentity("model-a", 1, 2)
            val index = JvmDerivedVectorIndex(file)
            val atoms = listOf(atom("a", "chat:x"), atom("b", "chat:x"), atom("c", "chat:x"))
            val result = index.rebuild(atoms, identity) { item ->
                if (item.id == "b") error("embedding failed")
                EmbeddingVector.of(if (item.id == "a") floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f))
            } as DomainResult.Ok
            assertEquals(setOf("a", "c"), result.value.succeededIds.toSet())
            assertEquals("embedding failed", result.value.failedItems["b"])
            assertTrue(result.value.retryable)
            file.writeText("corrupt data")
            val recovered = JvmDerivedVectorIndex(file)
            val rebuilt = recovered.rebuild(atoms, identity) { EmbeddingVector.of(floatArrayOf(1f, 0f)) } as DomainResult.Ok
            assertEquals(3, rebuilt.value.succeededIds.size)
            assertEquals(3, (recovered.search(MemoryScopeKind.CHAT, "x", EmbeddingVector.of(floatArrayOf(1f, 0f)), identity, 5) as DomainResult.Ok).value.size)
        } finally { dir.deleteRecursively() }
    }

    private fun snapshot(id: String): ChatSessionSnapshot = ChatSessionSnapshot.of(
        ChatSessionSummary(ChatId(id), null, null, id, 0, 0, 1), emptyList(), null, emptyList(),
    )
}
