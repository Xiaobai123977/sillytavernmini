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
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private enum class WbEntriesFormat { OBJECT, ARRAY }

private data class WbEditableEntry(
    val storageKey: String,
    val original: JsonObject,
    val comment: String,
    val key: String,
    val secondaryKeys: String,
    val selectiveLogic: Int,
    val content: String,
    val constant: Boolean,
    val selective: Boolean,
    val disabled: Boolean,
    val position: Int,
    val depth: Int,
    val role: String,
    val order: Int,
    val probability: Double,
    val sticky: String,
    val cooldown: String,
    val delay: String,
    val ignoreBudget: Boolean,
    val excludeRecursion: Boolean,
    val preventRecursion: Boolean,
    val outletName: String,
    val useProbability: Boolean,
    val scanDepth: String,
    val caseSensitive: String, // "", "true", "false"
    val matchWholeWords: String, // "", "true", "false"
    val group: String,
    val groupWeight: Double,
    val groupOverride: Boolean,
    val delayUntilRecursion: Int,
)

private fun parseEditableEntry(storageKey: String, obj: JsonObject): WbEditableEntry {
    val ext = obj["extensions"] as? JsonObject
    fun pick(vararg names: String): JsonElement? = names.firstNotNullOfOrNull { n -> ext?.get(n) ?: obj[n] }
    fun str(vararg names: String, default: String = "") = (pick(*names) as? JsonPrimitive)?.contentOrNull ?: default
    fun bool(vararg names: String, default: Boolean = false) = (pick(*names) as? JsonPrimitive)?.let {
        it.booleanOrNull ?: it.content.toBooleanStrictOrNull()
    } ?: default
    fun int(vararg names: String, default: Int = 0) = (pick(*names) as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt() ?: default
    fun num(vararg names: String, default: Double = 0.0) = (pick(*names) as? JsonPrimitive)?.content?.toDoubleOrNull() ?: default
    fun optInt(vararg names: String) = (pick(*names) as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()?.toString().orEmpty()
    fun optBool(vararg names: String) = (pick(*names) as? JsonPrimitive)?.booleanOrNull?.toString().orEmpty()
    fun listStr(vararg names: String): String {
        val el = pick(*names) ?: return ""
        return when (el) {
            is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(", ")
            is JsonPrimitive -> el.content
            else -> ""
        }
    }
    val roleRaw = str("role", default = "system")
    val role = when (roleRaw) { "0" -> "system"; "1" -> "user"; "2" -> "assistant"; else -> roleRaw }
    val enabled = (pick("enabled") as? JsonPrimitive)?.booleanOrNull
    val disabled = (pick("disable") as? JsonPrimitive)?.booleanOrNull ?: enabled?.not() ?: false
    val delayRecEl = pick("delayUntilRecursion", "delay_until_recursion") as? JsonPrimitive
    val delayRec = when {
        delayRecEl == null -> 0
        delayRecEl.booleanOrNull == true -> 1
        else -> delayRecEl.content.toDoubleOrNull()?.toInt() ?: 0
    }
    return WbEditableEntry(
        storageKey = storageKey,
        original = obj,
        comment = str("comment", "name"),
        key = listStr("key", "keys"),
        secondaryKeys = listStr("keysecondary", "secondary_keys"),
        selectiveLogic = int("selectiveLogic", "selective_logic", default = 0),
        content = str("content", "entry"),
        constant = bool("constant"),
        selective = bool("selective"),
        disabled = disabled,
        position = int("position", default = 0).coerceIn(0, 7),
        depth = int("depth", default = 4),
        role = role,
        order = int("order", "insertion_order", default = 100),
        probability = num("probability", default = 100.0),
        sticky = optInt("sticky"),
        cooldown = optInt("cooldown"),
        delay = optInt("delay"),
        ignoreBudget = bool("ignoreBudget", "ignore_budget"),
        excludeRecursion = bool("excludeRecursion", "exclude_recursion"),
        preventRecursion = bool("preventRecursion", "prevent_recursion"),
        outletName = str("outletName", "outlet_name"),
        useProbability = bool("useProbability", "use_probability", default = true),
        scanDepth = optInt("scanDepth", "scan_depth"),
        caseSensitive = optBool("caseSensitive", "case_sensitive"),
        matchWholeWords = optBool("matchWholeWords", "match_whole_words"),
        group = str("group"),
        groupWeight = num("groupWeight", "group_weight", default = 100.0),
        groupOverride = bool("groupOverride", "group_override"),
        delayUntilRecursion = delayRec,
    )
}

/**
 * Lossless write-back: preserves every unknown field, writes back to extensions if originally stored there,
 * keeps original keys/secondary_keys/insertion_order naming style, and mirrors enabled = !disabled if present.
 */
private fun writeBackEntry(e: WbEditableEntry): JsonObject {
    val rootMap = LinkedHashMap(e.original)
    val origExt = e.original["extensions"] as? JsonObject
    val extMap = origExt?.let { LinkedHashMap(it) }

    fun putRespectingLocation(primary: String, aliases: List<String>, value: JsonElement?) {
        val extKey = (listOf(primary) + aliases).firstOrNull { extMap?.containsKey(it) == true }
        val rootKey = (listOf(primary) + aliases).firstOrNull { rootMap.containsKey(it) }
        when {
            extKey != null && extMap != null -> if (value == null) extMap.remove(extKey) else extMap[extKey] = value
            rootKey != null -> if (value == null) rootMap.remove(rootKey) else rootMap[rootKey] = value
            else -> if (value != null) rootMap[primary] = value
        }
    }

    val keysArray = JsonArray(e.key.split(',', '\n').map(String::trim).filter(String::isNotEmpty).map(::JsonPrimitive))
    val secArray = JsonArray(e.secondaryKeys.split(',', '\n').map(String::trim).filter(String::isNotEmpty).map(::JsonPrimitive))

    putRespectingLocation("comment", listOf("name"), JsonPrimitive(e.comment))
    putRespectingLocation("key", listOf("keys"), keysArray)
    putRespectingLocation("keysecondary", listOf("secondary_keys"), secArray)
    putRespectingLocation("selectiveLogic", listOf("selective_logic"), JsonPrimitive(e.selectiveLogic))
    putRespectingLocation("content", listOf("entry"), JsonPrimitive(e.content))
    putRespectingLocation("constant", emptyList(), JsonPrimitive(e.constant))
    putRespectingLocation("selective", emptyList(), JsonPrimitive(e.selective))
    putRespectingLocation("disable", emptyList(), JsonPrimitive(e.disabled))
    if (rootMap.containsKey("enabled") || extMap?.containsKey("enabled") == true) {
        putRespectingLocation("enabled", emptyList(), JsonPrimitive(!e.disabled))
    }
    putRespectingLocation("position", emptyList(), JsonPrimitive(e.position))
    putRespectingLocation("depth", emptyList(), JsonPrimitive(e.depth))
    val roleNumeric = when (e.role) { "system" -> 0; "user" -> 1; "assistant" -> 2; else -> null }
    val existingRole = (extMap?.get("role") ?: rootMap["role"]) as? JsonPrimitive
    val roleValue = if (existingRole != null && !existingRole.isString && roleNumeric != null) {
        JsonPrimitive(roleNumeric)
    } else JsonPrimitive(e.role)
    putRespectingLocation("role", emptyList(), roleValue)
    putRespectingLocation("order", listOf("insertion_order"), JsonPrimitive(e.order))
    putRespectingLocation("probability", emptyList(), JsonPrimitive(e.probability))
    putRespectingLocation("useProbability", listOf("use_probability"), JsonPrimitive(e.useProbability))
    putRespectingLocation("sticky", emptyList(), e.sticky.toIntOrNull()?.let(::JsonPrimitive))
    putRespectingLocation("cooldown", emptyList(), e.cooldown.toIntOrNull()?.let(::JsonPrimitive))
    putRespectingLocation("delay", emptyList(), e.delay.toIntOrNull()?.let(::JsonPrimitive))
    putRespectingLocation("ignoreBudget", listOf("ignore_budget"), JsonPrimitive(e.ignoreBudget))
    putRespectingLocation("excludeRecursion", listOf("exclude_recursion"), JsonPrimitive(e.excludeRecursion))
    putRespectingLocation("preventRecursion", listOf("prevent_recursion"), JsonPrimitive(e.preventRecursion))
    putRespectingLocation("outletName", listOf("outlet_name"), JsonPrimitive(e.outletName))
    putRespectingLocation("scanDepth", listOf("scan_depth"), e.scanDepth.toIntOrNull()?.let(::JsonPrimitive))
    putRespectingLocation("caseSensitive", listOf("case_sensitive"), e.caseSensitive.toBooleanStrictOrNull()?.let(::JsonPrimitive))
    putRespectingLocation("matchWholeWords", listOf("match_whole_words"), e.matchWholeWords.toBooleanStrictOrNull()?.let(::JsonPrimitive))
    putRespectingLocation("group", emptyList(), JsonPrimitive(e.group))
    putRespectingLocation("groupWeight", listOf("group_weight"), JsonPrimitive(e.groupWeight))
    putRespectingLocation("groupOverride", listOf("group_override"), JsonPrimitive(e.groupOverride))
    putRespectingLocation("delayUntilRecursion", listOf("delay_until_recursion"), JsonPrimitive(e.delayUntilRecursion))

    if (extMap != null) rootMap["extensions"] = JsonObject(extMap)
    return JsonObject(rootMap)
}

@Composable
fun WorldbookEditorScreen(
    container: StminiAppContainer,
    worldbookId: WorldbookId? = null,
    characterId: CharacterId? = null,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val isEmbedded = characterId != null

    var loadedWb by remember { mutableStateOf<WorldbookDetail?>(null) }
    var loadedChar by remember { mutableStateOf<CharacterDetail?>(null) }
    var isV2V3 by remember { mutableStateOf(false) }
    var bookOriginal by remember { mutableStateOf(JsonObject(emptyMap())) }
    var entriesFormat by remember { mutableStateOf(WbEntriesFormat.OBJECT) }
    var name by remember { mutableStateOf("") }
    var scanDepth by remember { mutableStateOf("2") }
    var tokenBudget by remember { mutableStateOf("") }
    var recursiveScanning by remember { mutableStateOf(false) }
    var caseSensitive by remember { mutableStateOf(false) }
    var matchWholeWords by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val entries = remember { mutableStateListOf<WbEditableEntry>() }
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var deleteIndex by remember { mutableStateOf<Int?>(null) }
    var showScanParams by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    fun hydrateBook(bookObj: JsonObject, fallbackName: String) {
        bookOriginal = bookObj
        name = (bookObj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { fallbackName }
        scanDepth = ((bookObj["scan_depth"] ?: bookObj["scanDepth"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
        tokenBudget = ((bookObj["token_budget"] ?: bookObj["tokenBudget"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
        recursiveScanning = ((bookObj["recursive_scanning"] ?: bookObj["recursiveScanning"]) as? JsonPrimitive)?.booleanOrNull ?: false
        caseSensitive = ((bookObj["case_sensitive"] ?: bookObj["caseSensitive"]) as? JsonPrimitive)?.booleanOrNull ?: false
        matchWholeWords = ((bookObj["match_whole_words"] ?: bookObj["matchWholeWords"]) as? JsonPrimitive)?.booleanOrNull ?: false
        entries.clear()
        val rawEntries = bookObj["entries"]
        when (rawEntries) {
            is JsonArray -> {
                entriesFormat = WbEntriesFormat.ARRAY
                rawEntries.forEachIndexed { idx, el ->
                    val obj = el as? JsonObject ?: return@forEachIndexed
                    entries.add(parseEditableEntry(idx.toString(), obj))
                }
            }
            is JsonObject -> {
                entriesFormat = WbEntriesFormat.OBJECT
                rawEntries.entries.forEach { (k, el) ->
                    val obj = el as? JsonObject ?: return@forEach
                    entries.add(parseEditableEntry(k, obj))
                }
            }
            else -> entriesFormat = if (isEmbedded) WbEntriesFormat.ARRAY else WbEntriesFormat.OBJECT
        }
    }

    LaunchedEffect(worldbookId, characterId) {
        if (characterId != null) {
            when (val r = container.characterFacade.getCharacter(characterId)) {
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                is DomainResult.Ok -> {
                    loadedChar = r.value
                    val root = r.value.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                    val dataObj = root["data"] as? JsonObject
                    isV2V3 = dataObj != null
                    val target = dataObj ?: root
                    val book = (target["character_book"] as? JsonObject) ?: JsonObject(mapOf("name" to JsonPrimitive("${r.value.summary.name} Worldbook"), "entries" to JsonArray(emptyList())))
                    hydrateBook(book, "${r.value.summary.name} 内置世界书")
                }
            }
        } else if (worldbookId != null) {
            when (val r = container.resourceFacade.getWorldbook(worldbookId)) {
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                is DomainResult.Ok -> {
                    loadedWb = r.value
                    val root = r.value.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                    hydrateBook(root, r.value.summary.name)
                }
            }
        }
    }

    fun buildUpdatedBookObject(): JsonObject {
        val out = LinkedHashMap(bookOriginal)
        out["name"] = JsonPrimitive(name.trim().ifBlank { "Worldbook" })
        scanDepth.toIntOrNull()?.let { out["scan_depth"] = JsonPrimitive(it) } ?: out.remove("scan_depth")
        tokenBudget.toIntOrNull()?.let { out["token_budget"] = JsonPrimitive(it) } ?: out.remove("token_budget")
        out["recursive_scanning"] = JsonPrimitive(recursiveScanning)
        out["case_sensitive"] = JsonPrimitive(caseSensitive)
        out["match_whole_words"] = JsonPrimitive(matchWholeWords)
        out["entries"] = when (entriesFormat) {
            WbEntriesFormat.ARRAY -> JsonArray(entries.map(::writeBackEntry))
            WbEntriesFormat.OBJECT -> {
                val map = LinkedHashMap<String, JsonElement>()
                entries.forEach { entry -> map[entry.storageKey] = writeBackEntry(entry) }
                JsonObject(map)
            }
        }
        return JsonObject(out)
    }

    fun saveBook() {
        scope.launch {
            val nextBook = buildUpdatedBookObject()
            if (characterId != null) {
                val cur = loadedChar ?: return@launch
                val path = if (isV2V3) listOf("data", "character_book") else listOf("character_book")
                val patch = JsonPatchHelper.buildPatch(cur.rawDocument, cur.summary.revision, listOf(path to nextBook))
                if (patch == null) { statusText = "无改动"; statusError = false; return@launch }
                when (val r = container.characterFacade.patchCharacter(characterId, patch)) {
                    is DomainResult.Ok -> {
                        loadedChar = r.value
                        hydrateBook(nextBook, name)
                        statusText = "内置世界书已保存"
                        statusError = false
                    }
                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                }
            } else if (worldbookId != null) {
                val cur = loadedWb ?: return@launch
                val updates = nextBook.entries.map { (k, v) -> listOf(k) to v }
                val patch = JsonPatchHelper.buildPatch(cur.rawDocument, cur.summary.revision, updates)
                if (patch == null) { statusText = "无改动"; statusError = false; return@launch }
                when (val r = container.resourceFacade.patchWorldbook(worldbookId, patch)) {
                    is DomainResult.Ok -> {
                        loadedWb = r.value
                        hydrateBook(r.value.rawDocument.root as? JsonObject ?: nextBook, name)
                        statusText = "世界书已保存"
                        statusError = false
                    }
                    is DomainResult.Err -> { statusText = r.error.message; statusError = true }
                }
            }
        }
    }

    fun addEntry() {
        val nextKey = when (entriesFormat) {
            WbEntriesFormat.ARRAY -> entries.size.toString()
            WbEntriesFormat.OBJECT -> {
                val maxNum = entries.mapNotNull { it.storageKey.toIntOrNull() }.maxOrNull() ?: -1
                (maxNum + 1).toString()
            }
        }
        val baseObj = buildJsonObject {
            put("uid", JsonPrimitive(nextKey.toIntOrNull() ?: entries.size))
            put("key", JsonArray(emptyList()))
            put("comment", JsonPrimitive("新条目"))
            put("content", JsonPrimitive(""))
            put("constant", JsonPrimitive(false))
            put("disable", JsonPrimitive(false))
            put("order", JsonPrimitive(100))
            put("position", JsonPrimitive(0))
            put("depth", JsonPrimitive(4))
            put("probability", JsonPrimitive(100))
        }
        entries.add(parseEditableEntry(nextKey, baseObj))
        editingIndex = entries.lastIndex
    }

    val filtered = entries.withIndex().filter { (_, e) ->
        val q = search.trim().lowercase()
        q.isEmpty() || e.comment.lowercase().contains(q) || e.key.lowercase().contains(q) || e.content.lowercase().contains(q)
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
    ) {
        EditorialHeader(
            title = name.ifBlank { if (isEmbedded) "内置世界书" else "世界书" },
            kicker = if (isEmbedded) "character_book · 无损编辑" else "世界书 · ${entries.size} 条目",
            onBack = onBack,
            useDisplayStyle = false,
            trailing = { SecondaryOutlineButton("保存", onClick = ::saveBook) },
        )
        HairlineDivider()

        Column(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            EditorialTextField(name, { name = it }, label = "世界书名称")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                EditorialTextField(search, { search = it }, placeholder = "搜索条目标题/关键词/正文…", modifier = Modifier.weight(1f))
                SecondaryOutlineButton(if (showScanParams) "收起参数" else "扫描参数", onClick = { showScanParams = !showScanParams })
            }
            if (showScanParams) {
                EditorialCard(contentPadding = PaddingValues(14.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(scanDepth, { scanDepth = it }, label = "扫描深度", placeholder = "2", modifier = Modifier.weight(1f))
                        EditorialTextField(tokenBudget, { tokenBudget = it }, label = "词元预算", placeholder = "不限", modifier = Modifier.weight(1f))
                    }
                    EditorialSwitchRow("递归扫描 (recursive_scanning)", recursiveScanning, { recursiveScanning = it })
                    EditorialSwitchRow("区分大小写 (case_sensitive)", caseSensitive, { caseSensitive = it })
                    EditorialSwitchRow("全词匹配 (match_whole_words)", matchWholeWords, { matchWholeWords = it })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryCtaButton("新增条目", onClick = ::addEntry)
                SecondaryOutlineButton("保存全部", onClick = ::saveBook)
            }
        }
        HairlineDivider()

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp),
        ) {
            if (filtered.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                        Text("暂无匹配条目", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    }
                }
            }
            itemsIndexed(filtered, key = { _, iv -> "${iv.index}_${iv.value.storageKey}" }) { _, iv ->
                val idx = iv.index
                val item = iv.value
                HairlineListRow(
                    title = item.comment.ifBlank { "条目 #${item.storageKey}" },
                    subtitle = item.key.ifBlank { if (item.constant) "常驻 (constant)" else "无触发关键词" },
                    meta = "pos=${item.position} · order=${item.order} · ${if (item.disabled) "已禁用" else "启用"}",
                    onClick = { editingIndex = idx },
                ) {
                    Switch(
                        checked = !item.disabled,
                        onCheckedChange = { enabled -> entries[idx] = item.copy(disabled = !enabled) },
                    )
                    IconButton(onClick = { deleteIndex = idx }, modifier = Modifier.size(32.dp)) {
                        Icon(StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }

    editingIndex?.let { idx ->
        val current = entries.getOrNull(idx)
        if (current != null) {
            WorldbookEntryDialog(
                entry = current,
                onSave = { updated -> entries[idx] = updated; editingIndex = null },
                onDismiss = { editingIndex = null },
            )
        }
    }

    deleteIndex?.let { idx ->
        val target = entries.getOrNull(idx)
        if (target != null) {
            ConfirmDeleteDialog(
                title = "删除条目「${target.comment.ifBlank { target.storageKey }}」？",
                message = "删除后点击「保存」才会写入存储。",
                onConfirm = { entries.removeAt(idx); deleteIndex = null },
                onDismiss = { deleteIndex = null },
            )
        }
    }
}

@Composable
private fun WorldbookEntryDialog(
    entry: WbEditableEntry,
    onSave: (WbEditableEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var draft by remember(entry) { mutableStateOf(entry) }
    var showAdvanced by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = RoundedCornerShape(20.dp),
        title = { Text("编辑条目 · #${entry.storageKey}", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EditorialTextField(draft.comment, { draft = draft.copy(comment = it) }, label = "标题/备注")
                EditorialTextField(draft.key, { draft = draft.copy(key = it) }, label = "主关键词（逗号分隔）")
                EditorialTextField(draft.secondaryKeys, { draft = draft.copy(secondaryKeys = it) }, label = "次关键词（逗号分隔）")
                EditorialTextField(draft.content, { draft = draft.copy(content = it) }, label = "条目正文", singleLine = false, minLines = 4, maxLines = 10)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(draft.position.toString(), { v -> v.toIntOrNull()?.let { draft = draft.copy(position = it.coerceIn(0, 7)) } }, label = "插入位置（0–7）", modifier = Modifier.weight(1f))
                    EditorialTextField(draft.depth.toString(), { v -> v.toIntOrNull()?.let { draft = draft.copy(depth = it) } }, label = "深度", modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(draft.order.toString(), { v -> v.toIntOrNull()?.let { draft = draft.copy(order = it) } }, label = "优先级", modifier = Modifier.weight(1f))
                    EditorialTextField(draft.probability.toString(), { v -> v.toDoubleOrNull()?.let { draft = draft.copy(probability = it) } }, label = "触发概率", modifier = Modifier.weight(1f))
                }
                SunkenSegmentedBar(
                    items = listOf("system", "user", "assistant"),
                    selectedIndex = listOf("system", "user", "assistant").indexOf(draft.role).coerceAtLeast(0),
                    onSelect = { draft = draft.copy(role = listOf("system", "user", "assistant")[it]) },
                )
                EditorialSwitchRow("常驻 (constant)", draft.constant, { draft = draft.copy(constant = it) })
                EditorialSwitchRow("选择性 (selective)", draft.selective, { draft = draft.copy(selective = it) })
                EditorialSwitchRow("禁用 (disabled)", draft.disabled, { draft = draft.copy(disabled = it) })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(draft.sticky, { draft = draft.copy(sticky = it) }, label = "粘滞轮数", modifier = Modifier.weight(1f))
                    EditorialTextField(draft.cooldown, { draft = draft.copy(cooldown = it) }, label = "冷却轮数", modifier = Modifier.weight(1f))
                    EditorialTextField(draft.delay, { draft = draft.copy(delay = it) }, label = "延迟轮数", modifier = Modifier.weight(1f))
                }
                EditorialTextField(draft.outletName, { draft = draft.copy(outletName = it) }, label = "插槽名称（位置 7）")
                EditorialSwitchRow("忽略预算 (ignoreBudget)", draft.ignoreBudget, { draft = draft.copy(ignoreBudget = it) })
                EditorialSwitchRow("排除递归 (excludeRecursion)", draft.excludeRecursion, { draft = draft.copy(excludeRecursion = it) })
                EditorialSwitchRow("阻止递归 (preventRecursion)", draft.preventRecursion, { draft = draft.copy(preventRecursion = it) })
                Text(
                    if (showAdvanced) "收起高级字段" else "展开高级字段 (useProbability / scanDepth / group / …)",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.secondary,
                    modifier = Modifier.clickable { showAdvanced = !showAdvanced }.padding(vertical = 4.dp),
                )
                if (showAdvanced) {
                    EditorialTextField(draft.selectiveLogic.toString(), { v -> v.toIntOrNull()?.let { draft = draft.copy(selectiveLogic = it) } }, label = "次要词逻辑（0任一/1非全/2全无/3全含）")
                    EditorialSwitchRow("使用概率 (useProbability)", draft.useProbability, { draft = draft.copy(useProbability = it) })
                    EditorialTextField(draft.scanDepth, { draft = draft.copy(scanDepth = it) }, label = "条目 scanDepth（留空跟随全局）")
                    EditorialTextField(draft.caseSensitive, { draft = draft.copy(caseSensitive = it) }, label = "caseSensitive（true/false/留空）")
                    EditorialTextField(draft.matchWholeWords, { draft = draft.copy(matchWholeWords = it) }, label = "matchWholeWords（true/false/留空）")
                    EditorialTextField(draft.group, { draft = draft.copy(group = it) }, label = "group")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(draft.groupWeight.toString(), { v -> v.toDoubleOrNull()?.let { draft = draft.copy(groupWeight = it) } }, label = "分组权重", modifier = Modifier.weight(1f))
                        EditorialTextField(draft.delayUntilRecursion.toString(), { v -> v.toIntOrNull()?.let { draft = draft.copy(delayUntilRecursion = it) } }, label = "递归延迟层级", modifier = Modifier.weight(1f))
                    }
                    EditorialSwitchRow("groupOverride", draft.groupOverride, { draft = draft.copy(groupOverride = it) })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(draft) }) { Text("确定", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = palette.secondary) }
        },
    )
}
