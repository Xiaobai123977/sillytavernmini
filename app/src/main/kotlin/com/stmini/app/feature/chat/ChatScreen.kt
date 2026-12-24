package com.stmini.app.feature.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import android.content.ClipData
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

    var input by remember { mutableStateOf("") }
    var cardPanelExpanded by remember { mutableStateOf(false) }
    var hasAutoSubmittedCard by remember { mutableStateOf<Pair<ChatId, String>?>(null) }
    var showSessionSwitcher by remember { mutableStateOf(false) }
    var showResourceDialog by remember { mutableStateOf(false) }
    var showVariableDialog by remember { mutableStateOf(false) }
    var varInitialScope by remember { mutableStateOf(VariableScopeKind.CHAT) }
    var varTargetMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showGroupTurnMenu by remember { mutableStateOf(false) }
    var showPromptPreview by remember { mutableStateOf(false) }
    var lightboxRecord by remember { mutableStateOf<FloorImageRecord?>(null) }
    var editTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var deleteTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var deleteSwipeTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var quickReplies by remember { mutableStateOf<List<QuickReplyChipItem>>(emptyList()) }

    val listState = rememberLazyListState()
    val isStreaming = stream is GenerationStreamState.Streaming &&
        (stream as GenerationStreamState.Streaming).chatId == active?.summary?.id

    DisposableEffect(host, generation) {
        container.webViewHostCoordinator.attach(generation, host)
        onDispose { container.webViewHostCoordinator.detach(generation, host) }
    }
    DisposableEffect(container, active?.summary?.id) {
        val chatId = active?.summary?.id
        onDispose { if (chatId != null) container.speechFacade.stopChat(chatId) }
    }
    var previousChatId by remember(container) { mutableStateOf<ChatId?>(active?.summary?.id) }
    LaunchedEffect(active?.summary?.id) {
        val nextChatId = active?.summary?.id
        if (previousChatId != null && nextChatId != previousChatId) {
            container.webViewHostCoordinator.requestRebuild("chat_switched")
            cardPanelExpanded = false
            hasAutoSubmittedCard = null
        }
        previousChatId = nextChatId
        vm.selectChat(nextChatId)
    }
    LaunchedEffect(stream, active?.summary?.id) { vm.onStream(stream) }
    LaunchedEffect(vmState.error) {
        vmState.error?.let { bannerText = it; bannerError = true }
    }

    // Load enabled quick replies (respecting top-level enabled != false & item isHidden != true)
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

    // Auto-embed latest community HTML card message
    val latestHtmlMessage = remember(active?.messages) {
        active?.messages?.lastOrNull { containsCommunityHtmlCard(it.text) }
    }
    LaunchedEffect(active?.summary?.id, latestHtmlMessage?.id, latestHtmlMessage?.activeSwipeIndex, latestHtmlMessage?.text) {
        val chatId = active?.summary?.id ?: return@LaunchedEffect
        val msg = latestHtmlMessage ?: return@LaunchedEffect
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
        val chatId = active?.summary?.id
        scope.launch {
            if (content.startsWith("/")) {
                when (val result = vm.executeScript(content.drop(1))) {
                    is DomainResult.Ok -> {
                        if (textOverride == null) input = ""
                        bannerText = result.value.output?.ifBlank { "命令已执行" } ?: "命令已执行"
                        bannerError = false
                    }
                    is DomainResult.Err -> { bannerText = result.error.message; bannerError = true }
                }
            } else if (chatId != null && (content.isNotEmpty() || vmState.pendingAttachments.isNotEmpty())) {
                when (val result = vm.send(chatId, content, UUID.randomUUID().toString())) {
                    is DomainResult.Ok -> if (textOverride == null) input = ""
                    is DomainResult.Err -> { bannerText = result.error.message; bannerError = true }
                }
            } else {
                bannerText = "请先从角色页创建或选择会话"
                bannerError = true
            }
        }
    }

    val activeChat = active
    val activeGroup = remember(activeChat?.summary?.groupId, groups) {
        activeChat?.summary?.groupId?.let { gid -> groups.firstOrNull { it.id == gid } }
    }
    val currentFloorImages = remember(activeChat?.summary?.id, floorImagesMap) {
        activeChat?.summary?.id?.let { floorImagesMap[it].orEmpty() }.orEmpty()
    }

    Box(Modifier.fillMaxSize().background(palette.canvas)) {
        Column(Modifier.fillMaxSize()) {
            // Minimal editorial header
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    Modifier.weight(1f).clickable { showSessionSwitcher = true },
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(palette.clay))
                        Text(
                            if (activeGroup != null) "群聊 · ${activeGroup.activationStrategy.name}" else "对话",
                            style = StminiThemeTokens.kickerStyle,
                            color = palette.tertiary,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            activeChat?.summary?.title?.ifBlank { "未命名会话" } ?: "选择会话",
                            style = MaterialTheme.typography.headlineSmall,
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Icon(StminiIcons.ChevronRight, contentDescription = null, tint = palette.tertiary, modifier = Modifier.size(16.dp))
                    }
                }
                if (activeGroup != null && activeChat != null) {
                    Box {
                        SunkenChip("下一轮", selected = false, onClick = { showGroupTurnMenu = true })
                        DropdownMenu(showGroupTurnMenu, { showGroupTurnMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("自动选择发言者") },
                                onClick = {
                                    showGroupTurnMenu = false
                                    scope.launch {
                                        when (val r = container.chatFacade.triggerGroupTurn(activeChat.summary.id, null)) {
                                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                                            is DomainResult.Ok -> Unit
                                        }
                                    }
                                },
                            )
                            activeGroup.memberIds.forEach { memberId ->
                                val name = characters.firstOrNull { it.id == memberId }?.name ?: memberId.value
                                DropdownMenuItem(
                                    text = { Text("指定：$name") },
                                    onClick = {
                                        showGroupTurnMenu = false
                                        scope.launch {
                                            when (val r = container.chatFacade.triggerGroupTurn(activeChat.summary.id, memberId)) {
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
                Box {
                    IconButton(onClick = { showOverflowMenu = true }) {
                        Icon(StminiIcons.More, contentDescription = "更多操作", tint = palette.ink)
                    }
                    DropdownMenu(showOverflowMenu, { showOverflowMenu = false }) {
                        DropdownMenuItem(text = { Text("切换 / 管理会话") }, onClick = { showOverflowMenu = false; showSessionSwitcher = true })
                        if (activeChat != null) {
                            DropdownMenuItem(text = { Text("会话资源绑定") }, onClick = { showOverflowMenu = false; showResourceDialog = true })
                        }
                        DropdownMenuItem(
                            text = { Text("快捷变量管理") },
                            onClick = {
                                showOverflowMenu = false
                                varInitialScope = if (activeChat != null) VariableScopeKind.CHAT else VariableScopeKind.GLOBAL
                                varTargetMessage = null
                                showVariableDialog = true
                            },
                        )
                        if (activeChat != null) {
                            DropdownMenuItem(
                                text = { Text("预览 Prompt") },
                                onClick = {
                                    showOverflowMenu = false
                                    scope.launch {
                                        when (val r = vm.preview(activeChat.summary.id, input)) {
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
                                        when (val r = vm.distill(activeChat.summary.id)) {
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
                }
            }
            HairlineDivider()

            bannerText?.let { msg ->
                Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                    StatusBanner(msg, isError = bannerError, onDismiss = { bannerText = null })
                }
            }

            // Editorial message stream
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                if (activeChat == null) {
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 72.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("开始一段新对话", style = MaterialTheme.typography.displayLarge, color = palette.ink)
                            Text("从角色页选择角色卡或群聊，即可打开一页暖纸开始书写。", style = MaterialTheme.typography.bodyMedium, color = palette.secondary)
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PrimaryCtaButton("前往角色页", onClick = { onSwitchToCharacters?.invoke() })
                                if (sessions.isNotEmpty()) {
                                    SecondaryOutlineButton("切换历史会话", onClick = { showSessionSwitcher = true })
                                }
                            }
                        }
                    }
                } else {
                    items(activeChat.messages, key = { it.id.value }) { message ->
                        val isUser = message.role.equals("user", ignoreCase = true)
                        if (isUser) {
                            UserMessageBubble(
                                message = message,
                                onCopy = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("message", message.text))) }; bannerText = "已复制"; bannerError = false },
                                onEdit = { editTarget = message },
                                onFork = { scope.launch { vm.fork(activeChat.summary.id, message.id) } },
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
                                onCopy = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("message", message.text))) }; bannerText = "已复制"; bannerError = false },
                                onEdit = { editTarget = message },
                                onRegenerate = { scope.launch { vm.regenerate(activeChat.summary.id, message.id) } },
                                onSwipe = { targetIdx ->
                                    scope.launch {
                                        when (val r = vm.swipe(activeChat.summary.id, message.id, targetIdx)) {
                                            is DomainResult.Ok -> vm.openSession(activeChat.summary.id)
                                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                                        }
                                    }
                                },
                                onDeleteSwipe = { deleteSwipeTarget = message },
                                onToggleSpeech = { scope.launch { vm.toggleSpeech(activeChat.summary.id, message) } },
                                onFork = { scope.launch { vm.fork(activeChat.summary.id, message.id) } },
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
                                            chatId = activeChat.summary.id,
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
                                            summary = message.speakerName,
                                            chatId = activeChat.summary.id,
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

                    // Streaming assistant draft
                    if (vmState.streamingDraftThinking.isNotBlank() || vmState.streamingDraftText.isNotBlank()) {
                        item(key = "streaming_draft") {
                            Column(Modifier.fillMaxWidth()) {
                                CollapsibleThinkingBlock(vmState.streamingDraftThinking, defaultExpanded = false)
                                if (vmState.streamingDraftText.isNotBlank()) {
                                    EditorialMarkdownText(vmState.streamingDraftText)
                                }
                            }
                        }
                    }

                    // Embedded community HTML card container (white r18 hairline card)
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
                                                    chatId = activeChat.summary.id,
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

            // Solid canvas bottom dock so scrolling serif text never bleeds behind composer
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(palette.canvas),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, palette.canvas))),
                )
                // Quick reply horizontal strip (enabled sets & non-hidden items only)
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

                // Pending attachments bar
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

                // Floating white r28 capsule composer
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
                    if (!isStreaming && activeChat != null && input.isBlank() && activeChat.messages.isNotEmpty()) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.surfaceSunk)
                                .clickable {
                                    scope.launch {
                                        val lastAssistant = activeChat.messages.lastOrNull { it.role.equals("assistant", true) }
                                        if (activeGroup != null) {
                                            container.chatFacade.triggerGroupTurn(activeChat.summary.id, null)
                                        } else if (lastAssistant != null) {
                                            vm.regenerate(activeChat.summary.id, lastAssistant.id)
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Text("继续", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        }
                    }
                    // Single near-black circular primary CTA button
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(palette.cta)
                            .clickable {
                                if (isStreaming && activeChat != null) {
                                    scope.launch { vm.cancel(activeChat.summary.id) }
                                } else {
                                    sendCurrentText()
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (isStreaming) StminiIcons.Stop else StminiIcons.Send,
                            contentDescription = if (isStreaming) "停止生成" else "发送",
                            tint = palette.ctaInk,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }

    // Dialogs
    if (showSessionSwitcher) {
        SessionSwitcherDialog(
            sessions = sessions,
            activeChatId = activeChat?.summary?.id,
            onSelect = { id ->
                showSessionSwitcher = false
                scope.launch {
                    when (val r = vm.switchChat(id)) {
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                        is DomainResult.Ok -> Unit
                    }
                }
            },
            onDelete = { id ->
                scope.launch {
                    when (val r = container.chatFacade.deleteSession(id)) {
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                        is DomainResult.Ok -> { bannerText = "已删除会话"; bannerError = false }
                    }
                }
            },
            onNewChat = { onSwitchToCharacters?.invoke() },
            onDismiss = { showSessionSwitcher = false },
        )
    }

    if (showResourceDialog && activeChat != null) {
        SessionResourcesDialog(
            container = container,
            session = activeChat,
            onSaved = { bannerText = it; bannerError = false },
            onError = { bannerText = it; bannerError = true },
            onDismiss = { showResourceDialog = false },
        )
    }

    if (showVariableDialog) {
        ScopedVariablesDialog(
            container = container,
            session = activeChat,
            initialScopeKind = varInitialScope,
            initialMessage = varTargetMessage,
            onDismiss = { showVariableDialog = false },
        )
    }

    if (showPromptPreview && vmState.promptPreview != null) {
        PromptPreviewDialog(snapshot = vmState.promptPreview!!, onDismiss = { showPromptPreview = false })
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
                    val session = activeChat ?: return@TextButton
                    editTarget = null
                    scope.launch {
                        when (val r = vm.editMessage(session.summary.id, target.id, session.summary.revision, draft)) {
                            is DomainResult.Ok -> vm.openSession(session.summary.id)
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
                val chatId = activeChat?.summary?.id
                deleteTarget = null
                if (chatId != null) scope.launch {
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
                val chatId = activeChat?.summary?.id
                deleteSwipeTarget = null
                if (chatId != null) scope.launch {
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

@Composable
private fun UserMessageBubble(
    message: ChatMessage,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onFork: () -> Unit,
    onDelete: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var showActions by remember(message.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Box(
            Modifier
                .widthIn(max = 300.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(palette.surfaceSunk)
                .clickable { showActions = !showActions }
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(message.text, style = MaterialTheme.typography.bodyLarge, color = palette.ink)
        }
        if (showActions) {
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
        EditorialMarkdownText(parsed.body.ifBlank { if (parsed.thinking.isBlank()) "（空回复）" else "" })

        // Floor images strictly bound to message.activeSwipeIndex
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

        // Subtle editorial action row
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState()),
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
