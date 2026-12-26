package com.stmini.app.feature.resources

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.feature.settings.readXiaobaiUpdaterPrefs
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import com.stmini.core.runtime.xiaobaix.*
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
            items = listOf("脚本管理", "变量管理", "事件编辑", "状态与更新"),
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
            2 -> VareventEditorPanel(container, onMessage)
            3 -> XiaobaiStateUpdatePanel(container, onMessage)
        }
    }
}

private const val XB_VAREVENT_NAMESPACE = "lwb-varevent"

@Composable
private fun VareventEditorPanel(
    container: StminiAppContainer,
    onMessage: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val engine = remember { VareventEngine() }
    val clipboard = LocalClipboardManager.current
    var sourceText by remember { mutableStateOf("<varevent>\n[event.1]\ncondition: var('hp') < 50\ndisplay: 你感到一阵寒意\n</varevent>") }
    var events by remember { mutableStateOf<List<VareventEngine.EventDescriptor>>(emptyList()) }
    var selectedIndex by remember { mutableStateOf(-1) }
    var editId by remember { mutableStateOf("event1") }
    var editCondition by remember { mutableStateOf("") }
    var editDisplay by remember { mutableStateOf("") }
    var editSetvar by remember { mutableStateOf("") }
    var editAddvar by remember { mutableStateOf("") }
    var editState2 by remember { mutableStateOf("") }
    var editState3 by remember { mutableStateOf("") }
    var editSlash by remember { mutableStateOf("") }
    var testValues by remember { mutableStateOf("{}") }
    var testResult by remember { mutableStateOf("") }
    var statusNote by remember { mutableStateOf("") }

    fun clearEditor() {
        selectedIndex = -1
        editId = "event" + (events.size + 1)
        editCondition = ""
        editDisplay = ""
        editSetvar = ""
        editAddvar = ""
        editState2 = ""
        editState3 = ""
        editSlash = ""
    }

    fun selectEvent(index: Int) {
        selectedIndex = index
        val event = events.getOrNull(index) ?: return
        editId = event.id
        editCondition = event.condition.orEmpty()
        editDisplay = event.actions["display"].orEmpty()
        editSetvar = event.actions["setvar"].orEmpty()
        editAddvar = event.actions["addvar"].orEmpty()
        editState2 = event.actions["state2"].orEmpty()
        editState3 = event.actions["state3"].orEmpty()
        editSlash = event.actions["slash"].orEmpty()
    }

    fun buildDescriptor(): VareventEngine.EventDescriptor {
        val actions = linkedMapOf<String, String>()
        if (editDisplay.isNotBlank()) actions["display"] = editDisplay.trim()
        if (editSetvar.isNotBlank()) actions["setvar"] = editSetvar.trim()
        if (editAddvar.isNotBlank()) actions["addvar"] = editAddvar.trim()
        if (editState2.isNotBlank()) actions["state2"] = editState2.trim()
        if (editState3.isNotBlank()) actions["state3"] = editState3.trim()
        if (editSlash.isNotBlank()) actions["slash"] = editSlash.trim()
        val index = if (selectedIndex in events.indices) selectedIndex else events.size
        return VareventEngine.EventDescriptor(
            order = index,
            id = editId.trim().ifBlank { "event" + (index + 1) },
            condition = editCondition.trim().takeIf { it.isNotEmpty() },
            variableTargets = emptyList(),
            actions = actions,
            rawPayload = "",
            blockIndex = 0,
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("事件可视化编辑", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Text("按事件区块解析、编辑并生成可粘贴回世界书的文本；支持 display、setvar、addvar、state2、state3、slash。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
            Spacer(Modifier.height(6.dp))
            EditorialTextField(sourceText, { sourceText = it }, label = "事件区块文本（<varevent>…）", singleLine = false, minLines = 5, maxLines = 12)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryOutlineButton("解析文本", onClick = {
                    val parsed = engine.parse(sourceText).toList()
                    events = parsed
                    selectedIndex = -1
                    statusNote = "解析到 " + parsed.size + " 个事件"
                    onMessage(statusNote, false)
                })
                SecondaryOutlineButton("新增事件", onClick = { clearEditor() })
                SecondaryOutlineButton("生成事件文本", onClick = {
                    if (events.isEmpty()) events = engine.parse(sourceText).toList()
                    sourceText = engine.formatVareventBlock(events)
                    statusNote = "已生成 " + events.size + " 个事件的可编辑文本"
                })
                SecondaryOutlineButton("复制文本", onClick = {
                    clipboard.setText(AnnotatedString(sourceText))
                    onMessage("事件文本已复制", false)
                })
                SecondaryOutlineButton("保存", onClick = {
                    scope.launch {
                        val payload = RawJsonDocument.fromJsonObject(buildJsonObject {
                            put("source", sourceText)
                            put("updatedAtEpochMs", System.currentTimeMillis())
                        })
                        when (val r = container.xiaobaiStateService.writeNamespace("default", XB_VAREVENT_NAMESPACE, 0L, 0L, payload)) {
                            is DomainResult.Err -> onMessage(r.error.message, true)
                            is DomainResult.Ok -> {
                                statusNote = "事件已保存"
                                onMessage("事件已保存", false)
                            }
                        }
                    }
                })
                SecondaryOutlineButton("读取", onClick = {
                    scope.launch {
                        when (val r = container.xiaobaiStateService.readNamespace("default", XB_VAREVENT_NAMESPACE, 0L)) {
                            is DomainResult.Err -> onMessage(r.error.message, true)
                            is DomainResult.Ok -> {
                                val saved = ((r.value.value as? JsonObject)?.get("source") as? JsonPrimitive)?.contentOrNull
                                if (saved.isNullOrBlank()) onMessage("尚未保存事件文本", true)
                                else {
                                    sourceText = saved
                                    events = engine.parse(saved).toList()
                                    statusNote = "已读取保存的事件"
                                }
                            }
                        }
                    }
                })
            }
            if (statusNote.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(statusNote, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
            }
        }

        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("事件列表（" + events.size + "）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Spacer(Modifier.height(6.dp))
            if (events.isEmpty()) {
                Text("点击「解析文本」载入事件，或点击「新增事件」开始编辑。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
            }
            events.forEachIndexed { index, event ->
                Row(
                    Modifier.fillMaxWidth().clickable { selectEvent(index) }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text((if (index == selectedIndex) "● " else "○ ") + event.id, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                        Text("条件：" + (event.condition ?: "（始终触发）"), style = MaterialTheme.typography.labelSmall, color = palette.secondary, maxLines = 2)
                    }
                    Text(event.actions["display"].orEmpty().take(18), style = MaterialTheme.typography.labelSmall, color = palette.tertiary, maxLines = 1)
                }
                HairlineDivider()
            }
        }

        EditorialCard(contentPadding = PaddingValues(14.dp), backgroundColor = palette.surfaceSunk) {
            Text(if (selectedIndex in events.indices) "编辑事件" else "新建事件", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Spacer(Modifier.height(6.dp))
            EditorialTextField(editId, { editId = it }, label = "事件编号")
            Spacer(Modifier.height(6.dp))
            EditorialTextField(editCondition, { editCondition = it }, label = "触发条件（例：var('hp') < 50 && contains(var('背包'), '药水')）", singleLine = false, minLines = 2, maxLines = 4)
            Spacer(Modifier.height(6.dp))
            EditorialTextField(editDisplay, { editDisplay = it }, label = "显示文本 display")
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EditorialTextField(editSetvar, { editSetvar = it }, label = "setvar（路径=值）", modifier = Modifier.weight(1f))
                EditorialTextField(editAddvar, { editAddvar = it }, label = "addvar（路径=数值）", modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EditorialTextField(editState2, { editState2 = it }, label = "state2（状态 2 更新）", modifier = Modifier.weight(1f), singleLine = false, minLines = 2, maxLines = 4)
                EditorialTextField(editState3, { editState3 = it }, label = "state3（状态 3 JSON 补丁）", modifier = Modifier.weight(1f), singleLine = false, minLines = 2, maxLines = 4)
            }
            Spacer(Modifier.height(6.dp))
            EditorialTextField(editSlash, { editSlash = it }, label = "slash（斜杠命令，无需前导 /）")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryCtaButton("应用事件", onClick = {
                    val descriptor = buildDescriptor()
                    val updated = events.toMutableList()
                    if (selectedIndex in updated.indices) {
                        updated[selectedIndex] = descriptor
                    } else {
                        updated += descriptor
                        selectedIndex = updated.lastIndex
                    }
                    events = updated
                    sourceText = engine.formatVareventBlock(updated)
                    statusNote = "事件已更新并同步到文本"
                    onMessage("事件已更新", false)
                })
                SecondaryOutlineButton("删除事件", onClick = {
                    if (selectedIndex in events.indices) {
                        val updated = events.toMutableList().also { it.removeAt(selectedIndex) }
                        events = updated
                        sourceText = engine.formatVareventBlock(updated)
                        clearEditor()
                        statusNote = "事件已删除"
                    }
                }, destructive = true)
                SecondaryOutlineButton("清空编辑", onClick = { clearEditor() })
            }
        }

        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("事件试运行", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Spacer(Modifier.height(6.dp))
            EditorialTextField(testValues, { testValues = it }, label = "变量取值 JSON", placeholder = "{\"hp\": 30, \"背包\": [\"药水\"]}", singleLine = false, minLines = 3, maxLines = 6)
            Spacer(Modifier.height(8.dp))
            SecondaryOutlineButton("试运行事件", onClick = {
                val values = runCatching { Json.parseToJsonElement(testValues.ifBlank { "{}" }) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
                when (val r = engine.dryRun(sourceText) { path -> XiaobaiVarResolver.resolveInRoot(values, path) }) {
                    is DomainResult.Err -> testResult = "错误：" + r.error.message
                    is DomainResult.Ok -> {
                        val d = r.value
                        val lines = mutableListOf<String>()
                        lines += "命中事件：" + d.winners.size + " 个"
                        d.winners.forEach { w -> lines += "[" + w.event.id + "] " + (w.display ?: "（无显示文本）") + " · 动作 " + w.actions.size + " 个" }
                        d.actions.forEach { a -> lines += "动作：" + a.kind + (a.path?.let { " " + it } ?: "") + (a.value.takeIf { it.isNotBlank() }?.let { " = " + it } ?: "") }
                        d.diagnostics.forEach { lines += "提示：" + it }
                        testResult = if (lines.isEmpty()) "没有命中事件" else lines.joinToString("\n")
                    }
                }
            })
            if (testResult.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(testResult, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
            }
        }
    }
}

@Composable
private fun XiaobaiStateUpdatePanel(
    container: StminiAppContainer,
    onMessage: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val activeSession by container.chatFacade.activeSession.collectAsState()
    val runtimeState by container.extensionFacade.runtimeState.collectAsState()
    val updaterPrefs = remember(runtimeState.settings) { readXiaobaiUpdaterPrefs(runtimeState.settings) }
    val engine2 = remember { XiaobaiState2Engine(container.xiaobaiStateService) }
    val engine3 = remember { XiaobaiState3Engine(container.xiaobaiStateService) }
    val updater = remember { XiaobaiVariableUpdater() }
    var checkpointsText by remember { mutableStateOf("尚未读取状态检查点") }
    var latestState2CheckpointId by remember { mutableStateOf<String?>(null) }
    var initialStateText by remember { mutableStateOf("{\"hp\":100,\"mood\":\"平静\"}") }
    var recordsText by remember { mutableStateOf("[{\"messageId\":\"m1\",\"text\":\"<state2>\\nadd hp -10\\n</state2>\"}]") }
    var rebuildText by remember { mutableStateOf("") }
    var diffBeforeText by remember { mutableStateOf("{\"hp\":100,\"mood\":\"平静\"}") }
    var diffAfterText by remember { mutableStateOf("{\"hp\":80,\"mood\":\"紧张\",\"addFlag\":true}") }
    var diffText by remember { mutableStateOf("") }
    var rawResponse by remember { mutableStateOf("") }

    fun loadCheckpoints() {
        val session = activeSession
        if (session == null) {
            onMessage("请先打开一个聊天", true)
            return
        }
        scope.launch {
            val key = ScopeKey.of(VariableScopeKind.CHAT, chatId = session.summary.id)
            val epoch = container.scopedVariableRepository.activeEpochFor(key)
            val lines = mutableListOf<String>()
            when (val r = container.xiaobaiStateService.listCheckpoints(key, epoch, XiaobaiStateService.STATE2_NAMESPACE, session.summary.id.value)) {
                is DomainResult.Ok -> r.value.forEach { cp ->
                    val id = (cp["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val msg = (cp["messageId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val swipe = (cp["swipeId"] as? JsonPrimitive)?.contentOrNull ?: "0"
                    val floor = (cp["floor"] as? JsonPrimitive)?.contentOrNull ?: "-1"
                    lines += "状态 2 · 消息 " + msg + " · 候选 #" + swipe + " · 楼层 " + floor + " · " + id
                    latestState2CheckpointId = id
                }
                is DomainResult.Err -> lines += "状态 2 读取失败：" + r.error.message
            }
            when (val r = container.xiaobaiStateService.listCheckpoints(key, epoch, XiaobaiStateService.STATE3_NAMESPACE, session.summary.id.value)) {
                is DomainResult.Ok -> r.value.forEach { cp ->
                    val id = (cp["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val msg = (cp["messageId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val swipe = (cp["swipeId"] as? JsonPrimitive)?.contentOrNull ?: "0"
                    lines += "状态 3 · 消息 " + msg + " · 候选 #" + swipe + " · " + id
                }
                is DomainResult.Err -> lines += "状态 3 读取失败：" + r.error.message
            }
            checkpointsText = if (lines.isEmpty()) "暂无状态检查点" else lines.joinToString("\n")
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("状态 2 / 3 检查点", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Text(
                "自动更新变量 " + (if (updaterPrefs.autoUpdateEnabled) "开" else "关") +
                    " · 应用前预览差异 " + (if (updaterPrefs.showDiffBeforeApply) "开" else "关") +
                    " · 检查点上限 " + updaterPrefs.checkpointLimit + " 个 / 聊天",
                style = MaterialTheme.typography.labelSmall,
                color = palette.tertiary,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "当前聊天：" + (activeSession?.summary?.title?.takeIf { it.isNotBlank() } ?: activeSession?.summary?.id?.value ?: "未打开聊天"),
                style = MaterialTheme.typography.labelMedium,
                color = palette.secondary,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryOutlineButton("读取检查点", onClick = { loadCheckpoints() })
                SecondaryOutlineButton("回滚到最新状态 2 检查点", onClick = {
                    val session = activeSession
                    val checkpointId = latestState2CheckpointId
                    if (session == null || checkpointId.isNullOrBlank()) {
                        onMessage("请先读取状态 2 检查点", true)
                    } else {
                        scope.launch {
                            val key = ScopeKey.of(VariableScopeKind.CHAT, chatId = session.summary.id)
                            val epoch = container.scopedVariableRepository.activeEpochFor(key)
                            when (val r = engine2.rollbackToCheckpoint(key, epoch, checkpointId)) {
                                is DomainResult.Err -> onMessage(r.error.message, true)
                                is DomainResult.Ok -> {
                                    onMessage("已回滚状态 2 到最新检查点", false)
                                    loadCheckpoints()
                                }
                            }
                        }
                    }
                })
            }
            Spacer(Modifier.height(6.dp))
            Text(checkpointsText, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
        }

        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("状态 2 历史重建预览", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Text("按楼层顺序重放状态更新，不修改真实状态；用于核对候选分支或修复后的结果。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
            Spacer(Modifier.height(6.dp))
            EditorialTextField(initialStateText, { initialStateText = it }, label = "初始状态 JSON", singleLine = false, minLines = 3, maxLines = 8)
            Spacer(Modifier.height(6.dp))
            EditorialTextField(recordsText, { recordsText = it }, label = "历史消息记录 JSON（messageId / text）", singleLine = false, minLines = 4, maxLines = 10)
            Spacer(Modifier.height(8.dp))
            SecondaryOutlineButton("生成重建预览", onClick = {
                val initial = runCatching { Json.parseToJsonElement(initialStateText.trim()) as? JsonObject }.getOrNull()
                val recordsArray = runCatching { Json.parseToJsonElement(recordsText.trim()) as? JsonArray }.getOrNull()
                if (initial == null || recordsArray == null) {
                    onMessage("初始状态或历史记录 JSON 格式无效", true)
                } else {
                    val records = recordsArray.mapIndexedNotNull { index, item ->
                        when (item) {
                            is JsonObject -> {
                                val ops = (item["operations"] as? JsonArray)?.let { arr ->
                                    engine2.parseBlock(JsonObject(mapOf("updates" to arr)).toString()).orEmpty()
                                } ?: emptyList()
                                State2RebuildRecord(
                                    messageId = (item["messageId"] as? JsonPrimitive)?.contentOrNull ?: (item["id"] as? JsonPrimitive)?.contentOrNull ?: ("message-" + index),
                                    swipeId = (item["swipeId"] as? JsonPrimitive)?.contentOrNull ?: "0",
                                    text = (item["text"] as? JsonPrimitive)?.contentOrNull ?: (item["content"] as? JsonPrimitive)?.contentOrNull ?: "",
                                    operations = ops,
                                )
                            }
                            is JsonPrimitive -> State2RebuildRecord(messageId = "message-" + index, text = item.content)
                            else -> null
                        }
                    }
                    when (val r = engine2.previewRebuild(initial, emptyList(), records)) {
                        is DomainResult.Err -> rebuildText = "错误：" + r.error.message
                        is DomainResult.Ok -> {
                            val p = r.value
                            val lines = mutableListOf<String>()
                            lines += "重放 " + p.steps.size + " 层 · 变更 " + p.diffs.size + " 项"
                            p.diffs.forEach { lines += XiaobaiStateDiff.describe(it) }
                            p.diagnostics.forEach { lines += "提示：" + it }
                            lines += "预览结果：" + p.after.toString()
                            rebuildText = lines.joinToString("\n")
                        }
                    }
                }
            })
            if (rebuildText.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(rebuildText, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
            }
        }

        EditorialCard(contentPadding = PaddingValues(14.dp)) {
            Text("AI 变量更新 Diff 预览", style = MaterialTheme.typography.titleSmall, color = palette.ink)
            Text("写入前查看字段级新增、修改与删除；也可以粘贴模型输出，解析为状态 2 更新预览。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EditorialTextField(diffBeforeText, { diffBeforeText = it }, label = "更新前 JSON", modifier = Modifier.weight(1f), singleLine = false, minLines = 3, maxLines = 8)
                EditorialTextField(diffAfterText, { diffAfterText = it }, label = "更新后 JSON", modifier = Modifier.weight(1f), singleLine = false, minLines = 3, maxLines = 8)
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryOutlineButton("计算字段差异", onClick = {
                    val before = runCatching { Json.parseToJsonElement(diffBeforeText.trim()) }.getOrNull()
                    val after = runCatching { Json.parseToJsonElement(diffAfterText.trim()) }.getOrNull()
                    if (before == null || after == null) {
                        onMessage("更新前或更新后 JSON 格式无效", true)
                    } else {
                        val diffs = XiaobaiStateDiff.compute(before, after)
                        diffText = if (diffs.isEmpty()) "没有字段变化" else diffs.joinToString("\n") { XiaobaiStateDiff.describe(it) }
                    }
                })
            }
            Spacer(Modifier.height(8.dp))
            EditorialTextField(rawResponse, { rawResponse = it }, label = "模型输出（可选，粘贴 JSON / 补丁 / 内联区块）", singleLine = false, minLines = 4, maxLines = 10)
            Spacer(Modifier.height(8.dp))
            SecondaryOutlineButton("解析模型输出 Diff", onClick = {
                val beforeObj = runCatching { Json.parseToJsonElement(diffBeforeText.trim()) as? JsonObject }.getOrNull()
                if (beforeObj == null || rawResponse.isBlank()) {
                    onMessage("需要合法的状态 2 JSON 与模型输出", true)
                } else {
                    val input = VariableUpdateInput(
                        state2 = beforeObj,
                        recentMessages = listOf(UpdaterMessage("assistant", "当前对话上下文"), UpdaterMessage("user", "触发变量更新")),
                    )
                    when (val r = updater.proposeFromResponse(input, rawResponse)) {
                        is DomainResult.Err -> diffText = "解析失败：" + r.error.message
                        is DomainResult.Ok -> {
                            val p = r.value
                            val lines = mutableListOf<String>()
                            lines += "识别到 " + p.updates.size + " 条操作 · 变更 " + p.diffs.size + " 项"
                            p.diffs.forEach { lines += XiaobaiStateDiff.describe(it) }
                            p.reason?.takeIf { it.isNotBlank() }?.let { lines += "原因：" + it }
                            p.diagnostics.forEach { lines += "提示：" + it }
                            diffText = lines.joinToString("\n")
                        }
                    }
                }
            })
            if (diffText.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(diffText, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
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
