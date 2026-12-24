package com.stmini.app.feature.settings

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import com.stmini.app.theme.AppearancePreference
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
private fun rememberSettingsViewModel(container: StminiAppContainer): SettingsViewModel {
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAiScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val vm = rememberSettingsViewModel(container)
    val state by vm.state.collectAsState()
    val providers by container.aiGatewayFacade.providers.collectAsState()
    val poolEntries by container.aiGatewayFacade.poolEntries.collectAsState()
    val routing by container.aiGatewayFacade.routingConfig.collectAsState()
    val logs by container.aiGatewayFacade.requestLogs.collectAsState()
    val embeddingSel by container.embeddingSelection.collectAsState()

    var tab by remember { mutableStateOf(0) } // 0 = 连接与厂商, 1 = 模型池与向量
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    fun notify(msg: String, isErr: Boolean) { statusText = msg; statusError = isErr }

    var selectedProviderId by remember(providers) { mutableStateOf(providers.firstOrNull()?.id) }
    val selectedProvider = providers.firstOrNull { it.id == selectedProviderId } ?: providers.firstOrNull()
    var kind by remember(selectedProvider?.id) { mutableStateOf(selectedProvider?.kind ?: ProviderKind.OPENAI_COMPATIBLE) }
    var providerName by remember(selectedProvider?.id) { mutableStateOf(selectedProvider?.name ?: "我的 AI") }
    var baseUrl by remember(selectedProvider?.id) { mutableStateOf(selectedProvider?.baseUrl ?: "https://api.openai.com") }
    var apiKey by remember(selectedProvider?.id) { mutableStateOf("") }
    var defaultModel by remember(selectedProvider?.id, poolEntries) {
        mutableStateOf(poolEntries.firstOrNull { it.providerId == selectedProvider?.id }?.modelId.orEmpty())
    }
    var headersText by remember(selectedProvider?.id) {
        mutableStateOf(selectedProvider?.defaultHeaders?.entries?.joinToString("\n") { "${it.key}: ${it.value}" }.orEmpty())
    }
    var sensitiveHeadersText by remember(selectedProvider?.id) {
        mutableStateOf(selectedProvider?.additionalSensitiveHeaderNames?.joinToString(", ").orEmpty())
    }

    var showNewProviderDialog by remember { mutableStateOf(false) }
    var showAdvancedConn by remember { mutableStateOf(false) }
    var showAdvancedRouting by remember { mutableStateOf(false) }
    var diagnosticReport by remember { mutableStateOf<String?>(null) }
    var planPreview by remember { mutableStateOf<String?>(null) }

    var embedProviderId by remember(embeddingSel) { mutableStateOf(embeddingSel.providerId) }
    var embedModelId by remember(embeddingSel) { mutableStateOf(embeddingSel.modelId) }

    var cooldownText by remember(routing.cooldownSeconds) { mutableStateOf(routing.cooldownSeconds.toString()) }
    var failoverText by remember(routing.maxFailoverAttempts) { mutableStateOf(routing.maxFailoverAttempts.toString()) }
    var connectTimeoutText by remember(routing.connectTimeoutMs) { mutableStateOf(routing.connectTimeoutMs.toString()) }
    var readTimeoutText by remember(routing.readTimeoutMs) { mutableStateOf(routing.readTimeoutMs.toString()) }

    var editingPool by remember { mutableStateOf<AiPoolEntry?>(null) }
    var creatingPool by remember { mutableStateOf(false) }
    var confirmDeleteProvider by remember { mutableStateOf<AiProviderConfig?>(null) }

    LaunchedEffect(state.message) { state.message?.let { notify(it, false) } }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding()) {
        EditorialHeader(
            title = "AI 连接与模型池",
            kicker = "CORE CAPABILITY",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = {
                SecondaryOutlineButton("新增厂商", onClick = { showNewProviderDialog = true })
            },
        )
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SunkenSegmentedBar(
                items = listOf("连接与厂商", "模型池与向量"),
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
                    if (providers.isNotEmpty()) {
                        SunkenSegmentedBar(
                            items = providers.map { it.name.ifBlank { it.id.value } },
                            selectedIndex = providers.indexOfFirst { it.id == selectedProvider?.id }.coerceAtLeast(0),
                            onSelect = { selectedProviderId = providers[it].id },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    EditorialTextField(providerName, { providerName = it }, label = "厂商名称")
                    Spacer(Modifier.height(6.dp))
                    SunkenSegmentedBar(
                        items = ProviderKind.entries.map { it.name },
                        selectedIndex = kind.ordinal,
                        onSelect = { kind = ProviderKind.entries[it] },
                    )
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(baseUrl, { baseUrl = it }, label = "Base URL")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(
                        apiKey,
                        { apiKey = it },
                        label = "API Key（本地服务可留空）",
                        placeholder = if (selectedProvider?.hasApiKey == true) "已配置，留空保持不变" else "sk-...",
                    )
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(defaultModel, { defaultModel = it }, label = "默认模型名")
                    Spacer(Modifier.height(10.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryCtaButton("保存并诊断", onClick = {
                            scope.launch {
                                val id = selectedProvider?.id ?: ProviderId("provider-${UUID.randomUUID()}")
                                val cfg = AiProviderConfig.of(
                                    id, providerName.trim().ifBlank { "我的 AI" }, kind, baseUrl.trim(),
                                    selectedProvider?.apiWireMode ?: OpenAiWireMode.CHAT_COMPLETIONS,
                                    selectedProvider?.defaultHeaders.orEmpty(),
                                    selectedProvider?.additionalSensitiveHeaderNames.orEmpty(),
                                    selectedProvider?.secretRef ?: "provider:${id.value}",
                                    apiKey.isNotBlank() || selectedProvider?.hasApiKey == true,
                                    true, System.currentTimeMillis(),
                                )
                                val saved = container.aiGatewayFacade.saveProvider(cfg, if (apiKey.isBlank()) SecretUpdate.Keep else SecretUpdate.Set(SecretMaterial.of(apiKey)))
                                if (saved is DomainResult.Err) { notify(saved.error.message, true); return@launch }
                                val prov = (saved as DomainResult.Ok).value
                                selectedProviderId = prov.id
                                if (defaultModel.isNotBlank()) {
                                    val existingEntry = poolEntries.firstOrNull { it.providerId == prov.id }
                                    vm.savePoolEntry(prov.id, defaultModel.trim(), defaultModel.trim(), 0, 1, true, null, existingId = existingEntry?.id)
                                }
                                apiKey = ""
                                val diag = vm.diagnostics(prov.id)
                                diagnosticReport = when (diag) {
                                    is DomainResult.Ok -> diag.value.steps.joinToString("\n") { "${if (it.passed) "✓" else "×"} ${it.step}: ${it.detail}" }
                                    is DomainResult.Err -> "诊断失败：${diag.error.message}"
                                }
                                notify("厂商配置已保存", false)
                            }
                        })
                        SecondaryOutlineButton("拉取模型", onClick = {
                            scope.launch {
                                val p = selectedProvider ?: return@launch
                                when (val r = vm.fetchModels(p.id)) {
                                    is DomainResult.Ok -> notify("拉取到 ${r.value.size} 个模型", false)
                                    is DomainResult.Err -> notify(r.error.message, true)
                                }
                            }
                        })
                        if (selectedProvider != null) {
                            SecondaryOutlineButton("删除", onClick = { confirmDeleteProvider = selectedProvider }, destructive = true)
                        }
                    }
                    if (state.modelChoices.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("点选远端模型", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.modelChoices.take(24).forEach { m ->
                                SunkenChip(m.id, selected = defaultModel == m.id, onClick = { defaultModel = m.id })
                            }
                        }
                    }
                    diagnosticReport?.let { rep ->
                        Spacer(Modifier.height(10.dp))
                        Text("4 步诊断结果", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        Text(rep, style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                    }
                }

                // Level 2 collapsible: Headers & diagnostics
                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { showAdvancedConn = !showAdvancedConn },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("高级请求头与目录", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                            Text("自定义 Headers、敏感头脱敏、models.dev", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        }
                        Icon(
                            if (showAdvancedConn) StminiIcons.ChevronUp else StminiIcons.ChevronDown,
                            contentDescription = null,
                            tint = palette.tertiary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    AnimatedVisibility(visible = showAdvancedConn) {
                        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            HairlineDivider()
                            EditorialTextField(
                                headersText, { headersText = it },
                                label = "自定义 Headers（每行 Key: Value）",
                                singleLine = false, minLines = 3, maxLines = 6,
                            )
                            EditorialTextField(
                                sensitiveHeadersText, { sensitiveHeadersText = it },
                                label = "额外脱敏 Header 名（逗号分隔）",
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SecondaryOutlineButton("保存 Headers", onClick = {
                                    val prov = selectedProvider ?: return@SecondaryOutlineButton
                                    val parsedHeaders = headersText.lines().mapNotNull { line ->
                                        val idx = line.indexOf(':')
                                        if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                                    }.toMap()
                                    val sensitive = sensitiveHeadersText.split(',').map(String::trim).filter(String::isNotEmpty).toSet()
                                    scope.launch {
                                        when (val r = vm.saveHeaders(prov, parsedHeaders, sensitive)) {
                                            is DomainResult.Ok -> notify("Headers 已保存", false)
                                            is DomainResult.Err -> notify(r.error.message, true)
                                        }
                                    }
                                })
                                SecondaryOutlineButton("刷新 models.dev", onClick = {
                                    scope.launch {
                                        val st = vm.refreshCatalog()
                                        notify("模型目录状态：$st", false)
                                    }
                                })
                            }
                        }
                    }
                }
            } else {
                // Tab 1: Model Pool & Embedding
                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("模型池 (${poolEntries.size})", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                        SecondaryOutlineButton("新增模型", onClick = { creatingPool = true })
                    }
                    if (poolEntries.isEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text("暂无模型池条目，请先新增或保存厂商。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    }
                    poolEntries.forEach { entry ->
                        HairlineListRow(
                            title = entry.displayName.ifBlank { entry.modelId },
                            subtitle = "${entry.modelId} · P${entry.priority} W${entry.weight} · ${if (entry.enabled) "启用" else "禁用"}",
                            meta = entry.sampling.temperature?.let { "temp=$it" },
                            onClick = { editingPool = entry },
                        ) {
                            IconButton(onClick = { scope.launch { vm.deletePoolEntry(entry.id) } }, modifier = Modifier.size(30.dp)) {
                                Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                }

                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Text("向量模型（Embedding，立即生效）", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    if (providers.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        val embedCandidates = providers.filter { it.kind != ProviderKind.ANTHROPIC }
                        if (embedCandidates.isNotEmpty()) {
                            val idx = embedCandidates.indexOfFirst { it.id.value == embedProviderId }.coerceAtLeast(0)
                            SunkenSegmentedBar(
                                items = listOf("自动") + embedCandidates.map { it.name },
                                selectedIndex = if (embedProviderId.isBlank()) 0 else idx + 1,
                                onSelect = { i -> embedProviderId = if (i == 0) "" else embedCandidates[i - 1].id.value },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        EditorialTextField(embedModelId, { embedModelId = it }, label = "向量模型名", placeholder = "text-embedding-3-small", modifier = Modifier.weight(1f))
                        SecondaryOutlineButton("保存", onClick = {
                            container.saveEmbeddingSelection(embedProviderId, embedModelId)
                            notify("向量模型配置已保存", false)
                        })
                    }
                    if (poolEntries.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            poolEntries.take(8).forEach { e ->
                                SunkenChip(e.modelId, selected = embedModelId == e.modelId, onClick = {
                                    embedProviderId = e.providerId.value
                                    embedModelId = e.modelId
                                })
                            }
                        }
                    }
                }

                // Level 2 collapsible: Routing, preview & request logs
                EditorialCard(contentPadding = PaddingValues(16.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { showAdvancedRouting = !showAdvancedRouting },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("路由超时、预览与请求日志", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                            Text("冷却、故障转移、连接/读取超时与日志 (${logs.size})", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        }
                        Icon(
                            if (showAdvancedRouting) StminiIcons.ChevronUp else StminiIcons.ChevronDown,
                            contentDescription = null,
                            tint = palette.tertiary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    AnimatedVisibility(visible = showAdvancedRouting) {
                        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            HairlineDivider()
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EditorialTextField(cooldownText, { cooldownText = it }, label = "冷却秒数", modifier = Modifier.weight(1f))
                                EditorialTextField(failoverText, { failoverText = it }, label = "故障转移次数", modifier = Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EditorialTextField(connectTimeoutText, { connectTimeoutText = it }, label = "连接超时(ms)", modifier = Modifier.weight(1f))
                                EditorialTextField(readTimeoutText, { readTimeoutText = it }, label = "读取超时(ms)", modifier = Modifier.weight(1f))
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SecondaryOutlineButton("保存路由", onClick = {
                                    scope.launch {
                                        vm.updateRouting(
                                            routing.copy(
                                                cooldownSeconds = cooldownText.toIntOrNull() ?: routing.cooldownSeconds,
                                                maxFailoverAttempts = failoverText.toIntOrNull() ?: routing.maxFailoverAttempts,
                                                connectTimeoutMs = connectTimeoutText.toLongOrNull() ?: routing.connectTimeoutMs,
                                                readTimeoutMs = readTimeoutText.toLongOrNull() ?: routing.readTimeoutMs,
                                            ),
                                        )
                                    }
                                })
                                SecondaryOutlineButton("路由预览", onClick = {
                                    scope.launch {
                                        when (val r = vm.resolvePlan()) {
                                            is DomainResult.Ok -> planPreview = "状态=${r.value.status} · 目标=${r.value.targets.size}"
                                            is DomainResult.Err -> notify(r.error.message, true)
                                        }
                                    }
                                })
                            }
                            planPreview?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = palette.secondary) }
                            HairlineDivider()
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("请求日志 (${logs.size})", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                                SecondaryOutlineButton("清空", onClick = { scope.launch { container.aiGatewayFacade.clearRequestLogs() } })
                            }
                            logs.take(12).forEach { log ->
                                Text(
                                    "${log.httpStatus ?: "-"} · ${log.modelId} · ${log.durationMs}ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.tertiary,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showNewProviderDialog) {
        var name by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("https://api.openai.com") }
        var key by remember { mutableStateOf("") }
        var pKind by remember { mutableStateOf(ProviderKind.OPENAI_COMPATIBLE) }
        AlertDialog(
            onDismissRequest = { showNewProviderDialog = false },
            containerColor = palette.surface,
            shape = RoundedCornerShape(20.dp),
            title = { Text("新增 AI 厂商", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(name, { name = it }, label = "名称")
                    SunkenSegmentedBar(ProviderKind.entries.map { it.name }, pKind.ordinal, { pKind = ProviderKind.entries[it] })
                    EditorialTextField(url, { url = it }, label = "Base URL")
                    EditorialTextField(key, { key = it }, label = "API Key（可留空）")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val id = ProviderId("provider-${UUID.randomUUID()}")
                        val cfg = AiProviderConfig.of(id, name.trim().ifBlank { "新厂商" }, pKind, url.trim(), secretRef = "provider:${id.value}", hasApiKey = key.isNotBlank(), enabled = true, updatedAtEpochMs = System.currentTimeMillis())
                        when (val r = container.aiGatewayFacade.saveProvider(cfg, if (key.isBlank()) SecretUpdate.Keep else SecretUpdate.Set(SecretMaterial.of(key)))) {
                            is DomainResult.Ok -> { selectedProviderId = r.value.id; showNewProviderDialog = false; notify("已新增厂商", false) }
                            is DomainResult.Err -> notify(r.error.message, true)
                        }
                    }
                }) { Text("创建", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { showNewProviderDialog = false }) { Text("取消", color = palette.secondary) } },
        )
    }

    // Pool entry dialog with all 7 SamplingConfig fields
    if (creatingPool || editingPool != null) {
        val existing = editingPool
        var modelId by remember(existing) { mutableStateOf(existing?.modelId.orEmpty()) }
        var displayName by remember(existing) { mutableStateOf(existing?.displayName.orEmpty()) }
        var priority by remember(existing) { mutableStateOf((existing?.priority ?: 0).toString()) }
        var weight by remember(existing) { mutableStateOf((existing?.weight ?: 1).toString()) }
        var enabled by remember(existing) { mutableStateOf(existing?.enabled ?: true) }
        var overrideKey by remember(existing) { mutableStateOf("") }
        var temp by remember(existing) { mutableStateOf(existing?.sampling?.temperature?.toString().orEmpty()) }
        var topP by remember(existing) { mutableStateOf(existing?.sampling?.topP?.toString().orEmpty()) }
        var topK by remember(existing) { mutableStateOf(existing?.sampling?.topK?.toString().orEmpty()) }
        var maxTok by remember(existing) { mutableStateOf(existing?.sampling?.maxOutputTokens?.toString().orEmpty()) }
        var presencePenalty by remember(existing) { mutableStateOf(existing?.sampling?.presencePenalty?.toString().orEmpty()) }
        var frequencyPenalty by remember(existing) { mutableStateOf(existing?.sampling?.frequencyPenalty?.toString().orEmpty()) }
        var stopSeq by remember(existing) {
            mutableStateOf(
                when (val s = existing?.sampling?.stopSequences) {
                    is OptionalField.Explicit -> s.value.joinToString(", ")
                    else -> ""
                },
            )
        }
        var showSampling by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { creatingPool = false; editingPool = null },
            containerColor = palette.surface,
            shape = RoundedCornerShape(20.dp),
            title = { Text(if (existing == null) "新增模型池条目" else "编辑模型池条目", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(modelId, { modelId = it }, label = "Model ID")
                    EditorialTextField(displayName, { displayName = it }, label = "显示名称")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(priority, { priority = it }, label = "优先级", modifier = Modifier.weight(1f))
                        EditorialTextField(weight, { weight = it }, label = "权重", modifier = Modifier.weight(1f))
                    }
                    EditorialTextField(overrideKey, { overrideKey = it }, label = "覆盖 API Key（可选）")
                    EditorialSwitchRow("启用", enabled, { enabled = it })
                    Text(
                        if (showSampling) "收起 7 项采样参数" else "展开 7 项采样参数（temperature / top_p / top_k …）",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.clay,
                        modifier = Modifier.clickable { showSampling = !showSampling }.padding(vertical = 4.dp),
                    )
                    AnimatedVisibility(visible = showSampling) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EditorialTextField(temp, { temp = it }, label = "temperature", modifier = Modifier.weight(1f))
                                EditorialTextField(topP, { topP = it }, label = "top_p", modifier = Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EditorialTextField(topK, { topK = it }, label = "top_k", modifier = Modifier.weight(1f))
                                EditorialTextField(maxTok, { maxTok = it }, label = "maxOutputTokens", modifier = Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EditorialTextField(presencePenalty, { presencePenalty = it }, label = "presencePenalty", modifier = Modifier.weight(1f))
                                EditorialTextField(frequencyPenalty, { frequencyPenalty = it }, label = "frequencyPenalty", modifier = Modifier.weight(1f))
                            }
                            EditorialTextField(stopSeq, { stopSeq = it }, label = "stopSequences（逗号分隔）")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val pId = existing?.providerId ?: selectedProvider?.id ?: return@TextButton
                    scope.launch {
                        val stops = stopSeq.split(',').map(String::trim).filter(String::isNotEmpty)
                        val sampling = SamplingConfig.of(
                            temperature = temp.toDoubleOrNull(),
                            topP = topP.toDoubleOrNull(),
                            topK = topK.toIntOrNull(),
                            maxOutputTokens = maxTok.toIntOrNull(),
                            presencePenalty = presencePenalty.toDoubleOrNull(),
                            frequencyPenalty = frequencyPenalty.toDoubleOrNull(),
                            stopSequences = if (stops.isEmpty()) OptionalField.Unset else OptionalField.Explicit.ofList(stops),
                        )
                        val r = vm.savePoolEntry(
                            pId, modelId, displayName.ifBlank { modelId },
                            priority.toIntOrNull() ?: 0, weight.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                            enabled, overrideKey.takeIf(String::isNotBlank),
                            existingId = existing?.id, sampling = sampling,
                        )
                        if (r is DomainResult.Ok) { creatingPool = false; editingPool = null; notify("模型池已保存", false) }
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { creatingPool = false; editingPool = null }) { Text("取消", color = palette.secondary) } },
        )
    }

    confirmDeleteProvider?.let { prov ->
        ConfirmDeleteDialog(
            title = "删除厂商「${prov.name}」？",
            message = "将同时移除关联的模型池条目。",
            onConfirm = {
                confirmDeleteProvider = null
                scope.launch { container.aiGatewayFacade.deleteProvider(prov.id, forceDetach = true); notify("已删除厂商", false) }
            },
            onDismiss = { confirmDeleteProvider = null },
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

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding()) {
        EditorialHeader(
            title = "柏宝绘出图渠道",
            kicker = "IMAGE GENERATION",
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
    var ttsSpeed by remember(speechConfig.speed) { mutableStateOf(speechConfig.speed.toString()) }
    var ttsKey by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding()) {
        EditorialHeader(
            title = "语音朗读（TTS）",
            kicker = "SPEECH",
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
                Text("引擎", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(TtsEngineKind.entries.map { it.name }, ttsEngine.ordinal, { ttsEngine = TtsEngineKind.entries[it] })
                Spacer(Modifier.height(10.dp))
                Text("自动朗读", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(AutoSpeakMode.entries.map { it.name }, ttsAuto.ordinal, { ttsAuto = AutoSpeakMode.entries[it] })
                if (ttsEngine == TtsEngineKind.OPENAI_COMPATIBLE) {
                    Spacer(Modifier.height(10.dp))
                    EditorialTextField(ttsUrl, { ttsUrl = it }, label = "TTS Base URL")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(ttsModel, { ttsModel = it }, label = "Model")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(ttsKey, { ttsKey = it }, label = "API Key（留空保持不变）")
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(ttsVoice, { ttsVoice = it }, label = "Voice", modifier = Modifier.weight(1f))
                    EditorialTextField(ttsSpeed, { ttsSpeed = it }, label = "语速", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryCtaButton("保存 TTS", onClick = {
                        scope.launch {
                            val next = runCatching {
                                SpeechConfig.of(
                                    engine = ttsEngine, autoSpeak = ttsAuto, baseUrl = ttsUrl,
                                    model = ttsModel, voice = ttsVoice, speed = ttsSpeed.toDoubleOrNull() ?: 1.0,
                                    hasApiKey = ttsKey.isNotBlank() || speechConfig.hasApiKey,
                                )
                            }.getOrElse { statusText = "TTS 配置无效：${it.message}"; statusError = true; return@launch }
                            when (val r = vm.saveSpeech(next, ttsKey)) {
                                is DomainResult.Ok -> { ttsKey = ""; statusText = "TTS 已保存"; statusError = false }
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

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding()) {
        EditorialHeader(
            title = "整库无损备份与恢复",
            kicker = "DATA MANAGEMENT",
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
                Text("流式整库 ZIP 备份", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text("包含全部角色卡、自定义头像、世界书、对话、记忆、柏宝绘图片与配置。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                Spacer(Modifier.height(10.dp))
                EditorialSwitchRow(
                    title = "备份包含 API Key（明文 JSON）",
                    subtitle = if (includeSecrets) "注意：导出的 ZIP 中包含明文密钥，请妥善保管" else "默认不包含密钥，恢复后需重填",
                    checked = includeSecrets,
                    onCheckedChange = { includeSecrets = it },
                )
                Spacer(Modifier.height(10.dp))
                PrimaryCtaButton(
                    text = "导出整库备份 (.stmini.zip)",
                    onClick = { exportBackupLauncher.launch("stmini_backup_${System.currentTimeMillis()}.stmini.zip") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("从备份包恢复", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                Spacer(Modifier.height(8.dp))
                SunkenSegmentedBar(
                    items = listOf("合并恢复 (MERGE)", "覆盖恢复 (OVERWRITE)"),
                    selectedIndex = if (restoreMode == BackupRestoreMode.MERGE) 0 else 1,
                    onSelect = { restoreMode = if (it == 0) BackupRestoreMode.MERGE else BackupRestoreMode.OVERWRITE },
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
        }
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
            shape = RoundedCornerShape(20.dp),
            title = { Text("备份 / 恢复报告", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("restoredKeys：${rep.restoredKeys}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    Text("skippedKeys：${rep.skippedKeys}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    Text("blobsCount：${rep.blobsCount}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    Text("includedSecrets：${rep.includedSecrets}", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                    if (rep.restoredConfigs.isNotEmpty()) {
                        Text("restoredConfigs：${rep.restoredConfigs.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                    }
                    if (rep.warnings.isNotEmpty()) {
                        Text("warnings：\n${rep.warnings.joinToString("\n")}", style = MaterialTheme.typography.bodySmall, color = palette.danger)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { backupReport = null }) { Text("知道了", color = palette.ink, fontWeight = FontWeight.SemiBold) } },
        )
    }
}

@Composable
fun SettingsAppearanceScreen(
    container: StminiAppContainer,
    onBack: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val vm = rememberSettingsViewModel(container)
    val state by vm.state.collectAsState()

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding()) {
        EditorialHeader(
            title = "外观与排版",
            kicker = "APPEARANCE",
            onBack = onBack,
            useDisplayStyle = false,
        )
        HairlineDivider()
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("主题风格", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                Spacer(Modifier.height(4.dp))
                Text("暖象牙纸浅色与暖炭深色，保持编辑阅读质感。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                Spacer(Modifier.height(10.dp))
                val modes = listOf("浅色", "深色", "跟随系统")
                SunkenSegmentedBar(
                    items = listOf("暖纸浅色", "暖炭深色", "跟随系统"),
                    selectedIndex = modes.indexOf(state.appearance).coerceAtLeast(2),
                    onSelect = { vm.setAppearance(modes[it]) },
                )
            }
            EditorialCard(contentPadding = PaddingValues(16.dp), backgroundColor = palette.surfaceSunk) {
                Text("正文排版预览", style = MaterialTheme.typography.labelMedium, color = palette.tertiary)
                Spacer(Modifier.height(8.dp))
                Text(
                    "雨后的石板路泛着微光，灯影落在纸页边缘。这一段文字以衬线字体舒展排布，适合长篇叙事与沉浸对话。",
                    style = StminiThemeTokens.voiceStyle,
                    color = palette.ink,
                )
            }
        }
    }
}
