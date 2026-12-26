package com.stmini.core.model

/**
 * 柏宝砚（BaiBai Pen）AI 局部批注改写 + 编辑器分组/快照工具的领域模型。
 * 纯 JVM：0 Android 依赖，0 File/Path 导入。
 */

/** 选区范围：半开区间 [startIndex, endIndex)，作用于 fullText 的字符下标。 */
data class PenSelectionRange(val startIndex: Int, val endIndex: Int) {
    val length: Int get() = endIndex - startIndex

    /** 是否为合法选区（0 <= start < end <= textLength）。 */
    fun isValidFor(textLength: Int): Boolean =
        startIndex >= 0 && endIndex > startIndex && endIndex <= textLength

    companion object {
        fun of(startIndex: Int, endIndex: Int): PenSelectionRange = PenSelectionRange(startIndex, endIndex)
    }
}

/** 一条快捷批注指令（内置精选中文预设 + 用户自定义）。 */
data class PenPresetInstruction(
    val id: String,
    val label: String,
    val instruction: String,
    val builtIn: Boolean = false,
) {
    companion object {
        /** 精选中文默认指令。 */
        val DEFAULTS: List<PenPresetInstruction> = listOf(
            PenPresetInstruction("pen-oil-reduce", "去油腻更克制", "去掉油腻、浮夸和过度煽情的表达，让文字更克制、干净，保持原意与信息量不变。", builtIn = true),
            PenPresetInstruction("pen-expand-senses", "扩写感官细节", "在不改变情节走向的前提下扩写感官细节（视觉、听觉、触觉、气味），让画面更有临场感。", builtIn = true),
            PenPresetInstruction("pen-fix-ooc", "修正 OOC 语气", "修正角色语气使其符合已有设定与人设，消除 OOC（脱离角色）的表达。", builtIn = true),
            PenPresetInstruction("pen-compress", "精简压缩", "压缩冗余描写与重复信息，保留关键情节与情绪，输出更精炼。", builtIn = true),
            PenPresetInstruction("pen-dialogue-natural", "改写对话更自然", "改写对话使其更自然口语化，符合中文日常表达习惯，保留说话意图。", builtIn = true),
        )
    }
}

/** 柏宝砚改写请求：chatId/messageId 用于严格绑定来源消息，只读不回写。 */
data class PenRewriteRequest(
    val chatId: String,
    val messageId: String,
    val fullText: String,
    val selection: PenSelectionRange,
    val instruction: String,
    val contextRadiusChars: Int = 600,
) {
    init {
        require(chatId.isNotBlank()) { "chatId must not be blank" }
        require(messageId.isNotBlank()) { "messageId must not be blank" }
        require(contextRadiusChars > 0) { "contextRadiusChars must be positive" }
    }
}

enum class PenDiffKind { UNCHANGED, REMOVED, ADDED }

/** 差分段：按顺序拼接 UNCHANGED+REMOVED 即原文；UNCHANGED+ADDED 即改写后文本。 */
data class PenDiffSegment(val kind: PenDiffKind, val text: String)

/** 改写结果：无损精确替换的完整产物。 */
data class PenRewriteResult(
    val originalSelection: PenSelectionRange,
    val rewrittenSelection: PenSelectionRange,
    val updatedFullText: String,
    val diffSegments: List<PenDiffSegment>,
)

/** 编辑器工具箱作用域：预设编辑器 / 全局正则编辑器。 */
enum class EditorSnapshotScope(val wire: String, val labelZh: String) {
    PRESET("preset", "预设"),
    REGEX("regex", "正则"),
}

/** 一份编辑器快照：payloadJson 为该目标的完整可回滚状态序列化。 */
data class EditorSnapshotEntry(
    val id: String,
    val scope: EditorSnapshotScope,
    val targetKey: String,
    val label: String,
    val payloadJson: String,
    val itemCount: Int,
    val createdAtEpochMs: Long,
)

/** 某个编辑器目标的分组呈现状态：折叠集合 + 条目手动分组覆盖。 */
data class EditorGroupState(
    val scope: EditorSnapshotScope,
    val targetKey: String,
    val collapsedGroups: Set<String> = emptySet(),
    val itemGroupOverrides: Map<String, String> = emptyMap(),
) {
    fun toggled(group: String): EditorGroupState =
        copy(collapsedGroups = if (group in collapsedGroups) collapsedGroups - group else collapsedGroups + group)

    fun withOverride(itemId: String, group: String): EditorGroupState {
        val trimmed = group.trim()
        val next = if (trimmed.isEmpty()) itemGroupOverrides - itemId else itemGroupOverrides + (itemId to trimmed)
        return copy(itemGroupOverrides = next)
    }

    fun groupOf(itemId: String): String? = itemGroupOverrides[itemId]
}

/** 编辑器工具箱整体状态（可序列化容器），持久化为单键。 */
class EditorToolboxState private constructor(
    val snapshots: List<EditorSnapshotEntry>,
    val groupStates: List<EditorGroupState>,
    val penPresets: List<PenPresetInstruction>,
) {
    fun withSnapshots(snapshots: List<EditorSnapshotEntry>): EditorToolboxState =
        EditorToolboxState.of(snapshots, groupStates, penPresets)

    fun withGroupStates(groupStates: List<EditorGroupState>): EditorToolboxState =
        EditorToolboxState.of(snapshots, groupStates, penPresets)

    fun withPenPresets(penPresets: List<PenPresetInstruction>): EditorToolboxState =
        EditorToolboxState.of(snapshots, groupStates, penPresets)

    fun groupStateOf(scope: EditorSnapshotScope, targetKey: String): EditorGroupState =
        groupStates.firstOrNull { it.scope == scope && it.targetKey == targetKey }
            ?: EditorGroupState(scope, targetKey)

    fun snapshotsOf(scope: EditorSnapshotScope, targetKey: String): List<EditorSnapshotEntry> =
        snapshots.filter { it.scope == scope && it.targetKey == targetKey }

    override fun equals(other: Any?): Boolean =
        other is EditorToolboxState && other.snapshots == snapshots && other.groupStates == groupStates && other.penPresets == penPresets

    override fun hashCode(): Int = 31 * (31 * snapshots.hashCode() + groupStates.hashCode()) + penPresets.hashCode()

    companion object {
        fun of(
            snapshots: List<EditorSnapshotEntry> = emptyList(),
            groupStates: List<EditorGroupState> = emptyList(),
            penPresets: List<PenPresetInstruction> = emptyList(),
        ): EditorToolboxState {
            val dedupedSnapshots = snapshots.distinctBy { it.id }
            return EditorToolboxState(
                freezeList(dedupedSnapshots.sortedWith(compareByDescending<EditorSnapshotEntry> { it.createdAtEpochMs }.thenBy { it.id })),
                freezeList(groupStates.distinctBy { it.scope to it.targetKey }),
                freezeList(penPresets.distinctBy { it.id }),
            )
        }

        fun empty(): EditorToolboxState = EditorToolboxState(freezeList(emptyList()), freezeList(emptyList()), freezeList(emptyList()))
    }
}

/** 编辑器工具箱持久化端口（快照/分组状态/柏宝砚自定义指令）。 */
interface EditorToolboxStorePort {
    suspend fun saveSnapshot(entry: EditorSnapshotEntry)
    suspend fun listSnapshots(scope: EditorSnapshotScope, targetKey: String): List<EditorSnapshotEntry>
    suspend fun deleteSnapshot(scope: EditorSnapshotScope, targetKey: String, snapshotId: String)

    suspend fun getGroupState(scope: EditorSnapshotScope, targetKey: String): EditorGroupState
    suspend fun saveGroupState(state: EditorGroupState)

    suspend fun listPenPresets(): List<PenPresetInstruction>
    suspend fun savePenPreset(preset: PenPresetInstruction)
    suspend fun deletePenPreset(id: String)
}
