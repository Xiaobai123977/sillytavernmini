package com.stmini.app.feature.chat

import android.content.ClipData
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.engine.autocomplete.ChatAutocompleteSuggestion
import com.stmini.core.engine.chat.ChatBookmark
import com.stmini.core.engine.prompt.PromptSegmentSource
import com.stmini.core.engine.worldinfo.WorldInfoTraceStore
import com.stmini.core.engine.worldinfo.WorldInfoTurnTraceSnapshot
import com.stmini.app.platform.CodeBlockCollapseMode
import com.stmini.app.platform.ExtensionRuntimeConfig
import com.stmini.app.theme.LocalSystemDensity
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import kotlin.math.roundToInt
import com.stmini.app.ui.*
import com.stmini.app.webview.HostLifecycleState
import com.stmini.app.webview.SESSION_FLOATING_FLOOR_ID
import com.stmini.app.webview.SessionFloatingHostPolicy
import com.stmini.app.webview.SmartThemeCssTokens
import com.stmini.app.webview.StminiWebViewHost
import com.stmini.app.webview.WebViewBootstrapBuilder
import com.stmini.app.webview.WebViewHostStatus
import com.stmini.app.webview.WebViewLocalAssetRoutes
import com.stmini.app.webview.WebViewMultiFloorPool
import com.stmini.app.webview.WebViewRenderRequest
import com.stmini.app.webview.effectiveMultiFloorRenderDepth
import com.stmini.core.model.*
import com.stmini.core.runtime.tavernhelper.ResolvedScript
import com.stmini.core.runtime.tavernhelper.ResolvedScriptButton
import com.stmini.core.runtime.tavernhelper.ScriptTreeRepository
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiReplyProgressSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

private fun floorIdForMessage(messageId: MessageId): String = "message_${messageId.value}"

private fun displayMessage(message: ChatMessage, text: String): ChatMessage = ChatMessage.of(
    message.id, message.role, message.speakerName, message.speakerCharacterId, text, message.swipes,
    message.activeSwipeIndex, message.isSystem, message.createdAtEpochMs, message.extra, message.swipesData, message.swipesInfo, message.isHidden,
)

private fun extractMessageHtml(message: ChatMessage): ExtractedHtmlContent {
    val parsed = extractThinkingAndBody(message)
    return extractHtmlCardBlocks(parsed.body)
}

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
    val voiceStyle = StminiThemeTokens.voiceStyle
    val cardThemeTokens = remember(palette, voiceStyle.fontSize) {
        val fontSizeSp = voiceStyle.fontSize.value.takeIf { it.isFinite() && it > 0f } ?: 15f
        SmartThemeCssTokens.fromPalette(palette, fontSizeSp = fontSizeSp)
    }
    val vm = remember(container) { ChatViewModel(container) }
    val vmState by vm.state.collectAsState()
    val replyProgress by vm.replyProgress.snapshot.collectAsState()
    val sessions by container.chatFacade.sessions.collectAsState()
    val active by container.chatFacade.activeSession.collectAsState()
    val stream by container.chatFacade.streamState.collectAsState()
    val speechState by container.speechFacade.playbackState.collectAsState()
    val imageConfig by container.imageGenFacade.config.collectAsState()
    val floorImagesMap by container.imageGenFacade.floorImages.collectAsState()
    val quickReplySummaries by container.resourceFacade.quickReplySets.collectAsState()
    val groups by container.groupFacade.groups.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val chatGenPrefs by container.chatGenPreferences.collectAsState()
    val extRuntimeState by container.extensionFacade.runtimeState.collectAsState()
    val extCfg = remember(extRuntimeState.settings) { ExtensionRuntimeConfig.fromDocument(extRuntimeState.settings) }
    val activePresetId by container.resourceFacade.activePresetId.collectAsState()
    val renderersActive = extCfg.tavernRendererEnabled || extCfg.xiaobaiCodeBlockRenderEnabled
    val collapseAllCodeBlocks = extCfg.tavernCodeBlockCollapseMode == CodeBlockCollapseMode.ALL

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
    val cardHeightsDp by container.webViewHostCoordinator.cardHeightsDp.collectAsState()
    val host = remember(context, container, generation) { container.createWebViewHost(context, generation) }

    var input by remember(chatId) { mutableStateOf(ChatDraftStore.get(chatId)) }
    LaunchedEffect(chatId, input) { ChatDraftStore.set(chatId, input) }
    LaunchedEffect(vm) {
        vm.effects.collect { effect ->
            if (effect is ChatEffect.InsertInput) {
                input = effect.text
                ChatDraftStore.set(chatId, effect.text)
            }
        }
    }
    DisposableEffect(container, vm) {
        onDispose { vm.close() }
    }

    var cardPanelExpanded by remember(chatId) { mutableStateOf(false) }
    var fullScreenCard by remember(chatId) { mutableStateOf(false) }
    var fullScreenHost by remember(chatId) { mutableStateOf<StminiWebViewHost?>(null) }
    var activeCardMessageId by remember(chatId) { mutableStateOf<MessageId?>(null) }
    var showCardSource by remember(chatId) { mutableStateOf(false) }
    val effectiveRenderDepth = effectiveMultiFloorRenderDepth(extCfg.tavernRenderDepth)
    val multiFloorPool = remember(chatId, generation, effectiveRenderDepth) { WebViewMultiFloorPool(effectiveRenderDepth) }
    var activeFloorIds by remember(chatId, generation, effectiveRenderDepth) { mutableStateOf<Set<String>>(emptySet()) }
    val floorHosts = remember(chatId, generation) { mutableStateMapOf<String, StminiWebViewHost>() }
    val floorRenderFingerprints = remember(chatId, generation) { mutableMapOf<String, String>() }
    val floatingHostState = remember(chatId, generation) { mutableStateOf<StminiWebViewHost?>(null) }
    var floatingExpanded by remember(chatId) { mutableStateOf(true) }
    var floatingDrag by remember(chatId) { mutableStateOf(Offset.Zero) }

    var showSessionSwitcher by remember { mutableStateOf(false) }
    var showResourceDialog by remember { mutableStateOf(false) }
    var showVariableDialog by remember { mutableStateOf(false) }
    var varInitialScope by remember { mutableStateOf(VariableScopeKind.CHAT) }
    var varTargetMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var showPromptPreview by remember { mutableStateOf(false) }
    var showWorldInfoTracer by remember { mutableStateOf(false) }
    var showIframeConsoleLog by remember { mutableStateOf(false) }
    val traceSnapshots by WorldInfoTraceStore.shared.snapshotsFlow.collectAsState()
    val lastTraceSnapshot: WorldInfoTurnTraceSnapshot? = traceSnapshots[chatId.value]
    var lightboxRecord by remember { mutableStateOf<FloorImageRecord?>(null) }
    var avatarLightbox by remember { mutableStateOf<CharacterSummary?>(null) }
    var editTarget by remember { mutableStateOf<ChatMessage?>(null) }
    val penHost = remember { BaiBaiPenHost() }
    val memoryAdvancedCfg by container.memoryAdvancedConfig.collectAsState()
    var floorSummaries by remember(chatId) { mutableStateOf<Map<MessageId, com.stmini.core.model.FloorInlineSummary>>(emptyMap()) }
    var floorSummaryRefreshTick by remember(chatId) { mutableStateOf(0) }
    var deleteTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var deleteSwipeTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var quickReplies by remember { mutableStateOf<List<QuickReplyChipItem>>(emptyList()) }
    var displayTexts by remember(chatId) { mutableStateOf<Map<MessageId, String>>(emptyMap()) }
    var resolvedActiveScripts by remember(chatId) { mutableStateOf<List<ResolvedScript>>(emptyList()) }
    var visibleScriptButtons by remember(chatId) { mutableStateOf<List<ResolvedScriptButton>>(emptyList()) }
    var embeddedCharacterTrees by remember(chatId) { mutableStateOf<List<RawJsonDocument>>(emptyList()) }
    var expandedActionMsgId by remember(chatId) { mutableStateOf<MessageId?>(null) }
    var xiaobaiToolsDialog by remember(chatId) { mutableStateOf<XiaobaiToolsDialog?>(null) }
    var showFloorDirectory by remember(chatId) { mutableStateOf(false) }
    var showStatsBookmarks by remember(chatId) { mutableStateOf(false) }
    var showBackgroundPicker by remember(chatId) { mutableStateOf(false) }
    var showCreativeDialog by remember(chatId) { mutableStateOf(false) }
    var swipePickerMessageId by remember(chatId) { mutableStateOf<MessageId?>(null) }
    var chatBookmarks by remember(chatId) { mutableStateOf<List<ChatBookmark>>(emptyList()) }
    var translations by remember(chatId) { mutableStateOf<Map<MessageId, com.stmini.core.model.MessageTranslationEntry>>(emptyMap()) }
    var showingTranslations by remember(chatId) { mutableStateOf<Set<MessageId>>(emptySet()) }
    var translatingIds by remember(chatId) { mutableStateOf<Set<MessageId>>(emptySet()) }
    val appearanceConfig by container.appearanceStore.config.collectAsState()
    val expressionConfig by container.expressionSpriteStore.config.collectAsState()
    val audioPlayerState by container.bgmAmbientPlayer.state.collectAsState()
    var spriteExpanded by remember(chatId) { mutableStateOf(false) }
    var composerCursor by remember(chatId) { mutableStateOf(input.length) }
    var externalCursorOffset by remember(chatId) { mutableStateOf<Int?>(null) }
    var autocompleteSuggestions by remember(chatId) { mutableStateOf<List<ChatAutocompleteSuggestion>>(emptyList()) }

    var searchOpen by remember(chatId) { mutableStateOf(false) }
    var searchQuery by remember(chatId) { mutableStateOf("") }
    var searchCursor by remember(chatId) { mutableStateOf(0) }

    val listState = rememberLazyListState()
    var didInitialScroll by remember(chatId) { mutableStateOf(false) }
    var lastMessageCount by remember(chatId) { mutableStateOf(0) }
    val imeBottomPx = WindowInsets.ime.getBottom(LocalDensity.current)

    val routeChat = if (active?.summary?.id == chatId) active else null
    LaunchedEffect(chatId, routeChat?.messages?.size, memoryAdvancedCfg.showFloorInlineSummary, floorSummaryRefreshTick) {
        if (!memoryAdvancedCfg.showFloorInlineSummary) {
            floorSummaries = emptyMap()
        } else {
            val loaded = (container.memoryFacade.listRecallAtoms(
                com.stmini.core.model.MemoryScopeKind.CHAT,
                chatId.value,
                com.stmini.core.model.PageRequest(limit = 200),
            ) as? DomainResult.Ok)?.value?.items.orEmpty()
            floorSummaries = com.stmini.core.engine.memory.FloorSummaryMapper
                .buildFloorSummaries(chatId.value, loaded)
                .associateBy { MessageId(it.messageId) }
        }
    }
    val resolvedBackground = remember(appearanceConfig, chatId, routeChat?.summary?.characterId) {
        container.appearanceStore.resolveBackground(chatId.value, routeChat?.summary?.characterId?.value)
    }
    val resolvedBackgroundBytes = remember(resolvedBackground?.blobKey) {
        resolvedBackground?.let { container.appearanceStore.readBackgroundBytes(it.blobKey) }
    }
    val bgImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取所选背景图片")
                    val name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "聊天背景" } ?: "聊天背景"
                    name to bytes
                }
            }
            val (name, bytes) = loaded.getOrElse {
                bannerText = it.message ?: "读取背景失败"; bannerError = true; return@launch
            }
            val currentBinding = appearanceConfig.chatBackgrounds[chatId.value]
            when (val r = container.appearanceStore.saveBackground(
                scope = com.stmini.app.platform.BackgroundScope.CHAT(chatId.value),
                fileName = name,
                bytes = bytes,
                opacity = currentBinding?.opacity ?: 0.28f,
                blurDp = currentBinding?.blurDp ?: 0f,
            )) {
                is DomainResult.Ok -> { bannerText = "已更新当前聊天背景"; bannerError = false }
                is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
            }
        }
    }
    LaunchedEffect(chatId, routeChat?.messages?.lastOrNull()?.id, routeChat?.messages?.lastOrNull()?.activeSwipeIndex) {
        val last = routeChat?.messages?.lastOrNull() ?: return@LaunchedEffect
        if (!last.role.equals("user", ignoreCase = true) && container.translateAndCaptionService.translationConfig.autoTranslateIncoming) {
            val existing = container.translateAndCaptionService.cachedEntry(chatId.value, last.id.value, last.activeSwipeIndex, last.text)
            if (existing != null) {
                translations = translations + (last.id to existing)
                showingTranslations = showingTranslations + last.id
            } else {
                translatingIds = translatingIds + last.id
                val res = container.translateAndCaptionService.autoTranslateIfEnabled(chatId.value, last.id.value, last.activeSwipeIndex, last.text)
                translatingIds = translatingIds - last.id
                val entry = (res as? DomainResult.Ok)?.value
                if (entry != null) {
                    translations = translations + (last.id to entry)
                    showingTranslations = showingTranslations + last.id
                    container.translateAndCaptionService.setShowTranslation(chatId.value, last.id.value, true)
                }
            }
        }
    }
    LaunchedEffect(chatId, routeChat?.summary?.revision, routeChat?.messages?.map { it.id to it.text }) {
        val current = routeChat ?: return@LaunchedEffect
        when (val rendered = container.chatFacade.renderMessagesForDisplay(chatId)) {
            is DomainResult.Ok -> displayTexts = rendered.value
            is DomainResult.Err -> displayTexts = current.messages.associate { it.id to it.text }
        }
    }
    val isStreaming = stream is GenerationStreamState.Streaming &&
        (stream as GenerationStreamState.Streaming).chatId == chatId
    val streamingRenderState = remember(vmState.streamingDraftText, isStreaming) {
        if (isStreaming && vmState.streamingDraftText.isNotBlank()) extractStreamingRenderState(vmState.streamingDraftText) else null
    }
    val streamingCardFloorId = remember(chatId, generation) { "streaming_${chatId.value}_$generation" }
    var streamingCardActive by remember(chatId, generation) { mutableStateOf(false) }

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

    fun buildCardInitContext(currentMessages: List<ChatMessage>, currentIndex: Int): JsonObject = buildJsonObject {
        put("currentMessageId", currentIndex)
        put("lastMessageId", (currentMessages.size - 1).coerceAtLeast(-1))
        put("chatId", chatId.value)
        avatarOwner?.id?.let { put("characterId", it.value) }
        put("characterName", activeCharacter?.name.orEmpty())
        put("characterAvatarUrl", WebViewLocalAssetRoutes.ACTIVE_CHAR_AVATAR_PATH)
        put("userName", "You")
        put("userAvatarUrl", WebViewLocalAssetRoutes.ACTIVE_USER_AVATAR_PATH)
        put("messages", JsonArray(currentMessages.mapIndexed { index, item ->
            buildJsonObject {
                put("message_id", index)
                put("id", item.id.value)
                put("role", item.role)
                put("name", item.speakerName)
                put("message", displayTexts[item.id] ?: item.text)
            }
        }))
        put("variables", buildJsonObject { put("scopes", buildJsonObject { }) })
    }

    LaunchedEffect(activeCharacter?.id, generation) {
        val id = activeCharacter?.id
        embeddedCharacterTrees = if (id == null) emptyList() else when (val detail = container.characterFacade.getCharacter(id)) {
            is DomainResult.Err -> emptyList()
            is DomainResult.Ok -> container.scriptTreeRepository.readCard(detail.value.rawDocument).trees
        }
    }
    val activeWorldbookIds = remember(routeChat?.boundWorldbookIds) {
        routeChat?.boundWorldbookIds?.map { it.value }.orEmpty()
    }
    LaunchedEffect(chatId, activeCharacter?.id, activePresetId?.value, activeWorldbookIds, embeddedCharacterTrees) {
        val resolved = container.scriptTreeRepository.resolveActiveScripts(
            characterId = activeCharacter?.id?.value,
            presetId = activePresetId?.value,
            worldbookIds = activeWorldbookIds,
            embeddedCharacterTrees = embeddedCharacterTrees,
        )
        val scripts = (resolved as? DomainResult.Ok)?.value ?: emptyList()
        resolvedActiveScripts = scripts
        visibleScriptButtons = ScriptTreeRepository.visibleButtonsFromActive(scripts)
    }
    val activeScriptContents = remember(resolvedActiveScripts) {
        resolvedActiveScripts.map { it.content }.filter { it.isNotBlank() }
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

    DisposableEffect(host, generation) {
        container.webViewHostCoordinator.attach(generation, host)
        onDispose { container.webViewHostCoordinator.detach(generation, host) }
    }
    LaunchedEffect(host, cardThemeTokens) {
        container.webViewHostCoordinator.updateThemeTokens(cardThemeTokens)
    }
    LaunchedEffect(host, avatarOwner?.id, routeChat?.activePersonaId) {
        container.webViewHostCoordinator.updateAssetContext(
            characterId = avatarOwner?.id,
            personaId = routeChat?.activePersonaId,
        )
    }
    DisposableEffect(container, chatId) {
        onDispose { container.speechFacade.stopChat(chatId) }
    }

    LaunchedEffect(chatId) {
        when (val res = vm.switchChat(chatId)) {
            is DomainResult.Err -> { bannerText = res.error.message; bannerError = true }
            is DomainResult.Ok -> Unit
        }
    }
    LaunchedEffect(stream, chatId) { vm.onStream(stream) }
    LaunchedEffect(replyProgress.active, replyProgress.chatId, chatId) {
        if (replyProgress.active && replyProgress.chatId == chatId) {
            while (true) {
                vm.replyProgress.tick(chatId)
                delay(250L)
            }
        }
    }
    LaunchedEffect(isStreaming, chatId) {
        if (isStreaming) {
            cardPanelExpanded = false
            activeCardMessageId = null
        }
    }
    LaunchedEffect(
        isStreaming,
        chatId,
        generation,
        renderersActive,
        hostStatus.state,
        streamingRenderState?.htmlFingerprint,
    ) {
        if (!isStreaming || !renderersActive) return@LaunchedEffect
        val state = streamingRenderState ?: return@LaunchedEffect
        val joinedHtml = state.htmlBlocks.joinToString("\n")
        if (joinedHtml.isBlank()) return@LaunchedEffect
        if (!WebViewBootstrapBuilder.isPureStreamingFragment(joinedHtml)) return@LaunchedEffect
        if (hostStatus.state != HostLifecycleState.READY) return@LaunchedEffect
        if (!streamingCardActive) {
            streamingCardActive = true
            val currentMessages = routeChat?.messages.orEmpty()
            val streamingInitContext = buildJsonObject {
                put("currentMessageId", -1)
                put("lastMessageId", (currentMessages.size - 1).coerceAtLeast(-1))
                put("chatId", chatId.value)
                avatarOwner?.id?.let { put("characterId", it.value) }
                put("characterName", activeCharacter?.name.orEmpty())
                put("characterAvatarUrl", WebViewLocalAssetRoutes.ACTIVE_CHAR_AVATAR_PATH)
                put("userName", "You")
                put("userAvatarUrl", WebViewLocalAssetRoutes.ACTIVE_USER_AVATAR_PATH)
                put("messages", JsonArray(currentMessages.mapIndexed { index, item ->
                    buildJsonObject {
                        put("message_id", index)
                        put("id", item.id.value)
                        put("role", item.role)
                        put("name", item.speakerName)
                        put("message", displayTexts[item.id] ?: item.text)
                    }
                }))
                put("variables", buildJsonObject { put("scopes", buildJsonObject { }) })
            }
            vm.render(
                WebViewRenderRequest(
                    floorId = streamingCardFloorId,
                    html = joinedHtml,
                    summary = "流式生成中",
                    chatId = chatId,
                    scripts = emptyList(),
                    initContext = streamingInitContext,
                    themeTokens = cardThemeTokens,
                ),
            )
        } else {
            container.webViewHostCoordinator.updateCardHtml(
                floorId = streamingCardFloorId,
                html = joinedHtml,
                scripts = emptyList(),
                allowFullReload = false,
            )
        }
    }
    LaunchedEffect(isStreaming, chatId, generation) {
        if (!isStreaming && streamingCardActive) {
            streamingCardActive = false
            container.webViewHostCoordinator.removeCard(streamingCardFloorId)
        }
    }
    LaunchedEffect(vmState.error) {
        vmState.error?.let { bannerText = it; bannerError = true }
    }

    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= total - 3
        }
    }

    LaunchedEffect(chatId, routeChat?.messages?.size) {
        val count = routeChat?.messages?.size ?: return@LaunchedEffect
        if (!didInitialScroll && count > 0) {
            didInitialScroll = true
            lastMessageCount = count
            listState.scrollToItem(count - 1, scrollOffset = Int.MAX_VALUE / 2)
        } else if (count > lastMessageCount) {
            val grew = count - lastMessageCount
            lastMessageCount = count
            if (grew > 0 && (chatGenPrefs.autoScrollOnSend || isNearBottom)) {
                val targetIndex = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(count - 1)
                listState.animateScrollToItem(targetIndex, scrollOffset = Int.MAX_VALUE / 2)
            }
        } else {
            lastMessageCount = count
        }
    }

    LaunchedEffect(chatId, isStreaming, vmState.streamingDraftText.length / 80, vmState.streamingDraftThinking.length / 120) {
        if (isStreaming && (isNearBottom || chatGenPrefs.autoScrollOnSend)) {
            val total = listState.layoutInfo.totalItemsCount
            if (total > 0) {
                listState.scrollToItem(total - 1, scrollOffset = Int.MAX_VALUE / 2)
            }
        }
    }

    LaunchedEffect(imeBottomPx) {
        if (imeBottomPx > 0 && isNearBottom) {
            val total = listState.layoutInfo.totalItemsCount
            if (total > 0) {
                listState.animateScrollToItem(total - 1, scrollOffset = Int.MAX_VALUE / 2)
            }
        }
    }

    val showScrollToBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 0 && lastVisible < total - 2
        }
    }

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
    LaunchedEffect(chatId, routeChat?.summary?.revision, showFloorDirectory, showStatsBookmarks) {
        chatBookmarks = vm.listChatBookmarks(chatId)
    }
    LaunchedEffect(input, composerCursor, chatId, quickReplies) {
        autocompleteSuggestions = if (input.isEmpty()) emptyList() else vm.autocompleteSuggestions(
            input = input,
            cursorIndex = composerCursor,
            quickReplyLabels = quickReplies.map { it.label },
            chatId = chatId,
        )
    }

    val recentHtmlFloorIds = remember(
        routeChat?.messages,
        displayTexts,
        renderersActive,
        extCfg.tavernIgnoreHiddenFloors,
        effectiveRenderDepth,
    ) {
        if (!renderersActive) emptyList()
        else {
            val found = mutableListOf<String>()
            val messages = routeChat?.messages.orEmpty()
            for (message in messages.asReversed()) {
                if (extCfg.tavernIgnoreHiddenFloors && message.isHidden) continue
                val rendered = displayTexts[message.id] ?: message.text
                val extracted = extractMessageHtml(displayMessage(message, rendered))
                if (extracted.htmlBlocks.isNotEmpty()) {
                    found += floorIdForMessage(message.id)
                    if (found.size >= effectiveRenderDepth) break
                }
            }
            found.asReversed()
        }
    }
    val anyFloorHtml = recentHtmlFloorIds.isNotEmpty()

    fun activateFloorCard(floorId: String) {
        multiFloorPool.expand(floorId)
        activeFloorIds = multiFloorPool.activeFloorIds().toSet()
    }
    fun collapseFloorCard(floorId: String) {
        multiFloorPool.collapse(floorId)
        activeFloorIds = multiFloorPool.activeFloorIds().toSet()
    }

    LaunchedEffect(chatId, generation, effectiveRenderDepth, recentHtmlFloorIds) {
        multiFloorPool.syncCandidates(recentHtmlFloorIds)
        activeFloorIds = multiFloorPool.activeFloorIds().toSet()
        if (recentHtmlFloorIds.isNotEmpty()) cardPanelExpanded = true
    }

    DisposableEffect(chatId, generation) {
        onDispose {
            floorHosts.keys.toList().forEach { floorId ->
                val host = floorHosts.remove(floorId) ?: return@forEach
                container.webViewHostCoordinator.removePoolCard(generation, host, floorId)
                container.webViewHostCoordinator.releasePoolHost(generation, host)
            }
            floorRenderFingerprints.clear()
            floatingHostState.value?.let { host ->
                container.webViewHostCoordinator.removePoolCard(generation, host, SESSION_FLOATING_FLOOR_ID)
                container.webViewHostCoordinator.releasePoolHost(generation, host)
                floatingHostState.value = null
            }
        }
    }

    LaunchedEffect(
        chatId,
        generation,
        activeFloorIds,
        routeChat?.messages,
        displayTexts,
        activeScriptContents,
        renderersActive,
        cardThemeTokens,
    ) {
        val desired = if (renderersActive) activeFloorIds else emptySet()
        for (floorId in floorHosts.keys.toList()) {
            if (floorId in desired) continue
            val host = floorHosts.remove(floorId) ?: continue
            container.webViewHostCoordinator.removePoolCard(generation, host, floorId)
            container.webViewHostCoordinator.releasePoolHost(generation, host)
            floorRenderFingerprints.remove(floorId)
        }
        if (!renderersActive) return@LaunchedEffect
        val messages = routeChat?.messages.orEmpty()
        if (messages.isEmpty()) return@LaunchedEffect
        for (floorId in desired) {
            val messageIdText = floorId.removePrefix("message_")
            val message = messages.firstOrNull { it.id.value == messageIdText } ?: continue
            val rendered = displayTexts[message.id] ?: message.text
            val extracted = extractMessageHtml(displayMessage(message, rendered))
            val joinedHtml = extracted.htmlBlocks.joinToString("\n").trim()
            if (joinedHtml.isEmpty()) continue
            val fingerprint = "${message.id.value}:${message.activeSwipeIndex}:${joinedHtml.hashCode()}:${activeScriptContents.hashCode()}"
            val existing = floorHosts[floorId]
            if (existing != null && floorRenderFingerprints[floorId] == fingerprint) continue
            val poolHost = existing ?: container.createWebViewHost(context, generation).also { created ->
                container.webViewHostCoordinator.adoptPoolHost(generation, created)
                floorHosts[floorId] = created
            }
            val msgIndex = messages.indexOfFirst { it.id == message.id }.coerceAtLeast(0)
            container.webViewHostCoordinator.renderOnHost(
                generation = generation,
                host = poolHost,
                request = WebViewRenderRequest(
                    floorId = floorId,
                    html = joinedHtml,
                    summary = message.speakerName,
                    chatId = chatId,
                    messageId = message.id,
                    swipeIndex = message.activeSwipeIndex,
                    scripts = activeScriptContents,
                    initContext = buildCardInitContext(messages, msgIndex),
                    themeTokens = cardThemeTokens,
                ),
            )
            floorRenderFingerprints[floorId] = fingerprint
        }
    }

    val shouldMountFloatingHost = SessionFloatingHostPolicy.shouldMount(
        hasActiveScripts = activeScriptContents.isNotEmpty(),
        hasFloorHtml = anyFloorHtml,
        renderersActive = renderersActive,
        tavernHelperEnabled = extCfg.tavernHelperEnabled,
        hasChat = routeChat != null,
    )
    LaunchedEffect(chatId, generation, shouldMountFloatingHost) {
        if (shouldMountFloatingHost) {
            if (floatingHostState.value == null) {
                val created = container.createWebViewHost(context, generation)
                container.webViewHostCoordinator.adoptPoolHost(generation, created)
                floatingHostState.value = created
            }
        } else {
            floatingHostState.value?.let { old ->
                container.webViewHostCoordinator.removePoolCard(generation, old, SESSION_FLOATING_FLOOR_ID)
                container.webViewHostCoordinator.releasePoolHost(generation, old)
                floatingHostState.value = null
            }
        }
    }
    val floatingHost = floatingHostState.value
    LaunchedEffect(chatId, generation, shouldMountFloatingHost, floatingHost, activeScriptContents, cardThemeTokens) {
        val host = floatingHost ?: return@LaunchedEffect
        if (!shouldMountFloatingHost) return@LaunchedEffect
        val currentMessages = routeChat?.messages.orEmpty()
        container.webViewHostCoordinator.renderOnHost(
            generation = generation,
            host = host,
            request = WebViewRenderRequest(
                floorId = SESSION_FLOATING_FLOOR_ID,
                html = "<div id=\"stmini-session-floating-root\"></div>",
                summary = "会话常驻脚本",
                chatId = chatId,
                scripts = activeScriptContents,
                initContext = buildCardInitContext(currentMessages, currentMessages.size - 1),
                themeTokens = cardThemeTokens,
            ),
        )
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
                        if (chatGenPrefs.autoScrollOnSend) {
                            val nextIdx = (listState.layoutInfo.totalItemsCount).coerceAtLeast(routeChat.messages.size)
                            listState.animateScrollToItem(nextIdx, scrollOffset = Int.MAX_VALUE / 2)
                        }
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
        activeGroup != null -> "群聊 · ${activeGroup.activationStrategy.labelZh()} · ${activeGroup.memberIds.size}人"
        activeCharacter != null -> activeCharacter.name
        else -> "对话"
    }

    Box(Modifier.fillMaxSize().background(palette.canvas)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            ChatTopBar(
                container = container,
                chatId = chatId,
                avatarOwner = avatarOwner,
                headerTitle = headerTitle,
                headerSub = headerSub,
                activeCharacter = activeCharacter,
                activeGroup = activeGroup,
                characters = characters,
                hasRouteChat = routeChat != null,
                searchOpen = searchOpen,
                cardPanelExpanded = cardPanelExpanded,
                showVariableShortcut = extCfg.xiaobaiShowVarEntryInChat,
                developerMode = extCfg.developerMode,
                activeWorldInfoCount = lastTraceSnapshot?.activeCount ?: 0,
                onOpenWorldInfoTracer = { showWorldInfoTracer = true },
                onOpenIframeConsoleLog = { showIframeConsoleLog = true },
                onBack = onBack,
                onAvatarClick = { avatarOwner?.let { avatarLightbox = it } },
                onEditCharacter = onEditCharacter,
                onEditGroup = onEditGroup,
                onOpenSessionSwitcher = { showSessionSwitcher = true },
                onNewChat = {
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
                onOpenResourceDialog = { showResourceDialog = true },
                onToggleSearch = { searchOpen = !searchOpen; if (!searchOpen) searchQuery = "" },
                onOpenVariables = {
                    varInitialScope = if (routeChat != null) VariableScopeKind.CHAT else VariableScopeKind.GLOBAL
                    varTargetMessage = null
                    showVariableDialog = true
                },
                onPreviewPrompt = {
                    scope.launch {
                        when (val r = vm.preview(chatId, input)) {
                            is DomainResult.Ok -> showPromptPreview = true
                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                        }
                    }
                },
                onDistillMemory = {
                    scope.launch {
                        when (val r = vm.distill(chatId)) {
                            is DomainResult.Ok -> { bannerText = "记忆蒸馏完成"; bannerError = false }
                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                        }
                    }
                },
                onToggleCardPanel = {
                    if (cardPanelExpanded) {
                        cardPanelExpanded = false
                        multiFloorPool.clear()
                        activeFloorIds = emptySet()
                    } else if (recentHtmlFloorIds.isNotEmpty()) {
                        cardPanelExpanded = true
                        multiFloorPool.syncCandidates(recentHtmlFloorIds)
                        activeFloorIds = multiFloorPool.activeFloorIds().toSet()
                    } else {
                        bannerText = "当前对话没有可展开的交互卡片"
                        bannerError = false
                    }
                },
                onRebuildHost = {
                    scope.launch { container.webViewHostCoordinator.requestRebuild("manual_rebuild") }
                },
                onTriggerGroupTurn = { memberId ->
                    scope.launch {
                        when (val r = container.chatFacade.triggerGroupTurn(chatId, memberId)) {
                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                            is DomainResult.Ok -> Unit
                        }
                    }
                },
                onOpenScheduledTasks = { xiaobaiToolsDialog = XiaobaiToolsDialog.TASKS },
                onOpenTemplates = { xiaobaiToolsDialog = XiaobaiToolsDialog.TEMPLATES },
                onOpenAudioPreview = { xiaobaiToolsDialog = XiaobaiToolsDialog.AUDIO_PREVIEW },
                onOpenFloorDirectory = { showFloorDirectory = true },
                onOpenStatsBookmarks = { showStatsBookmarks = true },
                onOpenBackgroundPicker = { showBackgroundPicker = true },
                onOpenCreativeSuite = { showCreativeDialog = true },
                onOpenWorldInfoRecommender = {
                    val allWbs = container.worldbookRepository.worldbooks.value
                    val boundId = routeChat?.boundWorldbookIds?.firstOrNull()
                    val targetWb = boundId?.let { id -> allWbs.firstOrNull { it.id == id } } ?: allWbs.firstOrNull()
                    if (targetWb == null) {
                        bannerText = "当前暂无可用世界书，请先在资源中心创建或导入世界书"
                        bannerError = false
                    } else {
                        com.stmini.app.feature.editors.WorldInfoRecommenderHost.open(
                            worldbookId = targetWb.id,
                            worldbookName = targetWb.name,
                        )
                    }
                },
            )

            ChatSearchBar(
                visible = searchOpen,
                query = searchQuery,
                matchCount = searchMatches.size,
                clampedCursor = clampedCursor,
                onQueryChange = { searchQuery = it },
                onPrev = {
                    if (searchMatches.isNotEmpty()) {
                        searchCursor = (clampedCursor - 1 + searchMatches.size) % searchMatches.size
                    }
                },
                onNext = {
                    if (searchMatches.isNotEmpty()) {
                        searchCursor = (clampedCursor + 1) % searchMatches.size
                    }
                },
                onClose = { searchOpen = false; searchQuery = "" },
            )
            HairlineDivider()

            bannerText?.let { msg ->
                Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                    StatusBanner(msg, isError = bannerError, onDismiss = { bannerText = null })
                }
            }

            val activeProgress = replyProgress.takeIf { it.active && it.chatId == chatId }
            if (isStreaming || activeProgress != null) {
                ReplyProgressIndicatorStrip(
                    snapshot = activeProgress,
                    fallbackThinking = vmState.streamingDraftThinking.isNotBlank(),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            if (audioPlayerState.bgm.playlist.isNotEmpty() || audioPlayerState.bgm.playing ||
                audioPlayerState.ambient.playlist.isNotEmpty() || audioPlayerState.ambient.playing
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.Start,
                ) {
                    ChatAudioMiniBar(
                        state = audioPlayerState,
                        onToggleBgm = {
                            if (audioPlayerState.bgm.playing) container.bgmAmbientPlayer.pause(com.stmini.core.model.AudioChannelKind.BGM)
                            else container.bgmAmbientPlayer.play(com.stmini.core.model.AudioChannelKind.BGM)
                        },
                        onToggleAmbient = {
                            if (audioPlayerState.ambient.playing) container.bgmAmbientPlayer.pause(com.stmini.core.model.AudioChannelKind.AMBIENT)
                            else container.bgmAmbientPlayer.play(com.stmini.core.model.AudioChannelKind.AMBIENT)
                        },
                        onOpenPlayer = { xiaobaiToolsDialog = XiaobaiToolsDialog.AUDIO_PREVIEW },
                    )
                }
            }

            val spriteCharId = activeCharacter?.id?.value ?: avatarOwner?.id?.value
            val latestAssistantText = remember(routeChat?.messages) {
                routeChat?.messages?.lastOrNull { !it.role.equals("user", ignoreCase = true) }?.text.orEmpty()
            }
            val resolvedSpriteBinding = remember(expressionConfig, spriteCharId, latestAssistantText) {
                if (spriteCharId.isNullOrBlank() || expressionConfig.displayMode == com.stmini.core.model.ExpressionDisplayMode.OFF) {
                    null
                } else {
                    val available = expressionConfig.spritesByCharacter[spriteCharId]?.keys.orEmpty()
                    val emotion = if (expressionConfig.autoDetectFromReply && latestAssistantText.isNotBlank()) {
                        com.stmini.core.engine.expression.ExpressionClassifier.detectEmotion(
                            replyText = latestAssistantText,
                            availableEmotions = available,
                            fallback = expressionConfig.defaultEmotion,
                        )
                    } else expressionConfig.defaultEmotion
                    container.expressionSpriteStore.resolveSprite(spriteCharId, emotion)
                }
            }
            val resolvedSpriteBytes = remember(resolvedSpriteBinding?.blobKey) {
                resolvedSpriteBinding?.let { container.expressionSpriteStore.readSpriteBytes(it.blobKey) }
            }
            if (resolvedSpriteBinding != null && resolvedSpriteBytes != null) {
                Box(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    contentAlignment = if (expressionConfig.displayMode == com.stmini.core.model.ExpressionDisplayMode.FLOATING) Alignment.CenterEnd else Alignment.Center,
                ) {
                    ChatExpressionSpriteOverlay(
                        spriteBytes = resolvedSpriteBytes,
                        characterName = activeCharacter?.name ?: avatarOwner?.name.orEmpty(),
                        emotionLabel = com.stmini.core.model.ExpressionCatalog.labelsZh[resolvedSpriteBinding.emotion] ?: resolvedSpriteBinding.emotion,
                        displayMode = expressionConfig.displayMode,
                        heightDp = expressionConfig.spriteHeightDp,
                        expanded = spriteExpanded,
                        onToggleExpanded = { spriteExpanded = !spriteExpanded },
                    )
                }
            }

            if (activeGroup != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.Start,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .clip(StminiShapes.Pill)
                            .background(if (vmState.groupAutoModeActive) palette.clay.copy(alpha = 0.18f) else palette.surfaceSunk)
                            .border(1.dp, if (vmState.groupAutoModeActive) palette.clay else palette.hairline, StminiShapes.Pill)
                            .clickable { vm.toggleGroupAutoMode(chatId) }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            if (vmState.groupAutoModeActive) "自动对话 · ${vmState.groupAutoModeTurnCount}/${vmState.groupAutoModeMaxTurns}" else "自动对话",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (vmState.groupAutoModeActive) palette.clay else palette.secondary,
                        )
                    }
                    if (vmState.groupAutoModeActive) {
                        Text(
                            "点击停止",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.tertiary,
                            modifier = Modifier.clickable { vm.stopGroupAutoMode() }.padding(start = 10.dp),
                        )
                    }
                }
            }

            ChatMessageList(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                container = container,
                routeChat = routeChat,
                listState = listState,
                highlightedIndex = highlightedIndex,
                expandedActionMsgId = expandedActionMsgId,
                currentFloorImages = currentFloorImages,
                imageConfig = imageConfig,
                speechState = speechState,
                streamingActive = vmState.activeChatId == chatId,
                streamingDraftThinking = vmState.streamingDraftThinking,
                streamingDraftText = vmState.streamingDraftText,
                streamingRenderState = streamingRenderState,
                streamingCardFloorId = streamingCardFloorId,
                streamingCardActive = streamingCardActive,
                showScrollToBottom = showScrollToBottom,
                host = host,
                hostGeneration = generation,
                hostStatus = hostStatus,
                cardHeightsDp = cardHeightsDp,
                cardPanelExpanded = cardPanelExpanded,
                fullScreenCard = fullScreenCard,
                onToggleFullScreen = { targetHost -> fullScreenHost = targetHost; fullScreenCard = true },
                activeCardMessageId = activeCardMessageId,
                activeFloorIds = activeFloorIds,
                floorHosts = floorHosts,
                onExpandFloorCard = { floorId -> activateFloorCard(floorId) },
                onCollapseFloorCard = { floorId -> collapseFloorCard(floorId) },
                renderedTexts = displayTexts,
                backgroundBinding = resolvedBackground,
                backgroundBytes = resolvedBackgroundBytes,
                translations = translations,
                showingTranslations = showingTranslations,
                translatingIds = translatingIds,
                showBilingualTranslation = container.translateAndCaptionService.translationConfig.showBothOriginalAndTranslation,
                floorSummaries = floorSummaries,
                onReDistillFloor = { msg ->
                    scope.launch {
                        bannerText = "正在重摘本楼记忆…"
                        bannerError = false
                        when (val r = container.memoryFacade.distillMemories(chatId, msg.id)) {
                            is DomainResult.Ok -> {
                                floorSummaryRefreshTick += 1
                                bannerText = "本楼记忆摘要已更新"
                                bannerError = false
                            }
                            is DomainResult.Err -> {
                                bannerText = r.error.message
                                bannerError = true
                            }
                        }
                    }
                },
                onOpenBaiBaiPen = { msg -> penHost.open(chatId.value, msg.id.value, msg.text) },
                onOpenFocusedImage = { msg -> BaiBaiImageHost.openFocusedExcerpt(chatId, msg.id, msg.text) },
                onTranslateClick = { msg, forceRefresh ->
                    val alreadyHas = translations[msg.id] != null && !forceRefresh
                    if (alreadyHas) {
                        val nextShow = msg.id !in showingTranslations
                        showingTranslations = if (nextShow) showingTranslations + msg.id else showingTranslations - msg.id
                        scope.launch { container.translateAndCaptionService.setShowTranslation(chatId.value, msg.id.value, nextShow) }
                    } else {
                        scope.launch {
                            translatingIds = translatingIds + msg.id
                            val swipeIdx = if (msg.role.equals("user", ignoreCase = true)) -1 else msg.activeSwipeIndex
                            when (val r = container.translateAndCaptionService.translateMessage(chatId.value, msg.id.value, swipeIdx, msg.text, forceRefresh = forceRefresh)) {
                                is DomainResult.Ok -> {
                                    translations = translations + (msg.id to r.value)
                                    showingTranslations = showingTranslations + msg.id
                                    container.translateAndCaptionService.setShowTranslation(chatId.value, msg.id.value, true)
                                }
                                is DomainResult.Err -> {
                                    bannerText = r.error.message; bannerError = true
                                }
                            }
                            translatingIds = translatingIds - msg.id
                        }
                    }
                },
                onHideTranslation = { msgId ->
                    showingTranslations = showingTranslations - msgId
                    scope.launch { container.translateAndCaptionService.setShowTranslation(chatId.value, msgId.value, false) }
                },
                showCardSource = showCardSource,
                characters = characters,
                sessionCharacter = activeCharacter,
                renderersActive = renderersActive,
                collapseAllCodeBlocks = collapseAllCodeBlocks,
                collapseThinkingByDefault = chatGenPrefs.collapseThinkingByDefault,
                compactBorder = extCfg.xiaobaiCompactBorder,
                maxCardHeightDp = extCfg.tavernMaxCardHeightDp,
                developerMode = extCfg.developerMode,
                onToggleActions = { msgId ->
                    expandedActionMsgId = if (expandedActionMsgId == msgId) null else msgId
                },
                onCopy = { text ->
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("message", text))) }
                    bannerText = "已复制"; bannerError = false
                },
                onEdit = { editTarget = it },
                onFork = { msg -> scope.launch { vm.fork(chatId, msg.id) } },
                onDelete = { deleteTarget = it },
                onRegenerate = { msg -> scope.launch { vm.regenerate(chatId, msg.id) } },
                onOpenSwipePicker = { msg -> swipePickerMessageId = msg.id },
                onSwipe = { msg, targetIdx ->
                    scope.launch {
                        when (val r = vm.swipe(chatId, msg.id, targetIdx)) {
                            is DomainResult.Ok -> vm.openSession(chatId)
                            is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                        }
                    }
                },
                onDeleteSwipe = { deleteSwipeTarget = it },
                onToggleSpeech = { msg -> scope.launch { vm.toggleSpeech(chatId, msg) } },
                onEditFloorVar = { msg ->
                    varInitialScope = VariableScopeKind.MESSAGE
                    varTargetMessage = msg
                    showVariableDialog = true
                },
                onPlanImage = { msg ->
                    scope.launch {
                        bannerText = "正在为本楼候选 #${msg.activeSwipeIndex + 1} 规划配图…"
                        bannerError = false
                        when (val planned = container.imageGenFacade.plan(
                            chatId = chatId,
                            messageId = msg.id,
                            reply = msg.text,
                            manual = true,
                            swipeIndex = msg.activeSwipeIndex,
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
                onRenderCard = { msg, _ ->
                    activeCardMessageId = msg.id
                    cardPanelExpanded = true
                    activateFloorCard(floorIdForMessage(msg.id))
                },
                onToggleCardSource = { showCardSource = !showCardSource },
                onRebuildHost = {
                    scope.launch { container.webViewHostCoordinator.requestRebuild("card_panel_rebuild") }
                },
                onCollapseCard = { cardPanelExpanded = false },
                onOpenLightbox = { lightboxRecord = it },
                onCancelImage = { recId -> scope.launch { container.imageGenFacade.cancel(recId) } },
                onRetryImage = { recId -> scope.launch { container.imageGenFacade.regenerate(recId) } },
                onScrollToBottom = {
                    val last = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                    scope.launch { listState.animateScrollToItem(last) }
                },
            )

            if (visibleScriptButtons.isNotEmpty()) {
                ScriptQuickButtonBar(
                    buttons = visibleScriptButtons,
                    onClick = { button ->
                        container.webViewHostCoordinator.broadcastScriptEvent(
                            name = button.eventName,
                            payload = buildJsonObject {
                                put("scriptId", button.scriptId)
                                put("buttonName", button.name)
                                put("event", button.eventName)
                            },
                        )
                    },
                )
            }

            ChatBottomComposer(
                container = container,
                input = input,
                quickReplies = quickReplies,
                pendingAttachments = vmState.pendingAttachments,
                isStreaming = isStreaming,
                canContinue = input.isBlank() && vmState.pendingAttachments.isEmpty() &&
                    !isStreaming && routeChat != null && routeChat.messages.isNotEmpty(),
                isGroup = activeGroup != null,
                enterToSend = chatGenPrefs.enterToSend,
                suggestions = autocompleteSuggestions,
                externalCursorOffset = externalCursorOffset,
                onCursorChange = { composerCursor = it },
                onSelectSuggestion = { suggestion ->
                    val (nextText, nextCursor) = vm.applyAutocomplete(input, suggestion)
                    input = nextText
                    externalCursorOffset = nextCursor
                    composerCursor = nextCursor
                    ChatDraftStore.set(chatId, nextText)
                },
                onInputChange = { input = it },
                onQuickReplyClick = { qr ->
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
                },
                onRemoveAttachment = { vm.removeAttachment(it) },
                onPickAttachment = {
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
                onSend = { sendCurrentText() },
                onStop = { scope.launch { vm.cancel(chatId) } },
                onContinue = { triggerContinue() },
            )
        }

        if (shouldMountFloatingHost && floatingHost != null) {
            FloatingSessionScriptOverlay(
                host = floatingHost,
                expanded = floatingExpanded,
                onToggleExpanded = { floatingExpanded = !floatingExpanded },
                dragOffset = floatingDrag,
                onDrag = { delta -> floatingDrag += delta },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 148.dp),
            )
        }
    }

    val routeSnapshot = routeChat
    if (showFloorDirectory && routeSnapshot != null) {
        FloorDirectoryDialog(
            snapshot = routeSnapshot,
            onJumpToFloor = { index ->
                showFloorDirectory = false
                scope.launch { listState.animateScrollToItem(index.coerceIn(0, (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))) }
            },
            onBranchFromFloor = { messageId ->
                showFloorDirectory = false
                scope.launch {
                    when (val r = vm.fork(chatId, messageId)) {
                        is DomainResult.Ok -> onOpenChat(r.value.summary.id)
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                    }
                }
            },
            onToggleBookmark = { messageId ->
                scope.launch { vm.toggleMessageBookmark(chatId, messageId) }
            },
            onDismiss = { showFloorDirectory = false },
        )
    }

    if (showStatsBookmarks && routeSnapshot != null) {
        ChatStatsAndBookmarksDialog(
            snapshot = routeSnapshot,
            bookmarks = chatBookmarks,
            onJumpToFloor = { index ->
                showStatsBookmarks = false
                scope.launch { listState.animateScrollToItem(index.coerceIn(0, (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))) }
            },
            onBranchFromMessage = { messageId ->
                showStatsBookmarks = false
                scope.launch {
                    when (val r = vm.fork(chatId, messageId)) {
                        is DomainResult.Ok -> onOpenChat(r.value.summary.id)
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                    }
                }
            },
            onRemoveBookmark = { bookmarkId ->
                scope.launch { vm.removeChatBookmark(chatId, bookmarkId) }
            },
            onAddBookmark = { messageId, title, note ->
                scope.launch { vm.addChatBookmark(chatId, messageId, title, note) }
            },
            onCreateFromTemplate = {
                showStatsBookmarks = false
                scope.launch {
                    when (val r = vm.createChatFromTemplate(chatId)) {
                        is DomainResult.Ok -> onOpenChat(r.value.summary.id)
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                    }
                }
            },
            onDismiss = { showStatsBookmarks = false },
        )
    }

    val swipePickerTarget = swipePickerMessageId?.let { id -> routeSnapshot?.messages?.firstOrNull { it.id == id } }
    if (swipePickerTarget != null) {
        SwipePickerDialog(
            message = swipePickerTarget,
            onSelect = { index ->
                swipePickerMessageId = null
                scope.launch {
                    when (val r = vm.swipe(chatId, swipePickerTarget.id, index)) {
                        is DomainResult.Ok -> vm.openSession(chatId)
                        is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                    }
                }
            },
            onDelete = { index ->
                scope.launch {
                    container.chatFacade.deleteSwipe(chatId, swipePickerTarget.id, index)
                    vm.openSession(chatId)
                    swipePickerMessageId = null
                }
            },
            onDismiss = { swipePickerMessageId = null },
        )
    }

    if (fullScreenCard && (fullScreenHost != null || activeCardMessageId != null)) {
        val displayedHost = fullScreenHost ?: host
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            BindWebView(host = displayedHost, modifier = Modifier.fillMaxSize())
            Text(
                "退出",
                color = Color.White.copy(alpha = 0.82f),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(10.dp)
                    .background(Color.Black.copy(alpha = 0.32f), CircleShape)
                    .clickable { fullScreenCard = false }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
    }

    ChatDialogsHost(
        container = container,
        chatId = chatId,
        sessions = sessions,
        routeChat = routeChat,
        activeCharacter = activeCharacter,
        activeGroup = activeGroup,
        promptPreview = vmState.promptPreview,
        promptSegmentSources = lastTraceSnapshot?.promptSources.orEmpty(),
        worldInfoTraceSnapshot = lastTraceSnapshot,
        showWorldInfoTracer = showWorldInfoTracer,
        showIframeConsoleLog = showIframeConsoleLog,
        onDismissWorldInfoTracer = { showWorldInfoTracer = false },
        onDismissIframeConsoleLog = { showIframeConsoleLog = false },
        showSessionSwitcher = showSessionSwitcher,
        showResourceDialog = showResourceDialog,
        showVariableDialog = showVariableDialog,
        varInitialScope = varInitialScope,
        varTargetMessage = varTargetMessage,
        showPromptPreview = showPromptPreview,
        avatarLightbox = avatarLightbox,
        editTarget = editTarget,
        deleteTarget = deleteTarget,
        deleteSwipeTarget = deleteSwipeTarget,
        lightboxRecord = lightboxRecord,
        onBack = onBack,
        onOpenChat = onOpenChat,
        onBanner = { msg, err -> bannerText = msg; bannerError = err },
        onDismissSessionSwitcher = { showSessionSwitcher = false },
        onDismissResourceDialog = { showResourceDialog = false },
        onDismissVariableDialog = { showVariableDialog = false },
        onDismissPromptPreview = { showPromptPreview = false },
        onDismissAvatarLightbox = { avatarLightbox = null },
        onDismissEdit = { editTarget = null },
        onSaveEdit = { target, draft ->
            val session = routeChat ?: return@ChatDialogsHost
            editTarget = null
            scope.launch {
                when (val r = vm.editMessage(chatId, target.id, session.summary.revision, draft)) {
                    is DomainResult.Ok -> {
                        container.imageGenFacade.relocateFloorAnchors(chatId, target.id, draft)
                        vm.openSession(chatId)
                    }
                    is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                }
            }
        },
        onDismissDelete = { deleteTarget = null },
        onConfirmDelete = { target ->
            deleteTarget = null
            scope.launch {
                when (val r = vm.deleteMessage(chatId, target.id)) {
                    is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                    is DomainResult.Ok -> Unit
                }
            }
        },
        onDismissDeleteSwipe = { deleteSwipeTarget = null },
        onConfirmDeleteSwipe = { target ->
            deleteSwipeTarget = null
            scope.launch {
                when (val r = container.chatFacade.deleteSwipe(chatId, target.id, target.activeSwipeIndex)) {
                    is DomainResult.Ok -> { vm.openSession(chatId); bannerText = "已删除当前候选"; bannerError = false }
                    is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                }
            }
        },
        onDismissLightbox = { lightboxRecord = null },
        onSaveImageToSaf = { rec ->
            pendingSaveImage = rec
            saveImageLauncher.launch("stmini_${rec.id}.png")
        },
        onRegenerateImage = { rec -> scope.launch { container.imageGenFacade.regenerate(rec.id) } },
        onEditAndRegenerateImage = { r, p, nl -> scope.launch { container.imageGenFacade.editAndRegenerate(r.id, p, nl) } },
        onRewriteImagePrompt = { rec -> scope.launch { container.imageGenFacade.rewritePrompt(rec.id) } },
        onDeleteSingleImage = { rec ->
            scope.launch {
                when (val r = container.imageGenFacade.deleteFloorImage(rec.chatId, rec.id)) {
                    is DomainResult.Ok -> { bannerText = "已删除单张配图"; bannerError = false }
                    is DomainResult.Err -> { bannerText = r.error.message; bannerError = true }
                }
            }
        },
    )
    XiaobaiTasksAndTemplatesHost(
        dialog = xiaobaiToolsDialog,
        viewModel = vm,
        container = container,
        chatId = chatId,
        characterId = routeChat?.summary?.characterId ?: activeCharacter?.id,
        presetId = activePresetId,
        currentMessage = routeChat?.messages?.lastOrNull { it.role.equals("assistant", true) } ?: routeChat?.messages?.lastOrNull(),
        onInsertText = { text ->
            input = text
            ChatDraftStore.set(chatId, text)
        },
        onDismiss = { xiaobaiToolsDialog = null },
        onBanner = { msg, err -> bannerText = msg; bannerError = err },
        audioPlayer = container.bgmAmbientPlayer,
    )
    BaiBaiImageDialogsHost(
        container = container,
        onMessage = { msg, err -> bannerText = msg; bannerError = err },
    )
    penHost.pending?.let { req ->
        BaiBaiPenDialog(
            chatId = req.chatId,
            messageId = req.messageId,
            fullText = req.fullText,
            penService = container.baiBaiPenService,
            onApplyNewText = { updated ->
                val session = routeChat
                penHost.close()
                if (session != null) {
                    scope.launch {
                        val msgId = MessageId(req.messageId)
                        when (val r = vm.editMessage(chatId, msgId, session.summary.revision, updated)) {
                            is DomainResult.Ok -> {
                                container.imageGenFacade.relocateFloorAnchors(chatId, msgId, updated)
                                vm.openSession(chatId)
                                bannerText = "已应用柏宝砚局部改写"
                                bannerError = false
                            }
                            is DomainResult.Err -> {
                                bannerText = r.error.message
                                bannerError = true
                            }
                        }
                    }
                }
            },
            onDismiss = { penHost.close() },
        )
    }

    com.stmini.app.feature.editors.WorldInfoRecommenderDialogHost(container)
    if (showCreativeDialog) {
        com.stmini.app.feature.resources.XiaobaiCreativeDialog(
            container = container,
            chatId = chatId.value,
            onDismiss = { showCreativeDialog = false },
        )
    }

    StscriptInteractionHost(vm)
    if (showBackgroundPicker) {
        ChatBackgroundPickerDialog(
            scopeLabel = routeChat?.summary?.title ?: "当前聊天",
            currentBinding = appearanceConfig.chatBackgrounds[chatId.value],
            globalBinding = appearanceConfig.globalBackground,
            onDismiss = { showBackgroundPicker = false },
            onPickImage = { bgImagePicker.launch("image/*") },
            onClear = {
                container.appearanceStore.clearBackground(com.stmini.app.platform.BackgroundScope.CHAT(chatId.value))
                bannerText = "已清除当前聊天背景"; bannerError = false
            },
            onStyleChange = { opacity, blurDp ->
                container.appearanceStore.updateBackgroundStyle(
                    com.stmini.app.platform.BackgroundScope.CHAT(chatId.value),
                    opacity = opacity,
                    blurDp = blurDp,
                )
            },
            onResetToGlobal = {
                container.appearanceStore.clearBackground(com.stmini.app.platform.BackgroundScope.CHAT(chatId.value))
                bannerText = "已恢复继承全局背景"; bannerError = false
            },
        )
    }
}

@Composable
private fun ReplyProgressIndicatorStrip(
    snapshot: XiaobaiReplyProgressSnapshot?,
    fallbackThinking: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    val statusText = snapshot?.statusText?.takeIf { it.isNotBlank() }
        ?: if (fallbackThinking) "思考中…" else "正在回复…"
    val meta = buildString {
        if (snapshot != null && snapshot.estimatedTokens > 0) {
            append("约 ").append(snapshot.estimatedTokens).append(" tokens · ")
        }
        append(formatReplyProgressDuration(snapshot?.elapsedMs ?: 0L))
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(StminiShapes.Pill)
            .background(palette.surfaceSunk.copy(alpha = 0.78f))
            .border(1.dp, palette.hairline, StminiShapes.Pill)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(palette.clay))
        Text(
            statusText,
            style = MaterialTheme.typography.labelMedium,
            color = palette.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            meta,
            style = MaterialTheme.typography.labelSmall,
            color = palette.tertiary,
            maxLines = 1,
        )
    }
}

@Composable
private fun ChatTopBar(
    container: StminiAppContainer,
    chatId: ChatId,
    avatarOwner: CharacterSummary?,
    headerTitle: String,
    headerSub: String,
    activeCharacter: CharacterSummary?,
    activeGroup: GroupSummary?,
    characters: List<CharacterSummary>,
    hasRouteChat: Boolean,
    searchOpen: Boolean,
    cardPanelExpanded: Boolean,
    showVariableShortcut: Boolean = false,
    developerMode: Boolean = false,
    activeWorldInfoCount: Int = 0,
    onOpenWorldInfoTracer: () -> Unit = {},
    onOpenIframeConsoleLog: () -> Unit = {},
    onBack: () -> Unit,
    onAvatarClick: () -> Unit,
    onEditCharacter: ((CharacterId) -> Unit)?,
    onEditGroup: ((GroupId) -> Unit)?,
    onOpenSessionSwitcher: () -> Unit,
    onNewChat: () -> Unit,
    onOpenResourceDialog: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenVariables: () -> Unit,
    onPreviewPrompt: () -> Unit,
    onDistillMemory: () -> Unit,
    onToggleCardPanel: () -> Unit,
    onRebuildHost: () -> Unit,
    onTriggerGroupTurn: (CharacterId?) -> Unit,
    onOpenScheduledTasks: () -> Unit = {},
    onOpenTemplates: () -> Unit = {},
    onOpenAudioPreview: () -> Unit = {},
    onOpenFloorDirectory: () -> Unit = {},
    onOpenStatsBookmarks: () -> Unit = {},
    onOpenBackgroundPicker: () -> Unit = {},
    onOpenCreativeSuite: () -> Unit = {},
    onOpenWorldInfoRecommender: () -> Unit = {},
) {
    val palette = StminiThemeTokens.palette
    var showTitleMenu by remember(chatId) { mutableStateOf(false) }
    var showOverflowMenu by remember(chatId) { mutableStateOf(false) }
    var showGroupTurnMenu by remember(chatId) { mutableStateOf(false) }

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
            size = 42.dp,
            shape = StminiShapes.Medium,
            targetPx = 168,
            onClick = onAvatarClick,
        )
        Box(Modifier.weight(1f)) {
            val showSub = headerSub.isNotBlank() && !headerSub.equals(headerTitle, ignoreCase = true)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(StminiShapes.Small)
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
                if (showSub) {
                    Text(
                        text = headerSub,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.tertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            DropdownMenu(
                expanded = showTitleMenu,
                onDismissRequest = { showTitleMenu = false },
                containerColor = palette.surface,
                shape = StminiShapes.Medium,
                border = BorderStroke(1.dp, palette.hairline),
            ) {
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
                    onClick = { showTitleMenu = false; onOpenSessionSwitcher() },
                )
                if (activeCharacter != null || activeGroup != null) {
                    DropdownMenuItem(
                        text = { Text("新开一段对话") },
                        onClick = { showTitleMenu = false; onNewChat() },
                    )
                }
                if (hasRouteChat) {
                    DropdownMenuItem(
                        text = { Text("绑定本会话人设 / 世界书") },
                        onClick = { showTitleMenu = false; onOpenResourceDialog() },
                    )
                }
            }
        }
        IconButton(onClick = onToggleSearch, modifier = Modifier.size(36.dp)) {
            Icon(
                StminiIcons.Search,
                contentDescription = "聊天内搜索",
                tint = if (searchOpen) palette.clay else palette.secondary,
                modifier = Modifier.size(18.dp),
            )
        }
        if (activeWorldInfoCount > 0) {
            Text(
                "世界书 $activeWorldInfoCount",
                style = MaterialTheme.typography.labelMedium,
                color = palette.clay,
                modifier = Modifier
                    .clip(StminiShapes.Pill)
                    .background(palette.clay.copy(alpha = 0.14f))
                    .clickable(onClick = onOpenWorldInfoTracer)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
        if (showVariableShortcut) {
            Text(
                "变量",
                style = MaterialTheme.typography.labelMedium,
                color = palette.secondary,
                modifier = Modifier
                    .clip(StminiShapes.Pill)
                    .clickable(onClick = onOpenVariables)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
        Box {
            IconButton(onClick = { showOverflowMenu = true }, modifier = Modifier.size(36.dp)) {
                Icon(StminiIcons.More, contentDescription = "更多操作", tint = palette.ink, modifier = Modifier.size(18.dp))
            }
            DropdownMenu(
                expanded = showOverflowMenu,
                onDismissRequest = { showOverflowMenu = false },
                containerColor = palette.surface,
                shape = StminiShapes.Medium,
                border = BorderStroke(1.dp, palette.hairline),
            ) {
                if (activeGroup != null && hasRouteChat) {
                    DropdownMenuItem(
                        text = { Text("群聊下一轮") },
                        onClick = { showOverflowMenu = false; showGroupTurnMenu = true },
                    )
                }
                if (hasRouteChat) {
                    DropdownMenuItem(
                        text = { Text("楼层目录") },
                        onClick = { showOverflowMenu = false; onOpenFloorDirectory() },
                    )
                    DropdownMenuItem(
                        text = { Text("会话统计与书签") },
                        onClick = { showOverflowMenu = false; onOpenStatsBookmarks() },
                    )
                    DropdownMenuItem(
                        text = { Text("聊天背景") },
                        onClick = { showOverflowMenu = false; onOpenBackgroundPicker() },
                    )
                    DropdownMenuItem(
                        text = { Text("AI 推荐世界书") },
                        onClick = { showOverflowMenu = false; onOpenWorldInfoRecommender() },
                    )
                    DropdownMenuItem(
                        text = { Text("剧情创作（大纲 / Ena）") },
                        onClick = { showOverflowMenu = false; onOpenCreativeSuite() },
                    )
                    DropdownMenuItem(
                        text = { Text("会话资源绑定") },
                        onClick = { showOverflowMenu = false; onOpenResourceDialog() },
                    )
                    if (developerMode) {
                        DropdownMenuItem(
                            text = { Text("查看提示词") },
                            onClick = { showOverflowMenu = false; onPreviewPrompt() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("蒸馏当前记忆") },
                        onClick = { showOverflowMenu = false; onDistillMemory() },
                    )
                }
                DropdownMenuItem(
                    text = { Text("循环任务") },
                    onClick = { showOverflowMenu = false; onOpenScheduledTasks() },
                )
                DropdownMenuItem(
                    text = { Text("消息模板") },
                    onClick = { showOverflowMenu = false; onOpenTemplates() },
                )
                DropdownMenuItem(
                    text = { Text("世界书激活追踪") },
                    onClick = { showOverflowMenu = false; onOpenWorldInfoTracer() },
                )
                DropdownMenuItem(
                    text = { Text("卡片运行日志") },
                    onClick = { showOverflowMenu = false; onOpenIframeConsoleLog() },
                )
                DropdownMenuItem(
                    text = { Text("消息预览与音频") },
                    onClick = { showOverflowMenu = false; onOpenAudioPreview() },
                )
                DropdownMenuItem(
                    text = { Text(if (cardPanelExpanded) "收起交互卡片" else "展开交互卡片") },
                    onClick = { showOverflowMenu = false; onToggleCardPanel() },
                )
                if (developerMode) {
                    DropdownMenuItem(
                        text = { Text("重建卡片宿主") },
                        onClick = { showOverflowMenu = false; onRebuildHost() },
                    )
                }
            }
            DropdownMenu(
                expanded = showGroupTurnMenu,
                onDismissRequest = { showGroupTurnMenu = false },
                containerColor = palette.surface,
                shape = StminiShapes.Medium,
                border = BorderStroke(1.dp, palette.hairline),
            ) {
                DropdownMenuItem(
                    text = { Text("自动选择发言者") },
                    onClick = { showGroupTurnMenu = false; onTriggerGroupTurn(null) },
                )
                activeGroup?.memberIds?.forEach { memberId ->
                    val name = characters.firstOrNull { it.id == memberId }?.name ?: memberId.value
                    DropdownMenuItem(
                        text = { Text("指定：$name") },
                        onClick = { showGroupTurnMenu = false; onTriggerGroupTurn(memberId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatSearchBar(
    visible: Boolean,
    query: String,
    matchCount: Int,
    clampedCursor: Int,
    onQueryChange: (String) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    AnimatedVisibility(visible = visible) {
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
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = "搜索当前聊天内容…",
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (matchCount == 0) "0 / 0" else "${clampedCursor + 1} / $matchCount",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.secondary,
                )
                IconButton(onClick = onPrev, enabled = matchCount > 0, modifier = Modifier.size(30.dp)) {
                    Icon(StminiIcons.ChevronUp, contentDescription = "上一条匹配", tint = palette.ink, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = onNext, enabled = matchCount > 0, modifier = Modifier.size(30.dp)) {
                    Icon(StminiIcons.ChevronDown, contentDescription = "下一条匹配", tint = palette.ink, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(30.dp)) {
                    Icon(StminiIcons.Close, contentDescription = "关闭搜索", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun ChatMessageList(
    modifier: Modifier,
    container: StminiAppContainer,
    routeChat: ChatSessionSnapshot?,
    listState: LazyListState,
    highlightedIndex: Int,
    expandedActionMsgId: MessageId?,
    currentFloorImages: List<FloorImageRecord>,
    imageConfig: ImageGenConfig,
    speechState: SpeechPlaybackState,
    streamingActive: Boolean,
    streamingDraftThinking: String,
    streamingDraftText: String,
    showScrollToBottom: Boolean,
    host: StminiWebViewHost,
    hostGeneration: Long,
    hostStatus: WebViewHostStatus,
    cardHeightsDp: Map<String, Int>,
    cardPanelExpanded: Boolean,
    fullScreenCard: Boolean = false,
    onToggleFullScreen: (StminiWebViewHost) -> Unit = {},
    activeCardMessageId: MessageId?,
    activeFloorIds: Set<String> = emptySet(),
    floorHosts: Map<String, StminiWebViewHost> = emptyMap(),
    onExpandFloorCard: (String) -> Unit = {},
    onCollapseFloorCard: (String) -> Unit = {},
    renderedTexts: Map<MessageId, String> = emptyMap(),
    backgroundBinding: com.stmini.app.platform.ChatBackgroundBinding? = null,
    backgroundBytes: ByteArray? = null,
    translations: Map<MessageId, com.stmini.core.model.MessageTranslationEntry> = emptyMap(),
    showingTranslations: Set<MessageId> = emptySet(),
    translatingIds: Set<MessageId> = emptySet(),
    showBilingualTranslation: Boolean = false,
    floorSummaries: Map<MessageId, com.stmini.core.model.FloorInlineSummary> = emptyMap(),
    onReDistillFloor: (ChatMessage) -> Unit = {},
    onOpenBaiBaiPen: (ChatMessage) -> Unit = {},
    onOpenFocusedImage: (ChatMessage) -> Unit = {},
    onTranslateClick: (ChatMessage, Boolean) -> Unit = { _, _ -> },
    onHideTranslation: (MessageId) -> Unit = {},
    showCardSource: Boolean,
    characters: List<CharacterSummary> = emptyList(),
    sessionCharacter: CharacterSummary? = null,
    renderersActive: Boolean = true,
    collapseAllCodeBlocks: Boolean = false,
    collapseThinkingByDefault: Boolean = true,
    compactBorder: Boolean = false,
    maxCardHeightDp: Int = 720,
    developerMode: Boolean = false,
    onToggleActions: (MessageId) -> Unit,
    onCopy: (String) -> Unit,
    onEdit: (ChatMessage) -> Unit,
    onFork: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onRegenerate: (ChatMessage) -> Unit,
    onSwipe: (ChatMessage, Int) -> Unit,
    onDeleteSwipe: (ChatMessage) -> Unit,
    onOpenSwipePicker: (ChatMessage) -> Unit = {},
    onToggleSpeech: (ChatMessage) -> Unit,
    onEditFloorVar: (ChatMessage) -> Unit,
    onPlanImage: (ChatMessage) -> Unit,
    onRenderCard: (ChatMessage, String) -> Unit,
    onToggleCardSource: () -> Unit,
    onRebuildHost: () -> Unit,
    onCollapseCard: () -> Unit,
    onOpenLightbox: (FloorImageRecord) -> Unit,
    onCancelImage: (String) -> Unit,
    onRetryImage: (String) -> Unit,
    onScrollToBottom: () -> Unit,
    streamingRenderState: StreamingRenderState? = null,
    streamingCardFloorId: String? = null,
    streamingCardActive: Boolean = false,
) {
    val palette = StminiThemeTokens.palette
    Box(modifier) {
        if (backgroundBinding != null && backgroundBytes != null) {
            ChatBackgroundLayer(
                backgroundBytes = backgroundBytes,
                opacity = backgroundBinding.opacity,
                blurDp = backgroundBinding.blurDp,
                blobKey = backgroundBinding.blobKey,
            )
        }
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
            val horizPad = if (compactBorder) 8.dp else 20.dp
            val characterById = remember(characters) { characters.associateBy { it.id } }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = horizPad, end = horizPad, top = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(if (compactBorder) 14.dp else 20.dp),
            ) {
                itemsIndexed(routeChat.messages, key = { _, m -> m.id.value }) { index, message ->
                    val isUser = message.role.equals("user", ignoreCase = true)
                    val isLast = index == routeChat.messages.lastIndex
                    val isHighlighted = index == highlightedIndex
                    val showActions = isLast || expandedActionMsgId == message.id
                    val renderedChatMessage = displayMessage(message, renderedTexts[message.id] ?: message.text)
                    val parsed = remember(renderedChatMessage.text, renderedChatMessage.extra) { extractThinkingAndBody(renderedChatMessage) }
                    val extracted = remember(parsed.body, renderersActive) {
                        if (renderersActive) extractHtmlCardBlocks(parsed.body)
                        else ExtractedHtmlContent(visibleMarkdown = parsed.body, htmlBlocks = emptyList())
                    }
                    val joinedHtml = remember(extracted.htmlBlocks) { extracted.htmlBlocks.joinToString("\n") }
                    val floorId = floorIdForMessage(message.id)
                    val slotHost = floorHosts[floorId]
                    val isCardActive = renderersActive && extracted.htmlBlocks.isNotEmpty() && floorId in activeFloorIds
                    val hasInlineCard = isCardActive && slotHost != null
                    val inlineCardSlot: @Composable () -> Unit = {
                        if (slotHost != null) {
                            ChatInlineCardBox(
                                host = slotHost,
                                hostGeneration = hostGeneration,
                                messageId = message.id,
                                hostStatus = hostStatus,
                                rawHtmlSource = joinedHtml,
                                reportedHeightDp = cardHeightsDp[floorId],
                                maxCardHeightDp = maxCardHeightDp,
                                showSource = showCardSource && developerMode,
                                developerMode = developerMode,
                                onToggleSource = onToggleCardSource,
                                onRefresh = { onRenderCard(message, joinedHtml) },
                                onRebuild = onRebuildHost,
                                onCollapse = { onCollapseFloorCard(floorId) },
                                fullScreen = fullScreenCard,
                                onToggleFullScreen = { onToggleFullScreen(slotHost) },
                            )
                        }
                    }
                    val speakerAvatar = remember(message.speakerCharacterId, sessionCharacter, characterById) {
                        message.speakerCharacterId?.let { characterById[it] } ?: sessionCharacter
                    }
                    val highlightMod = if (isHighlighted) {
                        Modifier
                            .fillMaxWidth()
                            .clip(StminiShapes.Medium)
                            .background(palette.clay.copy(alpha = 0.09f))
                            .border(1.dp, palette.clay.copy(alpha = 0.35f), StminiShapes.Medium)
                            .padding(10.dp)
                    } else Modifier.fillMaxWidth()

                    Column(highlightMod, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (isUser) {
                            UserMessageBubble(
                                message = message,
                                visibleText = if (extracted.htmlBlocks.isNotEmpty()) extracted.visibleMarkdown else renderedChatMessage.text,
                                showActions = showActions,
                                onToggleActions = { onToggleActions(message.id) },
                                onCopy = { onCopy(message.text) },
                                onEdit = { onEdit(message) },
                                onFork = { onFork(message) },
                                onDelete = { onDelete(message) },
                            )
                        } else {
                            val swipeImages = currentFloorImages.filter {
                                it.messageId == message.id && it.swipeIndex == message.activeSwipeIndex
                            }
                            AssistantVoiceBlock(
                                container = container,
                                message = message,
                                speakerAvatar = speakerAvatar,
                                thinking = parsed.thinking,
                                visibleMarkdown = extracted.visibleMarkdown,
                                collapseThinkingByDefault = collapseThinkingByDefault,
                                collapseAllCodeBlocks = collapseAllCodeBlocks,
                                hasHtmlCard = extracted.htmlBlocks.isNotEmpty(),
                                isCardMounted = hasInlineCard,
                                contentSegments = extracted.segments,
                                inlineCard = if (hasInlineCard) inlineCardSlot else null,
                                imageConfig = imageConfig,
                                floorImages = swipeImages,
                                isSpeaking = speechState.messageId == message.id && (speechState.playing || speechState.loading),
                                showActions = showActions,
                                onToggleActions = { onToggleActions(message.id) },
                                onCopy = { onCopy(message.text) },
                                onEdit = { onEdit(message) },
                                onRegenerate = { onRegenerate(message) },
                                onSwipe = { targetIdx -> onSwipe(message, targetIdx) },
                                onDeleteSwipe = { onDeleteSwipe(message) },
                                onOpenSwipePicker = { onOpenSwipePicker(message) },
                                onToggleSpeech = { onToggleSpeech(message) },
                                onFork = { onFork(message) },
                                onEditFloorVar = { onEditFloorVar(message) },
                                onPlanImage = { onPlanImage(message) },
                                onRenderCard = { onRenderCard(message, joinedHtml) },
                                onDelete = { onDelete(message) },
                                onOpenLightbox = onOpenLightbox,
                                onCancelImage = onCancelImage,
                                onRetryImage = onRetryImage,
                            )
                        }

                        val translationEntry = translations[message.id]
                        val isShowingTrans = message.id in showingTranslations && translationEntry != null
                        val isTranslatingNow = message.id in translatingIds
                        if (showActions || translationEntry != null || isTranslatingNow) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                MessageTranslateActionButton(
                                    isTranslating = isTranslatingNow,
                                    hasTranslation = translationEntry != null,
                                    showingTranslation = isShowingTrans,
                                    onClick = { onTranslateClick(message, false) },
                                )
                                if (showActions && message.text.isNotBlank()) {
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        "局部改写",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.secondary,
                                        modifier = Modifier
                                            .clip(StminiShapes.Pill)
                                            .background(palette.surfaceSunk)
                                            .clickable { onOpenBaiBaiPen(message) }
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                    if (!isUser) {
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            "聚焦配图",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.secondary,
                                            modifier = Modifier
                                                .clip(StminiShapes.Pill)
                                                .background(palette.surfaceSunk)
                                                .clickable { onOpenFocusedImage(message) }
                                                .padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                        floorSummaries[message.id]?.let { floorSummary ->
                            FloorInlineSummaryBar(
                                summary = floorSummary,
                                onReDistillFloor = { onReDistillFloor(message) },
                            )
                        }
                        if (isShowingTrans && translationEntry != null) {
                            MessageTranslationCard(
                                entry = translationEntry,
                                showBilingual = showBilingualTranslation,
                                onRetranslate = { onTranslateClick(message, true) },
                                onHide = { onHideTranslation(message.id) },
                            )
                        }

                        if (hasInlineCard && isUser) {
                            inlineCardSlot()
                        } else if (renderersActive && extracted.htmlBlocks.isNotEmpty()) {
                            if (isCardActive && slotHost == null) {
                                Box(
                                    modifier = Modifier
                                        .clip(StminiShapes.Pill)
                                        .background(palette.surfaceSunk)
                                        .border(1.dp, palette.hairline, StminiShapes.Pill)
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        "交互卡片 · 挂载中…",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.secondary,
                                    )
                                }
                            } else if (!isCardActive) {
                                Box(
                                    modifier = Modifier
                                        .clip(StminiShapes.Pill)
                                        .background(palette.surfaceSunk)
                                        .border(1.dp, palette.hairline, StminiShapes.Pill)
                                        .clickable { onExpandFloorCard(floorId) }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        "展开交互卡片",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.secondary,
                                    )
                                }
                            }
                        }
                    }
                }

                if (streamingActive && (streamingDraftThinking.isNotBlank() || streamingDraftText.isNotBlank())) {
                    item(key = "streaming_draft") {
                        val draftState = streamingRenderState ?: remember(streamingDraftText) { extractStreamingRenderState(streamingDraftText) }
                        val joinedDraftHtml = draftState.htmlBlocks.joinToString("\n")
                        val previewFloorId = streamingCardFloorId
                        val canPreview = streamingCardActive && previewFloorId != null && joinedDraftHtml.isNotBlank() &&
                            WebViewBootstrapBuilder.isPureStreamingFragment(joinedDraftHtml) && hostStatus.state == HostLifecycleState.READY
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            CollapsibleThinkingBlock(streamingDraftThinking, defaultExpanded = !collapseThinkingByDefault)
                            if (draftState.visibleMarkdown.isNotBlank()) {
                                EditorialMarkdownText(draftState.visibleMarkdown, collapseAllCodeBlocks = collapseAllCodeBlocks)
                            }
                            if (canPreview && previewFloorId != null) {
                                val reportedHeightDp = cardHeightsDp[previewFloorId]
                                val targetCardHeight = (reportedHeightDp?.coerceIn(160, maxCardHeightDp) ?: 220).dp
                                val cardHeight by animateDpAsState(
                                    targetValue = targetCardHeight,
                                    animationSpec = tween(durationMillis = 160),
                                    label = "streaming_card_height",
                                )
                                EditorialCard(contentPadding = PaddingValues(0.dp)) {
                                    Column(Modifier.fillMaxWidth()) {
                                        Row(
                                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Box(Modifier.size(6.dp).clip(CircleShape).background(palette.clay))
                                            Text(
                                                "交互卡片 · 实时渲染",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = palette.secondary,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                        Box(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                                        key(hostGeneration, previewFloorId) {
                                            AndroidView(
                                                factory = {
                                                    (host.view.parent as? ViewGroup)?.removeView(host.view)
                                                    host.view
                                                },
                                                modifier = Modifier.fillMaxWidth().height(cardHeight),
                                            )
                                        }
                                    }
                                }
                            } else if (draftState.htmlBlocks.isNotEmpty() && !draftState.hasPendingHtml) {
                                Box(
                                    Modifier
                                        .clip(StminiShapes.Pill)
                                        .background(palette.surfaceSunk)
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    val label = if (WebViewBootstrapBuilder.isPureStreamingFragment(joinedDraftHtml)) {
                                        "正在生成交互卡片…"
                                    } else {
                                        "交互卡片生成中，等待脚本装载…"
                                    }
                                    Text(label, style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                                }
                            }
                            if (draftState.hasPendingHtml) {
                                StreamingPendingHtmlCard(
                                    label = draftState.pendingLabel.ifBlank { STREAMING_HTML_PENDING_LABEL },
                                    source = draftState.pendingSource.orEmpty(),
                                    kindLabel = when (draftState.pendingKind) {
                                        StreamingPendingKind.HTML_FENCE -> "HTML 卡片"
                                        StreamingPendingKind.DETAILS -> "折叠面板"
                                        StreamingPendingKind.RICH_HTML -> "富文本片段"
                                        null -> ""
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showScrollToBottom,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 12.dp),
        ) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(palette.surface)
                    .border(1.dp, palette.hairline, CircleShape)
                    .clickable(onClick = onScrollToBottom),
                contentAlignment = Alignment.Center,
            ) {
                Icon(StminiIcons.ArrowDown, contentDescription = "回到最新", tint = palette.ink, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun StreamingPendingHtmlCard(
    label: String,
    source: String,
    kindLabel: String,
) {
    val palette = StminiThemeTokens.palette
    var expanded by remember(source) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(StminiShapes.Medium)
            .background(palette.surfaceSunk.copy(alpha = 0.6f))
            .border(1.dp, palette.hairline, StminiShapes.Medium),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = source.isNotBlank()) { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(palette.clay))
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = palette.secondary,
                modifier = Modifier.weight(1f),
            )
            if (kindLabel.isNotBlank()) {
                Text(kindLabel, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
            }
            if (source.isNotBlank()) {
                Text(
                    if (expanded) "收起源码" else "查看源码",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )
            }
        }
        if (expanded && source.isNotBlank()) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp)
                    .background(palette.surface)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                Text(
                    source,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = palette.ink,
                )
            }
        }
    }
}

@Composable
private fun ChatInlineCardBox(
    host: StminiWebViewHost,
    hostGeneration: Long,
    messageId: MessageId,
    hostStatus: WebViewHostStatus,
    rawHtmlSource: String,
    reportedHeightDp: Int?,
    maxCardHeightDp: Int = 720,
    showSource: Boolean,
    developerMode: Boolean = false,
    onToggleSource: () -> Unit,
    onRefresh: () -> Unit,
    onRebuild: () -> Unit,
    onCollapse: () -> Unit,
    fullScreen: Boolean = false,
    onToggleFullScreen: () -> Unit = {},
) {
    val palette = StminiThemeTokens.palette
    val systemDensity = LocalSystemDensity.current
    val currentDensity = LocalDensity.current
    val safeMaxHeight = maxCardHeightDp.coerceIn(240, 2000)
    val scaledHeightDp = reportedHeightDp?.let { cssPx ->
        (cssPx * systemDensity.density / currentDensity.density).roundToInt()
    }
    val targetCardHeightDp = (scaledHeightDp?.coerceIn(160, safeMaxHeight) ?: 260).dp
    val cardHeightDp by animateDpAsState(
        targetValue = targetCardHeightDp,
        animationSpec = tween(durationMillis = 160),
        label = "inline_card_height",
    )
    val hostLifecycle by host.lifecycleState.collectAsState()
    val effectiveState = if (hostLifecycle == HostLifecycleState.UNINITIALIZED) hostStatus.state else hostLifecycle
    val statusDotColor = if (effectiveState == HostLifecycleState.READY) palette.clay else palette.tertiary
    val statusLabel = when (effectiveState) {
        HostLifecycleState.READY -> "交互卡片"
        HostLifecycleState.CREATING, HostLifecycleState.UNINITIALIZED -> "交互卡片 · 加载中"
        HostLifecycleState.CLOSING -> "交互卡片 · 重建中"
        HostLifecycleState.RENDERER_GONE -> "交互卡片 · 已中断"
        HostLifecycleState.CLOSED -> "交互卡片 · 已关闭"
    }

    EditorialCard(contentPadding = PaddingValues(0.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(statusDotColor))
            Text(
                statusLabel,
                style = MaterialTheme.typography.labelMedium,
                color = palette.secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (developerMode) {
                Text(
                    if (showSource) "隐藏源码" else "源码",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (showSource) palette.clay else palette.secondary,
                    modifier = Modifier.clickable(onClick = onToggleSource),
                )
            }
            Text(
                "刷新",
                style = MaterialTheme.typography.labelMedium,
                color = palette.secondary,
                modifier = Modifier.clickable(onClick = onRefresh),
            )
            if (developerMode) {
                Text(
                    "重建",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.secondary,
                    modifier = Modifier.clickable(onClick = onRebuild),
                )
            }
            Text(
                if (fullScreen) "退出全屏" else "全屏",
                style = MaterialTheme.typography.labelMedium,
                color = palette.secondary,
                modifier = Modifier.clickable(onClick = onToggleFullScreen),
            )
            Text(
                "收起",
                style = MaterialTheme.typography.labelMedium,
                color = palette.tertiary,
                modifier = Modifier.clickable(onClick = onCollapse),
            )
        }
        HairlineDivider()
            if (!fullScreen) {
                key(hostGeneration, messageId, host) {
                    BindWebView(host = host, modifier = Modifier.fillMaxWidth().height(cardHeightDp))
                }
            }
        if (showSource) {
            HairlineDivider()
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .background(palette.surfaceSunk)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
            ) {
                Text(
                    rawHtmlSource,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = palette.ink,
                )
            }
        }
    }
}

@Composable
private fun BindWebView(host: StminiWebViewHost, modifier: Modifier) {
    AndroidView(
        factory = {
            (host.view.parent as? ViewGroup)?.removeView(host.view)
            host.view
        },
        modifier = modifier,
    )
}

@Composable
private fun ScriptQuickButtonBar(
    buttons: List<ResolvedScriptButton>,
    onClick: (ResolvedScriptButton) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        buttons.forEach { button ->
            Box(
                Modifier
                    .clip(StminiShapes.Pill)
                    .background(palette.surfaceSunk)
                    .border(1.dp, palette.hairline, StminiShapes.Pill)
                    .clickable { onClick(button) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    button.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.ink,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FloatingSessionScriptOverlay(
    host: StminiWebViewHost,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    dragOffset: Offset,
    onDrag: (Offset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    Column(
        modifier = modifier.offset { IntOffset(dragOffset.x.roundToInt(), dragOffset.y.roundToInt()) },
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier
                .clip(StminiShapes.Pill)
                .background(palette.surface)
                .border(1.dp, palette.hairline, StminiShapes.Pill)
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        onDrag(dragAmount)
                    }
                }
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(palette.clay))
            Text("会话脚本", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            Text(
                if (expanded) "收起" else "展开",
                style = MaterialTheme.typography.labelMedium,
                color = palette.clay,
                modifier = Modifier.clickable(onClick = onToggleExpanded),
            )
        }
        Box(
            Modifier
                .width(if (expanded) 300.dp else 1.dp)
                .height(if (expanded) 320.dp else 1.dp)
                .alpha(if (expanded) 1f else 0f)
                .clip(StminiShapes.Medium)
                .background(palette.surface)
                .border(1.dp, palette.hairline, StminiShapes.Medium),
        ) {
            BindWebView(host = host, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun ChatBottomComposer(
    container: StminiAppContainer,
    input: String,
    quickReplies: List<QuickReplyChipItem>,
    pendingAttachments: List<PendingUserAttachment>,
    isStreaming: Boolean,
    canContinue: Boolean,
    isGroup: Boolean,
    enterToSend: Boolean = false,
    suggestions: List<ChatAutocompleteSuggestion> = emptyList(),
    externalCursorOffset: Int? = null,
    onCursorChange: (Int) -> Unit = {},
    onSelectSuggestion: (ChatAutocompleteSuggestion) -> Unit = {},
    onInputChange: (String) -> Unit,
    onQuickReplyClick: (QuickReplyChipItem) -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    onPickAttachment: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onContinue: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val hasDraft = input.isNotBlank() || pendingAttachments.isNotEmpty()
    var textFieldValue by remember { mutableStateOf(TextFieldValue(input, TextRange(input.length))) }
    LaunchedEffect(input, externalCursorOffset) {
        val desiredOffset = externalCursorOffset?.coerceIn(0, input.length)
            ?: textFieldValue.selection.start.coerceIn(0, input.length)
        if (textFieldValue.text != input || textFieldValue.selection.start != desiredOffset) {
            textFieldValue = TextFieldValue(input, TextRange(desiredOffset))
        }
    }

    val sttContext = LocalContext.current
    val sttScope = rememberCoroutineScope()
    val speechConfig by container.speechFacade.config.collectAsState()
    var isRecordingInput by remember { mutableStateOf(false) }
    var sttBusy by remember { mutableStateOf(false) }
    var micStatus by remember { mutableStateOf<String?>(null) }
    val audioPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) micStatus = "未获得录音权限，无法使用语音输入"
    }
    fun startStt() {
        val speechInput = container.speechInput
        if (speechInput == null) { micStatus = "当前环境不支持麦克风输入"; return }
        val hasPerm = sttContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasPerm) { audioPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO); return }
        sttScope.launch {
            sttBusy = true
            try {
                if (speechConfig.sttEngine == SttEngineKind.WHISPER_API) {
                    if (!isRecordingInput) {
                        when (val r = speechInput.startWhisperRecording()) {
                            is DomainResult.Ok -> { isRecordingInput = true; micStatus = "正在录音，再次点击麦克风结束并识别" }
                            is DomainResult.Err -> { micStatus = r.error.message }
                        }
                    } else {
                        isRecordingInput = false
                        micStatus = "正在识别语音…"
                        val stop = speechInput.stopWhisperRecording()
                        if (stop is DomainResult.Err) { micStatus = stop.error.message }
                        else if (stop is DomainResult.Ok) {
                            when (val tr = container.speechFacade.transcribe(stop.value)) {
                                is DomainResult.Ok -> { if (tr.value.text.isNotBlank()) onInputChange(if (input.isBlank()) tr.value.text else input.trimEnd() + " " + tr.value.text); micStatus = null }
                                is DomainResult.Err -> { micStatus = tr.error.message }
                            }
                        }
                    }
                } else {
                    micStatus = "请开始说话…"
                    when (val r = speechInput.startSystemRecognition(speechConfig.sttLanguage)) {
                        is DomainResult.Ok -> { onInputChange(if (input.isBlank()) r.value else input.trimEnd() + " " + r.value); micStatus = null }
                        is DomainResult.Err -> { micStatus = r.error.message }
                    }
                }
            } finally { sttBusy = false }
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .background(palette.canvas)
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(10.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, palette.canvas))),
        )
        if (suggestions.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                suggestions.take(12).forEach { suggestion ->
                    Column(
                        Modifier
                            .widthIn(max = 230.dp)
                            .clip(StminiShapes.Medium)
                            .background(palette.surfaceSunk)
                            .border(1.dp, palette.hairline, StminiShapes.Medium)
                            .clickable { onSelectSuggestion(suggestion) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            suggestion.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (suggestion.description.isNotBlank()) {
                            Text(
                                suggestion.description,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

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
                            .clip(StminiShapes.Pill)
                            .background(palette.surfaceSunk)
                            .clickable { onQuickReplyClick(qr) }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(qr.label, style = MaterialTheme.typography.labelMedium, color = palette.secondary, maxLines = 1)
                    }
                }
            }
        }

        micStatus?.let { notice ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(notice, style = MaterialTheme.typography.labelSmall, color = if (isRecordingInput) palette.cta else palette.secondary, maxLines = 2, modifier = Modifier.weight(1f))
                TextButton(onClick = { micStatus = null }) { Text("知道了", style = MaterialTheme.typography.labelSmall) }
            }
        }

        if (pendingAttachments.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                pendingAttachments.forEachIndexed { index, attachment ->
                    Box(
                        Modifier
                            .clip(StminiShapes.Pill)
                            .background(palette.surfaceSunk)
                            .clickable { onRemoveAttachment(index) }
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

        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .heightIn(min = 56.dp)
                .clip(StminiShapes.Large)
                .background(palette.surface)
                .border(1.dp, palette.hairline, StminiShapes.Large)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(palette.surfaceSunk)
                    .clickable(onClick = onPickAttachment),
                contentAlignment = Alignment.Center,
            ) {
                Icon(StminiIcons.Plus, contentDescription = "添加附件", tint = palette.ink, modifier = Modifier.size(18.dp))
            }
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (isRecordingInput || sttBusy) palette.cta.copy(alpha = 0.16f) else palette.surfaceSunk)
                    .clickable(enabled = !sttBusy || isRecordingInput) { startStt() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (isRecordingInput) "■" else "🎤",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isRecordingInput) palette.cta else palette.ink,
                )
            }
            TextField(
                value = textFieldValue,
                onValueChange = { value ->
                    textFieldValue = value
                    onCursorChange(value.selection.start)
                    if (value.text != input) onInputChange(value.text)
                },
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text("写点什么，或输入 / 命令…", style = MaterialTheme.typography.bodyMedium, color = palette.tertiary)
                },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = palette.ink),
                maxLines = 5,
                keyboardOptions = if (enterToSend) KeyboardOptions(imeAction = ImeAction.Send) else KeyboardOptions.Default,
                keyboardActions = if (enterToSend) KeyboardActions(onSend = { if (hasDraft) onSend() }) else KeyboardActions.Default,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    cursorColor = palette.ink,
                ),
            )
            when {
                hasDraft -> {
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(palette.cta)
                            .clickable(onClick = onSend),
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
                            .clickable(onClick = onStop),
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
                            .clickable(enabled = canContinue, onClick = onContinue),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            StminiIcons.Refresh,
                            contentDescription = if (isGroup) "群聊下一轮" else "继续生成",
                            tint = if (canContinue) palette.ink else palette.tertiary,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatDialogsHost(
    container: StminiAppContainer,
    chatId: ChatId,
    sessions: List<ChatSessionSummary>,
    routeChat: ChatSessionSnapshot?,
    activeCharacter: CharacterSummary?,
    activeGroup: GroupSummary?,
    promptPreview: PromptPreviewSnapshot?,
    promptSegmentSources: List<PromptSegmentSource>,
    worldInfoTraceSnapshot: WorldInfoTurnTraceSnapshot?,
    showWorldInfoTracer: Boolean,
    showIframeConsoleLog: Boolean,
    onDismissWorldInfoTracer: () -> Unit,
    onDismissIframeConsoleLog: () -> Unit,
    showSessionSwitcher: Boolean,
    showResourceDialog: Boolean,
    showVariableDialog: Boolean,
    varInitialScope: VariableScopeKind,
    varTargetMessage: ChatMessage?,
    showPromptPreview: Boolean,
    avatarLightbox: CharacterSummary?,
    editTarget: ChatMessage?,
    deleteTarget: ChatMessage?,
    deleteSwipeTarget: ChatMessage?,
    lightboxRecord: FloorImageRecord?,
    onBack: () -> Unit,
    onOpenChat: (ChatId) -> Unit,
    onBanner: (String, Boolean) -> Unit,
    onDismissSessionSwitcher: () -> Unit,
    onDismissResourceDialog: () -> Unit,
    onDismissVariableDialog: () -> Unit,
    onDismissPromptPreview: () -> Unit,
    onDismissAvatarLightbox: () -> Unit,
    onDismissEdit: () -> Unit,
    onSaveEdit: (ChatMessage, String) -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: (ChatMessage) -> Unit,
    onDismissDeleteSwipe: () -> Unit,
    onConfirmDeleteSwipe: (ChatMessage) -> Unit,
    onDismissLightbox: () -> Unit,
    onSaveImageToSaf: (FloorImageRecord) -> Unit,
    onRegenerateImage: (FloorImageRecord) -> Unit,
    onEditAndRegenerateImage: (FloorImageRecord, String, String) -> Unit,
    onRewriteImagePrompt: (FloorImageRecord) -> Unit,
    onDeleteSingleImage: (FloorImageRecord) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()

    if (showSessionSwitcher) {
        SessionSwitcherDialog(
            sessions = sessions,
            activeChatId = chatId,
            onSelect = { id ->
                onDismissSessionSwitcher()
                if (id != chatId) onOpenChat(id)
            },
            onDelete = { id ->
                scope.launch {
                    when (val r = container.chatFacade.deleteSession(id)) {
                        is DomainResult.Err -> onBanner(r.error.message, true)
                        is DomainResult.Ok -> {
                            onBanner("已删除会话", false)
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
                        is DomainResult.Err -> onBanner(res.error.message, true)
                        null -> onBack()
                    }
                }
            },
            onDismiss = onDismissSessionSwitcher,
        )
    }

    if (showResourceDialog && routeChat != null) {
        SessionResourcesDialog(
            container = container,
            session = routeChat,
            onSaved = { onBanner(it, false) },
            onError = { onBanner(it, true) },
            onDismiss = onDismissResourceDialog,
        )
    }

    if (showVariableDialog) {
        ScopedVariablesDialog(
            container = container,
            session = routeChat,
            initialScopeKind = varInitialScope,
            initialMessage = varTargetMessage,
            onDismiss = onDismissVariableDialog,
        )
    }

    if (showPromptPreview && promptPreview != null) {
        PromptPreviewDialog(snapshot = promptPreview, segmentSources = promptSegmentSources, onDismiss = onDismissPromptPreview)
    }

    if (showWorldInfoTracer) {
        WorldInfoTracerDialog(snapshot = worldInfoTraceSnapshot, onDismiss = onDismissWorldInfoTracer)
    }

    if (showIframeConsoleLog) {
        IframeConsoleLogDialog(
            coordinator = container.webViewHostCoordinator,
            activeChatId = chatId,
            onDismiss = onDismissIframeConsoleLog,
        )
    }

    avatarLightbox?.let { target ->
        CharacterAvatarLightboxDialog(
            container = container,
            characterId = target.id,
            name = target.name,
            revision = target.revision,
            hasAvatar = target.hasAvatar,
            onDismiss = onDismissAvatarLightbox,
        )
    }

    editTarget?.let { target ->
        var draft by remember(target.id) { mutableStateOf(target.text) }
        AlertDialog(
            onDismissRequest = onDismissEdit,
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("编辑消息", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                EditorialTextField(draft, { draft = it }, singleLine = false, minLines = 5, maxLines = 14)
            },
            confirmButton = {
                TextButton(onClick = { onSaveEdit(target, draft) }) {
                    Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissEdit) { Text("取消", color = palette.secondary) }
            },
        )
    }

    deleteTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "删除该条消息？",
            message = "确定删除来自「${target.speakerName.ifBlank { target.role }}」的这条消息吗？",
            onConfirm = { onConfirmDelete(target) },
            onDismiss = onDismissDelete,
        )
    }

    deleteSwipeTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "删除当前候选回复？",
            message = "将删除第 ${target.activeSwipeIndex + 1} / ${target.swipes.size} 条候选回复，其余候选会保留。",
            onConfirm = { onConfirmDeleteSwipe(target) },
            onDismiss = onDismissDeleteSwipe,
        )
    }

    lightboxRecord?.let { rec ->
        ImageLightboxDialog(
            container = container,
            record = rec,
            onDismiss = onDismissLightbox,
            onSaveToSaf = onSaveImageToSaf,
            onRegenerate = onRegenerateImage,
            onEditAndRegenerate = onEditAndRegenerateImage,
            onRewritePrompt = onRewriteImagePrompt,
            onDeleteSingle = onDeleteSingleImage,
        )
    }
}

@Composable
private fun UserMessageBubble(
    message: ChatMessage,
    visibleText: String,
    showActions: Boolean,
    onToggleActions: () -> Unit,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onFork: () -> Unit,
    onDelete: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (visibleText.isNotBlank() || message.text.isBlank()) {
            Box(
                Modifier
                    .widthIn(max = 300.dp)
                    .clip(StminiShapes.Pill)
                    .background(palette.surfaceSunk)
                    .clickable(onClick = onToggleActions)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(visibleText.ifBlank { message.text }, style = MaterialTheme.typography.bodyLarge, color = palette.ink)
            }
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
    speakerAvatar: CharacterSummary?,
    thinking: String,
    visibleMarkdown: String,
    collapseThinkingByDefault: Boolean = true,
    collapseAllCodeBlocks: Boolean = false,
    hasHtmlCard: Boolean,
    isCardMounted: Boolean,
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
    onOpenSwipePicker: () -> Unit = {},
    onToggleSpeech: () -> Unit,
    onFork: () -> Unit,
    onEditFloorVar: () -> Unit,
    onPlanImage: () -> Unit,
    onRenderCard: () -> Unit,
    onDelete: () -> Unit,
    onOpenLightbox: (FloorImageRecord) -> Unit,
    onCancelImage: (String) -> Unit,
    onRetryImage: (String) -> Unit,
    contentSegments: List<MixedContentSegment> = emptyList(),
    inlineCard: (@Composable () -> Unit)? = null,
) {
    val palette = StminiThemeTokens.palette
    var showMoreActions by remember(message.id) { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (message.speakerName.isNotBlank() || speakerAvatar != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CharacterAvatar(
                    container = container,
                    characterId = speakerAvatar?.id,
                    name = message.speakerName.ifBlank { speakerAvatar?.name.orEmpty() },
                    revision = speakerAvatar?.revision ?: 0L,
                    hasAvatar = speakerAvatar?.hasAvatar ?: false,
                    size = 28.dp,
                    shape = StminiShapes.Small,
                    targetPx = 112,
                )
                if (message.speakerName.isNotBlank()) {
                    Text(
                        message.speakerName,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.tertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        CollapsibleThinkingBlock(thinking, defaultExpanded = !collapseThinkingByDefault)
        val renderSegments = remember(contentSegments, visibleMarkdown) {
            when {
                contentSegments.isNotEmpty() -> contentSegments
                visibleMarkdown.isNotBlank() -> listOf(MixedContentSegment.Markdown(visibleMarkdown))
                else -> emptyList()
            }
        }
        val hasBodyMarkdown = renderSegments.any { it is MixedContentSegment.Markdown && it.markdown.isNotBlank() }
        var cardRendered = false
        if (!hasBodyMarkdown && renderSegments.none { it is MixedContentSegment.Html } && thinking.isBlank() && !hasHtmlCard) {
            Box(Modifier.fillMaxWidth().clickable(onClick = onToggleActions)) {
                EditorialMarkdownText("（空回复）", collapseAllCodeBlocks = collapseAllCodeBlocks)
            }
        } else {
            renderSegments.forEach { segment ->
                when (segment) {
                    is MixedContentSegment.Markdown -> if (segment.markdown.isNotBlank()) {
                        Box(Modifier.fillMaxWidth().clickable(onClick = onToggleActions)) {
                            EditorialMarkdownText(segment.markdown, collapseAllCodeBlocks = collapseAllCodeBlocks)
                        }
                    }
                    is MixedContentSegment.Html -> if (!cardRendered) {
                        cardRendered = true
                        if (inlineCard != null) inlineCard()
                    }
                }
            }
            if (hasHtmlCard && !cardRendered) {
                cardRendered = true
                if (inlineCard != null) inlineCard()
            }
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

        AnimatedVisibility(visible = showActions || (isCardMounted && hasHtmlCard && !hasBodyMarkdown)) {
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
                                .clip(StminiShapes.Pill)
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
                                modifier = Modifier.clickable(onClick = onOpenSwipePicker).padding(horizontal = 2.dp),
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
                        if (hasHtmlCard) {
                            Text("渲染卡片", style = MaterialTheme.typography.labelSmall, color = palette.secondary, modifier = Modifier.clickable(onClick = onRenderCard))
                        }
                        Text("删除消息", style = MaterialTheme.typography.labelSmall, color = palette.danger, modifier = Modifier.clickable(onClick = onDelete))
                    }
                }
            }
        }
    }
}
