package com.stmini.app.feature.resources

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.CreativeMessageExcerpt
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.EnaPlanSnapshot
import com.stmini.core.model.EnaPlannerStyle
import com.stmini.core.model.SecondaryTextApiBinding
import com.stmini.core.model.SecondaryTextApiPurpose
import com.stmini.core.model.StoryActStatus
import com.stmini.core.model.StoryOutlineAct
import com.stmini.core.model.StoryOutlineDocument
import com.stmini.core.model.XiaobaiCreativeState
import com.stmini.core.runtime.xiaobaix.CreativeContextFilter
import com.stmini.core.runtime.xiaobaix.XiaobaiCreativeSuiteService
import com.stmini.core.storage.repository.JvmXiaobaiCreativeStore
import kotlinx.coroutines.launch

/**
 * 小白X 剧情创作套件宿主：轻量单例持有 service 与 LLM 调用器，
 * 协调者可在合并后注入容器托管实例；未注入时按 container.blobStore 懒创建兜底。
 */
object XiaobaiCreativeHost {
    @Volatile
    var service: XiaobaiCreativeSuiteService? = null

    @Volatile
    var llmInvoker: (suspend (systemPrompt: String, userPrompt: String, binding: SecondaryTextApiBinding) -> DomainResult<String>)? = null

    /** 可选上下文采集器：协调者注入 (chatId -> 近期对话上下文摘要)；未注入时生成调用使用空上下文。 */
    @Volatile
    var contextProvider: (suspend (chatId: String) -> List<CreativeMessageExcerpt>)? = null

    /** 协调者合并后注入容器托管 service 与 LLM 调用器。 */
    fun install(service: XiaobaiCreativeSuiteService, llmInvoker: suspend (String, String, SecondaryTextApiBinding) -> DomainResult<String>) {
        this.service = service
        this.llmInvoker = llmInvoker
    }

    /** 懒兜底：直接基于 container.blobStore 创建服务（LLM 调用器需后续安装）。 */
    fun resolveOrCreate(container: StminiAppContainer): XiaobaiCreativeSuiteService {
        service?.let { return it }
        synchronized(this) {
            if (service == null) {
                val store = JvmXiaobaiCreativeStore(container.blobStore)
                service = XiaobaiCreativeSuiteService(store) { System.currentTimeMillis() }
            }
            return service!!
        }
    }

    /** 指定聊天打开对话框（协调者可从 ChatScreen 溢出菜单直接调用）。 */
    fun openDialogForChat(chatId: String) {
        pendingChatId = chatId
    }

    /** UI 消费后清除。 */
    var pendingChatId: String? = null
        private set

    fun consumePendingChatId(): String? {
        val id = pendingChatId
        pendingChatId = null
        return id
    }
}

/** 从聊天消息构造上下文摘要（对话页/宿主均可复用）。 */
fun buildCreativeContext(
    messages: List<CreativeMessageExcerpt>,
    windowFloors: Int,
    ignoreHidden: Boolean,
    stripHtml: Boolean,
    maxChars: Int,
): String = CreativeContextFilter.filterMessages(messages, windowFloors, ignoreHidden, stripHtml, maxChars)

/** 按当前 Ena 配置把宿主采集的聊天消息过滤为上下文摘要。 */
suspend fun buildCreativeContextFromHost(chatId: String, service: XiaobaiCreativeSuiteService): String {
    val cfg = service.state.value.enaConfig
    val messages = XiaobaiCreativeHost.contextProvider?.invoke(chatId) ?: return ""
    return CreativeContextFilter.filterMessages(messages, cfg.contextWindowFloors, cfg.ignoreHiddenMessages, cfg.stripHtmlBlocks, cfg.maxContextChars)
}

private enum class CreativeTab(val label: String) {
    PRESETS("副 API 预设"),
    OUTLINE("小白板大纲"),
    ENA("Ena 剧情规划"),
}

private val purposeList = listOf(
    SecondaryTextApiPurpose.GENERAL_UTILITY,
    SecondaryTextApiPurpose.STORY_OUTLINE,
    SecondaryTextApiPurpose.ENA_PLANNER,
    SecondaryTextApiPurpose.WORLD_INFO_RECOMMENDER,
)

/** 剧情创作主入口（资源页「剧情创作」分区）。 */
@Composable
fun XiaobaiCreativeSection(
    container: StminiAppContainer,
    chatId: String,
    onMessage: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val service = remember(container) { XiaobaiCreativeHost.resolveOrCreate(container) }
    val state by service.state.collectAsState()
    var tab by remember { mutableStateOf(CreativeTab.PRESETS) }

    LaunchedEffect(Unit) { service.restore() }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SunkenSegmentedBar(
            items = CreativeTab.entries.map { it.label },
            selectedIndex = CreativeTab.entries.indexOf(tab),
            onSelect = { tab = CreativeTab.entries[it] },
        )
        when (tab) {
            CreativeTab.PRESETS -> SecondaryApiPresetTab(service, state, onMessage)
            CreativeTab.OUTLINE -> OutlineTab(service, state, chatId, onMessage)
            CreativeTab.ENA -> EnaPlannerTab(service, state, chatId, onMessage)
        }
    }
}

// ---------- 子页 1：副 API 预设 ----------

@Composable
private fun SecondaryApiPresetTab(
    service: XiaobaiCreativeSuiteService,
    state: XiaobaiCreativeState,
    onMessage: (String, Boolean) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()

    EditorialCard(contentPadding = PaddingValues(16.dp)) {
        Text("副文本 API 预设", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
        Text(
            "复用 AI 设置里既有的连接档案与模型池条目，不会新建 API Key。未单独指定的用途使用默认绑定。",
            style = MaterialTheme.typography.labelSmall,
            color = palette.tertiary,
        )
        Spacer(Modifier.height(10.dp))

        purposeList.forEach { purpose ->
            val binding = state.secondaryApiPresets.purposeOverrides[purpose] ?: state.secondaryApiPresets.defaultBinding
            HairlineDivider()
            PurposeBindingRow(
                purposeLabel = if (purpose == SecondaryTextApiPurpose.GENERAL_UTILITY) "默认" else purpose.labelZh,
                binding = binding,
                isDefault = purpose == SecondaryTextApiPurpose.GENERAL_UTILITY,
                onBind = { bindingValue ->
                    scope.launch {
                        if (purpose == SecondaryTextApiPurpose.GENERAL_UTILITY) service.setDefaultBinding(bindingValue)
                        else service.setPurposeBinding(purpose, bindingValue)
                        onMessage("已保存「${purpose.labelZh}」绑定", false)
                    }
                },
            )
        }
    }
}

@Composable
private fun PurposeBindingRow(
    purposeLabel: String,
    binding: SecondaryTextApiBinding,
    isDefault: Boolean,
    onBind: (SecondaryTextApiBinding) -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(purposeLabel, style = MaterialTheme.typography.bodyMedium, color = StminiThemeTokens.palette.ink)
            Text(
                bindingSummary(binding, isDefault),
                style = MaterialTheme.typography.labelSmall,
                color = StminiThemeTokens.palette.tertiary,
            )
        }
        SecondaryOutlineButton(if (binding.hasTarget) "编辑" else "绑定", onClick = { editing = true })
    }
    if (editing) {
        BindingEditDialog(purposeLabel, binding, isDefault, onDismiss = { editing = false }, onConfirm = {
            editing = false
            onBind(it)
        })
    }
}

@Composable
private fun BindingEditDialog(
    purposeLabel: String,
    initial: SecondaryTextApiBinding,
    isDefault: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (SecondaryTextApiBinding) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var profileId by remember { mutableStateOf(initial.connectionProfileId.orEmpty()) }
    var poolId by remember { mutableStateOf(initial.poolEntryId.orEmpty()) }
    var temperature by remember { mutableStateOf(initial.temperature.toString()) }
    var maxTokens by remember { mutableStateOf(initial.maxOutputTokens.toString()) }
    var prefix by remember { mutableStateOf(initial.customSystemPrefix) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("绑定「$purposeLabel」", color = palette.ink, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                EditorialTextField(profileId, { profileId = it }, label = "连接档案 ID（留空表示不指定）")
                EditorialTextField(poolId, { poolId = it }, label = "模型池条目 ID（留空表示不指定）")
                EditorialTextField(temperature, { temperature = it }, label = "温度 (0.0 - 2.0)")
                EditorialTextField(maxTokens, { maxTokens = it }, label = "最大输出 tokens")
                EditorialTextField(prefix, { prefix = it }, label = "自定义系统前缀（可选）")
                Text(
                    "连接档案与模型池条目均在「设置 → AI 服务商」中管理；此处仅引用，不保存任何密钥。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val next = SecondaryTextApiBinding(
                    connectionProfileId = profileId.trim().takeIf { it.isNotEmpty() },
                    poolEntryId = poolId.trim().takeIf { it.isNotEmpty() },
                    temperature = temperature.toDoubleOrNull()?.coerceIn(0.0, 2.0) ?: 0.7,
                    maxOutputTokens = maxTokens.toIntOrNull()?.coerceIn(64, 32768) ?: 1200,
                    customSystemPrefix = prefix,
                )
                onConfirm(next)
            }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = palette.secondary) } },
    )
}

private fun bindingSummary(binding: SecondaryTextApiBinding, isDefault: Boolean): String = buildString {
    append(
        when {
            !binding.connectionProfileId.isNullOrBlank() -> "连接档案 ${binding.connectionProfileId}"
            !binding.poolEntryId.isNullOrBlank() -> "池条目 ${binding.poolEntryId}"
            else -> if (isDefault) "未绑定（调用主对话连接）" else "未绑定（跟随默认）"
        },
    )
    append(" · 温度 ${binding.temperature} · ${binding.maxOutputTokens} tokens")
}

// ---------- 子页 2：小白板大纲 ----------

@Composable
private fun OutlineTab(
    service: XiaobaiCreativeSuiteService,
    state: XiaobaiCreativeState,
    chatId: String,
    onMessage: (String, Boolean) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val doc = state.outlinesByChat[chatId]
    var premise by remember(doc?.premise) { mutableStateOf(doc?.premise.orEmpty()) }
    var direction by remember { mutableStateOf("") }
    var generating by remember { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    var editingAct by remember { mutableStateOf<StoryOutlineAct?>(null) }
    var addingAct by remember { mutableStateOf(false) }

    suspend fun context(): String = buildCreativeContextFromHost(chatId, service)

    EditorialCard(contentPadding = PaddingValues(16.dp)) {
        Text("小白板剧情大纲", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
        Spacer(Modifier.height(10.dp))
        EditorialTextField(premise, { premise = it }, label = "故事前提")
        TextButton(onClick = {
            scope.launch {
                service.setOutlinePremise(chatId, premise)
                onMessage("已保存故事前提", false)
            }
        }) { Text("保存前提", color = palette.secondary) }

        HairlineDivider()
        Text("幕列表", style = MaterialTheme.typography.titleSmall, color = palette.ink)
        if (doc?.acts.isNullOrEmpty()) {
            Text("暂无幕，可手动添加或让 AI 生成。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
        }
        doc?.acts?.forEach { act ->
            HairlineListRow(
                title = "${act.actNumber}. ${act.title.ifBlank { "（无标题）" }}",
                subtitle = "${act.status.labelZh}${if (act.summary.isBlank()) "" else " · ${act.summary.take(40)}"}",
                onClick = { editingAct = act },
            ) {
                when (act.status) {
                    StoryActStatus.PLANNED -> SecondaryOutlineButton("进行中", onClick = {
                        scope.launch { service.setActStatus(chatId, act.id, StoryActStatus.ACTIVE) }
                    })
                    StoryActStatus.ACTIVE -> SecondaryOutlineButton("已完成", onClick = {
                        scope.launch { service.setActStatus(chatId, act.id, StoryActStatus.COMPLETED) }
                    })
                    StoryActStatus.COMPLETED -> SunkenChip("已完成", selected = true, onClick = {})
                }
            }
        }
        SecondaryOutlineButton("添加幕", onClick = { addingAct = true })

        HairlineDivider()
        EditorialTextField(direction, { direction = it }, label = "AI 续写要求（可选，如：加强第三章冲突）")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryCtaButton(
                if (generating) "生成中…" else if (doc?.acts.isNullOrEmpty()) "AI 生成大纲" else "AI 续写大纲",
                enabled = !generating,
                onClick = {
                    scope.launch {
                        generating = true
                        try {
                            scope.launch { service.setOutlinePremise(chatId, premise) }
                            when (val r = service.generateOutline(chatId, direction, context(), XiaobaiCreativeHost.llmInvoker ?: defaultInvoker())) {
                                is DomainResult.Ok -> onMessage("已生成 ${r.value.size} 幕大纲", false)
                                is DomainResult.Err -> onMessage(r.error.message, true)
                            }
                        } finally {
                            generating = false
                        }
                    }
                },
            )
            SecondaryOutlineButton("注入预览", onClick = { showPreview = true })
        }

        Spacer(Modifier.height(8.dp))
        EditorialSwitchRow(
            title = "启用大纲注入",
            subtitle = "开启后按注入深度把大纲块拼入提示词（以注入预览为准）",
            checked = doc?.enabled == true,
            onCheckedChange = { v ->
                scope.launch {
                    if (doc == null && v) {
                        onMessage("请先添加至少一幕", true)
                    } else {
                        service.setOutlineEnabled(chatId, v)
                    }
                }
            },
        )
    }

    editingAct?.let { act ->
        ActEditDialog(act, onDismiss = { editingAct = null }, onSave = { next ->
            editingAct = null
            scope.launch {
                service.updateAct(chatId, next)
                onMessage("已保存幕 ${next.actNumber}", false)
            }
        }, onDelete = {
            editingAct = null
            scope.launch {
                service.deleteAct(chatId, act.id)
                onMessage("已删除幕", false)
            }
        })
    }
    if (addingAct) {
        ActEditDialog(null, onDismiss = { addingAct = false }, onSave = { next ->
            addingAct = false
            scope.launch {
                service.addAct(chatId, next.title, next.summary, next.keyBeats)
                onMessage("已添加幕", false)
            }
        }, onDelete = null)
    }
    if (showPreview) {
        InjectionPreviewDialog(service.injectionPreview(chatId), onDismiss = { showPreview = false })
    }
}

@Composable
private fun ActEditDialog(
    act: StoryOutlineAct?,
    onDismiss: () -> Unit,
    onSave: (StoryOutlineAct) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val palette = StminiThemeTokens.palette
    var title by remember { mutableStateOf(act?.title.orEmpty()) }
    var summary by remember { mutableStateOf(act?.summary.orEmpty()) }
    var beats by remember { mutableStateOf(act?.keyBeats?.joinToString("\n").orEmpty()) }
    var statusIndex by remember { mutableStateOf(StoryActStatus.entries.indexOf(act?.status ?: StoryActStatus.PLANNED)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text(if (act == null) "添加幕" else "编辑幕", color = palette.ink, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                EditorialTextField(title, { title = it }, label = "幕标题")
                EditorialTextField(summary, { summary = it }, label = "本幕梗概")
                EditorialTextField(beats, { beats = it }, label = "关键节拍（每行一条）")
                Text("状态", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                SunkenSegmentedBar(
                    items = StoryActStatus.entries.map { it.labelZh },
                    selectedIndex = statusIndex,
                    onSelect = { statusIndex = it },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val base = act ?: StoryOutlineAct(id = "", actNumber = 0, title = "", summary = "")
                onSave(
                    base.copy(
                        title = title.trim(),
                        summary = summary.trim(),
                        keyBeats = beats.lines().map { it.trim() }.filter { it.isNotEmpty() },
                        status = StoryActStatus.entries[statusIndex],
                    ),
                )
            }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            Row {
                onDelete?.let {
                    TextButton(onClick = it) { Text("删除", color = palette.clay) }
                }
                TextButton(onClick = onDismiss) { Text("取消", color = palette.secondary) }
            }
        },
    )
}

// ---------- 子页 3：Ena 剧情规划 ----------

@Composable
private fun EnaPlannerTab(
    service: XiaobaiCreativeSuiteService,
    state: XiaobaiCreativeState,
    chatId: String,
    onMessage: (String, Boolean) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val cfg = state.enaConfig
    val plan = state.enaPlansByChat[chatId]
    var hint by remember { mutableStateOf("") }
    var planDraft by remember(plan?.planText) { mutableStateOf(plan?.planText.orEmpty()) }
    var generating by remember { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }

    suspend fun context(): String = buildCreativeContextFromHost(chatId, service)

    EditorialCard(contentPadding = PaddingValues(16.dp)) {
        Text("Ena 剧情规划", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
        Spacer(Modifier.height(8.dp))

        Text("风格", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
        SunkenSegmentedBar(
            items = EnaPlannerStyle.entries.map { it.labelZh },
            selectedIndex = EnaPlannerStyle.entries.indexOf(cfg.style),
            onSelect = { idx -> scope.launch { service.setEnaConfig { it.copy(style = EnaPlannerStyle.entries[idx]) } } },
        )
        if (cfg.style == EnaPlannerStyle.CUSTOM) {
            var custom by remember(cfg.customDirective) { mutableStateOf(cfg.customDirective) }
            EditorialTextField(custom, { custom = it }, label = "自定义风格指令")
            TextButton(onClick = { scope.launch { service.setEnaConfig { it.copy(customDirective = custom) } } }) {
                Text("保存指令", color = palette.secondary)
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("上下文过滤", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
        Text("最近 ${cfg.contextWindowFloors} 楼 · ${cfg.maxContextChars} 字符上限", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SecondaryOutlineButton("-", onClick = { scope.launch { service.setEnaConfig { it.copy(contextWindowFloors = (it.contextWindowFloors - 2).coerceIn(2, 40)) } } })
            SecondaryOutlineButton("+", onClick = { scope.launch { service.setEnaConfig { it.copy(contextWindowFloors = (it.contextWindowFloors + 2).coerceIn(2, 40)) } } })
            Spacer(Modifier.weight(1f))
        }
        EditorialSwitchRow(
            title = "忽略隐藏楼层",
            checked = cfg.ignoreHiddenMessages,
            onCheckedChange = { v -> scope.launch { service.setEnaConfig { it.copy(ignoreHiddenMessages = v) } } },
        )
        EditorialSwitchRow(
            title = "剥离 HTML 与代码块",
            checked = cfg.stripHtmlBlocks,
            onCheckedChange = { v -> scope.launch { service.setEnaConfig { it.copy(stripHtmlBlocks = v) } } },
        )
        EditorialSwitchRow(
            title = "每轮结束后自动消费规划",
            subtitle = "下一轮生成前自动清除已注入的规划",
            checked = cfg.autoConsumeAfterTurn,
            onCheckedChange = { v -> scope.launch { service.setEnaConfig { it.copy(autoConsumeAfterTurn = v) } } },
        )

        HairlineDivider()
        EditorialTextField(hint, { hint = it }, label = "下一节拍提示（可选）")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryCtaButton(if (generating) "生成中…" else "生成本轮剧情规划", enabled = !generating, onClick = {
                scope.launch {
                    generating = true
                    try {
                        when (val r = service.generateEnaPlan(chatId, context(), hint, state.outlinesByChat[chatId], XiaobaiCreativeHost.llmInvoker ?: defaultInvoker())) {
                            is DomainResult.Ok -> onMessage("已生成剧情规划", false)
                            is DomainResult.Err -> onMessage(r.error.message, true)
                        }
                    } finally {
                        generating = false
                    }
                }
            })
            SecondaryOutlineButton("合并预览", onClick = { showPreview = true })
        }

        if (plan != null) {
            Spacer(Modifier.height(8.dp))
            Text("本轮规划（可编辑）", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            EditorialTextField(planDraft, { planDraft = it }, label = "规划文本")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryOutlineButton("保存编辑", onClick = { scope.launch { service.updateEnaPlanText(chatId, planDraft) } })
                SecondaryOutlineButton(if (plan.activeForInjection) "取消下轮注入" else "启用下轮注入", onClick = {
                    scope.launch {
                        service.setEnaPlanActive(chatId, !plan.activeForInjection)
                        onMessage(if (!plan.activeForInjection) "已启用下轮注入" else "已取消注入", false)
                    }
                })
                SecondaryOutlineButton("清除", onClick = {
                    scope.launch {
                        service.clearEnaPlan(chatId)
                        onMessage("已清除规划", false)
                    }
                })
            }
        }
    }
    if (showPreview) {
        InjectionPreviewDialog(service.injectionPreview(chatId), onDismiss = { showPreview = false })
    }
}

@Composable
private fun InjectionPreviewDialog(preview: com.stmini.core.model.CreativeInjectionPreview, onDismiss: () -> Unit) {
    val palette = StminiThemeTokens.palette
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("注入预览", color = palette.ink, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (preview.combinedPrompt.isBlank()) {
                    Text("当前没有启用的大纲或规划注入。", color = palette.tertiary, style = MaterialTheme.typography.bodySmall)
                }
                if (preview.outlineBlock.isNotBlank()) {
                    Text("大纲块", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Text(preview.outlineBlock, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                }
                if (preview.enaBlock.isNotBlank()) {
                    Text("Ena 规划块", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Text(preview.enaBlock, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭", color = palette.ink) } },
    )
}

private fun defaultInvoker(): suspend (String, String, SecondaryTextApiBinding) -> DomainResult<String> =
    { _, _, _ -> DomainResult.Err(DomainError.AuthOrConfig("xiaobaix_creative_no_llm", "LLM 调用器尚未接入（等待协调者注入），请先在设置中配置 AI 连接。")) }

/**
 * 协调者入口：从 ChatScreen 溢出菜单直接打开指定聊天的剧情创作对话框。
 */
@Composable
fun XiaobaiCreativeDialog(
    container: StminiAppContainer,
    chatId: String,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            shape = StminiShapes.Large,
            color = StminiThemeTokens.palette.canvas,
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                EditorialHeader(title = "剧情创作", useDisplayStyle = false, trailing = {
                    SecondaryOutlineButton("关闭", onClick = onDismiss)
                })
                XiaobaiCreativeSection(container = container, chatId = chatId, onMessage = { _, _ -> })
            }
        }
    }
}
