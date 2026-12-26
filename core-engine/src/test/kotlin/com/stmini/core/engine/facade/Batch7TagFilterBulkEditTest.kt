package com.stmini.core.engine.facade

import com.stmini.core.model.AssetFilterQuery
import com.stmini.core.model.AssetSortOrder
import com.stmini.core.model.AssetTargetKind
import com.stmini.core.model.DataMaidCleanReport
import com.stmini.core.model.DataMaidScanReport
import com.stmini.core.model.DomainResult
import com.stmini.core.model.OrphanMediaItem
import com.stmini.core.model.TagFilterMatchMode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File

class Batch7TagFilterBulkEditTest {
    private class InMemoryTagStore : com.stmini.core.model.TagStorePort {
        private var current = com.stmini.core.model.AssetTagState.empty()
        private val flow = kotlinx.coroutines.flow.MutableStateFlow(current)
        override val state: kotlinx.coroutines.flow.StateFlow<com.stmini.core.model.AssetTagState> = flow

        override suspend fun createTag(name: String, colorHex: String, isFolder: Boolean): DomainResult<com.stmini.core.model.AssetTag> {
            val trimmed = name.trim()
            if (trimmed.isBlank()) return DomainResult.Err(com.stmini.core.model.DomainError.Validation("invalid", "空名称"))
            if (current.tags.any { it.name == trimmed && it.isFolder == isFolder }) return DomainResult.Err(com.stmini.core.model.DomainError.Validation("dup", "重复"))
            val tag = com.stmini.core.model.AssetTag.of("t${current.tags.size + 1}", trimmed, colorHex, isFolder, current.tags.size, 0L)
            current = current.withTags(current.tags + tag)
            flow.value = current
            return DomainResult.Ok(tag)
        }

        override suspend fun updateTag(id: String, name: String, colorHex: String, isFolder: Boolean, sortOrder: Int): DomainResult<com.stmini.core.model.AssetTag> {
            val existing = current.tags.firstOrNull { it.id == id } ?: return DomainResult.Err(com.stmini.core.model.DomainError.Validation("missing", "不存在"))
            val updated = existing.with(name.trim(), colorHex, isFolder, sortOrder)
            current = current.withTags(current.tags.map { if (it.id == id) updated else it })
            flow.value = current
            return DomainResult.Ok(updated)
        }

        override suspend fun deleteTag(id: String): DomainResult<Unit> {
            if (current.tags.none { it.id == id }) return DomainResult.Err(com.stmini.core.model.DomainError.Validation("missing", "不存在"))
            current = current.withTags(current.tags.filterNot { it.id == id })
                .withAssignments(current.assignments.mapValues { (_, v) -> v - id }.filterValues { it.isNotEmpty() })
            flow.value = current
            return DomainResult.Ok(Unit)
        }

        override suspend fun assign(kind: AssetTargetKind, assetId: String, tagIds: Collection<String>): DomainResult<Unit> {
            val valid = tagIds.filter { id -> current.tags.any { it.id == id } }
            if (valid.isEmpty()) return DomainResult.Err(com.stmini.core.model.DomainError.Validation("missing", "不存在"))
            val key = com.stmini.core.model.AssetTagState.assignmentKey(kind, assetId)
            current = current.withAssignments(current.assignments + (key to ((current.assignments[key] ?: emptySet()) + valid.toSet())))
            flow.value = current
            return DomainResult.Ok(Unit)
        }

        override suspend fun unassign(kind: AssetTargetKind, assetId: String, tagIds: Collection<String>): DomainResult<Unit> {
            val key = com.stmini.core.model.AssetTagState.assignmentKey(kind, assetId)
            val remaining = (current.assignments[key] ?: emptySet()) - tagIds.toSet()
            current = if (remaining.isEmpty()) current.withAssignments(current.assignments - key)
            else current.withAssignments(current.assignments + (key to remaining))
            flow.value = current
            return DomainResult.Ok(Unit)
        }

        override fun reloadFromStore() = Unit
    }

    private class RecordingDataMaid : com.stmini.core.model.DataMaidPort {
        var scanned = 0
        var cleanedKeys: List<String> = emptyList()
        override suspend fun scan(): DataMaidScanReport {
            scanned++
            return DataMaidScanReport(3, 2, listOf(OrphanMediaItem("media_att:orphan", com.stmini.core.model.OrphanMediaKind.CHAT_ATTACHMENT, 10L)), 10L)
        }
        override suspend fun clean(keys: Collection<String>): DataMaidCleanReport {
            cleanedKeys = keys.toList()
            return DataMaidCleanReport(keys.toList(), keys.size * 10L, emptyList())
        }
    }

    private fun asset(id: String, name: String, creator: String = "", updatedAt: Long = 0L, kind: AssetTargetKind = AssetTargetKind.CHARACTER) =
        TagFilterAsset(kind, id, name, creator, updatedAtEpochMs = updatedAt)

    @Test fun `tag crud folder mode and assignments`() = runBlocking {
        val store = InMemoryTagStore()
        val service = TagAndDataMaidService(store, RecordingDataMaid())

        val folder = (service.createTag("奇幻", isFolder = true) as DomainResult.Ok).value
        val tagA = (service.createTag("冒险") as DomainResult.Ok).value

        // 同名同类型拒绝。
        assertTrue(service.createTag("冒险") is DomainResult.Err)

        assertTrue(service.assignTag(AssetTargetKind.CHARACTER, "c1", folder.id) is DomainResult.Ok)
        assertTrue(service.assignTag(AssetTargetKind.CHARACTER, "c1", tagA.id) is DomainResult.Ok)
        assertTrue(service.assignTag(AssetTargetKind.GROUP, "g1", tagA.id) is DomainResult.Ok)
        assertTrue(service.assignTag(AssetTargetKind.WORLDBOOK, "w1", tagA.id) is DomainResult.Ok)

        assertEquals(setOf(folder.id, tagA.id), service.tagsFor(AssetTargetKind.CHARACTER, "c1"))
        assertEquals(setOf(tagA.id), service.tagsFor(AssetTargetKind.GROUP, "g1"))

        // 重命名与排序。
        val renamed = (service.updateTag(tagA.id, "冒险之旅", tagA.colorHex, false, 9) as DomainResult.Ok).value
        assertEquals("冒险之旅", renamed.name)
        assertEquals(9, renamed.sortOrder)

        // 删除标签移除所有指派。
        assertTrue(service.deleteTag(folder.id) is DomainResult.Ok)
        assertEquals(setOf(tagA.id), service.tagsFor(AssetTargetKind.CHARACTER, "c1"))
    }

    @Test fun `multi condition fuzzy filter any all exclude folder and sort`() = runBlocking {
        val store = InMemoryTagStore()
        val service = TagAndDataMaidService(store, RecordingDataMaid())
        val folder = (service.createTag("奇幻", isFolder = true) as DomainResult.Ok).value
        val tagA = (service.createTag("冒险") as DomainResult.Ok).value
        val tagB = (service.createTag("恋爱") as DomainResult.Ok).value

        val c1 = asset("c1", "星光旅人", creator = "月见", updatedAt = 30L)
        val c2 = asset("c2", "都市情缘", creator = "雪野", updatedAt = 20L)
        val c3 = asset("c3", "学园奇妙夜", updatedAt = 10L)
        service.assignTag(AssetTargetKind.CHARACTER, c1.id, folder.id)
        service.assignTag(AssetTargetKind.CHARACTER, c1.id, tagA.id)
        service.assignTag(AssetTargetKind.CHARACTER, c2.id, tagA.id)
        service.assignTag(AssetTargetKind.CHARACTER, c2.id, tagB.id)
        service.assignTag(AssetTargetKind.CHARACTER, c3.id, tagB.id)

        val all = listOf(c1, c2, c3)

        // 包含标签 ANY。
        val anyResult = service.filterAssets(all, AssetFilterQuery(includedTagIds = setOf(tagA.id, tagB.id), matchMode = TagFilterMatchMode.ANY))
        assertEquals(setOf("c1", "c2", "c3"), anyResult.map { it.id }.toSet())

        // 包含标签 ALL。
        val allResult = service.filterAssets(all, AssetFilterQuery(includedTagIds = setOf(tagA.id, tagB.id), matchMode = TagFilterMatchMode.ALL))
        assertEquals(listOf("c2"), allResult.map { it.id })

        // 排除标签。
        val excluded = service.filterAssets(all, AssetFilterQuery(excludedTagIds = setOf(tagB.id)))
        assertEquals(listOf("c1"), excluded.map { it.id })

        // 文件夹过滤。
        val folderOnly = service.filterAssets(all, AssetFilterQuery(folderTagId = folder.id))
        assertEquals(listOf("c1"), folderOnly.map { it.id })

        // 搜索：子串命中名称/作者/内置标签。
        assertEquals(listOf("c2"), service.filterAssets(all, AssetFilterQuery(searchText = "情缘")).map { it.id })
        assertEquals(listOf("c1"), service.filterAssets(all, AssetFilterQuery(searchText = "月见")).map { it.id })

        // 搜索：子序列模糊命中（学园奇妙夜 含 学奇）。
        assertEquals(listOf("c3"), service.filterAssets(all, AssetFilterQuery(searchText = "学奇")).map { it.id })

        // 组合条件：搜索 + 包含 + 排除 + 排序。
        val combined = service.filterAssets(all, AssetFilterQuery(
            searchText = "",
            includedTagIds = setOf(tagA.id),
            excludedTagIds = setOf(folder.id),
            sortOrder = AssetSortOrder.NAME_ASC,
        ))
        assertEquals(listOf("c2"), combined.map { it.id })

        // 排序：最近更新与名称倒序。
        assertEquals(listOf("c1", "c2", "c3"), service.filterAssets(all, AssetFilterQuery(sortOrder = AssetSortOrder.RECENT)).map { it.id })
        assertEquals(listOf("c2", "c1", "c3"), service.filterAssets(all, AssetFilterQuery(sortOrder = AssetSortOrder.NAME_DESC)).map { it.id })
    }

    @Test fun `bulk edit tag folder and delete across characters groups worldbooks`() = runBlocking {
        val store = InMemoryTagStore()
        val maid = RecordingDataMaid()
        val service = TagAndDataMaidService(store, maid)
        val folder = (service.createTag("合集", isFolder = true) as DomainResult.Ok).value
        val tag = (service.createTag("收藏") as DomainResult.Ok).value

        // 批量加标签。
        val addResult = service.bulkAddTag(AssetTargetKind.CHARACTER, listOf("c1", "c2", "c3"), tag.id)
        assertEquals(3, addResult.processedCount)
        assertTrue(addResult.failedIds.isEmpty())
        assertEquals(setOf(tag.id), service.tagsFor(AssetTargetKind.CHARACTER, "c2"))

        // 批量移除标签。
        val removeResult = service.bulkRemoveTag(AssetTargetKind.CHARACTER, listOf("c1", "c2"), tag.id)
        assertEquals(2, removeResult.processedCount)
        assertEquals(emptySet<String>(), service.tagsFor(AssetTargetKind.CHARACTER, "c1"))
        assertEquals(setOf(tag.id), service.tagsFor(AssetTargetKind.CHARACTER, "c3"))

        // 批量设置文件夹。
        val folderResult = service.bulkSetFolder(AssetTargetKind.CHARACTER, listOf("c1", "c2"), folder.id)
        assertEquals(2, folderResult.processedCount)
        assertEquals(setOf(folder.id), service.tagsFor(AssetTargetKind.CHARACTER, "c1"))

        // 批量移出文件夹。
        val outResult = service.bulkSetFolder(AssetTargetKind.CHARACTER, listOf("c1"), null)
        assertEquals(1, outResult.processedCount)
        assertEquals(emptySet<String>(), service.tagsFor(AssetTargetKind.CHARACTER, "c1"))

        // 批量删除角色：成功者清理指派，失败者计入 failedIds。
        val deleted = mutableListOf<String>()
        val deleteResult = service.bulkDeleteCharacters(listOf("c2", "c3", "ghost")) { id ->
            if (id == "ghost") DomainResult.Err(com.stmini.core.model.DomainError.Validation("missing", "角色不存在"))
            else { deleted += id; DomainResult.Ok(Unit) }
        }
        assertEquals(listOf("c2", "c3"), deleted)
        assertEquals(listOf("ghost"), deleteResult.failedIds)
        assertEquals(2, deleteResult.processedCount)
        assertEquals(emptySet<String>(), service.tagsFor(AssetTargetKind.CHARACTER, "c3"))

        // 群组与世界书批量删除。
        val groupResult = service.bulkDeleteGroups(listOf("g1")) { DomainResult.Ok(Unit) }
        assertEquals(1, groupResult.processedCount)
        val wbResult = service.bulkDeleteWorldbooks(listOf("w1", "w2")) { id ->
            if (id == "w2") DomainResult.Err(com.stmini.core.model.DomainError.Validation("locked", "被引用")) else DomainResult.Ok(Unit)
        }
        assertEquals(1, wbResult.processedCount)
        assertEquals(listOf("w2"), wbResult.failedIds)
        assertTrue(wbResult.errors.first().contains("被引用"))

        // 不存在的文件夹拒绝。
        val badFolder = service.bulkSetFolder(AssetTargetKind.CHARACTER, listOf("c1"), "no-such-folder")
        assertEquals(0, badFolder.processedCount)

        // 数据管家委托。
        val scan = service.scanOrphans()
        assertEquals(1, scan.orphans.size)
        assertEquals(1, maid.scanned)
        val clean = service.cleanOrphans(listOf("media_att:orphan"))
        assertEquals(listOf("media_att:orphan"), maid.cleanedKeys)
        assertEquals(10L, clean.freedBytes)
    }

    @Test fun `fuzzy filter uses subsequence for multi token search`() = runBlocking {
        val store = InMemoryTagStore()
        val service = TagAndDataMaidService(store, RecordingDataMaid())
        val a = asset("a", "月下魔女谭")
        val b = asset("b", "魔王与勇者")
        // 词元模式：两个词元都需为子序列。
        assertEquals(listOf("b"), service.filterAssets(listOf(a, b), AssetFilterQuery(searchText = "魔王 勇者")).map { it.id })
        assertTrue(service.filterAssets(listOf(a, b), AssetFilterQuery(searchText = "魔女 勇者")).isEmpty())
    }
}
