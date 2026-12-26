package com.stmini.app.feature.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.engine.preset.ModernDefaultPresetCatalog
import com.stmini.core.engine.preset.ModernDefaultPresetSeed
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import java.util.UUID

private data class ProviderTemplate(
    val name: String,
    val subtitle: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val wireMode: OpenAiWireMode? = if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null,
)

private val providerTemplates = listOf(
    ProviderTemplate("OpenAI", "官方标准接口", ProviderKind.OPENAI_COMPATIBLE, "https://api.openai.com"),
    ProviderTemplate("DeepSeek", "深度求索", ProviderKind.OPENAI_COMPATIBLE, "https://api.deepseek.com"),
    ProviderTemplate("OpenRouter", "聚合多模型网关", ProviderKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api"),
    ProviderTemplate("Anthropic", "Claude 原生接口", ProviderKind.ANTHROPIC, "https://api.anthropic.com", null),
    ProviderTemplate("Google Gemini", "Gemini 原生接口", ProviderKind.GEMINI, "https://generativelanguage.googleapis.com", null),
    ProviderTemplate("Ollama 本地", "局域网本地服务", ProviderKind.OPENAI_COMPATIBLE, "http://127.0.0.1:11434"),
    ProviderTemplate("LM Studio 本地", "桌面本地推理", ProviderKind.OPENAI_COMPATIBLE, "http://127.0.0.1:1234"),
    ProviderTemplate("自定义 OpenAI 兼容", "中转站或私有端点", ProviderKind.OPENAI_COMPATIBLE, "https://api.example.com"),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAiScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
    onOpenProvider: (ProviderId) -> Unit = {},
    connectionProfileService: com.stmini.core.engine.facade.ConnectionProfileService? = null,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val vm = rememberSettingsViewModel(container)
    val profileService = remember(connectionProfileService) {
        connectionProfileService ?: com.stmini.core.engine.facade.ConnectionProfileHost.resolve()
    }
    val providers by container.aiGatewayFacade.providers.collectAsState()
    val poolEntries by container.aiGatewayFacade.poolEntries.collectAsState()
    val routing by container.aiGatewayFacade.routingConfig.collectAsState()
    val cachedModels by container.providerModels.collectAsState()
    val embeddingSel by container.embeddingSelection.collectAsState()

    var tab by remember { mutableStateOf(0) } // 0 = 模型池, 1 = 服务商
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    fun notify(msg: String, isErr: Boolean) { statusText = msg; statusError = isErr }

    var showTemplateDialog by remember { mutableStateOf(false) }
    var showAddPoolDialog by remember { mutableStateOf(false) }
    var editingPool by remember { mutableStateOf<AiPoolEntry?>(null) }
    var showTimeoutSettings by remember { mutableStateOf(false) }
    var showProfileManager by remember { mutableStateOf(false) }
    var showModernPresets by remember { mutableStateOf(false) }
    var profileStateSnapshot by remember { mutableStateOf(com.stmini.core.model.ConnectionProfilesState()) }
    val profiles = profileStateSnapshot.profiles
    val activeProfileId = profileStateSnapshot.activeProfileId
    val activeProfile = profiles.firstOrNull { it.id == activeProfileId }
    LaunchedEffect(profileService) {
        profileService.restore()
        profileService.state.collect { profileStateSnapshot = it }
    }

    var embedProviderId by remember(embeddingSel) { mutableStateOf(embeddingSel.providerId) }
    var embedModelId by remember(embeddingSel) { mutableStateOf(embeddingSel.modelId) }

    var cooldownText by remember(routing.cooldownSeconds) { mutableStateOf(routing.cooldownSeconds.toString()) }
    var failoverText by remember(routing.maxFailoverAttempts) { mutableStateOf(routing.maxFailoverAttempts.toString()) }
    var connectTimeoutText by remember(routing.connectTimeoutMs) { mutableStateOf(routing.connectTimeoutMs.toString()) }
    var readTimeoutText by remember(routing.readTimeoutMs) { mutableStateOf(routing.readTimeoutMs.toString()) }

    val providerById = remember(providers) { providers.associateBy { it.id } }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = "AI 连接与模型池",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = {
                SecondaryOutlineButton(
                    text = if (tab == 0) "+ 添加模型" else "+ 新增服务商",
                    onClick = {
                        if (tab == 0) {
                            if (providers.isEmpty()) {
                                tab = 1
                                showTemplateDialog = true
                            } else {
                                showAddPoolDialog = true
                            }
                        } else {
                            showTemplateDialog = true
                        }
                    },
                )
            },
        )
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SunkenSegmentedBar(
                items = listOf("模型池 (${poolEntries.size})", "服务商 (${providers.size})"),
                selectedIndex = tab,
                onSelect = { tab = it },
            )
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
        }
        Spacer(Modifier.height(6.dp))
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (tab == 0) {
                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    EditorialSwitchRow(
                        title = "粘性会话路由",
                        subtitle = "同一对话尽量固定使用同一个模型节点，提升提示词缓存命中率",
                        checked = routing.stickySessionEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                when (val r = vm.updateRouting(routing.copy(stickySessionEnabled = enabled))) {
                                    is DomainResult.Ok -> notify(if (enabled) "已开启粘性会话" else "已关闭粘性会话", false)
                                    is DomainResult.Err -> notify(r.error.message, true)
                                }
                            }
                        },
                    )
                }

                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("模型池节点", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                        SecondaryOutlineButton(
                            "+ 添加模型到池",
                            onClick = {
                                if (providers.isEmpty()) {
                                    tab = 1
                                    showTemplateDialog = true
                                } else {
                                    showAddPoolDialog = true
                                }
                            },
                        )
                    }
                    if (poolEntries.isEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("尚未加入模型。先到「服务商」添加并拉取模型，或点击上方手动添加。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    } else {
                        Spacer(Modifier.height(6.dp))
                        poolEntries.sortedWith(compareBy<AiPoolEntry> { it.priority }.thenBy { it.displayName }).forEach { entry ->
                            val prov = providerById[entry.providerId]
                            val caps = buildList {
                                if (entry.capabilities.visionOverride == true) add("看图")
                                if (entry.capabilities.pdfOverride == true) add("PDF")
                                if (entry.hasOverrideApiKey) add("独立密钥")
                            }.joinToString(" · ")
                            HairlineListRow(
                                title = entry.displayName.ifBlank { entry.modelId },
                                subtitle = "${prov?.name ?: "未知服务商"} · ${entry.modelId}",
                                meta = buildString {
                                    append("优先级 ${entry.priority} · 权重 ${entry.weight} · ")
                                    append(if (entry.enabled) "已启用" else "已停用")
                                    if (caps.isNotBlank()) append(" · $caps")
                                },
                                onClick = { editingPool = entry },
                            ) {
                                IconButton(onClick = { scope.launch { vm.deletePoolEntry(entry.id); notify("已移出模型池", false) } }, modifier = Modifier.size(30.dp)) {
                                    Icon(StminiIcons.Trash, contentDescription = "移出模型池", tint = palette.tertiary, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                }

                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("一键连接档案", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                            Text(
                                activeProfile?.let { "当前档案：${it.name}" } ?: "未激活档案 · 保存当前 AI 配置后一键切换",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SecondaryOutlineButton("管理档案", onClick = { showProfileManager = true })
                            SecondaryOutlineButton("现代默认预设", onClick = { showModernPresets = true })
                        }
                    }
                    if (profiles.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            profiles.take(4).forEach { profile ->
                                SunkenChip(profile.name, selected = profile.id == activeProfileId, onClick = {
                                    scope.launch {
                                        when (val r = profileService.applyProfile(profile.id) { DomainResult.Ok(Unit) }) {
                                            is DomainResult.Ok -> notify("已切换到「${r.value.name}」", false)
                                            is DomainResult.Err -> notify(r.error.message, true)
                                        }
                                    }
                                })
                            }
                        }
                    }
                }

                // Embedding selector card
                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Text("向量模型（长期记忆检索）", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    Spacer(Modifier.height(4.dp))
                    Text("留空时将自动使用首个支持向量的启用服务商。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    val embedCandidates = providers.filter { it.kind != ProviderKind.ANTHROPIC }
                    if (embedCandidates.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        val idx = embedCandidates.indexOfFirst { it.id.value == embedProviderId }
                        SunkenSegmentedBar(
                            items = listOf("自动") + embedCandidates.map { it.name },
                            selectedIndex = if (embedProviderId.isBlank() || idx < 0) 0 else idx + 1,
                            onSelect = { i -> embedProviderId = if (i == 0) "" else embedCandidates[i - 1].id.value },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        EditorialTextField(
                            embedModelId,
                            { embedModelId = it },
                            label = "向量模型名称",
                            placeholder = "text-embedding-3-small",
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryOutlineButton("保存", onClick = {
                            container.saveEmbeddingSelection(embedProviderId, embedModelId)
                            notify("向量模型已保存", false)
                        })
                    }
                    val suggestions = cachedModels.values.flatten().map { it.id }
                        .filter { it.contains("embed", ignoreCase = true) }
                        .distinct()
                        .take(6)
                    if (suggestions.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            suggestions.forEach { m ->
                                SunkenChip(m, selected = embedModelId == m, onClick = { embedModelId = m })
                            }
                        }
                    }
                }

                // Level 2 collapsible: timeouts and failover
                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { showTimeoutSettings = !showTimeoutSettings },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("网络超时与故障转移", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                            Text("最大尝试 ${routing.maxFailoverAttempts} 次 · 冷却 ${routing.cooldownSeconds} 秒 · 读取 ${routing.readTimeoutMs / 1000} 秒", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        }
                        Icon(
                            if (showTimeoutSettings) StminiIcons.ChevronUp else StminiIcons.ChevronDown,
                            contentDescription = null,
                            tint = palette.tertiary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    AnimatedVisibility(visible = showTimeoutSettings) {
                        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            HairlineDivider()
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EditorialTextField(failoverText, { failoverText = it }, label = "最大总尝试次数", modifier = Modifier.weight(1f))
                                EditorialTextField(cooldownText, { cooldownText = it }, label = "失败冷却（秒）", modifier = Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EditorialTextField(connectTimeoutText, { connectTimeoutText = it }, label = "连接超时（毫秒）", modifier = Modifier.weight(1f))
                                EditorialTextField(readTimeoutText, { readTimeoutText = it }, label = "读取超时（毫秒）", modifier = Modifier.weight(1f))
                            }
                            PrimaryCtaButton("保存路由参数", onClick = {
                                scope.launch {
                                    val next = routing.copy(
                                        maxFailoverAttempts = (failoverText.toIntOrNull() ?: routing.maxFailoverAttempts).coerceAtLeast(1),
                                        cooldownSeconds = (cooldownText.toIntOrNull() ?: routing.cooldownSeconds).coerceAtLeast(0),
                                        connectTimeoutMs = (connectTimeoutText.toLongOrNull() ?: routing.connectTimeoutMs).coerceAtLeast(1000L),
                                        readTimeoutMs = (readTimeoutText.toLongOrNull() ?: routing.readTimeoutMs).coerceAtLeast(1000L),
                                    )
                                    when (val r = vm.updateRouting(next)) {
                                        is DomainResult.Ok -> notify("网络与故障转移参数已保存", false)
                                        is DomainResult.Err -> notify(r.error.message, true)
                                    }
                                }
                            })
                        }
                    }
                }
            } else {
                // Tab 1: Providers list
                if (providers.isEmpty()) {
                    EditorialCard(contentPadding = PaddingValues(20.dp)) {
                        Text("还没有配置服务商", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                        Spacer(Modifier.height(6.dp))
                        Text("点击下方按钮从常用模板一键新增，随后可拉取模型并加入模型池。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                        Spacer(Modifier.height(12.dp))
                        PrimaryCtaButton("+ 新增服务商", onClick = { showTemplateDialog = true })
                    }
                } else {
                    SettingsGroupCard(title = "已配置服务商") {
                        providers.forEachIndexed { idx, prov ->
                            val cachedCount = cachedModels[prov.id]?.size ?: 0
                            val pooledCount = poolEntries.count { it.providerId == prov.id }
                            val keyStatus = if (prov.hasApiKey) "已填密钥" else "未填密钥"
                            SettingsGroupRow(
                                title = prov.name.ifBlank { prov.id.value },
                                subtitle = "${prov.kind.labelZh()} · $keyStatus · 已拉取 $cachedCount · 入池 $pooledCount",
                                showDivider = idx < providers.lastIndex,
                                onClick = { onOpenProvider(prov.id) },
                                trailing = {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Box(
                                            Modifier.size(7.dp).clip(CircleShape).background(if (prov.enabled) palette.success else palette.tertiary),
                                        )
                                        Icon(StminiIcons.ChevronRight, contentDescription = null, tint = palette.tertiary, modifier = Modifier.size(18.dp))
                                    }
                                },
                            )
                        }
                    }
                    SecondaryOutlineButton("+ 新增服务商", onClick = { showTemplateDialog = true }, modifier = Modifier.fillMaxWidth())
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showTemplateDialog) {
        AlertDialog(
            onDismissRequest = { showTemplateDialog = false },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("选择服务商模板", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    providerTemplates.forEach { tpl ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(StminiShapes.Medium)
                                .clickable {
                                    showTemplateDialog = false
                                    scope.launch {
                                        val id = ProviderId("provider-${UUID.randomUUID().toString().take(8)}")
                                        val cfg = AiProviderConfig.of(
                                            id = id,
                                            name = tpl.name,
                                            kind = tpl.kind,
                                            baseUrl = tpl.baseUrl,
                                            apiWireMode = tpl.wireMode,
                                            secretRef = "provider:${id.value}",
                                            hasApiKey = false,
                                            enabled = true,
                                            updatedAtEpochMs = System.currentTimeMillis(),
                                        )
                                        when (val saved = container.aiGatewayFacade.saveProvider(cfg, SecretUpdate.Keep)) {
                                            is DomainResult.Ok -> onOpenProvider(saved.value.id)
                                            is DomainResult.Err -> notify(saved.error.message, true)
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(tpl.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = palette.ink)
                                Text("${tpl.subtitle} · ${tpl.kind.labelZh()}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Icon(StminiIcons.ChevronRight, contentDescription = null, tint = palette.tertiary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTemplateDialog = false }) { Text("取消", color = palette.secondary) }
            },
        )
    }

    if (showAddPoolDialog && providers.isNotEmpty()) {
        AddPoolModelDialog(
            container = container,
            providers = providers,
            cachedModels = cachedModels,
            poolEntries = poolEntries,
            onDismiss = { showAddPoolDialog = false },
            onAdded = { msg -> showAddPoolDialog = false; notify(msg, false) },
            onError = { msg -> notify(msg, true) },
        )
    }

    editingPool?.let { entry ->
        EditPoolEntryDialog(
            entry = entry,
            providerName = providerById[entry.providerId]?.name ?: "未知服务商",
            vm = vm,
            onDismiss = { editingPool = null },
            onSaved = { editingPool = null; notify("模型节点已更新", false) },
            onDeleted = { editingPool = null; notify("已移出模型池", false) },
            onError = { notify(it, true) },
        )
    }

    if (showProfileManager) {
        ConnectionProfileManagerDialog(
            service = profileService,
            onDismiss = { showProfileManager = false },
            onNotify = { msg, isErr -> notify(msg, isErr) },
        )
    }
    if (showModernPresets) {
        ModernDefaultPresetsDialog(
            importSeed = { seed -> importModernSeed(container, seed) },
            seedAllMissing = { seedAllMissingModernPresets(container) },
            onDismiss = { showModernPresets = false },
            onNotify = { msg, isErr -> notify(msg, isErr) },
        )
    }
}

/** 导入单个现代默认预设种子（幂等：同名预设已存在时跳过）。 */
private suspend fun importModernSeed(
    container: StminiAppContainer,
    seed: ModernDefaultPresetSeed,
): DomainResult<Unit> {
    val existingNames = container.resourceFacade.presets.value.map { it.name }.toSet()
    if (seed.name.trim() in existingNames.map { it.trim() }) return DomainResult.Ok(Unit)
    return when (val r = container.resourceFacade.importPreset(seed.rawJson.root.toString(), PresetKind.OPENAI)) {
        is DomainResult.Ok -> DomainResult.Ok(Unit)
        is DomainResult.Err -> DomainResult.Err(r.error)
    }
}

/** 一键补全全部缺失的默认预设，返回导入数量。 */
private suspend fun seedAllMissingModernPresets(container: StminiAppContainer): DomainResult<Int> {
    val existingNames = container.resourceFacade.presets.value.map { it.name }.toSet()
    val importedIds = mutableListOf<PresetId>()
    for (seed in ModernDefaultPresetCatalog.seeds) {
        if (seed.name.trim() in existingNames.map { it.trim() }) continue
        when (val imported = container.resourceFacade.importPreset(seed.rawJson.root.toString(), PresetKind.OPENAI)) {
            is DomainResult.Ok -> importedIds += imported.value.summary.id
            is DomainResult.Err -> return DomainResult.Err(imported.error)
        }
    }
    return DomainResult.Ok(importedIds.size)
}

@Composable
private fun AddPoolModelDialog(
    container: StminiAppContainer,
    providers: List<AiProviderConfig>,
    cachedModels: Map<ProviderId, List<RemoteModelInfo>>,
    poolEntries: List<AiPoolEntry>,
    onDismiss: () -> Unit,
    onAdded: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    var selectedIdx by remember { mutableStateOf(0) }
    val provider = providers[selectedIdx.coerceIn(0, providers.lastIndex)]
    var search by remember { mutableStateOf("") }
    var manualModel by remember { mutableStateOf("") }
    var fetching by remember { mutableStateOf(false) }

    val models = remember(provider.id, cachedModels, search) {
        val list = cachedModels[provider.id].orEmpty()
        val q = search.trim().lowercase()
        if (q.isEmpty()) list else list.filter { it.id.lowercase().contains(q) || it.displayName.lowercase().contains(q) }
    }

    fun addModel(modelId: String) {
        val clean = modelId.trim()
        if (clean.isEmpty()) { onError("请输入或选择一个模型名称"); return }
        if (poolEntries.any { it.providerId == provider.id && it.modelId == clean }) {
            onError("该模型已在模型池中")
            return
        }
        scope.launch {
            val id = PoolEntryId("pool-${UUID.randomUUID().toString().take(8)}")
            val entry = AiPoolEntry.of(id, provider.id, clean, clean, priority = 0, weight = 1, enabled = true)
            when (val r = container.aiGatewayFacade.savePoolEntry(entry, SecretUpdate.Keep)) {
                is DomainResult.Ok -> onAdded("已将 $clean 加入模型池")
                is DomainResult.Err -> onError(r.error.message)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("添加模型到池", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SunkenSegmentedBar(
                    items = providers.map { it.name.ifBlank { it.id.value } },
                    selectedIndex = selectedIdx.coerceIn(0, providers.lastIndex),
                    onSelect = { selectedIdx = it },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    EditorialTextField(manualModel, { manualModel = it }, label = "手动输入模型名", modifier = Modifier.weight(1f))
                    SecondaryOutlineButton("添加", onClick = { addModel(manualModel) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("已缓存远端模型（${models.size}）", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    SecondaryOutlineButton(
                        text = if (fetching) "拉取中…" else "拉取列表",
                        enabled = !fetching,
                        onClick = {
                            fetching = true
                            scope.launch {
                                when (val r = container.fetchAndCacheModels(provider.id)) {
                                    is DomainResult.Ok -> Unit
                                    is DomainResult.Err -> onError(r.error.message)
                                }
                                fetching = false
                            }
                        },
                    )
                }
                if ((cachedModels[provider.id]?.size ?: 0) > 4) {
                    EditorialTextField(search, { search = it }, placeholder = "搜索模型名称…")
                }
                models.take(40).forEach { m ->
                    val alreadyIn = poolEntries.any { it.providerId == provider.id && it.modelId == m.id }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(StminiShapes.Small)
                            .clickable(enabled = !alreadyIn) { addModel(m.id) }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(m.id, style = MaterialTheme.typography.bodySmall, color = if (alreadyIn) palette.tertiary else palette.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (alreadyIn) "已在池中" else "+ 加入", style = MaterialTheme.typography.labelSmall, color = if (alreadyIn) palette.tertiary else palette.clay)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditPoolEntryDialog(
    entry: AiPoolEntry,
    providerName: String,
    vm: SettingsViewModel,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onDeleted: () -> Unit,
    onError: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    var displayName by remember(entry.id) { mutableStateOf(entry.displayName) }
    var priority by remember(entry.id) { mutableStateOf(entry.priority.toString()) }
    var weight by remember(entry.id) { mutableStateOf(entry.weight.toString()) }
    var enabled by remember(entry.id) { mutableStateOf(entry.enabled) }
    var overrideKey by remember(entry.id) { mutableStateOf("") }
    var clearOverride by remember(entry.id) { mutableStateOf(false) }
    var visionOverride by remember(entry.id) { mutableStateOf(entry.capabilities.visionOverride ?: false) }
    var pdfOverride by remember(entry.id) { mutableStateOf(entry.capabilities.pdfOverride ?: false) }
    var temp by remember(entry.id) { mutableStateOf(formatDecimal(entry.sampling.temperature)) }
    var topP by remember(entry.id) { mutableStateOf(formatDecimal(entry.sampling.topP)) }
    var topK by remember(entry.id) { mutableStateOf(entry.sampling.topK?.toString().orEmpty()) }
    var maxTok by remember(entry.id) { mutableStateOf(entry.sampling.maxOutputTokens?.toString().orEmpty()) }
    var presencePenalty by remember(entry.id) { mutableStateOf(formatDecimal(entry.sampling.presencePenalty)) }
    var frequencyPenalty by remember(entry.id) { mutableStateOf(formatDecimal(entry.sampling.frequencyPenalty)) }
    var toolCallingEnabled by remember(entry.id) { mutableStateOf(entry.sampling.toolCallingEnabled) }
    var anthropicCaching by remember(entry.id) { mutableStateOf(entry.sampling.anthropicPromptCaching.enabled) }
    var anthropicCacheTtl by remember(entry.id) { mutableStateOf(entry.sampling.anthropicPromptCaching.ttl ?: "5m") }
    var anthropicCacheDepth by remember(entry.id) { mutableStateOf(entry.sampling.anthropicPromptCaching.cacheDepth.toString()) }
    var geminiSafety by remember(entry.id) { mutableStateOf(entry.sampling.geminiSafety.defaultLevel ?: GeminiSafetyLevel.OFF) }
    var logprobsEnabled by remember(entry.id) { mutableStateOf(entry.sampling.logprobs || entry.sampling.topLogprobs != null) }
    var topLogprobsText by remember(entry.id) { mutableStateOf(entry.sampling.topLogprobs?.toString().orEmpty()) }
    var logitBiasText by remember(entry.id) { mutableStateOf(entry.sampling.logitBias.entries.joinToString(", ") { it.key + ":" + it.value }) }
    var reasoningEffortText by remember(entry.id) { mutableStateOf(entry.sampling.reasoningEffort.orEmpty()) }
    var showSampling by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("编辑模型节点", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("$providerName · ${entry.modelId}", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                EditorialTextField(displayName, { displayName = it }, label = "显示名称")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(priority, { priority = it }, label = "优先级（越小越先）", modifier = Modifier.weight(1f))
                    EditorialTextField(weight, { weight = it }, label = "权重（至少 1）", modifier = Modifier.weight(1f))
                }
                EditorialSwitchRow("启用该节点", enabled, { enabled = it })
                EditorialSwitchRow("支持看图（视觉）", visionOverride, { visionOverride = it })
                EditorialSwitchRow("支持 PDF 文档", pdfOverride, { pdfOverride = it })
                EditorialTextField(
                    overrideKey,
                    { overrideKey = it; if (it.isNotBlank()) clearOverride = false },
                    label = "独立覆盖密钥（可选）",
                    placeholder = when {
                        clearOverride -> "保存后将清除覆盖并回退服务商主密钥"
                        entry.hasOverrideApiKey -> "已设独立密钥，留空保持不变"
                        else -> "留空使用服务商主密钥"
                    },
                )
                if (entry.hasOverrideApiKey && !clearOverride) {
                    SecondaryOutlineButton("清除覆盖密钥并回退主密钥", onClick = { clearOverride = true; overrideKey = "" }, destructive = true)
                }
                Text(
                    if (showSampling) "收起节点采样参数" else "展开节点采样参数（留空跟随全局默认）",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.clay,
                    modifier = Modifier.clickable { showSampling = !showSampling }.padding(vertical = 4.dp),
                )
                AnimatedVisibility(visible = showSampling) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorialTextField(temp, { temp = it }, label = "温度", modifier = Modifier.weight(1f))
                            EditorialTextField(topP, { topP = it }, label = "Top-P", modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorialTextField(topK, { topK = it }, label = "Top-K", modifier = Modifier.weight(1f))
                            EditorialTextField(maxTok, { maxTok = it }, label = "回复上限", modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorialTextField(presencePenalty, { presencePenalty = it }, label = "话题新颖度", modifier = Modifier.weight(1f))
                            EditorialTextField(frequencyPenalty, { frequencyPenalty = it }, label = "重复抑制", modifier = Modifier.weight(1f))
                        }
                        HairlineDivider()
                        EditorialSwitchRow("启用工具调用（Tool Calling）", toolCallingEnabled, { toolCallingEnabled = it })
                        EditorialSwitchRow("Anthropic Prompt Caching", anthropicCaching, { anthropicCaching = it })
                        if (anthropicCaching) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                EditorialTextField(anthropicCacheDepth, { anthropicCacheDepth = it }, label = "缓存历史深度", modifier = Modifier.weight(1f))
                                SunkenSegmentedBar(
                                    items = listOf("5m", "1h"),
                                    selectedIndex = if (anthropicCacheTtl == "1h") 1 else 0,
                                    onSelect = { anthropicCacheTtl = listOf("5m", "1h")[it] },
                                )
                            }
                        }
                        Text("Gemini Safety 过滤档位", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            GeminiSafetyLevel.entries.forEach { level ->
                                SunkenChip(level.wireName, selected = geminiSafety == level, onClick = { geminiSafety = level })
                            }
                        }
                        EditorialSwitchRow("返回 Logprobs 概率", logprobsEnabled, { logprobsEnabled = it })
                        if (logprobsEnabled) {
                            EditorialTextField(topLogprobsText, { topLogprobsText = it }, label = "Top Logprobs（留空默认）")
                        }
                        EditorialTextField(
                            logitBiasText,
                            { logitBiasText = it },
                            label = "Logit Bias（token:权重，逗号分隔，范围 -100~100）",
                            placeholder = "例如：878:5, 1234:-10",
                        )
                        EditorialTextField(
                            reasoningEffortText,
                            { reasoningEffortText = it },
                            label = "推理强度 reasoning_effort（可选：low/medium/high）",
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                SecondaryOutlineButton("移出模型池", onClick = {
                    scope.launch {
                        when (val r = vm.deletePoolEntry(entry.id)) {
                            is DomainResult.Ok -> onDeleted()
                            is DomainResult.Err -> onError(r.error.message)
                        }
                    }
                }, destructive = true)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch {
                    val biasMap = logitBiasText.split(',', ';', '\n').mapNotNull { part ->
                        val separator = part.lastIndexOf(':')
                        if (separator <= 0) return@mapNotNull null
                        val token = part.substring(0, separator).trim()
                        val weight = part.substring(separator + 1).trim().toDoubleOrNull()
                        if (token.isNotEmpty() && weight != null) token to weight else null
                    }.toMap()
                    val sampling = SamplingConfig.of(
                        temperature = temp.toDoubleOrNull(),
                        topP = topP.toDoubleOrNull(),
                        topK = topK.toIntOrNull(),
                        maxOutputTokens = maxTok.toIntOrNull(),
                        presencePenalty = presencePenalty.toDoubleOrNull(),
                        frequencyPenalty = frequencyPenalty.toDoubleOrNull(),
                        stopSequences = entry.sampling.stopSequences,
                        logitBias = biasMap,
                        logprobs = logprobsEnabled,
                        topLogprobs = if (logprobsEnabled) topLogprobsText.toIntOrNull() else null,
                        reasoningEffort = reasoningEffortText.trim().takeIf { it.isNotEmpty() },
                        anthropicPromptCaching = AnthropicPromptCachingConfig(
                            enabled = anthropicCaching,
                            cacheSystemPrompt = entry.sampling.anthropicPromptCaching.cacheSystemPrompt,
                            cacheDepth = anthropicCacheDepth.toIntOrNull() ?: entry.sampling.anthropicPromptCaching.cacheDepth,
                            ttl = anthropicCacheTtl.takeIf { anthropicCaching && it in setOf("5m", "1h") },
                        ),
                        geminiSafety = GeminiSafetyConfig(
                            defaultLevel = geminiSafety,
                            categoryThresholds = entry.sampling.geminiSafety.categoryThresholds,
                        ),
                        toolCallingEnabled = toolCallingEnabled,
                    )
                    val r = vm.savePoolEntry(
                        providerId = entry.providerId,
                        modelId = entry.modelId,
                        displayName = displayName.trim().ifBlank { entry.modelId },
                        priority = (priority.toIntOrNull() ?: entry.priority).coerceAtLeast(0),
                        weight = (weight.toIntOrNull() ?: entry.weight).coerceAtLeast(1),
                        enabled = enabled,
                        overrideApiKey = overrideKey.takeIf(String::isNotBlank),
                        existingId = entry.id,
                        sampling = sampling,
                        clearOverride = clearOverride,
                        capabilities = ModelCapabilities(
                            visionOverride = if (visionOverride) true else null,
                            pdfOverride = if (pdfOverride) true else null,
                        ),
                    )
                    when (r) {
                        is DomainResult.Ok -> onSaved()
                        is DomainResult.Err -> onError(r.error.message)
                    }
                }
            }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = palette.secondary) }
        },
    )
}
