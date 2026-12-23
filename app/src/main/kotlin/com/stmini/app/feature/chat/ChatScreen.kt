package com.stmini.app.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.webview.WebViewRenderRequest
import com.stmini.core.model.ChatId
import kotlinx.coroutines.launch
import java.util.UUID

/** Lightweight state holder. Stream snapshots are accepted only for the selected chat. */
class ChatViewModel(private val container: StminiAppContainer) {
    var input by mutableStateOf("")
    var streamingDraftText by mutableStateOf("")
        private set
    var streamingDraftThinking by mutableStateOf("")
        private set
    var draftChatId by mutableStateOf<ChatId?>(null)
        private set

    fun acceptStream(chatId: ChatId, selectedChatId: ChatId?) {
        if (chatId != selectedChatId) return
        draftChatId = chatId
        when (val stream = container.chatFacade.streamState.value) {
            is com.stmini.core.model.GenerationStreamState.Streaming -> {
                streamingDraftText = stream.accumulatedText
                streamingDraftThinking = stream.accumulatedThinking
            }
            else -> clearDraft()
        }
    }
    fun clearDraft() { streamingDraftText = ""; streamingDraftThinking = ""; draftChatId = null }
}

@Composable
fun ChatScreen(container: StminiAppContainer, onSwitchToCharacters: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vm = remember(container) { ChatViewModel(container) }
    val sessions by container.chatFacade.sessions.collectAsState()
    val active by container.chatFacade.activeSession.collectAsState()
    val stream by container.chatFacade.streamState.collectAsState()
    val approvals by container.extensionFacade.pendingApprovals.collectAsState()
    val generation by container.webViewHostCoordinator.hostGeneration.collectAsState()
    val hostStatus by container.webViewHostCoordinator.status.collectAsState()
    val host = remember(context, container, generation) { container.createWebViewHost(context, generation) }
    var expanded by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf("") }
    var sandboxVisible by remember { mutableStateOf(true) }
    DisposableEffect(host, generation) {
        container.webViewHostCoordinator.attach(generation, host)
        onDispose { container.webViewHostCoordinator.detach(generation, host) }
    }
    LaunchedEffect(stream, active?.summary?.id) {
        val currentStream = stream
        val selected = active?.summary?.id
        if (currentStream is com.stmini.core.model.GenerationStreamState.Streaming && currentStream.chatId == selected) {
            vm.acceptStream(currentStream.chatId, selected)
        } else if (currentStream is com.stmini.core.model.GenerationStreamState.Completed && currentStream.chatId == selected) {
            scope.launch { container.chatFacade.openSession(currentStream.chatId) }; vm.clearDraft()
        } else if (stream is com.stmini.core.model.GenerationStreamState.Failed || stream is com.stmini.core.model.GenerationStreamState.Cancelled) vm.clearDraft()
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var selected by remember { mutableStateOf(active?.summary?.id?.value.orEmpty()) }
            if (sessions.isNotEmpty()) {
                var menu by remember { mutableStateOf(false) }
                Box { TextButton(onClick = { menu = true }) { Text(active?.summary?.title ?: "选择会话") }; DropdownMenu(menu, { menu = false }) {
                    sessions.forEach { session -> DropdownMenuItem(text = { Text(session.title.ifBlank { session.id.value }) }, onClick = { menu = false; selected = session.id.value; scope.launch { container.webViewHostCoordinator.requestRebuild("chat_id_changed"); container.chatFacade.openSession(session.id) } }) }
                } }
            }
            TextButton(onClick = { onSwitchToCharacters?.invoke() }) { Text("角色") }
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起调试" else "调试") }
        }
        if (expanded) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { scope.launch { active?.summary?.id?.let { id -> when (val result = container.chatFacade.previewPrompt(id, input)) { is com.stmini.core.model.DomainResult.Ok -> preview = "估算 Token ${result.value.estimatedTokens}"; is com.stmini.core.model.DomainResult.Err -> error = result.error.message } } } }) { Text("预览提示") }
                Button(onClick = { scope.launch { active?.summary?.id?.let { container.memoryFacade.distillMemories(it) } } }) { Text("蒸馏记忆") }
                Button(onClick = { scope.launch { active?.summary?.id?.let { container.chatFacade.cancelGeneration(it) } } }) { Text("取消生成") }
                Button(onClick = { scope.launch { container.webViewHostCoordinator.requestRebuild("chat_session_switch") } }) { Text("重建沙箱") }
            }
            Text(preview)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(active?.messages.orEmpty(), key = { it.id.value }) { message ->
                var open by remember(message.id) { mutableStateOf(false) }
                ElevatedCard(Modifier.fillMaxWidth()) {
                    var editing by remember(message.id) { mutableStateOf(false) }
                    var editedText by remember(message.id) { mutableStateOf(message.text) }
                    Column(Modifier.padding(12.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(message.speakerName.ifBlank { message.role }, style = MaterialTheme.typography.labelLarge)
                            TextButton(onClick = { open = !open }) { Text(if (open) "收起" else "操作") }
                        }
                        Text(message.text)
                        if (open) Row {
                            TextButton(onClick = { editedText = message.text; editing = true }) { Text("编辑") }
                            TextButton(onClick = { container.webViewHostCoordinator.submitRenderRequest(WebViewRenderRequest("message_${message.id.value.take(48).replace(Regex("[^A-Za-z0-9_-]"), "_")}", message.text, message.speakerName, chatId = active?.summary?.id, messageId = message.id, swipeIndex = message.activeSwipeIndex)) }) { Text("沙箱渲染") }
                            TextButton(onClick = { scope.launch { active?.summary?.id?.let { container.chatFacade.regenerate(it, message.id) } } }) { Text("重生成") }
                            TextButton(onClick = { scope.launch { active?.summary?.id?.let { container.chatFacade.forkBranch(it, message.id) } } }) { Text("分支") }
                            TextButton(onClick = { scope.launch { active?.summary?.id?.let { container.chatFacade.deleteMessage(it, message.id); container.chatFacade.openSession(it) } } }) { Text("删除") }
                            if (message.swipes.size > 1) TextButton(onClick = { scope.launch { active?.summary?.id?.let { container.chatFacade.swipeMessage(it, message.id, (message.activeSwipeIndex + 1) % message.swipes.size); container.chatFacade.openSession(it) } } }) { Text("下一条") }
                        }
                    }
                    if (editing) AlertDialog(onDismissRequest = { editing = false }, title = { Text("编辑消息") }, text = { OutlinedTextField(editedText, { editedText = it }) }, confirmButton = { TextButton(onClick = { editing = false; scope.launch {
                        val session = active ?: return@launch
                        when (val result = container.chatFacade.editMessage(session.summary.id, message.id, session.summary.revision, editedText)) {
                            is com.stmini.core.model.DomainResult.Ok -> container.chatFacade.openSession(session.summary.id)
                            is com.stmini.core.model.DomainResult.Err -> if (result.error is com.stmini.core.model.DomainError.Conflict) container.chatFacade.openSession(session.summary.id) else error = result.error.message
                        }
                    } }) { Text("保存") } }, dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })
                }
            }
            if (vm.streamingDraftThinking.isNotBlank()) item { TextButton(onClick = { expanded = !expanded }) { Text("思考内容（折叠）") }; if (expanded) Text(vm.streamingDraftThinking) }
            if (vm.streamingDraftText.isNotBlank()) item { Text(vm.streamingDraftText) }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text("消息或 /STscript") })
            Button(onClick = {
                val content = input.trim(); val chatId = active?.summary?.id
                scope.launch {
                    if (content.startsWith("/")) {
                        val result = container.stscriptExecutor.execute(content.drop(1))
                        error = result.toString()
                    } else if (chatId != null && content.isNotEmpty()) {
                        when (val result = container.chatFacade.sendUserMessage(chatId, content, UUID.randomUUID().toString())) {
                            is com.stmini.core.model.DomainResult.Ok -> input = ""
                            is com.stmini.core.model.DomainResult.Err -> error = result.error.message
                        }
                    } else error = "请先从角色页创建会话"
                }
            }) { Text("发送") }
        }
        approvals.firstOrNull()?.let { request ->
            AlertDialog(onDismissRequest = {}, title = { Text("扩展权限申请") }, text = { Text("${request.capability}\n${request.summary}") },
                confirmButton = { TextButton(onClick = { scope.launch { container.extensionFacade.resolveApproval(request.requestId, true, true, request.revision) } }) { Text("本会话持续允许（重启后重置）") } },
                dismissButton = { Row { TextButton(onClick = { scope.launch { container.extensionFacade.resolveApproval(request.requestId, false, false, request.revision) } }) { Text("拒绝") }; TextButton(onClick = { scope.launch { container.extensionFacade.resolveApproval(request.requestId, true, false, request.revision) } }) { Text("仅本次允许") } } })
        }
        if (sandboxVisible) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("沙箱 · ${hostStatus.state} · generation ${hostStatus.generation}")
                TextButton(onClick = { sandboxVisible = false }) { Text("收起") }
            }
            AndroidView(factory = { host.view }, modifier = Modifier.fillMaxWidth().height(240.dp))
        } else TextButton(onClick = { sandboxVisible = true }) { Text("展开沙箱") }
    }
}
