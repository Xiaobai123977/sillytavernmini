package com.stmini.app.feature.resources

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
    val vm = remember(container) { ResourcesViewModel(container) }
    val ui by vm.state.collectAsState()
    var page by remember { mutableStateOf("资源管理") }
    var regexEdit by remember { mutableStateOf<RegexScriptId?>(null) }; var personaEdit by remember { mutableStateOf<PersonaId?>(null) }
    var editName by remember { mutableStateOf("") }
    var importKind by remember { mutableStateOf("") }
    var exportAction by remember { mutableStateOf<(suspend (android.net.Uri) -> Unit)?>(null) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { when (importKind) { "Worldbook" -> vm.importWorldbook(uri); "Preset" -> vm.importPreset(uri, PresetKind.OPENAI); "QuickReply" -> vm.importQuickReply(uri) } }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> if (uri != null) scope.launch { exportAction?.invoke(uri) } }
    val policy by container.extensionFacade.runtimeState.collectAsState()
    val approvals by container.extensionFacade.pendingApprovals.collectAsState()
    val web by container.webViewHostCoordinator.status.collectAsState()
    val active by container.chatFacade.activeSession.collectAsState()
    val worldbooks by container.resourceFacade.worldbooks.collectAsState()
    val presets by container.resourceFacade.presets.collectAsState()
    val regex by container.resourceFacade.globalRegexScripts.collectAsState()
    val quick by container.resourceFacade.quickReplySets.collectAsState()
    val personas by container.resourceFacade.personas.collectAsState()
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row { listOf("资源管理", "BASS 记忆中心", "扩展与沙箱诊断", "STscript 调试台").forEach { TextButton(onClick = { page = it }) { Text(it) } } }
        when (page) {
            "资源管理" -> LazyColumn {
                item { Text("Worldbook", style = MaterialTheme.typography.titleMedium); Row { Button(onClick = { scope.launch { vm.createWorldbook("新世界书") } }) { Text("新建") }; TextButton(onClick = { importKind = "Worldbook"; importLauncher.launch(arrayOf("application/json", "text/*")) }) { Text("JSON 导入") } } }
                items(worldbooks, key = { "w${it.id.value}" }) { item -> Row { Text(item.name, Modifier.weight(1f)); TextButton(onClick = { scope.launch { vm.setWorldbookEnabled(item.id, item.id !in container.resourceFacade.activeWorldbookState.value.globalEnabledIds) } }) { Text(if (item.id in container.resourceFacade.activeWorldbookState.value.globalEnabledIds) "关闭" else "启用") }; TextButton(onClick = { exportAction = { uri -> vm.exportWorldbook(item.id, uri) }; exportLauncher.launch("${item.name}.json") }) { Text("导出") }; TextButton(onClick = { scope.launch { vm.deleteWorldbook(item.id) } }) { Text("删除") } } }
                item { Text("Preset", style = MaterialTheme.typography.titleMedium); Row { Button(onClick = { scope.launch { vm.createPreset("新预设") } }) { Text("新建") }; TextButton(onClick = { importKind = "Preset"; importLauncher.launch(arrayOf("application/json", "text/*")) }) { Text("JSON 导入") } } }
                items(presets, key = { "p${it.id.value}" }) { item -> Row { Text(item.name, Modifier.weight(1f)); TextButton(onClick = { scope.launch { vm.activatePreset(item.id) } }) { Text(if (item.isActive) "已激活" else "激活") }; TextButton(onClick = { exportAction = { uri -> vm.exportPreset(item.id, uri) }; exportLauncher.launch("${item.name}.json") }) { Text("导出") }; TextButton(onClick = { scope.launch { vm.deletePreset(item.id) } }) { Text("删除") } } }
                item { Text("Quick Reply", style = MaterialTheme.typography.titleMedium); Row { Button(onClick = { scope.launch { vm.createQuickReply("新快捷回复") } }) { Text("新建") }; TextButton(onClick = { importKind = "QuickReply"; importLauncher.launch(arrayOf("application/json", "text/*")) }) { Text("JSON 导入") } } }
                items(quick, key = { "q${it.id.value}" }) { item -> Row { Text(item.name, Modifier.weight(1f)); TextButton(onClick = { exportAction = { uri -> vm.exportQuickReply(item.id, uri) }; exportLauncher.launch("${item.name}.json") }) { Text("导出") }; TextButton(onClick = { scope.launch { vm.deleteQuickReply(item.id) } }) { Text("删除") } } }
                item { Text("Regex（仅原生编辑）"); TextButton(onClick = { scope.launch { vm.createRegex("新正则") } }) { Text("新建") } }
                items(regex, key = { "r${it.id.value}" }) { item -> Row { Text(item.name, Modifier.weight(1f)); TextButton(onClick = { scope.launch { vm.setRegexDisabled(item.id, !item.disabled) } }) { Text(if (item.disabled) "启用" else "关闭") }; TextButton(onClick = { regexEdit = item.id; editName = item.name }) { Text("编辑") }; TextButton(onClick = { scope.launch { vm.deleteRegex(item.id) } }) { Text("删除") } } }
                item { Text("Persona（仅原生编辑）"); TextButton(onClick = { scope.launch { vm.createPersona("新人设") } }) { Text("新建") } }
                items(personas, key = { "a${it.id.value}" }) { item -> Row { Text(item.name, Modifier.weight(1f)); TextButton(onClick = { scope.launch { vm.setPersonaDefault(item.id, !item.isDefault) } }) { Text(if (item.isDefault) "默认" else "设为默认") }; TextButton(onClick = { personaEdit = item.id; editName = item.name }) { Text("编辑") }; TextButton(onClick = { scope.launch { vm.deletePersona(item.id) } }) { Text("删除") } } }
            }
            "BASS 记忆中心" -> {
                val memory by container.memoryFacade.summary.collectAsState()
                var atoms by remember { mutableStateOf("") }; var profile by remember { mutableStateOf("") }; var checkpoint by remember { mutableStateOf("") }; var hits by remember { mutableStateOf("") }
                LazyColumn { item { Text("记忆 ${memory.totalEntries} 条 · 向量 ${if (memory.embeddingEnabled) "可用" else "未配置"}"); Text(memory.config.root.toString())
                    Button(onClick = { scope.launch { atoms = vm.loadAtoms().toString() } }) { Text("查看 Recall Atoms") }; Text(atoms)
                    Button(onClick = { scope.launch { profile = vm.loadProfile().toString() } }) { Text("读取召回配置") }; Text(profile)
                    Button(onClick = { scope.launch { checkpoint = active?.summary?.id?.let { vm.loadCheckpoint(it).toString() } ?: "当前没有会话" } }) { Text("读取会话 Checkpoint") }; Text(checkpoint)
                    OutlinedTextField(ui.query, vm::setQuery, label = { Text("召回查询") })
                    Button(onClick = { scope.launch { hits = vm.recall(ui.query).toString() } }) { Text("预览召回") }; Text(hits)
                    Button(onClick = { scope.launch { vm.compact() } }) { Text("压缩记忆") }
                    Button(enabled = active != null, onClick = { scope.launch { active?.summary?.id?.let { vm.distill(it) } } }) { Text("蒸馏当前会话") }
                } }
            }
            "扩展与沙箱诊断" -> Column {
                Text("运行时活跃帧 ${policy.activeFrameCount} · 待审批 ${approvals.size}")
                approvals.forEach { Text("${it.capability} · ${it.status} · ${it.summary}") }
                Text("Epoch ${web.scopeEpoch} · Runtime ${web.runtimeId} · ${web.state} · generation ${web.generation}")
                var external by remember(policy.securityPolicy.allowExternalHttps) { mutableStateOf(policy.securityPolicy.allowExternalHttps) }
                Row { Text("外链（当前进程调试开关）"); Switch(external, { enabled -> external = enabled; scope.launch { vm.toggleExternalHttps(enabled) } }) }
                Button(onClick = { scope.launch { vm.rebuildSandbox() } }) { Text("撤销 Epoch 并重建沙箱") }
            }
            else -> Column {
                OutlinedTextField(ui.script, vm::setScript, Modifier.fillMaxWidth(), label = { Text("STscript") })
                Button(onClick = { scope.launch { vm.executeScript(ui.script) } }) { Text("执行") }
                Text(ui.output); ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
    }
    val editingRegex = regexEdit
    val editingPersona = personaEdit
    if (editingRegex != null || editingPersona != null) AlertDialog(onDismissRequest = { regexEdit = null; personaEdit = null }, title = { Text("编辑名称") }, text = { OutlinedTextField(editName, { editName = it }) }, confirmButton = { TextButton(onClick = { scope.launch { if (editingRegex != null) vm.renameRegex(editingRegex, editName) else editingPersona?.let { vm.renamePersona(it, editName) }; regexEdit = null; personaEdit = null } }) { Text("保存") } }, dismissButton = { TextButton(onClick = { regexEdit = null; personaEdit = null }) { Text("取消") } })
}
