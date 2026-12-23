package com.stmini.app.feature.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun ChatScreen(container: StminiAppContainer, onSwitchToCharacters: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vm = remember(container) { ChatViewModel(container) }
    val vmState by vm.state.collectAsState()
    val sessions by container.chatFacade.sessions.collectAsState()
    val active by container.chatFacade.activeSession.collectAsState()
    val stream by container.chatFacade.streamState.collectAsState()
    val approvals by container.extensionFacade.pendingApprovals.collectAsState()
    val speechState by container.speechFacade.playbackState.collectAsState()
    val pickAttachment = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val source = com.stmini.app.platform.SafByteSource(context.contentResolver, uri, 64L * 1024L * 1024L)
            vm.prepareAttachment(source, source.prepareDisplayName(), context.contentResolver.getType(uri))
        }
    }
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
    DisposableEffect(container, active?.summary?.id) {
        val chatId = active?.summary?.id
        onDispose { if (chatId != null) container.speechFacade.stopChat(chatId) }
    }
    LaunchedEffect(active?.summary?.id) { vm.selectChat(active?.summary?.id) }
    LaunchedEffect(stream, active?.summary?.id) { vm.onStream(stream) }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (sessions.isNotEmpty()) {
                var menu by remember { mutableStateOf(false) }
                Box { TextButton(onClick = { menu = true }) { Text(active?.summary?.title ?: "选择会话") }; DropdownMenu(menu, { menu = false }) {
                    sessions.forEach { session -> DropdownMenuItem(text = { Text(session.title.ifBlank { session.id.value }) }, onClick = { menu = false; scope.launch { when (val result = vm.switchChat(session.id)) { is DomainResult.Err -> error = result.error.message; else -> Unit } } }) }
                } }
            }
            TextButton(onClick = { onSwitchToCharacters?.invoke() }) { Text("角色") }
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起调试" else "调试") }
        }
        if (expanded) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = { scope.launch { active?.summary?.id?.let { id -> when (val result = vm.preview(id, input)) { is DomainResult.Ok -> preview = "估算 Token ${result.value.estimatedTokens}"; is DomainResult.Err -> error = result.error.message } } } }) { Text("预览提示") }
            Button(onClick = { scope.launch { active?.summary?.id?.let { vm.distill(it) } } }) { Text("蒸馏记忆") }
            Button(onClick = { scope.launch { active?.summary?.id?.let { vm.cancel(it) } } }) { Text("取消生成") }
            Button(onClick = { scope.launch { container.webViewHostCoordinator.requestRebuild("chat_session_switch") } }) { Text("重建沙箱") }
            Text(preview)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(active?.messages.orEmpty(), key = { it.id.value }) { message ->
                var open by remember(message.id) { mutableStateOf(false) }
                var editing by remember(message.id) { mutableStateOf(false) }
                var editedText by remember(message.id) { mutableStateOf(message.text) }
                ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Text(message.speakerName.ifBlank { message.role }); TextButton(onClick = { open = !open }) { Text(if (open) "收起" else "操作") } }
                    Text(message.text)
                    if (open) Row {
                        if (message.role == "assistant" || message.role == "character") TextButton(onClick = { scope.launch { active?.summary?.id?.let { vm.toggleSpeech(it, message) } } }) { Text(if (speechState.messageId == message.id && (speechState.playing || speechState.loading)) "停止朗读" else "朗读") }
                        TextButton(onClick = { editedText = message.text; editing = true }) { Text("编辑") }
                        TextButton(onClick = { vm.render(WebViewRenderRequest("message_${message.id.value.take(48).replace(Regex("[^A-Za-z0-9_-]"), "_")}", message.text, message.speakerName, chatId = active?.summary?.id, messageId = message.id, swipeIndex = message.activeSwipeIndex)) }) { Text("沙箱渲染") }
                        TextButton(onClick = { scope.launch { active?.summary?.id?.let { vm.regenerate(it, message.id) } } }) { Text("重生成") }
                        TextButton(onClick = { scope.launch { active?.summary?.id?.let { vm.fork(it, message.id) } } }) { Text("分支") }
                        TextButton(onClick = { scope.launch { active?.summary?.id?.let { vm.deleteMessage(it, message.id) } } }) { Text("删除") }
                        if (message.swipes.size > 1) TextButton(onClick = { scope.launch { active?.summary?.id?.let { vm.swipe(it, message.id, (message.activeSwipeIndex + 1) % message.swipes.size); vm.openSession(it) } } }) { Text("下一条") }
                    }
                } }
                if (editing) AlertDialog(onDismissRequest = { editing = false }, title = { Text("编辑消息") }, text = { OutlinedTextField(editedText, { editedText = it }) }, confirmButton = { TextButton(onClick = { editing = false; scope.launch {
                    val session = active ?: return@launch
                    when (val result = vm.editMessage(session.summary.id, message.id, session.summary.revision, editedText)) { is DomainResult.Err -> error = result.error.message; else -> vm.openSession(session.summary.id) }
                } }) { Text("保存") } }, dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })
            }
            if (vmState.streamingDraftThinking.isNotBlank()) item { TextButton(onClick = { expanded = !expanded }) { Text("思考内容（折叠）") }; if (expanded) Text(vmState.streamingDraftThinking) }
            if (vmState.streamingDraftText.isNotBlank()) item { Text(vmState.streamingDraftText) }
        }
        (vmState.error ?: error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (vmState.pendingAttachments.isNotEmpty()) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            vmState.pendingAttachments.forEachIndexed { index, attachment -> AssistChip(onClick = { vm.removeAttachment(index) }, label = { Text("${attachment.fileName} · ${attachment.sizeBytes}B ×") }) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text("消息或 /STscript") })
            TextButton(onClick = { pickAttachment.launch(arrayOf("image/*", "application/pdf", "application/vnd.openxmlformats-officedocument.*", "application/msword", "text/plain")) }) { Text("附带文件") }
            Button(onClick = { val content = input.trim(); val chatId = active?.summary?.id; scope.launch {
                if (content.startsWith("/")) error = vm.executeScript(content.drop(1)).toString()
                else if (chatId != null && (content.isNotEmpty() || vmState.pendingAttachments.isNotEmpty())) when (val result = vm.send(chatId, content, UUID.randomUUID().toString())) { is DomainResult.Ok -> input = ""; is DomainResult.Err -> error = result.error.message }
                else error = "请先从角色页创建会话"
            } }) { Text("发送") }
        }
        approvals.firstOrNull()?.let { request -> AlertDialog(onDismissRequest = {}, title = { Text("扩展权限申请") }, text = { Text("${request.capability}\n${request.summary}") },
            confirmButton = { TextButton(onClick = { scope.launch { vm.approve(request, true, true) } }) { Text("本会话持续允许（重启后重置）") } },
            dismissButton = { Row { TextButton(onClick = { scope.launch { vm.approve(request, false, false) } }) { Text("拒绝") }; TextButton(onClick = { scope.launch { vm.approve(request, true, false) } }) { Text("仅本次允许") } } }) }
        if (sandboxVisible) { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("沙箱 · ${hostStatus.state} · generation ${hostStatus.generation}"); TextButton(onClick = { sandboxVisible = false }) { Text("收起") } }; AndroidView(factory = { host.view }, modifier = Modifier.fillMaxWidth().height(240.dp)) }
        else TextButton(onClick = { sandboxVisible = true }) { Text("展开沙箱") }
    }
}
