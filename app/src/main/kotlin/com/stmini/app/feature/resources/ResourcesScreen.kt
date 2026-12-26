package com.stmini.app.feature.resources

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.feature.characters.CharactersScreen
import com.stmini.app.feature.editors.parseRegexImportJson
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

fun BridgeSecurityPolicy.withAllowExternalHttps(enabled: Boolean): BridgeSecurityPolicy = BridgeSecurityPolicy.of(
    maxMessageBytes = maxMessageBytes,
    maxJsonDepth = maxJsonDepth,
    maxIdentifierLength = maxIdentifierLength,
    maxStringValueLength = maxStringValueLength,
    requestTimeoutMs = requestTimeoutMs,
    allowExternalHttps = enabled,
    allowedExternalHttpsHosts = allowedExternalHttpsHosts,
    allowExternalHttpsScripts = allowExternalHttpsScripts,
)

private enum class ResourceSection(val groupTitle: String, val label: String, val shortLabel: String) {
    CHARACTERS("核心角色与设定", "角色与群聊", "角色"),
    PERSONAS("核心角色与设定", "人设", "人设"),
    WORLDBOOKS("核心角色与设定", "世界书", "世界书"),
    MEMORY("核心角色与设定", "记忆", "记忆"),
    BAIBAI("核心角色与设定", "柏宝绘", "柏宝绘"),
    PRESETS("全局工具配置", "预设", "预设"),
    REGEX("全局工具配置", "正则", "正则"),
    QUICK_REPLIES("全局工具配置", "快捷回复", "快捷回复"),
    EXTENSIONS("全局工具配置", "扩展与脚本", "扩展"),
    DATA_BANK("核心角色与设定", "资料库", "资料库"),
    CREATIVE("核心角色与设定", "剧情创作", "创作"),
}

@Composable
fun ResourcesScreen(
    container: StminiAppContainer,
    onOpenChat: ((ChatId) -> Unit)? = null,
    onEditCharacter: ((CharacterId) -> Unit)? = null,
    onEditGroup: ((GroupId) -> Unit)? = null,
    onOpenWorldbook: ((WorldbookId) -> Unit)? = null,
    onOpenPreset: ((PresetId) -> Unit)? = null,
    onOpenRegex: ((RegexScriptId) -> Unit)? = null,
    onOpenPersona: ((PersonaId) -> Unit)? = null,
    onOpenQuickReply: ((QuickReplySetId) -> Unit)? = null,
    onOpenTavernHelperSettings: (() -> Unit)? = null,
    onOpenXiaobaiXSettings: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val vm = remember(container) { ResourcesViewModel(container) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    val worldbooks by container.resourceFacade.worldbooks.collectAsState()
    val activeWbState by container.resourceFacade.activeWorldbookState.collectAsState()
    val presets by container.resourceFacade.presets.collectAsState()
    val activePresetId by container.resourceFacade.activePresetId.collectAsState()
    val regexes by container.resourceFacade.globalRegexScripts.collectAsState()
    val personas by container.resourceFacade.personas.collectAsState()
    val quickReplies by container.resourceFacade.quickReplySets.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val groups by container.groupFacade.groups.collectAsState()

    val sections = remember { ResourceSection.entries }
    var selectedSectionName by rememberSaveable { mutableStateOf(ResourceSection.CHARACTERS.name) }
    val selectedSection = remember(selectedSectionName) {
        ResourceSection.entries.firstOrNull { it.name == selectedSectionName } ?: ResourceSection.CHARACTERS
    }
    fun selectSection(section: ResourceSection) { selectedSectionName = section.name }
    val sectionScrollState = rememberScrollState()
    LaunchedEffect(selectedSection) { sectionScrollState.scrollTo(0) }

    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    LaunchedEffect(statusText) {
        if (statusText != null) {
            delay(3000L)
            statusText = null
        }
    }

    fun notify(msg: String, isErr: Boolean) { statusText = msg; statusError = isErr }

    var createKind by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<Pair<String, suspend () -> Unit>?>(null) }
    var exportAction by remember { mutableStateOf<(suspend (android.net.Uri) -> DomainResult<Unit>)?>(null) }
    var regexExportId by remember { mutableStateOf<RegexScriptId?>(null) }
    // Batch 7B：世界书标签/文件夹过滤与批量编辑
    val tagState by container.tagStore.state.collectAsState()
    var wbFilterTagId by remember { mutableStateOf<String?>(null) }
    var wbBulkMode by remember { mutableStateOf(false) }
    var wbSelectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showResourcesTagManager by remember { mutableStateOf(false) }
    var showResourcesDataMaid by remember { mutableStateOf(false) }
    var showWbBulkEdit by remember { mutableStateOf(false) }
    // Batch 11：剧情创作目标会话（默认取最近更新的会话，可在分区里切换）
    val chatSessions by container.chatRepository.sessions.collectAsState()
    var creativeChatId by remember { mutableStateOf("") }
    LaunchedEffect(chatSessions) {
        if (creativeChatId.isBlank() && chatSessions.isNotEmpty()) {
            creativeChatId = chatSessions.sortedByDescending { it.updatedAtEpochMs }.first().id.value
        }
    }
    val filteredWorldbooks = remember(worldbooks, tagState, wbFilterTagId) {
        if (wbFilterTagId == null) worldbooks
        else {
            val matched = container.tagAndDataMaidService.filterAssets(
                worldbooks.map { wb ->
                    com.stmini.core.engine.facade.TagFilterAsset(
                        kind = AssetTargetKind.WORLDBOOK,
                        id = wb.id.value,
                        name = wb.name,
                        updatedAtEpochMs = wb.updatedAtEpochMs,
                    )
                },
                AssetFilterQuery(folderTagId = wbFilterTagId, includedTagIds = setOf(wbFilterTagId!!)),
                tagState,
            )
            val ids = matched.map { it.id }.toSet()
            worldbooks.filter { it.id.value in ids }
        }
    }

    val wbImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { scope.launch { when (val r = vm.importWorldbook(it)) { is DomainResult.Ok -> notify("已导入世界书", false); is DomainResult.Err -> notify(r.error.message, true) } } }
    }
    val presetImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { scope.launch { when (val r = vm.importPreset(it, PresetKind.OPENAI)) { is DomainResult.Ok -> notify("已导入预设", false); is DomainResult.Err -> notify(r.error.message, true) } } }
    }
    val qrImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { scope.launch { when (val r = vm.importQuickReply(it)) { is DomainResult.Ok -> notify("已导入快捷回复", false); is DomainResult.Err -> notify(r.error.message, true) } } }
    }
    val regexImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            scope.launch {
                val raw = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openInputStream(it)?.bufferedReader()?.use { r -> r.readText() } }.getOrNull()
                }
                if (raw.isNullOrBlank()) { notify("无法读取 JSON", true); return@launch }
                val objs = runCatching { parseRegexImportJson(raw) }.getOrNull().orEmpty()
                if (objs.isEmpty()) { notify("未找到有效正则脚本", true); return@launch }
                var count = 0
                for (obj in objs) {
                    val name = ((obj["scriptName"] ?: obj["name"]) as? JsonPrimitive)?.contentOrNull?.ifBlank { null } ?: "导入正则 ${count + 1}"
                    val created = (vm.createRegex(name) as? DomainResult.Ok)?.value ?: continue
                    val updates = obj.entries.map { (k, v) -> listOf(k) to v } + listOf(
                        listOf("name") to JsonPrimitive(name),
                        listOf("regex") to JsonArray(listOf(obj)),
                    )
                    val patch = JsonPatchHelper.buildPatch(created.rawDocument, created.summary.revision, updates.distinctBy { u -> u.first })
                    if (patch != null) vm.patchRegex(created.summary.id, patch)
                    count++
                }
                notify("已导入 $count 条全局正则", false)
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val action = exportAction
        val rId = regexExportId
        exportAction = null
        regexExportId = null
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            when {
                action != null -> when (val r = action(uri)) {
                    is DomainResult.Ok -> notify("导出成功", false)
                    is DomainResult.Err -> notify(r.error.message, true)
                }
                rId != null -> {
                    val detail = (container.resourceFacade.getGlobalRegex(rId) as? DomainResult.Ok)?.value ?: return@launch
                    val json = detail.rawDocument.root.toString()
                    val ok = withContext(Dispatchers.IO) {
                        runCatching { context.contentResolver.openOutputStream(uri, "w")?.use { it.write(json.toByteArray()) } }.isSuccess
                    }
                    notify(if (ok) "已导出正则 JSON" else "导出失败", !ok)
                }
            }
        }
    }

    var qrEnabledMap by remember { mutableStateOf<Map<QuickReplySetId, Boolean>>(emptyMap()) }
    LaunchedEffect(quickReplies, selectedSection) {
        if (selectedSection == ResourceSection.QUICK_REPLIES) {
            val map = linkedMapOf<QuickReplySetId, Boolean>()
            quickReplies.forEach { s ->
                val doc = (container.resourceFacade.getQuickReplySet(s.id) as? DomainResult.Ok)?.value?.rawDocument?.root as? JsonObject
                map[s.id] = (doc?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true
            }
            qrEnabledMap = map
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = palette.canvas,
                drawerContentColor = palette.ink,
                modifier = Modifier.width(280.dp),
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("资源目录", style = MaterialTheme.typography.headlineSmall, color = palette.ink, modifier = Modifier.padding(horizontal = 8.dp))
                    Text("核心资产与全局工具", style = MaterialTheme.typography.labelSmall, color = palette.tertiary, modifier = Modifier.padding(horizontal = 8.dp))
                    Spacer(Modifier.height(6.dp))
                    HairlineDivider()
                    Spacer(Modifier.height(6.dp))

                    val coreGroup = sections.filter { it.groupTitle == "核心角色与设定" }
                    val toolGroup = sections.filter { it.groupTitle == "全局工具配置" }

                    Text("核心角色与设定", style = MaterialTheme.typography.labelMedium, color = palette.tertiary, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    coreGroup.forEach { item ->
                        val active = item == selectedSection
                        val countBadge = when (item) {
                            ResourceSection.CHARACTERS -> "${characters.size}/${groups.size}"
                            ResourceSection.PERSONAS -> "${personas.size}"
                            ResourceSection.WORLDBOOKS -> "${worldbooks.size}"
                            else -> ""
                        }
                        DrawerSectionRow(item.label, countBadge, active) {
                            selectSection(item)
                            scope.launch { drawerState.close() }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    HairlineDivider()
                    Spacer(Modifier.height(8.dp))

                    Text("全局工具配置", style = MaterialTheme.typography.labelMedium, color = palette.tertiary, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    toolGroup.forEach { item ->
                        val active = item == selectedSection
                        val countBadge = when (item) {
                            ResourceSection.PRESETS -> "${presets.size}"
                            ResourceSection.REGEX -> "${regexes.size}"
                            ResourceSection.QUICK_REPLIES -> "${quickReplies.size}"
                            else -> ""
                        }
                        DrawerSectionRow(item.label, countBadge, active) {
                            selectSection(item)
                            scope.launch { drawerState.close() }
                        }
                    }
                }
            }
        },
    ) {
        Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding()) {
            EditorialHeader(
                title = selectedSection.label,
                kicker = selectedSection.groupTitle,
                useDisplayStyle = false,
                leading = {
                    IconButton(
                        onClick = { scope.launch { drawerState.open() } },
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(StminiIcons.Menu, contentDescription = "打开分类抽屉", tint = palette.ink, modifier = Modifier.size(20.dp))
                    }
                },
            )
            Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SunkenSegmentedBar(
                    items = sections.map { it.shortLabel },
                    selectedIndex = sections.indexOf(selectedSection),
                    onSelect = { selectSection(sections[it]) },
                )
                statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            }
            Spacer(Modifier.height(6.dp))
            HairlineDivider()

            if (selectedSection == ResourceSection.CHARACTERS) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    CharactersScreen(
                        container = container,
                        onOpenChat = { id -> onOpenChat?.invoke(id) },
                        onEditCharacter = onEditCharacter,
                        onEditGroup = onEditGroup,
                        embedded = true,
                        externalStatus = ::notify,
                    )
                }
            } else {
                Column(Modifier.weight(1f).verticalScroll(sectionScrollState)) {
                    when (selectedSection) {
                        ResourceSection.CHARACTERS -> Unit

                        ResourceSection.PERSONAS -> Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                            PrimaryCtaButton("新建人设", onClick = { createKind = "persona" })
                            Spacer(Modifier.height(10.dp))
                            if (personas.isEmpty()) {
                                EmptyStateCard(
                                    title = "暂无人设",
                                    subtitle = "点击上方「新建人设」创建专属玩家身份",
                                )
                            }
                            personas.forEach { ps ->
                                HairlineListRow(
                                    title = ps.name,
                                    subtitle = if (ps.isDefault) "默认人设" else "点击编辑",
                                    onClick = { onOpenPersona?.invoke(ps.id) },
                                ) {
                                    SunkenChip(if (ps.isDefault) "默认" else "设为默认", selected = ps.isDefault, onClick = {
                                        scope.launch {
                                            when (val r = vm.setPersonaDefault(ps.id, !ps.isDefault)) {
                                                is DomainResult.Ok -> notify("已更新默认人设", false)
                                                is DomainResult.Err -> notify(r.error.message, true)
                                            }
                                        }
                                    })
                                    IconButton(onClick = { confirmDelete = "人设「${ps.name}」" to { vm.deletePersona(ps.id) } }, modifier = Modifier.size(32.dp)) {
                                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }

                        ResourceSection.WORLDBOOKS -> Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PrimaryCtaButton("新建世界书", onClick = { createKind = "wb" })
                                SecondaryOutlineButton("导入 JSON", onClick = { wbImport.launch(arrayOf("application/json", "*/*")) })
                            }
                            Spacer(Modifier.height(6.dp))
                            // Batch 7B：标签/文件夹管理与数据管家入口
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                SunkenChip("标签与文件夹", selected = false, onClick = { showResourcesTagManager = true })
                                SunkenChip("数据管家", selected = false, onClick = { showResourcesDataMaid = true })
                                SunkenChip("批量编辑", selected = wbBulkMode, onClick = { wbBulkMode = !wbBulkMode; wbSelectedIds = emptySet() })
                                val tagStateNow = container.tagStore.state.value
                                tagStateNow.tags.take(6).forEach { tag ->
                                    val active = wbFilterTagId == tag.id
                                    SunkenChip(
                                        text = if (tag.isFolder) "📁 ${tag.name}" else tag.name,
                                        selected = active,
                                        onClick = { wbFilterTagId = if (active) null else tag.id },
                                    )
                                }
                                if (wbFilterTagId != null) {
                                    SunkenChip("清除筛选", selected = false, onClick = { wbFilterTagId = null })
                                }
                            }
                            if (wbBulkMode) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("已选 ${wbSelectedIds.size} 项", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                                    TextButton(onClick = { wbSelectedIds = filteredWorldbooks.map { it.id.value }.toSet() }) { Text("全选", color = palette.secondary) }
                                    TextButton(onClick = { wbSelectedIds = emptySet() }) { Text("清空", color = palette.secondary) }
                                    TextButton(onClick = { if (wbSelectedIds.isNotEmpty()) showWbBulkEdit = true }) {
                                        Text("批量操作", color = palette.ink, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            if (worldbooks.isEmpty()) {
                                EmptyStateCard(
                                    title = "暂无世界书",
                                    subtitle = "点击上方新建或导入 JSON 世界书",
                                )
                            }
                            filteredWorldbooks.forEach { wb ->
                                val globalOn = wb.id in activeWbState.globalEnabledIds
                                HairlineListRow(
                                    title = (if (wbBulkMode) (if (wb.id.value in wbSelectedIds) "☑ " else "☐ ") else "") + wb.name,
                                    subtitle = "${wb.entryCount} 条目 · ${if (globalOn) "全局已启用" else "未全局启用"}",
                                    onClick = {
                                        if (wbBulkMode) {
                                            wbSelectedIds = if (wb.id.value in wbSelectedIds) wbSelectedIds - wb.id.value else wbSelectedIds + wb.id.value
                                        } else {
                                            onOpenWorldbook?.invoke(wb.id)
                                        }
                                    },
                                ) {
                                    Switch(checked = globalOn, onCheckedChange = {
                                        scope.launch {
                                            when (val r = vm.setWorldbookEnabled(wb.id, it)) {
                                                is DomainResult.Ok -> notify(if (it) "已全局启用" else "已取消全局启用", false)
                                                is DomainResult.Err -> notify(r.error.message, true)
                                            }
                                        }
                                    })
                                    TextButton(onClick = {
                                        exportAction = { uri -> vm.exportWorldbook(wb.id, uri) }
                                        exportLauncher.launch("${wb.name}.json")
                                    }) { Text("导出", color = palette.secondary) }
                                    IconButton(onClick = { confirmDelete = "世界书「${wb.name}」" to { vm.deleteWorldbook(wb.id) } }, modifier = Modifier.size(32.dp)) {
                                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }

                        ResourceSection.MEMORY -> MemoryCenterSection(container, ::notify)
                        ResourceSection.BAIBAI -> BaiBaiCenterSection(container, ::notify)

                        ResourceSection.DATA_BANK -> DataBankSection(
                            service = DataBankHost.service,
                            activeCharacterId = null,
                            activeChatId = (container.chatFacade.activeSession.value)?.summary?.id?.value,
                            onNotify = ::notify,
                        )

                        ResourceSection.PRESETS -> Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PrimaryCtaButton("新建预设", onClick = { createKind = "preset" })
                                SecondaryOutlineButton("导入 JSON", onClick = { presetImport.launch(arrayOf("application/json", "*/*")) })
                            }
                            Spacer(Modifier.height(10.dp))
                            if (presets.isEmpty()) {
                                EmptyStateCard(
                                    title = "暂无预设",
                                    subtitle = "点击上方新建或导入对话预设",
                                )
                            }
                            presets.forEach { p ->
                                val active = p.id == activePresetId
                                HairlineListRow(
                                    title = p.name,
                                    subtitle = "${when (p.kind) { PresetKind.OPENAI -> "对话补全预设"; PresetKind.TEXT_COMPLETION_LEGACY_READONLY -> "旧版文本预设（只读）"; PresetKind.CONTEXT -> "上下文模板"; PresetKind.INSTRUCT -> "指令模板"; PresetKind.SYS_PROMPT -> "系统提示词" }}${if (active) " · 当前激活" else ""}",
                                    onClick = { onOpenPreset?.invoke(p.id) },
                                ) {
                                    SunkenChip(if (active) "激活中" else "激活", selected = active, onClick = {
                                        scope.launch { vm.activatePreset(p.id); notify("已切换激活预设", false) }
                                    })
                                    TextButton(onClick = {
                                        exportAction = { uri -> vm.exportPreset(p.id, uri) }
                                        exportLauncher.launch("${p.name}.json")
                                    }) { Text("导出", color = palette.secondary) }
                                    IconButton(onClick = { confirmDelete = "预设「${p.name}」" to { vm.deletePreset(p.id) } }, modifier = Modifier.size(32.dp)) {
                                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }

                        ResourceSection.REGEX -> Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PrimaryCtaButton("新建正则", onClick = { createKind = "regex" })
                                SecondaryOutlineButton("导入 JSON", onClick = { regexImport.launch(arrayOf("application/json", "*/*")) })
                            }
                            Spacer(Modifier.height(10.dp))
                            if (regexes.isEmpty()) {
                                EmptyStateCard(
                                    title = "暂无正则脚本",
                                    subtitle = "点击上方新建或导入全局正则",
                                )
                            }
                            regexes.forEach { rx ->
                                HairlineListRow(
                                    title = rx.name,
                                    subtitle = if (rx.disabled) "已禁用" else "已启用",
                                    onClick = { onOpenRegex?.invoke(rx.id) },
                                ) {
                                    Switch(checked = !rx.disabled, onCheckedChange = { scope.launch { vm.setRegexDisabled(rx.id, !it) } })
                                    TextButton(onClick = { regexExportId = rx.id; exportLauncher.launch("${rx.name}.json") }) {
                                        Text("导出", color = palette.secondary)
                                    }
                                    IconButton(onClick = { confirmDelete = "正则「${rx.name}」" to { vm.deleteRegex(rx.id) } }, modifier = Modifier.size(32.dp)) {
                                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }

                        ResourceSection.QUICK_REPLIES -> Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PrimaryCtaButton("新建快捷回复", onClick = { createKind = "qr" })
                                SecondaryOutlineButton("导入 JSON", onClick = { qrImport.launch(arrayOf("application/json", "*/*")) })
                            }
                            Spacer(Modifier.height(10.dp))
                            if (quickReplies.isEmpty()) {
                                EmptyStateCard(
                                    title = "暂无快捷回复",
                                    subtitle = "点击上方新建或导入快捷回复集",
                                )
                            }
                            quickReplies.forEach { qr ->
                                val enabled = qrEnabledMap[qr.id] ?: true
                                HairlineListRow(
                                    title = qr.name,
                                    subtitle = "${qr.itemCount} 个按钮 · ${if (enabled) "聊天栏已启用" else "已隐藏"}",
                                    onClick = { onOpenQuickReply?.invoke(qr.id) },
                                ) {
                                    Switch(checked = enabled, onCheckedChange = { next ->
                                        scope.launch {
                                            val detail = (container.resourceFacade.getQuickReplySet(qr.id) as? DomainResult.Ok)?.value ?: return@launch
                                            val patch = JsonPatchHelper.buildPatch(detail.rawDocument, detail.summary.revision, listOf(listOf("enabled") to JsonPrimitive(next)))
                                            if (patch != null) {
                                                container.resourceFacade.patchQuickReplySet(qr.id, patch)
                                                qrEnabledMap = qrEnabledMap + (qr.id to next)
                                            }
                                        }
                                    })
                                    TextButton(onClick = {
                                        exportAction = { uri -> vm.exportQuickReply(qr.id, uri) }
                                        exportLauncher.launch("${qr.name}.json")
                                    }) { Text("导出", color = palette.secondary) }
                                    IconButton(onClick = { confirmDelete = "快捷回复「${qr.name}」" to { vm.deleteQuickReply(qr.id) } }, modifier = Modifier.size(32.dp)) {
                                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }

                        ResourceSection.EXTENSIONS -> ExtensionsCenterSection(
                            container = container,
                            onOpenTavernHelperSettings = onOpenTavernHelperSettings,
                            onOpenXiaobaiXSettings = onOpenXiaobaiXSettings,
                            onMessage = ::notify,
                        )

                        ResourceSection.CREATIVE -> Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                            Text(
                                "小白X 剧情创作：副 API 预设、小白板大纲与 Ena 剧情规划。选择一个会话后在此编辑。",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                            )
                            Spacer(Modifier.height(8.dp))
                            XiaobaiCreativeSection(
                                container = container,
                                chatId = creativeChatId,
                                onMessage = ::notify,
                            )
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    createKind?.let { kind ->
        var name by remember(kind) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { createKind = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = {
                Text(
                    when (kind) {
                        "wb" -> "新建世界书"
                        "preset" -> "新建预设"
                        "regex" -> "新建全局正则"
                        "persona" -> "新建人设"
                        else -> "新建快捷回复集"
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    color = palette.ink,
                )
            },
            text = { EditorialTextField(name, { name = it }, label = "名称") },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isBlank()) return@TextButton
                    val clean = name.trim()
                    createKind = null
                    scope.launch {
                        when (kind) {
                            "wb" -> (vm.createWorldbook(clean) as? DomainResult.Ok)?.let { onOpenWorldbook?.invoke(it.value.summary.id) }
                            "preset" -> (vm.createPreset(clean) as? DomainResult.Ok)?.let { onOpenPreset?.invoke(it.value.summary.id) }
                            "regex" -> (vm.createRegex(clean) as? DomainResult.Ok)?.let { onOpenRegex?.invoke(it.value.summary.id) }
                            "persona" -> (vm.createPersona(clean) as? DomainResult.Ok)?.let { onOpenPersona?.invoke(it.value.summary.id) }
                            else -> (vm.createQuickReply(clean) as? DomainResult.Ok)?.let { onOpenQuickReply?.invoke(it.value.summary.id) }
                        }
                    }
                }) { Text("创建", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { createKind = null }) { Text("取消", color = palette.secondary) } },
        )
    }

    confirmDelete?.let { (label, action) ->
        ConfirmDeleteDialog(
            title = "删除$label？",
            message = "删除后无法恢复。",
            onConfirm = {
                confirmDelete = null
                scope.launch { action(); notify("已删除", false) }
            },
            onDismiss = { confirmDelete = null },
        )
    }

    if (showResourcesTagManager) {
        com.stmini.app.feature.resources.TagManagerDialog(
            tagStore = container.tagStore,
            onDismiss = { showResourcesTagManager = false },
            onNotify = ::notify,
        )
    }

    if (showResourcesDataMaid) {
        com.stmini.app.feature.resources.DataMaidDialog(
            dataMaid = container.dataMaidScanner,
            onDismiss = { showResourcesDataMaid = false },
            onNotify = ::notify,
        )
    }

    if (showWbBulkEdit) {
        com.stmini.app.feature.resources.BulkEditDialog(
            tagStore = container.tagStore,
            targetLabel = "世界书",
            selectedCount = wbSelectedIds.size,
            onAddTag = { tagId ->
                container.tagAndDataMaidService.bulkAddTag(AssetTargetKind.WORLDBOOK, wbSelectedIds, tagId)
            },
            onRemoveTag = { tagId ->
                container.tagAndDataMaidService.bulkRemoveTag(AssetTargetKind.WORLDBOOK, wbSelectedIds, tagId)
            },
            onSetFolder = { folderId ->
                container.tagAndDataMaidService.bulkSetFolder(AssetTargetKind.WORLDBOOK, wbSelectedIds, folderId)
            },
            onDelete = {
                container.tagAndDataMaidService.bulkDeleteWorldbooks(wbSelectedIds) { id ->
                    vm.deleteWorldbook(WorldbookId(id))
                }
            },
            onDismiss = {
                showWbBulkEdit = false
                wbBulkMode = false
                wbSelectedIds = emptySet()
            },
            onNotify = ::notify,
        )
    }
}

@Composable
private fun DrawerSectionRow(
    label: String,
    badge: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(StminiShapes.Medium)
            .background(if (selected) palette.surfaceSunk else palette.canvas)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (selected) palette.ink else palette.secondary,
        )
        if (badge.isNotBlank()) {
            Text(badge, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
        }
    }
}
