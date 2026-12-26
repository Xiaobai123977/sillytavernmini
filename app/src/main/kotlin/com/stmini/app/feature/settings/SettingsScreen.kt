package com.stmini.app.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.platform.ExtensionRuntimeConfig
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.ImageBackendKind
import com.stmini.core.model.TtsEngineKind

@Composable
fun SettingsScreen(
    container: StminiAppContainer,
    onOpenAi: (() -> Unit)? = null,
    onOpenChatGen: (() -> Unit)? = null,
    onOpenSpeech: (() -> Unit)? = null,
    onOpenImageGen: (() -> Unit)? = null,
    onOpenTavernHelper: (() -> Unit)? = null,
    onOpenXiaobaiX: (() -> Unit)? = null,
    onOpenAppearance: (() -> Unit)? = null,
    onOpenTranslateCaption: (() -> Unit)? = null,
    onOpenBackup: (() -> Unit)? = null,
    onOpenDeveloper: (() -> Unit)? = null,
) {
    val palette = StminiThemeTokens.palette
    val providers by container.aiGatewayFacade.providers.collectAsState()
    val poolEntries by container.aiGatewayFacade.poolEntries.collectAsState()
    val chatGenPrefs by container.chatGenPreferences.collectAsState()
    val displayPrefs by container.displayPreferences.collectAsState()
    val runtimeState by container.extensionFacade.runtimeState.collectAsState()
    val extCfg = remember(runtimeState.settings) { ExtensionRuntimeConfig.fromDocument(runtimeState.settings) }
    val imageConfig by container.imageGenFacade.config.collectAsState()
    val speechConfig by container.speechFacade.config.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val sessions by container.chatFacade.sessions.collectAsState()

    val aiSummary = remember(providers, poolEntries) {
        if (providers.isEmpty()) "尚未配置服务商"
        else "${providers.size} 家服务商 · ${poolEntries.size} 个入池模型"
    }
    val chatGenSummary = remember(chatGenPrefs) {
        val streamLabel = if (chatGenPrefs.streamEnabled) "流式" else "整段"
        "$streamLabel · 上下文 ${chatGenPrefs.maxContextTokens} · 扫描深度 ${chatGenPrefs.worldInfoScanDepth}"
    }
    val speechSummary = remember(speechConfig) {
        val engineLabel = if (speechConfig.engine == TtsEngineKind.SYSTEM) "系统朗读" else "在线语音"
        "$engineLabel · ${formatDecimal(speechConfig.speed)} 倍速"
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
            ImageBackendKind.WEBUI -> {
                "WebUI · " + imageConfig.webUi.baseUrl.removePrefix("http://").removePrefix("https://")
            }
        }
    }
    val thSummary = remember(extCfg) {
        if (!extCfg.tavernRendererEnabled) "前端渲染已关闭"
        else "深度 ${if (extCfg.tavernRenderDepth == 0) "全部" else "${extCfg.tavernRenderDepth} 楼"} · ${extCfg.tavernCodeBlockCollapseMode.labelZh()}"
    }
    val xbSummary = remember(extCfg) {
        if (!extCfg.xiaobaiEnabled) "已关闭"
        else "变量 ${extCfg.xiaobaiVariablesVersion} · ${if (extCfg.xiaobaiCompactBorder) "沉浸布局" else "标准布局"}"
    }
    val appearanceSummary = remember(displayPrefs) {
        "${displayPrefs.themeMode.labelZh()} · 正文 ${formatFloat(displayPrefs.chatFontSizeSp, 1)} 字号 · 缩放 ${formatFloat(displayPrefs.displayScale)}×"
    }
    val backupSummary = remember(characters, sessions, displayPrefs.importedFonts) {
        "${characters.size} 张角色卡 · ${sessions.size} 段对话 · ${displayPrefs.importedFonts.size} 款字体"
    }
    val devSummary = if (extCfg.developerMode) "开发者模式已开启" else "提示词、日志与诊断工具"
    val translateCaptionSummary = "消息翻译 · 图片反推"

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding()) {
        EditorialHeader(
            title = "设置",
            subtitle = "连接、对话、扩展、外观与数据",
        )
        HairlineDivider()

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            SettingsGroupCard(title = "连接与生成") {
                SettingsGroupRow(
                    title = "AI 连接与模型池",
                    subtitle = aiSummary,
                    leadingIcon = StminiIcons.Chat,
                    onClick = onOpenAi ?: {},
                )
                SettingsGroupRow(
                    title = "对话与生成设置",
                    subtitle = chatGenSummary,
                    leadingIcon = StminiIcons.Edit,
                    onClick = onOpenChatGen ?: {},
                )
                if (onOpenTranslateCaption != null) {
                    SettingsGroupRow(
                        title = "翻译与图片反推",
                        subtitle = translateCaptionSummary,
                        leadingIcon = StminiIcons.Resources,
                        showDivider = false,
                        onClick = onOpenTranslateCaption,
                    )
                }
            }

            SettingsGroupCard(title = "语音与绘图") {
                SettingsGroupRow(
                    title = "语音朗读",
                    subtitle = speechSummary,
                    leadingIcon = StminiIcons.Volume,
                    onClick = onOpenSpeech ?: {},
                )
                SettingsGroupRow(
                    title = "柏宝绘出图",
                    subtitle = imageSummary,
                    leadingIcon = StminiIcons.Image,
                    showDivider = false,
                    onClick = onOpenImageGen ?: {},
                )
            }

            SettingsGroupCard(title = "扩展与外观") {
                SettingsGroupRow(
                    title = "酒馆助手",
                    subtitle = thSummary,
                    leadingIcon = StminiIcons.Branch,
                    onClick = onOpenTavernHelper ?: {},
                )
                SettingsGroupRow(
                    title = "小白X",
                    subtitle = xbSummary,
                    leadingIcon = StminiIcons.Resources,
                    onClick = onOpenXiaobaiX ?: {},
                )
                SettingsGroupRow(
                    title = "外观、显示大小与字体",
                    subtitle = appearanceSummary,
                    leadingIcon = StminiIcons.Settings,
                    showDivider = false,
                    onClick = onOpenAppearance ?: {},
                )
            }

            SettingsGroupCard(title = "数据与工具") {
                SettingsGroupRow(
                    title = "整库备份与恢复",
                    subtitle = backupSummary,
                    leadingIcon = StminiIcons.Copy,
                    onClick = onOpenBackup ?: {},
                )
                SettingsGroupRow(
                    title = "开发者与调试工具",
                    subtitle = devSummary,
                    leadingIcon = StminiIcons.Search,
                    showDivider = false,
                    onClick = onOpenDeveloper ?: {},
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
