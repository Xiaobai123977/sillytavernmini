package com.stmini.core.storage.repository

import com.stmini.core.model.EditorGroupState
import com.stmini.core.model.EditorSnapshotEntry
import com.stmini.core.model.EditorSnapshotScope
import com.stmini.core.model.EditorToolboxState
import com.stmini.core.model.EditorToolboxStorePort
import com.stmini.core.model.PenPresetInstruction
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 编辑器工具箱仓储：柏宝砚自定义指令、编辑器快照与分组状态。
 * 单键 "editor_toolbox_state" 原子持久化于 RecoverableBlobStore，
 * 自动进入 ZipBackupService 整库备份/恢复（OVERWRITE/MERGE 均覆盖该键）。
 */
class JvmEditorToolboxStore(private val blobStore: RecoverableBlobStore) : EditorToolboxStorePort {

    /** 每个目标（scope+targetKey）最多保留的快照数，超出时淘汰最旧。 */
    val maxSnapshotsPerTarget: Int get() = MAX_SNAPSHOTS_PER_TARGET

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Any()
    private var cached: EditorToolboxState = loadState()

    override suspend fun saveSnapshot(entry: EditorSnapshotEntry) {
        synchronized(mutex) {
            val trimmedId = entry.id.trim()
            require(trimmedId.isNotEmpty()) { "Snapshot id must not be blank" }
            val key = listOf(entry.scope, entry.targetKey)
            val sameTarget = cached.snapshots.filter { listOf(it.scope, it.targetKey) == key }
                .filterNot { it.id == trimmedId }
                .sortedWith(compareBy<EditorSnapshotEntry> { it.createdAtEpochMs }.thenBy { it.id })
            val kept = if (sameTarget.size >= MAX_SNAPSHOTS_PER_TARGET) sameTarget.drop(sameTarget.size - MAX_SNAPSHOTS_PER_TARGET + 1) else sameTarget
            val next = cached.withSnapshots(cached.snapshots.filterNot { listOf(it.scope, it.targetKey) == key || it.id == trimmedId } + kept + entry.copy(id = trimmedId))
            persist(next)
        }
    }

    override suspend fun listSnapshots(scope: EditorSnapshotScope, targetKey: String): List<EditorSnapshotEntry> =
        synchronized(mutex) { cached.snapshotsOf(scope, targetKey) }

    override suspend fun deleteSnapshot(scope: EditorSnapshotScope, targetKey: String, snapshotId: String) {
        synchronized(mutex) {
            val next = cached.withSnapshots(cached.snapshots.filterNot {
                it.scope == scope && it.targetKey == targetKey && it.id == snapshotId
            })
            if (next !== cached) persist(next)
        }
    }

    override suspend fun getGroupState(scope: EditorSnapshotScope, targetKey: String): EditorGroupState =
        synchronized(mutex) { cached.groupStateOf(scope, targetKey) }

    override suspend fun saveGroupState(state: EditorGroupState) {
        synchronized(mutex) {
            val next = cached.withGroupStates(
                cached.groupStates.filterNot { it.scope == state.scope && it.targetKey == state.targetKey } + state,
            )
            persist(next)
        }
    }

    override suspend fun listPenPresets(): List<PenPresetInstruction> =
        synchronized(mutex) { cached.penPresets }

    override suspend fun savePenPreset(preset: PenPresetInstruction) {
        synchronized(mutex) {
            val id = preset.id.trim()
            require(id.isNotEmpty()) { "Pen preset id must not be blank" }
            val label = preset.label.trim()
            require(label.isNotEmpty()) { "Pen preset label must not be blank" }
            val next = cached.withPenPresets(cached.penPresets.filterNot { it.id == id } + preset.copy(id = id, label = label))
            persist(next)
        }
    }

    override suspend fun deletePenPreset(id: String) {
        synchronized(mutex) {
            val next = cached.withPenPresets(cached.penPresets.filterNot { it.id == id })
            if (next !== cached) persist(next)
        }
    }

    /** 从存储重新加载（模拟重启恢复）。 */
    fun reloadFromStore() {
        synchronized(mutex) { cached = loadState() }
    }

    private fun persist(state: EditorToolboxState) {
        blobStore.put(KEY, encode(state).toString().toByteArray(Charsets.UTF_8))
        cached = state
    }

    private fun loadState(): EditorToolboxState = runCatching {
        blobStore.read(KEY)?.let { bytes -> decode(json.parseToJsonElement(bytes.decodeToString()).jsonObject) }
    }.getOrNull() ?: EditorToolboxState.empty()

    private fun decode(root: JsonObject): EditorToolboxState {
        val snapshots = root["snapshots"]?.jsonArray?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val scope = EditorSnapshotScope.entries.firstOrNull { it.wire == o["scope"]?.jsonPrimitive?.contentOrNull } ?: return@mapNotNull null
            val payload = o["payloadJson"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            EditorSnapshotEntry(
                id = id,
                scope = scope,
                targetKey = o["targetKey"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                label = o["label"]?.jsonPrimitive?.contentOrNull ?: "快照",
                payloadJson = payload,
                itemCount = o["itemCount"]?.jsonPrimitive?.intOrNull ?: 0,
                createdAtEpochMs = o["createdAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }.orEmpty()
        val groupStates = root["groupStates"]?.jsonArray?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val scope = EditorSnapshotScope.entries.firstOrNull { it.wire == o["scope"]?.jsonPrimitive?.contentOrNull } ?: return@mapNotNull null
            val collapsed = (o["collapsedGroups"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
            val overrides = (o["itemGroupOverrides"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
            }?.toMap().orEmpty()
            EditorGroupState(scope, o["targetKey"]?.jsonPrimitive?.contentOrNull.orEmpty(), collapsed, overrides)
        }.orEmpty()
        val penPresets = root["penPresets"]?.jsonArray?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val label = o["label"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val instruction = o["instruction"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            PenPresetInstruction(id, label, instruction, o["builtIn"]?.jsonPrimitive?.booleanOrNull ?: false)
        }.orEmpty()
        return EditorToolboxState.of(snapshots, groupStates, penPresets)
    }

    private fun encode(state: EditorToolboxState): JsonObject = buildJsonObject {
        put("schemaVersion", 1)
        put("snapshots", JsonArray(state.snapshots.map { s ->
            buildJsonObject {
                put("id", s.id)
                put("scope", s.scope.wire)
                put("targetKey", s.targetKey)
                put("label", s.label)
                put("payloadJson", s.payloadJson)
                put("itemCount", s.itemCount)
                put("createdAtEpochMs", s.createdAtEpochMs)
            }
        }))
        put("groupStates", JsonArray(state.groupStates.map { g ->
            buildJsonObject {
                put("scope", g.scope.wire)
                put("targetKey", g.targetKey)
                put("collapsedGroups", JsonArray(g.collapsedGroups.map { JsonPrimitive(it) }))
                put("itemGroupOverrides", JsonObject(g.itemGroupOverrides.mapValues { (_, v) -> JsonPrimitive(v) }))
            }
        }))
        put("penPresets", JsonArray(state.penPresets.map { p ->
            buildJsonObject {
                put("id", p.id)
                put("label", p.label)
                put("instruction", p.instruction)
                put("builtIn", p.builtIn)
            }
        }))
    }

    private companion object {
        const val KEY = "editor_toolbox_state"
        const val MAX_SNAPSHOTS_PER_TARGET = 20
    }
}
