package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.BlobFaultInjector
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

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

    @Test fun `repository restores old disk pointer when a committed write reports failure`() = runBlocking {
        val directory = Files.createTempDirectory("asset-local-rollback").toFile()
        val clock = TestClock()
        val failOnce = AtomicBoolean()
        val store = RecoverableBlobStore(directory, clock, BlobFaultInjector { point ->
            if (point == "beforeOldBlobCleanup" && failOnce.compareAndSet(false, true)) error("injected persistence failure")
        })
        val repository = JvmWorldbookRepository(store, clock, TestIds())
        val created = repository.create("World") as DomainResult.Ok
        val failed = repository.patch(created.value.summary.id, FieldPatch.of(0, listOf(
            FieldPatchOp.of(listOf("name"), PatchExpected.Present.of(JsonPrimitive("World")), PatchValue.Set.of(JsonPrimitive("Changed"))),
        )))
        assertTrue(failed is DomainResult.Err)
        val restored = repository.get(created.value.summary.id)
        println("failed=$failed restored=$restored")
        assertEquals("World", (restored as DomainResult.Ok).value.summary.name)
        val reloaded = JvmWorldbookRepository(RecoverableBlobStore(directory, clock), clock, TestIds())
        assertEquals("World", reloaded.get(created.value.summary.id).let { (it as DomainResult.Ok).value.summary.name })
        directory.deleteRecursively()
        Unit
    }
    @Test fun `cross repository batch crash is all or nothing after fresh reload`() = runBlocking {
        val directory = Files.createTempDirectory("asset-cross-batch-crash").toFile()
        val clock = TestClock()
        val injected = AtomicBoolean()
        val armed = AtomicBoolean()
        val store = RecoverableBlobStore(directory, clock, BlobFaultInjector { point ->
            if (armed.get() && point == "afterIndexReplace" && injected.compareAndSet(false, true)) error("simulated crash")
        })
        val runner = JvmAssetTransactionRunner()
        val ids = TestIds()
        val worldbooks = JvmWorldbookRepository(store, clock, ids, runner)
        val settings = JvmSettingsRepository(store, runner)
        val created = worldbooks.create("World") as DomainResult.Ok
        assertTrue(settings.setGlobalWorldbookEnabled(created.value.summary.id, true, 0) is DomainResult.Ok)
        armed.set(true)

        val result = runner.inTransaction {
            val deleted = worldbooks.delete(created.value.summary.id)
            val cleaned = settings.removeWorldbookReferences(created.value.summary.id)
            if (deleted is DomainResult.Err) deleted else if (cleaned is DomainResult.Err) cleaned else DomainResult.Ok(Unit)
        }
        assertTrue(result is DomainResult.Err)
        val reloadedWorldbooks = JvmWorldbookRepository(RecoverableBlobStore(directory, clock), clock, ids)
        val reloadedSettings = JvmSettingsRepository(RecoverableBlobStore(directory, clock), clock)
        assertEquals(1, reloadedWorldbooks.worldbooks.value.size)
        assertTrue(created.value.summary.id in reloadedSettings.activeWorldbookState.value.globalEnabledIds)
        directory.deleteRecursively()
        Unit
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
