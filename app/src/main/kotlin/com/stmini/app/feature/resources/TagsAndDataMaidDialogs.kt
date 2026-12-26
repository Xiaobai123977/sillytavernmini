package com.stmini.app.feature.resources

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.EditorialTextField
import com.stmini.app.ui.PrimaryCtaButton
import com.stmini.app.ui.SecondaryOutlineButton
import com.stmini.app.ui.SunkenChip
import com.stmini.core.model.*
import kotlinx.coroutines.launch

private fun parseColorOrFallback(hex: String): Color = runCatching {
    Color(android.graphics.Color.parseColor(hex))
}.getOrDefault(Color(0xFF8C7A5B))

/** 标签与文件夹管理对话框：新建/重命名/改色/文件夹模式/删除。 */
@Composable
fun TagManagerDialog(
    tagStore: TagStorePort,
    onDismiss: () -> Unit,
    onNotify: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val state by tagStore.state.collectAsState()
    var newName by remember { mutableStateOf("") }
    var newIsFolder by remember { mutableStateOf(false) }
    var editingTagId by remember { mutableStateOf<String?>(null) }
    var editingName by remember { mutableStateOf("") }
    var editingColor by remember { mutableStateOf("#8C7A5B") }
    var editingIsFolder by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<AssetTag?>(null) }

    val colorOptions = listOf("#8C7A5B", "#5B7A8C", "#7A5B8C", "#5B8C6E", "#8C5B5B", "#8C735B")

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("标签与文件夹", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("为角色、群聊和世界书添加自定义标签；勾选「作为文件夹」可将其用作分类。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(newName, { newName = it }, label = "新标签名称", placeholder = "例如：冒险、奇幻", modifier = Modifier.weight(1f))
                    SunkenChip("作为文件夹", selected = newIsFolder, onClick = { newIsFolder = !newIsFolder })
                    TextButton(onClick = {
                        scope.launch {
                            when (val r = tagStore.createTag(newName, isFolder = newIsFolder)) {
                                is DomainResult.Ok -> { newName = ""; onNotify("已创建标签", false) }
                                is DomainResult.Err -> onNotify(r.error.message, true)
                            }
                        }
                    }) { Text("创建", color = palette.ink, fontWeight = FontWeight.SemiBold) }
                }

                HorizontalDivider(color = palette.hairline, thickness = 0.5.dp)

                state.tags.sortedWith(compareBy({ !it.isFolder }, { it.sortOrder })).forEach { tag ->
                    if (editingTagId == tag.id) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            EditorialTextField(editingName, { editingName = it }, label = "标签名称")
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                colorOptions.forEach { hex ->
                                    Box(
                                        Modifier
                                            .size(22.dp)
                                            .background(parseColorOrFallback(hex), RoundedCornerShape(6.dp))
                                            .border(
                                                width = if (editingColor == hex) 2.dp else 0.dp,
                                                color = palette.ink,
                                                shape = RoundedCornerShape(6.dp),
                                            )
                                            .clickable { editingColor = hex },
                                    )
                                }
                                SunkenChip("文件夹", selected = editingIsFolder, onClick = { editingIsFolder = !editingIsFolder })
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    scope.launch {
                                        when (val r = tagStore.updateTag(tag.id, editingName, editingColor, editingIsFolder, tag.sortOrder)) {
                                            is DomainResult.Ok -> { editingTagId = null; onNotify("已更新标签", false) }
                                            is DomainResult.Err -> onNotify(r.error.message, true)
                                        }
                                    }
                                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
                                TextButton(onClick = { editingTagId = null }) { Text("取消", color = palette.secondary) }
                            }
                        }
                    } else {
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                editingTagId = tag.id
                                editingName = tag.name
                                editingColor = tag.colorHex
                                editingIsFolder = tag.isFolder
                            }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(12.dp).background(parseColorOrFallback(tag.colorHex), RoundedCornerShape(4.dp)))
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(tag.name, style = MaterialTheme.typography.bodyMedium, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (tag.isFolder) "文件夹" else "标签", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            }
                            TextButton(onClick = { pendingDelete = tag }) { Text("删除", color = palette.danger) }
                        }
                    }
                }
                if (state.tags.isEmpty()) {
                    Text("暂无标签，先在上方创建一个吧。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成", color = palette.ink, fontWeight = FontWeight.SemiBold) } },
    )

    pendingDelete?.let { tag ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("删除标签「${tag.name}」？", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = { Text("将从所有角色、群聊与世界书上移除该标签的指派，资产本身不受影响。", style = MaterialTheme.typography.bodySmall, color = palette.secondary) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        when (val r = tagStore.deleteTag(tag.id)) {
                            is DomainResult.Ok -> onNotify("已删除标签", false)
                            is DomainResult.Err -> onNotify(r.error.message, true)
                        }
                    }
                }) { Text("删除", color = palette.danger, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消", color = palette.secondary) } },
        )
    }
}

/** 批量编辑操作对话框：批量加/移除标签、指派文件夹、批量删除。 */
@Composable
fun BulkEditDialog(
    tagStore: TagStorePort,
    targetLabel: String,
    selectedCount: Int,
    onAddTag: suspend (String) -> BulkEditResult,
    onRemoveTag: suspend (String) -> BulkEditResult,
    onSetFolder: suspend (String?) -> BulkEditResult,
    onDelete: suspend () -> BulkEditResult,
    onDismiss: () -> Unit,
    onNotify: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val state by tagStore.state.collectAsState()
    val tags = state.tags.filterNot { it.isFolder }
    val folders = state.tags.filter { it.isFolder }
    var selectedTagId by remember { mutableStateOf<String?>(null) }
    var selectedFolderId by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    fun run(result: BulkEditResult, successMessage: String) {
        if (result.failedIds.isEmpty()) onNotify(successMessage, false)
        else onNotify("${successMessage}，${result.failedIds.size} 项失败：${result.errors.firstOrNull().orEmpty()}", true)
        if (result.failedIds.isEmpty()) onDismiss()
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("批量编辑 ${selectedCount} 个${targetLabel}", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("为选中的${targetLabel}批量添加或移除标签、归类到文件夹，或批量删除。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)

                Text("批量添加标签", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                TagPickRow(tags, selectedTagId) { selectedTagId = it }
                PrimaryCtaButton(
                    text = "添加所选标签",
                    enabled = selectedTagId != null && !busy,
                    onClick = {
                        val tagId = selectedTagId ?: return@PrimaryCtaButton
                        scope.launch { busy = true; run(onAddTag(tagId), "已批量添加标签"); busy = false }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("批量移除标签", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                TagPickRow(tags, selectedTagId) { selectedTagId = it }
                SecondaryOutlineButton(
                    text = "移除所选标签",
                    enabled = selectedTagId != null && !busy,
                    onClick = {
                        val tagId = selectedTagId ?: return@SecondaryOutlineButton
                        scope.launch { busy = true; run(onRemoveTag(tagId), "已批量移除标签"); busy = false }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("归入文件夹", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                TagPickRow(folders, selectedFolderId) { selectedFolderId = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton(
                        text = "归入所选文件夹",
                        enabled = selectedFolderId != null && !busy,
                        onClick = {
                            val folderId = selectedFolderId ?: return@SecondaryOutlineButton
                            scope.launch { busy = true; run(onSetFolder(folderId), "已归入文件夹"); busy = false }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryOutlineButton(
                        text = "移出文件夹",
                        enabled = !busy,
                        onClick = {
                            scope.launch { busy = true; run(onSetFolder(null), "已移出文件夹"); busy = false }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }

                HorizontalDivider(color = palette.hairline, thickness = 0.5.dp)
                SecondaryOutlineButton(
                    text = "批量删除所选${targetLabel}",
                    enabled = !busy,
                    destructive = true,
                    onClick = { confirmDelete = true },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = { if (!busy) onDismiss() }) { Text("关闭", color = palette.secondary) } },
    )

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("确认批量删除 ${selectedCount} 个${targetLabel}？", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = { Text("此操作不可撤销，请确认选中的${targetLabel}不再需要。", style = MaterialTheme.typography.bodySmall, color = palette.secondary) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch { busy = true; run(onDelete(), "已批量删除"); busy = false }
                }) { Text("删除", color = palette.danger, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消", color = palette.secondary) } },
        )
    }
}

@Composable
private fun TagPickRow(tags: List<AssetTag>, selectedId: String?, onSelect: (String?) -> Unit) {
    val palette = StminiThemeTokens.palette
    if (tags.isEmpty()) {
        Text("暂无可选标签，请先在「标签与文件夹」中创建。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
        return
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        tags.forEach { tag ->
            SunkenChip(tag.name, selected = selectedId == tag.id, onClick = { onSelect(if (selectedId == tag.id) null else tag.id) })
        }
    }
}

/** 数据管家：孤儿媒体扫描与清理对话框。 */
@Composable
fun DataMaidDialog(
    dataMaid: DataMaidPort,
    onDismiss: () -> Unit,
    onNotify: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    var report by remember { mutableStateOf<DataMaidScanReport?>(null) }
    var selectedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var confirmClean by remember { mutableStateOf(false) }
    var cleanReport by remember { mutableStateOf<DataMaidCleanReport?>(null) }

    suspend fun doScan() {
        busy = true
        selectedKeys = emptySet()
        report = runCatching { dataMaid.scan() }.getOrNull()
        busy = false
        if (report == null) onNotify("扫描失败，请稍后重试", true)
    }

    LaunchedEffect(Unit) { doScan() }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("数据管家 · 孤儿媒体清理", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "扫描聊天附件、头像、柏宝绘图片与自定义字体中不再被任何角色、对话或图片引用的孤立文件。已引用的文件绝不会被列出或删除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.secondary,
                )
                val current = report
                when {
                    busy && current == null -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.secondary)
                            Text("正在扫描…", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                        }
                    }
                    current == null -> Text("尚未扫描。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    else -> {
                        Text(
                            "受管媒体共 ${current.totalManagedMediaBlobs} 个，其中 ${current.referencedCount} 个正在使用；发现 ${current.orphans.size} 个孤立文件，可释放 ${formatBytes(current.totalOrphanBytes)}。",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.ink,
                        )
                        if (current.orphans.isEmpty()) {
                            Text("很干净，没有需要清理的孤立文件。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { selectedKeys = current.orphans.map { it.blobKey }.toSet() }) { Text("全选", color = palette.secondary) }
                                TextButton(onClick = { selectedKeys = emptySet() }) { Text("清除选择", color = palette.secondary) }
                            }
                            LazyColumn(Modifier.heightIn(max = 240.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                items(current.orphans, key = { it.blobKey }) { orphan ->
                                    Row(
                                        Modifier.fillMaxWidth().clickable {
                                            selectedKeys = if (orphan.blobKey in selectedKeys) selectedKeys - orphan.blobKey else selectedKeys + orphan.blobKey
                                        }.padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = orphan.blobKey in selectedKeys,
                                            onCheckedChange = {
                                                selectedKeys = if (it) selectedKeys + orphan.blobKey else selectedKeys - orphan.blobKey
                                            },
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(orphan.kind.labelZh, style = MaterialTheme.typography.labelMedium, color = palette.ink)
                                            Text(
                                                orphan.blobKey,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = palette.tertiary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Text(formatBytes(orphan.sizeBytes), style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { scope.launch { doScan() } }, enabled = !busy) { Text("重新扫描", color = palette.secondary) }
                TextButton(
                    onClick = { confirmClean = true },
                    enabled = !busy && selectedKeys.isNotEmpty(),
                ) { Text("清理所选（${selectedKeys.size}）", color = palette.danger, fontWeight = FontWeight.SemiBold) }
            }
        },
        dismissButton = { TextButton(onClick = { if (!busy) onDismiss() }) { Text("关闭", color = palette.secondary) } },
    )

    if (confirmClean) {
        AlertDialog(
            onDismissRequest = { confirmClean = false },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("确认清理 ${selectedKeys.size} 个孤立文件？", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = { Text("仅删除上面勾选的孤立文件，任何仍在使用的图片、附件与字体都不会被触碰。", style = MaterialTheme.typography.bodySmall, color = palette.secondary) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClean = false
                    scope.launch {
                        busy = true
                        val result = runCatching { dataMaid.clean(selectedKeys) }.getOrNull()
                        busy = false
                        if (result == null) {
                            onNotify("清理失败，请稍后重试", true)
                        } else {
                            cleanReport = result
                            onNotify("已清理 ${result.deletedKeys.size} 个文件，释放 ${formatBytes(result.freedBytes)}", result.failedKeys.isNotEmpty())
                            doScan()
                        }
                    }
                }) { Text("立即清理", color = palette.danger, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { confirmClean = false }) { Text("取消", color = palette.secondary) } },
        )
    }

    cleanReport?.let { rep ->
        AlertDialog(
            onDismissRequest = { cleanReport = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("清理报告", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("已删除：${rep.deletedKeys.size} 个文件，释放 ${formatBytes(rep.freedBytes)}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    if (rep.failedKeys.isNotEmpty()) {
                        Text("未能删除：${rep.failedKeys.size} 个（可能仍在使用）", style = MaterialTheme.typography.bodySmall, color = palette.danger)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { cleanReport = null }) { Text("知道了", color = palette.ink) } },
        )
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 20 -> "${(bytes * 100 / (1L shl 20)) / 100.0} MB"
    bytes >= 1L shl 10 -> "${(bytes * 100 / (1L shl 10)) / 100.0} KB"
    else -> "$bytes B"
}
