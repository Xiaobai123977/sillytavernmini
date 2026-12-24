package com.stmini.app.feature.settings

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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAiProviderEditorScreen(
    container: StminiAppContainer,
    providerId: ProviderId,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val providers by container.aiGatewayFacade.providers.collectAsState()
    val poolEntries by container.aiGatewayFacade.poolEntries.collectAsState()
    val cachedModelsMap by container.providerModels.collectAsState()

    val provider = providers.firstOrNull { it.id == providerId }

    var name by remember(providerId, provider?.name) { mutableStateOf(provider?.name.orEmpty()) }
    var kind by remember(providerId, provider?.kind) { mutableStateOf(provider?.kind ?: ProviderKind.OPENAI_COMPATIBLE) }
    var wireMode by remember(providerId, provider?.apiWireMode) {
        mutableStateOf(provider?.apiWireMode ?: OpenAiWireMode.CHAT_COMPLETIONS)
    }
    var baseUrl by remember(providerId, provider?.baseUrl) { mutableStateOf(provider?.baseUrl.orEmpty()) }
    var apiKey by remember(providerId) { mutableStateOf("") }
    var enabled by remember(providerId, provider?.enabled) { mutableStateOf(provider?.enabled ?: true) }
    var headersText by remember(providerId, provider?.defaultHeaders) {
        mutableStateOf(provider?.defaultHeaders?.entries?.joinToString("\n") { "${it.key}: ${it.value}" }.orEmpty())
    }
    var sensitiveText by remember(providerId, provider?.additionalSensitiveHeaderNames) {
        mutableStateOf(provider?.additionalSensitiveHeaderNames?.joinToString(", ").orEmpty())
    }

    var modelSearch by remember { mutableStateOf("") }
    var manualModel by remember { mutableStateOf("") }
    var fetching by remember { mutableStateOf(false) }
    var diagnosing by remember { mutableStateOf(false) }
    var diagnosticSteps by remember { mutableStateOf<List<DiagnosticStepResult>>(emptyList()) }
    var showHeaders by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    fun notify(msg: String, isErr: Boolean) { statusText = msg; statusError = isErr }

    if (provider == null) {
        Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
            EditorialHeader("服务商详情", onBack = onBack, useDisplayStyle = false)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("未找到该服务商，可能已被删除。", style = MaterialTheme.typography.bodyMedium, color = palette.secondary)
            }
        }
        return
    }

    val cachedModels = cachedModelsMap[providerId].orEmpty()
    val filteredModels = remember(cachedModels, modelSearch) {
        val q = modelSearch.trim().lowercase()
        if (q.isEmpty()) cachedModels else cachedModels.filter { it.id.lowercase().contains(q) || it.displayName.lowercase().contains(q) }
    }
    val providerPoolByModel = remember(poolEntries, providerId) {
        poolEntries.filter { it.providerId == providerId }.associateBy { it.modelId }
    }

    fun parseHeaders(): Map<String, String> = headersText.lines().mapNotNull { line ->
        val idx = line.indexOf(':')
        if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
    }.toMap()

    suspend fun saveCurrentProvider(showSuccess: Boolean = false): AiProviderConfig? {
        val trimmedUrl = baseUrl.trim()
        val parsedMode = if (kind == ProviderKind.OPENAI_COMPATIBLE) wireMode else null
        val sensitive = sensitiveText.split(',').map(String::trim).filter(String::isNotEmpty).toSet()
        val config = try {
            AiProviderConfig.of(
                id = providerId,
                name = name.trim().ifBlank { provider.name.ifBlank { "服务商" } },
                kind = kind,
                baseUrl = trimmedUrl,
                apiWireMode = parsedMode,
                defaultHeaders = parseHeaders(),
                additionalSensitiveHeaderNames = sensitive,
                secretRef = provider.secretRef,
                hasApiKey = apiKey.isNotBlank() || provider.hasApiKey,
                enabled = enabled,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
        } catch (_: Exception) {
            notify("接口地址格式无效，请输入有效的 http:// 或 https:// 地址", true)
            return null
        }
        val secretUpdate = if (apiKey.isBlank()) SecretUpdate.Keep else SecretUpdate.Set(SecretMaterial.of(apiKey.trim()))
        return when (val saved = container.aiGatewayFacade.saveProvider(config, secretUpdate)) {
            is DomainResult.Ok -> {
                apiKey = ""
                if (showSuccess) notify("服务商配置已保存", false)
                saved.value
            }
            is DomainResult.Err -> {
                notify(saved.error.message, true)
                null
            }
        }
    }

    suspend fun toggleModelInPool(modelId: String) {
        val existing = providerPoolByModel[modelId]
        if (existing != null) {
            when (val r = container.aiGatewayFacade.deletePoolEntry(existing.id)) {
                is DomainResult.Ok -> notify("已从模型池移出 $modelId", false)
                is DomainResult.Err -> notify(r.error.message, true)
            }
        } else {
            val id = PoolEntryId("pool-${UUID.randomUUID().toString().take(8)}")
            val entry = AiPoolEntry.of(id, providerId, modelId, modelId, priority = 0, weight = 1, enabled = true)
            when (val r = container.aiGatewayFacade.savePoolEntry(entry, SecretUpdate.Keep)) {
                is DomainResult.Ok -> notify("已将 $modelId 加入模型池", false)
                is DomainResult.Err -> notify(r.error.message, true)
            }
        }
    }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        EditorialHeader(
            title = provider.name.ifBlank { "服务商配置" },
            onBack = onBack,
            useDisplayStyle = false,
            trailing = {
                PrimaryCtaButton("保存", onClick = { scope.launch { saveCurrentProvider(showSuccess = true) } })
            },
        )
        statusText?.let { msg ->
            Box(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                StatusBanner(msg, isError = statusError, onDismiss = { statusText = null })
            }
        }
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Core connection card
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                EditorialTextField(name, { name = it }, label = "服务商名称")
                Spacer(Modifier.height(10.dp))
                Text("协议类型", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Spacer(Modifier.height(6.dp))
                SunkenSegmentedBar(
                    items = ProviderKind.entries.map { it.labelZh() },
                    selectedIndex = kind.ordinal,
                    onSelect = { kind = ProviderKind.entries[it] },
                )
                if (kind == ProviderKind.OPENAI_COMPATIBLE) {
                    Spacer(Modifier.height(10.dp))
                    Text("接口传输模式", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Spacer(Modifier.height(6.dp))
                    SunkenSegmentedBar(
                        items = OpenAiWireMode.entries.map { it.labelZh() },
                        selectedIndex = wireMode.ordinal,
                        onSelect = { wireMode = OpenAiWireMode.entries[it] },
                    )
                }
                Spacer(Modifier.height(10.dp))
                EditorialTextField(baseUrl, { baseUrl = it }, label = "接口地址", placeholder = "https://api.openai.com")
                Spacer(Modifier.height(10.dp))
                EditorialTextField(
                    apiKey,
                    { apiKey = it },
                    label = "访问密钥（本地服务可留空）",
                    placeholder = if (provider.hasApiKey) "已保存密钥，留空保持不变" else "粘贴密钥",
                )
                Spacer(Modifier.height(8.dp))
                EditorialSwitchRow("启用此服务商", enabled, { enabled = it })
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton(
                        text = if (fetching) "拉取中…" else "拉取远端模型列表",
                        enabled = !fetching,
                        onClick = {
                            scope.launch {
                                fetching = true
                                val saved = saveCurrentProvider()
                                if (saved != null) {
                                    when (val r = container.fetchAndCacheModels(saved.id)) {
                                        is DomainResult.Ok -> notify("已拉取并缓存 ${r.value.size} 个模型", false)
                                        is DomainResult.Err -> notify(r.error.message, true)
                                    }
                                }
                                fetching = false
                            }
                        },
                    )
                    SecondaryOutlineButton(
                        text = if (diagnosing) "测试中…" else "测试连接",
                        enabled = !diagnosing,
                        onClick = {
                            scope.launch {
                                diagnosing = true
                                val saved = saveCurrentProvider()
                                if (saved != null) {
                                    val firstModel = providerPoolByModel.keys.firstOrNull() ?: cachedModels.firstOrNull()?.id
                                    when (val r = container.aiGatewayFacade.runDiagnostics(saved.id, firstModel)) {
                                        is DomainResult.Ok -> {
                                            diagnosticSteps = r.value.steps
                                            notify(if (r.value.allPassed) "四步连通性诊断全部通过" else "部分诊断步骤未通过，请查看下方详情", !r.value.allPassed)
                                        }
                                        is DomainResult.Err -> notify(r.error.message, true)
                                    }
                                }
                                diagnosing = false
                            }
                        },
                    )
                }

                if (diagnosticSteps.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    HairlineDivider()
                    Spacer(Modifier.height(8.dp))
                    Text("连通性诊断报告", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    Spacer(Modifier.height(4.dp))
                    diagnosticSteps.forEach { step ->
                        Text(
                            "${if (step.passed) "✓" else "×"} ${diagnosticStepLabelZh(step.step)}（${step.durationMs}ms）：${step.detail}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (step.passed) palette.success else palette.danger,
                        )
                    }
                }
            }

            // Remote models & pool toggling card
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("模型列表（已入池 ${providerPoolByModel.size} / 已拉取 ${cachedModels.size}）", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    EditorialTextField(manualModel, { manualModel = it }, label = "手动添加模型名称", modifier = Modifier.weight(1f))
                    SecondaryOutlineButton("+ 加入池", onClick = {
                        val m = manualModel.trim()
                        if (m.isEmpty()) { notify("请输入模型名称", true); return@SecondaryOutlineButton }
                        scope.launch {
                            if (providerPoolByModel.containsKey(m)) notify("该模型已在模型池中", false)
                            else { toggleModelInPool(m); manualModel = "" }
                        }
                    })
                }
                if (cachedModels.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    EditorialTextField(modelSearch, { modelSearch = it }, placeholder = "搜索已拉取的模型…")
                    Spacer(Modifier.height(6.dp))
                    filteredModels.take(80).forEach { m ->
                        val inPool = providerPoolByModel.containsKey(m.id)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(StminiShapes.Small)
                                .padding(vertical = 7.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(m.id, style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (inPool) FontWeight.SemiBold else FontWeight.Normal), color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val flags = buildList {
                                    if (m.vision) add("看图")
                                    if (m.pdf) add("PDF")
                                    if (m.reasoning) add("思考")
                                    m.contextWindow?.let { add("${it / 1000}K 上下文") }
                                }.joinToString(" · ")
                                if (flags.isNotBlank()) Text(flags, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            }
                            SunkenChip(
                                text = if (inPool) "已在池中（移出）" else "+ 加入池",
                                selected = inPool,
                                onClick = { scope.launch { toggleModelInPool(m.id) } },
                            )
                        }
                        HairlineDivider()
                    }
                    if (filteredModels.size > 80) {
                        Spacer(Modifier.height(6.dp))
                        Text("已显示前 80 项，请使用上方搜索缩小范围。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                } else {
                    Spacer(Modifier.height(8.dp))
                    Text("尚未拉取模型列表，点击上方「拉取远端模型列表」或直接手动输入。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                }
            }

            // Level 2 collapsible: custom headers & delete
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    Modifier.fillMaxWidth().clickable { showHeaders = !showHeaders },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("自定义请求头与危险操作", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                        Text("附加请求头、脱敏字段与删除服务商", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                    Icon(
                        if (showHeaders) StminiIcons.ChevronUp else StminiIcons.ChevronDown,
                        contentDescription = null,
                        tint = palette.tertiary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                AnimatedVisibility(visible = showHeaders) {
                    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        HairlineDivider()
                        EditorialTextField(
                            headersText, { headersText = it },
                            label = "自定义请求头（每行 名称: 值）",
                            singleLine = false, minLines = 3, maxLines = 6,
                        )
                        EditorialTextField(
                            sensitiveText, { sensitiveText = it },
                            label = "额外脱敏请求头名（逗号分隔）",
                        )
                        SecondaryOutlineButton("保存请求头", onClick = { scope.launch { saveCurrentProvider(showSuccess = true) } })
                        HairlineDivider()
                        SecondaryOutlineButton("删除此服务商", onClick = { confirmDelete = true }, destructive = true)
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (confirmDelete) {
        ConfirmDeleteDialog(
            title = "删除服务商「${provider.name}」？",
            message = "将同时移除关联的模型池节点与已缓存的模型列表，此操作不可撤销。",
            onConfirm = {
                confirmDelete = false
                scope.launch {
                    when (val r = container.aiGatewayFacade.deleteProvider(providerId, forceDetach = true)) {
                        is DomainResult.Ok -> {
                            container.clearProviderModels(providerId)
                            if (container.embeddingSelection.value.providerId == providerId.value) {
                                container.saveEmbeddingSelection("", "")
                            }
                            onBack()
                        }
                        is DomainResult.Err -> notify(r.error.message, true)
                    }
                }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}
