package com.stmini.app.feature.editors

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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private data class EditableQrButton(
    val original: JsonObject,
    val label: String,
    val message: String,
    val title: String,
    val isHidden: Boolean,
    val showLabel: Boolean,
    val disableSend: Boolean,
    val injectInput: Boolean,
    val placeBeforeInput: Boolean,
) {
    fun toJson(): JsonObject {
        val map = LinkedHashMap(original)
        map["label"] = JsonPrimitive(label)
        map["message"] = JsonPrimitive(message)
        map["title"] = JsonPrimitive(title)
        map["isHidden"] = JsonPrimitive(isHidden)
        map["showLabel"] = JsonPrimitive(showLabel)
        map["disableSend"] = JsonPrimitive(disableSend)
        map["injectInput"] = JsonPrimitive(injectInput)
        map["placeBeforeInput"] = JsonPrimitive(placeBeforeInput)
        return JsonObject(map)
    }

    companion object {
        fun fromJson(obj: JsonObject) = EditableQrButton(
            original = obj,
            label = (obj["label"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            message = (obj["message"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            title = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            isHidden = (obj["isHidden"] as? JsonPrimitive)?.booleanOrNull ?: false,
            showLabel = (obj["showLabel"] as? JsonPrimitive)?.booleanOrNull ?: true,
            disableSend = (obj["disableSend"] as? JsonPrimitive)?.booleanOrNull ?: false,
            injectInput = (obj["injectInput"] as? JsonPrimitive)?.booleanOrNull ?: false,
            placeBeforeInput = (obj["placeBeforeInput"] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }
}

@Composable
fun QuickReplyEditorScreen(
    container: StminiAppContainer,
    quickReplyId: QuickReplySetId,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    var detail by remember(quickReplyId) { mutableStateOf<QuickReplySetDetail?>(null) }
    var name by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf(true) }
    val items = remember { mutableStateListOf<EditableQrButton>() }
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var deleteIndex by remember { mutableStateOf<Int?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    LaunchedEffect(quickReplyId) {
        when (val r = container.resourceFacade.getQuickReplySet(quickReplyId)) {
            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            is DomainResult.Ok -> {
                detail = r.value
                val root = r.value.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                name = (root["name"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { r.value.summary.name }
                enabled = (root["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true
                items.clear()
                (root["qrList"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.forEach {
                    items.add(EditableQrButton.fromJson(it))
                }
            }
        }
    }

    fun save() {
        val cur = detail ?: return
        scope.launch {
            val patch = JsonPatchHelper.buildPatch(
                cur.rawDocument,
                cur.summary.revision,
                listOf(
                    listOf("name") to JsonPrimitive(name.trim().ifBlank { cur.summary.name }),
                    listOf("enabled") to JsonPrimitive(enabled),
                    listOf("qrList") to JsonArray(items.map { it.toJson() }),
                ),
            )
            if (patch == null) { statusText = "无改动"; statusError = false; return@launch }
            when (val r = container.resourceFacade.patchQuickReplySet(quickReplyId, patch)) {
                is DomainResult.Ok -> { detail = r.value; statusText = "快捷回复集已保存"; statusError = false }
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
            title = name.ifBlank { "编辑快捷回复" },
            kicker = "快捷回复 · ${items.size} 个按钮",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = { SecondaryOutlineButton("保存", onClick = ::save) },
        )
        HairlineDivider()
        Column(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            EditorialTextField(name, { name = it }, label = "集合名称")
            EditorialSwitchRow("在聊天栏显示本集合", enabled, { enabled = it })
            PrimaryCtaButton("新增按钮", onClick = {
                items.add(EditableQrButton.fromJson(JsonObject(mapOf("label" to JsonPrimitive("新按钮")))))
                editingIndex = items.lastIndex
            })
        }
        HairlineDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp)) {
            if (items.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                        Text("暂无快捷回复按钮", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    }
                }
            }
            itemsIndexed(items) { idx, btn ->
                HairlineListRow(
                    title = btn.label.ifBlank { "按钮 #${idx + 1}" },
                    subtitle = btn.message.ifBlank { "（空内容）" },
                    meta = buildList {
                        if (btn.isHidden) add("隐藏")
                        if (btn.disableSend) add("不自动发送")
                        if (btn.injectInput) add(if (btn.placeBeforeInput) "插到前面" else "插入输入框")
                    }.joinToString(" · ").ifBlank { "点击直接发送" },
                    onClick = { editingIndex = idx },
                ) {
                    if (idx > 0) Text("↑", modifier = Modifier.clickable { val t = items[idx - 1]; items[idx - 1] = items[idx]; items[idx] = t }.padding(6.dp), color = palette.ink)
                    if (idx < items.lastIndex) Text("↓", modifier = Modifier.clickable { val t = items[idx + 1]; items[idx + 1] = items[idx]; items[idx] = t }.padding(6.dp), color = palette.ink)
                    IconButton(onClick = { deleteIndex = idx }, modifier = Modifier.size(32.dp)) {
                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }

    editingIndex?.let { idx ->
        val cur = items.getOrNull(idx)
        if (cur != null) {
            var draft by remember(idx, cur) { mutableStateOf(cur) }
            AlertDialog(
                onDismissRequest = { editingIndex = null },
                containerColor = palette.surface,
                shape = StminiShapes.Large,
                title = { Text("编辑快捷按钮", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
                text = {
                    Column(
                        Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EditorialTextField(draft.label, { draft = draft.copy(label = it) }, label = "按钮标签")
                        EditorialTextField(draft.message, { draft = draft.copy(message = it) }, label = "执行内容（文本或斜杠命令）", singleLine = false, minLines = 3, maxLines = 8)
                        EditorialTextField(draft.title, { draft = draft.copy(title = it) }, label = "按钮说明")
                        EditorialSwitchRow("隐藏按钮", draft.isHidden, { draft = draft.copy(isHidden = it) })
                        EditorialSwitchRow("显示标签", draft.showLabel, { draft = draft.copy(showLabel = it) })
                        EditorialSwitchRow("不自动发送", draft.disableSend, { draft = draft.copy(disableSend = it) })
                        EditorialSwitchRow("插入输入框", draft.injectInput, { draft = draft.copy(injectInput = it) })
                        EditorialSwitchRow("插到输入框前", draft.placeBeforeInput, { draft = draft.copy(placeBeforeInput = it) })
                    }
                },
                confirmButton = {
                    TextButton(onClick = { items[idx] = draft; editingIndex = null }) {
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
            title = "删除该按钮？",
            message = "删除后点击「保存」生效。",
            onConfirm = { items.removeAt(idx); deleteIndex = null },
            onDismiss = { deleteIndex = null },
        )
    }
}
