package com.stmini.core.storage.repository

import com.stmini.core.model.BackupExportOptions
import com.stmini.core.model.BackupRestoreMode
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainResult
import com.stmini.core.model.EnaPlannerConfig
import com.stmini.core.model.EnaPlannerStyle
import com.stmini.core.model.SecondaryTextApiBinding
import com.stmini.core.model.SecondaryTextApiPurpose
import com.stmini.core.model.StoryActStatus
import com.stmini.core.model.StoryOutlineAct
import com.stmini.core.model.StoryOutlineDocument
import com.stmini.core.model.XiaobaiCreativeState
import com.stmini.core.storage.backup.ZipBackupService
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class Batch11XiaobaiCreativeStoreTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1_700_000_000_000L }

    private fun newBlobStore(dir: File): RecoverableBlobStore = RecoverableBlobStore(File(dir, "storage"), StubClock)

    private fun act(n: Int, status: StoryActStatus = StoryActStatus.PLANNED) =
        StoryOutlineAct("act-$n", n, "第${n}幕", "梗概${n}", listOf("节拍A", "节拍B"), status)

    @Test
    fun `creative state persists atomically and reloads from store`(@TempDir dir: File) = runBlocking {
        val blobStore = newBlobStore(dir)
        val store = JvmXiaobaiCreativeStore(blobStore)

        val state = XiaobaiCreativeState(
            secondaryApiPresets = com.stmini.core.model.SecondaryTextApiPresets(
                defaultBinding = SecondaryTextApiBinding(temperature = 0.4, maxOutputTokens = 900),
                purposeOverrides = mapOf(SecondaryTextApiPurpose.STORY_OUTLINE to SecondaryTextApiBinding(connectionProfileId = "profile-1", temperature = 0.9)),
            ),
            outlinesByChat = mapOf("chat-1" to StoryOutlineDocument("chat-1", premise = "末日校园", acts = listOf(act(1), act(2, StoryActStatus.ACTIVE)), enabled = true, injectDepth = 3, updatedAtEpochMs = 5L)),
            enaConfig = EnaPlannerConfig(enabled = true, style = EnaPlannerStyle.MYSTERY_FORESHADOW, contextWindowFloors = 12),
        )
        store.save(state)

        // 单键原子持久化。
        val persisted = blobStore.read("xiaobaix_creative_state")
        assertNotNull(persisted)
        assertTrue(persisted!!.decodeToString().contains("outlinesByChat"))

        // 全新实例（模拟重启）应恢复完整状态。
        val reloaded = JvmXiaobaiCreativeStore(blobStore)
        reloaded.reloadFromStore()
        val loaded = reloaded.load()
        assertEquals(0.4, loaded.secondaryApiPresets.defaultBinding.temperature, 1e-9)
        assertEquals(900, loaded.secondaryApiPresets.defaultBinding.maxOutputTokens)
        assertEquals("profile-1", loaded.secondaryApiPresets.purposeOverrides.getValue(SecondaryTextApiPurpose.STORY_OUTLINE).connectionProfileId)
        val doc = loaded.outlinesByChat.getValue("chat-1")
        assertEquals("末日校园", doc.premise)
        assertEquals(2, doc.acts.size)
        assertEquals(StoryActStatus.ACTIVE, doc.acts[1].status)
        assertTrue(doc.enabled)
        assertEquals(3, doc.injectDepth)
        assertEquals(EnaPlannerStyle.MYSTERY_FORESHADOW, loaded.enaConfig.style)
        assertEquals(12, loaded.enaConfig.contextWindowFloors)
    }

    @Test
    fun `act cap of 50 per chat and chat record cap evict oldest`(@TempDir dir: File) = runBlocking {
        val blobStore = newBlobStore(dir)
        val store = JvmXiaobaiCreativeStore(blobStore)
        assertEquals(50, store.maxActsPerChat)

        val acts = (1..80).map { act(it) }
        store.save(
            XiaobaiCreativeState(
                outlinesByChat = mapOf(
                    "chat-a" to StoryOutlineDocument("chat-a", acts = acts, updatedAtEpochMs = 100L),
                    "chat-old" to StoryOutlineDocument("chat-old", acts = listOf(act(1)), updatedAtEpochMs = 1L),
                ),
            ),
        )
        val loaded = store.load()
        // 幕裁剪为最新 50 幕。
        assertEquals(50, loaded.outlinesByChat.getValue("chat-a").acts.size)
        assertEquals(80, loaded.outlinesByChat.getValue("chat-a").acts.last().actNumber)
        // 聊天文档按 updatedAt 淘汰：容量 120 足够，两份都保留。
        assertEquals(2, loaded.outlinesByChat.size)
    }

    @Test
    fun `corrupted json falls back to default state without throwing`(@TempDir dir: File) = runBlocking {
        val blobStore = newBlobStore(dir)
        blobStore.put("xiaobaix_creative_state", "this is { not valid json".toByteArray(Charsets.UTF_8))
        val store = JvmXiaobaiCreativeStore(blobStore)
        val loaded = store.load()
        assertEquals(XiaobaiCreativeState(), loaded)
    }

    @Test
    fun `xiaobaix_creative_state survives ZipBackupService OVERWRITE and MERGE roundtrip`(@TempDir dir: File) = runBlocking {
        val sourceStore = newBlobStore(File(dir, "src"))
        val source = JvmXiaobaiCreativeStore(sourceStore)
        source.save(
            XiaobaiCreativeState(
                outlinesByChat = mapOf("chat-1" to StoryOutlineDocument("chat-1", premise = "深海孤岛", acts = listOf(act(1)), enabled = true, updatedAtEpochMs = 9L)),
                enaConfig = EnaPlannerConfig(style = EnaPlannerStyle.EMOTIONAL_DEPTH),
            ),
        )

        val out = ByteArrayOutputStream()
        val exportReport = ZipBackupService(sourceStore, File(dir, "src/stage"), clock = StubClock)
            .export(out, BackupExportOptions(includeSecrets = false))
        assertTrue(exportReport is DomainResult.Ok, exportReport.toString())
        val zipBytes = out.toByteArray()

        // OVERWRITE：目标陈旧状态被替换，键按字节恢复。
        val dstStore = newBlobStore(File(dir, "dst"))
        dstStore.put("xiaobaix_creative_state", "stale".toByteArray(Charsets.UTF_8))
        assertTrue(
            ZipBackupService(dstStore, File(dir, "dst/stage"), clock = StubClock)
                .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.OVERWRITE) is DomainResult.Ok,
        )
        val restored = JvmXiaobaiCreativeStore(dstStore)
        restored.reloadFromStore()
        assertEquals("深海孤岛", restored.load().outlinesByChat.getValue("chat-1").premise)

        // MERGE：本地已有值保留。
        val mergeStore = newBlobStore(File(dir, "merge"))
        val localJson = "{\"schemaVersion\":1,\"outlinesByChat\":{\"chat-local\":{\"premise\":\"本地\",\"acts\":[],\"enabled\":false,\"injectDepth\":2,\"updatedAtEpochMs\":7}}}".toByteArray(Charsets.UTF_8)
        mergeStore.put("xiaobaix_creative_state", localJson)
        assertTrue(
            ZipBackupService(mergeStore, File(dir, "merge/stage"), clock = StubClock)
                .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.MERGE) is DomainResult.Ok,
        )
        val merged = JvmXiaobaiCreativeStore(mergeStore)
        merged.reloadFromStore()
        assertEquals("本地", merged.load().outlinesByChat.getValue("chat-local").premise)
    }
}
