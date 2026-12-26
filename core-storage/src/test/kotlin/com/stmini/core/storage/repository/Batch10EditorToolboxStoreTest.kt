package com.stmini.core.storage.repository

import com.stmini.core.model.Clock
import com.stmini.core.model.EditorGroupState
import com.stmini.core.model.EditorSnapshotEntry
import com.stmini.core.model.EditorSnapshotScope
import com.stmini.core.model.PenPresetInstruction
import com.stmini.core.storage.backup.ZipBackupService
import com.stmini.core.storage.store.RecoverableBlobStore
import com.stmini.core.model.BackupExportOptions
import com.stmini.core.model.BackupRestoreMode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class Batch10EditorToolboxStoreTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1_700_000_000_000L }

    private fun newBlobStore(dir: File): RecoverableBlobStore = RecoverableBlobStore(File(dir, "storage"), StubClock)

    private fun snapshot(id: String, scope: EditorSnapshotScope, target: String, createdAt: Long, payload: String = "{\"k\":\"v\"}") =
        EditorSnapshotEntry(id, scope, target, "label-$id", payload, itemCount = 3, createdAtEpochMs = createdAt)

    @Test fun `editor toolbox state persists atomically and reloads from store`(@TempDir dir: File) = runBlocking {
        val blobStore = newBlobStore(dir)
        val store = JvmEditorToolboxStore(blobStore)

        store.saveSnapshot(snapshot("s1", EditorSnapshotScope.PRESET, "preset-a", 1000L))
        store.saveGroupState(EditorGroupState(EditorSnapshotScope.REGEX, "regex-1", collapsedGroups = setOf("\u9ed8\u8ba4\u5206\u7ec4"), itemGroupOverrides = mapOf("item-1" to "\u4e3b\u6570\u636e")))
        store.savePenPreset(PenPresetInstruction("pen-custom", "\u53e3\u8bed\u5316", "\u6539\u5199\u5bf9\u8bdd\u66f4\u53e3\u8bed\u5316"))

        // 单键原子持久化。
        val persisted = blobStore.read("editor_toolbox_state")
        assertNotNull(persisted)
        assertTrue(persisted!!.decodeToString().contains("snapshots"))

        // 全新实例（模拟重启）应恢复完整状态。
        val reloaded = JvmEditorToolboxStore(blobStore)
        reloaded.reloadFromStore()
        assertEquals(1, reloaded.listSnapshots(EditorSnapshotScope.PRESET, "preset-a").size)
        val gs = reloaded.getGroupState(EditorSnapshotScope.REGEX, "regex-1")
        assertEquals(setOf("\u9ed8\u8ba4\u5206\u7ec4"), gs.collapsedGroups)
        assertEquals("\u4e3b\u6570\u636e", gs.groupOf("item-1"))
        assertEquals(1, reloaded.listPenPresets().size)
    }

    @Test fun `snapshot cap of 20 per target evicts oldest`(@TempDir dir: File) = runBlocking {
        val blobStore = newBlobStore(dir)
        val store = JvmEditorToolboxStore(blobStore)
        val cap = store.maxSnapshotsPerTarget
        assertEquals(20, cap)

        repeat(25) { i ->
            store.saveSnapshot(snapshot("s$i", EditorSnapshotScope.PRESET, "preset-a", createdAt = (1000L + i)))
        }
        val kept = store.listSnapshots(EditorSnapshotScope.PRESET, "preset-a")
        assertEquals(20, kept.size)
        // 最旧的 s0..s4 被淘汰；最新 s24 保留。
        assertTrue(kept.none { it.id == "s0" })
        assertTrue(kept.any { it.id == "s24" })

        // 其他 target 不受影响。
        store.saveSnapshot(snapshot("other", EditorSnapshotScope.REGEX, "regex-x", 5L))
        assertEquals(1, store.listSnapshots(EditorSnapshotScope.REGEX, "regex-x").size)
        assertEquals(20, store.listSnapshots(EditorSnapshotScope.PRESET, "preset-a").size)
    }

    @Test fun `delete snapshot and group collapse toggling work`(@TempDir dir: File) = runBlocking {
        val blobStore = newBlobStore(dir)
        val store = JvmEditorToolboxStore(blobStore)
        store.saveSnapshot(snapshot("s1", EditorSnapshotScope.REGEX, "regex-1", 1L))

        store.deleteSnapshot(EditorSnapshotScope.REGEX, "regex-1", "s1")
        assertTrue(store.listSnapshots(EditorSnapshotScope.REGEX, "regex-1").isEmpty())

        val base = store.getGroupState(EditorSnapshotScope.REGEX, "regex-1")
        assertFalse(base.collapsedGroups.contains("\u5206\u7ec4A"))
        store.saveGroupState(base.toggled("\u5206\u7ec4A"))
        assertTrue(store.getGroupState(EditorSnapshotScope.REGEX, "regex-1").collapsedGroups.contains("\u5206\u7ec4A"))
        store.saveGroupState(store.getGroupState(EditorSnapshotScope.REGEX, "regex-1").toggled("\u5206\u7ec4A"))
        assertFalse(store.getGroupState(EditorSnapshotScope.REGEX, "regex-1").collapsedGroups.contains("\u5206\u7ec4A"))
    }

    @Test fun `editor_toolbox_state survives ZipBackupService OVERWRITE and MERGE roundtrip`(@TempDir dir: File) = runBlocking {
        val sourceStore = newBlobStore(File(dir, "src"))
        val source = JvmEditorToolboxStore(sourceStore)
        source.saveSnapshot(snapshot("s1", EditorSnapshotScope.PRESET, "preset-a", 1L))
        source.saveGroupState(EditorGroupState(EditorSnapshotScope.PRESET, "preset-a", collapsedGroups = setOf("G1")))

        val bytes = ByteArrayOutputStream().also { out ->
            val report = ZipBackupService(sourceStore, File(dir, "stage-out"), clock = StubClock)
                .export(out, BackupExportOptions())
            assertTrue(report is com.stmini.core.model.DomainResult.Ok)
        }.toByteArray()

        // OVERWRITE 恢复到全新目标库。
        val targetStore = newBlobStore(File(dir, "dst"))
        val restoreResult = ZipBackupService(targetStore, File(dir, "stage-in"), clock = StubClock)
            .restore(ByteArrayInputStream(bytes), BackupRestoreMode.OVERWRITE)
        assertTrue(restoreResult is com.stmini.core.model.DomainResult.Ok)
        val restored = JvmEditorToolboxStore(targetStore)
        restored.reloadFromStore()
        assertEquals(1, restored.listSnapshots(EditorSnapshotScope.PRESET, "preset-a").size)
        assertEquals(setOf("G1"), restored.getGroupState(EditorSnapshotScope.PRESET, "preset-a").collapsedGroups)

        // MERGE 到已有键的库：键存在时跳过，但键内容仍完整。
        val mergeStore = newBlobStore(File(dir, "dst"))
        val mergeResult = ZipBackupService(mergeStore, File(dir, "stage-in2"), clock = StubClock)
            .restore(ByteArrayInputStream(bytes), BackupRestoreMode.MERGE)
        assertTrue(mergeResult is com.stmini.core.model.DomainResult.Ok)
        val merged = JvmEditorToolboxStore(mergeStore)
        merged.reloadFromStore()
        assertTrue(merged.listSnapshots(EditorSnapshotScope.PRESET, "preset-a").isNotEmpty())
    }

    @Test fun `pen presets CRUD persists custom instructions`(@TempDir dir: File) = runBlocking {
        val blobStore = newBlobStore(dir)
        val store = JvmEditorToolboxStore(blobStore)

        store.savePenPreset(PenPresetInstruction("p1", "\u53bb\u6cb9\u817b", "\u66f4\u514b\u5236"))
        store.savePenPreset(PenPresetInstruction("p2", "\u6269\u5199", "\u611f\u5b98\u7ec6\u8282"))
        store.savePenPreset(PenPresetInstruction("p1", "\u53bb\u6cb9\u817b v2", "\u66f4\u514b\u5236 v2")) // upsert

        val presets = store.listPenPresets()
        assertEquals(2, presets.size)
        val p1 = presets.first { it.id == "p1" }
        assertEquals("\u53bb\u6cb9\u817b v2", p1.label)

        store.deletePenPreset("p2")
        assertEquals(1, store.listPenPresets().size)
    }
}
