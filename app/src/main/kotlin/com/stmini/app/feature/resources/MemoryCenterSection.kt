package com.stmini.app.feature.resources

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
import com.stmini.app.feature.chat.entityCategoryLabelZh
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import java.util.UUID

private fun MemoryAccessPolicy.labelZh(): String = when (this) {
    MemoryAccessPolicy.PRIVATE -> "仅本对话"
    MemoryAccessPolicy.CHARACTER_SHARED -> "角色共享"
    MemoryAccessPolicy.GLOBAL_READ_ONLY -> "全局只读"
    MemoryAccessPolicy.GLOBAL_READ_WRITE -> "全局读写"
}

private fun rerankPresetLabelZh(preset: RerankProviderPreset): String = when (preset) {
    RerankProviderPreset.OPENAI_COMPATIBLE -> "OpenAI 兼容"
    RerankProviderPreset.COHERE -> "Cohere"
    RerankProviderPreset.JINA -> "Jina"
    RerankProviderPreset.SILICONFLOW -> "硅基流动"
}

private val entityCategories = listOf(
    MemoryEntityCategory.TIME, MemoryEntityCategory.ITEM,
    MemoryEntityCategory.SCENE, MemoryEntityCategory.NPC_RELATION,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MemoryCenterSection(
    container: StminiAppContainer,
    onMessage: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val activeSession by container.chatFacade.activeSession.collectAsState()
    var scopeTab by remember { mutableStateOf(0) } // 0 = GLOBAL, 1 = CHAT
    val scopeKind = if (scopeTab == 0) MemoryScopeKind.GLOBAL else MemoryScopeKind.CHAT
    val scopeId = if (scopeTab == 0) "global" else (activeSession?.summary?.id?.value.orEmpty())
    val fullScopeString = if (scopeTab == 0) "global" else "chat:$scopeId"

    var atoms by remember { mutableStateOf<List<RecallAtom>>(emptyList()) }
    var profile by remember { mutableStateOf<RecallProfile?>(null) }
    var checkpoint by remember { mutableStateOf<MemoryCheckpoint?>(null) }
    var recallQuery by remember { mutableStateOf("") }
    var recallHits by remember { mutableStateOf<List<MemoryRecallHit>>(emptyList()) }
    var editingAtom by remember { mutableStateOf<RecallAtom?>(null) }
    var creatingAtom by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<RecallAtom?>(null) }

    // Batch 10: structured entities + advanced config + backfill states
    val persistedAdv by container.memoryAdvancedConfig.collectAsState()
    var structuredEntities by remember { mutableStateOf<Map<MemoryEntityCategory, List<MemoryStructuredEntity>>>(emptyMap()) }
    var entityFilter by remember { mutableStateOf<MemoryEntityCategory?>(null) }
    var rewriteEnabled by remember(persistedAdv) { mutableStateOf(persistedAdv.queryRewriteConfig.enabled) }
    var rewriteUseLlm by remember(persistedAdv) { mutableStateOf(persistedAdv.queryRewriteConfig.useLlm) }
    var rerankEnabled by remember(persistedAdv) { mutableStateOf(persistedAdv.rerankConfig.enabled) }
    var rerankPreset by remember(persistedAdv) { mutableStateOf(persistedAdv.rerankConfig.preset) }
    var rerankBaseUrl by remember(persistedAdv) { mutableStateOf(persistedAdv.rerankConfig.baseUrl) }
    var rerankModel by remember(persistedAdv) { mutableStateOf(persistedAdv.rerankConfig.model) }
    var rerankApiKeyInput by remember { mutableStateOf("") }
    var rerankBlendText by remember(persistedAdv) { mutableStateOf(persistedAdv.rerankConfig.blendWeight.toString()) }
    var rerankTopNText by remember(persistedAdv) { mutableStateOf(persistedAdv.rerankConfig.topN.toString()) }
    var showFloorInline by remember(persistedAdv) { mutableStateOf(persistedAdv.showFloorInlineSummary) }
    var forceReDistill by remember { mutableStateOf(false) }
    var backfillRunning by remember { mutableStateOf(false) }
    var backfillProgress by remember { mutableStateOf<BatchBackfillProgress?>(null) }

    // Profile form states
    var accessPolicy by remember { mutableStateOf(MemoryAccessPolicy.PRIVATE) }
    var capacityText by remember { mutableStateOf("256") }
    var distillEnabled by remember { mutableStateOf(true) }
    var distillIntervalText by remember { mutableStateOf("20") }
    var coreText by remember { mutableStateOf("") }

    suspend fun reload() {
        if (scopeKind == MemoryScopeKind.CHAT && scopeId.isBlank()) {
            atoms = emptyList(); profile = null; checkpoint = null; return
        }
        when (val r = container.memoryFacade.listRecallAtoms(scopeKind, scopeId, PageRequest(limit = 200))) {
            is DomainResult.Ok -> atoms = r.value.items
            is DomainResult.Err -> onMessage(r.error.message, true)
        }
        when (val p = container.memoryFacade.getRecallProfile(scopeKind, scopeId)) {
            is DomainResult.Ok -> {
                profile = p.value
                accessPolicy = p.value.accessPolicy
                capacityText = p.value.capacity.toString()
                distillEnabled = p.value.distillationEnabled
                distillIntervalText = p.value.distillationIntervalMessages.toString()
                coreText = p.value.core
            }
            is DomainResult.Err -> onMessage(p.error.message, true)
        }
        checkpoint = if (scopeKind == MemoryScopeKind.CHAT && activeSession != null) {
            (container.memoryFacade.getMemoryCheckpoint(activeSession!!.summary.id) as? DomainResult.Ok)?.value
        } else null
        when (val e = container.memoryFacade.structuredEntities(scopeKind, scopeId)) {
            is DomainResult.Ok -> structuredEntities = e.value
            is DomainResult.Err -> Unit
        }
    }

    LaunchedEffect(scopeKind, scopeId) { reload() }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SunkenSegmentedBar(
            items = listOf("全局记忆", if (activeSession != null) "当前聊天" else "聊天（未打开）"),
            selectedIndex = scopeTab,
            onSelect = { scopeTab = it },
        )

        if (scopeKind == MemoryScopeKind.CHAT && activeSession == null) {
            EditorialCard {
                Text("请先在对话页打开一个会话，即可管理该会话的记忆与蒸馏检查点。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
            }
            return@Column
        }

        // Actions
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryCtaButton("新增记忆", onClick = { creatingAtom = true })
            if (scopeKind == MemoryScopeKind.CHAT && activeSession != null) {
                SecondaryOutlineButton("手动蒸馏", onClick = {
                    scope.launch {
                        when (val r = container.memoryFacade.distillMemories(activeSession!!.summary.id)) {
                            is DomainResult.Ok -> { onMessage("蒸馏完成", false); reload() }
                            is DomainResult.Err -> onMessage(r.error.message, true)
                        }
                    }
                })
            } else {
                SecondaryOutlineButton("压缩全局", onClick = {
                    scope.launch {
                        when (val r = container.memoryFacade.triggerCompaction("global")) {
                            is DomainResult.Ok -> { onMessage("压缩完成：合并 ${r.value.compactedCount} 条", false); reload() }
                            is DomainResult.Err -> onMessage(r.error.message, true)
                        }
                    }
                })
            }
        }

        // Checkpoint status (chat scope)
        checkpoint?.let { cp ->
            EditorialCard(contentPadding = PaddingValues(14.dp), backgroundColor = palette.surfaceSunk) {
                Text("蒸馏检查点", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Text(
                    "至消息：${cp.upToMessageId ?: "-"} · ${if (cp.valid) "有效" else "已失效（分支/删除）"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.secondary,
                )
                if (cp.summary.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(cp.summary, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                }
            }
        }

        // Recall preview
        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("召回预览", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                EditorialTextField(recallQuery, { recallQuery = it }, placeholder = "输入测试查询…", modifier = Modifier.weight(1f))
                SecondaryOutlineButton("预览", onClick = {
                    scope.launch {
                        when (val r = container.memoryFacade.previewRecall(fullScopeString, recallQuery)) {
                            is DomainResult.Ok -> { recallHits = r.value; onMessage("命中 ${r.value.size} 条", false) }
                            is DomainResult.Err -> onMessage(r.error.message, true)
                        }
                    }
                })
            }
            if (recallHits.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                recallHits.forEach { hit ->
                    Text(
                        "• [${"%.2f".format(hit.score)}] ${hit.snippet}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.secondary,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
        }

        // RecallAtom readable card list
        Text("记忆条目 (${atoms.size})", style = MaterialTheme.typography.labelMedium, color = palette.tertiary)
        if (atoms.isEmpty()) {
            Text("暂无记忆条目", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
        }
        atoms.forEach { atom ->
            EditorialCard(onClick = { editingAtom = atom }, contentPadding = PaddingValues(14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "${atom.kind.name}${if (atom.locked) " · 已锁定" else ""}${if (atom.alwaysOn) " · 常驻" else ""}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (atom.locked) palette.clay else palette.tertiary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (atom.locked) "解锁" else "锁定",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.secondary,
                            modifier = Modifier.clickable {
                                scope.launch {
                                    val updated = RecallAtom.of(
                                        atom.id, atom.scope, atom.kind, atom.text, atom.triggers,
                                        locked = !atom.locked, alwaysOn = atom.alwaysOn,
                                        version = atom.version + 1, createdAtEpochMs = atom.createdAtEpochMs,
                                        updatedAtEpochMs = System.currentTimeMillis(), extra = atom.extra,
                                    )
                                    when (val r = container.memoryFacade.saveRecallAtom(updated, atom.version)) {
                                        is DomainResult.Ok -> reload()
                                        is DomainResult.Err -> onMessage(r.error.message, true)
                                    }
                                }
                            },
                        )
                        Text(
                            if (atom.alwaysOn) "取消常驻" else "常驻",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.secondary,
                            modifier = Modifier.clickable {
                                scope.launch {
                                    val updated = RecallAtom.of(
                                        atom.id, atom.scope, atom.kind, atom.text, atom.triggers,
                                        locked = atom.locked, alwaysOn = !atom.alwaysOn,
                                        version = atom.version + 1, createdAtEpochMs = atom.createdAtEpochMs,
                                        updatedAtEpochMs = System.currentTimeMillis(), extra = atom.extra,
                                    )
                                    when (val r = container.memoryFacade.saveRecallAtom(updated, atom.version)) {
                                        is DomainResult.Ok -> reload()
                                        is DomainResult.Err -> onMessage(r.error.message, true)
                                    }
                                }
                            },
                        )
                        Icon(
                            StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary,
                            modifier = Modifier.size(15.dp).clickable { deleteTarget = atom },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(atom.text, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                if (atom.triggers.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text("触发词：${atom.triggers.joinToString(", ")}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                }
            }
        }

        // RecallProfile form
        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("记忆召回配置", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Spacer(Modifier.height(8.dp))
            Text("访问策略", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MemoryAccessPolicy.entries.forEach { policy ->
                    SunkenChip(
                        text = policy.labelZh(),
                        selected = accessPolicy == policy,
                        onClick = { accessPolicy = policy },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EditorialTextField(capacityText, { capacityText = it }, label = "容量上限", modifier = Modifier.weight(1f))
                EditorialTextField(distillIntervalText, { distillIntervalText = it }, label = "蒸馏间隔（消息数）", modifier = Modifier.weight(1f))
            }
            EditorialSwitchRow("自动蒸馏记忆", distillEnabled, { distillEnabled = it })
            EditorialTextField(coreText, { coreText = it }, label = "核心记忆", singleLine = false, minLines = 3, maxLines = 8)
            Spacer(Modifier.height(10.dp))
            SecondaryOutlineButton("保存召回配置", onClick = {
                scope.launch {
                    val cur = profile
                    val next = RecallProfile.of(
                        scope = fullScopeString,
                        distilledThrough = if (scopeKind == MemoryScopeKind.GLOBAL) null else cur?.distilledThrough,
                        distilledAtEpochMs = cur?.distilledAtEpochMs,
                        version = (cur?.version ?: 0L) + 1L,
                        accessPolicy = accessPolicy,
                        capacity = capacityText.toIntOrNull()?.coerceAtLeast(0) ?: 256,
                        distillationEnabled = distillEnabled,
                        distillationIntervalMessages = distillIntervalText.toIntOrNull()?.coerceAtLeast(0) ?: 20,
                        core = coreText,
                        monologue = if (scopeKind == MemoryScopeKind.GLOBAL) "" else cur?.monologue.orEmpty(),
                        extra = cur?.extra ?: RawJsonDocument.empty(),
                    )
                    when (val r = container.memoryFacade.saveRecallProfile(next, cur?.version)) {
                        is DomainResult.Ok -> { onMessage("召回配置已保存", false); reload() }
                        is DomainResult.Err -> onMessage(r.error.message, true)
                    }
                }
            })
        }

        // ===== Batch 10: Structured Entity View =====
        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("结构化实体", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Spacer(Modifier.height(6.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                entityCategories.forEach { category ->
                    SunkenChip(
                        text = entityCategoryLabelZh(category),
                        selected = entityFilter == category,
                        onClick = { entityFilter = if (entityFilter == category) null else category },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            val visibleEntities = structuredEntities.entries
                .filter { entityFilter == null || it.key == entityFilter }
                .flatMap { it.value }
            if (visibleEntities.isEmpty()) {
                Text("暂无结构化实体，蒸馏记忆后自动提取。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
            } else {
                visibleEntities.take(24).forEach { entity ->
                    Text(
                        "• [${entityCategoryLabelZh(entity.category)}] ${entity.name}" + if (entity.detail.isNotBlank()) "：${entity.detail}" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.secondary,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
        }

        // ===== Batch 10: Query Rewrite & Rerank settings =====
        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("查询改写与重排序", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Spacer(Modifier.height(6.dp))
            EditorialSwitchRow("启用查询改写", rewriteEnabled, { rewriteEnabled = it })
            EditorialSwitchRow("使用大模型改写", rewriteUseLlm, { rewriteUseLlm = it })
            EditorialSwitchRow("启用 Rerank 重排序", rerankEnabled, { rerankEnabled = it })
            if (rerankEnabled) {
                Spacer(Modifier.height(4.dp))
                Text("服务商预设", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    RerankProviderPreset.entries.forEach { preset ->
                        SunkenChip(
                            text = rerankPresetLabelZh(preset),
                            selected = rerankPreset == preset,
                            onClick = { rerankPreset = preset },
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(rerankBaseUrl, { rerankBaseUrl = it }, label = "接口地址", modifier = Modifier.weight(1f))
                    EditorialTextField(rerankModel, { rerankModel = it }, label = "模型", modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(rerankBlendText, { rerankBlendText = it }, label = "融合权重 0..1", modifier = Modifier.weight(1f))
                    EditorialTextField(rerankTopNText, { rerankTopNText = it }, label = "Top N", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(6.dp))
                EditorialTextField(
                    rerankApiKeyInput,
                    { rerankApiKeyInput = it },
                    label = if (persistedAdv.rerankConfig.secretRef.isNotBlank()) "Rerank API Key（留空保持已保存密钥）" else "Rerank API Key（可选）",
                )
            }
            Spacer(Modifier.height(4.dp))
            EditorialSwitchRow("楼层内联记忆摘要条", showFloorInline, { showFloorInline = it })
            Spacer(Modifier.height(8.dp))
            SecondaryOutlineButton("保存改写与重排配置", onClick = {
                scope.launch {
                    val secretRef = if (rerankApiKeyInput.isNotBlank()) {
                        container.saveRerankSecret(rerankApiKeyInput).also { rerankApiKeyInput = "" }
                    } else {
                        persistedAdv.rerankConfig.secretRef
                    }
                    val next = com.stmini.app.di.MemoryAdvancedSettings(
                        rerankConfig = RerankConfig(
                            enabled = rerankEnabled,
                            preset = rerankPreset,
                            baseUrl = rerankBaseUrl.trim(),
                            model = rerankModel.trim(),
                            secretRef = secretRef,
                            topN = (rerankTopNText.toIntOrNull() ?: 12).coerceIn(1, 64),
                            blendWeight = (rerankBlendText.toDoubleOrNull() ?: 0.65).coerceIn(0.0, 1.0),
                        ),
                        queryRewriteConfig = QueryRewriteConfig(
                            enabled = rewriteEnabled,
                            useLlm = rewriteUseLlm,
                        ),
                        showFloorInlineSummary = showFloorInline,
                    )
                    container.updateMemoryAdvancedConfig(next)
                    onMessage("已保存查询改写与 Rerank 配置", false)
                }
            })
        }

        // ===== Batch 10: Batch backfill / re-distill controls =====
        if (scopeKind == MemoryScopeKind.CHAT && activeSession != null) {
            EditorialCard(contentPadding = PaddingValues(14.dp)) {
                Text("批量补摘楼层摘要", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(6.dp))
                EditorialSwitchRow("强制重新蒸馏", forceReDistill, { forceReDistill = it })
                if (backfillProgress != null) {
                    val progressValue = backfillProgress!!
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = {
                            if (progressValue.totalBatches <= 0) 1f
                            else progressValue.completedBatches.toFloat() / progressValue.totalBatches
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "批次 ${progressValue.completedBatches}/${progressValue.totalBatches} · 新增 ${progressValue.atomsCreated} 条 · 跳过 ${progressValue.skippedMessages} 楼 · 失败 ${progressValue.failedBatches} 批",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.secondary,
                    )
                }
                Spacer(Modifier.height(8.dp))
                SecondaryOutlineButton(
                    if (backfillRunning) "补摘中…" else "开始批量补摘",
                    onClick = {
                        if (backfillRunning) return@SecondaryOutlineButton
                        backfillRunning = true
                        scope.launch {
                            try {
                                val snapshot = container.chatFacade.openSession(activeSession!!.summary.id)
                                if (snapshot is DomainResult.Ok) {
                                    val result = container.memoryFacade.backfillSummaries(
                                        chatId = snapshot.value.summary.id,
                                        messages = snapshot.value.messages,
                                        batchSize = 6,
                                        forceReDistill = forceReDistill,
                                        onProgress = { backfillProgress = it },
                                    )
                                    when (result) {
                                        is DomainResult.Ok -> onMessage("补摘完成：${result.value.atomsCreated} 条新增", false)
                                        is DomainResult.Err -> onMessage(result.error.message, true)
                                    }
                                    reload()
                                }
                            } finally {
                                backfillRunning = false
                            }
                        }
                    },
                )
            }
        }
    }

    if (creatingAtom || editingAtom != null) {
        val existing = editingAtom
        var kind by remember(existing) { mutableStateOf(existing?.kind ?: RecallKind.FACT) }
        var text by remember(existing) { mutableStateOf(existing?.text.orEmpty()) }
        var triggers by remember(existing) { mutableStateOf(existing?.triggers?.joinToString(", ").orEmpty()) }
        var locked by remember(existing) { mutableStateOf(existing?.locked ?: false) }
        var alwaysOn by remember(existing) { mutableStateOf(existing?.alwaysOn ?: false) }
        AlertDialog(
            onDismissRequest = { creatingAtom = false; editingAtom = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text(if (existing == null) "新增记忆条目" else "编辑记忆条目", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SunkenSegmentedBar(
                        items = RecallKind.entries.map { it.name },
                        selectedIndex = kind.ordinal,
                        onSelect = { kind = RecallKind.entries[it] },
                    )
                    EditorialTextField(text, { text = it }, label = "记忆正文", singleLine = false, minLines = 3, maxLines = 8)
                    EditorialTextField(triggers, { triggers = it }, label = "触发词（逗号分隔）")
                    EditorialSwitchRow("锁定", locked, { locked = it })
                    EditorialSwitchRow("常驻", alwaysOn, { alwaysOn = it })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (text.isBlank()) return@TextButton
                    scope.launch {
                        val now = System.currentTimeMillis()
                        val atom = RecallAtom.of(
                            id = existing?.id ?: "atom-${UUID.randomUUID()}",
                            scope = fullScopeString,
                            kind = kind,
                            text = text.trim(),
                            triggers = triggers.split(',').map(String::trim).filter(String::isNotEmpty),
                            locked = locked,
                            alwaysOn = alwaysOn,
                            version = (existing?.version ?: 0L) + 1L,
                            createdAtEpochMs = existing?.createdAtEpochMs ?: now,
                            updatedAtEpochMs = now,
                            extra = existing?.extra ?: RawJsonDocument.empty(),
                        )
                        when (val r = container.memoryFacade.saveRecallAtom(atom, existing?.version)) {
                            is DomainResult.Ok -> { creatingAtom = false; editingAtom = null; onMessage("已保存记忆", false); reload() }
                            is DomainResult.Err -> onMessage(r.error.message, true)
                        }
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { creatingAtom = false; editingAtom = null }) { Text("取消", color = palette.secondary) }
            },
        )
    }

    deleteTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "删除该条记忆？",
            message = target.text.take(80),
            onConfirm = {
                deleteTarget = null
                scope.launch {
                    when (val r = container.memoryFacade.deleteRecallAtom(target.id, target.version)) {
                        is DomainResult.Ok -> { onMessage("已删除记忆", false); reload() }
                        is DomainResult.Err -> onMessage(r.error.message, true)
                    }
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }
}
