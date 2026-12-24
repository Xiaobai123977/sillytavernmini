package com.stmini.core.engine.memory

import com.stmini.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MemoryGardenerTest {
    private object ClockStub : Clock { override fun nowEpochMs() = 50L }
    private class IdsStub : IdGenerator {
        private var next = 0
        override fun nextId(prefix: String) = "$prefix-${++next}"
        override fun nextToken(bytes: Int) = "token"
    }
    private val gardener = MemoryGardener(IdsStub(), ClockStub)
    private val profile = RecallProfile.of("chat:c", capacity = 2)
    private val checkpoint = MemoryCheckpoint(ChatId("c"), "summary", "m2", 50, 50, "digest")

    @Test fun `parses atom updates deletes profile and checkpoint cursor`() {
        val old = RecallAtom.of("a", "chat:c", RecallKind.FACT, "Old fact", version = 1, createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val parsed = gardener.parse("""{"core":"User likes tea","atoms":[{"id":"a","text":"Likes tea","triggers":["tea"],"alwaysOn":true},{"id":"new","kind":"preference","text":"Enjoys books"}]}""", "chat:c", profile, listOf(old), checkpoint) as DomainResult.Ok
        assertEquals("User likes tea", parsed.value.profile.core)
        assertEquals("m2", parsed.value.profile.distilledThrough)
        assertEquals(2, parsed.value.upsertAtoms.size)
        assertEquals(2L, parsed.value.upsertAtoms.first { it.id == "a" }.version)
        assertTrue(parsed.value.upsertAtoms.first { it.id == "a" }.alwaysOn)
    }

    @Test fun `locked atoms cannot be changed or deleted`() {
        val locked = RecallAtom.of("locked", "chat:c", RecallKind.FACT, "Do not change", locked = true, createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val result = gardener.parse("""{"atoms":[{"id":"locked","delete":true},{"id":"new","text":"Keep valid"}]}""", "chat:c", profile, listOf(locked), checkpoint) as DomainResult.Ok
        assertTrue(result.value.deleteAtomIds.isEmpty())
        assertEquals(1, result.value.upsertAtoms.size)
        assertEquals("Keep valid", result.value.upsertAtoms.single().text)
    }

    @Test fun `role atom capacity is enforced after updates`() {
        val result = gardener.parse("""{"atoms":[{"id":"new","text":"one"},{"id":"new","text":"two"},{"id":"new","text":"three"}]}""", "chat:c", profile, emptyList(), checkpoint) as DomainResult.Ok
        assertEquals(2, result.value.upsertAtoms.size)
        assertEquals(listOf("one", "two"), result.value.upsertAtoms.map { it.text })
    }

    @Test fun `prompt includes writable global atoms and omits locked global atoms`() {
        val global = RecallAtom.of("global", "global", RecallKind.FACT, "Global preference", createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val locked = RecallAtom.of("locked-global", "global", RecallKind.FACT, "Private invariant", locked = true, createdAtEpochMs = 1, updatedAtEpochMs = 1)
        val result = gardener.parse(
            """{"atoms":[]}""", "chat:c", profile, emptyList(), checkpoint,
            RecallProfile.of("global", core = "Shared core"), listOf(global, locked), true, "transcript",
        ) as DomainResult.Ok
        assertTrue(result.value.prompt.contains("Writable global cards"))
        assertTrue(result.value.prompt.contains("Global preference"))
        assertFalse(result.value.prompt.contains("Private invariant"))
    }
}
