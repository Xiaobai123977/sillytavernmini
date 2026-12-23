package com.stmini.app.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.AppearancePreference
import com.stmini.core.model.*
import kotlinx.coroutines.launch

private class SharedPreferencesAppearanceStore(private val context: android.content.Context): AppearanceStore {
    private val preferences get() = context.getSharedPreferences("stmini_ui", android.content.Context.MODE_PRIVATE)
    init { AppearancePreference.mode = read() }
    override fun read() = preferences.getString("appearance", "跟随系统") ?: "跟随系统"
    override fun write(value: String) { preferences.edit().putString("appearance", value).apply(); AppearancePreference.mode = value }
}

@Composable
fun SettingsScreen(container: StminiAppContainer) {
    val context = LocalContext.current.applicationContext
    val vm = remember(container) { SettingsViewModel(container, SharedPreferencesAppearanceStore(context)) }
    val ui by vm.state.collectAsState()
    val providers by container.aiGatewayFacade.providers.collectAsState()
    val entries by container.aiGatewayFacade.poolEntries.collectAsState()
    val route by container.aiGatewayFacade.routingConfig.collectAsState()
    val logs by container.aiGatewayFacade.requestLogs.collectAsState()
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(ProviderKind.OPENAI_COMPATIBLE) }
    var baseUrl by remember { mutableStateOf("https://api.openai.com/v1") }
    var apiKey by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var response by remember { mutableStateOf("") }
    var temp by remember { mutableStateOf("0.7") }; var topP by remember { mutableStateOf("1.0") }; var topK by remember { mutableStateOf("") }
    var maxTokens by remember { mutableStateOf("") }; var presence by remember { mutableStateOf("0") }; var frequency by remember { mutableStateOf("0") }
    var stopText by remember { mutableStateOf("") }; var stopMode by remember { mutableStateOf("Unset") }
    var cooldown by remember(route) { mutableStateOf(route.cooldownSeconds.toString()) }; var failover by remember(route) { mutableStateOf(route.maxFailoverAttempts.toString()) }
    var connectTimeout by remember(route) { mutableStateOf(route.connectTimeoutMs.toString()) }; var readTimeout by remember(route) { mutableStateOf(route.readTimeoutMs.toString()) }
    var sticky by remember(route) { mutableStateOf(route.stickySessionEnabled) }
    var headersText by remember { mutableStateOf("") }; var sensitiveText by remember { mutableStateOf("") }
    var editEntry by remember { mutableStateOf<AiPoolEntry?>(null) }
    var samplingEntryId by remember { mutableStateOf<PoolEntryId?>(null) }
    var addingEntry by remember { mutableStateOf(false) }
    var editProvider by remember { mutableStateOf<AiProviderConfig?>(null) }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("AI 连接", style = MaterialTheme.typography.titleLarge)
            Text("选择服务商，填写 Key 后即可拉取模型并测试连接。")
            var menu by remember { mutableStateOf(false) }
            val presetName = when (kind) { ProviderKind.OPENAI_COMPATIBLE -> "OpenAI / 兼容服务"; ProviderKind.ANTHROPIC -> "Anthropic"; ProviderKind.GEMINI -> "Gemini" }
            Box { TextButton(onClick = { menu = true }) { Text(presetName) }; DropdownMenu(menu, { menu = false }) {
                listOf(ProviderKind.OPENAI_COMPATIBLE, ProviderKind.ANTHROPIC, ProviderKind.GEMINI).forEach { choice -> DropdownMenuItem(text = { Text(when (choice) { ProviderKind.OPENAI_COMPATIBLE -> "OpenAI / OpenAI 兼容"; ProviderKind.ANTHROPIC -> "Anthropic"; ProviderKind.GEMINI -> "Gemini" }) }, onClick = {
                    kind = choice
                    baseUrl = when (choice) { ProviderKind.OPENAI_COMPATIBLE -> "https://api.openai.com/v1"; ProviderKind.ANTHROPIC -> "https://api.anthropic.com/v1"; ProviderKind.GEMINI -> "https://generativelanguage.googleapis.com/v1beta" }
                    model = when (choice) { ProviderKind.OPENAI_COMPATIBLE -> "gpt-4o-mini"; ProviderKind.ANTHROPIC -> "claude-3-5-haiku-latest"; ProviderKind.GEMINI -> "gemini-2.0-flash" }
                    menu = false
                }) }
            } }
            OutlinedTextField(baseUrl, { baseUrl = it }, Modifier.fillMaxWidth(), label = { Text("服务地址（已提供常用默认值）") })
            OutlinedTextField(apiKey, { apiKey = it }, Modifier.fillMaxWidth(), label = { Text("API Key") })
            OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), label = { Text("模型名，也可从下方选择") })
            Button(onClick = { scope.launch { when (val fetched = vm.saveAndFetchModels(kind, baseUrl, apiKey)) { is DomainResult.Ok -> { apiKey = ""; response = "服务商已保存 · 找到 ${fetched.value.size} 个模型" }; is DomainResult.Err -> response = "未能拉取模型：${fetched.error.message}" } } }) { Text("保存并拉取模型") }
            if (ui.modelChoices.isNotEmpty()) {
                Text("点选模型")
                ui.modelChoices.forEach { choice -> FilterChip(selected = model == choice.id, onClick = { model = choice.id }, label = { Text(choice.displayName.ifBlank { choice.id }) }) }
            }
            Button(onClick = { scope.launch { when (val saved = vm.saveQuickConnection(kind, baseUrl, apiKey, model)) { is DomainResult.Ok -> { apiKey = ""; response = ui.message ?: "配置已保存 · 连接状态已更新" }; is DomainResult.Err -> response = saved.error.message } } }) { Text("保存并测试连接") }
            Text(response.ifBlank { ui.message.orEmpty() }, color = if (response.contains("失败") || ui.validationErrors.isNotEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        } } }
        item { ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Text("外观", style = MaterialTheme.typography.titleLarge); Row { listOf("跟随系统", "浅色", "深色").forEach { mode -> FilterChip(selected = ui.appearance == mode, onClick = { vm.setAppearance(mode) }, label = { Text(mode) }) } } } } }
        item { ElevatedCard(Modifier.fillMaxWidth()) { TextButton(onClick = { advanced = !advanced }, modifier = Modifier.fillMaxWidth()) { Text(if (advanced) "收起高玩高级设置" else "展开高玩高级设置") } } }
        if (advanced) {
            item { Text("多 Key 模型池", style = MaterialTheme.typography.titleLarge) }
            items(entries, key = { it.id.value }) { entry -> Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text("${entry.displayName} · ${entry.providerId.value}")
                Row { Text("${entry.modelId} · priority ${entry.priority} · weight ${entry.weight} · enabled ${entry.enabled}", Modifier.weight(1f)); TextButton(onClick = { editEntry = entry }) { Text("编辑") }; TextButton(onClick = { samplingEntryId = entry.id; temp = entry.sampling.temperature?.toString().orEmpty(); topP = entry.sampling.topP?.toString().orEmpty(); topK = entry.sampling.topK?.toString().orEmpty(); maxTokens = entry.sampling.maxOutputTokens?.toString().orEmpty(); presence = entry.sampling.presencePenalty?.toString().orEmpty(); frequency = entry.sampling.frequencyPenalty?.toString().orEmpty(); when (val stops = entry.sampling.stopSequences) { OptionalField.Unset -> stopMode = "Unset"; is OptionalField.Explicit -> { stopMode = if (stops.value.isEmpty()) "Explicit empty" else "List"; stopText = stops.value.joinToString("\n") } } }) { Text("采样") }; TextButton(onClick = { scope.launch { vm.deletePoolEntry(entry.id) } }) { Text("删除") } }
            } }
            item { Button(enabled = providers.isNotEmpty(), onClick = { addingEntry = true }) { Text("新增模型池项") } }
            item { Text("SamplingConfig · 全部 7 项", style = MaterialTheme.typography.titleMedium) }
            item { OutlinedTextField(temp, { temp = it }, label = { Text("temperature") }); OutlinedTextField(topP, { topP = it }, label = { Text("topP") }); OutlinedTextField(topK, { topK = it }, label = { Text("topK") }); OutlinedTextField(maxTokens, { maxTokens = it }, label = { Text("maxOutputTokens") }); OutlinedTextField(presence, { presence = it }, label = { Text("presencePenalty") }); OutlinedTextField(frequency, { frequency = it }, label = { Text("frequencyPenalty") });
                Row { listOf("Unset", "Explicit empty", "List").forEach { mode -> FilterChip(selected = stopMode == mode, onClick = { stopMode = mode }, label = { Text(mode) }) } }
                if (stopMode == "List") OutlinedTextField(stopText, { stopText = it }, label = { Text("stopSequences, 每行一项") })
                Button(enabled = entries.isNotEmpty(), onClick = { scope.launch { val e = entries.firstOrNull { it.id == samplingEntryId } ?: entries.first(); val stops: OptionalField<List<String>> = when (stopMode) { "Unset" -> OptionalField.Unset; "Explicit empty" -> OptionalField.Explicit.ofList(emptyList()); else -> OptionalField.Explicit.ofList(stopText.lines().filter { it.isNotBlank() }) }; val sampling = SamplingConfig.of(temp.toDoubleOrNull(), topP.toDoubleOrNull(), topK.toIntOrNull(), maxTokens.toIntOrNull(), presence.toDoubleOrNull(), frequency.toDoubleOrNull(), stops); val result = vm.updateSampling(e, sampling); response = result.toString() } }) { Text("保存采样参数") }
            }
            item { Text("AiRoutingConfig", style = MaterialTheme.typography.titleMedium) }
            item { Row { Switch(sticky, { sticky = it }); Text("stickySessionEnabled") }; OutlinedTextField(cooldown, { cooldown = it }, label = { Text("cooldownSeconds") }); OutlinedTextField(failover, { failover = it }, label = { Text("maxFailoverAttempts") }); OutlinedTextField(connectTimeout, { connectTimeout = it }, label = { Text("connectTimeoutMs") }); OutlinedTextField(readTimeout, { readTimeout = it }, label = { Text("readTimeoutMs") });
                Button(onClick = { scope.launch { val result = vm.updateRouting(AiRoutingConfig(sticky, cooldown.toIntOrNull() ?: -1, failover.toIntOrNull() ?: -1, connectTimeout.toLongOrNull() ?: 0, readTimeout.toLongOrNull() ?: 0)); response = (result as? DomainResult.Err)?.error?.message ?: "路由已保存" } }) { Text("保存路由") }
                ui.validationErrors.forEach { (key, message) -> Text("$key：$message", color = MaterialTheme.colorScheme.error) }
            }
            item { Text("自定义 Headers", style = MaterialTheme.typography.titleMedium); OutlinedTextField(headersText, { headersText = it }, Modifier.fillMaxWidth(), label = { Text("每行 Name: value") }); OutlinedTextField(sensitiveText, { sensitiveText = it }, Modifier.fillMaxWidth(), label = { Text("敏感 Header 名称，每行一项") }); Button(enabled = providers.isNotEmpty(), onClick = { scope.launch { val provider = providers.first(); val headers = headersText.lines().mapNotNull { line -> line.substringBefore(":", "").takeIf { it.isNotBlank() }?.let { it.trim() to line.substringAfter(":", "").trim() } }.toMap(); response = vm.saveHeaders(provider, headers, sensitiveText.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()).toString() } }) { Text("保存 Header") } }
            item { Button(onClick = { scope.launch { response = vm.resolvePlan().toString() } }) { Text("路由预览") } }
            item { Button(enabled = providers.isNotEmpty(), onClick = { scope.launch { response = vm.diagnostics(providers.first().id).let { result -> if (result is DomainResult.Ok) result.value.steps.joinToString("\n") { step -> "${if (step.passed) "✓" else "✗"} ${step.step} · ${step.detail}${step.suggestion?.let { " · 建议：$it" }.orEmpty()}" } else result.toString() } } }) { Text("四步连通性诊断") }; Text(response) }
            items(logs, key = { it.id }) { Text("${it.timestampEpochMs} · ${it.modelId} · ${it.redactedSummary}") }
        }
    }
    if (editEntry != null || addingEntry) {
        var modelName by remember(editEntry, addingEntry) { mutableStateOf(editEntry?.modelId.orEmpty()) }; var displayName by remember(editEntry, addingEntry) { mutableStateOf(editEntry?.displayName.orEmpty()) }
        var priority by remember(editEntry, addingEntry) { mutableStateOf(editEntry?.priority?.toString() ?: "0") }; var weight by remember(editEntry, addingEntry) { mutableStateOf(editEntry?.weight?.toString() ?: "1") }; var enabled by remember(editEntry, addingEntry) { mutableStateOf(editEntry?.enabled ?: true) }; var overrideKey by remember(editEntry, addingEntry) { mutableStateOf("") }; var clearOverride by remember(editEntry, addingEntry) { mutableStateOf(false) }; var selectedProvider by remember(editEntry, addingEntry, providers) { mutableStateOf(editEntry?.providerId ?: providers.firstOrNull()?.id) }
        AlertDialog(onDismissRequest = { editEntry = null; addingEntry = false }, title = { Text("模型池项") }, text = { Column { var providerMenu by remember { mutableStateOf(false) }; Box { TextButton(onClick = { providerMenu = true }) { Text(selectedProvider?.value ?: "选择服务商") }; DropdownMenu(providerMenu, { providerMenu = false }) { providers.forEach { provider -> DropdownMenuItem(text = { Text(provider.name) }, onClick = { selectedProvider = provider.id; providerMenu = false }) } } }; OutlinedTextField(modelName, { modelName = it }, label = { Text("modelId") }); OutlinedTextField(displayName, { displayName = it }, label = { Text("displayName") }); OutlinedTextField(priority, { priority = it }, label = { Text("priority") }); OutlinedTextField(weight, { weight = it }, label = { Text("weight") }); Row { Switch(enabled, { enabled = it }); Text("enabled") }; OutlinedTextField(overrideKey, { overrideKey = it }, label = { Text("overrideApiKey（留空保留）") }); Row { Checkbox(clearOverride, { clearOverride = it }); Text("清除 override API Key") } } }, confirmButton = { TextButton(onClick = { scope.launch { val providerId = selectedProvider ?: providers.firstOrNull()?.id ?: return@launch; response = vm.savePoolEntry(providerId, modelName, displayName, priority.toIntOrNull() ?: -1, weight.toIntOrNull() ?: 0, enabled, overrideKey, editEntry?.id, clearOverride = clearOverride).toString(); editEntry = null; addingEntry = false } }) { Text("保存") } }, dismissButton = { TextButton(onClick = { editEntry = null; addingEntry = false }) { Text("取消") } })
    }
}
