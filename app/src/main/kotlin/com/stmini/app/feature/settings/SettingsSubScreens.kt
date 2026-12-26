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

    var ttsEngine by remember { mutableStateOf(speechConfig.engine) }
    var ttsAuto by remember { mutableStateOf(speechConfig.autoSpeak) }
    var ttsUrl by remember { mutableStateOf(speechConfig.baseUrl) }
    var ttsModel by remember { mutableStateOf(speechConfig.model) }
    var ttsVoice by remember { mutableStateOf(speechConfig.voice) }
    var ttsSpeed by remember { mutableStateOf(formatDecimal(speechConfig.speed)) }
    var ttsKey by remember { mutableStateOf("") }
    var edgeVoice by remember { mutableStateOf(speechConfig.edgeVoice) }
    var edgePitch by remember { mutableStateOf(speechConfig.edgePitch) }
    var azureRegion by remember { mutableStateOf(speechConfig.azureRegion) }
    var voiceMap by remember { mutableStateOf(speechConfig.voiceMap) }
    var mapKeyInput by remember { mutableStateOf("") }
    var mapVoiceInput by remember { mutableStateOf("") }

    var sttEngine by remember { mutableStateOf(speechConfig.sttEngine) }
    var sttBaseUrl by remember { mutableStateOf(speechConfig.sttBaseUrl) }
    var sttPath by remember { mutableStateOf(speechConfig.sttPath) }
    var sttModel by remember { mutableStateOf(speechConfig.sttModel) }
    var sttLanguage by remember { mutableStateOf(speechConfig.sttLanguage) }
    var sttKey by remember { mutableStateOf("") }
    var sttKeyCleared by remember { mutableStateOf(false) }

    var edgeVoices by remember { mutableStateOf(EdgeVoiceListHolder.voices) }
    var fetchingVoices by remember { mutableStateOf(false) }
    var characters by remember { mutableStateOf<List<CharacterSummary>>(emptyList()) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        when (val r = container.characterFacade.listPage(PageRequest(limit = 200))) {
            is DomainResult.Ok -> characters = r.value.items
            is DomainResult.Err -> Unit
        }
        val listed = container.speechFacade.listVoices()
        if (listed is DomainResult.Ok && listed.value.isNotEmpty()) edgeVoices = listed.value
    }

    fun buildConfig(): SpeechConfig? = try {
        speechConfig.rebuild(
            engine = ttsEngine, autoSpeak = ttsAuto, baseUrl = ttsUrl,
            model = ttsModel, voice = ttsVoice, speed = ttsSpeed.toDoubleOrNull() ?: 1.0,
            hasApiKey = ttsKey.isNotBlank() || speechConfig.hasApiKey,
            edgeVoice = edgeVoice, edgePitch = edgePitch, azureRegion = azureRegion,
            voiceMap = voiceMap,
            sttEngine = sttEngine, sttBaseUrl = sttBaseUrl, sttPath = sttPath,
            sttModel = sttModel, sttLanguage = sttLanguage,
            hasSttApiKey = !sttKeyCleared && (sttKey.isNotBlank() || speechConfig.hasSttApiKey),
        )
    } catch (e: Exception) {
        statusText = "语音配置无效：${e.message}"; statusError = true; null
    }

    suspend fun persistAll(showToast: Boolean = true): Boolean {
        val next = buildConfig() ?: return false
        when (val r = vm.saveSpeech(next, ttsKey)) {
            is DomainResult.Err -> { statusText = r.error.message; statusError = true; return false }
            is DomainResult.Ok -> Unit
        }
        val sttUpdate: SecretUpdate = when {
            sttKeyCleared -> SecretUpdate.Clear
            sttKey.isNotBlank() -> SecretUpdate.Set(SecretMaterial.of(sttKey))
            else -> SecretUpdate.Keep
        }
        if (sttUpdate != SecretUpdate.Keep) {
            (container.speechConfigRepository as? com.stmini.app.platform.PersistentSpeechConfigRepository)?.saveSttSecret(sttUpdate)
        }
        ttsKey = ""
        sttKey = ""
        sttKeyCleared = false
        if (showToast) { statusText = "语音设置已保存"; statusError = false }
        return true
    }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "语音朗读与输入",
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
                Text("语音合成来源", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(8.dp))
                SunkenSegmentedBar(TtsEngineKind.entries.map { it.labelZh() }, ttsEngine.ordinal, { ttsEngine = TtsEngineKind.entries[it] })
                Spacer(Modifier.height(10.dp))
                Text("自动朗读", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(AutoSpeakMode.entries.map { it.labelZh() }, ttsAuto.ordinal, { ttsAuto = AutoSpeakMode.entries[it] })

                when (ttsEngine) {
                    TtsEngineKind.SYSTEM -> {
                        Spacer(Modifier.height(10.dp))
                        Text("使用 Android 系统自带朗读引擎，无需联网与密钥。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                        Spacer(Modifier.height(8.dp))
                        EditorialTextField(ttsVoice, { ttsVoice = it }, label = "系统音色名（可选，留空跟随系统）")
                    }
                    TtsEngineKind.EDGE_TTS -> {
                        Spacer(Modifier.height(10.dp))
                        Text("微软 Edge 大声朗读接口 · 完全免费 · 无需 API 密钥", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                        Spacer(Modifier.height(8.dp))
                        EditorialTextField(edgeVoice, { edgeVoice = it }, label = "Edge 声线 ShortName", placeholder = "zh-CN-XiaoxiaoNeural")
                        Spacer(Modifier.height(6.dp))
                        Text("常用音色快选：", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        Spacer(Modifier.height(4.dp))
                        SunkenSegmentedBar(
                            edgeVoices.take(16).map { it.displayName.substringBefore(" · ") },
                            edgeVoices.indexOfFirst { it.id == edgeVoice }.coerceAtLeast(0).let { idx -> if (edgeVoices.getOrNull(idx)?.id == edgeVoice) idx else -1 },
                            { edgeVoice = edgeVoices[it].id },
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorialTextField(edgePitch, { edgePitch = it }, label = "音调（如 +0Hz / +5Hz / -5Hz）", modifier = Modifier.weight(1f))
                            EditorialTextField(ttsSpeed, { ttsSpeed = it }, label = "语速（0.25–4.0）", modifier = Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(8.dp))
                        SecondaryOutlineButton(
                            text = if (fetchingVoices) "正在拉取在线音色…" else "从微软拉取最新完整声线列表",
                            enabled = !fetchingVoices,
                            onClick = {
                                scope.launch {
                                    fetchingVoices = true
                                    val remote = withContext(Dispatchers.IO) {
                                        runCatching { com.stmini.core.llm.EdgeTtsClient().fetchLiveVoices() }.getOrNull()
                                    }
                                    fetchingVoices = false
                                    if (remote is DomainResult.Ok && remote.value.isNotEmpty()) {
                                        edgeVoices = remote.value
                                        EdgeVoiceListHolder.voices = remote.value
                                        statusText = "已拉取 ${remote.value.size} 个在线声线"; statusError = false
                                    } else {
                                        statusText = "在线声线拉取失败，已保留内置精选音色"; statusError = true
                                    }
                                }
                            },
                        )
                    }
                    TtsEngineKind.OPENAI_COMPATIBLE -> {
                        Spacer(Modifier.height(10.dp))
                        EditorialTextField(ttsUrl, { ttsUrl = it }, label = "接口地址（支持 http:// 本地服务）", placeholder = "http://127.0.0.1:8080/v1")
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(ttsModel, { ttsModel = it }, label = "语音模型", placeholder = "tts-1")
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(ttsKey, { ttsKey = it }, label = "访问密钥（本地服务可留空）")
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorialTextField(ttsVoice, { ttsVoice = it }, label = "音色", placeholder = "alloy", modifier = Modifier.weight(1f))
                            EditorialTextField(ttsSpeed, { ttsSpeed = it }, label = "语速（0.25–4.0）", modifier = Modifier.weight(1f))
                        }
                    }
                    TtsEngineKind.ELEVENLABS -> {
                        Spacer(Modifier.height(10.dp))
                        EditorialTextField(ttsUrl, { ttsUrl = it }, label = "接口地址（留空使用官方 https://api.elevenlabs.io）", placeholder = "https://api.elevenlabs.io")
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(ttsVoice, { ttsVoice = it }, label = "Voice ID", placeholder = "21m00Tcm4TlvDq8ikWAM")
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(ttsModel, { ttsModel = it }, label = "模型 ID", placeholder = "eleven_multilingual_v2")
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(ttsKey, { ttsKey = it }, label = "xi-api-key 密钥（留空保持不变）")
                    }
                    TtsEngineKind.AZURE_TTS -> {
                        Spacer(Modifier.height(10.dp))
                        EditorialTextField(azureRegion, { azureRegion = it }, label = "Azure 区域（如 eastasia / eastus）")
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(ttsVoice, { ttsVoice = it }, label = "Azure 音色 ShortName", placeholder = "zh-CN-XiaoxiaoNeural")
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(ttsKey, { ttsKey = it }, label = "Ocp-Apim-Subscription-Key（留空保持不变）")
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(ttsSpeed, { ttsSpeed = it }, label = "语速（0.25–4.0）")
                    }
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("角色声线映射（Voice Map）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text("为特定角色或说话人指定专属音色 ID，优先级高于全局默认音色。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                Spacer(Modifier.height(8.dp))
                if (voiceMap.isEmpty()) {
                    Text("暂未设置专属声线", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                } else {
                    voiceMap.entries.toList().forEach { (k, v) ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(k, style = MaterialTheme.typography.labelLarge, color = palette.ink)
                                Text(v, style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                            }
                            TextButton(onClick = {
                                scope.launch {
                                    container.speechFacade.setCharacterVoice(k, null)
                                    voiceMap = voiceMap - k
                                }
                            }) { Text("移除", color = palette.danger) }
                        }
                        HairlineDivider()
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (characters.isNotEmpty()) {
                    SunkenSegmentedBar(
                        characters.take(8).map { it.name },
                        characters.indexOfFirst { it.id.value == mapKeyInput || it.name == mapKeyInput },
                        { val ch = characters[it]; mapKeyInput = ch.id.value },
                    )
                    Spacer(Modifier.height(6.dp))
                }
                EditorialTextField(mapKeyInput, { mapKeyInput = it }, label = "角色 ID 或说话人名称", placeholder = "角色 ID / 角色名")
                Spacer(Modifier.height(6.dp))
                EditorialTextField(mapVoiceInput, { mapVoiceInput = it }, label = "专属音色 ID", placeholder = if (ttsEngine == TtsEngineKind.ELEVENLABS) "Voice ID" else "如 zh-CN-YunxiNeural")
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton(text = "添加 / 更新映射", onClick = {
                        scope.launch {
                            val voiceValue = mapVoiceInput.trim()
                            if (mapKeyInput.isBlank() || voiceValue.isEmpty()) {
                                statusText = "请填写角色标识与音色 ID"; statusError = true
                            } else if (container.speechFacade.setCharacterVoice(mapKeyInput, voiceValue) is DomainResult.Ok) {
                                voiceMap = voiceMap + (mapKeyInput.trim() to voiceValue)
                                mapKeyInput = ""; mapVoiceInput = ""
                                statusText = "已保存专属声线映射"; statusError = false
                            }
                        }
                    })
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("语音转文字（输入）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(8.dp))
                SunkenSegmentedBar(SttEngineKind.entries.map { it.labelZh() }, sttEngine.ordinal, { sttEngine = SttEngineKind.entries[it] })
                Spacer(Modifier.height(8.dp))
                if (sttEngine == SttEngineKind.SYSTEM) {
                    Text("点击聊天输入框旁的麦克风按钮即可直接语音听写；需系统具备语音识别服务。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(sttLanguage, { sttLanguage = it }, label = "识别语言", placeholder = "zh")
                } else {
                    Text("兼容 OpenAI Whisper / faster-whisper / whisper.cpp 接口，本地局域网服务可留空密钥。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                    Spacer(Modifier.height(8.dp))
                    EditorialTextField(sttBaseUrl, { sttBaseUrl = it }, label = "Whisper 接口地址（支持 http://）", placeholder = "http://192.168.1.100:8000/v1")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(sttPath, { sttPath = it }, label = "转录路径", placeholder = "/audio/transcriptions")
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(sttModel, { sttModel = it }, label = "模型", placeholder = "whisper-1", modifier = Modifier.weight(1f))
                        EditorialTextField(sttLanguage, { sttLanguage = it }, label = "语言", placeholder = "zh", modifier = Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(sttKey, { sttKey = it }, label = if (speechConfig.hasSttApiKey && !sttKeyCleared) "API 密钥（已保存，留空保持不变）" else "API 密钥（可留空）")
                    if (speechConfig.hasSttApiKey || sttKeyCleared) {
                        Spacer(Modifier.height(4.dp))
                        TextButton(onClick = { sttKeyCleared = !sttKeyCleared; if (sttKeyCleared) sttKey = "" }) {
                            Text(if (sttKeyCleared) "撤销清除密钥" else "清除已保存的 STT 密钥", color = palette.secondary)
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryCtaButton("保存语音设置", onClick = { scope.launch { persistAll(true) } })
                SecondaryOutlineButton("试听", onClick = {
                    scope.launch {
                        persistAll(false)
                        val r = vm.previewSpeech(if (ttsEngine == TtsEngineKind.EDGE_TTS) "你好，这是 Edge 语音朗读试听。" else "语音朗读测试")
                        if (r is DomainResult.Err) { statusText = r.error.message; statusError = true }
                    }
                })
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private object EdgeVoiceListHolder {
    @Volatile var voices: List<VoiceInfo> = com.stmini.core.llm.EdgeTtsClient().curatedVoices()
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
    appearanceStore: com.stmini.app.platform.AppearanceAndThemeStore? = null,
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

            // ---------- Batch 8B (P2-04): 外观主题与背景 ----------
            if (appearanceStore != null) {
                val store = appearanceStore
                val appearanceConfig by store.config.collectAsState()

                val backgroundImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    scope.launch {
                        val loaded = withContext(Dispatchers.IO) {
                            runCatching {
                                val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                                    if (c.moveToFirst()) c.getString(0) else null
                                } ?: "背景图.png"
                                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                                    ?: error("无法读取所选图片")
                                name to bytes
                            }
                        }
                        val (name, bytes) = loaded.getOrElse {
                            statusText = it.message ?: "读取背景图失败"
                            statusError = true
                            return@launch
                        }
                        when (val r = store.saveBackground(
                            scope = com.stmini.app.platform.BackgroundScope.GLOBAL,
                            fileName = name,
                            bytes = bytes,
                            opacity = appearanceConfig.globalBackground?.opacity ?: 0.28f,
                            blurDp = appearanceConfig.globalBackground?.blurDp ?: 0f,
                        )) {
                            is DomainResult.Ok -> { statusText = "已保存全局聊天背景「${r.value.displayName}」"; statusError = false }
                            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                        }
                    }
                }

                var themeImportJson by remember { mutableStateOf("") }
                var showThemeImport by remember { mutableStateOf(false) }

                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Text("外观主题与背景", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    Spacer(Modifier.height(10.dp))

                    Text("主题预设", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        store.builtInPresets.forEach { preset ->
                            SunkenChip(preset.name, selected = appearanceConfig.activePresetId == preset.id, onClick = {
                                when (val r = store.setActivePreset(preset.id)) {
                                    is DomainResult.Ok -> { statusText = "已切换主题预设「${preset.name}」"; statusError = false }
                                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                }
                            })
                        }
                        appearanceConfig.customPresets.forEach { preset ->
                            SunkenChip(preset.name, selected = appearanceConfig.activePresetId == preset.id, onClick = {
                                when (val r = store.setActivePreset(preset.id)) {
                                    is DomainResult.Ok -> { statusText = "已切换主题预设「${preset.name}」"; statusError = false }
                                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                }
                            })
                            SecondaryOutlineButton("删除", destructive = true, onClick = {
                                when (val r = store.deleteCustomPreset(preset.id)) {
                                    is DomainResult.Ok -> { statusText = "已删除自定义预设「${preset.name}」"; statusError = false }
                                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                }
                            })
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton("导入主题 JSON", onClick = { showThemeImport = true })
                        SecondaryOutlineButton("导出当前主题 JSON", onClick = {
                            val json = store.exportPresetJson(appearanceConfig.activePresetId)
                            if (json == null) {
                                statusText = "当前预设不存在，无法导出"; statusError = true
                            } else {
                                themeImportJson = json
                                showThemeImport = true
                                statusText = "已生成主题 JSON，可在下方复制保存"; statusError = false
                            }
                        })
                        SecondaryOutlineButton("另存为预设", onClick = {
                            val current = store.findPreset(appearanceConfig.activePresetId)
                            if (current == null) {
                                statusText = "当前预设不存在，无法另存"; statusError = true
                            } else {
                                when (val r = store.saveCustomPreset(
                                    current.copy(id = "custom_${System.currentTimeMillis()}", name = current.name + "·副本", isBuiltIn = false),
                                )) {
                                    is DomainResult.Ok -> { statusText = "已另存为自定义预设「${r.value.name}」"; statusError = false }
                                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                }
                            }
                        })
                    }

                    Spacer(Modifier.height(10.dp))
                    Text("聊天排版风格", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        com.stmini.app.platform.ChatDisplayStyle.entries.forEach { style ->
                            SunkenChip(style.labelZh, selected = appearanceConfig.chatStyle == style, onClick = {
                                when (val r = store.setChatStyle(style)) {
                                    is DomainResult.Ok -> { statusText = "聊天排版已切换为「${style.labelZh}」"; statusError = false }
                                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                }
                            })
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Text("全局聊天背景图", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Spacer(Modifier.height(6.dp))
                    val globalBg = appearanceConfig.globalBackground
                    Text(
                        if (globalBg == null) "尚未设置背景图（建议小于 16 MB）。"
                        else "当前：${globalBg.displayName} · 不透明度 ${(globalBg.opacity * 100).toInt()}% · 模糊 ${globalBg.blurDp.toInt()}dp",
                        style = MaterialTheme.typography.labelSmall, color = palette.tertiary,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("不透明度：${((globalBg?.opacity ?: 0.28f) * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Slider(
                        value = (globalBg?.opacity ?: 0.28f).coerceIn(0.05f, 0.85f),
                        onValueChange = { v ->
                            if (globalBg != null) store.updateBackgroundStyle(com.stmini.app.platform.BackgroundScope.GLOBAL, v.coerceIn(0.05f, 0.85f), globalBg.blurDp)
                        },
                        valueRange = 0.05f..0.85f,
                        colors = sliderColors,
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                    Text("模糊强度：${(globalBg?.blurDp ?: 0f).toInt()}dp", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Slider(
                        value = (globalBg?.blurDp ?: 0f).coerceIn(0f, 20f),
                        onValueChange = { v ->
                            if (globalBg != null) store.updateBackgroundStyle(com.stmini.app.platform.BackgroundScope.GLOBAL, globalBg.opacity, v.coerceIn(0f, 20f))
                        },
                        valueRange = 0f..20f,
                        colors = sliderColors,
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton("选择背景图", onClick = { backgroundImagePicker.launch("image/*") })
                        if (globalBg != null) {
                            SecondaryOutlineButton("清除背景图", destructive = true, onClick = {
                                when (val r = store.clearBackground(com.stmini.app.platform.BackgroundScope.GLOBAL)) {
                                    is DomainResult.Ok -> { statusText = "已清除全局聊天背景"; statusError = false }
                                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                }
                            })
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Text("卡片自定义 CSS", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "注入 WebView 卡片 <style id=\"stmini-custom-css\">，在主题令牌之后加载，可覆盖卡片样式。上限 128 KB。",
                        style = MaterialTheme.typography.labelSmall, color = palette.tertiary,
                    )
                    Spacer(Modifier.height(6.dp))
                    var cssDraft by remember(appearanceConfig.customCardCss) { mutableStateOf(appearanceConfig.customCardCss) }
                    EditorialTextField(
                        value = cssDraft,
                        onValueChange = { cssDraft = it },
                        label = "自定义 CSS（多行）",
                        modifier = Modifier.fillMaxWidth().height(160.dp),
                        singleLine = false,
                        maxLines = 10,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton("保存 CSS", onClick = {
                            when (val r = store.setCustomCardCss(cssDraft)) {
                                is DomainResult.Ok -> { statusText = "卡片自定义 CSS 已保存"; statusError = false }
                                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                            }
                        })
                        SecondaryOutlineButton("清空", destructive = true, onClick = {
                            cssDraft = ""
                            when (val r = store.setCustomCardCss("")) {
                                is DomainResult.Ok -> { statusText = "卡片自定义 CSS 已清空"; statusError = false }
                                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                            }
                        })
                    }
                }

                if (showThemeImport) {
                    AlertDialog(
                        onDismissRequest = { showThemeImport = false },
                        containerColor = palette.surface,
                        titleContentColor = palette.ink,
                        textContentColor = palette.secondary,
                        title = { Text("主题 JSON 导入 / 导出") },
                        text = {
                            Column {
                                Text("粘贴主题 JSON 后点击导入；导出内容也会显示在此处供复制。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                                Spacer(Modifier.height(8.dp))
                                var jsonDraft by remember(showThemeImport) { mutableStateOf(themeImportJson) }
                                EditorialTextField(
                                    value = jsonDraft,
                                    onValueChange = { jsonDraft = it; themeImportJson = it },
                                    label = "主题 JSON",
                                    modifier = Modifier.fillMaxWidth().height(160.dp),
                                    singleLine = false,
                                    maxLines = 10,
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = {
                                        when (val r = store.importPresetJson(themeImportJson)) {
                                            is DomainResult.Ok -> { statusText = "已导入主题预设「${r.value.name}」"; statusError = false; showThemeImport = false }
                                            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                        }
                                    }) { Text("导入", color = palette.ink) }
                                    TextButton(onClick = { showThemeImport = false }) { Text("关闭", color = palette.ink) }
                                }
                            }
                        },
                        confirmButton = {},
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
