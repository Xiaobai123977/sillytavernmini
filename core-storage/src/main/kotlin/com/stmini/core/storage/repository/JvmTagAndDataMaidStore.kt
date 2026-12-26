package com.stmini.core.storage.repository

import com.stmini.core.model.AssetTag
import com.stmini.core.model.AssetTagState
import com.stmini.core.model.AssetTargetKind
import com.stmini.core.model.DataMaidCleanReport
import com.stmini.core.model.DataMaidPort
import com.stmini.core.model.DataMaidScanReport
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.OrphanMediaItem
import com.stmini.core.model.OrphanMediaKind
import com.stmini.core.model.TagStorePort
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Tag/文件夹仓储：RecoverableBlobStore 单键原子持久化（自动进入整库备份）。 */
class JvmTagAndDataMaidStore(private val blobStore: RecoverableBlobStore) : TagStorePort {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Object()
    private val _state = MutableStateFlow(loadState())
    override val state: StateFlow<AssetTagState> = _state.asStateFlow()

    override suspend fun createTag(name: String, colorHex: String, isFolder: Boolean): DomainResult<AssetTag> {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return DomainResult.Err(DomainError.Validation("invalid_tag_name", "标签名称不能为空"))
        return synchronizedWrite { current ->
            if (current.tags.any { it.name == trimmed && it.isFolder == isFolder }) {
                return@synchronizedWrite null to DomainResult.Err(DomainError.Conflict.of("tag", trimmed, setOf("name"), "同名标签已存在"))
            }
            val nextSort = (current.tags.maxOfOrNull { it.sortOrder } ?: -1) + 1
            val tag = AssetTag.of("tag-${System.currentTimeMillis()}-${(0..999999).random()}", trimmed, colorHex, isFolder, nextSort, System.currentTimeMillis())
            val next = current.withTags(current.tags + tag)
            next to DomainResult.Ok(tag)
        }
    }

    override suspend fun updateTag(id: String, name: String, colorHex: String, isFolder: Boolean, sortOrder: Int): DomainResult<AssetTag> {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return DomainResult.Err(DomainError.Validation("invalid_tag_name", "标签名称不能为空"))
        return synchronizedWrite { current ->
            val existing = current.tags.firstOrNull { it.id == id }
                ?: return@synchronizedWrite null to DomainResult.Err(DomainError.NotFound("tag", id, "标签不存在"))
            if (isFolder != existing.isFolder) {
                // 文件夹模式切换：不影响已有指派，仅改变呈现方式。
            }
            val updated = existing.with(trimmed, colorHex, isFolder, sortOrder)
            val next = current.withTags(current.tags.map { if (it.id == id) updated else it })
            next to DomainResult.Ok(updated)
        }
    }

    override suspend fun deleteTag(id: String): DomainResult<Unit> = synchronizedWrite { current ->
        if (current.tags.none { it.id == id }) {
            return@synchronizedWrite null to DomainResult.Err(DomainError.NotFound("tag", id, "标签不存在"))
        }
        val next = current.withTags(current.tags.filterNot { it.id == id })
            .withAssignments(current.assignments.mapValues { (_, ids) -> ids - id }.filterValues { it.isNotEmpty() })
        next to DomainResult.Ok(Unit)
    }

    override suspend fun assign(kind: AssetTargetKind, assetId: String, tagIds: Collection<String>): DomainResult<Unit> {
        if (tagIds.isEmpty()) return DomainResult.Ok(Unit)
        return synchronizedWrite { current ->
            val valid = tagIds.filter { id -> current.tags.any { it.id == id } }.toSet()
            if (valid.isEmpty()) return@synchronizedWrite null to DomainResult.Err(DomainError.NotFound("tag", tagIds.first(), "标签不存在"))
            val key = AssetTagState.assignmentKey(kind, assetId)
            val next = current.withAssignments(current.assignments + (key to ((current.assignments[key] ?: emptySet()) + valid)))
            next to DomainResult.Ok(Unit)
        }
    }

    override suspend fun unassign(kind: AssetTargetKind, assetId: String, tagIds: Collection<String>): DomainResult<Unit> {
        if (tagIds.isEmpty()) return DomainResult.Ok(Unit)
        return synchronizedWrite { current ->
            val key = AssetTagState.assignmentKey(kind, assetId)
            val remaining = (current.assignments[key] ?: emptySet()) - tagIds.toSet()
            val next = if (remaining.isEmpty()) {
                current.withAssignments(current.assignments - key)
            } else {
                current.withAssignments(current.assignments + (key to remaining))
            }
            next to DomainResult.Ok(Unit)
        }
    }

    /** 直接替换整体状态（供测试与同步内置标签使用）。 */
    fun replaceState(next: AssetTagState) {
        synchronized(mutex) {
            persist(next)
            _state.value = next
        }
    }

    override fun reloadFromStore() {
        synchronized(mutex) { _state.value = loadState() }
    }

    private fun <T> synchronizedWrite(block: (AssetTagState) -> Pair<AssetTagState?, DomainResult<T>>): DomainResult<T> {
        synchronized(mutex) {
            val (nextState, result) = block(_state.value)
            if (nextState != null) {
                persist(nextState)
                _state.value = nextState
            }
            return result
        }
    }

    private fun persist(state: AssetTagState) {
        blobStore.put(KEY, encode(state).toString().toByteArray(Charsets.UTF_8))
    }

    private fun loadState(): AssetTagState = runCatching {
        blobStore.read(KEY)?.let { bytes -> decode(json.parseToJsonElement(bytes.decodeToString()).jsonObject) }
    }.getOrNull() ?: AssetTagState.empty()

    private fun encode(state: AssetTagState): JsonObject {
        return kotlinx.serialization.json.buildJsonObject {
            put("schemaVersion", kotlinx.serialization.json.JsonPrimitive(1))
            put("tags", JsonArray(state.tags.map { t ->
                kotlinx.serialization.json.buildJsonObject {
                    put("id", kotlinx.serialization.json.JsonPrimitive(t.id))
                    put("name", kotlinx.serialization.json.JsonPrimitive(t.name))
                    put("colorHex", kotlinx.serialization.json.JsonPrimitive(t.colorHex))
                    put("isFolder", kotlinx.serialization.json.JsonPrimitive(t.isFolder))
                    put("sortOrder", kotlinx.serialization.json.JsonPrimitive(t.sortOrder))
                    put("createdAtEpochMs", kotlinx.serialization.json.JsonPrimitive(t.createdAtEpochMs))
                }
            }))
            put("assignments", kotlinx.serialization.json.buildJsonObject {
                state.assignments.forEach { (key, ids) ->
                    put(key, JsonArray(ids.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                }
            })
        }
    }

    private fun decode(root: JsonObject): AssetTagState {
        val tags = root["tags"]?.jsonArray?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            runCatching {
                AssetTag.of(
                    id,
                    o["name"]?.jsonPrimitive?.contentOrNull ?: id,
                    o["colorHex"]?.jsonPrimitive?.contentOrNull ?: AssetTag.DEFAULT_COLOR,
                    o["isFolder"]?.jsonPrimitive?.booleanOrNull ?: false,
                    o["sortOrder"]?.jsonPrimitive?.intOrNull ?: 0,
                    o["createdAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                )
            }.getOrNull()
        }.orEmpty()
        val assignments = root["assignments"]?.jsonObject?.entries?.mapNotNull { (key, value) ->
            val arr = value as? JsonArray ?: return@mapNotNull null
            val ids = arr.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
            if (ids.isEmpty()) null else key to ids
        }?.toMap().orEmpty()
        return AssetTagState.of(tags, assignments)
    }

    private companion object { const val KEY = "asset_tags_state" }
}

/** 数据管家：扫描并清理 RecoverableBlobStore 中不再被任何资产引用的受管媒体 blob。 */
class JvmDataMaidScanner(
    private val blobStore: RecoverableBlobStore,
    private val chatsProvider: suspend () -> List<ChatMessageView>,
    private val charactersProvider: () -> List<String>,
    private val imagegenMediaIdsProvider: () -> List<String> = { emptyList() },
    private val extraReferencedKeysProvider: () -> Collection<String> = { emptyList() },
) : DataMaidPort {

    /** 聊天消息附件引用视图：只取需要的两个来源，避免复制整条消息。 */
    data class ChatMessageView(val extraAttachments: List<String>)

    override suspend fun scan(): DataMaidScanReport {
        val referenced = collectReferencedKeys()
        val allKeys = blobStore.listKeys()
        val orphans = mutableListOf<OrphanMediaItem>()
        var referencedCount = 0
        for (key in allKeys) {
            val kind = managedKindOf(key) ?: continue
            if (key in referenced) {
                referencedCount++
                continue
            }
            if (isCleanExempt(key)) continue // 无引用索引的仓储附属媒体（人设头像/角色资产）绝不列为孤儿
            val size = runCatching { blobStore.blobSize(key) }.getOrNull() ?: 0L
            orphans += OrphanMediaItem(key, kind, size)
        }
        orphans.sortWith(compareBy({ it.kind }, { it.blobKey }))
        return DataMaidScanReport(
            totalManagedMediaBlobs = referencedCount + orphans.size,
            referencedCount = referencedCount,
            orphans = orphans,
            totalOrphanBytes = orphans.sumOf { it.sizeBytes },
        )
    }

    override suspend fun clean(keys: Collection<String>): DataMaidCleanReport {
        val referenced = collectReferencedKeys()
        val targetKeys = keys.filter { it.isNotBlank() }.distinct()
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var freed = 0L
        for (key in targetKeys) {
            // 最后一道防线：绝不删除任何仍被引用的 blob，绝不触碰非受管媒体键与无引用索引的仓储附属媒体。
            if (key in referenced || managedKindOf(key) == null || isCleanExempt(key)) {
                failed += key
                continue
            }
            val size = runCatching { blobStore.blobSize(key) }.getOrNull()
            if (size == null) {
                // 键不存在：视为失败（无可释放内容）。
                failed += key
                continue
            }
            runCatching { blobStore.remove(key) }
                .onSuccess { deleted += key; freed += size }
                .onFailure { failed += key }
        }
        return DataMaidCleanReport(deleted, freed, failed)
    }

    private suspend fun collectReferencedKeys(): MutableSet<String> {
        val referenced = LinkedHashSet<String>()
        runCatching {
            chatsProvider().forEach { message ->
                message.extraAttachments.forEach { id ->
                    if (id.isNotBlank()) referenced += "media_att:$id"
                }
            }
        }
        runCatching {
            charactersProvider().forEach { id ->
                if (id.isNotBlank()) referenced += "character_avatar:$id"
            }
        }
        runCatching {
            imagegenMediaIdsProvider().forEach { id ->
                if (id.isNotBlank()) referenced += "media_att:$id"
            }
        }
        runCatching { referenced += extraReferencedKeysProvider() }
        return referenced
    }

    companion object {
        /** 受管媒体键前缀（核心状态键绝不在此列表中）。 */
        val MANAGED_MEDIA_PREFIXES = listOf(
            "media_att:",
            "character_avatar:",
            "custom_font:",
            "persona_avatar:",
            "character_asset:",
        )

        fun managedKindOf(key: String): OrphanMediaKind? = when {
            key.startsWith("media_att:") -> OrphanMediaKind.OTHER_MEDIA
            key.startsWith("character_avatar:") -> OrphanMediaKind.CHARACTER_AVATAR
            key.startsWith("custom_font:") -> OrphanMediaKind.CUSTOM_FONT
            key.startsWith("persona_avatar:") -> OrphanMediaKind.CHARACTER_AVATAR
            key.startsWith("character_asset:") -> OrphanMediaKind.OTHER_MEDIA
            else -> null
        }

        /** 无引用索引的仓储附属媒体：绝不列为孤儿，也绝不清理。 */
        fun isCleanExempt(key: String): Boolean =
            key.startsWith("persona_avatar:") || key.startsWith("character_asset:")
    }
}
