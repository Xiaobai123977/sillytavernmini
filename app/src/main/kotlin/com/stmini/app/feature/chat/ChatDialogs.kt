package com.stmini.app.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.webview.ConsoleLogLevel
import com.stmini.app.webview.WebViewConsoleLogEntry
import com.stmini.app.webview.WebViewHostCoordinator
import com.stmini.core.engine.prompt.PromptSegmentSource
import com.stmini.core.engine.prompt.PromptSourceKind
import com.stmini.core.engine.worldinfo.WorldInfoActivationReason
import com.stmini.core.engine.worldinfo.WorldInfoTurnTraceSnapshot
import com.stmini.app.feature.settings.readXiaobaiUpdaterPrefs
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.engine.stscript.StscriptButtonsRequest
import com.stmini.core.engine.stscript.StscriptInputRequest
import com.stmini.core.engine.stscript.StscriptPopupRequest
import com.stmini.core.engine.stscript.StscriptPopupResult
import com.stmini.core.model.*
import com.stmini.core.runtime.xiaobaix.State2RebuildRecord
import com.stmini.core.runtime.xiaobaix.VareventEngine
import com.stmini.core.runtime.xiaobaix.XiaobaiState2Engine
import com.stmini.core.runtime.xiaobaix.XiaobaiState3Engine
import com.stmini.core.runtime.xiaobaix.XiaobaiStateDiff
import com.stmini.core.runtime.xiaobaix.XiaobaiStateService
import com.stmini.core.runtime.xiaobaix.XiaobaiVarResolver
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val prettyJson = Json { prettyPrint = true }

@Composable
internal fun SessionSwitcherDialog(
    sessions: List<ChatSessionSummary>,
    activeChatId: ChatId?,
    onSelect: (ChatId) -> Unit,
    onDelete: (ChatId) -> Unit,
    onNewChat: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var pendingDelete by remember { mutableStateOf<ChatSessionSummary?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("切换会话", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (sessions.isEmpty()) {
                    Text("还没有会话，前往角色页新建一个吧。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                }
                sessions.forEach { session ->
                    val selected = session.id == activeChatId
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(StminiShapes.Medium)
                            .background(if (selected) palette.surfaceSunk else palette.surface)
                            .clickable { onSelect(session.id) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                session.title.ifBlank { session.id.value },
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                                color = palette.ink,
                                maxLines = 1,
                            )
                            Text(
                                "${if (session.groupId != null) "群聊" else "单聊"} · ${session.messageCount} 条消息",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                            )
                        }
                        IconButton(onClick = { pendingDelete = session }, modifier = Modifier.size(32.dp)) {
                            Icon(StminiIcons.Trash, contentDescription = "删除会话", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onNewChat() }) {
                Text("新建会话", color = palette.ink, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = palette.secondary) }
        },
    )

    pendingDelete?.let { target ->
        ConfirmDeleteDialog(
            title = "删除会话？",
            message = "将删除「${target.title.ifBlank { target.id.value }}」及其消息与记忆检查点，无法撤销。",
            onConfirm = {
                val id = target.id
                pendingDelete = null
                onDelete(id)
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

@Composable
internal fun SessionResourcesDialog(
    container: StminiAppContainer,
    session: ChatSessionSnapshot,
    onSaved: (String) -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val personas by container.resourceFacade.personas.collectAsState()
    val worldbooks by container.resourceFacade.worldbooks.collectAsState()
    var selectedPersona by remember(session.summary.id) { mutableStateOf(session.activePersonaId) }
    val selectedBooks = remember(session.summary.id) { mutableStateListOf<WorldbookId>().apply { addAll(session.boundWorldbookIds) } }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("会话资源绑定", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("当前会话人设", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clip(StminiShapes.Small)
                            .background(if (selectedPersona == null) palette.surfaceSunk else palette.surface)
                            .clickable { selectedPersona = null }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selectedPersona == null, onClick = { selectedPersona = null })
                        Text("跟随默认人设", style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                    }
                    personas.forEach { persona ->
                        Row(
                            Modifier.fillMaxWidth().clip(StminiShapes.Small)
                                .background(if (selectedPersona == persona.id) palette.surfaceSunk else palette.surface)
                                .clickable { selectedPersona = persona.id }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selectedPersona == persona.id, onClick = { selectedPersona = persona.id })
                            Text(
                                persona.name + if (persona.isDefault) "（默认）" else "",
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.ink,
                            )
                        }
                    }
                }
                HairlineDivider()
                Text("绑定世界书（仅本会话生效）", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                if (worldbooks.isEmpty()) {
                    Text("暂无可用世界书", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                }
                worldbooks.forEach { wb ->
                    val checked = wb.id in selectedBooks
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            if (checked) selectedBooks.remove(wb.id) else selectedBooks.add(wb.id)
                        }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { if (it) selectedBooks.add(wb.id) else selectedBooks.remove(wb.id) })
                        Column(Modifier.weight(1f)) {
                            Text(wb.name, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                            Text("${wb.entryCount} 条目", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch {
                    val result = container.chatFacade.bindSessionResources(
                        chatId = session.summary.id,
                        baseRevision = session.summary.revision,
                        personaId = OptionalField.Explicit.ofNullablePersonaId(selectedPersona),
                        worldbookIds = OptionalField.Explicit.ofWorldbookIdList(selectedBooks.toList()),
                    )
                    when (result) {
                        is DomainResult.Ok -> { onSaved("已更新会话资源绑定"); onDismiss() }
                        is DomainResult.Err -> onError(result.error.message)
                    }
                }
            }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = palette.secondary) }
        },
    )
}

@Composable
internal fun PromptPreviewDialog(
    snapshot: PromptPreviewSnapshot,
    segmentSources: List<PromptSegmentSource> = emptyList(),
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("提示词预览", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "估算 Token：${snapshot.estimatedTokens} · 生效世界书：${snapshot.activeWorldbookIds.size} 本",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.secondary,
                )
                snapshot.itemized?.let { itemized ->
                    Box(
                        Modifier.fillMaxWidth().clip(StminiShapes.Small).background(palette.surfaceSunk).padding(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("逐项 Token 明细", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                            Text(
                                "${itemized.tokenizerFamily}${if (itemized.usedExactBpe) " · Exact BPE" else " · Subword"} · 模型 ${itemized.modelId.ifBlank { "(默认)" }}",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                            )
                            Text(
                                "总计 ${itemized.totalTokens} / 预算 ${itemized.availableBudget} · " +
                                    (if (itemized.overflowTokens > 0) "超出 ${itemized.overflowTokens}" else "剩余 ${itemized.remainingTokens}") +
                                    " · 裁剪 ${itemized.trimmedHistoryMessages} 条历史 · 上下文 ${itemized.contextLimit} / 回复预留 ${itemized.maxResponseTokens}",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.secondary,
                            )
                            itemized.categoryTotals.forEach { total ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(total.category, style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                                    Text(
                                        "${total.tokenCount} · ${String.format(java.util.Locale.US, "%.1f", total.percentage)}%",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.ink,
                                    )
                                }
                            }
                            if (itemized.items.isNotEmpty()) {
                                HairlineDivider()
                                itemized.items.forEach { item ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            item.name.ifBlank { item.id },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.secondary,
                                            maxLines = 1,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            "${item.category} · ${item.role} · ${item.tokenCount}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.ink,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (segmentSources.isNotEmpty()) {
                    Text("提示词来源明细（${segmentSources.size} 段）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    segmentSources.forEach { source ->
                        Box(
                            Modifier.fillMaxWidth().clip(StminiShapes.Small).background(palette.surfaceSunk).padding(10.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    PromptSourceBadge(source)
                                    Text("${source.role} · ${source.tokens} 词元", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                                }
                                if (source.detail.isNotBlank()) {
                                    Text(source.detail, style = MaterialTheme.typography.labelSmall, color = palette.tertiary, maxLines = 1)
                                }
                            }
                        }
                    }
                }
                Text("系统段（${snapshot.systemMessages.size}）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                snapshot.systemMessages.forEach { msg ->
                    Box(
                        Modifier.fillMaxWidth().clip(StminiShapes.Small).background(palette.surfaceSunk).padding(10.dp),
                    ) {
                        Text(msg.content.ifBlank { "（空）" }, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.ink)
                    }
                }
                Text("对话段（${snapshot.conversationMessages.size}）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                snapshot.conversationMessages.forEach { msg ->
                    Box(
                        Modifier.fillMaxWidth().clip(StminiShapes.Small).background(palette.surfaceSunk).padding(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("${msg.role}${msg.name?.let { " · $it" }.orEmpty()}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            Text(msg.content.ifBlank { "（空）" }, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
    )
}

/** Human-readable Chinese label for an activation reason. */
private fun reasonLabelZh(reason: WorldInfoActivationReason): String = when (reason) {
    WorldInfoActivationReason.CONSTANT -> "常驻激活"
    WorldInfoActivationReason.STICKY -> "粘滞激活"
    WorldInfoActivationReason.KEYWORD -> "关键词命中"
    WorldInfoActivationReason.DECORATOR -> "装饰器激活"
    WorldInfoActivationReason.RECURSION -> "递归激活"
}

/** Source badge for one assembled prompt segment. */
@Composable
private fun PromptSourceBadge(source: PromptSegmentSource) {
    val palette = StminiThemeTokens.palette
    val bg = when (source.sourceKind) {
        PromptSourceKind.WORLDBOOK -> palette.clay.copy(alpha = 0.18f)
        PromptSourceKind.AUTHORS_NOTE -> palette.secondary.copy(alpha = 0.18f)
        PromptSourceKind.INJECTION, PromptSourceKind.MEMORY -> palette.clay.copy(alpha = 0.10f)
        else -> palette.surfaceSunk
    }
    Text(
        "${source.sourceKind.labelZh} · ${source.sourceLabel}",
        style = MaterialTheme.typography.labelSmall,
        color = palette.ink,
        modifier = Modifier.clip(StminiShapes.Pill).background(bg).padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/** Last-turn World Info activation tracer with badge count, matched keys, reason and token cost. */
@Composable
internal fun WorldInfoTracerDialog(
    snapshot: WorldInfoTurnTraceSnapshot?,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val traces = snapshot?.traces.orEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("世界书激活追踪", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "本轮激活 ${traces.size} 条",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        modifier = Modifier.clip(StminiShapes.Pill).background(palette.clay.copy(alpha = 0.18f)).padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                    snapshot?.let {
                        Text("提示词总计 ${it.totalTokens} 词元 · 世界书 ${it.worldbookNames.size} 本", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                }
                if (traces.isEmpty()) {
                    EmptyStateCard(title = "上一轮未激活世界书条目", subtitle = "发送一条消息后，这里会显示命中原因与关键词")
                } else {
                    traces.forEachIndexed { index, trace ->
                        val keys = (trace.matchedPrimaryKeys + trace.matchedSecondaryKeys + trace.matchedAdditionalKeys).distinct()
                        Box(
                            Modifier.fillMaxWidth().clip(StminiShapes.Small).background(palette.surfaceSunk).padding(12.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("${index + 1}. ${trace.comment.ifBlank { trace.uid }}", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = palette.ink, modifier = Modifier.weight(1f))
                                    Text("${trace.estimatedTokens} 词元", style = MaterialTheme.typography.labelSmall, color = palette.clay)
                                }
                                Text("编号 ${trace.uid} · ${reasonLabelZh(trace.reason)}", style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                                if (keys.isNotEmpty()) Text("命中关键词：${keys.joinToString("、")}", style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                                Text(
                                    "递归层级 ${trace.recursionDepth} · 扫描轮次 ${trace.scanPass} · ${trace.position.name} · 深度 ${trace.depth} · ${trace.role}" +
                                        (if (trace.ignoreBudget) " · 忽略预算" else ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.tertiary,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭", color = palette.ink, fontWeight = FontWeight.SemiBold) } },
    )
}

/** Bounded iframe console log viewer with severity filter, floor/chat filter, copy and clear. */
@Composable
internal fun IframeConsoleLogDialog(
    coordinator: WebViewHostCoordinator,
    activeChatId: ChatId?,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val context = LocalContext.current
    val allLogs by coordinator.consoleLogs.collectAsState()
    var levelFilter by remember { mutableStateOf("全部") }
    var chatFilter by remember { mutableStateOf(activeChatId?.value.orEmpty()) }
    var floorFilter by remember { mutableStateOf("") }
    val levels = listOf("全部", "错误", "警告", "日志")
    val filtered = remember(allLogs, levelFilter, chatFilter, floorFilter) {
        allLogs.filter { entry ->
            val levelOk = when (levelFilter) {
                "错误" -> entry.level == ConsoleLogLevel.ERROR
                "警告" -> entry.level == ConsoleLogLevel.WARN
                "日志" -> entry.level != ConsoleLogLevel.ERROR && entry.level != ConsoleLogLevel.WARN
                else -> true
            }
            val chatOk = chatFilter.isBlank() || entry.chatId?.value == chatFilter
            val floorOk = floorFilter.isBlank() || entry.floorId.contains(floorFilter, ignoreCase = true)
            levelOk && chatOk && floorOk
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("卡片运行日志", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("共 ${allLogs.size} 条 · 当前显示 ${filtered.size} 条（最多保留 500 条）", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                SunkenSegmentedBar(items = levels, selectedIndex = levels.indexOf(levelFilter).coerceAtLeast(0), onSelect = { levelFilter = levels[it] })
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    EditorialTextField(chatFilter, { chatFilter = it }, placeholder = "按会话编号筛选", modifier = Modifier.weight(1f))
                    EditorialTextField(floorFilter, { floorFilter = it }, placeholder = "按楼层筛选", modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton("复制日志", onClick = {
                        val text = filtered.joinToString("\n") { entry ->
                            "[${entry.level.name}] ${entry.frameId}/${entry.floorId} ${entry.message}"
                        }
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        if (text.isNotBlank() && clipboard != null) {
                            clipboard.setPrimaryClip(ClipData.newPlainText("卡片运行日志", text))
                            Toast.makeText(context, "已复制 ${filtered.size} 条日志", Toast.LENGTH_SHORT).show()
                        }
                    })
                    SecondaryOutlineButton("清空日志", onClick = {
                        coordinator.consoleLogBuffer.clearAll()
                        Toast.makeText(context, "已清空日志", Toast.LENGTH_SHORT).show()
                    })
                }
                if (filtered.isEmpty()) {
                    EmptyStateCard(title = "暂无运行日志", subtitle = "卡片控制台输出与报错会显示在这里")
                } else {
                    filtered.forEach { entry -> LogEntryCard(entry) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭", color = palette.ink, fontWeight = FontWeight.SemiBold) } },
    )
}

@Composable
private fun LogEntryCard(entry: WebViewConsoleLogEntry) {
    val palette = StminiThemeTokens.palette
    val color = when (entry.level) {
        ConsoleLogLevel.ERROR -> palette.danger
        ConsoleLogLevel.WARN -> palette.clay
        else -> palette.secondary
    }
    Box(Modifier.fillMaxWidth().clip(StminiShapes.Small).background(palette.surfaceSunk).padding(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "${entry.level.name} · ${entry.floorId.ifBlank { "宿主" }} · ${entry.frameId.take(16)}",
                style = MaterialTheme.typography.labelSmall,
                color = color,
            )
            Text(entry.message, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.ink)
            if (entry.source != null) {
                Text("${entry.source}:${entry.line ?: 0}:${entry.column ?: 0}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
            }
        }
    }
}
@Composable
internal fun ScopedVariablesDialog(
    container: StminiAppContainer,
    session: ChatSessionSnapshot?,
    initialScopeKind: VariableScopeKind = VariableScopeKind.CHAT,
    initialMessage: ChatMessage? = null,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val availableKinds = remember(session?.summary?.id, initialMessage?.id) {
        buildList {
            add(VariableScopeKind.GLOBAL)
            if (session?.summary?.characterId != null) add(VariableScopeKind.CHARACTER)
            if (session != null) add(VariableScopeKind.CHAT)
            if (session != null && initialMessage != null) add(VariableScopeKind.MESSAGE)
            if (container.resourceFacade.activePresetId.value != null) add(VariableScopeKind.PRESET)
        }
    }
    var selectedKind by remember(initialScopeKind, initialMessage?.id) {
        mutableStateOf(if (initialScopeKind in availableKinds) initialScopeKind else availableKinds.first())
    }
    var editorText by remember { mutableStateOf("{}") }
    var loadedEpoch by remember { mutableStateOf(0L) }
    var loadedRevision by remember { mutableStateOf(0L) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var panelTab by remember { mutableStateOf(0) }
    var panelStatus by remember { mutableStateOf<String?>(null) }
    var state2CheckpointLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var state3CheckpointLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var latestState2CheckpointId by remember { mutableStateOf<String?>(null) }
    var rebuildInitial by remember { mutableStateOf("{\"hp\":100}") }
    var rebuildRecords by remember { mutableStateOf("[{\"messageId\":\"m1\",\"text\":\"<state2>\\nadd hp -10\\n</state2>\"}]") }
    var rebuildOutput by remember { mutableStateOf("") }
    var diffBefore by remember { mutableStateOf("{\"hp\":100}") }
    var diffAfter by remember { mutableStateOf("{\"hp\":80,\"mood\":\"紧张\"}") }
    var diffOutput by remember { mutableStateOf("") }
    var vareventSource by remember { mutableStateOf("<varevent>\n[event.1]\ndisplay: 你好\n</varevent>") }
    var vareventValues by remember { mutableStateOf("{}") }
    var vareventOutput by remember { mutableStateOf("") }
    val engine2 = remember { XiaobaiState2Engine(container.xiaobaiStateService) }
    val engine3 = remember { XiaobaiState3Engine(container.xiaobaiStateService) }
    val vareventEngine = remember { VareventEngine() }
    val runtimeState by container.extensionFacade.runtimeState.collectAsState()
    val updaterPrefs = remember(runtimeState.settings) { readXiaobaiUpdaterPrefs(runtimeState.settings) }
    val chatScope = session?.let { ScopeKey.of(VariableScopeKind.CHAT, chatId = it.summary.id) }

    fun buildScopeKey(kind: VariableScopeKind): ScopeKey? = when (kind) {
        VariableScopeKind.GLOBAL -> ScopeKey.of(VariableScopeKind.GLOBAL, scopeId = "global")
        VariableScopeKind.CHARACTER -> session?.summary?.characterId?.let { ScopeKey.of(VariableScopeKind.CHARACTER, characterId = it) }
        VariableScopeKind.CHAT -> session?.summary?.id?.let { ScopeKey.of(VariableScopeKind.CHAT, chatId = it) }
        VariableScopeKind.MESSAGE -> if (session != null && initialMessage != null) {
            ScopeKey.of(VariableScopeKind.MESSAGE, chatId = session.summary.id, messageId = initialMessage.id, swipeId = initialMessage.activeSwipeIndex.toString())
        } else null
        VariableScopeKind.PRESET -> container.resourceFacade.activePresetId.value?.let { ScopeKey.of(VariableScopeKind.PRESET, presetId = it) }
        else -> null
    }

    LaunchedEffect(selectedKind, session?.summary?.id, initialMessage?.id, initialMessage?.activeSwipeIndex) {
        val key = buildScopeKey(selectedKind) ?: return@LaunchedEffect
        val epoch = container.scopedVariableRepository.activeEpochFor(key)
        loadedEpoch = epoch
        when (val read = container.scopedVariableRepository.read(key, epoch)) {
            is DomainResult.Ok -> {
                loadedRevision = read.value.revision
                loadedEpoch = read.value.scopeEpoch
                editorText = runCatching { prettyJson.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), read.value.data.root) }
                    .getOrDefault(read.value.data.root.toString())
                statusMessage = "rev $loadedRevision · epoch $loadedEpoch"
                isError = false
            }
            is DomainResult.Err -> {
                statusMessage = read.error.message
                isError = true
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = {
            Text(
                if (selectedKind == VariableScopeKind.MESSAGE && initialMessage != null)
                    "楼层变量 · 候选 #${initialMessage.activeSwipeIndex + 1}"
                else "快捷变量",
                style = MaterialTheme.typography.headlineSmall,
                color = palette.ink,
            )
        },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SunkenSegmentedBar(
                    items = listOf("变量编辑", "状态检查点", "重建与差异", "事件测试"),
                    selectedIndex = panelTab,
                    onSelect = { panelTab = it },
                )
                if (panelTab == 0) {
                SunkenSegmentedBar(
                    items = availableKinds.map {
                        when (it) {
                            VariableScopeKind.GLOBAL -> "全局"
                            VariableScopeKind.CHARACTER -> "角色"
                            VariableScopeKind.CHAT -> "聊天"
                            VariableScopeKind.MESSAGE -> "楼层"
                            VariableScopeKind.PRESET -> "预设"
                            else -> it.name
                        }
                    },
                    selectedIndex = availableKinds.indexOf(selectedKind).coerceAtLeast(0),
                    onSelect = { idx -> selectedKind = availableKinds[idx] },
                )
                EditorialTextField(
                    value = editorText,
                    onValueChange = { editorText = it },
                    label = "JSON 文档",
                    singleLine = false,
                    minLines = 6,
                    maxLines = 14,
                )
                statusMessage?.let { StatusBanner(it, isError = isError) }
                } else if (panelTab == 1) {
                    val scopeKey = chatScope
                    if (scopeKey == null) {
                        Text("当前没有打开的聊天会话", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SecondaryOutlineButton("读取状态检查点", onClick = {
                                scope.launch {
                                    panelStatus = null
                                    val epoch = container.scopedVariableRepository.activeEpochFor(scopeKey)
                                    val chatId = session?.summary?.id?.value.orEmpty()
                                    when (val r = container.xiaobaiStateService.listCheckpoints(scopeKey, epoch, XiaobaiStateService.STATE2_NAMESPACE, chatId)) {
                                        is DomainResult.Ok -> {
                                            state2CheckpointLines = r.value.map { cp ->
                                                "状态 2 · 消息 " + ((cp["messageId"] as? JsonPrimitive)?.contentOrNull ?: "") +
                                                    " · 候选 #" + ((cp["swipeId"] as? JsonPrimitive)?.contentOrNull ?: "0") +
                                                    " · 楼层 " + ((cp["floor"] as? JsonPrimitive)?.contentOrNull ?: "-1")
                                            }
                                            latestState2CheckpointId = (r.value.lastOrNull()?.get("id") as? JsonPrimitive)?.contentOrNull
                                        }
                                        is DomainResult.Err -> panelStatus = r.error.message
                                    }
                                    when (val r = container.xiaobaiStateService.listCheckpoints(scopeKey, epoch, XiaobaiStateService.STATE3_NAMESPACE, chatId)) {
                                        is DomainResult.Ok -> {
                                            state3CheckpointLines = r.value.map { cp ->
                                                "状态 3 · 消息 " + ((cp["messageId"] as? JsonPrimitive)?.contentOrNull ?: "") +
                                                    " · 候选 #" + ((cp["swipeId"] as? JsonPrimitive)?.contentOrNull ?: "0")
                                            }
                                        }
                                        is DomainResult.Err -> panelStatus = r.error.message
                                    }
                                }
                            })
                            SecondaryOutlineButton("回滚到最新状态 2 检查点", onClick = {
                                val checkpointId = latestState2CheckpointId
                                if (checkpointId.isNullOrBlank()) {
                                    panelStatus = "请先读取状态 2 检查点"
                                } else {
                                    scope.launch {
                                        val epoch = container.scopedVariableRepository.activeEpochFor(scopeKey)
                                        when (val r = engine2.rollbackToCheckpoint(scopeKey, epoch, checkpointId)) {
                                            is DomainResult.Err -> panelStatus = r.error.message
                                            is DomainResult.Ok -> panelStatus = "已回滚状态 2 到检查点 " + checkpointId
                                        }
                                    }
                                }
                            })
                        }
                        Spacer(Modifier.height(4.dp))
                        if (state2CheckpointLines.isEmpty() && state3CheckpointLines.isEmpty()) {
                            Text("暂无状态检查点，读取后将在此显示。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        }
                        state2CheckpointLines.forEach { line -> Text(line, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary) }
                        state3CheckpointLines.forEach { line -> Text(line, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary) }
                        panelStatus?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = palette.tertiary) }
                    }
                } else if (panelTab == 2) {
                    Text("状态 2 重建预览", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    EditorialTextField(rebuildInitial, { rebuildInitial = it }, label = "初始状态 JSON", singleLine = false, minLines = 2, maxLines = 5)
                    EditorialTextField(rebuildRecords, { rebuildRecords = it }, label = "历史消息 JSON", singleLine = false, minLines = 3, maxLines = 7)
                    SecondaryOutlineButton("生成重建预览", onClick = {
                        val initial = runCatching { Json.parseToJsonElement(rebuildInitial.trim()) as? JsonObject }.getOrNull()
                        val arr = runCatching { Json.parseToJsonElement(rebuildRecords.trim()) as? JsonArray }.getOrNull()
                        if (initial == null || arr == null) {
                            panelStatus = "重建输入 JSON 格式无效"
                        } else {
                            val records = arr.mapIndexedNotNull { index, item ->
                                when (item) {
                                    is JsonObject -> State2RebuildRecord(
                                        messageId = (item["messageId"] as? JsonPrimitive)?.contentOrNull ?: ("message-" + index),
                                        swipeId = (item["swipeId"] as? JsonPrimitive)?.contentOrNull ?: "0",
                                        text = (item["text"] as? JsonPrimitive)?.contentOrNull ?: "",
                                    )
                                    is JsonPrimitive -> State2RebuildRecord(messageId = "message-" + index, text = item.content)
                                    else -> null
                                }
                            }
                            when (val r = engine2.previewRebuild(initial, emptyList(), records)) {
                                is DomainResult.Err -> rebuildOutput = "错误：" + r.error.message
                                is DomainResult.Ok -> {
                                    val p = r.value
                                    val lines = mutableListOf<String>()
                                    lines += "变更 " + p.diffs.size + " 项"
                                    p.diffs.forEach { lines += XiaobaiStateDiff.describe(it) }
                                    p.diagnostics.forEach { lines += "提示：" + it }
                                    lines += "预览结果：" + p.after.toString()
                                    rebuildOutput = lines.joinToString("\n")
                                }
                            }
                        }
                    })
                    if (rebuildOutput.isNotBlank()) {
                        Text(rebuildOutput, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
                    }
                    HairlineDivider()
                    Text("字段差异预览", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Text("应用前预览差异：" + (if (updaterPrefs.showDiffBeforeApply) "开" else "关") + " · 检查点上限 " + updaterPrefs.checkpointLimit, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    EditorialTextField(diffBefore, { diffBefore = it }, label = "更新前 JSON", singleLine = false, minLines = 2, maxLines = 5)
                    EditorialTextField(diffAfter, { diffAfter = it }, label = "更新后 JSON", singleLine = false, minLines = 2, maxLines = 5)
                    SecondaryOutlineButton("计算字段差异", onClick = {
                        val before = runCatching { Json.parseToJsonElement(diffBefore.trim()) }.getOrNull()
                        val after = runCatching { Json.parseToJsonElement(diffAfter.trim()) }.getOrNull()
                        if (before == null || after == null) {
                            diffOutput = "请输入合法的更新前后 JSON"
                        } else {
                            val diffs = XiaobaiStateDiff.compute(before, after)
                            diffOutput = if (diffs.isEmpty()) "没有字段变化" else diffs.joinToString("\n") { XiaobaiStateDiff.describe(it) }
                        }
                    })
                    if (diffOutput.isNotBlank()) {
                        Text(diffOutput, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
                    }
                } else {
                    Text("事件试运行（不写入真实状态）", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    EditorialTextField(vareventSource, { vareventSource = it }, label = "事件区块文本（<varevent>…）", singleLine = false, minLines = 4, maxLines = 9)
                    EditorialTextField(vareventValues, { vareventValues = it }, label = "变量取值 JSON", singleLine = false, minLines = 2, maxLines = 5)
                    SecondaryOutlineButton("试运行事件", onClick = {
                        val values = runCatching { Json.parseToJsonElement(vareventValues.ifBlank { "{}" }) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
                        when (val r = vareventEngine.dryRun(vareventSource) { path -> XiaobaiVarResolver.resolveInRoot(values, path) }) {
                            is DomainResult.Err -> vareventOutput = "错误：" + r.error.message
                            is DomainResult.Ok -> {
                                val d = r.value
                                val lines = mutableListOf<String>()
                                lines += "命中事件：" + d.winners.size + " 个"
                                d.winners.forEach { w -> lines += "[" + w.event.id + "] " + (w.display ?: "（无显示文本）") }
                                d.actions.forEach { a -> lines += "动作：" + a.kind + (a.path?.let { " " + it } ?: "") + (a.value.takeIf { it.isNotBlank() }?.let { " = " + it } ?: "") }
                                d.diagnostics.forEach { lines += "提示：" + it }
                                vareventOutput = lines.joinToString("\n")
                            }
                        }
                    })
                    if (vareventOutput.isNotBlank()) {
                        Text(vareventOutput, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
                    }
                }
            }
        },
        confirmButton = {
            if (panelTab != 0) {
                TextButton(onClick = onDismiss) { Text("完成", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            } else {
            TextButton(onClick = {
                scope.launch {
                    val key = buildScopeKey(selectedKind) ?: return@launch
                    val parsed = runCatching { RawJsonDocument.fromJsonString(editorText) }.getOrElse {
                        statusMessage = "JSON 格式无效：${it.message}"
                        isError = true
                        return@launch
                    }
                    when (val write = container.scopedVariableRepository.write(key, loadedEpoch, loadedRevision, parsed)) {
                        is DomainResult.Err -> {
                            statusMessage = write.error.message
                            isError = true
                        }
                        is DomainResult.Ok -> when (val commit = write.value) {
                            is VariableCommitResult.Committed -> {
                                loadedRevision = commit.snapshot.revision
                                loadedEpoch = commit.snapshot.scopeEpoch
                                statusMessage = "已保存（rev $loadedRevision）"
                                isError = false
                            }
                            is VariableCommitResult.Conflict -> {
                                loadedRevision = commit.current.revision
                                statusMessage = "并发冲突：远端已更新到 rev ${commit.current.revision}，请刷新后重试"
                                isError = true
                            }
                            is VariableCommitResult.ExpiredEpoch -> {
                                statusMessage = "作用域 Epoch 已过期（当前 ${commit.currentEpoch}），请重新打开弹窗"
                                isError = true
                            }
                        }
                    }
                }
            }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            }
        },
        dismissButton = {
            if (panelTab == 0) {
                TextButton(onClick = onDismiss) { Text("关闭", color = palette.secondary) }
            }
        },
    )
}


@Composable
internal fun AuthorsNoteDialog(
    session: ChatSessionSnapshot?,
    config: AuthorsNoteConfig?,
    hasChatOverride: Boolean = false,
    onSave: (AuthorsNoteConfig) -> Unit,
    onClearOverride: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val key = session?.summary?.id
    var prompt by remember(key, config) { mutableStateOf(config?.prompt.orEmpty()) }
    var position by remember(key, config) { mutableStateOf(config?.position ?: AuthorsNotePosition.IN_CHAT) }
    var role by remember(key, config) { mutableStateOf(config?.normalizedRole ?: "system") }
    var depthText by remember(key, config) { mutableStateOf((config?.depth ?: 4).toString()) }
    var intervalText by remember(key, config) { mutableStateOf((config?.interval ?: 1).toString()) }
    var enabled by remember(key, config) { mutableStateOf(config?.enabled ?: true) }
    var error by remember { mutableStateOf<String?>(null) }
    val positions = remember { listOf(AuthorsNotePosition.AFTER_SCENARIO, AuthorsNotePosition.IN_CHAT, AuthorsNotePosition.BEFORE_SCENARIO) }
    val roles = remember { listOf("system", "user", "assistant") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("Author's Note", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "优先级：单聊覆盖 > 角色卡 depth_prompt > 全局默认" + if (hasChatOverride) "（当前使用单聊覆盖）" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("启用 Author's Note", style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                EditorialTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = "提示词（支持宏与 EJS 模板）",
                    singleLine = false,
                    minLines = 3,
                    maxLines = 8,
                )
                Text("插入位置", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                SunkenSegmentedBar(
                    items = listOf("场景后", "聊天中", "场景前"),
                    selectedIndex = positions.indexOf(position).coerceAtLeast(0),
                    onSelect = { position = positions[it] },
                )
                Text("角色", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                SunkenSegmentedBar(
                    items = roles,
                    selectedIndex = roles.indexOf(role).coerceAtLeast(0),
                    onSelect = { role = roles[it] },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(
                        value = depthText,
                        onValueChange = { depthText = it.filter(Char::isDigit) },
                        modifier = Modifier.weight(1f),
                        label = "深度（聊天中）",
                    )
                    EditorialTextField(
                        value = intervalText,
                        onValueChange = { intervalText = it.filter(Char::isDigit) },
                        modifier = Modifier.weight(1f),
                        label = "间隔（0=关闭）",
                    )
                }
                Text(
                    "深度 0 紧贴最后一条消息；间隔 1 每轮触发，N 表示每 N 条用户消息触发一次。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )
                error?.let { StatusBanner(it, isError = true) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val depth = depthText.toIntOrNull()
                val interval = intervalText.toIntOrNull()
                if (depth == null || interval == null) {
                    error = "深度与间隔必须是非负整数"
                    return@TextButton
                }
                onSave(
                    AuthorsNoteConfig(
                        prompt = prompt,
                        position = position,
                        depth = depth.coerceAtLeast(0),
                        role = role,
                        interval = interval.coerceAtLeast(0),
                        enabled = enabled,
                    ),
                )
            }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (hasChatOverride && onClearOverride != null) {
                    TextButton(onClick = onClearOverride) { Text("恢复默认", color = palette.secondary) }
                }
                TextButton(onClick = onDismiss) { Text("取消", color = palette.secondary) }
            }
        },
    )
}

/**
 * Hosts native STscript interaction prompts (/input, /popup, /buttons) and
 * lightweight /echo toasts for a ChatViewModel. Safe to place in any chat screen Root Box.
 */
@Composable
internal fun StscriptInteractionHost(viewModel: ChatViewModel) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(state.scriptNotice) {
        val notice = state.scriptNotice ?: return@LaunchedEffect
        Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
        viewModel.dismissScriptNotice()
    }
    val prompt = state.scriptPrompt
    if (prompt != null) {
        when (prompt) {
            is StscriptUiPrompt.Input -> StscriptInputDialog(prompt.request) { viewModel.answerScriptInput(it) }
            is StscriptUiPrompt.Popup -> StscriptPopupDialog(prompt.request) { viewModel.answerScriptPopup(it) }
            is StscriptUiPrompt.Buttons -> StscriptButtonsDialog(prompt.request) { viewModel.answerScriptButtons(it) }
        }
    }
}

@Composable
private fun StscriptInputDialog(request: StscriptInputRequest, onAnswer: (String?) -> Unit) {
    val palette = StminiThemeTokens.palette
    var text by remember(request) { mutableStateOf(request.defaultValue) }
    AlertDialog(
        onDismissRequest = { onAnswer(null) },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text(request.prompt.ifBlank { "输入" }, style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EditorialTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = request.placeholder ?: "输入内容",
                    singleLine = request.rows <= 1,
                    minLines = request.rows.coerceIn(1, 8),
                    maxLines = request.rows.coerceIn(1, 12),
                )
                request.tooltip?.let { tooltip ->
                    Text(tooltip, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAnswer(text) }) {
                Text(request.okButton.ifBlank { "OK" }, color = palette.ink, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(null) }) { Text("取消", color = palette.secondary) }
        },
    )
}

@Composable
private fun StscriptPopupDialog(request: StscriptPopupRequest, onAnswer: (StscriptPopupResult) -> Unit) {
    val palette = StminiThemeTokens.palette
    AlertDialog(
        onDismissRequest = { onAnswer(StscriptPopupResult.CANCELLED) },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = {
            Text(request.header?.takeIf { it.isNotBlank() } ?: "提示", style = MaterialTheme.typography.headlineSmall, color = palette.ink)
        },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(request.message, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                request.tooltip?.let { tooltip ->
                    Text(tooltip, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAnswer(StscriptPopupResult.CONFIRMED) }) {
                Text(request.okButton.ifBlank { "OK" }, color = palette.ink, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(StscriptPopupResult.CANCELLED) }) {
                Text(request.cancelButton?.takeIf { it.isNotBlank() } ?: "取消", color = palette.secondary)
            }
        },
    )
}

@Composable
private fun StscriptButtonsDialog(request: StscriptButtonsRequest, onAnswer: (List<String>?) -> Unit) {
    val palette = StminiThemeTokens.palette
    val selected = remember(request) { mutableStateListOf<String>() }
    AlertDialog(
        onDismissRequest = { onAnswer(if (request.multiple) selected.toList() else null) },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("请选择", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (request.message.isNotBlank()) {
                    Text(request.message, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                }
                request.labels.forEach { label ->
                    val isSelected = label.text in selected
                    TextButton(
                        onClick = {
                            if (request.multiple) {
                                if (isSelected) selected.remove(label.text) else selected.add(label.text)
                            } else {
                                onAnswer(listOf(label.text))
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            (if (request.multiple && isSelected) "✓ " else "") + label.text +
                                (label.tooltip?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                            color = if (isSelected) palette.ink else palette.secondary,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (request.multiple) {
                TextButton(onClick = { onAnswer(selected.toList()) }) {
                    Text("确定", color = palette.ink, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(if (request.multiple) emptyList() else null) }) {
                Text("取消", color = palette.secondary)
            }
        },
    )
}
