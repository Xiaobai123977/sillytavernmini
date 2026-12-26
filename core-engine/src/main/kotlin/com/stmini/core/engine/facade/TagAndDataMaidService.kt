package com.stmini.core.engine.facade

import com.stmini.core.model.AssetFilterQuery
import com.stmini.core.model.AssetSortOrder
import com.stmini.core.model.AssetTag
import com.stmini.core.model.AssetTagState
import com.stmini.core.model.AssetTargetKind
import com.stmini.core.model.BulkEditResult
import com.stmini.core.model.DataMaidCleanReport
import com.stmini.core.model.DataMaidPort
import com.stmini.core.model.DataMaidScanReport
import com.stmini.core.model.DomainResult
import com.stmini.core.model.TagFilterMatchMode
import com.stmini.core.model.TagStorePort

/** 可过滤资产摘要：名称/作者/内置标签参与模糊匹配。 */
data class TagFilterAsset(
    val kind: AssetTargetKind,
    val id: String,
    val name: String,
    val creator: String = "",
    val builtInTags: List<String> = emptyList(),
    val updatedAtEpochMs: Long = 0L,
)

/** 纯 JVM 标签/文件夹、多条件模糊过滤、批量编辑与数据管家协调服务。 */
class TagAndDataMaidService(
    private val tagStore: TagStorePort,
    private val dataMaid: DataMaidPort,
) {
    // ---------- 标签与文件夹 CRUD ----------

    suspend fun createTag(name: String, colorHex: String = AssetTag.DEFAULT_COLOR, isFolder: Boolean = false): DomainResult<AssetTag> =
        tagStore.createTag(name, colorHex, isFolder)

    suspend fun updateTag(id: String, name: String, colorHex: String, isFolder: Boolean, sortOrder: Int): DomainResult<AssetTag> =
        tagStore.updateTag(id, name, colorHex, isFolder, sortOrder)

    suspend fun deleteTag(id: String): DomainResult<Unit> = tagStore.deleteTag(id)

    suspend fun assignTag(kind: AssetTargetKind, assetId: String, tagId: String): DomainResult<Unit> =
        tagStore.assign(kind, assetId, listOf(tagId))

    suspend fun unassignTag(kind: AssetTargetKind, assetId: String, tagId: String): DomainResult<Unit> =
        tagStore.unassign(kind, assetId, listOf(tagId))

    /** 从角色卡元数据同步内置标签：为每个内置标签确保存在同名用户标签（不存在则创建），并指派给该角色。 */
    suspend fun syncBuiltInTagsFromCard(characterId: String, builtInTags: List<String>): DomainResult<Int> {
        var synced = 0
        for (raw in builtInTags) {
            val name = raw.trim()
            if (name.isBlank()) continue
            val existing = tagStore.state.value.tags.firstOrNull { it.name.equals(name, ignoreCase = true) && !it.isFolder }
            val tagId = when (val created = existing?.let { DomainResult.Ok(it) } ?: tagStore.createTag(name)) {
                is DomainResult.Err -> continue
                is DomainResult.Ok -> created.value.id
            }
            when (tagStore.assign(AssetTargetKind.CHARACTER, characterId, listOf(tagId))) {
                is DomainResult.Err -> Unit
                is DomainResult.Ok -> synced++
            }
        }
        return DomainResult.Ok(synced)
    }

    fun tagsFor(kind: AssetTargetKind, assetId: String): Set<String> =
        tagStore.state.value.assignments[AssetTagState.assignmentKey(kind, assetId)] ?: emptySet()

    // ---------- 多条件模糊过滤 ----------

    fun filterAssets(assets: List<TagFilterAsset>, query: AssetFilterQuery, state: AssetTagState = tagStore.state.value): List<TagFilterAsset> {
        var result = assets.asSequence().filter { asset -> matches(asset, query, state) }
        result = when (query.sortOrder) {
            AssetSortOrder.RECENT -> result.sortedWith(compareByDescending<TagFilterAsset> { it.updatedAtEpochMs }.thenBy { it.name })
            AssetSortOrder.NAME_ASC -> result.sortedWith(compareBy<TagFilterAsset> { it.name }.thenBy { it.id })
            AssetSortOrder.NAME_DESC -> result.sortedWith(compareByDescending<TagFilterAsset> { it.name }.thenBy { it.id })
        }
        return result.toList()
    }

    private fun matches(asset: TagFilterAsset, query: AssetFilterQuery, state: AssetTagState): Boolean {
        val search = query.searchText.trim()
        if (search.isNotEmpty() && !fuzzyMatches(search, asset.name, asset.creator, asset.builtInTags)) return false

        val assigned = state.assignments[AssetTagState.assignmentKey(asset.kind, asset.id)] ?: emptySet()

        query.includedTagIds.takeIf { it.isNotEmpty() }?.let { included ->
            val hit = when (query.matchMode) {
                TagFilterMatchMode.ANY -> included.any { it in assigned }
                TagFilterMatchMode.ALL -> included.all { it in assigned }
            }
            if (!hit) return false
        }

        if (query.excludedTagIds.any { it in assigned }) return false

        query.folderTagId?.let { folder ->
            if (folder !in assigned) return false
        }
        return true
    }

    /** 大小写不敏感子串 + 词元子序列模糊匹配（任一命中即通过）。 */
    private fun fuzzyMatches(search: String, name: String, creator: String, tags: List<String>): Boolean {
        val needle = search.lowercase()
        if (name.lowercase().contains(needle)) return true
        if (creator.lowercase().contains(needle)) return true
        if (tags.any { it.lowercase().contains(needle) }) return true
        // 词元子序列：按空白拆分搜索词，每个词元需为名称的子序列。
        val tokens = needle.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size > 1) return tokens.all { token -> isSubsequence(token, name.lowercase()) }
        return isSubsequence(needle, name.lowercase())
    }

    private fun isSubsequence(needle: String, haystack: String): Boolean {
        if (needle.isEmpty()) return true
        var index = 0
        for (ch in haystack) {
            if (ch == needle[index]) {
                index++
                if (index == needle.length) return true
            }
        }
        return false
    }

    // ---------- 批量编辑 ----------

    suspend fun bulkAddTag(kind: AssetTargetKind, assetIds: Collection<String>, tagId: String): BulkEditResult {
        val errors = mutableListOf<String>()
        var processed = 0
        val failed = mutableListOf<String>()
        for (id in assetIds) {
            when (tagStore.assign(kind, id, listOf(tagId))) {
                is DomainResult.Err -> { failed += id; errors += "指派标签失败：$id" }
                is DomainResult.Ok -> processed++
            }
        }
        return BulkEditResult(processed, failed, errors)
    }

    suspend fun bulkRemoveTag(kind: AssetTargetKind, assetIds: Collection<String>, tagId: String): BulkEditResult {
        var processed = 0
        val failed = mutableListOf<String>()
        val errors = mutableListOf<String>()
        for (id in assetIds) {
            when (tagStore.unassign(kind, id, listOf(tagId))) {
                is DomainResult.Err -> { failed += id; errors += "移除标签失败：$id" }
                is DomainResult.Ok -> processed++
            }
        }
        return BulkEditResult(processed, failed, errors)
    }

    suspend fun bulkSetFolder(kind: AssetTargetKind, assetIds: Collection<String>, folderTagId: String?): BulkEditResult {
        val current = tagStore.state.value
        val folder = current.tags.firstOrNull { it.id == folderTagId && it.isFolder }
        if (folderTagId != null && folder == null) {
            return BulkEditResult(0, assetIds.toList(), listOf("目标文件夹不存在"))
        }
        var processed = 0
        val failed = mutableListOf<String>()
        val errors = mutableListOf<String>()
        for (id in assetIds) {
            val assigned = current.assignments[AssetTagState.assignmentKey(kind, id)] ?: emptySet()
            val currentFolders = current.tags.filter { it.isFolder && it.id in assigned }.map { it.id }
            // 先移除旧文件夹，再指派新文件夹（folderTagId 为 null 表示仅移出文件夹）。
            if (currentFolders.isNotEmpty()) {
                when (tagStore.unassign(kind, id, currentFolders)) {
                    is DomainResult.Err -> { failed += id; errors += "移出文件夹失败：$id"; continue }
                    is DomainResult.Ok -> Unit
                }
            }
            if (folder != null) {
                when (tagStore.assign(kind, id, listOf(folder.id))) {
                    is DomainResult.Err -> { failed += id; errors += "移入文件夹失败：$id"; continue }
                    is DomainResult.Ok -> Unit
                }
            }
            processed++
        }
        return BulkEditResult(processed, failed, errors)
    }

    suspend fun bulkDeleteCharacters(
        assetIds: Collection<String>,
        deleteCharacter: suspend (String) -> DomainResult<Unit>,
    ): BulkEditResult = runBulkDelete(AssetTargetKind.CHARACTER, assetIds) { deleteCharacter(it) }

    suspend fun bulkDeleteGroups(
        assetIds: Collection<String>,
        deleteGroup: suspend (String) -> DomainResult<Unit>,
    ): BulkEditResult = runBulkDelete(AssetTargetKind.GROUP, assetIds) { deleteGroup(it) }

    suspend fun bulkDeleteWorldbooks(
        assetIds: Collection<String>,
        deleteWorldbook: suspend (String) -> DomainResult<Unit>,
    ): BulkEditResult = runBulkDelete(AssetTargetKind.WORLDBOOK, assetIds) { deleteWorldbook(it) }

    private suspend fun runBulkDelete(kind: AssetTargetKind, assetIds: Collection<String>, delete: suspend (String) -> DomainResult<Unit>): BulkEditResult {
        var processed = 0
        val failed = mutableListOf<String>()
        val errors = mutableListOf<String>()
        for (id in assetIds) {
            when (val result = delete(id)) {
                is DomainResult.Err -> { failed += id; errors += result.error.message }
                is DomainResult.Ok -> {
                    processed++
                    // 删除成功后清理该资产的标签指派记录。
                    val key = AssetTagState.assignmentKey(kind, id)
                    if (tagStore.state.value.assignments.containsKey(key)) {
                        tagStore.unassign(kind, id, tagStore.state.value.assignments[key] ?: emptySet())
                    }
                }
            }
        }
        return BulkEditResult(processed, failed, errors)
    }

    // ---------- 数据管家 ----------

    suspend fun scanOrphans(): DataMaidScanReport = dataMaid.scan()

    suspend fun cleanOrphans(keys: Collection<String>): DataMaidCleanReport = dataMaid.clean(keys)
}
