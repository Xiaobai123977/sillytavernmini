package com.stmini.app.feature.settings

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.AppearancePreference
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.ImageBackendKind
import com.stmini.core.model.TtsEngineKind

@Composable
fun SettingsScreen(
    container: StminiAppContainer,
    onOpenAi: (() -> Unit)? = null,
    onOpenImageGen: (() -> Unit)? = null,
    onOpenSpeech: (() -> Unit)? = null,
    onOpenBackup: (() -> Unit)? = null,
    onOpenAppearance: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val palette = StminiThemeTokens.palette
    val prefs = remember(context) { context.getSharedPreferences("stmini_ui", Context.MODE_PRIVATE) }
    val vm = remember(container, prefs) {
        SettingsViewModel(
            container,
            object : AppearanceStore {
                override fun read() = prefs.getString("appearance", "跟随系统") ?: "跟随系统"
                override fun write(value: String) {
                    prefs.edit().putString("appearance", value).apply()
                    AppearancePreference.mode = value
                }
            },
        )
    }
    val state by vm.state.collectAsState()
    val providers by container.aiGatewayFacade.providers.collectAsState()
    val poolEntries by container.aiGatewayFacade.poolEntries.collectAsState()
    val imageConfig by container.imageGenFacade.config.collectAsState()
    val speechConfig by container.speechFacade.config.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val sessions by container.chatFacade.sessions.collectAsState()

    val aiSummary = remember(providers, poolEntries) {
        if (providers.isEmpty()) "尚未配置 AI 厂商"
        else "${providers.size} 个厂商 · ${poolEntries.size} 个模型"
    }
    val imageSummary = remember(imageConfig) {
        when (imageConfig.backend) {
            ImageBackendKind.NAI -> {
                val active = imageConfig.naiPlans.firstOrNull()?.name ?: "未设方案"
                "NovelAI · $active"
            }
            ImageBackendKind.COMFYUI -> {
                val active = imageConfig.comfyPresets.firstOrNull()?.name ?: "未设预设"
                "ComfyUI · $active"
            }
        }
    }
    val speechSummary = remember(speechConfig) {
        val engineLabel = if (speechConfig.engine == TtsEngineKind.SYSTEM) "系统朗读" else "OpenAI 兼容 TTS"
        "$engineLabel · ${speechConfig.speed}x"
    }
    val backupSummary = remember(characters, sessions) {
        "${characters.size} 张角色卡 · ${sessions.size} 段对话 · 无损 ZIP"
    }
    val appearanceSummary = when (state.appearance) {
        "浅色" -> "暖纸浅色"
        "深色" -> "暖炭深色"
        else -> "跟随系统"
    }

    Column(Modifier.fillMaxSize().background(palette.canvas)) {
        EditorialHeader(
            title = "设置",
            kicker = "SETTINGS",
            subtitle = "核心能力 · 数据管理 · 显示偏好",
        )
        HairlineDivider()

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            SettingsGroupCard(title = "核心能力") {
                SettingsGroupRow(
                    title = "AI 连接与模型池",
                    subtitle = aiSummary,
                    leadingIcon = StminiIcons.Chat,
                    onClick = onOpenAi ?: {},
                )
                SettingsGroupRow(
                    title = "柏宝绘出图渠道",
                    subtitle = imageSummary,
                    leadingIcon = StminiIcons.Image,
                    onClick = onOpenImageGen ?: {},
                )
                SettingsGroupRow(
                    title = "语音朗读（TTS）",
                    subtitle = speechSummary,
                    leadingIcon = StminiIcons.Volume,
                    showDivider = false,
                    onClick = onOpenSpeech ?: {},
                )
            }

            SettingsGroupCard(title = "数据管理") {
                SettingsGroupRow(
                    title = "整库无损备份与恢复",
                    subtitle = backupSummary,
                    leadingIcon = StminiIcons.Resources,
                    showDivider = false,
                    onClick = onOpenBackup ?: {},
                )
            }

            SettingsGroupCard(title = "显示偏好") {
                SettingsGroupRow(
                    title = "外观与排版",
                    subtitle = appearanceSummary,
                    leadingIcon = StminiIcons.Settings,
                    showDivider = false,
                    onClick = onOpenAppearance ?: {},
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
