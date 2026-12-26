package com.stmini.app.feature.editors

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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.engine.tools.EditorOrganizationHelpers
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private data class PresetPromptEntry(
    val identifier: String,
    val name: String,
    val role: String,
    val content: String,
    val position: Int,
    val depth: Int,
    val order: Int,
    val marker: Boolean,
    val systemPrompt: Boolean,
    val original: JsonObject,
)

private data class PresetOrderRow(
    val identifier: String,
    val enabled: Boolean,
    val original: JsonObject,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PresetEditorScreen(
    container: StminiAppContainer,
    presetId: PresetId,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val activePresetId by container.resourceFacade.activePresetId.collectAsState()

    var detail by remember(presetId) { mutableStateOf<PresetDetail?>(null) }
    var name by remember { mutableStateOf("") }
    var temperature by remember { mutableStateOf("") }
    var topP by remember { mutableStateOf("") }
    var topK by remember { mutableStateOf("") }
    var maxTokens by remember { mutableStateOf("") }
    var presencePenalty by remember { mutableStateOf("") }
    var frequencyPenalty by remember { mutableStateOf("") }
    var toolCallingEnabled by remember { mutableStateOf(true) }
    var anthropicPromptCaching by remember { mutableStateOf(false) }
    var anthropicCacheTtl by remember { mutableStateOf("5m") }
    var geminiSafetyLevel by remember { mutableStateOf("OFF") }
    var logprobsEnabled by remember { mutableStateOf(false) }
    var topLogprobs by remember { mutableStateOf("") }
    var logitBias by remember { mutableStateOf("") }

    var allOrderGroups by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var targetGroupIndex by remember { mutableStateOf(0) }
    val prompts = remember { mutableStateListOf<PresetPromptEntry>() }
    val orderRows = remember { mutableStateListOf<PresetOrderRow>() }
    val presetRegexScripts = remember { mutableStateListOf<EditableRegexScript>() }
    var hadPresetRegexScripts by remember { mutableStateOf(false) }
    var editingRegexIndex by remember { mutableStateOf<Int?>(null) }
    val toolbox = rememberEditorToolbox(container, EditorSnapshotScope.PRESET, presetId.value)
    var showSnapshotDialog by remember { mutableStateOf(false) }
    var groupAssignTarget by remember { mutableStateOf<String?>(null) }
    var showUtilities by remember { mutableStateOf(false) }
    var sysPrompt by remember { mutableStateOf("") }
    var jbPrompt by remember { mutableStateOf("") }
    var newChatPrompt by remember { mutableStateOf("") }
    var impersonationPrompt by remember { mutableStateOf("") }
    var wiFormat by remember { mutableStateOf("") }
    var scenarioFormat by remember { mutableStateOf("") }
    var personalityFormat by remember { mutableStateOf("") }

    var editingPromptId by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    fun hydrate(d: PresetDetail) {
        detail = d
        val root = d.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        fun primStr(k: String) = (root[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
        name = primStr("name").ifBlank { d.summary.name }
        temperature = primStr("temperature")
        topP = primStr("top_p")
        topK = primStr("top_k")
        maxTokens = primStr("openai_max_tokens")
        presencePenalty = primStr("presence_penalty")
        frequencyPenalty = primStr("frequency_penalty")
        toolCallingEnabled = (root["tool_calling_enabled"] as? JsonPrimitive)?.booleanOrNull ?: true
        anthropicPromptCaching = (root["anthropic_prompt_caching"] as? JsonPrimitive)?.booleanOrNull ?: false
        anthropicCacheTtl = primStr("anthropic_prompt_caching_ttl").ifBlank { "5m" }
        geminiSafetyLevel = primStr("gemini_safety_level").ifBlank { "OFF" }
        logprobsEnabled = (root["logprobs_enabled"] as? JsonPrimitive)?.booleanOrNull ?: false
        topLogprobs = primStr("top_logprobs")
        logitBias = primStr("logit_bias")
        sysPrompt = primStr("system_prompt")
        jbPrompt = primStr("jailbreak_prompt")
        newChatPrompt = primStr("new_chat_prompt")
        impersonationPrompt = primStr("impersonation_prompt")
        wiFormat = primStr("wi_format")
        scenarioFormat = primStr("scenario_format")
        personalityFormat = primStr("personality_format")

        prompts.clear()
        (root["prompts"] as? JsonArray).orEmpty().forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val id = (o["identifier"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            prompts.add(
                PresetPromptEntry(
                    identifier = id,
                    name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: id,
                    role = (o["role"] as? JsonPrimitive)?.contentOrNull ?: "system",
                    content = (o["content"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    position = (o["injection_position"] as? JsonPrimitive)?.intOrNull ?: 0,
                    depth = (o["injection_depth"] as? JsonPrimitive)?.intOrNull ?: 4,
                    order = (o["injection_order"] as? JsonPrimitive)?.intOrNull ?: 100,
                    marker = (o["marker"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    systemPrompt = (o["system_prompt"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    original = o,
                ),
            )
        }

        // Follow OpenAiPresetParser selection priority: 100001 -> 100000 -> first -> create 100001
        val groups = (root["prompt_order"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.toMutableList()
        if (groups.isEmpty()) {
            groups += buildJsonObject {
                put("character_id", JsonPrimitive(100001))
                put("order", JsonArray(prompts.map { p -> buildJsonObject { put("identifier", p.identifier); put("enabled", true) } }))
            }
        }
        val idx = groups.indexOfFirst { it["character_id"]?.jsonPrimitive?.contentOrNull == "100001" }
            .takeIf { it >= 0 }
            ?: groups.indexOfFirst { it["character_id"]?.jsonPrimitive?.contentOrNull == "100000" }.takeIf { it >= 0 }
            ?: 0
        allOrderGroups = groups
        targetGroupIndex = idx
        orderRows.clear()
        (groups[idx]["order"] as? JsonArray).orEmpty().forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val id = (o["identifier"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            val en = (o["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true
            orderRows.add(PresetOrderRow(id, en, o))
        }

        val embeddedRegex = (root["extensions"] as? JsonObject)?.get("regex_scripts") as? JsonArray
        hadPresetRegexScripts = embeddedRegex != null
        presetRegexScripts.clear()
        embeddedRegex.orEmpty().forEach { el ->
            (el as? JsonObject)?.let { presetRegexScripts.add(EditableRegexScript.fromJsonObject(it)) }
        }
    }

    LaunchedEffect(presetId) {
        when (val r = container.resourceFacade.getPreset(presetId)) {
            is DomainResult.Ok -> hydrate(r.value)
            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
        }
    }

    fun save() {
        val cur = detail ?: return
        scope.launch {
            val nextPrompts = JsonArray(
                prompts.map { p ->
                    val map = LinkedHashMap(p.original)
                    map["identifier"] = JsonPrimitive(p.identifier)
                    map["name"] = JsonPrimitive(p.name)
                    map["role"] = JsonPrimitive(p.role)
                    map["content"] = JsonPrimitive(p.content)
                    map["injection_position"] = JsonPrimitive(p.position)
                    map["injection_depth"] = JsonPrimitive(p.depth)
                    map["injection_order"] = JsonPrimitive(p.order)
                    map["marker"] = JsonPrimitive(p.marker)
                    map["system_prompt"] = JsonPrimitive(p.systemPrompt)
                    JsonObject(map)
                },
            )
            // Preserve all other character_id groups and unknown fields inside the target group
            val nextGroups = allOrderGroups.toMutableList()
            val targetMap = LinkedHashMap(nextGroups.getOrElse(targetGroupIndex) { JsonObject(emptyMap()) })
            targetMap["order"] = JsonArray(
                orderRows.map { row ->
                    val rMap = LinkedHashMap(row.original)
                    rMap["identifier"] = JsonPrimitive(row.identifier)
                    rMap["enabled"] = JsonPrimitive(row.enabled)
                    JsonObject(rMap)
                },
            )
            if (targetGroupIndex in nextGroups.indices) nextGroups[targetGroupIndex] = JsonObject(targetMap)
            else nextGroups.add(JsonObject(targetMap))

            val updates = buildList<Pair<List<String>, JsonElement?>> {
                add(listOf("name") to JsonPrimitive(name.trim().ifBlank { cur.summary.name }))
                temperature.toDoubleOrNull()?.let { add(listOf("temperature") to JsonPrimitive(it)) }
                topP.toDoubleOrNull()?.let { add(listOf("top_p") to JsonPrimitive(it)) }
                topK.toIntOrNull()?.let { add(listOf("top_k") to JsonPrimitive(it)) }
                maxTokens.toIntOrNull()?.let { add(listOf("openai_max_tokens") to JsonPrimitive(it)) }
                presencePenalty.toDoubleOrNull()?.let { add(listOf("presence_penalty") to JsonPrimitive(it)) }
                frequencyPenalty.toDoubleOrNull()?.let { add(listOf("frequency_penalty") to JsonPrimitive(it)) }
                add(listOf("tool_calling_enabled") to JsonPrimitive(toolCallingEnabled))
                add(listOf("anthropic_prompt_caching") to JsonPrimitive(anthropicPromptCaching))
                add(listOf("anthropic_prompt_caching_ttl") to JsonPrimitive(anthropicCacheTtl))
                add(listOf("gemini_safety_level") to JsonPrimitive(geminiSafetyLevel))
                add(listOf("logprobs_enabled") to JsonPrimitive(logprobsEnabled))
                topLogprobs.toIntOrNull()?.let { add(listOf("top_logprobs") to JsonPrimitive(it)) }
                if (logitBias.isNotBlank()) add(listOf("logit_bias") to JsonPrimitive(logitBias.trim()))
                add(listOf("system_prompt") to JsonPrimitive(sysPrompt))
                add(listOf("jailbreak_prompt") to JsonPrimitive(jbPrompt))
                add(listOf("new_chat_prompt") to JsonPrimitive(newChatPrompt))
                add(listOf("impersonation_prompt") to JsonPrimitive(impersonationPrompt))
                add(listOf("wi_format") to JsonPrimitive(wiFormat))
                add(listOf("scenario_format") to JsonPrimitive(scenarioFormat))
                add(listOf("personality_format") to JsonPrimitive(personalityFormat))
                add(listOf("prompts") to nextPrompts)
                add(listOf("prompt_order") to JsonArray(nextGroups))
                if (presetRegexScripts.isNotEmpty() || hadPresetRegexScripts) {
                    val curRoot = cur.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                    val nextExt = LinkedHashMap(curRoot["extensions"] as? JsonObject ?: JsonObject(emptyMap()))
                    nextExt["regex_scripts"] = JsonArray(presetRegexScripts.map { it.toJsonObject() })
                    add(listOf("extensions") to JsonObject(nextExt))
                }
            }
            val patch = JsonPatchHelper.buildPatch(cur.rawDocument, cur.summary.revision, updates)
            if (patch == null) { statusText = "无改动"; statusError = false; return@launch }
            when (val r = container.resourceFacade.patchPreset(presetId, patch)) {
                is DomainResult.Ok -> { hydrate(r.value); statusText = "预设已无损保存"; statusError = false }
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            }
        }
    }

    val isActive = activePresetId == presetId

    Column(
        Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
    ) {
        EditorialHeader(
            title = name.ifBlank { "编辑预设" },
            kicker = "对话预设",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = {
                SunkenChip(
                    text = "快照",
                    selected = showSnapshotDialog,
                    onClick = { showSnapshotDialog = true },
                )
                SunkenChip(
                    text = if (isActive) "已激活" else "设为激活",
                    selected = isActive,
                    onClick = {
                        scope.launch {
                            container.resourceFacade.setActivePreset(if (isActive) null else presetId)
                        }
                    },
                )
            },
        )
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            EditorialTextField(name, { name = it }, label = "预设名称")

            EditorialCard(contentPadding = PaddingValues(14.dp)) {
                Text("采样参数", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(temperature, { temperature = it }, label = "温度", placeholder = "留空默认", modifier = Modifier.weight(1f))
                    EditorialTextField(topP, { topP = it }, label = "Top-P", placeholder = "留空默认", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(topK, { topK = it }, label = "Top-K", placeholder = "留空默认", modifier = Modifier.weight(1f))
                    EditorialTextField(maxTokens, { maxTokens = it }, label = "回复上限", placeholder = "留空默认", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(presencePenalty, { presencePenalty = it }, label = "话题新颖度", placeholder = "留空默认", modifier = Modifier.weight(1f))
                    EditorialTextField(frequencyPenalty, { frequencyPenalty = it }, label = "重复抑制", placeholder = "留空默认", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                HairlineDivider()
                Spacer(Modifier.height(4.dp))
                EditorialSwitchRow("启用工具调用（Tool Calling）", toolCallingEnabled, { toolCallingEnabled = it })
                EditorialSwitchRow("Anthropic Prompt Caching", anthropicPromptCaching, { anthropicPromptCaching = it })
                if (anthropicPromptCaching) {
                    SunkenSegmentedBar(
                        items = listOf("5m", "1h"),
                        selectedIndex = if (anthropicCacheTtl == "1h") 1 else 0,
                        onSelect = { anthropicCacheTtl = listOf("5m", "1h")[it] },
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Text("Gemini Safety 档位", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("OFF", "BLOCK_NONE", "BLOCK_ONLY_HIGH", "BLOCK_MEDIUM_AND_ABOVE", "BLOCK_LOW_AND_ABOVE").forEach { level ->
                        SunkenChip(level, selected = geminiSafetyLevel == level, onClick = { geminiSafetyLevel = level })
                    }
                }
                EditorialSwitchRow("返回 Logprobs 概率", logprobsEnabled, { logprobsEnabled = it })
                if (logprobsEnabled) {
                    EditorialTextField(topLogprobs, { topLogprobs = it }, label = "Top Logprobs（如 2）", placeholder = "留空默认")
                }
                EditorialTextField(
                    logitBias,
                    { logitBias = it },
                    label = "Logit Bias（token:权重，逗号分隔，-100~100）",
                    placeholder = "例如：878:5, 1234:-10",
                )
            }

            SettingsGroupCard(
                title = "提示词编排（默认角色组）",
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${orderRows.size} 项排序 / ${prompts.size} 个正文块", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    SecondaryOutlineButton("新增提示词块", onClick = {
                        val newId = "custom_${System.currentTimeMillis()}"
                        prompts.add(
                            PresetPromptEntry(
                                identifier = newId, name = "新提示块", role = "system", content = "",
                                position = 0, depth = 4, order = 100, marker = false, systemPrompt = false,
                                original = JsonObject(emptyMap()),
                            ),
                        )
                        orderRows.add(PresetOrderRow(newId, true, JsonObject(emptyMap())))
                        editingPromptId = newId
                    })
                }
                HairlineDivider()
                val groupedBuckets = EditorOrganizationHelpers.groupItems(
                    orderRows.toList(),
                    idSelector = { it.identifier },
                    nameSelector = { prompts.firstOrNull { p -> p.identifier == it.identifier }?.name ?: it.identifier },
                    groupState = toolbox.groupState,
                )
                val collapsedGroupNames = groupedBuckets.filter { it.collapsed }.map { it.group }.toSet()
                orderRows.forEachIndexed { idx, row ->
                    val rowGroup = EditorOrganizationHelpers.inferGroupName(
                        prompts.firstOrNull { p -> p.identifier == row.identifier }?.name ?: row.identifier,
                        toolbox.groupState.groupOf(row.identifier),
                    )
                    val firstIndexOfGroup = orderRows.indexOfFirst { r ->
                        EditorOrganizationHelpers.inferGroupName(
                            prompts.firstOrNull { p -> p.identifier == r.identifier }?.name ?: r.identifier,
                            toolbox.groupState.groupOf(r.identifier),
                        ) == rowGroup
                    }
                    if (rowGroup in collapsedGroupNames && idx != firstIndexOfGroup) return@forEachIndexed
                    EditorGroupHeaderRow(
                        group = rowGroup,
                        itemCount = groupedBuckets.firstOrNull { it.group == rowGroup }?.itemIds?.size ?: 0,
                        collapsed = rowGroup in collapsedGroupNames,
                        onToggle = { scope.launch { toolbox.toggleGroup(rowGroup) } },
                    )
                    val prompt = prompts.firstOrNull { it.identifier == row.identifier }
                    Column {
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (prompt != null) editingPromptId = prompt.identifier
                            }.padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(prompt?.name ?: row.identifier, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                                Text(
                                    "${prompt?.role ?: "-"} · pos=${prompt?.position ?: 0} · ${if (prompt?.marker == true) "marker" else row.identifier}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.tertiary,
                                )
                            }
                            EditorReorderControls(
                                index = idx,
                                total = orderRows.size,
                                onMove = { from, to ->
                                    val moved = applyEditorMove(orderRows.toList(), from, to)
                                    orderRows.clear(); orderRows.addAll(moved)
                                },
                            )
                            Text("分组", modifier = Modifier.clickable { groupAssignTarget = row.identifier }.padding(6.dp), style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                            Switch(checked = row.enabled, onCheckedChange = { orderRows[idx] = row.copy(enabled = it) })
                        }
                        if (idx < orderRows.lastIndex) HairlineDivider(insetStart = 16.dp)
                    }
                }
            }

            SettingsGroupCard(title = "预设内嵌正则（作用域：PRESET）") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${presetRegexScripts.size} 条 · 仅当前预设生效 · 保存后随预设 JSON 持久化",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.secondary,
                    )
                    SecondaryOutlineButton("新增预设正则", onClick = {
                        presetRegexScripts.add(EditableRegexScript.fromJsonObject(JsonObject(emptyMap()), "预设正则"))
                        editingRegexIndex = presetRegexScripts.lastIndex
                    })
                }
                HairlineDivider()
                if (presetRegexScripts.isEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text("暂无预设级正则。预设内嵌正则位于 extensions.regex_scripts，执行顺序为 全局 → 预设 → 角色。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                }
                presetRegexScripts.forEachIndexed { idx, script ->
                    Column {
                        Row(
                            Modifier.fillMaxWidth().clickable { editingRegexIndex = idx }.padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(script.scriptName.ifBlank { "未命名正则" }, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                                Text(
                                    "作用域：预设 PRESET · ${if (script.disabled) "已禁用" else "启用中"} · ${script.findRegex}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.tertiary,
                                    maxLines = 1,
                                )
                            }
                            SunkenChip("PRESET", selected = true, onClick = { editingRegexIndex = idx })
                            Text("删除", modifier = Modifier.clickable { presetRegexScripts.removeAt(idx) }.padding(6.dp), color = palette.danger)
                        }
                        if (idx < presetRegexScripts.lastIndex) HairlineDivider(insetStart = 16.dp)
                    }
                }
            }

            EditorialCard(contentPadding = PaddingValues(14.dp)) {
                Row(
                    Modifier.fillMaxWidth().clickable { showUtilities = !showUtilities },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("辅助模板", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    Text(if (showUtilities) "收起" else "展开", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                }
                if (showUtilities) {
                    Spacer(Modifier.height(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(sysPrompt, { sysPrompt = it }, label = "系统提示模板", singleLine = false, minLines = 2, maxLines = 6)
                        EditorialTextField(jbPrompt, { jbPrompt = it }, label = "后置增强模板", singleLine = false, minLines = 2, maxLines = 6)
                        EditorialTextField(newChatPrompt, { newChatPrompt = it }, label = "新对话提示模板", singleLine = false, minLines = 2, maxLines = 6)
                        EditorialTextField(impersonationPrompt, { impersonationPrompt = it }, label = "代写回复模板", singleLine = false, minLines = 2, maxLines = 6)
                        EditorialTextField(wiFormat, { wiFormat = it }, label = "世界书插入格式", singleLine = false, minLines = 1, maxLines = 4)
                        EditorialTextField(scenarioFormat, { scenarioFormat = it }, label = "场景格式", singleLine = false, minLines = 1, maxLines = 4)
                        EditorialTextField(personalityFormat, { personalityFormat = it }, label = "性格格式", singleLine = false, minLines = 1, maxLines = 4)
                    }
                }
            }

            PrimaryCtaButton("保存预设", onClick = ::save, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(24.dp))
        }
    }

    editingPromptId?.let { id ->
        val idx = prompts.indexOfFirst { it.identifier == id }
        if (idx >= 0) {
            var draft by remember(id) { mutableStateOf(prompts[idx]) }
            AlertDialog(
                onDismissRequest = { editingPromptId = null },
                containerColor = palette.surface,
                shape = StminiShapes.Large,
                title = { Text("编辑提示词块", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
                text = {
                    Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(draft.name, { draft = draft.copy(name = it) }, label = "名称")
                        SunkenSegmentedBar(
                            items = listOf("system", "user", "assistant"),
                            selectedIndex = listOf("system", "user", "assistant").indexOf(draft.role).coerceAtLeast(0),
                            onSelect = { draft = draft.copy(role = listOf("system", "user", "assistant")[it]) },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorialTextField(draft.position.toString(), { v -> v.toIntOrNull()?.let { draft = draft.copy(position = it) } }, label = "位置", modifier = Modifier.weight(1f))
                            EditorialTextField(draft.depth.toString(), { v -> v.toIntOrNull()?.let { draft = draft.copy(depth = it) } }, label = "深度", modifier = Modifier.weight(1f))
                            EditorialTextField(draft.order.toString(), { v -> v.toIntOrNull()?.let { draft = draft.copy(order = it) } }, label = "顺序", modifier = Modifier.weight(1f))
                        }
                        EditorialTextField(draft.content, { draft = draft.copy(content = it) }, label = "正文", singleLine = false, minLines = 5, maxLines = 12)
                        SecondaryOutlineButton("删除此块", onClick = {
                            prompts.removeAt(idx)
                            orderRows.removeAll { it.identifier == id }
                            editingPromptId = null
                        }, destructive = true)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { prompts[idx] = draft; editingPromptId = null }) {
                        Text("确定", color = palette.ink, fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { editingPromptId = null }) { Text("取消", color = palette.secondary) }
                },
            )
        }
    }

    editingRegexIndex?.let { idx ->
        if (idx in presetRegexScripts.indices) {
            var draft by remember(idx) { mutableStateOf(presetRegexScripts[idx]) }
            AlertDialog(
                onDismissRequest = { editingRegexIndex = null },
                containerColor = palette.surface,
                shape = StminiShapes.Large,
                title = { Text("编辑预设正则（作用域：PRESET）", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
                text = {
                    Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SunkenChip("作用域：预设 PRESET · 全局 → 预设 → 角色", selected = true, onClick = {})
                        RegexScriptFormFields(draft, { draft = it })
                    }
                },
                confirmButton = {
                    TextButton(onClick = { presetRegexScripts[idx] = draft; editingRegexIndex = null }) {
                        Text("确定", color = palette.ink, fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { editingRegexIndex = null }) { Text("取消", color = palette.secondary) }
                },
            )
        }
    }

    if (showSnapshotDialog) {
        // 当前提示词编排状态序列化为快照载荷。
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("prompts", kotlinx.serialization.json.JsonArray(prompts.map { p -> p.original }))
            put("order", kotlinx.serialization.json.JsonArray(orderRows.map { row -> row.original }))
        }.toString()
        EditorSnapshotDialog(
            controller = toolbox,
            currentPayloadJson = payload,
            currentItemCount = prompts.size,
            onRollback = { payloadJson ->
                statusText = "快照载荷已复制到输出；回滚需结合保存流程手动应用"
                statusError = false
                // 快照载荷恢复：将快照内容写回编辑器草稿（提示词与顺序）。
                runCatching {
                    val root = kotlinx.serialization.json.Json.parseToJsonElement(payloadJson).jsonObject
                    val snapPrompts = (root["prompts"] as? JsonArray).orEmpty()
                    prompts.clear()
                    snapPrompts.forEach { el ->
                        val o = el as? JsonObject ?: return@forEach
                        val id = (o["identifier"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                        prompts.add(
                            PresetPromptEntry(
                                identifier = id,
                                name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: id,
                                role = (o["role"] as? JsonPrimitive)?.contentOrNull ?: "system",
                                content = (o["content"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                position = (o["injection_position"] as? JsonPrimitive)?.intOrNull ?: 0,
                                depth = (o["injection_depth"] as? JsonPrimitive)?.intOrNull ?: 4,
                                order = (o["injection_order"] as? JsonPrimitive)?.intOrNull ?: 100,
                                marker = (o["marker"] as? JsonPrimitive)?.booleanOrNull ?: false,
                                systemPrompt = (o["system_prompt"] as? JsonPrimitive)?.booleanOrNull ?: false,
                                original = o,
                            ),
                        )
                    }
                    val snapOrder = (root["order"] as? JsonArray).orEmpty()
                    orderRows.clear()
                    snapOrder.forEach { el ->
                        val o = el as? JsonObject ?: return@forEach
                        val id = (o["identifier"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                        val en = (o["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true
                        orderRows.add(PresetOrderRow(id, en, o))
                    }
                    statusText = "已回滚到快照（回滚前已自动备份），点击保存生效"
                }.onFailure {
                    statusText = "回滚失败：" + (it.message ?: "快照载荷无法解析")
                    statusError = true
                }
            },
            onDismiss = { showSnapshotDialog = false },
        )
    }

    groupAssignTarget?.let { identifier ->
        val currentGroup = toolbox.groupState.groupOf(identifier)
            ?: EditorOrganizationHelpers.inferGroupName(
                prompts.firstOrNull { it.identifier == identifier }?.name ?: identifier,
                null,
            )
        EditorGroupAssignDialog(
            itemName = prompts.firstOrNull { it.identifier == identifier }?.name ?: identifier,
            currentGroup = currentGroup,
            existingGroups = EditorOrganizationHelpers.groupItems(
                orderRows.toList(),
                idSelector = { it.identifier },
                nameSelector = { prompts.firstOrNull { p -> p.identifier == it.identifier }?.name ?: it.identifier },
                groupState = toolbox.groupState,
            ).map { it.group },
            onAssign = { group ->
                scope.launch {
                    toolbox.assignItemGroup(identifier, group)
                    groupAssignTarget = null
                }
            },
            onDismiss = { groupAssignTarget = null },
        )
    }
}
