package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class JvmGroupSettingsRepositoryTest {
    private class TestClock : Clock { override fun nowEpochMs() = 10L }
    private class TestIds : IdGenerator { private var next = 0; override fun nextId(prefix: String) = "$prefix-${++next}"; override fun nextToken(bytes: Int) = "token" }

    @Test fun `group members and bindings accept stale caller revisions under repository lock`() = runBlocking {
        val directory = Files.createTempDirectory("group-settings-revision").toFile()
        val clock = TestClock()
        val store = RecoverableBlobStore(directory, clock)
        val groups = JvmGroupRepository(store, clock, TestIds())
        val created = groups.create("Group", listOf(CharacterId("character")), GroupActivationStrategy.NATURAL) as DomainResult.Ok
        val groupConflict = groups.setMembers(created.value.summary.id, -1, emptyList(), emptySet())
        assertTrue(groupConflict is DomainResult.Ok)
        val groupUpdated = groups.setMembers(created.value.summary.id, created.value.summary.revision, emptyList(), emptySet())
        assertTrue(groupUpdated is DomainResult.Ok)

        val settings = JvmSettingsRepository(store)
        val bindingConflict = settings.setGlobalWorldbookEnabled(WorldbookId("world"), true, -1)
        assertTrue(bindingConflict is DomainResult.Ok)
        val binding = settings.setGlobalWorldbookEnabled(WorldbookId("world"), true, 0)
        assertTrue(binding is DomainResult.Ok)
        assertEquals(2L, settings.activeWorldbookState.value.revision)
        directory.deleteRecursively()
        Unit
    }
}
