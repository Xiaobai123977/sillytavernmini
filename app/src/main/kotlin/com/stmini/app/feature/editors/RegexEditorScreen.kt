package com.stmini.app.feature.editors

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Composable
fun RegexEditorScreen(
    container: StminiAppContainer,
    regexId: RegexScriptId,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    var detail by remember(regexId) { mutableStateOf<RegexScriptDetail?>(null) }
    var isWrappedInArray by remember { mutableStateOf(false) }
    var arrayKey by remember { mutableStateOf("regex") }
    var draft by remember { mutableStateOf(EditableRegexScript.fromJsonObject(JsonObject(emptyMap()))) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    val toolbox = rememberEditorToolbox(container, EditorSnapshotScope.REGEX, regexId.value)
    var showSnapshotDialog by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            val raw = draft.toJsonObject().toString()
            val ok = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "w")?.use { it.write(raw.toByteArray()) } }.isSuccess
            }
            statusText = if (ok) "已导出正则 JSON" else "导出失败"
            statusError = !ok
        }
    }

    LaunchedEffect(regexId) {
        when (val r = container.resourceFacade.getGlobalRegex(regexId)) {
            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            is DomainResult.Ok -> {
                detail = r.value
                val root = r.value.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val key = listOf("regex", "regex_scripts").firstOrNull { root[it] is JsonArray }
                if (key != null) {
                    isWrappedInArray = true
                    arrayKey = key
                    val first = (root[key] as JsonArray).firstOrNull() as? JsonObject ?: JsonObject(emptyMap())
                    draft = EditableRegexScript.fromJsonObject(first, r.value.summary.name)
                } else {
                    isWrappedInArray = false
                    draft = EditableRegexScript.fromJsonObject(root, r.value.summary.name)
                }
            }
        }
    }

    fun save() {
        val cur = detail ?: return
        scope.launch {
            val updates = if (isWrappedInArray) {
                val curRoot = cur.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val oldArr = (curRoot[arrayKey] as? JsonArray).orEmpty().toMutableList()
                val updatedObj = draft.toJsonObject()
                if (oldArr.isEmpty()) oldArr += updatedObj else oldArr[0] = updatedObj
                listOf(
                    listOf("name") to JsonPrimitive(draft.scriptName.trim().ifBlank { cur.summary.name }),
                    listOf("disabled") to JsonPrimitive(draft.disabled),
                    listOf(arrayKey) to JsonArray(oldArr),
                )
            } else {
                // Keep both flat fields (for summary/export) and regex:[obj] (so RegexScriptParser.parseGlobal always reads it)
                val obj = draft.toJsonObject()
                obj.entries.map { (k, v) -> listOf(k) to v } + listOf(
                    listOf("name") to JsonPrimitive(draft.scriptName.trim().ifBlank { cur.summary.name }),
                    listOf("regex") to JsonArray(listOf(obj)),
                )
            }
            val patch = JsonPatchHelper.buildPatch(cur.rawDocument, cur.summary.revision, updates.distinctBy { it.first })
            if (patch == null) { statusText = "无改动"; statusError = false; return@launch }
            when (val r = container.resourceFacade.patchGlobalRegex(regexId, patch)) {
                is DomainResult.Ok -> { detail = r.value; statusText = "全局正则已保存"; statusError = false }
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
    ) {
        EditorialHeader(
            title = draft.scriptName.ifBlank { "编辑正则" },
            kicker = "全局正则脚本",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = { SecondaryOutlineButton("导出 JSON", onClick = { exportLauncher.launch("${draft.scriptName.ifBlank { "regex" }}.json") }) },
        )
        HairlineDivider()
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SunkenChip("作用域：全局 GLOBAL", selected = true, onClick = {})
                SunkenChip("Global → Preset → Character", selected = false, onClick = {})
            }
            Text(
                "全局正则对所有会话生效，执行顺序早于预设内嵌正则（在预设编辑页管理）与角色内嵌正则。",
                style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                color = palette.tertiary,
            )
            RegexScriptFormFields(draft, { draft = it })
            PrimaryCtaButton("保存正则", onClick = ::save, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showSnapshotDialog) {
        EditorSnapshotDialog(
            controller = toolbox,
            currentPayloadJson = draft.toJsonObject().toString(),
            currentItemCount = 1,
            onRollback = { payloadJson ->
                runCatching {
                    draft = EditableRegexScript.fromJsonObject(
                        kotlinx.serialization.json.Json.parseToJsonElement(payloadJson).jsonObject,
                        draft.scriptName,
                    )
                    statusText = "已回滚到快照（回滚前已自动备份），点击保存生效"
                    statusError = false
                }.onFailure {
                    statusText = "回滚失败：" + (it.message ?: "快照载荷无法解析")
                    statusError = true
                }
            },
            onDismiss = { showSnapshotDialog = false },
        )
    }
}
