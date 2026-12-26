package com.stmini.app.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import kotlinx.coroutines.launch
import com.stmini.core.model.CaptionConfig
import com.stmini.core.model.CaptionProviderKind
import com.stmini.core.model.DomainResult
import com.stmini.core.model.TranslateProviderKind
import com.stmini.core.model.TranslationConfig

/** 目标语言快选芯片。 */
private val TARGET_LANGUAGES = listOf("zh-CN", "zh-TW", "en", "ja", "ko")
private val LANGUAGE_LABELS = listOf("简体中文", "繁體中文", "English", "日本語", "한국어")

/**
 * 宿主挂载点：协调者在 StminiAppContainer 初始化时用一行代码把共享服务实例放进来；
 * 未挂载时设置页使用进程内默认实例（含独立内存存储），保证功能自洽可用。
 */
object TranslateAndCaptionHost {
    @Volatile
    var service: com.stmini.core.engine.facade.TranslateAndCaptionService? = null

    fun resolve(): com.stmini.core.engine.facade.TranslateAndCaptionService {
        service?.let { return it }
        synchronized(this) {
            if (service == null) {
                service = com.stmini.core.engine.facade.TranslateAndCaptionService(
                    translateClient = com.stmini.core.llm.OkHttpTranslateAndCaptionClient(),
                    captionClient = com.stmini.core.llm.OkHttpTranslateAndCaptionClient(),
                    stateStore = com.stmini.core.model.InMemoryTranslateStateStore(),
                )
            }
            return service!!
        }
    }
}

/** 消息翻译 + 多模态图片反推设置页（暖象牙中文编辑风）。 */
@Composable
fun SettingsTranslateCaptionScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val service = TranslateAndCaptionHost.resolve()

    var translation by remember { mutableStateOf(service.translationConfig) }
    var caption by remember { mutableStateOf(service.captionConfig) }
    var customKey by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        service.restore()
        translation = service.translationConfig
        caption = service.captionConfig
    }

    fun saveTranslation(next: TranslationConfig) {
        scope.launch {
            when (val r = service.saveTranslationConfig(next)) {
                is DomainResult.Ok -> {
                    translation = r.value
                    statusText = "翻译设置已保存"; statusError = false
                }
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            }
        }
    }

    fun saveCaption(next: CaptionConfig) {
        scope.launch {
            when (val r = service.saveCaptionConfig(next)) {
                is DomainResult.Ok -> {
                    caption = r.value
                    statusText = "图片反推设置已保存"; statusError = false
                }
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "翻译与图片反推",
            onBack = onBack,
            useDisplayStyle = false,
        )
        HairlineDivider()
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }

            // ---------- 消息翻译 ----------
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("消息翻译", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text(
                    "译文独立保存，绝不改动原文；原文编辑后旧译文自动失效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.secondary,
                )
                Spacer(Modifier.height(10.dp))
                SwitchSettingRow(
                    title = "启用消息翻译",
                    checked = translation.enabled,
                    onChange = { saveTranslation(translation.copy(enabled = it)) },
                )
                Spacer(Modifier.height(8.dp))
                Text("翻译引擎", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(4.dp))
                SunkenSegmentedBar(
                    listOf("Google 免费翻译", "当前聊天模型", "自定义 OpenAI 接口"),
                    translation.provider.ordinal,
                    { saveTranslation(translation.copy(provider = TranslateProviderKind.entries[it])) },
                )
                Spacer(Modifier.height(10.dp))
                Text("目标语言", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(4.dp))
                SunkenSegmentedBar(
                    LANGUAGE_LABELS,
                    TARGET_LANGUAGES.indexOf(translation.targetLanguage),
                    { idx -> saveTranslation(translation.copy(targetLanguage = TARGET_LANGUAGES[idx])) },
                )
                Spacer(Modifier.height(8.dp))
                SwitchSettingRow(
                    title = "自动翻译 AI 回复",
                    checked = translation.autoTranslateIncoming,
                    onChange = { saveTranslation(translation.copy(autoTranslateIncoming = it)) },
                )
                SwitchSettingRow(
                    title = "自动翻译我的消息",
                    checked = translation.autoTranslateOutgoing,
                    onChange = { saveTranslation(translation.copy(autoTranslateOutgoing = it)) },
                )
                SwitchSettingRow(
                    title = "双语对照显示（原文与译文同时展示）",
                    checked = translation.showBothOriginalAndTranslation,
                    onChange = { saveTranslation(translation.copy(showBothOriginalAndTranslation = it)) },
                )
                if (translation.provider == TranslateProviderKind.OPENAI_COMPATIBLE) {
                    Spacer(Modifier.height(8.dp))
                    EditorialTextField(translation.customBaseUrl, { translation = translation.copy(customBaseUrl = it) }, label = "自定义接口地址", placeholder = "https://api.example.com/v1")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(translation.customModel, { translation = translation.copy(customModel = it) }, label = "模型名", placeholder = "gpt-4o-mini")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(customKey, { customKey = it }, label = "API Key（本地服务可留空）")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(translation.customPrompt, { translation = translation.copy(customPrompt = it) }, label = "自定义翻译提示词（留空使用内置保留格式提示词）", singleLine = false, minLines = 2)
                }
            }

            // ---------- 多模态图片反推 ----------
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("多模态图片反推", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text(
                    "模型不支持视觉时，把图片反推成文字描述注入对话上下文。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.secondary,
                )
                Spacer(Modifier.height(10.dp))
                SwitchSettingRow(
                    title = "启用图片反推",
                    checked = caption.enabled,
                    onChange = { saveCaption(caption.copy(enabled = it)) },
                )
                SwitchSettingRow(
                    title = "模型不支持视觉时自动识图反推",
                    checked = caption.autoCaptionWhenModelLacksVision,
                    onChange = { saveCaption(caption.copy(autoCaptionWhenModelLacksVision = it)) },
                )
                Spacer(Modifier.height(8.dp))
                Text("反推来源", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(4.dp))
                SunkenSegmentedBar(
                    listOf("AI 模型池视觉模型", "自定义视觉接口"),
                    caption.provider.ordinal,
                    { saveCaption(caption.copy(provider = CaptionProviderKind.entries[it])) },
                )
                if (caption.provider == CaptionProviderKind.OPENAI_COMPATIBLE_VISION) {
                    Spacer(Modifier.height(8.dp))
                    EditorialTextField(caption.customBaseUrl, { caption = caption.copy(customBaseUrl = it) }, label = "视觉接口地址", placeholder = "https://api.example.com/v1")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(caption.customModel, { caption = caption.copy(customModel = it) }, label = "视觉模型", placeholder = "gpt-4o")
                }
                Spacer(Modifier.height(8.dp))
                EditorialTextField(caption.promptTemplate, { caption = caption.copy(promptTemplate = it) }, label = "反推提示词模板", singleLine = false, minLines = 2)
                Spacer(Modifier.height(6.dp))
                EditorialTextField(caption.injectTemplate, { caption = caption.copy(injectTemplate = it) }, label = "注入格式模板（{{caption}} 为反推结果占位）", placeholder = "[图片内容描述: {{caption}}]")
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SwitchSettingRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val palette = StminiThemeTokens.palette
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = palette.ink, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
