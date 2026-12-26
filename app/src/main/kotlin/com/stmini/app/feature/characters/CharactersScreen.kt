package com.stmini.app.feature.characters

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private const val MAX_AVATAR_PICK_BYTES = 32 * 1024 * 1024

internal suspend fun readUriBytesCapped(
    context: android.content.Context,
    uri: android.net.Uri,
    maxBytes: Int = MAX_AVATAR_PICK_BYTES,
): ByteArray? = withContext(Dispatchers.IO) {
    runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > maxBytes) return@use null
                out.write(buf, 0, n)
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        }
    }.getOrNull()
}

@Composable
fun CharactersScreen(
    container: StminiAppContainer,
    onOpenChat: (ChatId) -> Unit,
    onEditCharacter: ((CharacterId) -> Unit)? = null,
    onEditGroup: ((GroupId) -> Unit)? = null,
    embedded: Boolean = false,
    externalStatus: ((String, Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val vm = remember(container) { CharactersViewModel(container) }
    val state by vm.state.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val groups by container.groupFacade.groups.collectAsState()
    val sessions by container.chatFacade.sessions.collectAsState()

    var tab by remember { mutableStateOf(0) } // 0 = Characters, 1 = Groups
    var query by remember { mutableStateOf("") }
    var newCharDialog by remember { mutableStateOf(false) }
    var groupDialog by remember { mutableStateOf(false) }
    var formatMenu by remember { mutableStateOf<CharacterId?>(null) }
    var exportTarget by remember { mutableStateOf<Pair<CharacterId, CardContainerFormat>?>(null) }
    var showImportReport by remember { mutableStateOf(false) }
    var pendingDeleteChar by remember { mutableStateOf<CharacterSummary?>(null) }
    var pendingDeleteGroup by remember { mutableStateOf<GroupSummary?>(null) }
    var avatarLightboxTarget by remember { mutableStateOf<CharacterSummary?>(null) }
    var avatarPickTarget by remember { mutableStateOf<CharacterId?>(null) }
    var historyCharTarget by remember { mutableStateOf<CharacterSummary?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var showTagManager by remember { mutableStateOf(false) }
    var showBulkEditDialog by remember { mutableStateOf(false) }
    var showDataMaid by remember { mutableStateOf(false) }

    fun notify(msg: String, isErr: Boolean) {
        if (externalStatus != null) externalStatus(msg, isErr)
        else { statusText = msg; statusError = isErr }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            scope.launch {
                val res = vm.importCard(it)
                if (res is DomainResult.Ok) {
                    notify("已导入「${res.value.character.summary.name}」", false)
                    showImportReport = true
                }
            }
        }
    }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val cid = avatarPickTarget
        avatarPickTarget = null
        if (uri != null && cid != null) {
            scope.launch {
                val bytes = readUriBytesCapped(context, uri)
                if (bytes == null) {
                    notify("头像读取失败或超过 32 MiB 上限", true)
                    return@launch
                }
                when (val r = container.characterFacade.setAvatarBytes(cid, bytes)) {
                    is DomainResult.Ok -> {
                        CharacterAvatarCache.invalidate(cid)
                        avatarLightboxTarget = r.value.summary
                        notify("头像已更新", false)
                    }
                    is DomainResult.Err -> notify(r.error.message, true)
                }
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val target = exportTarget
        exportTarget = null
        if (uri != null && target != null) {
            scope.launch {
                when (val result = vm.exportCard(target.first, target.second, uri)) {
                    is DomainResult.Ok -> notify("导出完成", false)
                    is DomainResult.Err -> notify(result.error.message, true)
                }
            }
        }
    }

    LaunchedEffect(vm) { vm.effects.collect { effect -> if (effect is CharactersEffect.OpenChat) onOpenChat(effect.chatId) } }
    LaunchedEffect(state.error) { state.error?.let { notify(it, true) } }

    val tagState by container.tagStore.state.collectAsState()
    val filterQuery = state.filterQuery

    val filteredChars = remember(characters, query, filterQuery, tagState) {
        val assets = characters.map { vm.toFilterAsset(it) }
        val matched = container.tagAndDataMaidService.filterAssets(
            assets,
            filterQuery.copy(searchText = query),
            tagState,
        )
        val ids = matched.map { it.id }.toSet()
        characters.filter { it.id.value in ids }
    }
    val filteredGroups = remember(groups, query, filterQuery, tagState) {
        val assets = groups.map { g ->
            com.stmini.core.engine.facade.TagFilterAsset(
                kind = AssetTargetKind.GROUP,
                id = g.id.value,
                name = g.name,
                updatedAtEpochMs = g.updatedAtEpochMs,
            )
        }
        val matched = container.tagAndDataMaidService.filterAssets(
            assets,
            filterQuery.copy(searchText = query),
            tagState,
        )
        val ids = matched.map { it.id }.toSet()
        groups.filter { it.id.value in ids }
    }
    val characterMap = remember(characters) { characters.associateBy { it.id } }

    Column(Modifier.fillMaxSize().background(palette.canvas)) {
        if (!embedded) {
            EditorialHeader(
                title = "角色",
                kicker = "卡库与群聊",
                subtitle = "${characters.size} 张角色卡 · ${groups.size} 个群聊",
            )
        }
        Column(
            Modifier.padding(horizontal = 20.dp, vertical = if (embedded) 10.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EditorialTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索角色、作者、标签或群聊…",
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PrimaryCtaButton(
                    text = "导入角色卡",
                    onClick = { importLauncher.launch(arrayOf("image/png", "application/zip", "application/json", "*/*")) },
                )
                SecondaryOutlineButton("新建角色", onClick = { newCharDialog = true })
                SecondaryOutlineButton("新建群聊", onClick = { groupDialog = true })
            }
            // Batch 7B：标签/文件夹过滤栏与批量编辑入口
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SunkenChip("标签与文件夹", selected = false, onClick = { showTagManager = true })
                SunkenChip("批量编辑", selected = state.bulkEditMode, onClick = {
                    if (state.bulkEditMode) vm.exitBulkEditMode() else vm.enterBulkEditMode()
                })
                // 包含标签筛选
                tagState.tags.filter { !it.isFolder }.take(6).forEach { tag ->
                    val included = tag.id in filterQuery.includedTagIds
                    val excluded = tag.id in filterQuery.excludedTagIds
                    SunkenChip(
                        text = when {
                            included -> "✓ ${tag.name}"
                            excluded -> "✗ ${tag.name}"
                            else -> tag.name
                        },
                        selected = included || excluded,
                        onClick = {
                            vm.updateFilterQuery { q ->
                                when {
                                    included -> q.copy(includedTagIds = q.includedTagIds - tag.id)
                                    excluded -> q.copy(excludedTagIds = q.excludedTagIds - tag.id, includedTagIds = q.includedTagIds + tag.id)
                                    else -> q.copy(includedTagIds = q.includedTagIds + tag.id)
                                }
                            }
                        },
                    )
                }
                // 文件夹筛选
                tagState.tags.filter { it.isFolder }.take(6).forEach { folder ->
                    val active = filterQuery.folderTagId == folder.id
                    SunkenChip("📁 ${folder.name}", selected = active, onClick = {
                        vm.updateFilterQuery { q -> q.copy(folderTagId = if (active) null else folder.id) }
                    })
                }
                // 匹配模式切换
                if (filterQuery.includedTagIds.size > 1) {
                    SunkenChip(
                        text = if (filterQuery.matchMode == TagFilterMatchMode.ALL) "全部包含" else "任一包含",
                        selected = true,
                        onClick = {
                            vm.updateFilterQuery { q ->
                                q.copy(matchMode = if (q.matchMode == TagFilterMatchMode.ALL) TagFilterMatchMode.ANY else TagFilterMatchMode.ALL)
                            }
                        },
                    )
                }
                // 排序切换
                SunkenChip(
                    text = when (filterQuery.sortOrder) {
                        AssetSortOrder.RECENT -> "最近更新"
                        AssetSortOrder.NAME_ASC -> "名称 A→Z"
                        AssetSortOrder.NAME_DESC -> "名称 Z→A"
                    },
                    selected = filterQuery.sortOrder != AssetSortOrder.RECENT,
                    onClick = {
                        vm.updateFilterQuery { q ->
                            q.copy(sortOrder = when (q.sortOrder) {
                                AssetSortOrder.RECENT -> AssetSortOrder.NAME_ASC
                                AssetSortOrder.NAME_ASC -> AssetSortOrder.NAME_DESC
                                AssetSortOrder.NAME_DESC -> AssetSortOrder.RECENT
                            })
                        }
                    },
                )
                if (filterQuery.includedTagIds.isNotEmpty() || filterQuery.excludedTagIds.isNotEmpty() || filterQuery.folderTagId != null) {
                    SunkenChip("清除筛选", selected = false, onClick = { vm.updateFilterQuery { AssetFilterQuery(searchText = "", sortOrder = it.sortOrder) } })
                }
            }
            // 批量编辑工具栏
            if (state.bulkEditMode) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("已选 ${state.selectedIds.size} 项", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    TextButton(onClick = {
                        val allIds = if (tab == 0) filteredChars.map { it.id.value } else filteredGroups.map { it.id.value }
                        vm.selectAll(allIds)
                    }) { Text("全选", color = palette.secondary) }
                    TextButton(onClick = { vm.clearSelection() }) { Text("清空", color = palette.secondary) }
                    TextButton(onClick = { if (state.selectedIds.isNotEmpty()) showBulkEditDialog = true }) {
                        Text("批量操作", color = palette.ink, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            SunkenSegmentedBar(
                items = listOf("角色 (${filteredChars.size})", "群聊 (${filteredGroups.size})"),
                selectedIndex = tab,
                onSelect = { tab = it },
            )
            if (!embedded) {
                statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            }
            state.importReport?.let {
                Text(
                    "查看上次导入能力与提示",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.secondary,
                    modifier = Modifier.clickable { showImportReport = true }.padding(vertical = 2.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        HairlineDivider()

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp),
        ) {
            if (tab == 0) {
                if (filteredChars.isEmpty()) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                            Text("还没有角色卡，试试导入或新建一张吧。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        }
                    }
                }
                items(filteredChars, key = { it.id.value }) { character ->
                    val charSessionCount = sessions.count { it.characterId == character.id }
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (state.bulkEditMode) vm.toggleSelected(character.id.value)
                                    else scope.launch { vm.openOrResumeCharacter(character.id) }
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (state.bulkEditMode) {
                                Checkbox(
                                    checked = character.id.value in state.selectedIds,
                                    onCheckedChange = { vm.toggleSelected(character.id.value) },
                                )
                            }
                            CharacterAvatar(
                                container = container,
                                characterId = character.id,
                                name = character.name,
                                revision = character.revision,
                                hasAvatar = character.hasAvatar,
                                width = 56.dp,
                                height = 68.dp,
                                shape = StminiShapes.Medium,
                                targetPx = 280,
                                onClick = { avatarLightboxTarget = character },
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = character.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = buildString {
                                        if (character.creator.isNotBlank()) append("${character.creator} · ")
                                        append("${character.specVersion} · ${character.containerFormat}")
                                        if (character.hasEmbeddedWorldbook) append(" · 世界书")
                                        if (charSessionCount > 0) append(" · ${charSessionCount}段对话")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.secondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val meta = character.tags.take(4).joinToString(" / ")
                                if (meta.isNotBlank()) {
                                    Text(
                                        text = meta,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.tertiary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (onEditCharacter != null) {
                                    IconButton(onClick = { onEditCharacter(character.id) }, modifier = Modifier.size(34.dp)) {
                                        Icon(StminiIcons.Edit, contentDescription = "编辑", tint = palette.secondary, modifier = Modifier.size(17.dp))
                                    }
                                }
                                Box {
                                    IconButton(onClick = { formatMenu = character.id }, modifier = Modifier.size(34.dp)) {
                                        Icon(StminiIcons.More, contentDescription = "更多", tint = palette.secondary, modifier = Modifier.size(17.dp))
                                    }
                                    DropdownMenu(
                                        expanded = formatMenu == character.id,
                                        onDismissRequest = { formatMenu = null },
                                        containerColor = palette.surface,
                                        shape = StminiShapes.Medium,
                                        border = BorderStroke(1.dp, palette.hairline),
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(if (charSessionCount > 0) "继续最近对话" else "开始对话") },
                                            onClick = { formatMenu = null; scope.launch { vm.openOrResumeCharacter(character.id) } },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("新开一段对话") },
                                            onClick = { formatMenu = null; scope.launch { vm.openCharacter(character.id) } },
                                        )
                                        if (charSessionCount > 0) {
                                            DropdownMenuItem(
                                                text = { Text("历史会话列表 ($charSessionCount)") },
                                                onClick = { formatMenu = null; historyCharTarget = character },
                                            )
                                        }
                                        if (onEditCharacter != null) {
                                            DropdownMenuItem(
                                                text = { Text("编辑角色卡") },
                                                onClick = { formatMenu = null; onEditCharacter(character.id) },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text("更换头像") },
                                            onClick = {
                                                formatMenu = null
                                                avatarPickTarget = character.id
                                                avatarPicker.launch(arrayOf("image/*"))
                                            },
                                        )
                                        listOf(CardContainerFormat.PNG, CardContainerFormat.CHARX, CardContainerFormat.BYAF, CardContainerFormat.JSON).forEach { format ->
                                            DropdownMenuItem(
                                                text = { Text("导出 ${format.name}") },
                                                onClick = {
                                                    formatMenu = null
                                                    exportTarget = character.id to format
                                                    val ext = when (format) {
                                                        CardContainerFormat.PNG -> "png"
                                                        CardContainerFormat.CHARX -> "charx"
                                                        CardContainerFormat.BYAF -> "byaf"
                                                        CardContainerFormat.JSON -> "json"
                                                    }
                                                    exportLauncher.launch("${character.name}.$ext")
                                                },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text("删除角色", color = palette.danger) },
                                            onClick = { formatMenu = null; pendingDeleteChar = character },
                                        )
                                    }
                                }
                            }
                        }
                        HairlineDivider(insetStart = 68.dp)
                    }
                }
            } else {
                if (filteredGroups.isEmpty()) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                            Text("还没有群聊，点上方「新建群聊」开始。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        }
                    }
                }
                items(filteredGroups, key = { it.id.value }) { group ->
                    val firstMember = group.memberIds.firstOrNull()?.let { characterMap[it] }
                    val groupSessionCount = sessions.count { it.groupId == group.id }
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (state.bulkEditMode) vm.toggleSelected(group.id.value)
                                    else scope.launch { vm.openOrResumeGroup(group.id) }
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (state.bulkEditMode) {
                                Checkbox(
                                    checked = group.id.value in state.selectedIds,
                                    onCheckedChange = { vm.toggleSelected(group.id.value) },
                                )
                            }
                            CharacterAvatar(
                                container = container,
                                characterId = firstMember?.id,
                                name = group.name,
                                revision = firstMember?.revision ?: 0L,
                                hasAvatar = firstMember?.hasAvatar ?: false,
                                width = 52.dp,
                                height = 52.dp,
                                shape = StminiShapes.Medium,
                                targetPx = 220,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(group.name, style = MaterialTheme.typography.titleMedium, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${group.memberIds.size} 名成员 · ${group.activationStrategy.labelZh()}${if (groupSessionCount > 0) " · ${groupSessionCount}段对话" else ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.secondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (onEditGroup != null) {
                                IconButton(onClick = { onEditGroup(group.id) }, modifier = Modifier.size(34.dp)) {
                                    Icon(StminiIcons.Edit, contentDescription = "配置群聊", tint = palette.secondary, modifier = Modifier.size(17.dp))
                                }
                            }
                            IconButton(onClick = { pendingDeleteGroup = group }, modifier = Modifier.size(34.dp)) {
                                Icon(StminiIcons.Trash, contentDescription = "删除群聊", tint = palette.tertiary, modifier = Modifier.size(17.dp))
                            }
                        }
                        HairlineDivider(insetStart = 64.dp)
                    }
                }
            }
        }
    }

    avatarLightboxTarget?.let { target ->
        CharacterAvatarLightboxDialog(
            container = container,
            characterId = target.id,
            name = target.name,
            revision = target.revision,
            hasAvatar = target.hasAvatar,
            onChangeAvatar = {
                avatarPickTarget = target.id
                avatarPicker.launch(arrayOf("image/*"))
            },
            onClearAvatar = {
                scope.launch {
                    when (val r = container.characterFacade.setAvatarBytes(target.id, null)) {
                        is DomainResult.Ok -> {
                            CharacterAvatarCache.invalidate(target.id)
                            avatarLightboxTarget = r.value.summary
                            notify("已恢复默认头像", false)
                        }
                        is DomainResult.Err -> notify(r.error.message, true)
                    }
                }
            },
            onDismiss = { avatarLightboxTarget = null },
        )
    }

    historyCharTarget?.let { target ->
        val charSessions = sessions.filter { it.characterId == target.id }
        AlertDialog(
            onDismissRequest = { historyCharTarget = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("${target.name} · 历史会话", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    charSessions.forEach { s ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    historyCharTarget = null
                                    onOpenChat(s.id)
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(s.title.ifBlank { target.name }, style = MaterialTheme.typography.bodyMedium, color = palette.ink, maxLines = 1)
                                Text(
                                    s.lastMessagePreview.ifBlank { "${s.messageCount} 条消息" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.tertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text("${s.messageCount}条", style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                        }
                        HairlineDivider()
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val cid = target.id
                    historyCharTarget = null
                    scope.launch { vm.openCharacter(cid) }
                }) { Text("新开对话", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { historyCharTarget = null }) { Text("关闭", color = palette.secondary) }
            },
        )
    }

    if (showImportReport && state.importReport != null) {
        AlertDialog(
            onDismissRequest = { showImportReport = false },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("角色卡导入说明", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Text(
                    state.importReport.orEmpty(),
                    Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.secondary,
                )
            },
            confirmButton = {
                TextButton(onClick = { showImportReport = false }) { Text("知道了", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
        )
    }

    if (newCharDialog) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { newCharDialog = false },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("新建角色", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = { EditorialTextField(name, { name = it }, label = "角色名称", placeholder = "例如：阿岚") },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isBlank()) return@TextButton
                    scope.launch {
                        when (val res = container.characterFacade.createCharacter(name.trim())) {
                            is DomainResult.Ok -> {
                                newCharDialog = false
                                vm.refreshCharacters()
                                if (onEditCharacter != null) onEditCharacter(res.value.summary.id)
                            }
                            is DomainResult.Err -> notify(res.error.message, true)
                        }
                    }
                }) { Text("创建", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { newCharDialog = false }) { Text("取消", color = palette.secondary) }
            },
        )
    }

    if (groupDialog) {
        var name by remember { mutableStateOf("") }
        val selected = remember { mutableStateListOf<CharacterId>() }
        var strategy by remember { mutableStateOf(GroupActivationStrategy.NATURAL) }
        AlertDialog(
            onDismissRequest = { groupDialog = false },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("新建群聊", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(
                    Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EditorialTextField(name, { name = it }, label = "群聊名称")
                    Text("发言策略", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    SunkenSegmentedBar(
                        items = GroupActivationStrategy.entries.map { it.name },
                        selectedIndex = strategy.ordinal,
                        onSelect = { strategy = GroupActivationStrategy.entries[it] },
                    )
                    Text("选择成员", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    characters.forEach { ch ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (ch.id in selected) selected.remove(ch.id) else selected.add(ch.id)
                            }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = ch.id in selected, onCheckedChange = { if (it) selected.add(ch.id) else selected.remove(ch.id) })
                            Text(ch.name, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val result = vm.createGroup(name, selected.toList(), strategy)
                        if (result is DomainResult.Ok) groupDialog = false
                    }
                }) { Text("创建并开聊", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { groupDialog = false }) { Text("取消", color = palette.secondary) }
            },
        )
    }

    pendingDeleteChar?.let { target ->
        ConfirmDeleteDialog(
            title = "删除角色「${target.name}」？",
            message = "将移除该角色卡及其世界书绑定引用。",
            onConfirm = {
                pendingDeleteChar = null
                scope.launch {
                    when (val r = vm.deleteCharacter(target.id)) {
                        is DomainResult.Ok -> {
                            CharacterAvatarCache.invalidate(target.id)
                            notify("已删除角色", false)
                        }
                        is DomainResult.Err -> notify(r.error.message, true)
                    }
                }
            },
            onDismiss = { pendingDeleteChar = null },
        )
    }

    pendingDeleteGroup?.let { target ->
        ConfirmDeleteDialog(
            title = "删除群聊「${target.name}」？",
            message = "将删除该群聊配置（不会删除角色卡）。",
            onConfirm = {
                pendingDeleteGroup = null
                scope.launch {
                    when (val r = container.groupFacade.deleteGroup(target.id)) {
                        is DomainResult.Ok -> notify("已删除群聊", false)
                        is DomainResult.Err -> notify(r.error.message, true)
                    }
                }
            },
            onDismiss = { pendingDeleteGroup = null },
        )
    }

    if (showTagManager) {
        com.stmini.app.feature.resources.TagManagerDialog(
            tagStore = container.tagStore,
            onDismiss = { showTagManager = false },
            onNotify = ::notify,
        )
    }

    if (showBulkEditDialog) {
        com.stmini.app.feature.resources.BulkEditDialog(
            tagStore = container.tagStore,
            targetLabel = "资产",
            selectedCount = state.selectedIds.size,
            onAddTag = { tagId -> vm.bulkAddTag(state.selectedIds, tagId) },
            onRemoveTag = { tagId -> vm.bulkRemoveTag(state.selectedIds, tagId) },
            onSetFolder = { folderId -> vm.bulkSetFolder(state.selectedIds, folderId) },
            onDelete = {
                val charIds = state.selectedIds.filter { id -> characters.any { it.id.value == id } }
                val groupIds = state.selectedIds.filter { id -> groups.any { it.id.value == id } }
                val charResult = if (charIds.isNotEmpty()) vm.bulkDeleteCharacters(charIds) else null
                val groupResult = if (groupIds.isNotEmpty()) {
                    container.tagAndDataMaidService.bulkDeleteGroups(groupIds) { id ->
                        container.groupFacade.deleteGroup(GroupId(id))
                    }
                } else null
                val failed = listOfNotNull(charResult, groupResult).flatMap { it.failedIds }
                val processed = listOfNotNull(charResult, groupResult).sumOf { it.processedCount }
                BulkEditResult(processed, failed, if (failed.isNotEmpty()) listOf("部分资产删除失败") else emptyList())
            },
            onDismiss = {
                showBulkEditDialog = false
                vm.exitBulkEditMode()
            },
            onNotify = ::notify,
        )
    }

    if (showDataMaid) {
        com.stmini.app.feature.resources.DataMaidDialog(
            dataMaid = container.dataMaidScanner,
            onDismiss = { showDataMaid = false },
            onNotify = ::notify,
        )
    }
}
