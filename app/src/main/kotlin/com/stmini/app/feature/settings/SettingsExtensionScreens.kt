package com.stmini.app.feature.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.platform.CodeBlockCollapseMode
import com.stmini.app.platform.ExtensionRuntimeConfig
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import com.stmini.core.runtime.xiaobaix.XiaobaiStateService
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.math.roundToInt

private val devPrettyJson = Json { prettyPrint = true }

@Composable
fun SettingsTavernHelperScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
    onOpenExtensions: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val runtimeState by container.extensionFacade.runtimeState.collectAsState()
    val cfg = remember(runtimeState.settings) { ExtensionRuntimeConfig.fromDocument(runtimeState.settings) }
    var showAdvanced by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }

    fun update(transform: (ExtensionRuntimeConfig) -> ExtensionRuntimeConfig) {
        scope.launch {
            when (val r = container.updateExtensionRuntimeConfig(transform)) {
                is DomainResult.Err -> statusText = r.error.message
                is DomainResult.Ok -> statusText = null
            }
        }
    }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "酒馆助手",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = {
                if (onOpenExtensions != null) {
                    SecondaryOutlineButton("脚本与变量", onClick = onOpenExtensions)
                }
            },
        )
        statusText?.let { msg ->
            Box(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                StatusBanner(msg, isError = true, onDismiss = { statusText = null })
            }
        }
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                EditorialSwitchRow(
                    title = "启用前端渲染器",
                    subtitle = "关闭后不会渲染交互卡片，但聊天中的代码原文仍保持可读",
                    checked = cfg.tavernRendererEnabled,
                    onCheckedChange = { v -> update { it.copy(tavernRendererEnabled = v) } },
                )
                EditorialSwitchRow(
                    title = "忽略隐藏楼层",
                    subtitle = "计算渲染楼层范围时跳过已标记隐藏的消息",
                    checked = cfg.tavernIgnoreHiddenFloors,
                    onCheckedChange = { v -> update { it.copy(tavernIgnoreHiddenFloors = v) } },
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "可渲染楼层深度：${if (cfg.tavernRenderDepth == 0) "全部" else "最近 ${cfg.tavernRenderDepth} 楼"}",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.secondary,
                )
                Text(
                    "设为 0 表示允许全部楼层展开卡片；受单活跃卡片架构保护，同一时间仅挂载一张网页卡片以节省内存。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )
                val warmSliderColors = SliderDefaults.colors(
                    thumbColor = palette.clay,
                    activeTrackColor = palette.clay,
                    inactiveTrackColor = palette.surfaceSunk,
                    activeTickColor = palette.surface,
                    inactiveTickColor = palette.hairline,
                )
                Slider(
                    value = cfg.tavernRenderDepth.toFloat().coerceIn(0f, 10f),
                    onValueChange = { v -> update { it.copy(tavernRenderDepth = v.roundToInt()) } },
                    valueRange = 0f..10f,
                    steps = 9,
                    colors = warmSliderColors,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                Spacer(Modifier.height(6.dp))
                Text("代码块折叠模式", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(
                    items = CodeBlockCollapseMode.entries.map { it.labelZh() },
                    selectedIndex = cfg.tavernCodeBlockCollapseMode.ordinal,
                    onSelect = { idx -> update { it.copy(tavernCodeBlockCollapseMode = CodeBlockCollapseMode.entries[idx]) } },
                )
                Spacer(Modifier.height(10.dp))
                Text("卡片最大自适应高度：${cfg.tavernMaxCardHeightDp} dp", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Slider(
                    value = cfg.tavernMaxCardHeightDp.toFloat().coerceIn(320f, 1200f),
                    onValueChange = { v -> update { it.copy(tavernMaxCardHeightDp = (v / 20f).roundToInt() * 20) } },
                    valueRange = 320f..1200f,
                    colors = warmSliderColors,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    Modifier.fillMaxWidth().clickable { showAdvanced = !showAdvanced },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("协议桥接与世界书联动", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                        Text("酒馆助手桥接、MVU 协议、强制推荐世界书设置", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                    Icon(
                        if (showAdvanced) StminiIcons.ChevronUp else StminiIcons.ChevronDown,
                        contentDescription = null,
                        tint = palette.tertiary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                AnimatedVisibility(visible = showAdvanced) {
                    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HairlineDivider()
                        EditorialSwitchRow(
                            title = "启用酒馆助手桥接",
                            subtitle = "关闭后将拒绝前端卡片发起的酒馆助手接口调用",
                            checked = cfg.tavernHelperEnabled,
                            onCheckedChange = { v -> update { it.copy(tavernHelperEnabled = v) } },
                        )
                        EditorialSwitchRow(
                            title = "启用 MVU 协议",
                            subtitle = "关闭后将拒绝 MVU 相关接口调用",
                            checked = cfg.mvuEnabled,
                            onCheckedChange = { v -> update { it.copy(mvuEnabled = v) } },
                        )
                        EditorialSwitchRow(
                            title = "强制推荐世界书设置",
                            subtitle = "开启时强制启用递归扫描，并将扫描深度与最大递归步数至少设为 4",
                            checked = cfg.thForceRecommendedWb,
                            onCheckedChange = { v -> update { it.copy(thForceRecommendedWb = v) } },
                        )
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun SettingsXiaobaiXScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val runtimeState by container.extensionFacade.runtimeState.collectAsState()
    val cfg = remember(runtimeState.settings) { ExtensionRuntimeConfig.fromDocument(runtimeState.settings) }
    var showAdvanced by remember { mutableStateOf(false) }
    var state2Text by remember { mutableStateOf("点击下方读取") }
    var state3Text by remember { mutableStateOf("点击下方读取") }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    fun update(transform: (ExtensionRuntimeConfig) -> ExtensionRuntimeConfig) {
        scope.launch {
            when (val r = container.updateExtensionRuntimeConfig(transform)) {
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                is DomainResult.Ok -> statusText = null
            }
        }
    }

    suspend fun loadStates() {
        val s2 = container.xiaobaiStateService.readNamespace("default", XiaobaiStateService.STATE2_NAMESPACE, 0L)
        state2Text = when (s2) {
            is DomainResult.Ok -> s2.value.value?.toString() ?: "（空）"
            is DomainResult.Err -> s2.error.message
        }
        val s3 = container.xiaobaiStateService.readNamespace("default", XiaobaiStateService.STATE3_NAMESPACE, 0L)
        state3Text = when (s3) {
            is DomainResult.Ok -> s3.value.value?.toString() ?: "（空）"
            is DomainResult.Err -> s3.error.message
        }
    }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(title = "小白X", onBack = onBack, useDisplayStyle = false)
        statusText?.let { msg ->
            Box(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                StatusBanner(msg, isError = statusError, onDismiss = { statusText = null })
            }
        }
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                EditorialSwitchRow(
                    title = "启用小白X 总开关",
                    subtitle = "关闭后将拦截小白X 相关桥接调用",
                    checked = cfg.xiaobaiEnabled,
                    onCheckedChange = { v -> update { it.copy(xiaobaiEnabled = v) } },
                )
                EditorialSwitchRow(
                    title = "启用代码块渲染",
                    checked = cfg.xiaobaiCodeBlockRenderEnabled,
                    onCheckedChange = { v -> update { it.copy(xiaobaiCodeBlockRenderEnabled = v) } },
                )
                EditorialSwitchRow(
                    title = "沉浸窄边框布局",
                    subtitle = "收窄聊天页面左右留白与卡片边距，增大阅读区域",
                    checked = cfg.xiaobaiCompactBorder,
                    onCheckedChange = { v -> update { it.copy(xiaobaiCompactBorder = v) } },
                )
                EditorialSwitchRow(
                    title = "启用变量核心",
                    checked = cfg.xiaobaiVarsCoreEnabled,
                    onCheckedChange = { v -> update { it.copy(xiaobaiVarsCoreEnabled = v) } },
                )
                EditorialSwitchRow(
                    title = "聊天顶栏显示变量入口",
                    subtitle = "默认关闭以保持聊天界面清爽",
                    checked = cfg.xiaobaiShowVarEntryInChat,
                    onCheckedChange = { v -> update { it.copy(xiaobaiShowVarEntryInChat = v) } },
                )
                EditorialSwitchRow(
                    title = "记录聊天请求日志",
                    subtitle = "记录脱敏后的请求耗时与状态，可在开发者工具中查看",
                    checked = cfg.recordChatRequests,
                    onCheckedChange = { v -> update { it.copy(recordChatRequests = v) } },
                )
                Spacer(Modifier.height(8.dp))
                Text("最大渲染楼层数：${cfg.xiaobaiMaxRenderFloors} 楼", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Slider(
                    value = cfg.xiaobaiMaxRenderFloors.toFloat().coerceIn(1f, 10f),
                    onValueChange = { v -> update { it.copy(xiaobaiMaxRenderFloors = v.roundToInt()) } },
                    valueRange = 1f..10f,
                    steps = 8,
                    colors = SliderDefaults.colors(
                        thumbColor = palette.clay,
                        activeTrackColor = palette.clay,
                        inactiveTrackColor = palette.surfaceSunk,
                        activeTickColor = palette.surface,
                        inactiveTickColor = palette.hairline,
                    ),
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                Spacer(Modifier.height(6.dp))
                Text("变量存储版本", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(
                    items = listOf("2.0（state2）", "3.0（state3）"),
                    selectedIndex = if (cfg.xiaobaiVariablesVersion == "2.0") 0 else 1,
                    onSelect = { idx -> update { it.copy(xiaobaiVariablesVersion = if (idx == 0) "2.0" else "3.0") } },
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    Modifier.fillMaxWidth().clickable { showAdvanced = !showAdvanced },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("状态存储管理与恢复默认", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                        Text("查看或清空 state2 / state3 命名空间", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                    Icon(
                        if (showAdvanced) StminiIcons.ChevronUp else StminiIcons.ChevronDown,
                        contentDescription = null,
                        tint = palette.tertiary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                AnimatedVisibility(visible = showAdvanced) {
                    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        HairlineDivider()
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SecondaryOutlineButton("读取状态", onClick = { scope.launch { loadStates() } })
                            SecondaryOutlineButton("清空 state2", onClick = {
                                scope.launch {
                                    container.xiaobaiStateService.writeNamespace("default", XiaobaiStateService.STATE2_NAMESPACE, 0L, 0L, RawJsonDocument.empty())
                                    loadStates()
                                    statusText = "已尝试清空 state2"
                                    statusError = false
                                }
                            }, destructive = true)
                            SecondaryOutlineButton("清空 state3", onClick = {
                                scope.launch {
                                    container.xiaobaiStateService.writeNamespace("default", XiaobaiStateService.STATE3_NAMESPACE, 0L, 0L, RawJsonDocument.empty())
                                    loadStates()
                                    statusText = "已尝试清空 state3"
                                    statusError = false
                                }
                            }, destructive = true)
                        }
                        Text("state2：$state2Text", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary, maxLines = 4)
                        Text("state3：$state3Text", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary, maxLines = 4)
                        HairlineDivider()
                        SecondaryOutlineButton("恢复小白X 默认开关", onClick = {
                            update {
                                it.copy(
                                    xiaobaiEnabled = true,
                                    xiaobaiCodeBlockRenderEnabled = true,
                                    xiaobaiMaxRenderFloors = 10,
                                    xiaobaiCompactBorder = false,
                                    xiaobaiVarsCoreEnabled = true,
                                    xiaobaiVariablesVersion = "3.0",
                                    xiaobaiShowVarEntryInChat = false,
                                    recordChatRequests = true,
                                )
                            }
                            statusText = "已恢复小白X 默认设置"
                            statusError = false
                        })
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun SettingsDeveloperScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val runtimeState by container.extensionFacade.runtimeState.collectAsState()
    val cfg = remember(runtimeState.settings) { ExtensionRuntimeConfig.fromDocument(runtimeState.settings) }
    val logs by container.aiGatewayFacade.requestLogs.collectAsState()
    val providers by container.aiGatewayFacade.providers.collectAsState()
    val hostStatus by container.webViewHostCoordinator.status.collectAsState()
    val activeSession by container.chatFacade.activeSession.collectAsState()
    val activePresetId by container.resourceFacade.activePresetId.collectAsState()

    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var routePreviewText by remember { mutableStateOf<String?>(null) }
    var promptPreviewText by remember { mutableStateOf<String?>(null) }
    var diagText by remember { mutableStateOf<String?>(null) }
    var scriptInput by remember { mutableStateOf("") }
    var scriptOutput by remember { mutableStateOf("") }

    var varKindIdx by remember { mutableStateOf(0) }
    var varTargetId by remember { mutableStateOf("") }
    var varJson by remember { mutableStateOf("{}") }
    val allKinds = remember { VariableScopeKind.entries }

    fun notify(msg: String, isErr: Boolean = false) { statusText = msg; statusError = isErr }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(title = "开发者与调试工具", onBack = onBack, useDisplayStyle = false)
        statusText?.let { msg ->
            Box(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                StatusBanner(msg, isError = statusError, onDismiss = { statusText = null })
            }
        }
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                EditorialSwitchRow(
                    title = "开发者模式",
                    subtitle = "开启后，聊天更多菜单与卡片顶栏将显示「查看提示词」「源码」「重建宿主」",
                    checked = cfg.developerMode,
                    onCheckedChange = { v ->
                        scope.launch {
                            container.updateExtensionRuntimeConfig { it.copy(developerMode = v) }
                        }
                    },
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("提示词与路由检查", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton("查看当前提示词", onClick = {
                        val chatId = activeSession?.summary?.id ?: run { notify("当前没有打开的对话", true); return@SecondaryOutlineButton }
                        scope.launch {
                            when (val r = container.chatFacade.previewPrompt(chatId)) {
                                is DomainResult.Ok -> promptPreviewText = buildString {
                                    appendLine("估算词元：${r.value.estimatedTokens}")
                                    appendLine("激活世界书：${r.value.activeWorldbookIds.size}")
                                    appendLine("--- 系统消息 ---")
                                    r.value.systemMessages.forEach { appendLine(it.content.take(400)) }
                                    appendLine("--- 对话消息 (${r.value.conversationMessages.size}) ---")
                                    r.value.conversationMessages.takeLast(4).forEach { appendLine("[${it.role}] ${it.content.take(200)}") }
                                }
                                is DomainResult.Err -> notify(r.error.message, true)
                            }
                        }
                    })
                    SecondaryOutlineButton("路由预览", onClick = {
                        scope.launch {
                            when (val r = container.aiGatewayFacade.resolvePlanSummary(PlanResolveRequest())) {
                                is DomainResult.Ok -> routePreviewText = "状态：${r.value.status.labelZh()} · 候选节点：${r.value.targets.size}"
                                is DomainResult.Err -> notify(r.error.message, true)
                            }
                        }
                    })
                    SecondaryOutlineButton("刷新模型目录", onClick = {
                        scope.launch {
                            val st = container.modelCatalogRegistry.refresh(force = true)
                            notify("模型目录已刷新：$st")
                        }
                    })
                }
                routePreviewText?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                }
                promptPreviewText?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("请求日志（${logs.size}）", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (providers.isNotEmpty()) {
                            SecondaryOutlineButton("诊断首家", onClick = {
                                scope.launch {
                                    when (val r = container.aiGatewayFacade.runDiagnostics(providers.first().id)) {
                                        is DomainResult.Ok -> diagText = r.value.steps.joinToString("\n") { "${if (it.passed) "✓" else "×"} ${diagnosticStepLabelZh(it.step)}：${it.detail}" }
                                        is DomainResult.Err -> notify(r.error.message, true)
                                    }
                                }
                            })
                        }
                        SecondaryOutlineButton("清空", onClick = { scope.launch { container.aiGatewayFacade.clearRequestLogs() } })
                    }
                }
                diagText?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                }
                Spacer(Modifier.height(6.dp))
                if (logs.isEmpty()) {
                    Text("暂无请求日志", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                } else {
                    logs.take(20).forEach { log ->
                        Text(
                            "${if (log.succeeded) "成功" else "失败"} · 状态 ${log.httpStatus ?: "-"} · ${log.modelId} · ${log.durationMs}ms",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (log.succeeded) palette.secondary else palette.danger,
                        )
                    }
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("渲染宿主监控", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                        Text("状态：${hostStatus.state.labelZh()} · 世代 ${hostStatus.generation}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                    SecondaryOutlineButton("重建宿主", onClick = {
                        scope.launch {
                            container.webViewHostCoordinator.requestRebuild("developer_manual_rebuild")
                            notify("已触发渲染宿主重建")
                        }
                    })
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("斜杠命令调试台", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(6.dp))
                EditorialTextField(scriptInput, { scriptInput = it }, label = "输入命令（可含前导 /）", placeholder = "/echo 你好", singleLine = false, minLines = 2, maxLines = 5)
                Spacer(Modifier.height(8.dp))
                PrimaryCtaButton("执行命令", onClick = {
                    scope.launch {
                        val src = scriptInput.trim().removePrefix("/")
                        when (val r = container.stscriptExecutor.execute(src)) {
                            is DomainResult.Ok -> scriptOutput = r.value.output ?: "（无输出）"
                            is DomainResult.Err -> scriptOutput = "错误：${r.error.message}"
                        }
                    }
                })
                if (scriptOutput.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(scriptOutput, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("全作用域底层变量检查器", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(8.dp))
                SunkenSegmentedBar(
                    items = allKinds.map { it.labelZh() },
                    selectedIndex = varKindIdx,
                    onSelect = { varKindIdx = it },
                )
                val kind = allKinds[varKindIdx]
                if (kind != VariableScopeKind.GLOBAL) {
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(varTargetId, { varTargetId = it }, label = "作用域编号（留空自动取当前活跃对象）")
                }
                Spacer(Modifier.height(8.dp))
                SecondaryOutlineButton("读取变量树", onClick = {
                    scope.launch {
                        val key = when (kind) {
                            VariableScopeKind.GLOBAL -> ScopeKey.of(VariableScopeKind.GLOBAL, scopeId = "global")
                            VariableScopeKind.CHARACTER -> (varTargetId.ifBlank { activeSession?.summary?.characterId?.value.orEmpty() }).takeIf(String::isNotBlank)?.let { ScopeKey.of(kind, characterId = CharacterId(it)) }
                            VariableScopeKind.CHAT -> (varTargetId.ifBlank { activeSession?.summary?.id?.value.orEmpty() }).takeIf(String::isNotBlank)?.let { ScopeKey.of(kind, chatId = ChatId(it)) }
                            VariableScopeKind.MESSAGE -> {
                                val cId = activeSession?.summary?.id
                                val mId = activeSession?.messages?.lastOrNull()?.id
                                if (cId != null && mId != null) ScopeKey.of(kind, chatId = cId, messageId = mId, swipeId = "0") else null
                            }
                            VariableScopeKind.PRESET -> (varTargetId.ifBlank { activePresetId?.value.orEmpty() }).takeIf(String::isNotBlank)?.let { ScopeKey.of(kind, presetId = PresetId(it)) }
                            VariableScopeKind.EXTENSION -> ScopeKey.of(kind, extensionId = varTargetId.ifBlank { "default" })
                            VariableScopeKind.SCRIPT -> ScopeKey.of(kind, scriptId = varTargetId.ifBlank { "default" })
                        }
                        if (key == null) { notify("缺少目标编号", true); return@launch }
                        val epoch = container.scopedVariableRepository.activeEpochFor(key)
                        when (val r = container.scopedVariableRepository.read(key, epoch)) {
                            is DomainResult.Ok -> varJson = runCatching { devPrettyJson.encodeToString(JsonElement.serializer(), r.value.data.root) }.getOrDefault(r.value.data.root.toString())
                            is DomainResult.Err -> notify(r.error.message, true)
                        }
                    }
                })
                Spacer(Modifier.height(6.dp))
                EditorialTextField(varJson, { varJson = it }, label = "只读快照", singleLine = false, minLines = 5, maxLines = 14)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
