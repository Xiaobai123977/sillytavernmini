package com.stmini.app.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.engine.reasoning.ReasoningTemplateCatalog
import com.stmini.core.model.ChatGenPreferences
import com.stmini.core.model.GroupActivationStrategy
import com.stmini.core.model.ReasoningTemplateConfig

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsChatGenScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val prefs by container.chatGenPreferences.collectAsState()

    var maxContextText by remember(prefs.maxContextTokens) { mutableStateOf(prefs.maxContextTokens.toString()) }
    var maxResponseText by remember(prefs.defaultMaxResponseTokens) { mutableStateOf(prefs.defaultMaxResponseTokens?.toString().orEmpty()) }
    var tempText by remember(prefs.defaultTemperature) { mutableStateOf(formatDecimal(prefs.defaultTemperature)) }
    var topPText by remember(prefs.defaultTopP) { mutableStateOf(formatDecimal(prefs.defaultTopP)) }
    var topKText by remember(prefs.defaultTopK) { mutableStateOf(prefs.defaultTopK?.toString().orEmpty()) }
    var presenceText by remember(prefs.defaultPresencePenalty) { mutableStateOf(formatDecimal(prefs.defaultPresencePenalty)) }
    var frequencyText by remember(prefs.defaultFrequencyPenalty) { mutableStateOf(formatDecimal(prefs.defaultFrequencyPenalty)) }
    var wiDepthText by remember(prefs.worldInfoScanDepth) { mutableStateOf(prefs.worldInfoScanDepth.toString()) }
    var wiBudgetText by remember(prefs.worldInfoTokenBudget) { mutableStateOf(prefs.worldInfoTokenBudget.toString()) }
    var wiMaxStepsText by remember(prefs.worldInfoMaxRecursionSteps) { mutableStateOf(prefs.worldInfoMaxRecursionSteps.toString()) }
    var autoRetryAttemptsText by remember(prefs.autoRetryMaxAttempts) { mutableStateOf(prefs.autoRetryMaxAttempts.toString()) }
    var autoRetryDelayText by remember(prefs.autoRetryDelayMs) { mutableStateOf(prefs.autoRetryDelayMs.toString()) }
    var groupAutoDelayText by remember(prefs.groupAutoModeDelayMs) { mutableStateOf(prefs.groupAutoModeDelayMs.toString()) }
    var groupAutoMaxTurnsText by remember(prefs.groupAutoModeMaxTurns) { mutableStateOf(prefs.groupAutoModeMaxTurns.toString()) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var editingCustomTemplate by remember { mutableStateOf<ReasoningTemplateConfig?>(null) }
    var editingCustomTemplateIndex by remember { mutableStateOf(-1) }

    fun saveNumeric() {
        container.updateChatGenPreferences { cur ->
            cur.copy(
                maxContextTokens = (maxContextText.toIntOrNull() ?: cur.maxContextTokens).coerceAtLeast(256),
                defaultMaxResponseTokens = maxResponseText.trim().takeIf(String::isNotEmpty)?.toIntOrNull()?.takeIf { it > 0 },
                defaultTemperature = tempText.trim().takeIf(String::isNotEmpty)?.toDoubleOrNull(),
                defaultTopP = topPText.trim().takeIf(String::isNotEmpty)?.toDoubleOrNull(),
                defaultTopK = topKText.trim().takeIf(String::isNotEmpty)?.toIntOrNull()?.takeIf { it > 0 },
                defaultPresencePenalty = presenceText.trim().takeIf(String::isNotEmpty)?.toDoubleOrNull(),
                defaultFrequencyPenalty = frequencyText.trim().takeIf(String::isNotEmpty)?.toDoubleOrNull(),
                worldInfoScanDepth = (wiDepthText.toIntOrNull() ?: cur.worldInfoScanDepth).coerceAtLeast(0),
                worldInfoTokenBudget = (wiBudgetText.toIntOrNull() ?: cur.worldInfoTokenBudget).coerceAtLeast(64),
                worldInfoMaxRecursionSteps = (wiMaxStepsText.toIntOrNull() ?: cur.worldInfoMaxRecursionSteps).coerceAtLeast(0),
                autoRetryMaxAttempts = (autoRetryAttemptsText.toIntOrNull() ?: cur.autoRetryMaxAttempts).coerceIn(0, 5),
                autoRetryDelayMs = (autoRetryDelayText.toLongOrNull() ?: cur.autoRetryDelayMs).coerceIn(200L, 10000L),
                groupAutoModeDelayMs = (groupAutoDelayText.toLongOrNull() ?: cur.groupAutoModeDelayMs).coerceIn(500L, 30000L),
                groupAutoModeMaxTurns = (groupAutoMaxTurnsText.toIntOrNull() ?: cur.groupAutoModeMaxTurns).coerceIn(1, 100),
            )
        }
        statusText = "对话与生成设置已保存并立即生效"
    }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "对话与生成设置",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = {
                PrimaryCtaButton("保存", onClick = { saveNumeric() })
            },
        )
        statusText?.let { msg ->
            Box(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                StatusBanner(msg, onDismiss = { statusText = null })
            }
        }
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("生成参数", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(6.dp))
                EditorialSwitchRow(
                    title = "流式输出",
                    subtitle = "边生成边显示回复内容，体验更连贯",
                    checked = prefs.streamEnabled,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(streamEnabled = v) } },
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(maxContextText, { maxContextText = it }, label = "最大上下文长度", modifier = Modifier.weight(1f))
                    EditorialTextField(
                        maxResponseText, { maxResponseText = it },
                        label = "默认回复上限",
                        placeholder = "留空跟随默认",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text("以下默认采样参数仅在预设与模型节点均未指定时生效（优先级：预设 > 模型节点 > 全局默认）。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(tempText, { tempText = it }, label = "默认温度", placeholder = "留空默认", modifier = Modifier.weight(1f))
                    EditorialTextField(topPText, { topPText = it }, label = "默认 Top-P", placeholder = "留空默认", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(topKText, { topKText = it }, label = "默认 Top-K", placeholder = "留空默认", modifier = Modifier.weight(1f))
                    EditorialTextField(presenceText, { presenceText = it }, label = "话题新颖度", placeholder = "留空默认", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                EditorialTextField(frequencyText, { frequencyText = it }, label = "重复抑制", placeholder = "留空默认")
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("世界书全局默认扫描", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text("单本世界书显式配置的扫描参数将优先于此处默认值。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(wiDepthText, { wiDepthText = it }, label = "扫描深度", modifier = Modifier.weight(1f))
                    EditorialTextField(wiBudgetText, { wiBudgetText = it }, label = "词元预算", modifier = Modifier.weight(1f))
                    EditorialTextField(wiMaxStepsText, { wiMaxStepsText = it }, label = "最大递归步数", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(6.dp))
                EditorialSwitchRow(
                    title = "默认递归扫描",
                    checked = prefs.worldInfoRecursive,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(worldInfoRecursive = v) } },
                )
                EditorialSwitchRow(
                    title = "默认区分大小写",
                    checked = prefs.worldInfoCaseSensitive,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(worldInfoCaseSensitive = v) } },
                )
                EditorialSwitchRow(
                    title = "默认全词匹配",
                    checked = prefs.worldInfoMatchWholeWords,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(worldInfoMatchWholeWords = v) } },
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("对话交互", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(6.dp))
                EditorialSwitchRow(
                    title = "默认折叠思考过程",
                    checked = prefs.collapseThinkingByDefault,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(collapseThinkingByDefault = v) } },
                )
                EditorialSwitchRow(
                    title = "发送后自动滚至底部",
                    checked = prefs.autoScrollOnSend,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(autoScrollOnSend = v) } },
                )
                EditorialSwitchRow(
                    title = "键盘回车直接发送",
                    checked = prefs.enterToSend,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(enterToSend = v) } },
                )
                Spacer(Modifier.height(8.dp))
                Text("群聊默认激活策略", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(
                    items = GroupActivationStrategy.entries.map { it.labelZh() },
                    selectedIndex = prefs.defaultGroupStrategy.ordinal,
                    onSelect = { idx ->
                        container.updateChatGenPreferences { it.copy(defaultGroupStrategy = GroupActivationStrategy.entries[idx]) }
                    },
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("自动重试与群聊自动对话", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(6.dp))
                EditorialSwitchRow(
                    title = "失败自动重试",
                    subtitle = "遇到网络波动、超时或限流等瞬时错误时自动重试；鉴权与参数错误不重试",
                    checked = prefs.autoRetryEnabled,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(autoRetryEnabled = v) } },
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(autoRetryAttemptsText, { autoRetryAttemptsText = it }, label = "重试次数（0-5）", modifier = Modifier.weight(1f))
                    EditorialTextField(autoRetryDelayText, { autoRetryDelayText = it }, label = "重试间隔（毫秒）", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                EditorialSwitchRow(
                    title = "回复完成提示音",
                    subtitle = "当前会话回复生成完成时播放轻柔提示音",
                    checked = prefs.completionSoundEnabled,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(completionSoundEnabled = v) } },
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(groupAutoDelayText, { groupAutoDelayText = it }, label = "群聊自动对话间隔（毫秒）", modifier = Modifier.weight(1f))
                    EditorialTextField(groupAutoMaxTurnsText, { groupAutoMaxTurnsText = it }, label = "最大轮数（1-100）", modifier = Modifier.weight(1f))
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("多思维链（Reasoning）模板", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text("支持 DeepSeek R1、Claude、Gemini / Thought、Bracketed [think] 与自定义前后缀模板。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                Spacer(Modifier.height(8.dp))
                EditorialSwitchRow(
                    title = "自动解析思维链",
                    subtitle = "优先尝试所选模板，未命中时依次回退内置与自定义模板",
                    checked = prefs.autoParseReasoning,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(autoParseReasoning = v) } },
                )
                EditorialSwitchRow(
                    title = "显示思维链",
                    subtitle = "关闭后解析出的思考过程不再展示",
                    checked = prefs.showReasoning,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(showReasoning = v) } },
                )
                EditorialSwitchRow(
                    title = "隐藏思维链",
                    subtitle = "折叠区域完全隐藏，仅保留正文",
                    checked = prefs.hideReasoning,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(hideReasoning = v) } },
                )
                EditorialSwitchRow(
                    title = "发送提示词时剥离历史思维链",
                    subtitle = "避免把历史推理内容重新发给模型",
                    checked = prefs.stripReasoningFromPrompt,
                    onCheckedChange = { v -> container.updateChatGenPreferences { it.copy(stripReasoningFromPrompt = v) } },
                )
                Spacer(Modifier.height(10.dp))
                Text("当前思维链模板", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                val templateNames = ReasoningTemplateCatalog.templateNames(prefs.customReasoningTemplates)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    templateNames.forEach { templateName ->
                        val selected = prefs.reasoningTemplateName.equals(templateName, ignoreCase = true)
                        SunkenChip(templateName, selected = selected, onClick = {
                            container.updateChatGenPreferences { it.copy(reasoningTemplateName = templateName) }
                        })
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("自定义模板（${prefs.customReasoningTemplates.size}）", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    SecondaryOutlineButton("新增模板", onClick = {
                        editingCustomTemplate = ReasoningTemplateConfig(
                            name = "自定义${prefs.customReasoningTemplates.size + 1}",
                            prefix = "",
                            suffix = "",
                        )
                        editingCustomTemplateIndex = -1
                    })
                }
                if (prefs.customReasoningTemplates.isEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text("尚未添加自定义模板。可新增任意前缀/后缀包装的推理标签。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                }
                prefs.customReasoningTemplates.forEachIndexed { idx, template ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(template.name, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                            Text(
                                "前缀 ${template.prefix} · 后缀 ${template.suffix}${if (template.separator.isNotEmpty()) " · 分隔符 ${template.separator}" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                                maxLines = 2,
                            )
                        }
                        TextButton(onClick = {
                            editingCustomTemplate = template
                            editingCustomTemplateIndex = idx
                        }) { Text("编辑", color = palette.secondary) }
                        TextButton(onClick = {
                            container.updateChatGenPreferences { cur ->
                                val next = cur.customReasoningTemplates.filterIndexed { i, _ -> i != idx }
                                val nextSelected = if (cur.reasoningTemplateName.equals(template.name, ignoreCase = true)) {
                                    ReasoningTemplateCatalog.DEFAULT_TEMPLATE_NAME
                                } else {
                                    cur.reasoningTemplateName
                                }
                                cur.copy(customReasoningTemplates = next, reasoningTemplateName = nextSelected)
                            }
                            statusText = "已删除自定义思维链模板：${template.name}"
                        }) { Text("删除", color = palette.danger) }
                    }
                }
            }

            SecondaryOutlineButton("恢复默认值", onClick = {
                container.updateChatGenPreferences(ChatGenPreferences())
                statusText = "已恢复默认对话与生成设置"
            })
            Spacer(Modifier.height(24.dp))
        }
    }

    editingCustomTemplate?.let { original ->
        var name by remember(original) { mutableStateOf(original.name) }
        var prefix by remember(original) { mutableStateOf(original.prefix) }
        var suffix by remember(original) { mutableStateOf(original.suffix) }
        var separator by remember(original) { mutableStateOf(original.separator) }
        AlertDialog(
            onDismissRequest = {
                editingCustomTemplate = null
                editingCustomTemplateIndex = -1
            },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = {
                Text(
                    if (editingCustomTemplateIndex >= 0) "编辑自定义思维链模板" else "新增自定义思维链模板",
                    style = MaterialTheme.typography.headlineSmall,
                    color = palette.ink,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(name, { name = it }, label = "模板名称")
                    EditorialTextField(prefix, { prefix = it }, label = "前缀（开始标签）")
                    EditorialTextField(suffix, { suffix = it }, label = "后缀（结束标签）")
                    EditorialTextField(separator, { separator = it }, label = "分隔符", placeholder = "可留空")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = name.trim()
                    if (trimmed.isEmpty() || prefix.isEmpty() || suffix.isEmpty()) {
                        statusText = "模板名称、前缀与后缀不能为空"
                    } else {
                        val config = ReasoningTemplateConfig(trimmed, prefix, suffix, separator)
                        val editingIdx = editingCustomTemplateIndex
                        container.updateChatGenPreferences { cur ->
                            val list = cur.customReasoningTemplates.toMutableList()
                            if (editingIdx in list.indices) list[editingIdx] = config else list.add(config)
                            val deduped = list.distinctBy { it.name.lowercase() }
                            val nextSelected = when {
                                cur.reasoningTemplateName.equals(original.name, ignoreCase = true) -> trimmed
                                cur.reasoningTemplateName.equals(ReasoningTemplateCatalog.CUSTOM, ignoreCase = true) -> trimmed
                                else -> cur.reasoningTemplateName
                            }
                            cur.copy(customReasoningTemplates = deduped, reasoningTemplateName = nextSelected)
                        }
                        statusText = "已保存自定义思维链模板：$trimmed"
                        editingCustomTemplate = null
                        editingCustomTemplateIndex = -1
                    }
                }) {
                    Text("确定", color = palette.ink, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    editingCustomTemplate = null
                    editingCustomTemplateIndex = -1
                }) { Text("取消", color = palette.secondary) }
            },
        )
    }
}
