package com.stmini.app.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.ChatGenPreferences
import com.stmini.core.model.GroupActivationStrategy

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
    var statusText by remember { mutableStateOf<String?>(null) }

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

            SecondaryOutlineButton("恢复默认值", onClick = {
                container.updateChatGenPreferences(ChatGenPreferences())
                statusText = "已恢复默认对话与生成设置"
            })
            Spacer(Modifier.height(24.dp))
        }
    }
}
