package com.stmini.app.feature.settings

import android.content.Context
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.platform.AppThemeMode
import com.stmini.app.platform.DisplayPreferences
import com.stmini.app.theme.AppearancePreference
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberSettingsViewModel(container: StminiAppContainer): SettingsViewModel {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("stmini_ui", Context.MODE_PRIVATE) }
    return remember(container, prefs) {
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
}

@Composable
fun SettingsImageGenScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "柏宝绘出图",
            onBack = onBack,
            useDisplayStyle = false,
        )
        HairlineDivider()
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            SettingsImageGenSection(container) { msg, isErr -> statusText = msg; statusError = isErr }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun SettingsSpeechScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val vm = rememberSettingsViewModel(container)
    val speechConfig by container.speechFacade.config.collectAsState()

    var ttsEngine by remember(speechConfig.engine) { mutableStateOf(speechConfig.engine) }
    var ttsAuto by remember(speechConfig.autoSpeak) { mutableStateOf(speechConfig.autoSpeak) }
    var ttsUrl by remember(speechConfig.baseUrl) { mutableStateOf(speechConfig.baseUrl) }
    var ttsModel by remember(speechConfig.model) { mutableStateOf(speechConfig.model) }
    var ttsVoice by remember(speechConfig.voice) { mutableStateOf(speechConfig.voice) }
    var ttsSpeed by remember(speechConfig.speed) { mutableStateOf(formatDecimal(speechConfig.speed)) }
    var ttsKey by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "语音朗读",
            onBack = onBack,
            useDisplayStyle = false,
        )
        HairlineDivider()
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("朗读引擎", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(TtsEngineKind.entries.map { it.labelZh() }, ttsEngine.ordinal, { ttsEngine = TtsEngineKind.entries[it] })
                Spacer(Modifier.height(10.dp))
                Text("自动朗读", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(AutoSpeakMode.entries.map { it.labelZh() }, ttsAuto.ordinal, { ttsAuto = AutoSpeakMode.entries[it] })
                if (ttsEngine == TtsEngineKind.OPENAI_COMPATIBLE) {
                    Spacer(Modifier.height(10.dp))
                    EditorialTextField(ttsUrl, { ttsUrl = it }, label = "接口地址")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(ttsModel, { ttsModel = it }, label = "语音模型")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(ttsKey, { ttsKey = it }, label = "访问密钥（留空保持不变）")
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val isSystemTts = ttsEngine == TtsEngineKind.SYSTEM
                    EditorialTextField(
                        value = if (isSystemTts) "" else ttsVoice,
                        onValueChange = { if (!isSystemTts) ttsVoice = it },
                        label = "音色",
                        placeholder = if (isSystemTts) "系统朗读跟随系统语音引擎" else "请输入音色名",
                        enabled = !isSystemTts,
                        modifier = Modifier.weight(1f),
                    )
                    EditorialTextField(ttsSpeed, { ttsSpeed = it }, label = "语速（0.25–4.0）", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryCtaButton("保存语音设置", onClick = {
                        scope.launch {
                            val next = runCatching {
                                SpeechConfig.of(
                                    engine = ttsEngine, autoSpeak = ttsAuto, baseUrl = ttsUrl,
                                    model = ttsModel, voice = ttsVoice, speed = ttsSpeed.toDoubleOrNull() ?: 1.0,
                                    hasApiKey = ttsKey.isNotBlank() || speechConfig.hasApiKey,
                                )
                            }.getOrElse { statusText = "语音配置无效：${it.message}"; statusError = true; return@launch }
                            when (val r = vm.saveSpeech(next, ttsKey)) {
                                is DomainResult.Ok -> { ttsKey = ""; statusText = "语音设置已保存"; statusError = false }
                                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                            }
                        }
                    })
                    SecondaryOutlineButton("试听", onClick = { scope.launch { vm.previewSpeech() } })
                }
            }
        }
    }
}

@Composable
fun SettingsBackupScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    var includeSecrets by remember { mutableStateOf(false) }
    var restoreMode by remember { mutableStateOf(BackupRestoreMode.MERGE) }
    var confirmOverwrite by remember { mutableStateOf(false) }
    var backupReport by remember { mutableStateOf<BackupReport?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var showDataMaidDialog by remember { mutableStateOf(false) }

    val exportBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            when (val r = container.exportBackupToUri(uri, BackupExportOptions(includeSecrets = includeSecrets))) {
                is DomainResult.Ok -> { backupReport = r.value; statusText = "备份导出完成"; statusError = false }
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            }
        }
    }
    val restoreBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            when (val r = container.restoreBackupFromUri(uri, restoreMode)) {
                is DomainResult.Ok -> { backupReport = r.value; statusText = "恢复完成"; statusError = false }
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "整库备份与恢复",
            onBack = onBack,
            useDisplayStyle = false,
        )
        HairlineDivider()
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("导出整库压缩包", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text("完整包含角色卡、高清头像、世界书、对话、记忆、柏宝绘图片、全部偏好设置与已导入自定义字体。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                Spacer(Modifier.height(10.dp))
                EditorialSwitchRow(
                    title = "包含接口密钥",
                    subtitle = if (includeSecrets) "注意：导出的压缩包内含明文密钥，请妥善保管" else "默认不包含密钥，恢复后需手动重填",
                    checked = includeSecrets,
                    onCheckedChange = { includeSecrets = it },
                )
                Spacer(Modifier.height(10.dp))
                PrimaryCtaButton(
                    text = "导出整库备份包",
                    onClick = { exportBackupLauncher.launch("stmini_backup_${System.currentTimeMillis()}.stmini.zip") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("从备份包恢复", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                Spacer(Modifier.height(8.dp))
                SunkenSegmentedBar(
                    items = BackupRestoreMode.entries.map { it.labelZh() },
                    selectedIndex = restoreMode.ordinal,
                    onSelect = { restoreMode = BackupRestoreMode.entries[it] },
                )
                Spacer(Modifier.height(10.dp))
                SecondaryOutlineButton(
                    text = "选择备份包并恢复",
                    onClick = {
                        if (restoreMode == BackupRestoreMode.OVERWRITE) confirmOverwrite = true
                        else restoreBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                    destructive = restoreMode == BackupRestoreMode.OVERWRITE,
                )
            }

            // Batch 7B：数据管家孤儿媒体清理入口
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("数据管家 · 孤儿媒体清理", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text(
                    "扫描并清理不再被任何角色、对话、柏宝绘图片或字体引用的孤立媒体文件。仍在使用的文件绝不会被删除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.secondary,
                )
                Spacer(Modifier.height(10.dp))
                SecondaryOutlineButton(
                    text = "扫描并清理孤立文件",
                    onClick = { showDataMaidDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (showDataMaidDialog) {
        com.stmini.app.feature.resources.DataMaidDialog(
            dataMaid = container.dataMaidScanner,
            onDismiss = { showDataMaidDialog = false },
            onNotify = { msg, isErr -> statusText = msg; statusError = isErr },
        )
    }

    if (confirmOverwrite) {
        ConfirmDeleteDialog(
            title = "确认覆盖恢复整库？",
            message = "覆盖模式将用备份包内的内容替换现有全部数据，建议先导出一份当前备份。",
            confirmText = "继续选择备份包",
            onConfirm = {
                confirmOverwrite = false
                restoreBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            },
            onDismiss = { confirmOverwrite = false },
        )
    }

    backupReport?.let { rep ->
        AlertDialog(
            onDismissRequest = { backupReport = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("备份与恢复报告", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("已处理条目：${rep.restoredKeys}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    Text("已跳过条目：${rep.skippedKeys}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    Text("媒体与字体资源：${rep.blobsCount}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    Text("包含接口密钥：${if (rep.includedSecrets) "是" else "否"}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    if (rep.warnings.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        rep.warnings.forEach { Text("提示：$it", style = MaterialTheme.typography.labelSmall, color = palette.secondary) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { backupReport = null }) { Text("关闭", color = palette.ink) }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAppearanceScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val prefs by container.displayPreferences.collectAsState()
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } ?: "custom-font.ttf"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取所选字体文件")
                    name to bytes
                }
            }
            val (name, bytes) = loaded.getOrElse {
                statusText = it.message ?: "读取字体失败"
                statusError = true
                return@launch
            }
            when (val r = container.importCustomFont(name, bytes)) {
                is DomainResult.Ok -> {
                    statusText = "已导入字体「${r.value.displayName}」"
                    statusError = false
                }
                is DomainResult.Err -> {
                    statusText = r.error.message
                    statusError = true
                }
            }
        }
    }

    val builtinFonts = remember {
        listOf(
            null to "默认宋体（内置）",
            "system_serif" to "系统衬线",
            "system_sans" to "系统无衬线",
            "system_mono" to "系统等宽",
        )
    }

    val sliderColors = SliderDefaults.colors(
        thumbColor = palette.clay,
        activeTrackColor = palette.clay,
        inactiveTrackColor = palette.surfaceSunk,
        activeTickColor = palette.surface,
        inactiveTickColor = palette.hairline,
    )

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "外观、显示大小与字体",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = {
                SecondaryOutlineButton("恢复默认", onClick = {
                    container.updateDisplayPreferences { cur ->
                        DisplayPreferences(importedFonts = cur.importedFonts)
                    }
                    statusText = "已恢复默认显示设置（保留已导入字体）"
                    statusError = false
                })
            },
        )
        HairlineDivider()

        // Pinned live reading preview card with crisp opaque boundary
        Column(Modifier.fillMaxWidth().background(palette.canvas)) {
            Box(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                EditorialCard(contentPadding = PaddingValues(16.dp), backgroundColor = palette.surfaceSunk) {
                    Text("实时阅读预览", style = MaterialTheme.typography.labelMedium, color = palette.tertiary)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "雨后的石板路泛着微光，灯影落在纸页边缘。这一段文字会实时跟随下方主题、显示大小、字号、行距与自定义字体变化。",
                        style = StminiThemeTokens.voiceStyle,
                        color = palette.ink,
                    )
                }
            }
            statusText?.let { msg ->
                Box(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
                    StatusBanner(msg, isError = statusError, onDismiss = { statusText = null })
                }
            }
            HairlineDivider()
        }

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("主题配色", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(8.dp))
                SunkenSegmentedBar(
                    items = AppThemeMode.entries.map { it.labelZh() },
                    selectedIndex = prefs.themeMode.ordinal,
                    onSelect = { idx ->
                        val next = AppThemeMode.entries[idx]
                        container.updateDisplayPreferences { it.copy(themeMode = next) }
                        AppearancePreference.mode = when (next) {
                            AppThemeMode.LIGHT -> "浅色"
                            AppThemeMode.DARK -> "深色"
                            AppThemeMode.SYSTEM -> "跟随系统"
                        }
                    },
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("显示大小与字号", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(10.dp))

                Text("全局显示大小：${formatFloat(prefs.displayScale)}×", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Slider(
                    value = prefs.displayScale.coerceIn(0.85f, 1.20f),
                    onValueChange = { v -> container.updateDisplayPreferences { it.copy(displayScale = v) } },
                    valueRange = 0.85f..1.20f,
                    colors = sliderColors,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )

                Text("对话正文字号：${formatFloat(prefs.chatFontSizeSp, 1)}", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Slider(
                    value = prefs.chatFontSizeSp.coerceIn(13f, 24f),
                    onValueChange = { v -> container.updateDisplayPreferences { it.copy(chatFontSizeSp = v) } },
                    valueRange = 13f..24f,
                    colors = sliderColors,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )

                Text("对话正文行距：${formatFloat(prefs.lineHeightMultiplier)}×", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Slider(
                    value = prefs.lineHeightMultiplier.coerceIn(1.3f, 2.0f),
                    onValueChange = { v -> container.updateDisplayPreferences { it.copy(lineHeightMultiplier = v) } },
                    valueRange = 1.3f..2.0f,
                    colors = sliderColors,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )

                Text("界面文字缩放：${formatFloat(prefs.uiFontScale)}×", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Slider(
                    value = prefs.uiFontScale.coerceIn(0.9f, 1.2f),
                    onValueChange = { v -> container.updateDisplayPreferences { it.copy(uiFontScale = v) } },
                    valueRange = 0.9f..1.2f,
                    colors = sliderColors,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("自定义字体（随备份保存）", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    SecondaryOutlineButton("导入字体", onClick = {
                        fontPicker.launch(arrayOf("font/ttf", "font/otf", "application/x-font-ttf", "application/octet-stream", "*/*"))
                    })
                }
                Spacer(Modifier.height(6.dp))
                Text("支持导入本地 .ttf / .otf 字体文件（单个不超过 32 MB）。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)

                Spacer(Modifier.height(12.dp))
                Text("对话阅读字体", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    builtinFonts.forEach { (id, label) ->
                        SunkenChip(label, selected = prefs.chatFontId == id, onClick = {
                            container.updateDisplayPreferences { it.copy(chatFontId = id) }
                        })
                    }
                    prefs.importedFonts.forEach { f ->
                        SunkenChip(f.displayName, selected = prefs.chatFontId == f.id, onClick = {
                            container.updateDisplayPreferences { it.copy(chatFontId = f.id) }
                        })
                    }
                }

                Spacer(Modifier.height(12.dp))
                Text("界面文字字体", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    builtinFonts.forEach { (id, label) ->
                        SunkenChip(label, selected = prefs.uiFontId == id, onClick = {
                            container.updateDisplayPreferences { it.copy(uiFontId = id) }
                        })
                    }
                    prefs.importedFonts.forEach { f ->
                        SunkenChip(f.displayName, selected = prefs.uiFontId == f.id, onClick = {
                            container.updateDisplayPreferences { it.copy(uiFontId = f.id) }
                        })
                    }
                }

                if (prefs.importedFonts.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    HairlineDivider()
                    Spacer(Modifier.height(8.dp))
                    Text("已导入字体", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    prefs.importedFonts.forEach { meta ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(meta.displayName, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                                Text("${meta.fileName} · ${formatBytesZh(meta.sizeBytes)}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            }
                            SecondaryOutlineButton("删除", onClick = {
                                scope.launch {
                                    when (val r = container.deleteCustomFont(meta.id)) {
                                        is DomainResult.Ok -> { statusText = "已删除字体「${meta.displayName}」"; statusError = false }
                                        is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                    }
                                }
                            }, destructive = true)
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
