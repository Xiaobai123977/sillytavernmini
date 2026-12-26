package com.stmini.core.model

/** 标签与批量整理适用的资产类型。 */
enum class AssetTargetKind(val wire: String, val labelZh: String) {
    CHARACTER("character", "角色"),
    GROUP("group", "群聊"),
    WORLDBOOK("worldbook", "世界书"),
}

/** 资产标签：isFolder 为 true 时同时作为文件夹（分类）使用。 */
class AssetTag private constructor(
    val id: String,
    val name: String,
    val colorHex: String,
    val isFolder: Boolean,
    val sortOrder: Int,
    val createdAtEpochMs: Long,
) {
    fun with(name: String, colorHex: String, isFolder: Boolean, sortOrder: Int): AssetTag =
        AssetTag.of(id, name, colorHex, isFolder, sortOrder, createdAtEpochMs)

    companion object {
        fun of(
            id: String,
            name: String,
            colorHex: String,
            isFolder: Boolean,
            sortOrder: Int,
            createdAtEpochMs: Long,
        ): AssetTag {
            require(id.isNotBlank()) { "Tag id must not be blank" }
            require(name.isNotBlank()) { "Tag name must not be blank" }
            return AssetTag(id, name, colorHex.ifBlank { DEFAULT_COLOR }, isFolder, sortOrder, createdAtEpochMs)
        }

        const val DEFAULT_COLOR = "#8C7A5B"
    }
}

/** 标签与文件夹的整体状态：assignments 键为 "${kind.wire}:${assetId}"，值为标签 id 集合。 */
class AssetTagState private constructor(
    val tags: List<AssetTag>,
    val assignments: Map<String, Set<String>>,
) {
    fun withTags(tags: List<AssetTag>): AssetTagState = AssetTagState.of(tags, assignments)
    fun withAssignments(assignments: Map<String, Set<String>>): AssetTagState = AssetTagState.of(tags, assignments)

    companion object {
        fun of(tags: List<AssetTag>, assignments: Map<String, Set<String>>): AssetTagState {
            val distinct = tags.distinctBy { it.id }
            return AssetTagState(freezeList(distinct), freezeMap(assignments.mapValues { (_, v) -> freezeSet(v) }))
        }

        fun empty(): AssetTagState = AssetTagState(emptyList(), emptyMap())
        fun assignmentKey(kind: AssetTargetKind, assetId: String): String = "${kind.wire}:$assetId"
    }
}

/** 多标签包含时的匹配模式。 */
enum class TagFilterMatchMode { ANY, ALL }

/** 列表排序方式。 */
enum class AssetSortOrder { RECENT, NAME_ASC, NAME_DESC }

/** 多条件模糊过滤查询。 */
data class AssetFilterQuery(
    val searchText: String = "",
    val includedTagIds: Set<String> = emptySet(),
    val excludedTagIds: Set<String> = emptySet(),
    val folderTagId: String? = null,
    val matchMode: TagFilterMatchMode = TagFilterMatchMode.ANY,
    val sortOrder: AssetSortOrder = AssetSortOrder.RECENT,
)

/** 批量编辑结果摘要。 */
data class BulkEditResult(
    val processedCount: Int,
    val failedIds: List<String>,
    val errors: List<String>,
)

/** 孤儿媒体类型。 */
enum class OrphanMediaKind(val labelZh: String) {
    CHAT_ATTACHMENT("聊天附件"),
    CHARACTER_AVATAR("角色头像"),
    IMAGEGEN_MEDIA("柏宝绘图片"),
    CUSTOM_FONT("自定义字体"),
    OTHER_MEDIA("其他媒体"),
}

/** 单个孤儿媒体条目。 */
data class OrphanMediaItem(
    val blobKey: String,
    val kind: OrphanMediaKind,
    val sizeBytes: Long,
)

/** 数据管家扫描报告。 */
data class DataMaidScanReport(
    val totalManagedMediaBlobs: Int,
    val referencedCount: Int,
    val orphans: List<OrphanMediaItem>,
    val totalOrphanBytes: Long,
)

/** 数据管家清理报告。 */
data class DataMaidCleanReport(
    val deletedKeys: List<String>,
    val freedBytes: Long,
    val failedKeys: List<String>,
)

/** 标签/文件夹存储端口。 */
interface TagStorePort {
    val state: kotlinx.coroutines.flow.StateFlow<AssetTagState>
    suspend fun createTag(name: String, colorHex: String = AssetTag.DEFAULT_COLOR, isFolder: Boolean = false): DomainResult<AssetTag>
    suspend fun updateTag(id: String, name: String, colorHex: String, isFolder: Boolean, sortOrder: Int): DomainResult<AssetTag>
    suspend fun deleteTag(id: String): DomainResult<Unit>
    suspend fun assign(kind: AssetTargetKind, assetId: String, tagIds: Collection<String>): DomainResult<Unit>
    suspend fun unassign(kind: AssetTargetKind, assetId: String, tagIds: Collection<String>): DomainResult<Unit>
    fun reloadFromStore()
}

/** 数据管家（孤儿媒体扫描与清理）端口。 */
interface DataMaidPort {
    suspend fun scan(): DataMaidScanReport
    suspend fun clean(keys: Collection<String>): DataMaidCleanReport
}
