package com.stmini.app.feature.resources

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.engine.databank.DataBankService
import com.stmini.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 轻量宿主：协调器把 DataBankService 注入到这里之前，界面也能安全渲染空状态。 */
object DataBankHost {
    @Volatile var service: DataBankService? = null
}

private const val IMPORT_MIME_TYPES = "text/plain,text/markdown,application/pdf,application/vnd.openxmlformats-officedocument.wordprocessingml.document,application/epub+zip"

private fun DataBankScope.badge(): String = when (this) {
    DataBankScope.GLOBAL -> "全局"
    DataBankScope.CHARACTER -> "角色"
    DataBankScope.CHAT -> "单聊"
}

@Composable
internal fun DataBankSection(
    service: DataBankService?,
    activeCharacterId: String?,
    activeChatId: String?,
    onNotify: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val context = androidx.compose.ui.platform.LocalContext.current
    val snapshot by (service?.state?.collectAsState() ?: remember { mutableStateOf(DataBankSnapshot()) })
    var scopeFilter by remember { mutableStateOf(0) } // 0 全部 / 1 全局 / 2 角色 / 3 单聊

    var showCreateDialog by remember { mutableStateOf(false) }
    var previewDoc by remember { mutableStateOf<DataBankDocument?>(null) }
    var deleteTarget by remember { mutableStateOf<DataBankDocument?>(null) }
    var testQuery by remember { mutableStateOf("") }
    var testHits by remember { mutableStateOf<List<DataBankHit>>(emptyList()) }
    var injectionPreview by remember { mutableStateOf<String?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || service == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) { StminiDataBankSafIo.readBytes(context.contentResolver, uri) }
            if (bytes == null) { onNotify("无法读取所选文件", true); return@launch }
            val fileName = withContext(Dispatchers.IO) {
                StminiDataBankSafIo.queryDisplayName(context.contentResolver, uri) ?: "导入文档.txt"
            }
            val targetScope = when (scopeFilter) {
                2 -> DataBankScope.CHARACTER
                3 -> DataBankScope.CHAT
                else -> DataBankScope.GLOBAL
            }
            val targetScopeId = when (targetScope) {
                DataBankScope.CHARACTER -> activeCharacterId
                DataBankScope.CHAT -> activeChatId
                else -> null
            }
            when (val r = service.addDocumentFromBytes(fileName, bytes, targetScope, targetScopeId)) {
                is DomainResult.Ok -> onNotify("已导入「" + r.value.title + "」（" + r.value.chunkCount + " 块）", false)
                is DomainResult.Err -> onNotify(r.error.message, true)
            }
        }
    }

    val docs = remember(snapshot, scopeFilter) {
        val list = snapshot.documents
        when (scopeFilter) {
            1 -> list.filter { it.scope == DataBankScope.GLOBAL }
            2 -> list.filter { it.scope == DataBankScope.CHARACTER }
            3 -> list.filter { it.scope == DataBankScope.CHAT }
            else -> list
        }
    }

    Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                PrimaryCtaButton("导入文档", onClick = { importLauncher.launch(arrayOf(IMPORT_MIME_TYPES, "*/*")) })
                SecondaryOutlineButton("手动新建文本条目", onClick = { showCreateDialog = true })
            }
            SunkenSegmentedBar(
                items = listOf("全部", "全局", "角色", "单聊"),
                selectedIndex = scopeFilter,
                onSelect = { scopeFilter = it },
            )
            RecallConfigCompactSection(service, snapshot.config, onNotify)
            QueryTestSection(
                enabled = service != null,
                query = testQuery,
                onQueryChange = { testQuery = it },
                hits = testHits,
                injection = injectionPreview,
                onRun = {
                    if (service == null) { onNotify("资料库服务尚未就绪", true); return@QueryTestSection }
                    val hits = service.query(testQuery, activeCharacterId, activeChatId)
                    testHits = hits
                    injectionPreview = service.buildPromptInjection(testQuery, activeCharacterId, activeChatId)
                },
            )
        }

        if (service == null) {
            EmptyStateCard(title = "资料库尚未接入", subtitle = "等待应用容器完成资料库服务装配")
        } else if (docs.isEmpty()) {
            EmptyStateCard(title = "暂无资料文档", subtitle = "导入 txt / md / pdf / docx / epub，或手动新建文本条目")
        }

        docs.forEach { doc ->
            Column(Modifier.padding(horizontal = 20.dp)) {
                HairlineListRow(
                    title = doc.title,
                    subtitle = doc.scope.badge() + " · " + doc.chunkCount + " 块 · " + doc.charCount + " 字 · " + (if (doc.enabled) "参与召回" else "已停用"),
                    meta = doc.fileName,
                    onClick = { previewDoc = doc },
                ) {
                    Switch(
                        checked = doc.enabled,
                        onCheckedChange = { next ->
                            scope.launch {
                                when (val r = service!!.setDocumentEnabled(doc.id, next)) {
                                    is DomainResult.Ok -> onNotify((if (next) "已启用「" else "已停用「") + doc.title + "」", false)
                                    is DomainResult.Err -> onNotify(r.error.message, true)
                                }
                            }
                        },
                    )
                    IconButton(onClick = { deleteTarget = doc }, modifier = Modifier.size(32.dp)) {
                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    if (showCreateDialog) {
        var title by remember { mutableStateOf("") }
        var body by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("新建文本条目", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(title, { title = it }, label = "标题")
                    EditorialTextField(body, { body = it }, label = "正文内容", singleLine = false, minLines = 4, maxLines = 10)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (title.isBlank() || body.isBlank() || service == null) return@TextButton
                    val targetScope = when (scopeFilter) {
                        2 -> DataBankScope.CHARACTER
                        3 -> DataBankScope.CHAT
                        else -> DataBankScope.GLOBAL
                    }
                    val targetScopeId = when (targetScope) {
                        DataBankScope.CHARACTER -> activeCharacterId
                        DataBankScope.CHAT -> activeChatId
                        else -> null
                    }
                    showCreateDialog = false
                    scope.launch {
                        when (val r = service.addTextDocument(title.trim(), body, targetScope, targetScopeId)) {
                            is DomainResult.Ok -> onNotify("已创建「" + r.value.title + "」（" + r.value.chunkCount + " 块）", false)
                            is DomainResult.Err -> onNotify(r.error.message, true)
                        }
                    }
                }) { Text("创建", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { showCreateDialog = false }) { Text("取消", color = palette.secondary) } },
        )
    }

    previewDoc?.let { doc ->
        val chunks = snapshot.chunksByDocId[doc.id].orEmpty()
        AlertDialog(
            onDismissRequest = { previewDoc = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("预览 · " + doc.title, style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(doc.scope.badge() + " · " + doc.chunkCount + " 块 · " + doc.charCount + " 字", style = MaterialTheme.typography.labelMedium, color = palette.tertiary)
                    if (chunks.isEmpty()) {
                        Text("（无文本块）", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                    }
                    chunks.forEach { chunk ->
                        Column(
                            Modifier.fillMaxWidth().background(palette.surfaceSunk, StminiShapes.Medium).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("#" + chunk.chunkIndex + " · " + chunk.charCount + " 字", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            Text(chunk.text.take(400) + if (chunk.text.length > 400) "…" else "", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { previewDoc = null }) { Text("关闭", color = palette.secondary) } },
        )
    }

    deleteTarget?.let { doc ->
        ConfirmDeleteDialog(
            title = "删除资料文档「" + doc.title + "」？",
            message = "文档的全部文本块与向量都会一并删除，无法恢复。",
            onConfirm = {
                deleteTarget = null
                scope.launch {
                    when (val r = service!!.deleteDocument(doc.id)) {
                        is DomainResult.Ok -> onNotify("已删除「" + doc.title + "」", false)
                        is DomainResult.Err -> onNotify(r.error.message, true)
                    }
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

@Composable
private fun RecallConfigCompactSection(
    service: DataBankService?,
    config: DataBankRecallConfig,
    onNotify: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    var topKText by remember(config.topK) { mutableStateOf(config.topK.toString()) }
    var minScoreText by remember(config.minScore) { mutableStateOf(config.minScore.toString()) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        EditorialSwitchRow(
            title = "启用资料库召回",
            subtitle = "命中块将按模板注入提示词",
            checked = config.enabled,
            enabled = service != null,
            onCheckedChange = { next ->
                if (service == null) return@EditorialSwitchRow
                scope.launch {
                    when (val r = service.updateConfig(config.copy(enabled = next))) {
                        is DomainResult.Ok -> Unit
                        is DomainResult.Err -> onNotify(r.error.message, true)
                    }
                }
            },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Top-K", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            Box(Modifier.width(64.dp)) { EditorialTextField(topKText, { topKText = it }, singleLine = true) }
            Text("相似度阈值", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            Box(Modifier.width(72.dp)) { EditorialTextField(minScoreText, { minScoreText = it }, singleLine = true) }
            TextButton(
                enabled = service != null,
                onClick = {
                    if (service == null) return@TextButton
                    val topK = topKText.toIntOrNull()
                    val minScore = minScoreText.toDoubleOrNull()
                    if (topK == null || minScore == null) { onNotify("Top-K / 阈值格式不正确", true); return@TextButton }
                    scope.launch {
                        when (val r = service.updateConfig(config.copy(topK = topK, minScore = minScore))) {
                            is DomainResult.Ok -> onNotify("召回配置已更新", false)
                            is DomainResult.Err -> onNotify(r.error.message, true)
                        }
                    }
                },
            ) { Text("保存", color = palette.secondary) }
        }
    }
}

@Composable
private fun QueryTestSection(
    enabled: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    hits: List<DataBankHit>,
    injection: String?,
    onRun: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        EditorialTextField(query, onQueryChange, label = "检索测试", placeholder = "输入查询文本，验证资料库召回效果", singleLine = true, enabled = enabled)
        SecondaryOutlineButton("检索", onClick = onRun, enabled = enabled && query.isNotBlank())
        if (hits.isNotEmpty()) {
            Text("命中 " + hits.size + " 块", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            hits.forEach { hit ->
                Column(Modifier.fillMaxWidth().background(palette.surfaceSunk, StminiShapes.Medium).padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        hit.documentTitle + " · #" + hit.chunkIndex + " · 分数 " + String.format(java.util.Locale.ROOT, "%.3f", hit.score) + (if (hit.usedVector) " · 向量融合" else " · 词法"),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.tertiary,
                    )
                    Text(hit.text.take(160) + if (hit.text.length > 160) "…" else "", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                }
            }
            injection?.let { preview ->
                Text("提示词注入预览（" + preview.length + " 字）", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Text(
                    preview.take(400) + if (preview.length > 400) "…" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.tertiary,
                    maxLines = 6,
                )
            }
        } else if (query.isNotBlank()) {
            Text("无命中", style = MaterialTheme.typography.labelMedium, color = palette.tertiary)
        }
    }
}

/** SAF 读取小工具：集中封装 contentResolver 调用便于错误兜底。 */
internal object StminiDataBankSafIo {
    fun readBytes(resolver: android.content.ContentResolver, uri: android.net.Uri): ByteArray? =
        runCatching { resolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()

    fun queryDisplayName(resolver: android.content.ContentResolver, uri: android.net.Uri): String? = runCatching {
        resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
}
