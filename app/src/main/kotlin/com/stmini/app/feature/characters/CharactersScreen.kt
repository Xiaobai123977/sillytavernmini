package com.stmini.app.feature.characters

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch

@Composable
fun CharactersScreen(
    container: StminiAppContainer,
    onOpenChat: (ChatId) -> Unit,
    onEditCharacter: ((CharacterId) -> Unit)? = null,
    onEditGroup: ((GroupId) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val vm = remember(container) { CharactersViewModel(container) }
    val state by vm.state.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val groups by container.groupFacade.groups.collectAsState()

    var tab by remember { mutableStateOf(0) } // 0 = Characters, 1 = Groups
    var query by remember { mutableStateOf("") }
    var newCharDialog by remember { mutableStateOf(false) }
    var groupDialog by remember { mutableStateOf(false) }
    var formatMenu by remember { mutableStateOf<CharacterId?>(null) }
    var exportTarget by remember { mutableStateOf<Pair<CharacterId, CardContainerFormat>?>(null) }
    var showImportReport by remember { mutableStateOf(false) }
    var pendingDeleteChar by remember { mutableStateOf<CharacterSummary?>(null) }
    var pendingDeleteGroup by remember { mutableStateOf<GroupSummary?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            scope.launch {
                val res = vm.importCard(it)
                if (res is DomainResult.Ok) {
                    statusText = "已导入「${res.value.character.summary.name}」"
                    statusError = false
                    showImportReport = true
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
                    is DomainResult.Ok -> { statusText = "导出完成"; statusError = false }
                    is DomainResult.Err -> { statusText = result.error.message; statusError = true }
                }
            }
        }
    }

    LaunchedEffect(vm) { vm.effects.collect { effect -> if (effect is CharactersEffect.OpenChat) onOpenChat(effect.chatId) } }
    LaunchedEffect(state.error) { state.error?.let { statusText = it; statusError = true } }

    val filteredChars = remember(characters, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) characters else characters.filter {
            it.name.lowercase().contains(q) || it.creator.lowercase().contains(q) || it.tags.any { t -> t.lowercase().contains(q) }
        }
    }
    val filteredGroups = remember(groups, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) groups else groups.filter { it.name.lowercase().contains(q) }
    }

    Column(Modifier.fillMaxSize().background(palette.canvas)) {
        EditorialHeader(
            title = "角色",
            kicker = "卡库与群聊",
            subtitle = "${characters.size} 张角色卡 · ${groups.size} 个群聊",
        )
        Column(
            Modifier.padding(horizontal = 20.dp),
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
            SunkenSegmentedBar(
                items = listOf("角色 (${filteredChars.size})", "群聊 (${filteredGroups.size})"),
                selectedIndex = tab,
                onSelect = { tab = it },
            )
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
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
                    HairlineListRow(
                        title = character.name,
                        subtitle = buildString {
                            if (character.creator.isNotBlank()) append("${character.creator} · ")
                            append("${character.specVersion} · ${character.containerFormat}")
                            if (character.hasEmbeddedWorldbook) append(" · 内置世界书")
                        },
                        meta = character.tags.take(4).joinToString(" / ").ifBlank { null },
                        onClick = { scope.launch { vm.openCharacter(character.id) } },
                    ) {
                        if (onEditCharacter != null) {
                            IconButton(onClick = { onEditCharacter(character.id) }, modifier = Modifier.size(34.dp)) {
                                Icon(StminiIcons.Edit, contentDescription = "编辑", tint = palette.secondary, modifier = Modifier.size(17.dp))
                            }
                        }
                        Box {
                            IconButton(onClick = { formatMenu = character.id }, modifier = Modifier.size(34.dp)) {
                                Icon(StminiIcons.More, contentDescription = "更多", tint = palette.secondary, modifier = Modifier.size(17.dp))
                            }
                            DropdownMenu(formatMenu == character.id, { formatMenu = null }) {
                                DropdownMenuItem(
                                    text = { Text("开始新对话") },
                                    onClick = { formatMenu = null; scope.launch { vm.openCharacter(character.id) } },
                                )
                                if (onEditCharacter != null) {
                                    DropdownMenuItem(
                                        text = { Text("编辑角色卡") },
                                        onClick = { formatMenu = null; onEditCharacter(character.id) },
                                    )
                                }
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
            } else {
                if (filteredGroups.isEmpty()) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                            Text("还没有群聊，点上方「新建群聊」开始。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        }
                    }
                }
                items(filteredGroups, key = { it.id.value }) { group ->
                    HairlineListRow(
                        title = group.name,
                        subtitle = "${group.memberIds.size} 名成员 · 策略 ${group.activationStrategy.name}",
                        onClick = {
                            scope.launch {
                                when (val s = container.chatFacade.createGroupSession(group.id)) {
                                    is DomainResult.Ok -> onOpenChat(s.value.summary.id)
                                    is DomainResult.Err -> { statusText = s.error.message; statusError = true }
                                }
                            }
                        },
                    ) {
                        if (onEditGroup != null) {
                            IconButton(onClick = { onEditGroup(group.id) }, modifier = Modifier.size(34.dp)) {
                                Icon(StminiIcons.Edit, contentDescription = "配置群聊", tint = palette.secondary, modifier = Modifier.size(17.dp))
                            }
                        }
                        IconButton(onClick = { pendingDeleteGroup = group }, modifier = Modifier.size(34.dp)) {
                            Icon(StminiIcons.Trash, contentDescription = "删除群聊", tint = palette.tertiary, modifier = Modifier.size(17.dp))
                        }
                    }
                }
            }
        }
    }

    if (showImportReport && state.importReport != null) {
        AlertDialog(
            onDismissRequest = { showImportReport = false },
            containerColor = palette.surface,
            shape = RoundedCornerShape(20.dp),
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
            shape = RoundedCornerShape(20.dp),
            title = { Text("新建角色", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                EditorialTextField(name, { name = it }, label = "角色名称", placeholder = "例如：阿岚")
            },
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
                            is DomainResult.Err -> { statusText = res.error.message; statusError = true }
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
            shape = RoundedCornerShape(20.dp),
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
                        is DomainResult.Ok -> { statusText = "已删除角色"; statusError = false }
                        is DomainResult.Err -> { statusText = r.error.message; statusError = true }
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
                        is DomainResult.Ok -> { statusText = "已删除群聊"; statusError = false }
                        is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                    }
                }
            },
            onDismiss = { pendingDeleteGroup = null },
        )
    }
}
