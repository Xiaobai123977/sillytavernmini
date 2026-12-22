package com.stmini.core.engine.memory

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

private class MemoryStoreStub : MemoryStore {
    val atoms = linkedMapOf<String, RecallAtom>()
    var profile = RecallProfile.of("chat:c")
    var globalProfile = RecallProfile.of("global")
    var lastExpectedAtoms: List<RecallAtom> = emptyList()
    var durableCommits = 0
    override suspend fun list(scopeKind: MemoryScopeKind, scopeId: String, page: PageRequest): DomainResult<PageResult<RecallAtom>> {
        val rows = listAtoms(scopeKind, scopeId).value
        return DomainResult.Ok(PageResult.of(rows.take(page.limit), null, rows.size))
    }
    override suspend fun get(atomId: String) = atoms[atomId]?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("memory", atomId, "missing"))
    override suspend fun save(atom: RecallAtom, expectedRevision: Long?) = DomainResult.Ok(atom.also { atoms[it.id] = it })
    override suspend fun delete(atomId: String, expectedRevision: Long?): DomainResult<Unit> { atoms.remove(atomId); return DomainResult.Ok(Unit) }
    override suspend fun listAtoms(scopeKind: MemoryScopeKind, scopeId: String) = DomainResult.Ok(atoms.values.filter { it.scopeKind == scopeKind && it.scopeId == scopeId })
    override suspend fun getProfile(scopeKind: MemoryScopeKind, scopeId: String) = DomainResult.Ok(if (scopeKind == MemoryScopeKind.CHAT) profile else globalProfile)
    override suspend fun saveProfile(profile: RecallProfile, expectedRevision: Long?) = DomainResult.Ok(profile.also {
        if (it.scope == "chat:c") this.profile = it else if (it.scope == "global") this.globalProfile = it
    })
    override suspend fun getCheckpoint(chatId: ChatId): DomainResult<MemoryCheckpoint?> = DomainResult.Ok(null)
    override suspend fun saveCheckpoint(checkpoint: MemoryCheckpoint, expectedRevision: Long?) = DomainResult.Ok(checkpoint)
    override suspend fun commitCheckpoint(checkpoint: MemoryCheckpoint, expectedRevision: Long?) = DomainResult.Ok(checkpoint)
    override suspend fun commitDistillation(profile: RecallProfile, expectedProfileVersion: Long?, expectedAtoms: List<RecallAtom>, upsertAtoms: List<RecallAtom>, deleteAtomIds: List<String>, checkpoint: MemoryCheckpoint, expectedCheckpointRevision: Long?, globalProfile: RecallProfile?, expectedGlobalVersion: Long?, globalUpsertAtoms: List<RecallAtom>, globalDeleteAtomIds: Set<String>): DomainResult<MemoryCheckpoint> {
        durableCommits++
        lastExpectedAtoms = expectedAtoms
        this.profile = profile
        globalProfile?.let { this.globalProfile = it }
        deleteAtomIds.forEach(atoms::remove)
        globalDeleteAtomIds.forEach(atoms::remove)
        (upsertAtoms + globalUpsertAtoms).forEach { atoms[it.id] = it }
        return DomainResult.Ok(checkpoint)
    }
    override suspend fun clearHistory(chatId: ChatId) = DomainResult.Ok(Unit)
    override suspend fun deleteScope(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<Unit> { atoms.values.removeAll { it.scopeKind == scopeKind && it.scopeId == scopeId }; return DomainResult.Ok(Unit) }
    override suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>) = block()
}

class RecallCoordinatorTest {
    private object ClockStub : Clock { override fun nowEpochMs() = 100L }
    private class IdsStub : IdGenerator { private var n = 0; override fun nextId(prefix: String) = "$prefix-${++n}"; override fun nextToken(bytes: Int) = "token" }
    private val identity = EmbeddingModelIdentity("test", 1, 2)

    private fun runBounded(block: suspend () -> Unit) = runBlocking { withTimeout(10_000) { block() } }

    @Test fun `embedding failure degrades to lexical recall`() = runBounded {
        val store = MemoryStoreStub()
        store.atoms["a"] = RecallAtom.of("a", "chat:c", RecallKind.FACT, "User likes tea", triggers = listOf("tea"), createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val broken = object : EmbeddingClient { override suspend fun embed(texts: List<String>, identity: EmbeddingModelIdentity): DomainResult<EmbeddingBatch> = error("embedding offline") }
        val coordinator = RecallCoordinator(store, broken, null, identity)
        val result = coordinator.recallForTurn("chat:c", "tea") as DomainResult.Ok
        assertEquals("a", result.value.single().entryId)
    }

    @Test fun `durable distillation commit survives vector index failure`() = runBounded {
        val store = MemoryStoreStub()
        val embedding = object : EmbeddingClient {
            override suspend fun embed(texts: List<String>, identity: EmbeddingModelIdentity) = DomainResult.Ok(EmbeddingBatch.of(identity, listOf(EmbeddingVector.of(floatArrayOf(1f, 0f)))))
        }
        val index = object : DerivedVectorIndex {
            override suspend fun upsert(atom: RecallAtom, vector: EmbeddingVector, identity: EmbeddingModelIdentity): DomainResult<VectorIndexBatchResult> = error("index offline")
            override suspend fun delete(atomId: String, identity: EmbeddingModelIdentity) = DomainResult.Ok(VectorIndexBatchResult.of(listOf(atomId), emptyMap(), false))
            override suspend fun search(scopeKind: MemoryScopeKind, scopeId: String, query: EmbeddingVector, identity: EmbeddingModelIdentity, limit: Int) = DomainResult.Ok(emptyList<MemoryRecallHit>())
            override suspend fun rebuild(atoms: List<RecallAtom>, identity: EmbeddingModelIdentity, embed: suspend (RecallAtom) -> EmbeddingVector) = DomainResult.Ok(VectorIndexBatchResult.of(emptyList(), mapOf("partial" to "failed"), true))
        }
        val coordinator = RecallCoordinator(store, embedding, index, identity, gardener = MemoryGardener(IdsStub(), ClockStub))
        val cp = MemoryCheckpoint(ChatId("c"), "summary", "m1", 1, 2)
        val result = coordinator.distillAndCommit("chat:c", """{"atoms":[{"id":"new","text":"Important fact"}]}""", "A transcript", cp, null)
        assertTrue(result is DomainResult.Ok)
        assertEquals(1, store.durableCommits)
        assertEquals(1, store.atoms.size)
    }

    @Test fun `global atom update commits through recall coordinator with a full snapshot`() = runBounded {
        val store = MemoryStoreStub()
        val existing = RecallAtom.of("global-1", "global", RecallKind.FACT, "Old global fact", version = 1, createdAtEpochMs = 1, updatedAtEpochMs = 1)
        store.atoms[existing.id] = existing
        val coordinator = RecallCoordinator(store, gardener = MemoryGardener(IdsStub(), ClockStub))
        val checkpoint = MemoryCheckpoint(ChatId("c"), "summary", "m1", 1, 2)
        val result = coordinator.distillAndCommit(
            "chat:c", """{"atoms":[{"id":"global-1","scope":"global","text":"Updated global fact"}]}""",
            "transcript", checkpoint, null, allowGlobal = true,
        )
        assertTrue(result is DomainResult.Ok)
        assertEquals("Updated global fact", store.atoms.getValue("global-1").text)
        assertEquals(2L, store.atoms.getValue("global-1").version)
        assertEquals(existing, store.lastExpectedAtoms.single { it.id == existing.id })
    }

    @Test fun `vector rebuild reports partial failures`() = runBounded {
        val store = MemoryStoreStub()
        val expected = VectorIndexBatchResult.of(listOf("ok"), mapOf("bad" to "embed failed"), true)
        val index = object : DerivedVectorIndex {
            override suspend fun upsert(atom: RecallAtom, vector: EmbeddingVector, identity: EmbeddingModelIdentity) = DomainResult.Ok(expected)
            override suspend fun delete(atomId: String, identity: EmbeddingModelIdentity) = DomainResult.Ok(expected)
            override suspend fun search(scopeKind: MemoryScopeKind, scopeId: String, query: EmbeddingVector, identity: EmbeddingModelIdentity, limit: Int) = DomainResult.Ok(emptyList<MemoryRecallHit>())
            override suspend fun rebuild(atoms: List<RecallAtom>, identity: EmbeddingModelIdentity, embed: suspend (RecallAtom) -> EmbeddingVector) = DomainResult.Ok(expected)
        }
        val embedding = object : EmbeddingClient { override suspend fun embed(texts: List<String>, identity: EmbeddingModelIdentity) = DomainResult.Ok(EmbeddingBatch.of(identity, listOf(EmbeddingVector.of(floatArrayOf(1f, 0f))))) }
        val result = RecallCoordinator(store, embedding, index, identity).rebuildVectorIndex("chat:c") as DomainResult.Ok
        assertEquals("embed failed", result.value.failedItems["bad"])
        assertTrue(result.value.retryable)
    }

    @Test fun `memory facade state flow updates after atom save`() = runBounded {
        val store = MemoryStoreStub()
        val facade = MemoryFacadeImpl(store, RecallCoordinator(store), ClockStub, IdsStub())
        val atom = RecallAtom.of("a", "global", RecallKind.FACT, "Global fact", createdAtEpochMs = 1, updatedAtEpochMs = 1)
        assertTrue(facade.saveRecallAtom(atom) is DomainResult.Ok)
        assertEquals(1, facade.summary.value.totalEntries)
    }
}
