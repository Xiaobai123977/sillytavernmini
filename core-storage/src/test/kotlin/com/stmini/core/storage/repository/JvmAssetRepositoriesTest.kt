package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

private fun runBlocking(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block() } }

class JvmAssetRepositoriesTest {
    private class TestClock : Clock { private var value = 5L; override fun nowEpochMs() = value++ }
    private class TestIds : IdGenerator { private var value = 0; override fun nextId(prefix: String) = "$prefix-${++value}"; override fun nextToken(bytes: Int) = "token" }

    @Test fun `cross repository failure rolls back flows and persisted state`() = runBlocking {
        val directory = Files.createTempDirectory("asset-cross-rollback").toFile()
        val clock = TestClock()
        val store = RecoverableBlobStore(directory, clock)
        val transactionRunner = JvmAssetTransactionRunner()
        val ids = TestIds()
        val worldbooks = JvmWorldbookRepository(store, clock, ids, transactionRunner)
        val presets = JvmPresetRepository(store, clock, ids, transactionRunner)
        val result = transactionRunner.inTransaction {
            worldbooks.create("World")
            presets.create("Preset", PresetKind.OPENAI)
            DomainResult.Err(DomainError.Validation("forced", "forced failure"))
        }
        assertTrue(result is DomainResult.Err)
        assertTrue(worldbooks.worldbooks.value.isEmpty())
        assertTrue(presets.presets.value.isEmpty())
        assertTrue(JvmWorldbookRepository(RecoverableBlobStore(directory, clock), clock, ids).worldbooks.value.isEmpty())
        assertTrue(JvmPresetRepository(RecoverableBlobStore(directory, clock), clock, ids).presets.value.isEmpty())
        directory.deleteRecursively()
        Unit
    }

    @Test fun `patch expected value conflicts after concurrent field change`() = runBlocking {
        val directory = Files.createTempDirectory("asset-patch").toFile()
        val clock = TestClock()
        val repository = JvmWorldbookRepository(RecoverableBlobStore(directory, clock), clock, TestIds())
        val created = repository.create("World") as DomainResult.Ok
        val changed = repository.patch(created.value.summary.id, FieldPatch.of(0, listOf(
            FieldPatchOp.of(listOf("name"), PatchExpected.Present.of(JsonPrimitive("World")), PatchValue.Set.of(JsonPrimitive("Changed"))),
        )))
        assertTrue(changed is DomainResult.Ok)
        val conflict = repository.patch(created.value.summary.id, FieldPatch.of(0, listOf(
            FieldPatchOp.of(listOf("name"), PatchExpected.Present.of(JsonPrimitive("World")), PatchValue.Set.of(JsonPrimitive("Stale"))),
        )))
        assertTrue(conflict is DomainResult.Err)
        assertEquals("conflict", (conflict as DomainResult.Err).error.code)
        directory.deleteRecursively()
        Unit
    }

    @Test fun `character and settings share one durable transaction`() = runBlocking {
        val directory = Files.createTempDirectory("asset-character-settings").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(directory, clock)
            val runner = JvmAssetTransactionRunner()
            val characters = JvmCharacterRepository(store, clock, TestIds(), transactionRunner = runner)
            val settings = JvmSettingsRepository(store, runner)
            val failed = runner.inTransaction {
                characters.create("Alice", emptyMap())
                settings.setActivePreset(PresetId("preset-1"))
                DomainResult.Err(DomainError.Validation("forced", "forced failure"))
            }
            assertTrue(failed is DomainResult.Err)
            assertTrue(characters.characters.value.isEmpty())
            assertNull(settings.activePresetId.value)
            assertTrue(JvmCharacterRepository(RecoverableBlobStore(directory, clock), clock, TestIds()).characters.value.isEmpty())
            assertNull(JvmSettingsRepository(RecoverableBlobStore(directory, clock), clock).activePresetId.value)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `unrelated coroutine write does not inherit transaction staging`() = runBlocking {
        val directory = Files.createTempDirectory("asset-coroutine-isolation").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(directory, clock)
            val runner = JvmAssetTransactionRunner()
            val ids = TestIds()
            val worldbooks = JvmWorldbookRepository(store, clock, ids, runner)
            val presets = JvmPresetRepository(store, clock, ids, runner)
            val transaction = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
                runner.inTransaction {
                    worldbooks.create("World")
                    kotlinx.coroutines.delay(20)
                    DomainResult.Ok(Unit)
                }
            }
            kotlinx.coroutines.delay(5)
            val outside = presets.create("Outside", PresetKind.OPENAI)
            assertTrue(outside is DomainResult.Ok)
            assertTrue(transaction.await() is DomainResult.Ok<*>)
            assertEquals(1, JvmPresetRepository(RecoverableBlobStore(directory, clock), clock, ids).presets.value.size)
            assertEquals(1, JvmWorldbookRepository(RecoverableBlobStore(directory, clock), clock, ids).worldbooks.value.size)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `cross repository batch commit publishes only after durable commit`() = runBlocking {
        val directory = Files.createTempDirectory("asset-cross-batch-success").toFile()
        val clock = TestClock()
        val store = RecoverableBlobStore(directory, clock)
        val runner = JvmAssetTransactionRunner()
        val ids = TestIds()
        val worldbooks = JvmWorldbookRepository(store, clock, ids, runner)
        val settings = JvmSettingsRepository(store, runner)
        val created = worldbooks.create("World") as DomainResult.Ok
        assertTrue(settings.setGlobalWorldbookEnabled(created.value.summary.id, true, 0) is DomainResult.Ok)
        val beforeFlow = worldbooks.worldbooks.value.size
        val result = runner.inTransaction {
            worldbooks.delete(created.value.summary.id)
            settings.removeWorldbookReferences(created.value.summary.id)
            DomainResult.Ok(Unit)
        }
        assertTrue(result is DomainResult.Ok)
        assertEquals(beforeFlow - 1, worldbooks.worldbooks.value.size)
        assertTrue(created.value.summary.id !in settings.activeWorldbookState.value.globalEnabledIds)
        val reloadedSettings = JvmSettingsRepository(RecoverableBlobStore(directory, clock), clock)
        assertTrue(created.value.summary.id !in reloadedSettings.activeWorldbookState.value.globalEnabledIds)
        directory.deleteRecursively()
        Unit
    }
}
