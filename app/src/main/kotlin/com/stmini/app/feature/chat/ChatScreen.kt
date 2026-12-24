package com.stmini.app.feature.chat

import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.app.webview.WebViewRenderRequest
import com.stmini.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.UUID

private data class QuickReplyChipItem(
    val setName: String,
    val label: String,
    val message: String,
    val title: String,
    val disableSend: Boolean,
    val injectInput: Boolean,
    val placeBeforeInput: Boolean,
)

@Composable
fun ChatScreen(container: StminiAppContainer, onSwitchToCharacters: (() -> Unit)? = null) {
    val active by container.chatFacade.activeSession.collectAsState()
    val sessions by container.chatFacade.sessions.collectAsState()
    val targetId = active?.summary?.id ?: sessions.firstOrNull()?.id
    if (targetId != null) {
        ChatRoomScreen(
            container = container,
            chatId = targetId,
            onBack = { onSwitchToCharacters?.invoke() },
            onOpenChat = { },
        )
    } else {
        ChatsListScreen(
            container = container,
            onOpenChat = { },
            onOpenResources = onSwitchToCharacters,
        )
    }
}

@Composable
fun ChatRoomScreen(
    container: StminiAppContainer,
    chatId: ChatId,
    onBack: () -> Unit,
    onOpenChat: (ChatId) -> Unit,
    onEditCharacter: ((CharacterId) -> Unit)? = null,
    onEditGroup: ((GroupId) -> Unit)? = null,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val vm = remember(container) { ChatViewModel(container) }
    val vmState by vm.state.collectAsState()
    val sessions by container.chatFacade.sessions.collectAsState()
    val active by container.chatFacade.activeSession.collectAsState()
    val stream by container.chatFacade.streamState.collectAsState()
    val speechState by container.speechFacade.playbackState.collectAsState()
    val imageConfig by container.imageGenFacade.config.collectAsState()
    val floorImagesMap by container.imageGenFacade.floorImages.collectAsState()
    val quickReplySummaries by container.resourceFacade.quickReplySets.collectAsState()
    val groups by container.groupFacade.groups.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()

    val pickAttachment = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val source = com.stmini.app.platform.SafByteSource(context.contentResolver, uri, 64L * 1024L * 1024L)
            vm.prepareAttachment(source, source.prepareDisplayName(), context.contentResolver.getType(uri))
        }
    }
    var pendingSaveImage by remember { mutableStateOf<FloorImageRecord?>(null) }
    var bannerText by remember { mutableStateOf<String?>(null) }
    var bannerError by remember { mutableStateOf(false) }

    val saveImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val record = pendingSaveImage
        pendingSaveImage = null
        val mediaId = record?.mediaId
        if (uri != null && !mediaId.isNullOrBlank()) {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    (container.mediaAttachmentStore.get(mediaId) as? DomainResult.Ok)?.value
                }
                if (bytes == null) {
                    bannerText = "图片文件不存在"; bannerError = true
                } else {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching { context.contentResolver.openOutputStream(uri, "w")?.use { it.write(bytes) } }.isSuccess
                    }
                    bannerText = if (saved) "已保存到系统文件" else "保存失败"
                    bannerError = !saved
                }
            }
        }
    }

    val generation by container.webViewHostCoordinator.hostGeneration.collectAsState()
    val hostStatus by container.webViewHostCoordinator.status.collectAsState()
    val host = remember(context, container, generation) { container.createWebViewHost(context, generation) }

    // Draft persistence bound strictly to route chatId
    var input by remember(chatId) { mutableStateOf(ChatDraftStore.get(chatId)) }
    LaunchedEffect(chatId, input) { ChatDraftStore.set(chatId, input) }

    var cardPanelExpanded by remember(chatId) { mutableStateOf(false) }
    var hasAutoSubmittedCard by remember(chatId) { mutableStateOf<Pair<ChatId, String>?>(null) }
    var showTitleMenu by remember { mutableStateOf(false) }
    var showSessionSwitcher by remember { mutableStateOf(false) }
    var showResourceDialog by remember { mutableStateOf(false) }
    var showVariableDialog by remember { mutableStateOf(false) }
    var varInitialScope by remember { mutableStateOf(VariableScopeKind.CHAT) }
    var varTargetMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showGroupTurnMenu by remember { mutableStateOf(false) }
    var showPromptPreview by remember { mutableStateOf(false) }
    var lightboxRecord by remember { mutableStateOf<FloorImageRecord?>(null) }
    var avatarLightbox by remember { mutableStateOf<CharacterSummary?>(null) }
    var editTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var deleteTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var deleteSwipeTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var quickReplies by remember { mutableStateOf<List<QuickReplyChipItem>>(emptyList()) }
    var expandedActionMsgId by remember(chatId) { mutableStateOf<MessageId?>(null) }

    // In-chat search state
    var searchOpen by remember(chatId) { mutableStateOf(false) }
    var searchQuery by remember(chatId) { mutableStateOf("") }
    var searchCursor by remember(chatId) { mutableStateOf(0) }

    val listState = rememberLazyListState()
    var didInitialScroll by remember(chatId) { mutableStateOf(false) }

    // Strict source of truth: only render body & submit WebView cards when active matches route chatId
    val routeChat = if (active?.summary?.id == chatId) active else null
    val isStreaming = stream is GenerationStreamState.Streaming &&
        (stream as GenerationStreamState.Streaming).chatId == chatId

    val activeGroup = remember(routeChat?.summary?.groupId, groups) {
        routeChat?.summary?.groupId?.let { gid -> groups.firstOrNull { it.id == gid } }
    }
    val activeCharacter = remember(routeChat?.summary?.characterId, characters) {
        routeChat?.summary?.characterId?.let { cid -> characters.firstOrNull { it.id == cid } }
    }
    val avatarOwner = remember(activeCharacter, activeGroup, characters) {
        activeCharacter ?: activeGroup?.memberIds?.firstOrNull()?.let { mid -> characters.firstOrNull { it.id == mid } }
    }
    val currentFloorImages = remember(chatId, floorImagesMap) {
        floorImagesMap[chatId].orEmpty()
    }

    val searchMatches = remember(routeChat?.messages, searchQuery, searchOpen) {
        val q = searchQuery.trim().lowercase()
        if (!searchOpen || q.isEmpty() || routeChat == null) emptyList()
        else routeChat.messages.mapIndexedNotNull { idx, msg ->
            if (msg.text.lowercase().contains(q) || msg.speakerName.lowercase().contains(q)) idx else null
        }
    }
    val clampedCursor = if (searchMatches.isEmpty()) 0 else searchCursor.coerceIn(0, searchMatches.lastIndex)
    val highlightedIndex = if (searchMatches.isEmpty()) -1 else searchMatches[clampedCursor]

    LaunchedEffect(searchQuery) { searchCursor = 0 }
    LaunchedEffect(searchMatches, clampedCursor) {
        if (searchMatches.isNotEmpty()) {
            listState.animateScrollToItem(searchMatches[clampedCursor])
        }
    }

    // WebView host attach/detach & speech stop lifecycle
    DisposableEffect(host, generation) {
        container.webViewHostCoordinator.attach(generation, host)
        onDispose { container.webViewHostCoordinator.detach(generation, host) }
    }
    DisposableEffect(container, chatId) {
        onDispose { container.speechFacade.stopChat(chatId) }
    }

    // Route chatId is the sole source of truth
    LaunchedEffect(chatId) {
        when (val res = vm.switchChat(chatId)) {
            is DomainResult.Err -> { bannerText = res.error.message; bannerError = true }
            is DomainResult.Ok -> Unit
        }
    }
    LaunchedEffect(stream, chatId) { vm.onStream(stream) }
    LaunchedEffect(vmState.error) {
        vmState.error?.let { bannerText = it; bannerError = true }
    }

    // Auto-scroll to bottom when opening chatId
    LaunchedEffect(chatId, routeChat?.messages?.size) {
        val count = routeChat?.messages?.size ?: return@LaunchedEffect
        if (!didInitialScroll && count > 0) {
            didInitialScroll = true
            listState.scrollToItem(count - 1)
        }
    }

    val showScrollToBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 0 && lastVisible < total - 2
        }
    }

    // Load enabled quick replies
    LaunchedEffect(quickReplySummaries) {
        val loaded = mutableListOf<QuickReplyChipItem>()
        quickReplySummaries.forEach { summary ->
            val detail = (container.resourceFacade.getQuickReplySet(summary.id) as? DomainResult.Ok)?.value ?: return@forEach
            val root = detail.rawDocument.root as? JsonObject ?: return@forEach
            val enabled = root["enabled"]?.let { it as? JsonPrimitive }?.booleanOrNull ?: true
            if (!enabled) return@forEach
            val qrList = root["qrList"] as? JsonArray ?: return@forEach
            qrList.forEach { itemEl ->
                val obj = itemEl as? JsonObject ?: return@forEach
                val isHidden = obj["isHidden"]?.let { it as? JsonPrimitive }?.booleanOrNull ?: false
                if (isHidden) return@forEach
                val label = obj["label"]?.let { it as? JsonPrimitive }?.contentOrNull.orEmpty()
                val msg = obj["message"]?.let { it as? JsonPrimitive }?.contentOrNull.orEmpty()
                if (label.isBlank() && msg.isBlank()) return@forEach
                loaded += QuickReplyChipItem(
                    setName = summary.name,
                    label = label.ifBlank { msg.take(12) },
                    message = msg,
                    title = obj["title"]?.let { it as? JsonPrimitive }?.contentOrNull.orEmpty(),
                    disableSend = obj["disableSend"]?.let { it as? JsonPrimitive }?.booleanOrNull ?: false,
                    injectInput = obj["injectInput"]?.let { it as? JsonPrimitive }?.booleanOrNull ?: false,
                    placeBeforeInput = obj["placeBeforeInput"]?.let { it as? JsonPrimitive }?.booleanOrNull ?: false,
                )
            }
        }
        quickReplies = loaded
    }

    // Auto-embed latest community HTML card ONLY when active == route chatId
    val latestHtmlMessage = remember(routeChat?.messages) {
        routeChat?.messages?.lastOrNull { containsCommunityHtmlCard(it.text) }
    }
    LaunchedEffect(routeChat?.summary?.id, latestHtmlMessage?.id, latestHtmlMessage?.activeSwipeIndex, latestHtmlMessage?.text) {
        val current = routeChat ?: return@LaunchedEffect
        val msg = latestHtmlMessage ?: return@LaunchedEffect
        if (current.summary.id != chatId) return@LaunchedEffect
        val key = chatId to "${msg.id.value}:${msg.activeSwipeIndex}:${msg.text.hashCode()}"
        if (hasAutoSubmittedCard != key) {
            hasAutoSubmittedCard = key
            cardPanelExpanded = true
            vm.render(
                WebViewRenderRequest(
                    floorId = "message_${msg.id.value}",
                    html = msg.text,
                    summary = msg.speakerName,
                    chatId = chatId,
                    messageId = msg.id,
                    swipeIndex = msg.activeSwipeIndex,
                ),
            )
        }
    }

    fun sendCurrentText(textOverride: String? = null) {
        val content = (textOverride ?: input).trim()
        scope.launch {
            if (content.startsWith("/")) {
                when (val result = vm.executeScript(content.drop(1))) {
                    is DomainResult.Ok -> {
                        if (textOverride == null) { input = ""; ChatDraftStore.clear(chatId) }
                        bannerText = result.value.output?.ifBlank { "命令已执行" } ?: "命令已执行"
                        bannerError = false
                    }
                    is DomainResult.Err -> { bannerText = result.error.message; bannerError = true }
                }
            } else if (routeChat != null && (content.isNotEmpty() || vmState.pendingAttachments.isNotEmpty())) {
                when (val result = vm.send(chatId, content, UUID.randomUUID().toString())) {
                    is DomainResult.Ok -> {
                        if (textOverride == null) { input = ""; ChatDraftStore.clear(chatId) }
                        val nextIdx = (routeChat.messages.size).coerceAtLeast(0)
                        listState.animateScrollToItem(nextIdx)
                    }
                    is DomainResult.Err -> { bannerText = result.error.message; bannerError = true }
                }
            }
        }
    }

    fun triggerContinue() {
        val current = routeChat ?: return
        scope.launch {
            val lastAssistant = current.messages.lastOrNull { it.role.equals("assistant", true) }
            if (activeGroup != null) {
                when (val r = container.chatFacade.triggerGroupTurn(chatId, null)) {
                    is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                    is DomainResult.Ok -> Unit
                }
            } else if (lastAssistant != null) {
                vm.regenerate(chatId, lastAssistant.id)
            }
        }
    }

    val summaryFallback = remember(sessions, chatId) { sessions.firstOrNull { it.id == chatId } }
    val headerTitle = routeChat?.summary?.title ?: summaryFallback?.title ?: "对话"
    val headerSub = when {
        activeGroup != null -> "群聊 · ${activeGroup.activationStrategy.name} · ${activeGroup.memberIds.size}人"
        activeCharacter != null -> activeCharacter.name
        else -> "对话"
    }

    Box(Modifier.fillMaxSize().background(palette.canvas)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            // Clean BASS-inspired top bar with Back + 36dp Avatar + Title menu + Search + Vars + More
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(StminiIcons.Back, contentDescription = "返回", tint = palette.ink, modifier = Modifier.size(20.dp))
                }
                CharacterAvatar(
                    container = container,
                    characterId = avatarOwner?.id,
                    name = headerTitle,
                    revision = avatarOwner?.revision ?: 0L,
                    hasAvatar = avatarOwner?.hasAvatar ?: false,
                    size = 36.dp,
                    shape = RoundedCornerShape(10.dp),
                    targetPx = 144,
                    onClick = { avatarOwner?.let { avatarLightbox = it } },
                )
                Box(Modifier.weight(1f)) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showTitleMenu = true }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = headerTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = headerSub,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    DropdownMenu(showTitleMenu, { showTitleMenu = false }) {
                        if (activeCharacter != null && onEditCharacter != null) {
                            DropdownMenuItem(
                                text = { Text("编辑角色卡") },
                                onClick = { showTitleMenu = false; onEditCharacter(activeCharacter.id) },
                            )
                        }
                        if (activeGroup != null && onEditGroup != null) {
                            DropdownMenuItem(
                                text = { Text("配置群聊") },
                                onClick = { showTitleMenu = false; onEditGroup(activeGroup.id) },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("切换历史会话") },
                            onClick = { showTitleMenu = false; showSessionSwitcher = true },
                        )
                        if (activeCharacter != null || activeGroup != null) {
                            DropdownMenuItem(
                                text = { Text("新开一段对话") },
                                onClick = {
                                    showTitleMenu = false
                                    scope.launch {
                                        val res = if (activeCharacter != null) {
                                            container.chatFacade.createSession(activeCharacter.id)
                                        } else {
                                            container.chatFacade.createGroupSession(activeGroup!!.id)
                                        }
                                        when (res) {
                                            is DomainResult.Ok -> onOpenChat(res.value.summary.id)
                                            is DomainResult.Err -> { bannerText = res.error.message; bannerError = true }
                                        }
                                    }
                                },
                            )
                        }
                        if (routeChat != null) {
                            DropdownMenuItem(
                                text = { Text("绑定本会话人设 / 世界书") },
                                onClick = { showTitleMenu = false; showResourceDialog = true },
                            )
                        }
                    }
                }
                IconButton(
                    onClick = { searchOpen = !searchOpen; if (!searchOpen) searchQuery = "" },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(StminiIcons.Search, contentDescription = "聊天内搜索", tint = if (searchOpen) palette.clay else palette.secondary, modifier = Modifier.size(18.dp))
                }
                Text(
                    "变量",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.secondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable {
                            varInitialScope = if (routeChat != null) VariableScopeKind.CHAT else VariableScopeKind.GLOBAL
                            varTargetMessage = null
                            showVariableDialog = true
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
                Box {
                    IconButton(onClick = { showOverflowMenu = true }, modifier = Modifier.size(36.dp)) {
                        Icon(StminiIcons.More, contentDescription = "更多操作", tint = palette.ink, modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(showOverflowMenu, { showOverflowMenu = false }) {
                        if (activeGroup != null && routeChat != null) {
                            DropdownMenuItem(
                                text = { Text("群聊下一轮") },
                                onClick = { showOverflowMenu = false; showGroupTurnMenu = true },
                            )
                        }
                        if (routeChat != null) {
                            DropdownMenuItem(
                                text = { Text("会话资源绑定") },
                                onClick = { showOverflowMenu = false; showResourceDialog = true },
                            )
                            DropdownMenuItem(
                                text = { Text("预览 Prompt") },
                                onClick = {
                                    showOverflowMenu = false
                                    scope.launch {
                                        when (val r = vm.preview(chatId, input)) {
                                            is DomainResult.Ok -> showPromptPreview = true
                                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                                        }
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("蒸馏当前记忆") },
                                onClick = {
                                    showOverflowMenu = false
                                    scope.launch {
                                        when (val r = vm.distill(chatId)) {
                                            is DomainResult.Ok -> { bannerText = "记忆蒸馏完成"; bannerError = false }
                                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                                        }
                                    }
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (cardPanelExpanded) "收起交互卡片" else "展开交互卡片") },
                            onClick = { showOverflowMenu = false; cardPanelExpanded = !cardPanelExpanded },
                        )
                        DropdownMenuItem(
                            text = { Text("重建卡片宿主") },
                            onClick = {
                                showOverflowMenu = false
                                scope.launch { container.webViewHostCoordinator.requestRebuild("manual_rebuild") }
                            },
                        )
                    }
                    DropdownMenu(showGroupTurnMenu, { showGroupTurnMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("自动选择发言者") },
                            onClick = {
                                showGroupTurnMenu = false
                                scope.launch {
                                    when (val r = container.chatFacade.triggerGroupTurn(chatId, null)) {
                                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                                        is DomainResult.Ok -> Unit
                                    }
                                }
                            },
                        )
                        activeGroup?.memberIds?.forEach { memberId ->
                            val name = characters.firstOrNull { it.id == memberId }?.name ?: memberId.value
                            DropdownMenuItem(
                                text = { Text("指定：$name") },
                                onClick = {
                                    showGroupTurnMenu = false
                                    scope.launch {
                                        when (val r = container.chatFacade.triggerGroupTurn(chatId, memberId)) {
                                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                                            is DomainResult.Ok -> Unit
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // In-chat search bar
            AnimatedVisibility(visible = searchOpen) {
                Column {
                    HairlineDivider()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(palette.surface)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EditorialTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = "搜索当前聊天内容…",
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (searchMatches.isEmpty()) "0 / 0" else "${clampedCursor + 1} / ${searchMatches.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.secondary,
                        )
                        IconButton(
                            onClick = {
                                if (searchMatches.isNotEmpty()) {
                                    searchCursor = (clampedCursor - 1 + searchMatches.size) % searchMatches.size
                                }
                            },
                            enabled = searchMatches.isNotEmpty(),
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(StminiIcons.ChevronUp, contentDescription = "上一条匹配", tint = palette.ink, modifier = Modifier.size(16.dp))
                        }
                        IconButton(
                            onClick = {
                                if (searchMatches.isNotEmpty()) {
                                    searchCursor = (clampedCursor + 1) % searchMatches.size
                                }
                            },
                            enabled = searchMatches.isNotEmpty(),
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(StminiIcons.ChevronDown, contentDescription = "下一条匹配", tint = palette.ink, modifier = Modifier.size(16.dp))
                        }
                        IconButton(
                            onClick = { searchOpen = false; searchQuery = "" },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(StminiIcons.Close, contentDescription = "关闭搜索", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
            HairlineDivider()

            bannerText?.let { msg ->
                Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                    StatusBanner(msg, isError = bannerError, onDismiss = { bannerText = null })
                }
            }

            // Editorial message stream with scroll-to-bottom FAB
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (routeChat == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = palette.ink,
                            trackColor = palette.surfaceSunk,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        itemsIndexed(routeChat.messages, key = { _, m -> m.id.value }) { index, message ->
                            val isUser = message.role.equals("user", ignoreCase = true)
                            val isLast = index == routeChat.messages.lastIndex
                            val isHighlighted = index == highlightedIndex
                            val showActions = isLast || expandedActionMsgId == message.id
                            val highlightMod = if (isHighlighted) {
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(palette.clay.copy(alpha = 0.09f))
                                    .border(1.dp, palette.clay.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                                    .padding(10.dp)
                            } else Modifier.fillMaxWidth()

                            Box(highlightMod) {
                                if (isUser) {
                                    UserMessageBubble(
                                        message = message,
                                        showActions = showActions,
                                        onToggleActions = {
                                            expandedActionMsgId = if (expandedActionMsgId == message.id) null else message.id
                                        },
                                        onCopy = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("message", message.text))) }; bannerText = "已复制"; bannerError = false },
                                        onEdit = { editTarget = message },
                                        onFork = { scope.launch { vm.fork(chatId, message.id) } },
                                        onDelete = { deleteTarget = message },
                                    )
                                } else {
                                    val swipeImages = currentFloorImages.filter {
                                        it.messageId == message.id && it.swipeIndex == message.activeSwipeIndex
                                    }
                                    AssistantVoiceBlock(
                                        container = container,
                                        message = message,
                                        imageConfig = imageConfig,
                                        floorImages = swipeImages,
                                        isSpeaking = speechState.messageId == message.id && (speechState.playing || speechState.loading),
                                        showActions = showActions,
                                        onToggleActions = {
                                            expandedActionMsgId = if (expandedActionMsgId == message.id) null else message.id
                                        },
                                        onCopy = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("message", message.text))) }; bannerText = "已复制"; bannerError = false },
                                        onEdit = { editTarget = message },
                                        onRegenerate = { scope.launch { vm.regenerate(chatId, message.id) } },
                                        onSwipe = { targetIdx ->
                                            scope.launch {
                                                when (val r = vm.swipe(chatId, message.id, targetIdx)) {
                                                    is DomainResult.Ok -> vm.openSession(chatId)
                                                    is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                                                }
                                            }
                                        },
                                        onDeleteSwipe = { deleteSwipeTarget = message },
                                        onToggleSpeech = { scope.launch { vm.toggleSpeech(chatId, message) } },
                                        onFork = { scope.launch { vm.fork(chatId, message.id) } },
                                        onEditFloorVar = {
                                            varInitialScope = VariableScopeKind.MESSAGE
                                            varTargetMessage = message
                                            showVariableDialog = true
                                        },
                                        onPlanImage = {
                                            scope.launch {
                                                bannerText = "正在为本楼 Swipe #${message.activeSwipeIndex + 1} 规划配图…"
                                                bannerError = false
                                                when (val planned = container.imageGenFacade.plan(
                                                    chatId = chatId,
                                                    messageId = message.id,
                                                    reply = message.text,
                                                    manual = true,
                                                    swipeIndex = message.activeSwipeIndex,
                                                )) {
                                                    is DomainResult.Err -> { bannerText = planned.error.message; bannerError = true }
                                                    is DomainResult.Ok -> {
                                                        if (planned.value.isEmpty()) {
                                                            bannerText = "规划器未返回可绘制画面"
                                                            bannerError = false
                                                        } else {
                                                            bannerText = "已提交 ${planned.value.size} 张配图任务"
                                                            bannerError = false
                                                            planned.value.forEach { rec ->
                                                                scope.launch { container.imageGenFacade.generate(rec.id) }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        onRenderCard = {
                                            cardPanelExpanded = true
                                            vm.render(
                                                WebViewRenderRequest(
                                                    floorId = "message_${message.id.value}",
                                                    html = message.text,
                                                    summary = msgSpeaker(message),
                                                    chatId = chatId,
                                                    messageId = message.id,
                                                    swipeIndex = message.activeSwipeIndex,
                                                ),
                                            )
                                        },
                                        onDelete = { deleteTarget = message },
                                        onOpenLightbox = { lightboxRecord = it },
                                        onCancelImage = { recId -> scope.launch { container.imageGenFacade.cancel(recId) } },
                                        onRetryImage = { recId -> scope.launch { container.imageGenFacade.regenerate(recId) } },
                                    )
                                }
                            }
                        }

                        // Streaming assistant draft
                        if (vmState.activeChatId == chatId && (vmState.streamingDraftThinking.isNotBlank() || vmState.streamingDraftText.isNotBlank())) {
                            item(key = "streaming_draft") {
                                Column(Modifier.fillMaxWidth()) {
                                    CollapsibleThinkingBlock(vmState.streamingDraftThinking, defaultExpanded = false)
                                    if (vmState.streamingDraftText.isNotBlank()) {
                                        EditorialMarkdownText(vmState.streamingDraftText)
                                    }
                                }
                            }
                        }

                        // Embedded community HTML card container
                        if (cardPanelExpanded) {
                            item(key = "webview_card_panel") {
                                EditorialCard(contentPadding = PaddingValues(0.dp)) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Box(Modifier.size(6.dp).clip(CircleShape).background(palette.clay))
                                        Text(
                                            "交互卡片 · ${hostStatus.state}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.secondary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            "刷新",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.secondary,
                                            modifier = Modifier.clickable {
                                                val target = latestHtmlMessage ?: return@clickable
                                                vm.render(
                                                    WebViewRenderRequest(
                                                        "message_${target.id.value}",
                                                        target.text,
                                                        target.speakerName,
                                                        chatId = chatId,
                                                        messageId = target.id,
                                                        swipeIndex = target.activeSwipeIndex,
                                                    ),
                                                )
                                            },
                                        )
                                        Text(
                                            "重建",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.secondary,
                                            modifier = Modifier.clickable {
                                                scope.launch { container.webViewHostCoordinator.requestRebuild("card_panel_rebuild") }
                                            },
                                        )
                                        Text(
                                            "收起",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.tertiary,
                                            modifier = Modifier.clickable { cardPanelExpanded = false },
                                        )
                                    }
                                    HairlineDivider()
                                    AndroidView(
                                        factory = { host.view },
                                        modifier = Modifier.fillMaxWidth().height(280.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // Minimal scroll-to-bottom button
                androidx.compose.animation.AnimatedVisibility(
                    visible = showScrollToBottom,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 12.dp),
                ) {
                    Box(
                        Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(palette.surface)
                            .border(1.dp, palette.hairline, CircleShape)
                            .clickable {
                                val last = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                scope.launch { listState.animateScrollToItem(last) }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(StminiIcons.ArrowDown, contentDescription = "回到最新", tint = palette.ink, modifier = Modifier.size(18.dp))
                    }
                }
            }

            // Solid canvas bottom dock with BASS InputBar state machine
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(palette.canvas)
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, palette.canvas))),
                )
                if (quickReplies.isNotEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        quickReplies.forEach { qr ->
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(palette.surfaceSunk)
                                    .clickable {
                                        when {
                                            qr.message.trimStart().startsWith("/") -> sendCurrentText(qr.message)
                                            qr.injectInput -> {
                                                input = if (qr.placeBeforeInput) {
                                                    if (input.isBlank()) qr.message else "${qr.message} $input"
                                                } else {
                                                    if (input.isBlank()) qr.message else "$input ${qr.message}"
                                                }
                                            }
                                            qr.disableSend -> input = qr.message
                                            else -> sendCurrentText(qr.message)
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(qr.label, style = MaterialTheme.typography.labelMedium, color = palette.secondary, maxLines = 1)
                            }
                        }
                    }
                }

                if (vmState.pendingAttachments.isNotEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        vmState.pendingAttachments.forEachIndexed { index, attachment ->
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(palette.surfaceSunk)
                                    .clickable { vm.removeAttachment(index) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    "${attachment.fileName} · ${attachment.sizeBytes}B ×",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.ink,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                val hasDraft = input.isNotBlank() || vmState.pendingAttachments.isNotEmpty()
                val canContinue = !hasDraft && !isStreaming && routeChat != null && routeChat.messages.isNotEmpty()

                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(28.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.hairline, RoundedCornerShape(28.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(palette.surfaceSunk)
                            .clickable {
                                pickAttachment.launch(
                                    arrayOf(
                                        "image/*",
                                        "application/pdf",
                                        "application/vnd.openxmlformats-officedocument.*",
                                        "application/msword",
                                        "text/plain",
                                    ),
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(StminiIcons.Plus, contentDescription = "添加附件", tint = palette.ink, modifier = Modifier.size(18.dp))
                    }
                    TextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        placeholder = {
                            Text("写点什么，或输入 / 命令…", style = MaterialTheme.typography.bodyMedium, color = palette.tertiary)
                        },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = palette.ink),
                        maxLines = 5,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            cursorColor = palette.ink,
                        ),
                    )
                    // BASS InputBar state machine:
                    // 1) hasDraft -> solid near-black Send
                    // 2) isStreaming && empty -> solid near-black Stop
                    // 3) idle && empty -> soft outlined Continue / Next group turn
                    when {
                        hasDraft -> {
                            Box(
                                Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(palette.cta)
                                    .clickable { sendCurrentText() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(StminiIcons.Send, contentDescription = "发送", tint = palette.ctaInk, modifier = Modifier.size(18.dp))
                            }
                        }
                        isStreaming -> {
                            Box(
                                Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(palette.cta)
                                    .clickable { scope.launch { vm.cancel(chatId) } },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(StminiIcons.Stop, contentDescription = "停止生成", tint = palette.ctaInk, modifier = Modifier.size(18.dp))
                            }
                        }
                        else -> {
                            Box(
                                Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(palette.surfaceSunk)
                                    .border(1.dp, palette.hairline, CircleShape)
                                    .clickable(enabled = canContinue) { triggerContinue() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    StminiIcons.Refresh,
                                    contentDescription = if (activeGroup != null) "群聊下一轮" else "继续生成",
                                    tint = if (canContinue) palette.ink else palette.tertiary,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Dialogs
    if (showSessionSwitcher) {
        SessionSwitcherDialog(
            sessions = sessions,
            activeChatId = chatId,
            onSelect = { id ->
                showSessionSwitcher = false
                if (id != chatId) onOpenChat(id)
            },
            onDelete = { id ->
                scope.launch {
                    when (val r = container.chatFacade.deleteSession(id)) {
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                        is DomainResult.Ok -> {
                            bannerText = "已删除会话"; bannerError = false
                            if (id == chatId) onBack()
                        }
                    }
                }
            },
            onNewChat = {
                scope.launch {
                    val res = when {
                        activeCharacter != null -> container.chatFacade.createSession(activeCharacter.id)
                        activeGroup != null -> container.chatFacade.createGroupSession(activeGroup.id)
                        else -> null
                    }
                    when (res) {
                        is DomainResult.Ok -> onOpenChat(res.value.summary.id)
                        is DomainResult.Err -> { bannerText = res.error.message; bannerError = true }
                        null -> onBack()
                    }
                }
            },
            onDismiss = { showSessionSwitcher = false },
        )
    }

    if (showResourceDialog && routeChat != null) {
        SessionResourcesDialog(
            container = container,
            session = routeChat,
            onSaved = { bannerText = it; bannerError = false },
            onError = { bannerText = it; bannerError = true },
            onDismiss = { showResourceDialog = false },
        )
    }

    if (showVariableDialog) {
        ScopedVariablesDialog(
            container = container,
            session = routeChat,
            initialScopeKind = varInitialScope,
            initialMessage = varTargetMessage,
            onDismiss = { showVariableDialog = false },
        )
    }

    if (showPromptPreview && vmState.promptPreview != null) {
        PromptPreviewDialog(snapshot = vmState.promptPreview!!, onDismiss = { showPromptPreview = false })
    }

    avatarLightbox?.let { target ->
        CharacterAvatarLightboxDialog(
            container = container,
            characterId = target.id,
            name = target.name,
            revision = target.revision,
            hasAvatar = target.hasAvatar,
            onDismiss = { avatarLightbox = null },
        )
    }

    editTarget?.let { target ->
        var draft by remember(target.id) { mutableStateOf(target.text) }
        AlertDialog(
            onDismissRequest = { editTarget = null },
            containerColor = palette.surface,
            shape = RoundedCornerShape(20.dp),
            title = { Text("编辑消息", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                EditorialTextField(draft, { draft = it }, singleLine = false, minLines = 5, maxLines = 14)
            },
            confirmButton = {
                TextButton(onClick = {
                    val session = routeChat ?: return@TextButton
                    editTarget = null
                    scope.launch {
                        when (val r = vm.editMessage(chatId, target.id, session.summary.revision, draft)) {
                            is DomainResult.Ok -> vm.openSession(chatId)
                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                        }
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { editTarget = null }) { Text("取消", color = palette.secondary) }
            },
        )
    }

    deleteTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "删除该条消息？",
            message = "确定删除来自「${target.speakerName.ifBlank { target.role }}」的这条消息吗？",
            onConfirm = {
                deleteTarget = null
                scope.launch {
                    when (val r = vm.deleteMessage(chatId, target.id)) {
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                        is DomainResult.Ok -> Unit
                    }
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }

    deleteSwipeTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "删除当前候选回复？",
            message = "将删除第 ${target.activeSwipeIndex + 1} / ${target.swipes.size} 条候选回复，其余候选会保留。",
            onConfirm = {
                deleteSwipeTarget = null
                scope.launch {
                    when (val r = container.chatFacade.deleteSwipe(chatId, target.id, target.activeSwipeIndex)) {
                        is DomainResult.Ok -> { vm.openSession(chatId); bannerText = "已删除当前候选"; bannerError = false }
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                    }
                }
            },
            onDismiss = { deleteSwipeTarget = null },
        )
    }

    lightboxRecord?.let { rec ->
        ImageLightboxDialog(
            container = container,
            record = rec,
            onDismiss = { lightboxRecord = null },
            onSaveToSaf = {
                pendingSaveImage = it
                saveImageLauncher.launch("stmini_${it.id}.png")
            },
            onRegenerate = { scope.launch { container.imageGenFacade.regenerate(it.id) } },
            onEditAndRegenerate = { r, p, nl -> scope.launch { container.imageGenFacade.editAndRegenerate(r.id, p, nl) } },
            onRewritePrompt = { scope.launch { container.imageGenFacade.rewritePrompt(it.id) } },
            onDeleteSingle = {
                scope.launch {
                    when (val r = container.imageGenFacade.deleteFloorImage(it.chatId, it.id)) {
                        is DomainResult.Ok -> { bannerText = "已删除单张配图"; bannerError = false }
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                    }
                }
            },
        )
    }
}

private fun msgSpeaker(message: ChatMessage): String = message.speakerName

@Composable
private fun UserMessageBubble(
    message: ChatMessage,
    showActions: Boolean,
    onToggleActions: () -> Unit,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onFork: () -> Unit,
    onDelete: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Box(
            Modifier
                .widthIn(max = 300.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(palette.surfaceSunk)
                .clickable(onClick = onToggleActions)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(message.text, style = MaterialTheme.typography.bodyLarge, color = palette.ink)
        }
        AnimatedVisibility(visible = showActions) {
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("复制", style = MaterialTheme.typography.labelSmall, color = palette.tertiary, modifier = Modifier.clickable(onClick = onCopy))
                Text("编辑", style = MaterialTheme.typography.labelSmall, color = palette.tertiary, modifier = Modifier.clickable(onClick = onEdit))
                Text("分支", style = MaterialTheme.typography.labelSmall, color = palette.tertiary, modifier = Modifier.clickable(onClick = onFork))
                Text("删除", style = MaterialTheme.typography.labelSmall, color = palette.danger, modifier = Modifier.clickable(onClick = onDelete))
            }
        }
    }
}

@Composable
private fun AssistantVoiceBlock(
    container: StminiAppContainer,
    message: ChatMessage,
    imageConfig: ImageGenConfig,
    floorImages: List<FloorImageRecord>,
    isSpeaking: Boolean,
    showActions: Boolean,
    onToggleActions: () -> Unit,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onRegenerate: () -> Unit,
    onSwipe: (Int) -> Unit,
    onDeleteSwipe: () -> Unit,
    onToggleSpeech: () -> Unit,
    onFork: () -> Unit,
    onEditFloorVar: () -> Unit,
    onPlanImage: () -> Unit,
    onRenderCard: () -> Unit,
    onDelete: () -> Unit,
    onOpenLightbox: (FloorImageRecord) -> Unit,
    onCancelImage: (String) -> Unit,
    onRetryImage: (String) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val parsed = remember(message.text, message.extra) { extractThinkingAndBody(message) }
    var showMoreActions by remember(message.id) { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (message.speakerName.isNotBlank()) {
            Text(
                message.speakerName,
                style = MaterialTheme.typography.labelMedium,
                color = palette.tertiary,
            )
        }
        CollapsibleThinkingBlock(parsed.thinking, defaultExpanded = false)
        Box(Modifier.fillMaxWidth().clickable(onClick = onToggleActions)) {
            EditorialMarkdownText(parsed.body.ifBlank { if (parsed.thinking.isBlank()) "（空回复）" else "" })
        }

        if (floorImages.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp)) {
                floorImages.forEach { rec ->
                    FloorImageCard(
                        container = container,
                        record = rec,
                        config = imageConfig,
                        onOpenLightbox = onOpenLightbox,
                        onCancel = onCancelImage,
                        onRetry = onRetryImage,
                    )
                }
            }
        }

        AnimatedVisibility(visible = showActions) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (message.swipes.size > 1) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.surfaceSunk)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Icon(
                                StminiIcons.ChevronLeft,
                                contentDescription = "上一条候选",
                                tint = palette.secondary,
                                modifier = Modifier.size(14.dp).clickable {
                                    val prev = (message.activeSwipeIndex - 1 + message.swipes.size) % message.swipes.size
                                    onSwipe(prev)
                                },
                            )
                            Text(
                                "${message.activeSwipeIndex + 1}/${message.swipes.size}",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.ink,
                            )
                            Icon(
                                StminiIcons.ChevronRight,
                                contentDescription = "下一条候选",
                                tint = palette.secondary,
                                modifier = Modifier.size(14.dp).clickable {
                                    onSwipe((message.activeSwipeIndex + 1) % message.swipes.size)
                                },
                            )
                        }
                        Icon(
                            StminiIcons.Close,
                            contentDescription = "删除当前候选",
                            tint = palette.tertiary,
                            modifier = Modifier.size(14.dp).clickable(onClick = onDeleteSwipe),
                        )
                    }
                    Icon(StminiIcons.Copy, contentDescription = "复制", tint = palette.tertiary, modifier = Modifier.size(16.dp).clickable(onClick = onCopy))
                    Icon(StminiIcons.Edit, contentDescription = "编辑", tint = palette.tertiary, modifier = Modifier.size(16.dp).clickable(onClick = onEdit))
                    Icon(StminiIcons.Refresh, contentDescription = "重生成", tint = palette.tertiary, modifier = Modifier.size(16.dp).clickable(onClick = onRegenerate))
                    Icon(
                        StminiIcons.Volume,
                        contentDescription = if (isSpeaking) "停止朗读" else "朗读",
                        tint = if (isSpeaking) palette.clay else palette.tertiary,
                        modifier = Modifier.size(16.dp).clickable(onClick = onToggleSpeech),
                    )
                    Icon(StminiIcons.Branch, contentDescription = "分支", tint = palette.tertiary, modifier = Modifier.size(16.dp).clickable(onClick = onFork))
                    Icon(StminiIcons.Image, contentDescription = "生成配图", tint = palette.tertiary, modifier = Modifier.size(16.dp).clickable(onClick = onPlanImage))
                    Text(
                        if (showMoreActions) "收起" else "更多",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.tertiary,
                        modifier = Modifier.clickable { showMoreActions = !showMoreActions },
                    )
                }
                if (showMoreActions) {
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("楼层变量", style = MaterialTheme.typography.labelSmall, color = palette.secondary, modifier = Modifier.clickable(onClick = onEditFloorVar))
                        Text("渲染卡片", style = MaterialTheme.typography.labelSmall, color = palette.secondary, modifier = Modifier.clickable(onClick = onRenderCard))
                        Text("删除消息", style = MaterialTheme.typography.labelSmall, color = palette.danger, modifier = Modifier.clickable(onClick = onDelete))
                    }
                }
            }
        }
    }
}
