package com.stmini.app.feature.characters

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.launch

@Composable
fun CharactersScreen(container: StminiAppContainer, onOpenChat: (ChatId) -> Unit) {
    val scope = rememberCoroutineScope()
    val vm = remember(container) { CharactersViewModel(container) }
    val state by vm.state.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    var groupDialog by remember { mutableStateOf(false) }
    var formatMenu by remember { mutableStateOf<CharacterId?>(null) }
    var exportTarget by remember { mutableStateOf<Pair<CharacterId, CardContainerFormat>?>(null) }
    var showImportReport by remember { mutableStateOf(false) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { scope.launch { vm.importCard(it) } } }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val target = exportTarget
        if (uri != null && target != null) scope.launch { val result = vm.exportCard(target.first, target.second, uri); if (result is DomainResult.Err) Unit }
    }
    LaunchedEffect(vm) { vm.effects.collect { effect -> if (effect is CharactersEffect.OpenChat) onOpenChat(effect.chatId) } }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Button(onClick = { importLauncher.launch(arrayOf("image/png", "application/zip", "application/json", "*/*")) }, modifier = Modifier.fillMaxWidth().height(64.dp)) { Text("导入角色卡") }
        TextButton(onClick = { groupDialog = true }) { Text("新建群聊") }
        LazyColumn { items(characters, key = { it.id.value }) { character ->
            ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) { Text(character.name, style = MaterialTheme.typography.titleMedium); Text("${character.specVersion} · ${character.containerFormat}") }
                    TextButton(onClick = { scope.launch { vm.openCharacter(character.id) } }) { Text("开聊") }
                    Box { TextButton(onClick = { formatMenu = character.id }) { Text("导出") }; DropdownMenu(formatMenu == character.id, { formatMenu = null }) {
                        listOf(CardContainerFormat.PNG, CardContainerFormat.CHARX, CardContainerFormat.JSON).forEach { format -> DropdownMenuItem(text = { Text(format.name) }, onClick = {
                            formatMenu = null; exportTarget = character.id to format
                            val extension = when (format) { CardContainerFormat.PNG -> "png"; CardContainerFormat.CHARX -> "charx"; else -> "json" }
                            exportLauncher.launch("${character.name}.$extension")
                        }) }
                    } }
                    TextButton(onClick = { scope.launch { vm.deleteCharacter(character.id) } }) { Text("删除") }
                }
            }
        } }
        state.importReport?.let { report ->
            TextButton(onClick = { showImportReport = true }) { Text("查看导入能力与提示") }
            if (showImportReport) AlertDialog(
                onDismissRequest = { showImportReport = false },
                title = { Text("角色卡导入说明") },
                text = { Text(report, Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium) },
                confirmButton = { TextButton(onClick = { showImportReport = false }) { Text("知道了") } },
            )
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    if (groupDialog) {
        var name by remember { mutableStateOf("") }
        val selected = remember { mutableStateListOf<CharacterId>() }
        var strategy by remember { mutableStateOf(GroupActivationStrategy.NATURAL) }
        AlertDialog(onDismissRequest = { groupDialog = false }, title = { Text("新建群聊") }, text = {
            Column { OutlinedTextField(name, { name = it }, label = { Text("名称") }); characters.forEach { character -> Row { Checkbox(character.id in selected, { checked -> if (checked) selected.add(character.id) else selected.remove(character.id) }); Text(character.name) } }; Text("策略：$strategy"); TextButton(onClick = { strategy = GroupActivationStrategy.entries[(strategy.ordinal + 1) % GroupActivationStrategy.entries.size] }) { Text("切换策略") } }
        }, confirmButton = { TextButton(onClick = { scope.launch { val result = vm.createGroup(name, selected.toList(), strategy); if (result is DomainResult.Ok) groupDialog = false } }) { Text("创建并开聊") } }, dismissButton = { TextButton(onClick = { groupDialog = false }) { Text("取消") } })
    }
}
