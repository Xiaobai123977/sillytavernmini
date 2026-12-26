package com.stmini.core.storage.repository

import com.stmini.core.model.AssetTag
import com.stmini.core.model.AssetTagState
import com.stmini.core.model.AssetTargetKind
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainResult
import com.stmini.core.model.OrphanMediaKind
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class Batch7TagAndDataMaidStoreTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1_700_000_000_000L }

    private fun newStore(dir: File): RecoverableBlobStore = RecoverableBlobStore(File(dir, "storage"), StubClock)

    @Test fun `tag state persists atomically and reloads from store`(@TempDir dir: File) = runBlocking {
        val blobStore = newStore(dir)
        val store = JvmTagAndDataMaidStore(blobStore)

        val created = store.createTag("玄幻", "#5B7A8C", isFolder = true)
        assertTrue(created is DomainResult.Ok)
        val tag = (created as DomainResult.Ok).value
        val leaf = (store.createTag("热血") as DomainResult.Ok).value

        assertTrue(store.assign(AssetTargetKind.CHARACTER, "char-1", listOf(tag.id, leaf.id)) is DomainResult.Ok)
        assertTrue(store.assign(AssetTargetKind.WORLDBOOK, "wb-1", listOf(leaf.id)) is DomainResult.Ok)

        // 状态以单键原子持久化在 blob 存储中。
        val persisted = blobStore.read("asset_tags_state")
        assertNotNull(persisted)
        assertTrue(persisted!!.decodeToString().contains("\"tags\""))

        // 全新 store 实例（模拟重启）应从同一 blob 存储恢复完整状态。
        val reloaded = JvmTagAndDataMaidStore(blobStore)
        reloaded.reloadFromStore()
        val state = reloaded.state.value
        assertEquals(2, state.tags.size)
        assertEquals(setOf(tag.id, leaf.id), state.assignments[AssetTagState.assignmentKey(AssetTargetKind.CHARACTER, "char-1")])
        assertEquals(setOf(leaf.id), state.assignments[AssetTagState.assignmentKey(AssetTargetKind.WORLDBOOK, "wb-1")])

        // 删除文件夹标签会同时移除指派。
        assertTrue(reloaded.deleteTag(tag.id) is DomainResult.Ok)
        assertEquals(setOf(leaf.id), reloaded.state.value.assignments[AssetTagState.assignmentKey(AssetTargetKind.CHARACTER, "char-1")])

        // 空名称被拒绝。
        assertTrue(store.createTag("   ") is DomainResult.Err)
        // 同名同类型标签冲突。
        assertTrue(store.createTag("热血") is DomainResult.Err)
    }

    @Test fun `orphan detection covers attachments avatars imagegen fonts and never flags referenced blobs or core keys`(@TempDir dir: File) = runBlocking {
        val blobStore = newStore(dir)
        val media = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        blobStore.put("media_att:live-att", media)
        blobStore.put("media_att:orphan-att", media)
        blobStore.put("character_avatar:char-1", media)
        blobStore.put("character_avatar:orphan-char", media)
        blobStore.put("custom_font:font-1", media)
        blobStore.put("custom_font:orphan-font", media)
        blobStore.put("persona_avatar:p1", media)
        blobStore.put("character_asset:char-1:cover.png", media)
        // 核心状态键：绝不能被扫描/清理触碰。
        blobStore.put("character-repository-v1", "{}".toByteArray())
        blobStore.put("repository.chats", "{}".toByteArray())
        blobStore.put("repository.worldbooks", "{}".toByteArray())
        blobStore.put("repository.presets", "{}".toByteArray())
        blobStore.put("repository.settings", "{}".toByteArray())
        blobStore.put("imagegen-floor-images:c1", "{}".toByteArray())
        blobStore.put("asset_tags_state", "{}".toByteArray())
        blobStore.put("memory-state", "{}".toByteArray())
        blobStore.put("runtime:whatever", "{}".toByteArray())

        val scanner = JvmDataMaidScanner(
            blobStore = blobStore,
            chatsProvider = { listOf(JvmDataMaidScanner.ChatMessageView(listOf("live-att"))) },
            charactersProvider = { listOf("char-1") },
            imagegenMediaIdsProvider = { emptyList() },
            extraReferencedKeysProvider = { listOf("custom_font:font-1") },
        )

        val report = scanner.scan()
        // persona_avatar 与 character_asset 属无引用索引的仓储附属媒体，绝不列为孤儿（安全豁免）。
        assertEquals(6, report.totalManagedMediaBlobs)
        assertEquals(3, report.referencedCount)
        assertEquals(listOf("character_avatar:orphan-char", "custom_font:orphan-font", "media_att:orphan-att"), report.orphans.map { it.blobKey })
        assertTrue(report.orphans.all { it.sizeBytes == media.size.toLong() })
        assertTrue(report.totalOrphanBytes == media.size.toLong() * 3)

        // 清理仅删除显式选择的孤儿，且绝不删除引用中的 blob、核心状态键与豁免媒体。
        val clean = scanner.clean(listOf(
            "media_att:orphan-att", "character_avatar:orphan-char", "custom_font:orphan-font",
            "character-repository-v1", "media_att:live-att", "persona_avatar:p1", "character_asset:char-1:cover.png",
        ))
        assertEquals(listOf("media_att:orphan-att", "character_avatar:orphan-char", "custom_font:orphan-font"), clean.deletedKeys)
        assertEquals(
            setOf("character-repository-v1", "media_att:live-att", "persona_avatar:p1", "character_asset:char-1:cover.png"),
            clean.failedKeys.toSet(),
        )
        assertEquals(media.size.toLong() * 3, clean.freedBytes)
        assertNull(blobStore.read("media_att:orphan-att"))
        assertNotNull(blobStore.read("character-repository-v1"))
        assertNotNull(blobStore.read("media_att:live-att"))
        assertNotNull(blobStore.read("asset_tags_state"))
        assertNotNull(blobStore.read("persona_avatar:p1"))
        assertNotNull(blobStore.read("character_asset:char-1:cover.png"))
    }

    @Test fun `clean frees exact bytes and handles missing keys`(@TempDir dir: File) = runBlocking {
        val blobStore = newStore(dir)
        val bytes = ByteArray(1234) { 7 }
        blobStore.put("media_att:gone", bytes)
        val scanner = JvmDataMaidScanner(blobStore, { emptyList() }, { emptyList() })

        val report = scanner.scan()
        assertEquals(1, report.totalManagedMediaBlobs)
        assertEquals(1, report.orphans.size)
        assertEquals(OrphanMediaKind.OTHER_MEDIA, report.orphans.first().kind)
        assertEquals(1234L, report.orphans.first().sizeBytes)

        val clean = scanner.clean(listOf("media_att:gone", "media_att:missing"))
        assertEquals(listOf("media_att:gone"), clean.deletedKeys)
        assertEquals(1234L, clean.freedBytes)
        assertEquals(listOf("media_att:missing"), clean.failedKeys)
    }
}
