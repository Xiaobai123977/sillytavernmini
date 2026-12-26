package com.stmini.app.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import com.stmini.core.runtime.tavernhelper.TavernAudioState
import com.stmini.core.runtime.xiaobaix.tasks.DetectedMessageTemplate
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplate
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplateEngine
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplateKind
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplateScope
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTask
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTaskFloorType
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTaskScope
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTaskTrigger
import kotlinx.coroutines.launch

internal enum class XiaobaiToolsDialog { TASKS, TEMPLATES, AUDIO_PREVIEW }

data class XiaobaiAudioQuickState(
    val speechSummary: String,
    val bgmSummary: String,
    val speechReady: Boolean,
    val speechLoading: Boolean,
    val speechPlaying: Boolean,
    val bgmPlaying: Boolean,
    val bgmTitle: String,
    val bgmTrackCount: Int,
)

internal fun describeSpeechPlaybackState(state: SpeechPlaybackState, config: SpeechConfig?): String {
    val engine = when (config?.engine) {
        TtsEngineKind.SYSTEM -> "系统 TTS"
        TtsEngineKind.EDGE_TTS -> "Edge 免费语音"
        TtsEngineKind.OPENAI_COMPATIBLE -> "兼容语音接口"
        TtsEngineKind.ELEVENLABS -> "ElevenLabs"
        TtsEngineKind.AZURE_TTS -> "Azure 语音"
        null -> "未加载语音配置"
    }
    val readiness = when {
        config == null -> "未加载"
        config.ready -> "就绪"
        else -> "未配置端点"
    }
    val status = when {
        state.loading -> "正在合成语音…"
        state.playing -> "正在播放朗读"
        !state.errorMessage.isNullOrBlank() -> "朗读失败：" + state.errorMessage
        else -> "当前空闲"
    }
    return engine + " · " + readiness + " · " + status
}

internal fun describeBgmState(state: TavernAudioState): String {
    val title = state.title.ifBlank { "未播放曲目" }
    val status = when {
        state.playing -> "播放中"
        state.src.isNotBlank() -> "已暂停"
        else -> "已停止"
    }
    val sound = if (state.settings.muted) " · 静音" else " · 音量 " + state.settings.volume
    return status + " · " + title + " · 列表 " + state.playlist.size + " 首" + sound
}

internal fun buildXiaobaiAudioQuickState(
    speechState: SpeechPlaybackState,
    speechConfig: SpeechConfig?,
    bgmState: TavernAudioState,
): XiaobaiAudioQuickState = XiaobaiAudioQuickState(
    speechSummary = describeSpeechPlaybackState(speechState, speechConfig),
    bgmSummary = describeBgmState(bgmState),
    speechReady = speechConfig?.ready == true,
    speechLoading = speechState.loading,
    speechPlaying = speechState.playing,
    bgmPlaying = bgmState.playing,
    bgmTitle = bgmState.title,
    bgmTrackCount = bgmState.playlist.size,
)

internal fun formatTaskScheduleSummary(task: XiaobaiScheduledTask): String {
    val schedule = when (task.triggerType) {
        XiaobaiScheduledTaskTrigger.MANUAL -> "仅手动触发"
        XiaobaiScheduledTaskTrigger.ON_CHAT_CHANGED, XiaobaiScheduledTaskTrigger.ON_INIT ->
            task.triggerType.labelZh
        else -> task.triggerType.labelZh + " · 每 " + task.intervalTurns + " 个" + task.floorType.labelZh + (if (task.skipFirstTurn) " · 跳过首轮" else "")
    }
    val cap = task.maxRuns?.let { " · 上限 " + it + " 次" } ?: ""
    return schedule + cap + " · 已运行 " + task.runCount + " 次"
}

internal fun formatReplyProgressDuration(elapsedMs: Long): String {
    val seconds = elapsedMs.coerceAtLeast(0L) / 1000L
    return when {
        seconds < 60L -> seconds.toString() + " 秒"
        seconds < 3600L -> (seconds / 60L).toString() + " 分 " + (seconds % 60L) + " 秒"
        else -> (seconds / 3600L).toString() + " 时 " + ((seconds % 3600L) / 60L) + " 分"
    }
}

@Composable
private fun XiaobaiDialogFrame(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 660.dp),
            shape = StminiShapes.Large,
            color = palette.surface,
            border = BorderStroke(1.dp, palette.hairline),
            tonalElevation = 0.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(StminiIcons.Close, contentDescription = "关闭", tint = palette.secondary, modifier = Modifier.size(16.dp))
                    }
                }
                HairlineDivider()
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content,
                )
            }
        }
    }
}

@Composable
private fun XiaobaiSectionTitle(text: String, subtitle: String? = null) {
    val palette = StminiThemeTokens.palette
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
        if (!subtitle.isNullOrBlank()) {
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
        }
    }
}

@Composable
internal fun XiaobaiScheduledTasksDialog(
    viewModel: ChatViewModel,
    chatId: ChatId,
    characterId: CharacterId?,
    presetId: PresetId?,
    onDismiss: () -> Unit,
    onBanner: (String, Boolean) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val vmState by viewModel.state.collectAsState()
    var selectedScope by remember { mutableStateOf(XiaobaiScheduledTaskScope.GLOBAL) }
    val ownerId = when (selectedScope) {
        XiaobaiScheduledTaskScope.GLOBAL -> ""
        XiaobaiScheduledTaskScope.CHARACTER -> characterId?.value.orEmpty()
        XiaobaiScheduledTaskScope.PRESET -> presetId?.value.orEmpty()
    }
    val canManage = selectedScope == XiaobaiScheduledTaskScope.GLOBAL || ownerId.isNotBlank()
    var tasks by remember { mutableStateOf<List<XiaobaiScheduledTask>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeError by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<XiaobaiScheduledTask?>(null) }
    var creating by remember { mutableStateOf(false) }
    var jsonOpen by remember { mutableStateOf(false) }
    var jsonText by remember { mutableStateOf("") }
    var replaceOnImport by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<XiaobaiScheduledTask?>(null) }

    suspend fun reload() {
        if (!canManage) {
            tasks = emptyList()
            return
        }
        when (val result = viewModel.listXiaobaiScheduledTasks(selectedScope, ownerId)) {
            is DomainResult.Ok -> tasks = result.value
            is DomainResult.Err -> {
                notice = result.error.message
                noticeError = true
            }
        }
    }

    LaunchedEffect(selectedScope, ownerId) {
        notice = null
        noticeError = false
        editing = null
        creating = false
        pendingDelete = null
        jsonOpen = false
        jsonText = ""
        reload()
    }

    XiaobaiDialogFrame(title = "小白X · 循环任务", onDismiss = onDismiss) {
        val scopes = remember { XiaobaiScheduledTaskScope.values().toList() }
        SunkenSegmentedBar(
            items = scopes.map { it.labelZh },
            selectedIndex = scopes.indexOf(selectedScope).coerceAtLeast(0),
            onSelect = { selectedScope = scopes[it] },
        )
        if (!canManage) {
            Text(
                when (selectedScope) {
                    XiaobaiScheduledTaskScope.CHARACTER -> "当前会话没有绑定角色，无法管理角色循环任务。"
                    XiaobaiScheduledTaskScope.PRESET -> "当前没有启用预设，无法管理预设循环任务。"
                    else -> ""
                },
                style = MaterialTheme.typography.bodySmall,
                color = palette.tertiary,
            )
        }
        Text(
            "全局 → 预设 → 角色 顺序合并执行；任务仅保存在本地，不下载云端任务。",
            style = MaterialTheme.typography.labelSmall,
            color = palette.tertiary,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryOutlineButton(
                "新建任务",
                onClick = {
                    editing = null
                    creating = true
                },
                enabled = canManage,
                modifier = Modifier.weight(1f),
            )
            SecondaryOutlineButton(
                if (jsonOpen) "收起 JSON" else "JSON 导入/导出",
                onClick = { jsonOpen = !jsonOpen },
                enabled = canManage,
                modifier = Modifier.weight(1f),
            )
        }

        val currentNotice = notice ?: vmState.xiaobaiNotice
        currentNotice?.let { StatusBanner(it, isError = noticeError) }

        if (creating || editing != null) {
            val initial = editing ?: XiaobaiScheduledTask(scope = selectedScope, ownerId = ownerId, intervalTurns = 1)
            key(initial.id, initial.scope, initial.ownerId) {
                ScheduledTaskEditorForm(
                    initial = initial,
                    isNew = editing == null,
                    onCancel = {
                        editing = null
                        creating = false
                    },
                    onSave = { task ->
                        scope.launch {
                            when (val result = viewModel.saveXiaobaiScheduledTask(task)) {
                                is DomainResult.Ok -> {
                                    editing = null
                                    creating = false
                                    notice = "循环任务已保存"
                                    noticeError = false
                                    reload()
                                }
                                is DomainResult.Err -> {
                                    notice = result.error.message
                                    noticeError = true
                                }
                            }
                        }
                    },
                )
            }
        }

        if (jsonOpen && canManage) {
            EditorialCard(backgroundColor = palette.surfaceSunk) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(
                        value = jsonText,
                        onValueChange = { jsonText = it },
                        label = "任务 JSON",
                        singleLine = false,
                        minLines = 5,
                        maxLines = 10,
                        supportingText = "兼容 LittleWhiteBox 字段：interval / commands / triggerTiming / disabled",
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton(
                            "导出当前",
                            onClick = {
                                scope.launch {
                                    when (val result = viewModel.exportXiaobaiScheduledTasksJson(selectedScope, ownerId)) {
                                        is DomainResult.Ok -> {
                                            jsonText = result.value
                                            notice = "已导出当前作用域任务"
                                            noticeError = false
                                        }
                                        is DomainResult.Err -> {
                                            notice = result.error.message
                                            noticeError = true
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryOutlineButton(
                            "导入",
                            onClick = {
                                scope.launch {
                                    when (val result = viewModel.importXiaobaiScheduledTasksJson(selectedScope, ownerId, jsonText, replaceOnImport)) {
                                        is DomainResult.Ok -> {
                                            notice = "已导入 " + result.value.size + " 个任务"
                                            noticeError = false
                                            reload()
                                        }
                                        is DomainResult.Err -> {
                                            notice = result.error.message
                                            noticeError = true
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    EditorialSwitchRow(
                        "导入时替换当前列表",
                        checked = replaceOnImport,
                        onCheckedChange = { replaceOnImport = it },
                        subtitle = "关闭则按任务 ID 合并",
                    )
                }
            }
        }

        pendingDelete?.let { target ->
            EditorialCard(backgroundColor = palette.surfaceSunk) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("删除循环任务「" + target.name + "」？", style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton(
                            "确认删除",
                            onClick = {
                                scope.launch {
                                    val result = viewModel.deleteXiaobaiScheduledTask(target.scope, target.ownerId, target.id)
                                    pendingDelete = null
                                    if (result is DomainResult.Ok) {
                                        notice = "循环任务已删除"
                                        noticeError = false
                                        reload()
                                    } else if (result is DomainResult.Err) {
                                        notice = result.error.message
                                        noticeError = true
                                    }
                                }
                            },
                            destructive = true,
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryOutlineButton("取消", onClick = { pendingDelete = null }, modifier = Modifier.weight(1f))
                    }
                }
            }
        }

        XiaobaiSectionTitle(
            "任务列表",
            subtitle = if (tasks.isEmpty()) "当前作用域为空" else "共 " + tasks.size + " 个任务",
        )
        if (tasks.isEmpty() && canManage) {
            Text(
                "还没有循环任务，点击“新建任务”或导入 JSON。",
                style = MaterialTheme.typography.bodySmall,
                color = palette.tertiary,
            )
        }
        tasks.forEach { task ->
            EditorialCard(contentPadding = PaddingValues(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    EditorialSwitchRow(
                        title = task.name,
                        subtitle = formatTaskScheduleSummary(task),
                        checked = task.enabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                val result = viewModel.setXiaobaiScheduledTaskEnabled(task.scope, task.ownerId, task.id, enabled)
                                if (result is DomainResult.Err) {
                                    notice = result.error.message
                                    noticeError = true
                                }
                                reload()
                            }
                        },
                    )
                    if (task.commands.isNotBlank()) {
                        Text(
                            task.commands.trim().take(90),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SunkenChip(
                            text = "运行",
                            selected = false,
                            onClick = {
                                scope.launch {
                                    when (val result = viewModel.runXiaobaiScheduledTaskNow(task.scope, task.ownerId, task.id, chatId, characterId, presetId)) {
                                        is DomainResult.Ok -> {
                                            notice = viewModel.state.value.xiaobaiNotice ?: "任务已执行"
                                            noticeError = false
                                        }
                                        is DomainResult.Err -> {
                                            notice = result.error.message
                                            noticeError = true
                                        }
                                    }
                                    reload()
                                }
                            },
                        )
                        SunkenChip(text = "编辑", selected = false, onClick = { creating = false; editing = task })
                        SunkenChip(text = "删除", selected = false, onClick = { pendingDelete = task })
                        task.id.takeIf { it.isNotBlank() }?.let { id ->
                            Text(
                                "ID " + id.take(10),
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                                modifier = Modifier.align(Alignment.CenterVertically),
                            )
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryOutlineButton("关闭", onClick = onDismiss, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun ScheduledTaskEditorForm(
    initial: XiaobaiScheduledTask,
    isNew: Boolean,
    onCancel: () -> Unit,
    onSave: (XiaobaiScheduledTask) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var name by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.name) }
    var commands by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.commands) }
    var intervalText by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.intervalTurns.coerceAtLeast(1).toString()) }
    var maxRunsText by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.maxRuns?.toString().orEmpty()) }
    var orderText by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.order.toString()) }
    var enabled by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.enabled) }
    var skipFirst by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.skipFirstTurn) }
    var trigger by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.triggerType) }
    var floorType by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf(initial.floorType) }
    var error by remember(initial.id, initial.scope, initial.ownerId) { mutableStateOf<String?>(null) }

    EditorialCard(backgroundColor = palette.surfaceSunk) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            XiaobaiSectionTitle(if (isNew) "新建循环任务" else "编辑循环任务")
            EditorialTextField(name, { name = it }, label = "任务名称", placeholder = "例如：每 3 轮提醒状态")
            EditorialTextField(
                value = commands,
                onValueChange = { commands = it },
                label = "命令（STscript 或提示命令）",
                singleLine = false,
                minLines = 3,
                maxLines = 8,
                placeholder = "/echo 状态更新…",
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EditorialTextField(
                    value = intervalText,
                    onValueChange = { intervalText = it.filter(Char::isDigit) },
                    label = "每 N 个楼层触发",
                    supportingText = "最小 1",
                    modifier = Modifier.weight(1f),
                )
                EditorialTextField(
                    value = maxRunsText,
                    onValueChange = { maxRunsText = it.filter(Char::isDigit) },
                    label = "最大次数（空=不限）",
                    modifier = Modifier.weight(1f),
                )
            }
            val triggers = remember { XiaobaiScheduledTaskTrigger.values().toList() }
            Text("触发时机", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            SunkenSegmentedBar(
                items = triggers.map { it.labelZh },
                selectedIndex = triggers.indexOf(trigger).coerceAtLeast(0),
                onSelect = { trigger = triggers[it] },
            )
            val floors = remember { XiaobaiScheduledTaskFloorType.values().toList() }
            Text("楼层类型", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            SunkenSegmentedBar(
                items = floors.map { it.labelZh },
                selectedIndex = floors.indexOf(floorType).coerceAtLeast(0),
                onSelect = { floorType = floors[it] },
            )
            EditorialSwitchRow("启用任务", checked = enabled, onCheckedChange = { enabled = it })
            EditorialSwitchRow(
                "跳过首轮",
                checked = skipFirst,
                onCheckedChange = { skipFirst = it },
                subtitle = "首轮对话不触发此任务",
            )
            EditorialTextField(
                value = orderText,
                onValueChange = { orderText = it.filter { ch -> ch.isDigit() || ch == '-' } },
                label = "排序权重（小在前）",
            )
            error?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = palette.danger) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryCtaButton(
                    text = "保存任务",
                    onClick = save@{
                        val interval = intervalText.toIntOrNull()
                        if (interval == null || interval < 1) {
                            error = "间隔必须是大于 0 的整数"
                            return@save
                        }
                        val maxRuns = if (maxRunsText.isBlank()) {
                            null
                        } else {
                            maxRunsText.toIntOrNull()?.takeIf { it > 0 }
                        }
                        if (maxRunsText.isNotBlank() && maxRuns == null) {
                            error = "最大次数必须是正整数"
                            return@save
                        }
                        val order = orderText.toIntOrNull() ?: 0
                        onSave(
                            initial.copy(
                                name = name,
                                commands = commands,
                                intervalTurns = interval,
                                triggerType = trigger,
                                floorType = floorType,
                                skipFirstTurn = skipFirst,
                                maxRuns = maxRuns,
                                order = order,
                                enabled = enabled,
                            ).normalized(initial.scope, initial.ownerId),
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
                SecondaryOutlineButton("取消", onClick = onCancel, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun XiaobaiMessageTemplateDialog(
    viewModel: ChatViewModel,
    characterId: CharacterId?,
    messageText: String,
    onInsertText: (String) -> Unit,
    onDismiss: () -> Unit,
    onBanner: (String, Boolean) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val vmState by viewModel.state.collectAsState()
    var templates by remember { mutableStateOf<List<XiaobaiMessageTemplate>>(emptyList()) }
    var detected by remember { mutableStateOf<List<DetectedMessageTemplate>>(emptyList()) }
    var editingId by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var templateScope by remember { mutableStateOf(XiaobaiMessageTemplateScope.USER) }
    var templateKind by remember { mutableStateOf(XiaobaiMessageTemplateKind.TAG_BLOCK) }
    val fields = remember { mutableStateMapOf<String, String>() }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeError by remember { mutableStateOf(false) }
    var jsonOpen by remember { mutableStateOf(false) }
    var jsonText by remember { mutableStateOf("") }
    var replaceOnImport by remember { mutableStateOf(false) }

    suspend fun reloadTemplates() {
        when (val result = viewModel.listXiaobaiTemplates()) {
            is DomainResult.Ok -> templates = result.value
            is DomainResult.Err -> {
                notice = result.error.message
                noticeError = true
            }
        }
    }

    LaunchedEffect(messageText, characterId) {
        val fromMessage = viewModel.detectXiaobaiTemplates(messageText)
        val fromCard = viewModel.detectXiaobaiTemplatesFromCard(characterId)
        detected = (fromMessage + fromCard).distinctBy { Triple(it.kind, it.title, it.raw) }.take(24)
        reloadTemplates()
    }

    val placeholderNames = remember(content) { XiaobaiMessageTemplateEngine.extractPlaceholdersStatic(content) }
    val rendered = viewModel.renderXiaobaiTemplate(content, fields.toMap())

    XiaobaiDialogFrame(title = "小白X · 消息模板", onDismiss = onDismiss) {
        val currentNotice = notice ?: vmState.xiaobaiNotice
        currentNotice?.let { StatusBanner(it, isError = noticeError) }

        XiaobaiSectionTitle("从当前消息 / 角色卡识别", subtitle = if (messageText.isBlank()) "当前消息为空" else "识别到 " + detected.size + " 个结构化模板")
        if (detected.isEmpty()) {
            Text("未识别到标签块、状态栏、卡片或代码块模板。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
        }
        detected.forEach { item ->
            EditorialCard(contentPadding = PaddingValues(10.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(item.title.ifBlank { item.tag.ifBlank { "检测模板" } }, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = palette.ink, modifier = Modifier.weight(1f))
                        Text(item.kind.labelZh, style = MaterialTheme.typography.labelSmall, color = palette.clay)
                    }
                    Text(item.raw.trim().replace('\n', ' ').take(120), style = MaterialTheme.typography.labelSmall, color = palette.tertiary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (item.placeholders.isNotEmpty()) {
                        Text("字段：" + item.placeholders.joinToString(" / "), style = MaterialTheme.typography.labelSmall, color = palette.secondary, maxLines = 2)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SunkenChip(
                            text = "载入编辑",
                            selected = false,
                            onClick = {
                                editingId = ""
                                name = item.title.ifBlank { item.tag.ifBlank { "检测模板" } }
                                content = item.raw
                                templateScope = XiaobaiMessageTemplateScope.USER
                                templateKind = item.kind
                                fields.clear()
                                fields.putAll(item.fields)
                                notice = "已载入识别结果，可继续编辑字段"
                                noticeError = false
                            },
                        )
                        SunkenChip(
                            text = "保存为模板",
                            selected = false,
                            onClick = {
                                scope.launch {
                                    val result = viewModel.saveXiaobaiTemplate(
                                        XiaobaiMessageTemplate(
                                            name = item.title.ifBlank { item.tag.ifBlank { "检测模板" } },
                                            scope = XiaobaiMessageTemplateScope.USER,
                                            ownerId = "",
                                            kind = item.kind,
                                            content = item.raw,
                                            defaultFields = item.fields,
                                            enabled = true,
                                        ),
                                    )
                                    when (result) {
                                        is DomainResult.Ok -> {
                                            notice = "已保存检测模板"
                                            noticeError = false
                                            reloadTemplates()
                                        }
                                        is DomainResult.Err -> {
                                            notice = result.error.message
                                            noticeError = true
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }

        XiaobaiSectionTitle("我的模板", subtitle = "共 " + templates.size + " 个 · xiaobaix_message_templates")
        if (templates.isEmpty()) {
            Text("还没有自定义模板，可从识别结果保存或新建。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
        }
        templates.forEach { template ->
            EditorialCard(contentPadding = PaddingValues(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(template.name, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = palette.ink, maxLines = 1)
                        Text(template.scope.labelZh + " · " + template.kind.labelZh + " · " + XiaobaiMessageTemplateEngine.extractPlaceholdersStatic(template.content).size + " 个字段", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                    SunkenChip(
                        text = "载入",
                        selected = false,
                        onClick = {
                            editingId = template.id
                            name = template.name
                            content = template.content
                            templateScope = template.scope
                            templateKind = template.kind
                            fields.clear()
                            fields.putAll(template.defaultFields)
                            notice = "已载入模板「" + template.name + "」"
                            noticeError = false
                        },
                    )
                    SunkenChip(
                        text = "删除",
                        selected = false,
                        onClick = {
                            scope.launch {
                                val result = viewModel.deleteXiaobaiTemplate(template.id)
                                when (result) {
                                    is DomainResult.Ok -> {
                                        if (editingId == template.id) editingId = ""
                                        notice = "模板已删除"
                                        noticeError = false
                                        reloadTemplates()
                                    }
                                    is DomainResult.Err -> {
                                        notice = result.error.message
                                        noticeError = true
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }

        XiaobaiSectionTitle("编辑与预览", subtitle = "支持 [[字段]] / {{字段}} / <<字段>> 占位符")
        EditorialTextField(name, { name = it }, label = "模板名称", placeholder = "例如：角色状态栏")
        Text("模板归属", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
        val templateScopes = remember { XiaobaiMessageTemplateScope.values().toList() }
        SunkenSegmentedBar(
            items = templateScopes.map { it.labelZh },
            selectedIndex = templateScopes.indexOf(templateScope).coerceAtLeast(0),
            onSelect = { templateScope = templateScopes[it] },
        )
        EditorialTextField(
            value = content,
            onValueChange = { content = it },
            label = "模板内容",
            singleLine = false,
            minLines = 4,
            maxLines = 10,
            placeholder = "[状态]\nHP: [[hp]]\n心情: {{mood}}\n[/状态]",
        )
        if (placeholderNames.isNotEmpty()) {
            placeholderNames.forEach { key ->
                EditorialTextField(
                    value = fields[key].orEmpty(),
                    onValueChange = { fields[key] = it },
                    label = "字段：" + key,
                    placeholder = "替换值",
                )
            }
        }
        Text("预览", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
        EditorialCard(backgroundColor = palette.surfaceSunk, contentPadding = PaddingValues(12.dp)) {
            Text(
                rendered.ifBlank { content.ifBlank { "尚未输入模板内容" } }.take(1200),
                style = MaterialTheme.typography.bodySmall,
                color = palette.ink,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryCtaButton(
                text = "填入输入框",
                onClick = {
                    val text = rendered.ifBlank { content }
                    if (text.isNotBlank()) {
                        onInsertText(text)
                        onBanner("已填入输入框", false)
                        onDismiss()
                    }
                },
                enabled = content.isNotBlank(),
                modifier = Modifier.weight(1f),
            )
            SecondaryOutlineButton(
                text = "保存模板",
                onClick = {
                    scope.launch {
                        val template = XiaobaiMessageTemplate(
                            id = editingId,
                            name = name.ifBlank { "未命名模板" },
                            scope = templateScope,
                            ownerId = if (templateScope == XiaobaiMessageTemplateScope.CHARACTER) characterId?.value.orEmpty() else "",
                            kind = templateKind,
                            content = content,
                            defaultFields = fields.toMap(),
                            enabled = true,
                        )
                        when (val result = viewModel.saveXiaobaiTemplate(template)) {
                            is DomainResult.Ok -> {
                                editingId = result.value.id
                                notice = "模板已保存"
                                noticeError = false
                                reloadTemplates()
                            }
                            is DomainResult.Err -> {
                                notice = result.error.message
                                noticeError = true
                            }
                        }
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryOutlineButton(
                text = if (jsonOpen) "收起模板 JSON" else "模板 JSON 导入/导出",
                onClick = { jsonOpen = !jsonOpen },
                modifier = Modifier.weight(1f),
            )
            SecondaryOutlineButton(
                text = "清空编辑",
                onClick = {
                    editingId = ""
                    name = ""
                    content = ""
                    fields.clear()
                    notice = null
                    noticeError = false
                },
                modifier = Modifier.weight(1f),
            )
        }
        if (jsonOpen) {
            EditorialCard(backgroundColor = palette.surfaceSunk) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(
                        value = jsonText,
                        onValueChange = { jsonText = it },
                        label = "模板 JSON",
                        singleLine = false,
                        minLines = 4,
                        maxLines = 9,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton(
                            "导出全部",
                            onClick = {
                                scope.launch {
                                    when (val result = viewModel.exportXiaobaiTemplatesJson()) {
                                        is DomainResult.Ok -> {
                                            jsonText = result.value
                                            notice = "已导出消息模板"
                                            noticeError = false
                                        }
                                        is DomainResult.Err -> {
                                            notice = result.error.message
                                            noticeError = true
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryOutlineButton(
                            "导入",
                            onClick = {
                                scope.launch {
                                    when (val result = viewModel.importXiaobaiTemplatesJson(jsonText, replaceOnImport)) {
                                        is DomainResult.Ok -> {
                                            notice = "已导入 " + result.value.size + " 个模板"
                                            noticeError = false
                                            reloadTemplates()
                                        }
                                        is DomainResult.Err -> {
                                            notice = result.error.message
                                            noticeError = true
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    EditorialSwitchRow(
                        "导入时替换全部模板",
                        checked = replaceOnImport,
                        onCheckedChange = { replaceOnImport = it },
                        subtitle = "关闭则按模板 ID 合并",
                    )
                }
            }
        }
        SecondaryOutlineButton("关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun XiaobaiAudioPreviewDialog(
    viewModel: ChatViewModel,
    container: StminiAppContainer,
    chatId: ChatId,
    currentMessage: ChatMessage?,
    onDismiss: () -> Unit,
    audioPlayer: com.stmini.core.model.AudioPlayerPort? = null,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val speechState by container.speechFacade.playbackState.collectAsState()
    val speechConfig by container.speechFacade.config.collectAsState()
    var refresh by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeError by remember { mutableStateOf(false) }
    val audioState = remember(refresh, speechState, speechConfig) { viewModel.xiaobaiAudioQuickState() }
    val previewText = currentMessage?.text.orEmpty()
    val messagePreview = remember(previewText) { XiaobaiMessageTemplateEngine.previewMessageStatic(previewText, 220) }

    XiaobaiDialogFrame(title = "消息预览与音频快捷控制", onDismiss = onDismiss) {
        notice?.let { StatusBanner(it, isError = noticeError) }

        XiaobaiSectionTitle("消息预览", subtitle = "只读预览，不会修改已保存消息")
        EditorialCard(backgroundColor = palette.surfaceSunk) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (messagePreview.excerpt.isBlank()) {
                    Text("当前没有可预览的消息。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                } else {
                    Text(
                        "角色：" + (currentMessage?.speakerName?.ifBlank { currentMessage.role } ?: "消息") + " · 候选 #" + ((currentMessage?.activeSwipeIndex ?: 0) + 1),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.tertiary,
                    )
                    Text(messagePreview.excerpt, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    Text(
                        "字符 " + messagePreview.charCount + " · 行 " + messagePreview.lineCount + " · 结构化模板 " + messagePreview.templateCount,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.tertiary,
                    )
                    if (messagePreview.templateKinds.isNotEmpty()) {
                        Text(
                            "模板类型：" + messagePreview.templateKinds.joinToString(" / ") { it.labelZh },
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.secondary,
                        )
                    }
                }
            }
        }

        XiaobaiSectionTitle("朗读（TTS）")
        EditorialCard(contentPadding = PaddingValues(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(audioState.speechSummary, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryCtaButton(
                        text = when {
                            speechState.loading -> "停止合成"
                            speechState.playing -> "暂停朗读"
                            else -> if (currentMessage == null) "试听语音" else "朗读当前回复"
                        },
                        onClick = {
                            scope.launch {
                                when (val result = viewModel.toggleXiaobaiSpeech(chatId, currentMessage)) {
                                    is DomainResult.Ok -> {
                                        notice = "已切换语音状态"
                                        noticeError = false
                                    }
                                    is DomainResult.Err -> {
                                        notice = result.error.message
                                        noticeError = true
                                    }
                                }
                                refresh += 1
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryOutlineButton(
                        "停止朗读",
                        onClick = {
                            viewModel.stopXiaobaiSpeech(chatId)
                            notice = "已停止朗读"
                            noticeError = false
                            refresh += 1
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        XiaobaiSectionTitle("背景音乐（BGM）", subtitle = "由卡片脚本写入播放列表，这里提供快捷控制")
        EditorialCard(contentPadding = PaddingValues(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(audioState.bgmSummary, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton(
                        if (audioState.bgmPlaying) "暂停 BGM" else "继续 BGM",
                        onClick = {
                            val ok = viewModel.controlXiaobaiBgm(if (audioState.bgmPlaying) "pause" else "play")
                            notice = if (ok) "已更新 BGM 状态" else "当前没有可继续的 BGM 曲目"
                            noticeError = !ok
                            refresh += 1
                        },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryOutlineButton(
                        "停止 BGM",
                        onClick = {
                            val ok = viewModel.controlXiaobaiBgm("stop")
                            notice = if (ok) "已停止 BGM" else "BGM 控制不可用"
                            noticeError = !ok
                            refresh += 1
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        if (audioPlayer != null) {
            XiaobaiSectionTitle("双通道播放器（BGM + 环境音）", subtitle = "实时控制音乐与环境音播放列表")
            AudioPlayerControlPanel(
                player = audioPlayer,
                onImportLocalTrack = { kind -> notice = "请通过音频控制面板导入 ${kind.labelZh}"; noticeError = false },
                onNotify = { msg, isErr -> notice = msg; noticeError = isErr },
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryOutlineButton(
                "停止全部音频",
                onClick = {
                    viewModel.stopXiaobaiSpeech(chatId)
                    viewModel.controlXiaobaiBgm("stop")
                    notice = "已停止朗读与 BGM"
                    noticeError = false
                    refresh += 1
                },
                modifier = Modifier.weight(1f),
            )
            SecondaryOutlineButton("关闭", onClick = onDismiss, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
internal fun XiaobaiTasksAndTemplatesHost(
    dialog: XiaobaiToolsDialog?,
    viewModel: ChatViewModel,
    container: StminiAppContainer,
    chatId: ChatId,
    characterId: CharacterId?,
    presetId: PresetId?,
    currentMessage: ChatMessage?,
    onInsertText: (String) -> Unit,
    onDismiss: () -> Unit,
    onBanner: (String, Boolean) -> Unit,
    audioPlayer: com.stmini.core.model.AudioPlayerPort? = null,
) {
    when (dialog) {
        null -> Unit
        XiaobaiToolsDialog.TASKS -> XiaobaiScheduledTasksDialog(
            viewModel = viewModel,
            chatId = chatId,
            characterId = characterId,
            presetId = presetId,
            onDismiss = onDismiss,
            onBanner = onBanner,
        )
        XiaobaiToolsDialog.TEMPLATES -> XiaobaiMessageTemplateDialog(
            viewModel = viewModel,
            characterId = characterId,
            messageText = currentMessage?.text.orEmpty(),
            onInsertText = onInsertText,
            onDismiss = onDismiss,
            onBanner = onBanner,
        )
        XiaobaiToolsDialog.AUDIO_PREVIEW -> XiaobaiAudioPreviewDialog(
            viewModel = viewModel,
            container = container,
            chatId = chatId,
            currentMessage = currentMessage,
            onDismiss = onDismiss,
            audioPlayer = audioPlayer,
        )
    }
}
