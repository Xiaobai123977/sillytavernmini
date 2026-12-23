package com.stmini.app.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun SettingsScreen(container: StminiAppContainer, appearance: String, onAppearance: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val providers by container.aiGatewayFacade.providers.collectAsState()
    val entries by container.aiGatewayFacade.poolEntries.collectAsState()
    val logs by container.aiGatewayFacade.requestLogs.collectAsState()
    var kind by remember { mutableStateOf(ProviderKind.OPENAI_COMPATIBLE) }
    var baseUrl by remember { mutableStateOf("https://api.openai.com/v1") }
    var apiKey by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) {
            Text("AI 连接", style = MaterialTheme.typography.titleLarge)
            var menu by remember { mutableStateOf(false) }
            Box { TextButton(onClick = { menu = true }) { Text(kind.name) }; DropdownMenu(menu, { menu = false }) { ProviderKind.entries.forEach { option -> DropdownMenuItem(text = { Text(option.name) }, onClick = { kind = option; menu = false }) } } }
            OutlinedTextField(baseUrl, { baseUrl = it }, Modifier.fillMaxWidth(), label = { Text("Base URL") })
            OutlinedTextField(apiKey, { apiKey = it }, Modifier.fillMaxWidth(), label = { Text("API Key") })
            OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), label = { Text("模型名") })
            Button(onClick = { scope.launch { val provider = providers.firstOrNull(); if (provider == null) status = "请先保存连接" else status = container.aiGatewayFacade.fetchModels(provider.id).toString() } }) { Text("拉取模型") }
            Button(onClick = { scope.launch {
                try {
                    val providerId = providers.firstOrNull()?.id ?: ProviderId("provider-${UUID.randomUUID()}")
                    val config = AiProviderConfig.of(providerId, "我的 AI", kind, baseUrl, secretRef = "provider:${providerId.value}", hasApiKey = apiKey.isNotBlank(), enabled = true, updatedAtEpochMs = System.currentTimeMillis())
                    when (val saved = container.aiGatewayFacade.saveProvider(config, if (apiKey.isBlank()) SecretUpdate.Keep else SecretUpdate.Set(SecretMaterial.of(apiKey)))) {
                        is DomainResult.Err -> status = saved.error.message
                        is DomainResult.Ok -> {
                            if (model.isNotBlank()) container.aiGatewayFacade.savePoolEntry(AiPoolEntry.of(PoolEntryId("pool-${UUID.randomUUID()}"), saved.value.id, model, model, 0))
                            apiKey = ""
                            status = container.aiGatewayFacade.runDiagnostics(saved.value.id, model.ifBlank { null }).toString()
                        }
                    }
                } catch (failure: IllegalArgumentException) { status = "连接配置无效：${failure.message}" }
            } }) { Text("保存并测试连接") }
            Text(status)
        } }
        ElevatedCard(Modifier.fillMaxWidth().padding(top = 12.dp)) { Column(Modifier.padding(16.dp)) {
            Text("外观", style = MaterialTheme.typography.titleLarge)
            Row { listOf("跟随系统", "浅色", "深色").forEach { FilterChip(selected = appearance == it, onClick = { onAppearance(it) }, label = { Text(it) }) } }
        } }
        ElevatedCard(Modifier.fillMaxWidth().padding(top = 12.dp)) {
            Column(Modifier.padding(16.dp)) { TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起高玩高级设置" else "展开高玩高级设置") }
                if (advanced) {
                    Text("模型池 ${entries.size} 个")
                    entries.forEach { Text("${it.priority} · ${it.modelId} · 权重 ${it.weight}") }
                    val route by container.aiGatewayFacade.routingConfig.collectAsState()
                    Text("路由 · sticky ${route.stickySessionEnabled} · cooldown ${route.cooldownSeconds}s · failover ${route.maxFailoverAttempts} · connect ${route.connectTimeoutMs}ms · read ${route.readTimeoutMs}ms")
                    val temp = remember { mutableStateOf("0.7") }
                    OutlinedTextField(temp.value, { temp.value = it }, label = { Text("Temperature") })
                    Text("SamplingConfig 其余参数可通过模型池配置。")
                    Button(onClick = { scope.launch { status = container.aiGatewayFacade.resolvePlanSummary(PlanResolveRequest()).toString() } }) { Text("路由预览") }
                    Button(onClick = { scope.launch { status = providers.firstOrNull()?.let { container.aiGatewayFacade.runDiagnostics(it.id).toString() } ?: "暂无服务商" } }) { Text("四步连通性诊断") }
                    Button(onClick = { status = logs.joinToString("\n") { it.redactedSummary } }) { Text("脱敏请求日志") }
                }
            }
        }
    }
}
