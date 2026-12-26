package com.stmini.app.feature.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.engine.facade.ChatFacadeImpl
import com.stmini.app.feature.characters.CharactersViewModel
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun formatRelativeTime(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    val now = System.currentTimeMillis()
    val diff = (now - epochMs).coerceAtLeast(0L)
    val minute = 60_000L
    val hour = 60 * minute
    val day = 24 * hour
    return when {
        diff < minute -> "刚刚"
        diff < hour -> "${diff / minute}分钟前"
        diff < day -> "${diff / hour}小时前"
        diff < 7 * day -> "${diff / day}天前"
        else -> SimpleDateFormat("MM/dd", Locale.getDefault()).format(Date(epochMs))
    }
}

@Composable
fun ChatsListScreen(
    container: StminiAppContainer,
    onOpenChat: (ChatId) -> Unit,
    onOpenResources: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val sessions by container.chatFacade.sessions.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val groups by container.groupFacade.groups.collectAsState()
    var pinnedIds by remember { mutableStateOf<Set<ChatId>>(emptySet()) }
    LaunchedEffect(sessions) {
        pinnedIds = (container.chatFacade as? ChatFacadeImpl)?.pinnedChatIds().orEmpty()
    }
    val charVm = remember(container) { CharactersViewModel(container) }

    val characterMap = remember(characters) { characters.associateBy { it.id } }
    val groupMap = remember(groups) { groups.associateBy { it.id } }

    var query by remember { mutableStateOf("") }
    var showNewChatDialog by remember { mutableStateOf(false) }
    var menuTarget by remember { mutableStateOf<ChatId?>(null) }
    var deleteTarget by remember { mutableStateOf<ChatSessionSummary?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            scope.launch {
                when (val res = charVm.importCard(it)) {
                    is DomainResult.Ok -> {
                        statusText = "已导入角色「${res.value.character.summary.name}」"
                        statusError = false
                    }
                    is DomainResult.Err -> {
                        statusText = res.error.message
                        statusError = true
                    }
                }
            }
        }
    }

    val filtered = remember(sessions, query, characterMap, groupMap, pinnedIds) {
        val q = query.trim().lowercase()
        val base = if (q.isEmpty()) sessions else sessions.filter { s ->
            val charName = s.characterId?.let { characterMap[it]?.name }.orEmpty()
            val groupName = s.groupId?.let { groupMap[it]?.name }.orEmpty()
            s.title.lowercase().contains(q) ||
                charName.lowercase().contains(q) ||
                groupName.lowercase().contains(q) ||
                s.lastMessagePreview.lowercase().contains(q)
        }
        base.sortedWith(compareByDescending<ChatSessionSummary> { it.id in pinnedIds }.thenByDescending { it.updatedAtEpochMs })
    }

    Column(Modifier.fillMaxSize().background(palette.canvas).statusBarsPadding()) {
        EditorialHeader(
            title = "聊天",
            subtitle = if (sessions.isEmpty()) "暖纸书页，待你落笔" else "${sessions.size} 段进行中的对话",
            trailing = {
                SecondaryOutlineButton(
                    text = "导入",
                    onClick = { importLauncher.launch(arrayOf("image/png", "application/zip", "application/json", "*/*")) },
                )
                IconButton(
                    onClick = { showNewChatDialog = true },
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(StminiIcons.Plus, contentDescription = "发起新对话", tint = palette.ink, modifier = Modifier.size(20.dp))
                }
            },
        )
        Column(
            Modifier.padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (sessions.isNotEmpty() || query.isNotEmpty()) {
                EditorialTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索对话、角色或消息摘要…",
                )
            }
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
        }
        Spacer(Modifier.height(6.dp))
        HairlineDivider()

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp),
        ) {
            if (filtered.isEmpty()) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 64.dp),
                        horizontalAlignment = Alignment.Start,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            if (sessions.isEmpty()) "开始一段新对话" else "没有匹配的对话",
                            style = MaterialTheme.typography.headlineSmall,
                            color = palette.ink,
                        )
                        Text(
                            if (sessions.isEmpty()) "从已有角色或群聊发起对话，或导入一张角色卡开始书写。"
                            else "换个关键词试试，或直接新建一段对话。",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.secondary,
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PrimaryCtaButton("发起新对话", onClick = { showNewChatDialog = true })
                            SecondaryOutlineButton(
                                text = "导入角色卡",
                                onClick = { importLauncher.launch(arrayOf("image/png", "application/zip", "application/json", "*/*")) },
                            )
                        }
                    }
                }
            }

            items(filtered, key = { it.id.value }) { session ->
                val character = session.characterId?.let { characterMap[it] }
                val group = session.groupId?.let { groupMap[it] }
                val firstMember = group?.memberIds?.firstOrNull()?.let { characterMap[it] }
                val avatarOwner = character ?: firstMember
                val ownerName = group?.name ?: character?.name ?: session.title
                val preview = session.lastMessagePreview.ifBlank { "点击开始对话" }
                val relTime = formatRelativeTime(session.updatedAtEpochMs)

                Column(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenChat(session.id) }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CharacterAvatar(
                            container = container,
                            characterId = avatarOwner?.id,
                            name = ownerName,
                            revision = avatarOwner?.revision ?: 0L,
                            hasAvatar = avatarOwner?.hasAvatar ?: false,
                            size = 52.dp,
                            shape = StminiShapes.Medium,
                            targetPx = 220,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (session.id in pinnedIds) {
                                    Text(
                                        "置顶",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.clay,
                                        modifier = Modifier.background(palette.clay.copy(alpha = 0.12f), StminiShapes.Pill).padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                                Text(
                                    text = session.title.ifBlank { ownerName },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (relTime.isNotBlank()) {
                                    Text(
                                        text = relTime,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.tertiary,
                                    )
                                }
                            }
                            Text(
                                text = preview,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (session.lastMessagePreview.isBlank()) palette.tertiary else palette.secondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    if (group != null) append("群聊 · ${group.name}")
                                    else if (character != null) append(character.name)
                                    else append("对话")
                                    append(" · ${session.messageCount} 条消息")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box {
                            IconButton(
                                onClick = { menuTarget = session.id },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(StminiIcons.More, contentDescription = "操作", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                            }
                            DropdownMenu(
                                expanded = menuTarget == session.id,
                                onDismissRequest = { menuTarget = null },
                                containerColor = palette.surface,
                                shape = StminiShapes.Medium,
                                border = BorderStroke(1.dp, palette.hairline),
                            ) {
                                DropdownMenuItem(
                                    text = { Text("继续对话") },
                                    onClick = { menuTarget = null; onOpenChat(session.id) },
                                )
                                DropdownMenuItem(
                                    text = { Text(if (session.id in pinnedIds) "取消置顶" else "置顶会话") },
                                    onClick = {
                                        menuTarget = null
                                        scope.launch {
                                            val nextPinned = session.id !in pinnedIds
                                            val facade = container.chatFacade as? ChatFacadeImpl
                                            if (facade != null) {
                                                val r = facade.setChatPinned(session.id, nextPinned)
                                                if (r is DomainResult.Err) { statusText = r.error.message; statusError = true }
                                                pinnedIds = facade.pinnedChatIds()
                                            }
                                        }
                                    },
                                )
                                if (session.characterId != null || session.groupId != null) {
                                    DropdownMenuItem(
                                        text = { Text("以此为模板新建") },
                                        onClick = {
                                            menuTarget = null
                                            scope.launch {
                                                val facade = container.chatFacade as? ChatFacadeImpl
                                                val res = facade?.createChatFromTemplate(session.id)
                                                when (res) {
                                                    is DomainResult.Ok -> onOpenChat(res.value.summary.id)
                                                    is DomainResult.Err -> { statusText = res.error.message; statusError = true }
                                                    null -> Unit
                                                }
                                            }
                                        },
                                    )
                                }
                                if (session.characterId != null || session.groupId != null) {
                                    DropdownMenuItem(
                                        text = { Text("新开一段对话") },
                                        onClick = {
                                            menuTarget = null
                                            scope.launch {
                                                val res = if (session.characterId != null) {
                                                    container.chatFacade.createSession(session.characterId!!)
                                                } else {
                                                    container.chatFacade.createGroupSession(session.groupId!!)
                                                }
                                                when (res) {
                                                    is DomainResult.Ok -> onOpenChat(res.value.summary.id)
                                                    is DomainResult.Err -> { statusText = res.error.message; statusError = true }
                                                }
                                            }
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("删除对话", color = palette.danger) },
                                    onClick = { menuTarget = null; deleteTarget = session },
                                )
                            }
                        }
                    }
                    HairlineDivider(insetStart = 64.dp)
                }
            }
        }
    }

    if (showNewChatDialog) {
        var tab by remember { mutableStateOf(0) }
        AlertDialog(
            onDismissRequest = { showNewChatDialog = false },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("发起新对话", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SunkenSegmentedBar(
                        items = listOf("角色 (${characters.size})", "群聊 (${groups.size})"),
                        selectedIndex = tab,
                        onSelect = { tab = it },
                    )
                    if (tab == 0) {
                        if (characters.isEmpty()) {
                            Text("还没有角色卡，请先导入或去资源页新建。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        }
                        characters.forEach { ch ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showNewChatDialog = false
                                        scope.launch {
                                            when (val r = container.chatFacade.createSession(ch.id)) {
                                                is DomainResult.Ok -> onOpenChat(r.value.summary.id)
                                                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                            }
                                        }
                                    }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CharacterAvatar(
                                    container = container,
                                    characterId = ch.id,
                                    name = ch.name,
                                    revision = ch.revision,
                                    hasAvatar = ch.hasAvatar,
                                    size = 40.dp,
                                    shape = StminiShapes.Medium,
                                    targetPx = 160,
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(ch.name, style = MaterialTheme.typography.bodyLarge, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${ch.specVersion.name} · ${ch.containerFormat.name}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                                }
                            }
                        }
                    } else {
                        if (groups.isEmpty()) {
                            Text("还没有群聊，请先前往资源页新建群聊。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        }
                        groups.forEach { g ->
                            val first = g.memberIds.firstOrNull()?.let { characterMap[it] }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showNewChatDialog = false
                                        scope.launch {
                                            when (val r = container.chatFacade.createGroupSession(g.id)) {
                                                is DomainResult.Ok -> onOpenChat(r.value.summary.id)
                                                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                                            }
                                        }
                                    }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CharacterAvatar(
                                    container = container,
                                    characterId = first?.id,
                                    name = g.name,
                                    revision = first?.revision ?: 0L,
                                    hasAvatar = first?.hasAvatar ?: false,
                                    size = 40.dp,
                                    shape = StminiShapes.Medium,
                                    targetPx = 160,
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(g.name, style = MaterialTheme.typography.bodyLarge, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${g.memberIds.size} 名成员 · ${g.activationStrategy.labelZh()}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (onOpenResources != null && characters.isEmpty()) {
                    TextButton(onClick = { showNewChatDialog = false; onOpenResources() }) {
                        Text("去管理资源", color = palette.ink, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    TextButton(onClick = { showNewChatDialog = false }) {
                        Text("关闭", color = palette.secondary)
                    }
                }
            },
        )
    }

    deleteTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "删除对话「${target.title.ifBlank { target.id.value }}」？",
            message = "将删除该会话的消息与记忆检查点，无法撤销。",
            onConfirm = {
                val id = target.id
                deleteTarget = null
                scope.launch {
                    when (val r = container.chatFacade.deleteSession(id)) {
                        is DomainResult.Ok -> { statusText = "已删除对话"; statusError = false }
                        is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                    }
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }
}
