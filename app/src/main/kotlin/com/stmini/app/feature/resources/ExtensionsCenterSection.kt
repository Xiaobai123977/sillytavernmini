package com.stmini.app.feature.resources

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import com.stmini.core.runtime.tavernhelper.ScriptButtonConfig
import com.stmini.core.runtime.tavernhelper.ScriptButtonItem
import com.stmini.core.runtime.tavernhelper.ScriptDimension
import com.stmini.core.runtime.tavernhelper.ScriptEntry
import com.stmini.core.runtime.tavernhelper.ScriptScope
import com.stmini.core.runtime.tavernhelper.ScriptTreeRepository
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private val extPrettyJson = Json { prettyPrint = true }

@Composable
internal fun ExtensionsCenterSection(
    container: StminiAppContainer,
    onOpenTavernHelperSettings: (() -> Unit)? = null,
    onOpenXiaobaiXSettings: (() -> Unit)? = null,
    onMessage: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val activeSession by container.chatFacade.activeSession.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val activePresetId by container.resourceFacade.activePresetId.collectAsState()
    val presets by container.resourceFacade.presets.collectAsState()
    val worldbooks by container.resourceFacade.worldbooks.collectAsState()

    var subTab by remember { mutableStateOf(0) } // 0 = 脚本管理, 1 = 变量管理

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (onOpenTavernHelperSettings != null || onOpenXiaobaiXSettings != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onOpenTavernHelperSettings != null) {
                    SecondaryOutlineButton("酒馆助手设置", onClick = onOpenTavernHelperSettings)
                }
                if (onOpenXiaobaiXSettings != null) {
                    SecondaryOutlineButton("小白X 设置", onClick = onOpenXiaobaiXSettings)
                }
            }
        }

        SunkenSegmentedBar(
            items = listOf("脚本管理", "变量管理"),
            selectedIndex = subTab,
            onSelect = { subTab = it },
        )

        when (subTab) {
            0 -> {
                val dimensions = listOf(ScriptDimension.GLOBAL, ScriptDimension.CHARACTER, ScriptDimension.PRESET, ScriptDimension.WORLDBOOK)
                var dimIdx by remember { mutableStateOf(0) }
                val dimension = dimensions[dimIdx.coerceIn(0, dimensions.lastIndex)]
                var charIdx by remember { mutableStateOf(0) }
                var presetIdx by remember { mutableStateOf(0) }
                var wbIdx by remember { mutableStateOf(0) }
                var manualOwnerId by remember { mutableStateOf("") }
                val ownerId: String = when (dimension) {
                    ScriptDimension.GLOBAL -> ""
                    ScriptDimension.CHARACTER -> characters.getOrNull(charIdx)?.id?.value ?: manualOwnerId.trim()
                    ScriptDimension.PRESET -> presets.getOrNull(presetIdx)?.id?.value ?: manualOwnerId.trim()
                    ScriptDimension.WORLDBOOK -> worldbooks.getOrNull(wbIdx)?.id?.value ?: manualOwnerId.trim()
                }
                val currentScope = remember(dimension, ownerId) { ScriptScope(dimension, ownerId) }
                var scopeRevision by remember { mutableStateOf(0L) }
                var treeEntries by remember { mutableStateOf<List<ScriptEntry>>(emptyList()) }
                var legacyReadOnly by remember { mutableStateOf("（空）") }
                var ioText by remember { mutableStateOf("") }
                var selectedPath by remember { mutableStateOf<List<Int>?>(null) }
                var editId by remember { mutableStateOf("") }
                var editName by remember { mutableStateOf("") }
                var editContent by remember { mutableStateOf("") }
                var editInfo by remember { mutableStateOf("") }
                var editEnabled by remember { mutableStateOf(true) }
                var editButtonEnabled by remember { mutableStateOf(true) }
                var editButtonsText by remember { mutableStateOf("") }
                var statusNote by remember { mutableStateOf("") }

                fun selectEntry(path: List<Int>, entry: ScriptEntry) {
                    selectedPath = path
                    editId = entry.id
                    editName = entry.name
                    editContent = entry.content
                    editInfo = entry.info
                    editEnabled = entry.enabled
                    editButtonEnabled = entry.button.enabled
                    editButtonsText = entry.button.buttons.joinToString("\n") { "${it.name}|${it.visible}" }
                }

                val canLoad = dimension == ScriptDimension.GLOBAL || ownerId.isNotBlank()
                suspend fun refreshScope() {
                    if (!canLoad) {
                        treeEntries = emptyList()
                        scopeRevision = 0L
                        statusNote = "请选择或填写${dimension.labelZh}编号"
                        return
                    }
                    when (val snap = container.scriptTreeRepository.readScopeSnapshot(currentScope)) {
                        is DomainResult.Err -> onMessage(snap.error.message, true)
                        is DomainResult.Ok -> {
                            scopeRevision = snap.value.revision
                            treeEntries = snap.value.entries
                            statusNote = "版本 ${snap.value.revision} · ${snap.value.scriptCount} 个脚本"
                            selectedPath = null
                        }
                    }
                    if (dimension == ScriptDimension.GLOBAL) {
                        when (val leg = container.scriptTreeRepository.readLegacy()) {
                            is DomainResult.Ok -> legacyReadOnly = if (leg.value.isEmpty()) "（无旧版脚本）" else leg.value.joinToString("\n---\n") {
                                "${it.name ?: "旧脚本"}: ${it.script.take(200)}"
                            }
                            is DomainResult.Err -> legacyReadOnly = leg.error.message
                        }
                    }
                }
                suspend fun persistEntries(entries: List<ScriptEntry>, successMessage: String): Boolean {
                    val trees = entries.map { RawJsonDocument.of(it.toJsonObject()) }
                    return when (val w = container.scriptTreeRepository.replaceTrees(currentScope, trees, scopeRevision)) {
                        is DomainResult.Err -> { onMessage(w.error.message, true); false }
                        is DomainResult.Ok -> when (val c = w.value) {
                            is VariableCommitResult.Committed -> {
                                scopeRevision = c.snapshot.revision
                                treeEntries = entries
                                statusNote = "版本 $scopeRevision · ${entries.sumOf { it.flattenLeaves().size }} 个脚本"
                                onMessage(successMessage, false)
                                true
                            }
                            is VariableCommitResult.Conflict -> { onMessage("存在并发修改，请刷新后重试", true); false }
                            is VariableCommitResult.ExpiredEpoch -> { onMessage("运行周期已过期", true); false }
                        }
                    }
                }
                LaunchedEffect(dimension, ownerId) { refreshScope() }
                val flatRows = remember(treeEntries) { flattenScriptEntries(treeEntries) }

                SunkenSegmentedBar(
                    items = dimensions.map { it.labelZh },
                    selectedIndex = dimIdx,
                    onSelect = { dimIdx = it; selectedPath = null },
                )

                EditorialCard(contentPadding = PaddingValues(14.dp)) {
                    when (dimension) {
                        ScriptDimension.GLOBAL -> Text("全局脚本树", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                        ScriptDimension.CHARACTER -> if (characters.isNotEmpty()) {
                            SunkenSegmentedBar(
                                items = characters.map { it.name },
                                selectedIndex = charIdx.coerceIn(0, characters.lastIndex),
                                onSelect = { charIdx = it; selectedPath = null },
                            )
                        } else EditorialTextField(manualOwnerId, { manualOwnerId = it }, label = "角色编号")
                        ScriptDimension.PRESET -> if (presets.isNotEmpty()) {
                            SunkenSegmentedBar(
                                items = presets.map { it.name },
                                selectedIndex = presetIdx.coerceIn(0, presets.lastIndex),
                                onSelect = { presetIdx = it; selectedPath = null },
                            )
                        } else EditorialTextField(manualOwnerId, { manualOwnerId = it }, label = "预设编号")
                        ScriptDimension.WORLDBOOK -> if (worldbooks.isNotEmpty()) {
                            SunkenSegmentedBar(
                                items = worldbooks.map { it.name },
                                selectedIndex = wbIdx.coerceIn(0, worldbooks.lastIndex),
                                onSelect = { wbIdx = it; selectedPath = null },
                            )
                        } else EditorialTextField(manualOwnerId, { manualOwnerId = it }, label = "世界书编号")
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(statusNote, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton("刷新", onClick = { scope.launch { refreshScope() } })
                        PrimaryCtaButton("新增脚本", onClick = {
                            val entry = ScriptEntry(id = "script-${java.util.UUID.randomUUID()}", name = "新脚本", content = "", enabled = true)
                            scope.launch {
                                val next = treeEntries + entry
                                if (persistEntries(next, "已新增脚本")) {
                                    val idx = next.lastIndex
                                    selectEntry(listOf(idx), entry)
                                }
                            }
                        })
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton("导出JSON", onClick = {
                            val exported = ScriptTreeRepository.encodeScriptJson(treeEntries)
                            ioText = runCatching { extPrettyJson.encodeToString(JsonElement.serializer(), exported.root) }.getOrDefault(exported.root.toString())
                            statusNote = "已导出 JSON（${treeEntries.sumOf { it.flattenLeaves().size }} 个脚本）"
                        })
                        SecondaryOutlineButton("导入JSON", onClick = {
                            val parsed = runCatching { Json.parseToJsonElement(ioText) }.getOrNull()
                            if (parsed == null) { onMessage("JSON 格式无效", true); return@SecondaryOutlineButton }
                            val rawElements = ScriptTreeRepository.extractRawScriptElements(parsed)
                            if (rawElements == null) { onMessage("需要脚本数组或含 scripts 数组的对象", true); return@SecondaryOutlineButton }
                            val entries = ScriptTreeRepository.decodeScriptJson(parsed)
                            scope.launch {
                                if (persistEntries(entries, "已导入 ${entries.sumOf { it.flattenLeaves().size }} 个脚本")) selectedPath = null
                            }
                        })
                    }
                }

                EditorialCard(contentPadding = PaddingValues(14.dp)) {
                    Text("${dimension.labelZh}脚本列表（版本 $scopeRevision）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    Spacer(Modifier.height(6.dp))
                    if (flatRows.isEmpty()) {
                        Text("（暂无脚本，点击新增或导入 JSON）", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                    }
                    flatRows.forEach { row ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f).clickable { selectEntry(row.path, row.entry) }) {
                                Text(
                                    "${row.entry.name.ifBlank { "（未命名）" }} · ${if (row.entry.enabled) "已启用" else "已停用"}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.ink,
                                )
                                Text(
                                    "${row.entry.id.ifBlank { "无编号" }} · 快捷按钮 ${if (row.entry.button.enabled) row.entry.button.buttons.count { it.visible } else 0}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.secondary,
                                )
                            }
                            SecondaryOutlineButton(if (row.entry.enabled) "禁用" else "启用", onClick = {
                                scope.launch {
                                    val updated = updateEntryAt(treeEntries, row.path) { it.copy(enabled = !it.enabled) }
                                    persistEntries(updated, if (row.entry.enabled) "脚本已禁用" else "脚本已启用")
                                }
                            })
                        }
                    }
                }

                if (selectedPath != null) {
                    EditorialCard(contentPadding = PaddingValues(14.dp), backgroundColor = palette.surfaceSunk) {
                        Text("编辑脚本与快捷按钮", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(editId, { editId = it }, label = "脚本编号")
                        EditorialTextField(editName, { editName = it }, label = "脚本名称")
                        EditorialTextField(editContent, { editContent = it }, label = "脚本内容", singleLine = false, minLines = 6, maxLines = 16)
                        EditorialTextField(editInfo, { editInfo = it }, label = "备注信息")
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                "启用：${if (editEnabled) "是" else "否"}",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.clay,
                                modifier = Modifier.clickable { editEnabled = !editEnabled },
                            )
                            Text(
                                "快捷按钮栏：${if (editButtonEnabled) "开" else "关"}",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.clay,
                                modifier = Modifier.clickable { editButtonEnabled = !editButtonEnabled },
                            )
                        }
                        EditorialTextField(editButtonsText, { editButtonsText = it }, label = "快捷按钮（每行 名称|true/false）", singleLine = false, minLines = 2, maxLines = 6)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PrimaryCtaButton("应用编辑", onClick = {
                                val path = selectedPath ?: return@PrimaryCtaButton
                                val buttons = parseScriptButtonsText(editButtonsText)
                                val updated = updateEntryAt(treeEntries, path) { current ->
                                    current.copy(
                                        id = editId.trim(),
                                        name = editName,
                                        content = editContent,
                                        info = editInfo,
                                        enabled = editEnabled,
                                        button = ScriptButtonConfig(editButtonEnabled, buttons),
                                    )
                                }
                                scope.launch {
                                    if (persistEntries(updated, "脚本编辑已保存")) {
                                        val target = if (path.size == 1) updated.getOrNull(path.first())
                                            else flattenScriptEntries(updated).firstOrNull { it.path == path }?.entry
                                        if (target != null) selectEntry(path, target)
                                    }
                                }
                            })
                            SecondaryOutlineButton("删除脚本", onClick = {
                                val path = selectedPath ?: return@SecondaryOutlineButton
                                scope.launch {
                                    val updated = removeEntryAt(treeEntries, path)
                                    if (persistEntries(updated, "脚本已删除")) selectedPath = null
                                }
                            })
                            SecondaryOutlineButton("取消", onClick = { selectedPath = null })
                        }
                    }
                }

                EditorialCard(contentPadding = PaddingValues(14.dp)) {
                    Text("JSON 导入 / 导出", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(ioText, { ioText = it }, label = "脚本 JSON 数组", singleLine = false, minLines = 5, maxLines = 12)
                }

                if (dimension != ScriptDimension.GLOBAL && ownerId.isNotBlank()) {
                    EditorialCard(contentPadding = PaddingValues(14.dp)) {
                        Text("资源内置脚本", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SecondaryOutlineButton("导入内置脚本", onClick = {
                                scope.launch {
                                    val result: DomainResult<VariableCommitResult> = when (dimension) {
                                        ScriptDimension.CHARACTER -> {
                                            val detail = (container.characterFacade.getCharacter(CharacterId(ownerId)) as? DomainResult.Ok)?.value
                                            if (detail == null) DomainResult.Err(DomainError.NotFound("character", ownerId, "角色不存在"))
                                            else container.scriptTreeRepository.importCharacterCardScripts(ownerId, detail.rawDocument, scopeRevision)
                                        }
                                        ScriptDimension.PRESET -> {
                                            val detail = (container.resourceFacade.getPreset(PresetId(ownerId)) as? DomainResult.Ok)?.value
                                            if (detail == null) DomainResult.Err(DomainError.NotFound("preset", ownerId, "预设不存在"))
                                            else container.scriptTreeRepository.importEmbeddedScripts(currentScope, detail.rawDocument, scopeRevision)
                                        }
                                        ScriptDimension.WORLDBOOK -> {
                                            val detail = (container.resourceFacade.getWorldbook(WorldbookId(ownerId)) as? DomainResult.Ok)?.value
                                            if (detail == null) DomainResult.Err(DomainError.NotFound("worldbook", ownerId, "世界书不存在"))
                                            else container.scriptTreeRepository.importEmbeddedScripts(currentScope, detail.rawDocument, scopeRevision)
                                        }
                                        ScriptDimension.GLOBAL -> DomainResult.Err(DomainError.Validation("invalid_scope", "全局维度没有内置脚本"))
                                    }
                                    when (result) {
                                        is DomainResult.Err -> onMessage(result.error.message, true)
                                        is DomainResult.Ok -> when (val c = result.value) {
                                            is VariableCommitResult.Committed -> { scopeRevision = c.snapshot.revision; refreshScope(); onMessage("已导入内置脚本", false) }
                                            is VariableCommitResult.Conflict -> onMessage("存在并发修改，请刷新后重试", true)
                                            is VariableCommitResult.ExpiredEpoch -> onMessage("运行周期已过期", true)
                                        }
                                    }
                                }
                            })
                            if (dimension == ScriptDimension.CHARACTER) {
                                SecondaryOutlineButton("写回角色卡", onClick = {
                                    scope.launch {
                                        val detail = (container.characterFacade.getCharacter(CharacterId(ownerId)) as? DomainResult.Ok)?.value ?: return@launch
                                        val nextDoc = container.scriptTreeRepository.writeCard(
                                            detail.rawDocument,
                                            modernTrees = treeEntries.map { RawJsonDocument.of(it.toJsonObject()) },
                                        )
                                        val extPath = if ((detail.rawDocument.root as? JsonObject)?.containsKey("data") == true) {
                                            listOf("data", "extensions", "tavern_helper")
                                        } else listOf("extensions", "tavern_helper")
                                        val nextTh = JsonPatchHelper.getAt(nextDoc, extPath)
                                        val patch = JsonPatchHelper.buildPatch(detail.rawDocument, detail.summary.revision, listOf(extPath to nextTh))
                                        if (patch != null) {
                                            when (val r = container.characterFacade.patchCharacter(CharacterId(ownerId), patch)) {
                                                is DomainResult.Ok -> onMessage("已写回角色卡脚本", false)
                                                is DomainResult.Err -> onMessage(r.error.message, true)
                                            }
                                        } else onMessage("没有改动", false)
                                    }
                                })
                            }
                        }
                    }
                }

                if (dimension == ScriptDimension.GLOBAL) {
                    EditorialCard(contentPadding = PaddingValues(14.dp), backgroundColor = palette.surfaceSunk) {
                        Text("旧版兼容脚本（只读）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                        Spacer(Modifier.height(4.dp))
                        Text(legacyReadOnly, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
                    }
                }
            }

            1 -> {
                val allKinds = listOf(
                    VariableScopeKind.GLOBAL, VariableScopeKind.CHARACTER, VariableScopeKind.CHAT,
                    VariableScopeKind.MESSAGE, VariableScopeKind.PRESET, VariableScopeKind.EXTENSION,
                )
                var selectedKindIdx by remember { mutableStateOf(0) }
                var targetIdText by remember { mutableStateOf("") }
                var msgIdText by remember { mutableStateOf("") }
                var swipeIdText by remember { mutableStateOf("0") }
                var jsonText by remember { mutableStateOf("{}") }
                var loadedEpoch by remember { mutableStateOf(0L) }
                var loadedRevision by remember { mutableStateOf(0L) }
                var statusNote by remember { mutableStateOf("") }

                val kind = allKinds[selectedKindIdx]
                fun buildKey(): ScopeKey? = when (kind) {
                    VariableScopeKind.GLOBAL -> ScopeKey.of(VariableScopeKind.GLOBAL, scopeId = "global")
                    VariableScopeKind.CHARACTER -> (targetIdText.ifBlank { activeSession?.summary?.characterId?.value.orEmpty() })
                        .takeIf(String::isNotBlank)?.let { ScopeKey.of(VariableScopeKind.CHARACTER, characterId = CharacterId(it)) }
                    VariableScopeKind.CHAT -> (targetIdText.ifBlank { activeSession?.summary?.id?.value.orEmpty() })
                        .takeIf(String::isNotBlank)?.let { ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId(it)) }
                    VariableScopeKind.MESSAGE -> {
                        val cId = targetIdText.ifBlank { activeSession?.summary?.id?.value.orEmpty() }
                        val mId = msgIdText.ifBlank { activeSession?.messages?.lastOrNull()?.id?.value.orEmpty() }
                        if (cId.isNotBlank() && mId.isNotBlank()) ScopeKey.of(
                            VariableScopeKind.MESSAGE, chatId = ChatId(cId), messageId = MessageId(mId), swipeId = swipeIdText.ifBlank { "0" },
                        ) else null
                    }
                    VariableScopeKind.PRESET -> (targetIdText.ifBlank { activePresetId?.value.orEmpty() })
                        .takeIf(String::isNotBlank)?.let { ScopeKey.of(VariableScopeKind.PRESET, presetId = PresetId(it)) }
                    VariableScopeKind.EXTENSION -> ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = targetIdText.ifBlank { "default" })
                    else -> null
                }

                SunkenSegmentedBar(
                    items = allKinds.map { it.labelZh() },
                    selectedIndex = selectedKindIdx,
                    onSelect = { selectedKindIdx = it },
                )
                if (kind != VariableScopeKind.GLOBAL) {
                    EditorialTextField(
                        targetIdText, { targetIdText = it },
                        label = when (kind) {
                            VariableScopeKind.CHARACTER -> "角色编号（留空取当前角色）"
                            VariableScopeKind.CHAT, VariableScopeKind.MESSAGE -> "对话编号（留空取当前对话）"
                            VariableScopeKind.PRESET -> "预设编号（留空取当前预设）"
                            else -> "扩展名称（默认 default）"
                        },
                    )
                }
                if (kind == VariableScopeKind.MESSAGE) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(msgIdText, { msgIdText = it }, label = "楼层编号（留空取最新）", modifier = Modifier.weight(2f))
                        EditorialTextField(swipeIdText, { swipeIdText = it }, label = "候选序号", modifier = Modifier.weight(1f))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton("读取", onClick = {
                        scope.launch {
                            val key = buildKey() ?: run { onMessage("缺少目标作用域编号", true); return@launch }
                            val epoch = container.scopedVariableRepository.activeEpochFor(key)
                            when (val r = container.scopedVariableRepository.read(key, epoch)) {
                                is DomainResult.Err -> onMessage(r.error.message, true)
                                is DomainResult.Ok -> {
                                    loadedEpoch = r.value.scopeEpoch
                                    loadedRevision = r.value.revision
                                    jsonText = runCatching { extPrettyJson.encodeToString(JsonElement.serializer(), r.value.data.root) }
                                        .getOrDefault(r.value.data.root.toString())
                                    statusNote = "版本 $loadedRevision"
                                }
                            }
                        }
                    })
                    PrimaryCtaButton("保存变量", onClick = {
                        scope.launch {
                            val key = buildKey() ?: run { onMessage("缺少目标作用域编号", true); return@launch }
                            val parsed = runCatching { RawJsonDocument.fromJsonString(jsonText) }.getOrElse {
                                onMessage("内容格式无效：${it.message}", true); return@launch
                            }
                            val epoch = if (loadedEpoch > 0L) loadedEpoch else container.scopedVariableRepository.activeEpochFor(key)
                            when (val w = container.scopedVariableRepository.write(key, epoch, loadedRevision, parsed)) {
                                is DomainResult.Err -> onMessage(w.error.message, true)
                                is DomainResult.Ok -> when (val commit = w.value) {
                                    is VariableCommitResult.Committed -> {
                                        loadedRevision = commit.snapshot.revision
                                        loadedEpoch = commit.snapshot.scopeEpoch
                                        statusNote = "已保存 · 版本 $loadedRevision"
                                        onMessage("变量已保存", false)
                                    }
                                    is VariableCommitResult.Conflict -> {
                                        loadedRevision = commit.current.revision
                                        statusNote = "存在并发修改 · 最新版本 ${commit.current.revision}"
                                        onMessage("存在并发修改，请重新读取后再保存", true)
                                    }
                                    is VariableCommitResult.ExpiredEpoch -> {
                                        statusNote = "运行周期已过期"
                                        onMessage("运行周期已过期，请重新读取", true)
                                    }
                                }
                            }
                        }
                    })
                }
                if (statusNote.isNotBlank()) Text(statusNote, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                EditorialTextField(jsonText, { jsonText = it }, label = "变量内容", singleLine = false, minLines = 8, maxLines = 18)
            }
        }
    }
}

private data class FlatScriptRow(val path: List<Int>, val entry: ScriptEntry)

private fun flattenScriptEntries(entries: List<ScriptEntry>, prefix: List<Int> = emptyList()): List<FlatScriptRow> =
    entries.flatMapIndexed { index, entry ->
        val path = prefix + index
        if (entry.isFolder) flattenScriptEntries(entry.children, path) else listOf(FlatScriptRow(path, entry))
    }

private fun updateEntryAt(entries: List<ScriptEntry>, path: List<Int>, transform: (ScriptEntry) -> ScriptEntry): List<ScriptEntry> {
    if (path.isEmpty()) return entries
    val index = path.first()
    if (index !in entries.indices) return entries
    val current = entries[index]
    if (path.size == 1) return entries.toMutableList().also { it[index] = transform(current) }
    val nextChildren = updateEntryAt(current.children, path.drop(1), transform)
    return entries.toMutableList().also { it[index] = current.copy(children = nextChildren) }
}

private fun removeEntryAt(entries: List<ScriptEntry>, path: List<Int>): List<ScriptEntry> {
    if (path.isEmpty()) return entries
    val index = path.first()
    if (index !in entries.indices) return entries
    if (path.size == 1) return entries.filterIndexed { i, _ -> i != index }
    val current = entries[index]
    val nextChildren = removeEntryAt(current.children, path.drop(1))
    return entries.toMutableList().also { it[index] = current.copy(children = nextChildren) }
}

private fun parseScriptButtonsText(text: String): List<ScriptButtonItem> = text.lines().mapNotNull { line ->
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return@mapNotNull null
    val parts = trimmed.split('|', limit = 2)
    val name = parts[0].trim()
    if (name.isEmpty()) return@mapNotNull null
    val visible = parts.getOrNull(1)?.trim()?.lowercase()?.let { it != "false" && it != "0" && it != "隐藏" } ?: true
    ScriptButtonItem(name = name, visible = visible)
}
