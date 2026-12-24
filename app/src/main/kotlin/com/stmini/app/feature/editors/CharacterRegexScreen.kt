package com.stmini.app.feature.editors

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.engine.regex.RegexEngine
import com.stmini.core.engine.regex.RegexPlacement
import com.stmini.core.engine.regex.RegexScript
import com.stmini.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal data class EditableRegexScript(
    val original: JsonObject,
    val scriptName: String,
    val findRegex: String,
    val replaceString: String,
    val trimStrings: String,
    val placement: Set<Int>,
    val substituteRegex: Int,
    val disabled: Boolean,
    val markdownOnly: Boolean,
    val promptOnly: Boolean,
    val runOnEdit: Boolean,
    val minDepth: String,
    val maxDepth: String,
) {
    fun toEngineScript(): RegexScript = RegexScript(
        scriptName = scriptName,
        findRegex = findRegex,
        replaceString = replaceString,
        trimStrings = trimStrings.lines().map(String::trim).filter(String::isNotEmpty),
        placement = placement,
        disabled = disabled,
        markdownOnly = markdownOnly,
        promptOnly = promptOnly,
        runOnEdit = runOnEdit,
        substituteRegex = substituteRegex,
        minDepth = minDepth.toIntOrNull(),
        maxDepth = maxDepth.toIntOrNull(),
    )

    fun toJsonObject(): JsonObject {
        val map = LinkedHashMap(original)
        map["scriptName"] = JsonPrimitive(scriptName)
        if (map.containsKey("name")) map["name"] = JsonPrimitive(scriptName)
        map["findRegex"] = JsonPrimitive(findRegex)
        map["replaceString"] = JsonPrimitive(replaceString)
        map["trimStrings"] = JsonArray(trimStrings.lines().map(String::trim).filter(String::isNotEmpty).map(::JsonPrimitive))
        map["placement"] = JsonArray(placement.sorted().map(::JsonPrimitive))
        map["substituteRegex"] = JsonPrimitive(substituteRegex)
        map["disabled"] = JsonPrimitive(disabled)
        map["markdownOnly"] = JsonPrimitive(markdownOnly)
        map["promptOnly"] = JsonPrimitive(promptOnly)
        map["runOnEdit"] = JsonPrimitive(runOnEdit)
        minDepth.toIntOrNull()?.let { map["minDepth"] = JsonPrimitive(it) } ?: map.remove("minDepth")
        maxDepth.toIntOrNull()?.let { map["maxDepth"] = JsonPrimitive(it) } ?: map.remove("maxDepth")
        return JsonObject(map)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject, fallbackName: String = ""): EditableRegexScript {
            val placements = when (val p = obj["placement"]) {
                is JsonArray -> p.mapNotNull { (it as? JsonPrimitive)?.intOrNull }.toSet()
                is JsonPrimitive -> p.intOrNull?.let(::setOf) ?: emptySet()
                else -> emptySet()
            }
            val trims = (obj["trimStrings"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            return EditableRegexScript(
                original = obj,
                scriptName = ((obj["scriptName"] ?: obj["name"]) as? JsonPrimitive)?.contentOrNull ?: fallbackName,
                findRegex = (obj["findRegex"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                replaceString = (obj["replaceString"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                trimStrings = trims.joinToString("\n"),
                placement = placements,
                substituteRegex = (obj["substituteRegex"] as? JsonPrimitive)?.intOrNull ?: 0,
                disabled = (obj["disabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
                markdownOnly = (obj["markdownOnly"] as? JsonPrimitive)?.booleanOrNull ?: false,
                promptOnly = (obj["promptOnly"] as? JsonPrimitive)?.booleanOrNull ?: false,
                runOnEdit = (obj["runOnEdit"] as? JsonPrimitive)?.booleanOrNull ?: false,
                minDepth = (obj["minDepth"] as? JsonPrimitive)?.intOrNull?.toString().orEmpty(),
                maxDepth = (obj["maxDepth"] as? JsonPrimitive)?.intOrNull?.toString().orEmpty(),
            )
        }
    }
}

internal fun parseRegexImportJson(raw: String): List<JsonObject> {
    val el = Json.parseToJsonElement(raw)
    return when (el) {
        is JsonArray -> el.mapNotNull { it as? JsonObject }
        is JsonObject -> when {
            el["regex_scripts"] is JsonArray -> (el["regex_scripts"] as JsonArray).mapNotNull { it as? JsonObject }
            el["regex"] is JsonArray -> (el["regex"] as JsonArray).mapNotNull { it as? JsonObject }
            else -> listOf(el)
        }
        else -> emptyList()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RegexScriptFormFields(
    value: EditableRegexScript,
    onChange: (EditableRegexScript) -> Unit,
    showQuickTest: Boolean = true,
) {
    val palette = StminiThemeTokens.palette
    var testInput by remember { mutableStateOf("") }
    var testOutput by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        EditorialTextField(value.scriptName, { onChange(value.copy(scriptName = it)) }, label = "规则名称")
        EditorialTextField(value.findRegex, { onChange(value.copy(findRegex = it)) }, label = "匹配规则", placeholder = "例如：/要匹配的文字/gi")
        EditorialTextField(value.replaceString, { onChange(value.copy(replaceString = it)) }, label = "替换文本", singleLine = false, minLines = 3, maxLines = 8)
        EditorialTextField(value.trimStrings, { onChange(value.copy(trimStrings = it)) }, label = "替换前剔除的词条（每行一条）", singleLine = false, minLines = 2, maxLines = 5)

        Text("作用位置", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
        val placementItems = listOf(
            RegexPlacement.USER_INPUT.value to "用户输入",
            RegexPlacement.AI_OUTPUT.value to "AI 回复",
            RegexPlacement.SLASH_COMMAND.value to "斜杠命令",
            RegexPlacement.WORLD_INFO.value to "世界书",
            RegexPlacement.REASONING.value to "思考过程",
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            placementItems.forEach { (code, label) ->
                val selected = code in value.placement
                SunkenChip(label, selected = selected, onClick = {
                    val next = if (selected) value.placement - code else value.placement + code
                    onChange(value.copy(placement = next))
                })
            }
        }

        Text("宏替换模式", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
        SunkenSegmentedBar(
            items = listOf("不替换", "原文替换", "正则转义"),
            selectedIndex = value.substituteRegex.coerceIn(0, 2),
            onSelect = { onChange(value.copy(substituteRegex = it)) },
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditorialTextField(value.minDepth, { onChange(value.copy(minDepth = it)) }, label = "最小深度", placeholder = "不限", modifier = Modifier.weight(1f))
            EditorialTextField(value.maxDepth, { onChange(value.copy(maxDepth = it)) }, label = "最大深度", placeholder = "不限", modifier = Modifier.weight(1f))
        }

        EditorialSwitchRow("禁用此规则", value.disabled, { onChange(value.copy(disabled = it)) })
        EditorialSwitchRow("仅显示渲染时生效", value.markdownOnly, { onChange(value.copy(markdownOnly = it)) })
        EditorialSwitchRow("仅发送提示词时生效", value.promptOnly, { onChange(value.copy(promptOnly = it)) })
        EditorialSwitchRow("编辑消息时同步运行", value.runOnEdit, { onChange(value.copy(runOnEdit = it)) })

        if (showQuickTest) {
            EditorialCard(contentPadding = PaddingValues(14.dp), backgroundColor = palette.surfaceSunk) {
                Text("单条正则替换试跑", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(6.dp))
                EditorialTextField(testInput, { testInput = it }, label = "测试输入", singleLine = false, minLines = 2, maxLines = 5)
                Spacer(Modifier.height(6.dp))
                SecondaryOutlineButton("试跑", onClick = {
                    testOutput = RegexEngine.run(value.toEngineScript().copy(disabled = false), testInput)
                })
                if (testOutput.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text("结果：$testOutput", style = MaterialTheme.typography.bodySmall, color = palette.ink)
                }
            }
        }
    }
}

@Composable
fun CharacterRegexScreen(
    container: StminiAppContainer,
    characterId: CharacterId,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    var detail by remember(characterId) { mutableStateOf<CharacterDetail?>(null) }
    var isV2V3 by remember { mutableStateOf(false) }
    val scripts = remember { mutableStateListOf<EditableRegexScript>() }
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var deleteIndex by remember { mutableStateOf<Int?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
            }
            if (raw.isNullOrBlank()) { statusText = "无法读取 JSON"; statusError = true; return@launch }
            val imported = runCatching { parseRegexImportJson(raw) }.getOrNull().orEmpty()
            if (imported.isEmpty()) { statusText = "未找到有效正则脚本"; statusError = true; return@launch }
            imported.forEach { scripts.add(EditableRegexScript.fromJsonObject(it)) }
            statusText = "已导入 ${imported.size} 条，记得点击「保存」"
            statusError = false
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            val json = JsonArray(scripts.map { it.toJsonObject() }).toString()
            val ok = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "w")?.use { it.write(json.toByteArray()) } }.isSuccess
            }
            statusText = if (ok) "已导出正则 JSON" else "导出失败"
            statusError = !ok
        }
    }

    LaunchedEffect(characterId) {
        when (val r = container.characterFacade.getCharacter(characterId)) {
            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            is DomainResult.Ok -> {
                detail = r.value
                val root = r.value.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val dataObj = root["data"] as? JsonObject
                isV2V3 = dataObj != null
                val ext = ((dataObj ?: root)["extensions"] as? JsonObject) ?: JsonObject(emptyMap())
                val arr = ext["regex_scripts"] as? JsonArray ?: JsonArray(emptyList())
                scripts.clear()
                arr.mapNotNull { it as? JsonObject }.forEach { scripts.add(EditableRegexScript.fromJsonObject(it)) }
            }
        }
    }

    fun saveAll() {
        val cur = detail ?: return
        scope.launch {
            val path = if (isV2V3) listOf("data", "extensions", "regex_scripts") else listOf("extensions", "regex_scripts")
            val array = JsonArray(scripts.map { it.toJsonObject() })
            val patch = JsonPatchHelper.buildPatch(cur.rawDocument, cur.summary.revision, listOf(path to array))
            if (patch == null) { statusText = "无改动"; statusError = false; return@launch }
            when (val r = container.characterFacade.patchCharacter(characterId, patch)) {
                is DomainResult.Ok -> { detail = r.value; statusText = "内置正则已保存"; statusError = false }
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
            title = "内置正则",
            kicker = "${detail?.summary?.name.orEmpty()} · 内置正则",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = { SecondaryOutlineButton("保存", onClick = ::saveAll) },
        )
        HairlineDivider()
        Column(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryCtaButton("新增", onClick = {
                    scripts.add(EditableRegexScript.fromJsonObject(JsonObject(emptyMap()), "新正则"))
                    editingIndex = scripts.lastIndex
                })
                SecondaryOutlineButton("导入 JSON", onClick = { importLauncher.launch(arrayOf("application/json", "*/*")) })
                SecondaryOutlineButton("导出 JSON", onClick = { exportLauncher.launch("${detail?.summary?.name ?: "card"}_regex.json") })
            }
        }
        HairlineDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp)) {
            if (scripts.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                        Text("该角色卡暂无内置正则脚本", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    }
                }
            }
            itemsIndexed(scripts) { idx, script ->
                HairlineListRow(
                    title = script.scriptName.ifBlank { "正则 #${idx + 1}" },
                    subtitle = script.findRegex.ifBlank { "未填写匹配表达式" },
                    meta = "placement=${script.placement.sorted().joinToString(",")}",
                    onClick = { editingIndex = idx },
                ) {
                    Switch(checked = !script.disabled, onCheckedChange = { scripts[idx] = script.copy(disabled = !it) })
                    IconButton(onClick = { deleteIndex = idx }, modifier = Modifier.size(32.dp)) {
                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }

    editingIndex?.let { idx ->
        val cur = scripts.getOrNull(idx)
        if (cur != null) {
            var draft by remember(idx, cur) { mutableStateOf(cur) }
            AlertDialog(
                onDismissRequest = { editingIndex = null },
                containerColor = palette.surface,
                shape = StminiShapes.Large,
                title = { Text("编辑内置正则", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
                text = {
                    Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
                        RegexScriptFormFields(draft, { draft = it })
                    }
                },
                confirmButton = {
                    TextButton(onClick = { scripts[idx] = draft; editingIndex = null }) {
                        Text("确定", color = palette.ink, fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { editingIndex = null }) { Text("取消", color = palette.secondary) }
                },
            )
        }
    }

    deleteIndex?.let { idx ->
        ConfirmDeleteDialog(
            title = "删除该条内置正则？",
            message = "删除后记得点击「保存」写回角色卡。",
            onConfirm = { scripts.removeAt(idx); deleteIndex = null },
            onDismiss = { deleteIndex = null },
        )
    }
}
