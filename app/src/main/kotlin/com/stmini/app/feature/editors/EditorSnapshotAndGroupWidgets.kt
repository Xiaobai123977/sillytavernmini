package com.stmini.app.feature.editors

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.EditorialTextField
import com.stmini.app.ui.HairlineDivider
import com.stmini.app.ui.SecondaryOutlineButton
import com.stmini.app.ui.SunkenChip
import com.stmini.core.engine.tools.EditorOrganizationHelpers
import com.stmini.core.model.EditorGroupState
import com.stmini.core.model.EditorSnapshotEntry
import com.stmini.core.model.EditorSnapshotScope
import com.stmini.core.model.EditorToolboxStorePort
import com.stmini.core.storage.repository.JvmEditorToolboxStore
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 编辑器快照与分组工具的共享宿主。
 *
 * 由于 StminiAppContainer 在并行批次期间禁止修改，这里用惰性单例持有
 * JvmEditorToolboxStore(container.blobStore)。协调者合并后可在容器中创建
 * 共享实例并改用注入构造，而无需改本文件的调用方代码。
 */
object EditorToolboxHost {
    @Volatile private var override: EditorToolboxStorePort? = null
    @Volatile private var lazyDefault: JvmEditorToolboxStore? = null

    /** 协调者合并后可注入容器持有的共享实例。 */
    fun inject(store: EditorToolboxStorePort) {
        override = store
    }

    fun from(container: StminiAppContainer): EditorToolboxStorePort {
        override?.let { return it }
        // 容器的 blobStore 是稳定单例，此处惰性包装是进程级安全的。
        return lazyDefault ?: synchronized(this) {
            lazyDefault ?: JvmEditorToolboxStore(container.blobStore).also { lazyDefault = it }
        }
    }
}

/** 记住当前 screen 的工具箱存储与分组状态。 */
@Composable
fun rememberEditorToolbox(
    container: StminiAppContainer,
    scope: EditorSnapshotScope,
    targetKey: String,
): EditorToolboxController {
    val store = remember { EditorToolboxHost.from(container) }
    val controller = remember(scope, targetKey) { EditorToolboxController(store, scope, targetKey) }
    LaunchedEffect(scope, targetKey) { controller.refresh() }
    return controller
}

/** 编辑器快照/分组控制器：组合层与存储之间的薄桥。 */
class EditorToolboxController(
    private val store: EditorToolboxStorePort,
    val scope: EditorSnapshotScope,
    val targetKey: String,
) {
    var snapshots by mutableStateOf<List<EditorSnapshotEntry>>(emptyList())
        private set
    var groupState by mutableStateOf(EditorGroupState(scope, targetKey))
        private set

    suspend fun refresh() {
        snapshots = store.listSnapshots(scope, targetKey)
        groupState = store.getGroupState(scope, targetKey)
    }

    suspend fun createSnapshot(label: String, payloadJson: String, itemCount: Int, nowEpochMs: () -> Long = { System.currentTimeMillis() }): EditorSnapshotEntry? {
        val entry = EditorOrganizationHelpers.createSnapshotEntry(
            id = "snap-" + scope.wire + "-" + nowEpochMs(),
            scope = scope,
            targetKey = targetKey,
            label = label,
            payloadJson = payloadJson,
            itemCount = itemCount,
            createdAtEpochMs = nowEpochMs(),
        )
        return runCatching { store.saveSnapshot(entry); entry }.getOrNull()
    }

    suspend fun deleteSnapshot(id: String) {
        store.deleteSnapshot(scope, targetKey, id)
        refresh()
    }

    /** 回滚前自动创建 "回滚前自动备份" 快照，再由调用方执行真正的载荷恢复。 */
    suspend fun prepareRollback(rollbackPayloadJson: String, itemCount: Int): EditorSnapshotEntry? =
        createSnapshot(
            label = "回滚前自动备份",
            payloadJson = rollbackPayloadJson,
            itemCount = itemCount,
        )

    suspend fun toggleGroup(group: String) {
        store.saveGroupState(groupState.toggled(group))
        refresh()
    }

    suspend fun assignItemGroup(itemId: String, group: String) {
        store.saveGroupState(groupState.withOverride(itemId, group))
        refresh()
    }
}

/** 分组标题行：点击折叠/展开，显示条目数。 */
@Composable
fun EditorGroupHeaderRow(
    group: String,
    itemCount: Int,
    collapsed: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            if (collapsed) "▶" else "▼",
            style = MaterialTheme.typography.labelMedium,
            color = palette.tertiary,
        )
        Text(group, style = MaterialTheme.typography.titleSmall, color = palette.ink)
        Text(
            "$itemCount 项",
            style = MaterialTheme.typography.labelSmall,
            color = palette.tertiary,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 条目重排控制行：上移 / 下移 / 置顶 / 置底。 */
@Composable
fun EditorReorderControls(
    index: Int,
    total: Int,
    modifier: Modifier = Modifier,
    onMove: (Int, Int) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("⇈", modifier = Modifier.clickable(enabled = index > 0) { onMove(index, 0) }.padding(4.dp), color = if (index > 0) palette.ink else palette.hairline)
        Text("↑", modifier = Modifier.clickable(enabled = index > 0) { onMove(index, index - 1) }.padding(4.dp), color = if (index > 0) palette.ink else palette.hairline)
        Text("↓", modifier = Modifier.clickable(enabled = index < total - 1) { onMove(index, index + 1) }.padding(4.dp), color = if (index < total - 1) palette.ink else palette.hairline)
        Text("⇊", modifier = Modifier.clickable(enabled = index < total - 1) { onMove(index, total - 1) }.padding(4.dp), color = if (index < total - 1) palette.ink else palette.hairline)
    }
}

/** 分组指派对话框：为条目选择已有分组或输入新分组。 */
@Composable
fun EditorGroupAssignDialog(
    itemName: String,
    currentGroup: String,
    existingGroups: List<String>,
    onAssign: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var draft by remember { mutableStateOf(currentGroup) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("分组：" + itemName, style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (existingGroups.isNotEmpty()) {
                    Text("已有分组", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        existingGroups.take(3).forEach { g ->
                            SunkenChip(g, selected = g == currentGroup, onClick = { draft = g })
                        }
                    }
                }
                EditorialTextField(draft, { draft = it }, label = "分组名称", placeholder = EditorOrganizationHelpers.DEFAULT_GROUP)
            }
        },
        confirmButton = {
            TextButton(onClick = { onAssign(draft.trim().ifEmpty { EditorOrganizationHelpers.DEFAULT_GROUP }) }) {
                Text("确定", color = palette.ink, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = palette.secondary) } },
    )
}

/** 快照备份与回滚对话框：创建命名快照、浏览历史、一键回滚。 */
@Composable
fun EditorSnapshotDialog(
    controller: EditorToolboxController,
    currentPayloadJson: String,
    currentItemCount: Int,
    onRollback: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    var snapshotLabel by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("快照备份与回滚", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                statusText?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = palette.danger) }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    EditorialTextField(
                        snapshotLabel,
                        { snapshotLabel = it },
                        label = "快照名称",
                        placeholder = "例如：调整提示词顺序前",
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryOutlineButton("备份当前", onClick = {
                        scope.launch {
                            val ok = controller.createSnapshot(
                                label = snapshotLabel.trim().ifEmpty { "手动快照" },
                                payloadJson = currentPayloadJson,
                                itemCount = currentItemCount,
                            )
                            statusText = if (ok == null) "快照创建失败" else null
                            snapshotLabel = ""
                        }
                    })
                }

                HairlineDivider()
                Text(
                    "历史快照（每个目标最多保留 20 份，超出自动淘汰最旧）",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.secondary,
                )
                if (controller.snapshots.isEmpty()) {
                    Text("暂无快照", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                }
                controller.snapshots.forEach { snap ->
                    Column {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(snap.label, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                                Text(
                                    formatSnapshotTime(snap.createdAtEpochMs) + " · " + snap.itemCount + " 项",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.tertiary,
                                )
                            }
                            SecondaryOutlineButton("回滚", onClick = {
                                scope.launch {
                                    // 先自动备份当前状态，防止误回滚丢数据。
                                    controller.prepareRollback(currentPayloadJson, currentItemCount)
                                    onRollback(snap.payloadJson)
                                    onDismiss()
                                }
                            })
                            Text(
                                "删除",
                                modifier = Modifier.clickable { scope.launch { controller.deleteSnapshot(snap.id) } }.padding(6.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.danger,
                            )
                        }
                        HairlineDivider(insetStart = 16.dp)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭", color = palette.secondary) } },
    )
}

private fun formatSnapshotTime(epochMs: Long): String =
    runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
    }.getOrDefault("")

/**
 * 将当前列表重排应用到既有顺序（可逆、bounds 安全）。
 * 返回重排后的新列表；越界时原样返回。
 */
fun <T> applyEditorMove(list: List<T>, from: Int, to: Int): List<T> = EditorOrganizationHelpers.moveItem(list, from, to)
