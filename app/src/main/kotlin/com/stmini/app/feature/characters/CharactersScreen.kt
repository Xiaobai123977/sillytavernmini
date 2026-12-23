package com.stmini.app.feature.characters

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
import com.stmini.core.runtime.CapabilityManifestDetector
import kotlinx.coroutines.launch

@Composable
fun CharactersScreen(container: StminiAppContainer, onOpenChat: (ChatId) -> Unit) {
    val scope = rememberCoroutineScope()
    val characters by container.characterFacade.characters.collectAsState()
    var report by remember { mutableStateOf("") }
    var groupDialog by remember { mutableStateOf(false) }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            when (val result = container.safAssetTransferCoordinator.importCard(uri)) {
                is DomainResult.Err -> report = result.error.message
                is DomainResult.Ok -> {
                    val character = result.value.character
                    val manifest = CapabilityManifestDetector().detect(character.rawDocument)
                    report = "${character.summary.name}\n规格 ${character.summary.specVersion} · ${character.summary.containerFormat}\n能力等级 ${manifest.level}\n能力 ${manifest.capabilities}\n不支持 ${manifest.unsupportedCapabilities}\n警告 ${result.value.warnings.joinToString { it.message }}"
                }
            }
        }
    }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Button(onClick = { import.launch(arrayOf("image/png", "application/zip", "application/json", "*/*")) }, modifier = Modifier.fillMaxWidth().height(64.dp)) { Text("导入角色卡") }
        TextButton(onClick = { groupDialog = true }) { Text("新建群聊") }
        LazyColumn { items(characters, key = { it.id.value }) { character ->
            ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) { Text(character.name, style = MaterialTheme.typography.titleMedium); Text("${character.specVersion} · ${character.containerFormat}") }
                    TextButton(onClick = { scope.launch {
                        when (val created = container.chatFacade.createSession(character.id)) {
                            is DomainResult.Ok -> onOpenChat(created.value.summary.id)
                            is DomainResult.Err -> report = created.error.message
                        }
                    } }) { Text("开聊") }
                    TextButton(onClick = { scope.launch { container.characterFacade.deleteCharacter(character.id) } }) { Text("删除") }
                }
            }
        } }
        if (report.isNotBlank()) Text(report)
    }
    if (groupDialog) {
        var name by remember { mutableStateOf("") }
        val selected = remember { mutableStateListOf<CharacterId>() }
        var strategy by remember { mutableStateOf(GroupActivationStrategy.NATURAL) }
        AlertDialog(onDismissRequest = { groupDialog = false }, title = { Text("新建群聊") }, text = {
            Column { OutlinedTextField(name, { name = it }, label = { Text("名称") }); characters.forEach { character -> Row { Checkbox(character.id in selected, { checked -> if (checked) selected.add(character.id) else selected.remove(character.id) }); Text(character.name) } }; Text("策略：$strategy"); TextButton(onClick = { strategy = GroupActivationStrategy.entries[(strategy.ordinal + 1) % GroupActivationStrategy.entries.size] }) { Text("切换策略") } }
        }, confirmButton = { TextButton(enabled = name.isNotBlank() && selected.isNotEmpty(), onClick = { groupDialog = false; scope.launch {
            when (val created = container.groupFacade.createGroup(name, selected.toList(), strategy)) {
                is DomainResult.Err -> report = created.error.message
                is DomainResult.Ok -> when (val session = container.chatFacade.createGroupSession(created.value.summary.id)) { is DomainResult.Ok -> onOpenChat(session.value.summary.id); is DomainResult.Err -> report = session.error.message }
            }
        } }) { Text("创建并开聊") } }, dismissButton = { TextButton(onClick = { groupDialog = false }) { Text("取消") } })
    }
}
