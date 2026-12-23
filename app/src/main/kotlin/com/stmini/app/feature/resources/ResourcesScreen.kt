package com.stmini.app.feature.resources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.launch

fun BridgeSecurityPolicy.withAllowExternalHttps(enabled: Boolean): BridgeSecurityPolicy = BridgeSecurityPolicy.of(
    maxMessageBytes = maxMessageBytes, maxJsonDepth = maxJsonDepth, maxIdentifierLength = maxIdentifierLength,
    maxStringValueLength = maxStringValueLength, requestTimeoutMs = requestTimeoutMs,
    allowExternalHttps = enabled, allowedExternalHttpsHosts = allowedExternalHttpsHosts,
)

@Composable
fun ResourcesScreen(container: StminiAppContainer) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf("资源管理") }
    var output by remember { mutableStateOf("") }
    var script by remember { mutableStateOf("") }
    val policy by container.extensionFacade.runtimeState.collectAsState()
    val approvals by container.extensionFacade.pendingApprovals.collectAsState()
    val web by container.webViewHostCoordinator.status.collectAsState()
    val worldbooks by container.resourceFacade.worldbooks.collectAsState()
    val presets by container.resourceFacade.presets.collectAsState()
    val regex by container.resourceFacade.globalRegexScripts.collectAsState()
    val quick by container.resourceFacade.quickReplySets.collectAsState()
    val personas by container.resourceFacade.personas.collectAsState()
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row { listOf("资源管理", "BASS 记忆中心", "扩展与沙箱诊断", "STscript 调试台").forEach { TextButton(onClick = { page = it }) { Text(it) } } }
        when (page) {
            "资源管理" -> LazyColumn {
                item { Text("Worldbook", style = MaterialTheme.typography.titleMedium); TextButton(onClick = { scope.launch { container.resourceFacade.createWorldbook("新世界书") } }) { Text("新建") } }
                items(worldbooks) { item -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(item.name); TextButton(onClick = { scope.launch { val state = container.resourceFacade.activeWorldbookState.value; container.resourceFacade.setGlobalWorldbookEnabled(item.id, item.id !in state.globalEnabledIds, state.revision) } }) { Text(if (item.id in container.resourceFacade.activeWorldbookState.value.globalEnabledIds) "关闭" else "启用") }; TextButton(onClick = { scope.launch { container.resourceFacade.deleteWorldbook(item.id) } }) { Text("删除") } } }
                item { Text("Presets", style = MaterialTheme.typography.titleMedium); TextButton(onClick = { scope.launch { container.resourceFacade.createPreset("新预设", PresetKind.OPENAI) } }) { Text("新建") } }
                items(presets) { item -> Row { Text(item.name, Modifier.weight(1f)); TextButton(onClick = { scope.launch { container.resourceFacade.setActivePreset(item.id) } }) { Text(if (item.isActive) "已激活" else "激活") } } }
                item { Text("Quick Reply", style = MaterialTheme.typography.titleMedium); TextButton(onClick = { scope.launch { container.resourceFacade.createQuickReplySet("新快捷回复") } }) { Text("新建") } }
                items(quick) { Text(it.name) }
                item { Text("Regex"); TextButton(onClick = { scope.launch { container.resourceFacade.createGlobalRegex("新正则") } }) { Text("新建") } }
                items(regex) { Text(it.name) }
                item { Text("Persona"); TextButton(onClick = { scope.launch { container.resourceFacade.createPersona("新人设") } }) { Text("新建") } }
                items(personas) { Text(it.name) }
            }
            "BASS 记忆中心" -> Column {
                val memory by container.memoryFacade.summary.collectAsState()
                Text("记忆 ${memory.totalEntries} 条 · 向量 ${if (memory.embeddingEnabled) "可用" else "未配置"}")
                Button(onClick = { scope.launch { output = container.memoryFacade.listRecallAtoms(MemoryScopeKind.GLOBAL, "global", PageRequest(limit = 50)).toString() } }) { Text("查看 Recall Atoms") }
                Button(onClick = { scope.launch { output = container.memoryFacade.getRecallProfile(MemoryScopeKind.GLOBAL, "global").toString() } }) { Text("读取召回配置") }
                Button(onClick = { scope.launch { output = container.memoryFacade.listMemories("global", PageRequest(limit = 50)).toString() } }) { Text("查看记忆摘要") }
                Button(onClick = { scope.launch { output = container.memoryFacade.previewRecall("global", script).toString() } }) { Text("预览召回") }
                Button(onClick = { scope.launch { output = container.memoryFacade.triggerCompaction("global").toString() } }) { Text("压缩") }
                Text(output)
            }
            "扩展与沙箱诊断" -> Column {
                Text("运行时活跃帧 ${policy.activeFrameCount} · 待审批 ${approvals.size}")
                Text("Epoch ${web.scopeEpoch} · Runtime ${web.runtimeId} · ${web.state} · generation ${web.generation}")
                var external by remember(policy.securityPolicy.allowExternalHttps) { mutableStateOf(policy.securityPolicy.allowExternalHttps) }
                Row { Text("外链（当前进程调试开关）"); Switch(external, { enabled -> external = enabled; scope.launch { container.extensionFacade.updateBridgeSecurityPolicy(policy.securityPolicy.withAllowExternalHttps(enabled)) } }) }
                Button(onClick = { scope.launch { container.webViewHostCoordinator.requestRebuild("manual_epoch_revoke") } }) { Text("撤销 Epoch 并重建沙箱") }
            }
            else -> Column {
                OutlinedTextField(script, { script = it }, Modifier.fillMaxWidth(), label = { Text("STscript") })
                Button(onClick = { scope.launch { output = container.stscriptExecutor.execute(script).toString() } }) { Text("执行") }
                Text(output)
            }
        }
    }
}
