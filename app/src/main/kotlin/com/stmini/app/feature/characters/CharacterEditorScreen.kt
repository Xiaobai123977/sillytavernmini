package com.stmini.app.feature.characters

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.platform.ExpressionSpriteStore
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

@Composable
fun CharacterEditorScreen(
    container: StminiAppContainer,
    characterId: CharacterId,
    onBack: () -> Unit,
    onOpenEmbeddedWorldbook: (CharacterId) -> Unit,
    onOpenEmbeddedRegex: (CharacterId) -> Unit,
    onStartNewChat: ((ChatId) -> Unit)? = null,
    expressionStore: ExpressionSpriteStore? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val allWorldbooks by container.resourceFacade.worldbooks.collectAsState()
    val activeWbState by container.resourceFacade.activeWorldbookState.collectAsState()

    var detail by remember(characterId) { mutableStateOf<CharacterDetail?>(null) }
    var isV2V3 by remember(characterId) { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var creator by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var personality by remember { mutableStateOf("") }
    var scenario by remember { mutableStateOf("") }
    var firstMes by remember { mutableStateOf("") }
    var mesExample by remember { mutableStateOf("") }
    var systemPrompt by remember { mutableStateOf("") }
    var postHistory by remember { mutableStateOf("") }
    var creatorNotes by remember { mutableStateOf("") }
    var characterVoice by remember(characterId) { mutableStateOf(container.speechFacade.config.value.voiceMap[characterId.value].orEmpty()) }
    var tagsText by remember { mutableStateOf("") }
    val alternateGreetings = remember { mutableStateListOf<String>() }
    var ccv3Metadata by remember(characterId) { mutableStateOf(com.stmini.core.storage.codec.Ccv3ExtendedMetadata()) }
    val boundWorldbookIds = remember { mutableStateListOf<WorldbookId>() }

    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var exportMenu by remember { mutableStateOf(false) }
    var exportFormat by remember { mutableStateOf<CardContainerFormat?>(null) }
    var showAvatarLightbox by remember { mutableStateOf(false) }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val bytes = readUriBytesCapped(context, uri)
            if (bytes == null) {
                statusText = "头像读取失败或超过 32 MiB 上限"
                statusError = true
                return@launch
            }
            when (val r = container.characterFacade.setAvatarBytes(characterId, bytes)) {
                is DomainResult.Ok -> {
                    CharacterAvatarCache.invalidate(characterId)
                    detail = r.value
                    statusText = "自定义头像已保存"
                    statusError = false
                }
                is DomainResult.Err -> {
                    statusText = r.error.message
                    statusError = true
                }
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val fmt = exportFormat
        exportFormat = null
        if (uri != null && fmt != null) {
            scope.launch {
                when (val r = container.safAssetTransferCoordinator.exportCard(characterId, fmt, uri)) {
                    is DomainResult.Ok -> { statusText = "已导出 ${fmt.name}"; statusError = false }
                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                }
            }
        }
    }

    fun applyLoaded(d: CharacterDetail) {
        detail = d
        val root = d.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val dataObj = root["data"] as? JsonObject
        val v2 = dataObj != null
        isV2V3 = v2
        val target = dataObj ?: root
        fun str(key: String) = (target[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        name = str("name").ifBlank { d.summary.name }
        creator = str("creator")
        description = str("description")
        personality = str("personality")
        scenario = str("scenario")
        firstMes = str("first_mes")
        mesExample = str("mes_example")
        systemPrompt = str("system_prompt")
        postHistory = str("post_history_instructions")
        creatorNotes = str("creator_notes")
        val rawTags = (target["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        tagsText = rawTags.joinToString(", ")
        alternateGreetings.clear()
        val rawAlts = (target["alternate_greetings"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        alternateGreetings.addAll(rawAlts)
        ccv3Metadata = com.stmini.core.storage.codec.Ccv3CardMetadataHelpers.readExtendedMetadata(d.rawDocument)
    }

    LaunchedEffect(characterId) {
        when (val r = container.characterFacade.getCharacter(characterId)) {
            is DomainResult.Ok -> applyLoaded(r.value)
            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
        }
    }
    LaunchedEffect(activeWbState, characterId) {
        boundWorldbookIds.clear()
        boundWorldbookIds.addAll(activeWbState.characterBindings[characterId].orEmpty())
    }

    fun saveAll() {
        val current = detail ?: return
        scope.launch {
            val prefix = if (isV2V3) listOf("data") else emptyList()
            val tagsArray = JsonArray(tagsText.split(',').map(String::trim).filter(String::isNotEmpty).map(::JsonPrimitive))
            val altArray = JsonArray(alternateGreetings.map { JsonPrimitive(it) })
            val ccv3Updates = com.stmini.core.storage.codec.Ccv3CardMetadataHelpers.extendedMetadataPatchValues(current.rawDocument, ccv3Metadata)
            val updates = buildList<Pair<List<String>, JsonElement?>> {
                addAll(ccv3Updates)
                add((prefix + "name") to JsonPrimitive(name.trim()))
                add((prefix + "creator") to JsonPrimitive(creator))
                add((prefix + "description") to JsonPrimitive(description))
                add((prefix + "personality") to JsonPrimitive(personality))
                add((prefix + "scenario") to JsonPrimitive(scenario))
                add((prefix + "first_mes") to JsonPrimitive(firstMes))
                add((prefix + "mes_example") to JsonPrimitive(mesExample))
                add((prefix + "system_prompt") to JsonPrimitive(systemPrompt))
                add((prefix + "post_history_instructions") to JsonPrimitive(postHistory))
                add((prefix + "creator_notes") to JsonPrimitive(creatorNotes))
                add((prefix + "tags") to tagsArray)
                add((prefix + "alternate_greetings") to altArray)
                // Keep V2/V3 root name mirrored if already present
                if (isV2V3 && (current.rawDocument.root as? JsonObject)?.containsKey("name") == true) {
                    add(listOf("name") to JsonPrimitive(name.trim()))
                }
            }
            val patch = JsonPatchHelper.buildPatch(current.rawDocument, current.summary.revision, updates)
            var ok = true
            if (patch != null) {
                when (val res = container.characterFacade.patchCharacter(characterId, patch)) {
                    is DomainResult.Ok -> applyLoaded(res.value)
                    is DomainResult.Err -> {
                        ok = false
                        statusText = res.error.message
                        statusError = true
                    }
                }
            }
            if (ok) {
                val existingVoice = container.speechFacade.config.value.voiceMap[characterId.value].orEmpty()
                if (characterVoice.trim() != existingVoice) {
                    container.speechFacade.setCharacterVoice(characterId.value, characterVoice.trim().ifBlank { null })
                }
                when (val b = container.resourceFacade.setCharacterWorldbookBindings(
                    characterId,
                    boundWorldbookIds.toList(),
                    activeWbState.revision,
                )) {
                    is DomainResult.Ok -> { statusText = "角色卡与世界书绑定已保存"; statusError = false }
                    is DomainResult.Err -> { statusText = b.error.message; statusError = true }
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
    ) {
        EditorialHeader(
            title = name.ifBlank { "编辑角色" },
            kicker = if (isV2V3) "角色卡编辑" else "旧版角色卡编辑",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = {
                Box {
                    SecondaryOutlineButton("导出", onClick = { exportMenu = true })
                    DropdownMenu(
                        expanded = exportMenu,
                        onDismissRequest = { exportMenu = false },
                        containerColor = palette.surface,
                        shape = StminiShapes.Medium,
                        border = BorderStroke(1.dp, palette.hairline),
                    ) {
                        listOf(CardContainerFormat.PNG, CardContainerFormat.CHARX, CardContainerFormat.BYAF, CardContainerFormat.JSON).forEach { fmt ->
                            DropdownMenuItem(
                                text = { Text(fmt.name) },
                                onClick = {
                                    exportMenu = false
                                    exportFormat = fmt
                                    val ext = when (fmt) {
                                        CardContainerFormat.PNG -> "png"
                                        CardContainerFormat.CHARX -> "charx"
                                        CardContainerFormat.BYAF -> "byaf"
                                        CardContainerFormat.JSON -> "json"
                                    }
                                    exportLauncher.launch("${name.ifBlank { "character" }}.$ext")
                                },
                            )
                        }
                    }
                }
            },
        )
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }

            // HD Character Avatar card
            EditorialCard(contentPadding = PaddingValues(14.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    CharacterAvatar(
                        container = container,
                        characterId = characterId,
                        name = name.ifBlank { detail?.summary?.name.orEmpty() },
                        revision = detail?.summary?.revision ?: 0L,
                        hasAvatar = detail?.summary?.hasAvatar ?: false,
                        width = 68.dp,
                        height = 84.dp,
                        shape = StminiShapes.Large,
                        targetPx = 320,
                        onClick = { showAvatarLightbox = true },
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("角色头像", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SecondaryOutlineButton(
                                text = "相册更换",
                                onClick = { avatarPicker.launch(arrayOf("image/*")) },
                            )
                            SecondaryOutlineButton(
                                text = "恢复默认",
                                onClick = {
                                    scope.launch {
                                        when (val r = container.characterFacade.setAvatarBytes(characterId, null)) {
                                            is DomainResult.Ok -> {
                                                CharacterAvatarCache.invalidate(characterId)
                                                detail = r.value
                                                statusText = "已恢复默认头像"
                                                statusError = false
                                            }
                                            is DomainResult.Err -> {
                                                statusText = r.error.message
                                                statusError = true
                                            }
                                        }
                                    }
                                },
                            )
                        }
                        if (onStartNewChat != null) {
                            Text(
                                "新开一段对话 →",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.clay,
                                modifier = Modifier.clickable {
                                    scope.launch {
                                        when (val s = container.chatFacade.createSession(characterId)) {
                                            is DomainResult.Ok -> onStartNewChat(s.value.summary.id)
                                            is DomainResult.Err -> { statusText = s.error.message; statusError = true }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            SettingsGroupCard(title = "内置扩展资产（随卡无损导出）") {
                SettingsGroupRow(
                    title = "编辑角色内置世界书",
                    subtitle = if (detail?.summary?.hasEmbeddedWorldbook == true) "已包含内置世界书，点击编辑条目" else "点击初始化并添加条目",
                    leadingIcon = StminiIcons.Resources,
                    onClick = { onOpenEmbeddedWorldbook(characterId) },
                )
                SettingsGroupRow(
                    title = "编辑角色内置正则",
                    subtitle = "管理卡片自带正则与 JSON 导入导出",
                    leadingIcon = StminiIcons.Edit,
                    showDivider = false,
                    onClick = { onOpenEmbeddedRegex(characterId) },
                )
            }

            EditorialTextField(name, { name = it }, label = "角色名称")
            EditorialTextField(creator, { creator = it }, label = "作者")
            EditorialTextField(tagsText, { tagsText = it }, label = "标签（逗号分隔）", placeholder = "奇幻, 治愈, 原创")
            EditorialTextField(description, { description = it }, label = "角色设定", singleLine = false, minLines = 4, maxLines = 12)
            EditorialTextField(personality, { personality = it }, label = "性格", singleLine = false, minLines = 2, maxLines = 8)
            EditorialTextField(scenario, { scenario = it }, label = "场景", singleLine = false, minLines = 2, maxLines = 8)
            EditorialTextField(firstMes, { firstMes = it }, label = "开场白", singleLine = false, minLines = 3, maxLines = 12)
            EditorialTextField(mesExample, { mesExample = it }, label = "对话示例", singleLine = false, minLines = 3, maxLines = 12)
            EditorialTextField(systemPrompt, { systemPrompt = it }, label = "系统提示", singleLine = false, minLines = 2, maxLines = 8)
            EditorialTextField(postHistory, { postHistory = it }, label = "后置指令", singleLine = false, minLines = 2, maxLines = 8)
            EditorialTextField(creatorNotes, { creatorNotes = it }, label = "作者备注", singleLine = false, minLines = 2, maxLines = 8)
            EditorialTextField(
                characterVoice,
                { characterVoice = it },
                label = "专属朗读声线（可选）",
                placeholder = "如 zh-CN-YunxiNeural 或 ElevenLabs Voice ID",
                supportingText = "设置后该角色消息朗读优先使用此音色；留空则使用全局默认声线",
            )

            // Alternate greetings
            EditorialCard(verticalArrangementSafePadding = 14.dp) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("备用开场白 (${alternateGreetings.size})", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    SecondaryOutlineButton("新增一条", onClick = { alternateGreetings.add("") })
                }
                Spacer(Modifier.height(8.dp))
                alternateGreetings.forEachIndexed { idx, value ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EditorialTextField(
                            value = value,
                            onValueChange = { alternateGreetings[idx] = it },
                            label = "开场白 #${idx + 1}",
                            singleLine = false,
                            minLines = 2,
                            maxLines = 6,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { alternateGreetings.removeAt(idx) }) {
                            Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            Ccv3MetadataEditorSection(
                metadata = ccv3Metadata,
                onChange = { ccv3Metadata = it },
            )

            // Standalone worldbook bindings
            if (expressionStore != null) {
                ExpressionSpritesCard(characterId = characterId.value, store = expressionStore)
            }

            SettingsGroupCard(title = "绑定独立世界书") {
                if (allWorldbooks.isEmpty()) {
                    SettingsGroupRow("暂无独立世界书", subtitle = "前往资源中心创建", showDivider = false)
                } else {
                    allWorldbooks.forEachIndexed { index, wb ->
                        val checked = wb.id in boundWorldbookIds
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { if (checked) boundWorldbookIds.remove(wb.id) else boundWorldbookIds.add(wb.id) }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = { if (it) boundWorldbookIds.add(wb.id) else boundWorldbookIds.remove(wb.id) })
                            Column(Modifier.weight(1f)) {
                                Text(wb.name, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                                Text("${wb.entryCount} 条目", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            }
                        }
                        if (index < allWorldbooks.lastIndex) HairlineDivider(insetStart = 16.dp)
                    }
                }
            }

            PrimaryCtaButton(
                text = "保存全部更改",
                onClick = ::saveAll,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showAvatarLightbox && detail != null) {
        val d = detail!!
        CharacterAvatarLightboxDialog(
            container = container,
            characterId = characterId,
            name = name.ifBlank { d.summary.name },
            revision = d.summary.revision,
            hasAvatar = d.summary.hasAvatar,
            onChangeAvatar = { avatarPicker.launch(arrayOf("image/*")) },
            onClearAvatar = {
                scope.launch {
                    when (val r = container.characterFacade.setAvatarBytes(characterId, null)) {
                        is DomainResult.Ok -> {
                            CharacterAvatarCache.invalidate(characterId)
                            detail = r.value
                            statusText = "已恢复默认头像"
                            statusError = false
                        }
                        is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                    }
                }
            },
            onDismiss = { showAvatarLightbox = false },
        )
    }
}

@Composable
private fun ExpressionSpritesCard(characterId: String, store: ExpressionSpriteStore) {
    val palette = StminiThemeTokens.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by store.config.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeError by remember { mutableStateOf(false) }
    var customEmotion by remember { mutableStateOf("") }
    var pendingEmotion by remember { mutableStateOf("neutral") }
    val charSprites = config.spritesFor(characterId)
    val spritePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val emo = pendingEmotion
        if (uri != null && emo.isNotBlank()) {
            scope.launch {
                val bytes = readUriBytesCapped(context, uri, ExpressionSpriteStore.MAX_SPRITE_BYTES)
                if (bytes == null) {
                    notice = "立绘读取失败或超过 12 MiB 上限"; noticeError = true
                } else {
                    val name = uri.lastPathSegment?.substringAfterLast("/") ?: "$emo.png"
                    when (val r = store.saveSprite(characterId, emo, name, bytes)) {
                        is DomainResult.Ok -> { notice = "已保存「${ExpressionCatalog.labelOf(emo)}」立绘"; noticeError = false }
                        is DomainResult.Err -> { notice = r.error.message; noticeError = true }
                    }
                }
            }
        }
    }

    EditorialCard(contentPadding = PaddingValues(14.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable { expanded = !expanded },
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("表情立绘 (Expressions)", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Text(
                    "已配置 " + charSprites.size + " 个表情 · " + config.displayMode.labelZh,
                    style = MaterialTheme.typography.labelSmall, color = palette.tertiary,
                )
            }
            Icon(
                if (expanded) StminiIcons.ChevronUp else StminiIcons.ChevronDown,
                contentDescription = null, tint = palette.tertiary, modifier = Modifier.size(20.dp),
            )
        }
        if (expanded) {
            Spacer(Modifier.height(10.dp))
            notice?.let { StatusBanner(it, isError = noticeError) }
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ExpressionDisplayMode.entries.forEach { mode ->
                    SunkenChip(
                        text = mode.labelZh,
                        selected = config.displayMode == mode,
                        onClick = { scope.launch { store.setDisplayMode(mode) } },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            val allEmotions = (ExpressionCatalog.standardEmotions + charSprites.keys).distinct()
            allEmotions.forEach { emo ->
                val binding = charSprites[emo]
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(ExpressionCatalog.labelOf(emo), style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                        Text(
                            emo + (binding?.let { " · " + it.fileName } ?: " · 未绑定"),
                            style = MaterialTheme.typography.labelSmall, color = palette.tertiary, maxLines = 1,
                        )
                    }
                    SecondaryOutlineButton(
                        text = if (binding == null) "导入" else "更换",
                        onClick = { pendingEmotion = emo; spritePicker.launch(arrayOf("image/*")) },
                    )
                    if (binding != null) {
                        IconButton(onClick = {
                            scope.launch {
                                store.deleteSprite(characterId, emo)
                                notice = "已删除「${ExpressionCatalog.labelOf(emo)}」立绘"; noticeError = false
                            }
                        }) {
                            Icon(StminiIcons.Trash, contentDescription = "删除立绘", tint = palette.danger, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
            HairlineDivider()
            Spacer(Modifier.height(8.dp))
            EditorialTextField(
                customEmotion, { customEmotion = it },
                label = "自定义情绪键（可选）", placeholder = "如 wink、pout",
            )
            Spacer(Modifier.height(6.dp))
            SecondaryOutlineButton("导入自定义情绪立绘", onClick = {
                val key = customEmotion.trim()
                if (key.isEmpty()) { notice = "请输入情绪名称或英文键"; noticeError = true }
                else { pendingEmotion = key; spritePicker.launch(arrayOf("image/*")) }
            })
        }
    }
}

@Composable
private fun EditorialCard(
    verticalArrangementSafePadding: androidx.compose.ui.unit.Dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    com.stmini.app.ui.EditorialCard(
        contentPadding = PaddingValues(verticalArrangementSafePadding),
        content = content,
    )
}
