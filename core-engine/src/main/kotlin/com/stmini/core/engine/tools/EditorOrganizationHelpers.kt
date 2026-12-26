package com.stmini.core.engine.tools

import com.stmini.core.model.EditorGroupState
import com.stmini.core.model.EditorSnapshotEntry
import com.stmini.core.model.EditorSnapshotScope

/**
 * 编辑器整理辅助工具（纯函数、不可变）：分组推断、分组桶、安全重排与快照校验。
 */
object EditorOrganizationHelpers {

    const val DEFAULT_GROUP = "默认分组"

    /**
     * 分组名推断优先级：
     * 1. 显式 override（非空）；
     * 2. 名称前缀：【分组】… / [分组]… / 分组/…；
     * 3. 默认 "默认分组"。
     */
    fun inferGroupName(name: String, overrideGroup: String?): String {
        val explicit = overrideGroup?.trim()
        if (!explicit.isNullOrEmpty()) return explicit
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return DEFAULT_GROUP
        // 【分组】 或 [分组]
        extractBracketGroup(trimmed)?.let { return it }
        // 分组/
        val slashIdx = trimmed.indexOf('/')
        if (slashIdx > 0) {
            val head = trimmed.substring(0, slashIdx).trim()
            if (head.isNotEmpty() && !head.contains(' ')) return head
        }
        return DEFAULT_GROUP
    }

    /** 单个待分组条目的只读视图。 */
    data class GroupableItem(
        val id: String,
        val name: String,
    )

    /** 分组桶：组名 -> 条目 id 列表（保持原始顺序）。 */
    data class GroupedBucket(
        val group: String,
        val itemIds: List<String>,
        val collapsed: Boolean,
    )

    /**
     * 确定性有序分组：桶按组名首次出现顺序排列（覆盖 -> 前缀 -> 默认），
     * 桶内条目保持输入顺序。
     */
    fun <T> groupItems(
        items: List<T>,
        idSelector: (T) -> String,
        nameSelector: (T) -> String,
        groupState: EditorGroupState?,
    ): List<GroupedBucket> {
        val order = LinkedHashMap<String, MutableList<String>>()
        for (item in items) {
            val id = idSelector(item)
            val group = inferGroupName(nameSelector(item), groupState?.groupOf(id))
            order.getOrPut(group) { mutableListOf() }.add(id)
        }
        val collapsed = groupState?.collapsedGroups ?: emptySet()
        return order.map { (group, ids) -> GroupedBucket(group, ids.toList(), group in collapsed) }
    }

    /** 通用安全重排：越界时原样返回。fromIndex == toIndex 时返回原列表。 */
    fun <T> moveItem(list: List<T>, fromIndex: Int, toIndex: Int): List<T> {
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return list
        val mutable = list.toMutableList()
        val item = mutable.removeAt(fromIndex)
        mutable.add(toIndex, item)
        return mutable
    }

    fun <T> moveItemUp(list: List<T>, index: Int): List<T> = moveItem(list, index, index - 1)

    fun <T> moveItemDown(list: List<T>, index: Int): List<T> = moveItem(list, index, index + 1)

    fun <T> moveItemToTop(list: List<T>, index: Int): List<T> =
        if (index in list.indices) moveItem(list, index, 0) else list

    fun <T> moveItemToBottom(list: List<T>, index: Int): List<T> =
        if (index in list.indices) moveItem(list, index, list.lastIndex) else list

    /**
     * 创建快照条目。payloadJson 必须是非空 JSON 文本（不做深层解析，只做基本校验）。
     */
    fun createSnapshotEntry(
        id: String,
        scope: EditorSnapshotScope,
        targetKey: String,
        label: String,
        payloadJson: String,
        itemCount: Int,
        createdAtEpochMs: Long,
    ): EditorSnapshotEntry {
        val error = validateSnapshotPayload(payloadJson)
        require(error == null) { error ?: "Invalid snapshot payload" }
        val trimmedLabel = label.trim()
        return EditorSnapshotEntry(
            id = id.trim().ifEmpty { "snap-$createdAtEpochMs" },
            scope = scope,
            targetKey = targetKey.trim().ifEmpty { "default" },
            label = trimmedLabel.ifEmpty { "未命名快照" },
            payloadJson = payloadJson,
            itemCount = itemCount.coerceAtLeast(0),
            createdAtEpochMs = createdAtEpochMs,
        )
    }

    /** 提取【分组】或 [分组] 前缀；无前缀时返回 null。避免正则，纯字符扫描。 */
    private fun extractBracketGroup(trimmed: String): String? {
        val openIdx = trimmed.indexOfAny(charArrayOf('\u3010', '['))
        if (openIdx != 0) return null
        val closeChar = if (trimmed[0] == '\u3010') '\u3011' else ']'
        val closeIdx = trimmed.indexOf(closeChar, 1)
        if (closeIdx <= 1) return null
        val group = trimmed.substring(1, closeIdx).trim()
        return group.ifEmpty { null }
    }

    /** 校验快照载荷：非空、花括号/方括号基本配平。返回 null 表示合法，否则返回错误描述。 */
    fun validateSnapshotPayload(payloadJson: String): String? {
        val trimmed = payloadJson.trim()
        if (trimmed.isEmpty()) return "快照载荷不能为空"
        if (trimmed.length > MAX_SNAPSHOT_PAYLOAD_CHARS) return "快照载荷过大（超过 " + MAX_SNAPSHOT_PAYLOAD_CHARS + " 字符）"
        var braces = 0
        var brackets = 0
        var inString = false
        var escaped = false
        for (ch in trimmed) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> braces++
                    '}' -> braces--
                    '[' -> brackets++
                    ']' -> brackets--
                }
                if (braces < 0 || brackets < 0) return "快照载荷括号不配平"
            }
        }
        if (braces != 0 || brackets != 0) return "快照载荷括号不配平"
        return null
    }

    const val MAX_SNAPSHOT_PAYLOAD_CHARS = 4_000_000
}
