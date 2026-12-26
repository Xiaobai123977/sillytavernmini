package com.stmini.app.feature.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
private fun WebUiSettingsPanel(
    container: StminiAppContainer,
    onMessage: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val config by container.imageGenFacade.config.collectAsState()
    val webUi = config.webUi

    var baseUrl by remember(webUi.baseUrl) { mutableStateOf(webUi.baseUrl) }
    var checkpoint by remember(webUi.checkpoint) { mutableStateOf(webUi.checkpoint) }
    var sampler by remember(webUi.samplerName) { mutableStateOf(webUi.samplerName) }
    var scheduler by remember(webUi.scheduler) { mutableStateOf(webUi.scheduler) }
    var steps by remember(webUi.steps) { mutableStateOf(webUi.steps.toString()) }
    var cfgScale by remember(webUi.cfgScale) { mutableStateOf(webUi.cfgScale.toString()) }
    var width by remember(webUi.width) { mutableStateOf(webUi.width.toString()) }
    var height by remember(webUi.height) { mutableStateOf(webUi.height.toString()) }
    var negative by remember(webUi.negativePrompt) { mutableStateOf(webUi.negativePrompt) }
    var hrScale by remember(webUi.hrScale) { mutableStateOf(webUi.hrScale.toString()) }
    var hrUpscaler by remember(webUi.hrUpscaler) { mutableStateOf(webUi.hrUpscaler) }
    var denoising by remember(webUi.denoisingStrength) { mutableStateOf(webUi.denoisingStrength.toString()) }
    var authUser by remember(webUi.basicAuthUser) { mutableStateOf(webUi.basicAuthUser) }
    var authPass by remember { mutableStateOf("") }

    fun saveWebUi(updated: WebUiConfig, message: String = "WebUI 参数已保存") {
        scope.launch {
            val r = container.imageGenFacade.saveConfig(config.copy(webUi = updated))
            onMessage(if (r is DomainResult.Ok) message else (r as DomainResult.Err).error.message, r is DomainResult.Err)
        }
    }

    EditorialCard(contentPadding = PaddingValues(16.dp)) {
        Text("WebUI（A1111 / Forge）连接", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
        Spacer(Modifier.height(6.dp))
        Text("调用 /sdapi/v1/txt2img 接口出图，请确保后端已启用 --api 参数。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
        Spacer(Modifier.height(8.dp))
        EditorialTextField(baseUrl, { baseUrl = it }, label = "WebUI 服务地址", placeholder = "http://127.0.0.1:7860")
        Spacer(Modifier.height(8.dp))
        EditorialTextField(checkpoint, { checkpoint = it }, label = "模型 Checkpoint（可选，留空用后端当前模型）")
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditorialTextField(sampler, { sampler = it }, label = "采样器", modifier = Modifier.weight(1f))
            EditorialTextField(scheduler, { scheduler = it }, label = "调度器", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditorialTextField(steps, { steps = it }, label = "步数", modifier = Modifier.weight(1f))
            EditorialTextField(cfgScale, { cfgScale = it }, label = "CFG 引导系数", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditorialTextField(width, { width = it }, label = "宽度", modifier = Modifier.weight(1f))
            EditorialTextField(height, { height = it }, label = "高度", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        EditorialTextField(negative, { negative = it }, label = "附加负面提示词（可选）", singleLine = false, minLines = 2, maxLines = 4)
        EditorialSwitchRow("锁定竖版画幅", webUi.orientationLock, { v -> saveWebUi(webUi.copy(orientationLock = v)) })
        SecondaryOutlineButton("保存基础参数", onClick = {
            saveWebUi(
                webUi.copy(
                    baseUrl = baseUrl.trim().trimEnd('/'),
                    checkpoint = checkpoint.trim(),
                    samplerName = sampler.trim().ifBlank { "Euler a" },
                    scheduler = scheduler.trim().ifBlank { "Automatic" },
                    steps = (steps.toIntOrNull() ?: 28).coerceIn(1, 150),
                    cfgScale = cfgScale.toDoubleOrNull() ?: 7.0,
                    width = (width.toIntOrNull() ?: 832).coerceIn(64, 4096),
                    height = (height.toIntOrNull() ?: 1216).coerceIn(64, 4096),
                    negativePrompt = negative.trim(),
                ),
            )
        })
    }

    Spacer(Modifier.height(12.dp))
    EditorialCard(contentPadding = PaddingValues(16.dp)) {
        Text("高清修复（Hires. fix）", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
        EditorialSwitchRow("开启高清放大重绘", webUi.enableHr, { v -> saveWebUi(webUi.copy(enableHr = v)) })
        if (webUi.enableHr) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EditorialTextField(hrScale, { hrScale = it }, label = "放大倍率", modifier = Modifier.weight(1f))
                EditorialTextField(hrUpscaler, { hrUpscaler = it }, label = "放大算法", modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            EditorialTextField(denoising, { denoising = it }, label = "重绘幅度 (0~1)")
            Spacer(Modifier.height(8.dp))
            SecondaryOutlineButton("保存高清修复参数", onClick = {
                saveWebUi(
                    webUi.copy(
                        hrScale = (hrScale.toDoubleOrNull() ?: 1.5).coerceIn(1.0, 4.0),
                        hrUpscaler = hrUpscaler.trim().ifBlank { "Latent" },
                        denoisingStrength = (denoising.toDoubleOrNull() ?: 0.7).coerceIn(0.0, 1.0),
                    ),
                )
            })
        }
    }

    Spacer(Modifier.height(12.dp))
    EditorialCard(contentPadding = PaddingValues(16.dp)) {
        Text("WebUI Basic 认证（可选）", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
        Text(
            if (webUi.basicAuthSecretRef.isNullOrBlank()) "未设置 Basic 密码" else "已绑定 Basic 密码引用",
            style = MaterialTheme.typography.labelSmall,
            color = palette.tertiary,
        )
        Spacer(Modifier.height(8.dp))
        EditorialTextField(authUser, { authUser = it }, label = "Basic 用户名")
        Spacer(Modifier.height(8.dp))
        EditorialTextField(authPass, { authPass = it }, label = "Basic 密码（留空保持不变）")
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryOutlineButton("保存认证", onClick = {
                scope.launch {
                    val ref = if (authPass.isNotBlank()) {
                        val r = "webui_basic_auth"
                        container.secretStore.put(r, SecretMaterial.of(authPass.trim()))
                        r
                    } else webUi.basicAuthSecretRef
                    val next = webUi.copy(basicAuthUser = authUser.trim(), basicAuthSecretRef = ref)
                    container.imageGenFacade.saveConfig(config.copy(webUi = next))
                    authPass = ""
                    onMessage("WebUI 认证信息已保存", false)
                }
            })
            if (!webUi.basicAuthSecretRef.isNullOrBlank() || webUi.basicAuthUser.isNotBlank()) {
                SecondaryOutlineButton("清除认证", onClick = {
                    saveWebUi(webUi.copy(basicAuthUser = "", basicAuthSecretRef = null), "已清除 Basic 认证")
                    authUser = ""; authPass = ""
                })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsImageGenSection(
    container: StminiAppContainer,
    onMessage: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val config by container.imageGenFacade.config.collectAsState()
    val poolEntries by container.aiGatewayFacade.poolEntries.collectAsState()

    var editingEndpoint by remember { mutableStateOf<NaiEndpoint?>(null) }
    var creatingEndpoint by remember { mutableStateOf(false) }
    var editingPlan by remember { mutableStateOf<NaiPlan?>(null) }
    var creatingPlan by remember { mutableStateOf(false) }
    var editingServer by remember { mutableStateOf<ComfyServer?>(null) }
    var creatingServer by remember { mutableStateOf(false) }
    var editingPreset by remember { mutableStateOf<ComfyPreset?>(null) }
    var creatingPreset by remember { mutableStateOf(false) }
    var objectInfoText by remember { mutableStateOf<String?>(null) }
    var maxTurnsText by remember(config.maxImagesPerTurn) { mutableStateOf(config.maxImagesPerTurn.toString()) }
    var customPlannerPrompt by remember(config.customPlannerPrompt) { mutableStateOf(config.customPlannerPrompt.orEmpty()) }
    var showPlannerMenu by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // Level 1: Daily high-frequency settings
        EditorialCard(contentPadding = PaddingValues(16.dp)) {
            Text("出图后端", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
            Spacer(Modifier.height(8.dp))
            SunkenSegmentedBar(
                items = listOf("NovelAI", "ComfyUI", "WebUI"),
                selectedIndex = when (config.backend) {
                    ImageBackendKind.NAI -> 0
                    ImageBackendKind.COMFYUI -> 1
                    ImageBackendKind.WEBUI -> 2
                },
                onSelect = { idx ->
                    val nextBackend = when (idx) {
                        0 -> ImageBackendKind.NAI
                        1 -> ImageBackendKind.COMFYUI
                        else -> ImageBackendKind.WEBUI
                    }
                    scope.launch { container.imageGenFacade.saveConfig(config.copy(backend = nextBackend)) }
                },
            )
            Spacer(Modifier.height(8.dp))
            EditorialSwitchRow("回复后自动规划画面", config.autoPlanOnReply, { v -> scope.launch { container.imageGenFacade.saveConfig(config.copy(autoPlanOnReply = v)) } })
            EditorialSwitchRow("规划后自动出图", config.autoGenerateImages, { v -> scope.launch { container.imageGenFacade.saveConfig(config.copy(autoGenerateImages = v)) } })
            EditorialSwitchRow("沉浸式大图展示", config.immersiveDisplay, { v -> scope.launch { container.imageGenFacade.saveConfig(config.copy(immersiveDisplay = v)) } })
            EditorialSwitchRow("参考剧情记忆保持一致（服装/伤势/场景）", config.includeMemorySummaryInPrompt, { v -> scope.launch { container.imageGenFacade.saveConfig(config.copy(includeMemorySummaryInPrompt = v)) } })
            Spacer(Modifier.height(6.dp))
            Text("展示尺寸", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            Spacer(Modifier.height(4.dp))
            val sizeKeys = listOf("small", "medium", "large")
            SunkenSegmentedBar(
                items = sizeKeys.map(::displaySizeLabelZh),
                selectedIndex = sizeKeys.indexOf(config.displaySize.lowercase()).coerceAtLeast(1),
                onSelect = { idx ->
                    val size = sizeKeys[idx]
                    scope.launch { container.imageGenFacade.saveConfig(config.copy(displaySize = size)) }
                },
            )
        }

        // Level 1: Active plan / server pinned first
        if (config.backend == ImageBackendKind.NAI) {
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("NovelAI 方案 (${config.naiPlans.size})", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    SecondaryOutlineButton("新增方案", onClick = { creatingPlan = true })
                }
                if (config.naiPlans.isEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text("尚未创建 NovelAI 方案", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                }
                config.naiPlans.forEachIndexed { idx, plan ->
                    val isActive = idx == 0
                    HairlineListRow(
                        title = plan.name + if (isActive) " · 当前生效" else "",
                        subtitle = "${plan.model} · ${plan.sampler} · ${plan.steps}步 · 引导系数 ${formatDecimal(plan.scale)}",
                        meta = "竖屏 ${plan.portraitSize} / 横屏 ${plan.landscapeSize} · 风格参考 ${plan.activeVibes.size} · 精准参考 ${plan.activePreciseRefs.size}",
                        onClick = { editingPlan = plan },
                    ) {
                        if (!isActive) {
                            SunkenChip("设为生效", selected = false, onClick = {
                                scope.launch {
                                    val reordered = listOf(plan) + config.naiPlans.filterNot { it.id == plan.id }
                                    container.imageGenFacade.saveConfig(config.copy(naiPlans = reordered))
                                    onMessage("已切换生效方案：${plan.name}", false)
                                }
                            })
                        }
                        IconButton(onClick = {
                            scope.launch {
                                container.imageGenFacade.saveConfig(config.copy(naiPlans = config.naiPlans.filterNot { it.id == plan.id }))
                            }
                        }, modifier = Modifier.size(30.dp)) {
                            Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("NovelAI 接入点 (${config.naiEndpoints.size})", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    SecondaryOutlineButton("新增", onClick = { creatingEndpoint = true })
                }
                config.naiEndpoints.forEach { ep ->
                    HairlineListRow(
                        title = ep.name,
                        subtitle = ep.baseUrl,
                        meta = if (ep.secretRef.isNullOrBlank()) "未设置密钥" else "已绑定密钥",
                        onClick = { editingEndpoint = ep },
                    ) {
                        if (config.naiEndpoints.size > 1) {
                            IconButton(onClick = {
                                scope.launch {
                                    container.imageGenFacade.saveConfig(config.copy(naiEndpoints = config.naiEndpoints.filterNot { it.id == ep.id }))
                                }
                            }, modifier = Modifier.size(30.dp)) {
                                Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                }
            }
        } else if (config.backend == ImageBackendKind.WEBUI) {
            WebUiSettingsPanel(container = container, onMessage = onMessage)
        } else {
            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("ComfyUI 预设 (${config.comfyPresets.size})", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    SecondaryOutlineButton("新增预设", onClick = { creatingPreset = true })
                }
                config.comfyPresets.forEachIndexed { idx, preset ->
                    val isActive = idx == 0
                    HairlineListRow(
                        title = preset.name + if (isActive) " · 当前生效" else "",
                        subtitle = "${preset.kind.labelZh()} · ${preset.mode.labelZh()} · ${preset.simpleConfig.checkpoint.ifBlank { "工作流" }}",
                        onClick = { editingPreset = preset },
                    ) {
                        if (!isActive) {
                            SunkenChip("设为生效", selected = false, onClick = {
                                scope.launch {
                                    val reorderedPresets = listOf(preset) + config.comfyPresets.filterNot { it.id == preset.id }
                                    val targetSrv = config.comfyServers.firstOrNull { it.id == preset.serverId }
                                    val reorderedServers = if (targetSrv != null) {
                                        listOf(targetSrv) + config.comfyServers.filterNot { it.id == targetSrv.id }
                                    } else config.comfyServers
                                    container.imageGenFacade.saveConfig(config.copy(comfyPresets = reorderedPresets, comfyServers = reorderedServers))
                                    onMessage("已切换生效 ComfyUI 预设：${preset.name}", false)
                                }
                            })
                        }
                        IconButton(onClick = {
                            scope.launch {
                                container.imageGenFacade.saveConfig(config.copy(comfyPresets = config.comfyPresets.filterNot { it.id == preset.id }))
                            }
                        }, modifier = Modifier.size(30.dp)) {
                            Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("ComfyUI 服务器 (${config.comfyServers.size})", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    SecondaryOutlineButton("新增服务器", onClick = { creatingServer = true })
                }
                config.comfyServers.forEachIndexed { idx, srv ->
                    HairlineListRow(
                        title = srv.name + if (idx == 0) " · 默认" else "",
                        subtitle = srv.baseUrl,
                        onClick = { editingServer = srv },
                    ) {
                        SecondaryOutlineButton("模型", onClick = {
                            scope.launch {
                                when (val r = container.imageGenClient.comfyObjectInfo(srv)) {
                                    is DomainResult.Ok -> objectInfoText = r.value.take(1500)
                                    is DomainResult.Err -> onMessage(r.error.message, true)
                                }
                            }
                        })
                        IconButton(onClick = {
                            scope.launch {
                                container.imageGenFacade.saveConfig(config.copy(comfyServers = config.comfyServers.filterNot { it.id == srv.id }))
                            }
                        }, modifier = Modifier.size(30.dp)) {
                            Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(15.dp))
                        }
                    }
                }
                objectInfoText?.let { info ->
                    Spacer(Modifier.height(6.dp))
                    Text(info, style = MaterialTheme.typography.labelSmall, color = palette.secondary, maxLines = 8)
                }
            }
        }

        // Level 2: Collapsible advanced settings
        EditorialCard(contentPadding = PaddingValues(16.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable { showAdvanced = !showAdvanced },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("高级参数与规划器", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                    Text("副渠道、规划提示词、JPG 转存、单轮张数", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                }
                Icon(
                    if (showAdvanced) StminiIcons.ChevronUp else StminiIcons.ChevronDown,
                    contentDescription = null,
                    tint = palette.tertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
            AnimatedVisibility(visible = showAdvanced) {
                Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HairlineDivider()
                    val currentPlannerLabel = poolEntries.firstOrNull { it.id.value == config.plannerModelId }
                        ?.let { "${it.displayName.ifBlank { it.modelId }} (${it.modelId})" }
                        ?: "跟随主路由默认模型"
                    Box {
                        SettingsGroupRow(
                            title = "剧情规划副渠道",
                            subtitle = currentPlannerLabel,
                            showDivider = false,
                            onClick = { showPlannerMenu = true },
                        )
                        DropdownMenu(
                            expanded = showPlannerMenu,
                            onDismissRequest = { showPlannerMenu = false },
                            containerColor = palette.surface,
                            shape = StminiShapes.Medium,
                            border = BorderStroke(1.dp, palette.hairline),
                        ) {
                            DropdownMenuItem(
                                text = { Text("跟随主路由默认模型") },
                                onClick = {
                                    showPlannerMenu = false
                                    scope.launch { container.imageGenFacade.saveConfig(config.copy(plannerModelId = null, plannerChannelProviderId = null)) }
                                },
                            )
                            poolEntries.forEach { entry ->
                                DropdownMenuItem(
                                    text = { Text("${entry.displayName.ifBlank { entry.modelId }} · ${entry.modelId}") },
                                    onClick = {
                                        showPlannerMenu = false
                                        scope.launch {
                                            container.imageGenFacade.saveConfig(
                                                config.copy(plannerModelId = entry.id.value, plannerChannelProviderId = entry.providerId),
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                    EditorialTextField(customPlannerPrompt, { customPlannerPrompt = it }, label = "自定义规划提示词（留空用默认）", singleLine = false, minLines = 2, maxLines = 5)
                    SecondaryOutlineButton("保存提示词", onClick = {
                        scope.launch {
                            container.imageGenFacade.saveConfig(config.copy(customPlannerPrompt = customPlannerPrompt.takeIf(String::isNotBlank)))
                            onMessage("已保存规划提示词", false)
                        }
                    })
                    EditorialSwitchRow("转存 JPG 省空间", config.convertToJpg, { v -> scope.launch { container.imageGenFacade.saveConfig(config.copy(convertToJpg = v)) } })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        EditorialTextField(maxTurnsText, { maxTurnsText = it }, label = "单轮最大图数", modifier = Modifier.weight(1f))
                        SecondaryOutlineButton("保存", onClick = {
                            val n = maxTurnsText.toIntOrNull()?.coerceIn(1, 8) ?: 2
                            scope.launch { container.imageGenFacade.saveConfig(config.copy(maxImagesPerTurn = n)); onMessage("已保存出图数量", false) }
                        })
                    }
                }
            }
        }
    }

    // NAI Endpoint Dialog
    if (creatingEndpoint || editingEndpoint != null) {
        val existing = editingEndpoint
        var name by remember(existing) { mutableStateOf(existing?.name ?: "NovelAI") }
        var baseUrl by remember(existing) { mutableStateOf(existing?.baseUrl ?: "https://image.novelai.net") }
        var apiKey by remember(existing) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { creatingEndpoint = false; editingEndpoint = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text(if (existing == null) "新增 NovelAI 接入点" else "编辑接入点", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(name, { name = it }, label = "名称")
                    EditorialTextField(baseUrl, { baseUrl = it }, label = "接口地址")
                    EditorialTextField(apiKey, { apiKey = it }, label = "访问令牌（留空保持不变）", placeholder = "粘贴令牌")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = existing?.id ?: "ep-${UUID.randomUUID().toString().take(8)}"
                    scope.launch {
                        val secretRef = if (apiKey.isNotBlank()) {
                            val ref = "nai_ep:$id"
                            container.secretStore.put(ref, SecretMaterial.of(apiKey.trim()))
                            ref
                        } else existing?.secretRef
                        val next = NaiEndpoint(id, name.trim().ifBlank { "NovelAI" }, baseUrl.trim(), secretRef, existing?.maxConcurrency ?: 1)
                        val list = if (existing == null) config.naiEndpoints + next else config.naiEndpoints.map { if (it.id == existing.id) next else it }
                        container.imageGenFacade.saveConfig(config.copy(naiEndpoints = list))
                        creatingEndpoint = false; editingEndpoint = null
                        onMessage("接入点已保存", false)
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { creatingEndpoint = false; editingEndpoint = null }) { Text("取消", color = palette.secondary) } },
        )
    }

    // NAI Plan Dialog
    if (creatingPlan || editingPlan != null) {
        val existing = editingPlan
        var name by remember(existing) { mutableStateOf(existing?.name ?: "默认方案") }
        var endpointId by remember(existing) { mutableStateOf(existing?.endpointId ?: config.naiEndpoints.firstOrNull()?.id ?: "official") }
        var model by remember(existing) { mutableStateOf(existing?.model ?: "nai-diffusion-4-5-full") }
        var sampler by remember(existing) { mutableStateOf(existing?.sampler ?: "k_euler_ancestral") }
        var noise by remember(existing) { mutableStateOf(existing?.noiseSchedule ?: "karras") }
        var steps by remember(existing) { mutableStateOf((existing?.steps ?: 28).toString()) }
        var scale by remember(existing) { mutableStateOf((existing?.scale ?: 5.0).toString()) }
        var rescale by remember(existing) { mutableStateOf((existing?.cfgRescale ?: 0.0).toString()) }
        var portrait by remember(existing) { mutableStateOf(existing?.portraitSize ?: "832x1216") }
        var landscape by remember(existing) { mutableStateOf(existing?.landscapeSize ?: "1216x832") }
        var lockOrient by remember(existing) { mutableStateOf(existing?.orientationLock ?: false) }
        var enableNl by remember(existing) { mutableStateOf(existing?.enableNaturalLanguage ?: false) }
        var artistId by remember(existing) { mutableStateOf(existing?.artistPresetId) }
        var qualOverride by remember(existing) { mutableStateOf(existing?.qualityTagsOverride.orEmpty()) }
        var negOverride by remember(existing) { mutableStateOf(existing?.negativeOverride.orEmpty()) }
        val activeVibeIds = remember(existing) { mutableStateListOf<String>().apply { addAll(existing?.activeVibes?.map { it.vibeId }.orEmpty()) } }
        val activeRefIds = remember(existing) { mutableStateListOf<String>().apply { addAll(existing?.activePreciseRefs?.map { it.referenceId }.orEmpty()) } }

        AlertDialog(
            onDismissRequest = { creatingPlan = false; editingPlan = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text(if (existing == null) "新增 NovelAI 方案" else "编辑方案", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(name, { name = it }, label = "方案名称")
                    EditorialTextField(model, { model = it }, label = "模型", placeholder = "nai-diffusion-4-5-full")
                    if (config.naiEndpoints.isNotEmpty()) {
                        Text("接入点", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        SunkenSegmentedBar(
                            items = config.naiEndpoints.map { it.name },
                            selectedIndex = config.naiEndpoints.indexOfFirst { it.id == endpointId }.coerceAtLeast(0),
                            onSelect = { endpointId = config.naiEndpoints[it].id },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(sampler, { sampler = it }, label = "采样器", modifier = Modifier.weight(1f))
                        EditorialTextField(noise, { noise = it }, label = "噪声调度", modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(steps, { steps = it }, label = "步数", modifier = Modifier.weight(1f))
                        EditorialTextField(scale, { scale = it }, label = "引导系数", modifier = Modifier.weight(1f))
                        EditorialTextField(rescale, { rescale = it }, label = "重缩放", modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(portrait, { portrait = it }, label = "竖版尺寸", modifier = Modifier.weight(1f))
                        EditorialTextField(landscape, { landscape = it }, label = "横版尺寸", modifier = Modifier.weight(1f))
                    }
                    EditorialSwitchRow("锁定竖版画幅", lockOrient, { lockOrient = it })
                    EditorialSwitchRow("启用自然语言描述", enableNl, { enableNl = it })
                    if (config.artistPresets.isNotEmpty()) {
                        Text("画师串", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        val artistItems = listOf("无") + config.artistPresets.map { it.name }
                        val sel = if (artistId == null) 0 else (config.artistPresets.indexOfFirst { it.id == artistId } + 1).coerceAtLeast(0)
                        SunkenSegmentedBar(artistItems, sel, { idx -> artistId = if (idx == 0) null else config.artistPresets[idx - 1].id })
                    }
                    EditorialTextField(qualOverride, { qualOverride = it }, label = "质量词覆盖（可选）")
                    EditorialTextField(negOverride, { negOverride = it }, label = "负面词覆盖（可选）", singleLine = false, minLines = 2, maxLines = 4)
                    if (config.vibes.isNotEmpty()) {
                        Text("启用风格参考", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            config.vibes.forEach { v ->
                                val sel = v.id in activeVibeIds
                                SunkenChip(v.name, sel, { if (sel) activeVibeIds.remove(v.id) else activeVibeIds.add(v.id) })
                            }
                        }
                    }
                    if (config.preciseReferences.isNotEmpty()) {
                        Text("启用精准参考图", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            config.preciseReferences.forEach { r ->
                                val sel = r.id in activeRefIds
                                SunkenChip(r.name, sel, { if (sel) activeRefIds.remove(r.id) else activeRefIds.add(r.id) })
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val next = NaiPlan(
                        id = existing?.id ?: "plan-${UUID.randomUUID().toString().take(8)}",
                        name = name.trim().ifBlank { "方案" },
                        endpointId = endpointId,
                        model = model.trim(),
                        sampler = sampler.trim(),
                        noiseSchedule = noise.trim(),
                        steps = steps.toIntOrNull() ?: 28,
                        scale = scale.toDoubleOrNull() ?: 5.0,
                        cfgRescale = rescale.toDoubleOrNull() ?: 0.0,
                        portraitSize = portrait.trim(),
                        landscapeSize = landscape.trim(),
                        orientationLock = lockOrient,
                        enableNaturalLanguage = enableNl,
                        artistPresetId = artistId,
                        qualityTagsOverride = qualOverride.takeIf(String::isNotBlank),
                        negativeOverride = negOverride.takeIf(String::isNotBlank),
                        activeVibes = activeVibeIds.map { id -> existing?.activeVibes?.firstOrNull { it.vibeId == id } ?: NaiVibeRef(id) },
                        activePreciseRefs = activeRefIds.map { id -> existing?.activePreciseRefs?.firstOrNull { it.referenceId == id } ?: NaiPreciseRefConfig(id) },
                    )
                    scope.launch {
                        val list = if (existing == null) config.naiPlans + next else config.naiPlans.map { if (it.id == existing.id) next else it }
                        container.imageGenFacade.saveConfig(config.copy(naiPlans = list))
                        creatingPlan = false; editingPlan = null
                        onMessage("NovelAI 方案已保存", false)
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { creatingPlan = false; editingPlan = null }) { Text("取消", color = palette.secondary) } },
        )
    }

    // ComfyUI Server Dialog
    if (creatingServer || editingServer != null) {
        val existing = editingServer
        var name by remember(existing) { mutableStateOf(existing?.name ?: "本地 ComfyUI") }
        var baseUrl by remember(existing) { mutableStateOf(existing?.baseUrl ?: "http://127.0.0.1:8188") }
        AlertDialog(
            onDismissRequest = { creatingServer = false; editingServer = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text(if (existing == null) "新增 ComfyUI 服务器" else "编辑服务器", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(name, { name = it }, label = "名称")
                    EditorialTextField(baseUrl, { baseUrl = it }, label = "地址（支持明文 http://）")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val next = ComfyServer(existing?.id ?: "srv-${UUID.randomUUID().toString().take(8)}", name.trim().ifBlank { "ComfyUI" }, baseUrl.trim(), existing?.maxConcurrency ?: 1)
                    scope.launch {
                        val list = if (existing == null) config.comfyServers + next else config.comfyServers.map { if (it.id == existing.id) next else it }
                        container.imageGenFacade.saveConfig(config.copy(comfyServers = list))
                        creatingServer = false; editingServer = null
                        onMessage("服务器已保存", false)
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { creatingServer = false; editingServer = null }) { Text("取消", color = palette.secondary) } },
        )
    }

    // ComfyUI Preset Dialog
    if (creatingPreset || editingPreset != null) {
        val existing = editingPreset
        var name by remember(existing) { mutableStateOf(existing?.name ?: "插画预设") }
        var serverId by remember(existing) { mutableStateOf(existing?.serverId ?: config.comfyServers.firstOrNull()?.id.orEmpty()) }
        var kind by remember(existing) { mutableStateOf(existing?.kind ?: ComfyPresetKind.ILLUSTRATION) }
        var mode by remember(existing) { mutableStateOf(existing?.mode ?: ComfyPresetMode.SIMPLE) }
        var ckpt by remember(existing) { mutableStateOf(existing?.simpleConfig?.checkpoint.orEmpty()) }
        var vae by remember(existing) { mutableStateOf(existing?.simpleConfig?.vae.orEmpty()) }
        var lora by remember(existing) { mutableStateOf(existing?.simpleConfig?.lora.orEmpty()) }
        var steps by remember(existing) { mutableStateOf((existing?.simpleConfig?.steps ?: 20).toString()) }
        var cfg by remember(existing) { mutableStateOf((existing?.simpleConfig?.cfg ?: 7.0).toString()) }
        var sampler by remember(existing) { mutableStateOf(existing?.simpleConfig?.sampler ?: "euler") }
        var scheduler by remember(existing) { mutableStateOf(existing?.simpleConfig?.scheduler ?: "normal") }
        var workflowJson by remember(existing) { mutableStateOf(existing?.workflowJson ?: "{}") }
        var portrait by remember(existing) { mutableStateOf(existing?.portraitSize ?: "832x1216") }
        var landscape by remember(existing) { mutableStateOf(existing?.landscapeSize ?: "1216x832") }
        var enableNl by remember(existing) { mutableStateOf(existing?.enableNaturalLanguage ?: false) }

        AlertDialog(
            onDismissRequest = { creatingPreset = false; editingPreset = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text(if (existing == null) "新增 ComfyUI 预设" else "编辑预设", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(name, { name = it }, label = "预设名称")
                    if (config.comfyServers.isNotEmpty()) {
                        SunkenSegmentedBar(
                            items = config.comfyServers.map { it.name },
                            selectedIndex = config.comfyServers.indexOfFirst { it.id == serverId }.coerceAtLeast(0),
                            onSelect = { serverId = config.comfyServers[it].id },
                        )
                    }
                    SunkenSegmentedBar(ComfyPresetKind.entries.map { it.labelZh() }, kind.ordinal, { kind = ComfyPresetKind.entries[it] })
                    SunkenSegmentedBar(ComfyPresetMode.entries.map { it.labelZh() }, mode.ordinal, { mode = ComfyPresetMode.entries[it] })
                    if (mode == ComfyPresetMode.SIMPLE) {
                        EditorialTextField(ckpt, { ckpt = it }, label = "主模型文件")
                        EditorialTextField(vae, { vae = it }, label = "色彩编码器（可选）")
                        EditorialTextField(lora, { lora = it }, label = "微调模型（可选）")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorialTextField(steps, { steps = it }, label = "步数", modifier = Modifier.weight(1f))
                            EditorialTextField(cfg, { cfg = it }, label = "引导系数", modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorialTextField(sampler, { sampler = it }, label = "采样器", modifier = Modifier.weight(1f))
                            EditorialTextField(scheduler, { scheduler = it }, label = "调度器", modifier = Modifier.weight(1f))
                        }
                    } else {
                        EditorialTextField(workflowJson, { workflowJson = it }, label = "工作流配置", singleLine = false, minLines = 6, maxLines = 14)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(portrait, { portrait = it }, label = "竖版尺寸", modifier = Modifier.weight(1f))
                        EditorialTextField(landscape, { landscape = it }, label = "横版尺寸", modifier = Modifier.weight(1f))
                    }
                    EditorialSwitchRow("启用自然语言描述", enableNl, { enableNl = it })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val next = ComfyPreset(
                        id = existing?.id ?: "cp-${UUID.randomUUID().toString().take(8)}",
                        name = name.trim().ifBlank { "ComfyUI 预设" },
                        serverId = serverId,
                        kind = kind,
                        mode = mode,
                        simpleConfig = ComfySimpleConfig(
                            checkpoint = ckpt.trim(), vae = vae.trim(), lora = lora.trim(),
                            steps = steps.toIntOrNull() ?: 20, cfg = cfg.toDoubleOrNull() ?: 7.0,
                            sampler = sampler.trim(), scheduler = scheduler.trim(),
                        ),
                        workflowJson = workflowJson,
                        portraitSize = portrait.trim(),
                        landscapeSize = landscape.trim(),
                        enableNaturalLanguage = enableNl,
                    )
                    scope.launch {
                        val list = if (existing == null) config.comfyPresets + next else config.comfyPresets.map { if (it.id == existing.id) next else it }
                        container.imageGenFacade.saveConfig(config.copy(comfyPresets = list))
                        creatingPreset = false; editingPreset = null
                        onMessage("ComfyUI 预设已保存", false)
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { creatingPreset = false; editingPreset = null }) { Text("取消", color = palette.secondary) } },
        )
    }
}
