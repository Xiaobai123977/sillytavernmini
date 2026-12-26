package com.stmini.app.feature.editors

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.EditorialCard
import com.stmini.app.ui.EditorialSwitchRow
import com.stmini.app.ui.EditorialTextField
import com.stmini.app.ui.JsonPatchHelper
import com.stmini.app.ui.PrimaryCtaButton
import com.stmini.app.ui.SecondaryOutlineButton
import com.stmini.app.ui.SunkenSegmentedBar
import com.stmini.core.engine.worldinfo.WorldInfoRecommenderService
import com.stmini.core.model.CharacterId
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.WiRecommendRequest
import com.stmini.core.model.WiRecommendationCard
import com.stmini.core.model.WiRevisionSession
import com.stmini.core.model.WorldbookId
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 轻量宿主：协调者可在 ChatScreen 挂载一次 [WorldInfoRecommenderDialogHost]，
 * 之后只需一行 WorldInfoRecommenderHost.open(worldbookId = ...) 即可唤起。
 */
object WorldInfoRecommenderHost {
    var pending by mutableStateOf<PendingWiRecommendRequest?>(null)
        private set

    fun open(
        worldbookId: WorldbookId,
        worldbookName: String = "",
        initialStoryExcerpt: String? = null,
        userFocus: String = "",
    ) {
        pending = PendingWiRecommendRequest(worldbookId, worldbookName, initialStoryExcerpt, userFocus)
    }

    fun close() {
        pending = null
    }
}

data class PendingWiRecommendRequest(
    val worldbookId: WorldbookId,
    val worldbookName: String,
    val initialStoryExcerpt: String? = null,
    val userFocus: String = "",
)

/** 供 ChatScreen 等外部页面以一行代码挂载的全局唤起入口。 */
@Composable
fun WorldInfoRecommenderDialogHost(container: StminiAppContainer) {
    val pending = WorldInfoRecommenderHost.pending ?: return
    WorldInfoRecommenderDialog(
        container = container,
        worldbookId = pending.worldbookId,
        worldbookName = pending.worldbookName,
        initialStoryExcerpt = pending.initialStoryExcerpt,
        initialUserFocus = pending.userFocus,
        onApplied = { _, _ -> WorldInfoRecommenderHost.close() },
        onDismiss = { WorldInfoRecommenderHost.close() },
    )
}

/**
 * AI 世界书推荐与交互修订工作区（中文界面）。
 *
 * - 上下文来源：当前活跃聊天最近 N 层（严格绑定 chatId）或手动粘贴剧情摘录 + 可选关注方向；
 * - 建议卡片：勾选、新增/修订徽标、理由、逐字段红删绿增 Diff；
 * - 每张卡片可展开「交互修订」多轮小会话，实时更新草稿与 Diff；
 * - 「一键写回世界书 (N)」通过 [WorldInfoRecommenderService.applyRecommendationsToWorldbookJson]
 *   无损合并，再经 resourceFacade.patchWorldbook / characterFacade.patchCharacter 持久化。
 */
@Composable
fun WorldInfoRecommenderDialog(
    container: StminiAppContainer,
    worldbookId: WorldbookId?,
    worldbookName: String = "",
    characterId: CharacterId? = null,
    initialRawJson: String? = null,
    initialStoryExcerpt: String? = null,
    initialUserFocus: String = "",
    onApplied: (addedCount: Int, updatedCount: Int) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val activeSession by container.chatFacade.activeSession.collectAsState()
    val worldbookSummaries by container.resourceFacade.worldbooks.collectAsState()

    val service = remember(container) {
        WorldInfoRecommenderService(container.modelConfigResolver, container.llmClient)
    }

    var selectedWorldbookId by remember(worldbookId) { mutableStateOf(worldbookId) }
    var resolvedBookName by remember(worldbookName) { mutableStateOf(worldbookName) }
    var baseRawJson by remember { mutableStateOf(initialRawJson ?: "{\"entries\":{}}") }

    var sourceTab by remember { mutableStateOf(if (activeSession != null || initialStoryExcerpt != null) 0 else 1) }
    var recentFloors by remember { mutableStateOf(8) }
    var storyExcerpt by remember { mutableStateOf(initialStoryExcerpt.orEmpty()) }
    var userFocus by remember { mutableStateOf(initialUserFocus) }

    var cards by remember { mutableStateOf<List<WiRecommendationCard>>(emptyList()) }
    var sessions by remember { mutableStateOf<Map<String, WiRevisionSession>>(emptyMap()) }
    var expandedRevisionIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var feedbackInputs by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    var running by remember { mutableStateOf(false) }
    var revisingCardId by remember { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    val runningJobs = remember { mutableListOf<Job>() }
    DisposableEffect(Unit) {
        onDispose { runningJobs.toList().forEach { it.cancel() } }
    }
    fun track(job: Job) {
        runningJobs.add(job)
        job.invokeOnCompletion { runningJobs.remove(job) }
    }

    fun loadTargetBook(id: WorldbookId) {
        val job = scope.launch {
            when (val r = container.resourceFacade.getWorldbook(id)) {
                is DomainResult.Ok -> {
                    baseRawJson = r.value.rawDocument.root.toString()
                    if (resolvedBookName.isBlank()) resolvedBookName = r.value.summary.name
                }
                is DomainResult.Err -> {
                    statusText = r.error.message
                    statusIsError = true
                }
            }
        }
        track(job)
    }

    LaunchedEffect(worldbookId, characterId) {
        if (initialRawJson == null && worldbookId != null) {
            loadTargetBook(worldbookId)
        } else if (initialRawJson == null && characterId != null) {
            when (val r = container.characterFacade.getCharacter(characterId)) {
                is DomainResult.Ok -> {
                    val root = r.value.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                    val data = root["data"] as? JsonObject
                    val book = ((data?.get("character_book") ?: root["character_book"]) as? JsonObject)
                        ?: JsonObject(mapOf("entries" to JsonObject(emptyMap())))
                    baseRawJson = book.toString()
                    if (resolvedBookName.isBlank()) resolvedBookName = "${r.value.summary.name} 内置世界书"
                }
                is DomainResult.Err -> {
                    statusText = r.error.message
                    statusIsError = true
                }
            }
        }
    }

    fun extractRecentChatExcerpt(floors: Int): String? {
        val session = activeSession ?: return null
        val lines = session.messages
            .filter { !it.isHidden && it.text.isNotBlank() }
            .takeLast(floors.coerceIn(1, 40))
            .map { m ->
                val speaker = m.speakerName.ifBlank { if (m.role == "user") "用户" else "角色" }
                "$speaker：${m.text.trim()}"
            }
        if (lines.isEmpty()) return null
        return lines.joinToString("\n\n").takeLast(WorldInfoRecommenderService.MAX_STORY_CHARS)
    }

    LaunchedEffect(Unit) {
        if (storyExcerpt.isBlank() && sourceTab == 0) {
            extractRecentChatExcerpt(recentFloors)?.let { storyExcerpt = it }
        }
    }

    fun targetLabel(id: WorldbookId): String =
        worldbookSummaries.firstOrNull { it.id == id }?.name
            ?: resolvedBookName.takeIf { selectedWorldbookId == id && it.isNotBlank() }
            ?: id.value

    fun generateRecommendations() {
        if (running) return
        val bookId = selectedWorldbookId
        if (bookId == null) {
            statusText = "请先选择要写入的目标世界书"
            statusIsError = true
            return
        }
        val excerpt = storyExcerpt.trim()
        if (excerpt.isEmpty()) {
            statusText = "剧情摘录为空，请提取当前聊天内容或手动输入"
            statusIsError = true
            return
        }
        running = true
        statusText = null
        val job = scope.launch {
            val scopedService = WorldInfoRecommenderService(
                container.modelConfigResolver,
                container.llmClient,
                sessionKeyOverride = "wi-recommender-${bookId.value}",
            )
            when (val r = scopedService.recommend(
                WiRecommendRequest(
                    worldbookId = bookId.value,
                    worldbookName = resolvedBookName.ifBlank { targetLabel(bookId) },
                    rawWorldbookJson = baseRawJson,
                    storyExcerpt = excerpt,
                    userFocus = userFocus.trim(),
                    maxSuggestions = 6,
                ),
            )) {
                is DomainResult.Err -> {
                    statusText = r.error.message
                    statusIsError = true
                }
                is DomainResult.Ok -> {
                    val list = r.value.mapIndexed { i, c ->
                        if (cards.any { it.id == c.id }) c.copy(id = "${c.id}-$i") else c
                    }
                    cards = list
                    sessions = list.associate { it.id to WiRevisionSession(card = it) }
                    if (list.isEmpty()) {
                        statusText = "模型未返回可用建议，可调整重点关注方向或补充剧情后重试"
                        statusIsError = false
                    } else {
                        statusText = "已生成 ${list.size} 条建议，可勾选后写回或先交互修订"
                        statusIsError = false
                    }
                }
            }
            running = false
        }
        track(job)
    }

    fun reviseOne(card: WiRecommendationCard) {
        val feedback = feedbackInputs[card.id].orEmpty().trim()
        if (feedback.isEmpty() || revisingCardId != null || running) return
        revisingCardId = card.id
        statusText = null
        val job = scope.launch {
            val currentSession = sessions[card.id] ?: WiRevisionSession(card = card)
            when (val r = service.reviseCard(currentSession, feedback, storyExcerpt)) {
                is DomainResult.Err -> {
                    statusText = r.error.message
                    statusIsError = true
                }
                is DomainResult.Ok -> {
                    val updated = r.value
                    cards = cards.map { if (it.id == card.id) updated.card.copy(selected = it.selected) else it }
                    sessions = sessions + (card.id to updated)
                    feedbackInputs = feedbackInputs + (card.id to "")
                }
            }
            revisingCardId = null
        }
        track(job)
    }

    fun applySelected() {
        if (applying || running || revisingCardId != null) return
        val approved = cards.filter { it.selected }
        if (approved.isEmpty()) {
            statusText = "请至少勾选 1 条建议再写回"
            statusIsError = true
            return
        }
        applying = true
        statusText = null
        val job = scope.launch {
            val applyResult = service.applyRecommendationsToWorldbookJson(baseRawJson, approved)
            if (applyResult is DomainResult.Err) {
                statusText = applyResult.error.message
                statusIsError = true
                applying = false
                return@launch
            }
            val ok = (applyResult as DomainResult.Ok).value
            val nextBookObj = kotlinx.serialization.json.Json.parseToJsonElement(ok.updatedWorldbookJson) as? JsonObject
            if (nextBookObj == null) {
                statusText = "写回结果不是有效的 JSON 对象"
                statusIsError = true
                applying = false
                return@launch
            }

            val saveOk: Boolean
            val saveError: String?
            when {
                selectedWorldbookId != null && characterId == null -> {
                    val wbId = selectedWorldbookId ?: return@launch
                    when (val curRes = container.resourceFacade.getWorldbook(wbId)) {
                        is DomainResult.Err -> {
                            saveOk = false; saveError = curRes.error.message
                        }
                        is DomainResult.Ok -> {
                            val cur = curRes.value
                            val nextTop = LinkedHashMap(cur.rawDocument.root.let { it as? JsonObject ?: JsonObject(emptyMap()) })
                            nextBookObj.forEach { (k, v) -> nextTop[k] = v }
                            val updates = nextTop.map { (k, v) -> listOf(k) to v }
                            val patch = JsonPatchHelper.buildPatch(cur.rawDocument, cur.summary.revision, updates)
                            if (patch == null) {
                                saveOk = true; saveError = null
                            } else {
                                when (val pr = container.resourceFacade.patchWorldbook(wbId, patch)) {
                                    is DomainResult.Ok -> { saveOk = true; saveError = null }
                                    is DomainResult.Err -> { saveOk = false; saveError = pr.error.message }
                                }
                            }
                        }
                    }
                }
                characterId != null -> {
                    when (val curRes = container.characterFacade.getCharacter(characterId)) {
                        is DomainResult.Err -> { saveOk = false; saveError = curRes.error.message }
                        is DomainResult.Ok -> {
                            val cur = curRes.value
                            val root = cur.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                            val path = if (root["data"] is JsonObject && (root["data"] as JsonObject)["character_book"] != null) {
                                listOf("data", "character_book")
                            } else {
                                listOf("character_book")
                            }
                            val patch = JsonPatchHelper.buildPatch(cur.rawDocument, cur.summary.revision, listOf(path to nextBookObj))
                            if (patch == null) {
                                saveOk = true; saveError = null
                            } else {
                                when (val pr = container.characterFacade.patchCharacter(characterId, patch)) {
                                    is DomainResult.Ok -> { saveOk = true; saveError = null }
                                    is DomainResult.Err -> { saveOk = false; saveError = pr.error.message }
                                }
                            }
                        }
                    }
                }
                else -> {
                    saveOk = false; saveError = "未选择目标世界书"
                }
            }

            if (saveOk) {
                statusText = "已写回：新增 ${ok.addedCount} 条，修订 ${ok.updatedCount} 条"
                statusIsError = false
                onApplied(ok.addedCount, ok.updatedCount)
            } else {
                statusText = saveError ?: "写回存储失败"
                statusIsError = true
            }
            applying = false
        }
        track(job)
    }

    AlertDialog(
        onDismissRequest = { if (!applying) onDismiss() },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("AI 推荐条目 · 交互整理", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "复用当前模型池配置（无需单独密钥）。写回时保留未勾选条目、extensions 与未知字段。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )

                statusText?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, color = if (statusIsError) palette.danger else palette.success)
                }

                // 目标世界书选择（独立世界书且未指定 ID 时）
                if (characterId == null) {
                    if (selectedWorldbookId != null) {
                        Text(
                            "目标世界书：${selectedWorldbookId?.let { targetLabel(it) }.orEmpty()}",
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.secondary,
                        )
                    } else {
                        Text("选择目标世界书", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            worldbookSummaries.take(30).forEach { wb ->
                                val chosen = selectedWorldbookId == wb.id
                                Box(
                                    Modifier
                                        .clip(StminiShapes.Pill)
                                        .background(if (chosen) palette.surfaceSunk else palette.surface)
                                        .clickable {
                                            selectedWorldbookId = wb.id
                                            resolvedBookName = wb.name
                                            loadTargetBook(wb.id)
                                        }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Text(wb.name, style = MaterialTheme.typography.labelMedium, color = if (chosen) palette.ink else palette.tertiary)
                                }
                            }
                        }
                    }
                }

                // 上下文来源选择
                SunkenSegmentedBar(
                    items = listOf("当前聊天摘录", "手动粘贴剧情"),
                    selectedIndex = sourceTab,
                    onSelect = { sourceTab = it },
                )
                if (sourceTab == 0) {
                    val hasActive = activeSession != null
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("最近层数：", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        listOf(4, 8, 12, 20).forEach { n ->
                            val selected = recentFloors == n
                            Box(
                                Modifier
                                    .clip(StminiShapes.Pill)
                                    .background(if (selected) palette.surfaceSunk else palette.surface)
                                    .clickable { recentFloors = n }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Text("$n 层", style = MaterialTheme.typography.labelSmall, color = if (selected) palette.ink else palette.tertiary)
                            }
                        }
                    }
                    SecondaryOutlineButton(
                        text = if (hasActive) "从当前聊天填入最近 $recentFloors 层（${activeSession?.summary?.title.orEmpty().take(12)}）" else "当前无打开的聊天会话",
                        enabled = hasActive && !running,
                        onClick = {
                            val text = extractRecentChatExcerpt(recentFloors)
                            if (text != null) storyExcerpt = text
                            else {
                                statusText = "当前聊天暂无可提取的消息正文"
                                statusIsError = true
                            }
                        },
                    )
                }

                EditorialTextField(
                    value = storyExcerpt,
                    onValueChange = { storyExcerpt = it.take(WorldInfoRecommenderService.MAX_STORY_CHARS * 2) },
                    label = "剧情摘录（送入模型前自动截断为 12000 字）",
                    placeholder = "粘贴或提取需要提炼成世界书条目的剧情正文…",
                    singleLine = false,
                    minLines = 3,
                    maxLines = 8,
                )
                EditorialTextField(
                    value = userFocus,
                    onValueChange = { userFocus = it },
                    label = "重点关注（可选）",
                    placeholder = "例如：重点整理新登场人物与地点",
                )

                PrimaryCtaButton(
                    text = if (running) "正在生成推荐…" else "生成推荐建议",
                    onClick = ::generateRecommendations,
                    enabled = !running && !applying && revisingCardId == null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (running) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.padding(2.dp), color = palette.clay, strokeWidth = 2.dp)
                        Text("模型正在阅读世界书与剧情，请稍候…", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                }

                // 建议卡片列表
                if (cards.isNotEmpty()) {
                    val selectedCount = cards.count { it.selected }
                    Text("推荐建议（已选 $selectedCount / ${cards.size}）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    cards.forEach { card ->
                        val expanded = card.id in expandedRevisionIds
                        EditorialCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = card.selected,
                                        onCheckedChange = { checked ->
                                            cards = cards.map { if (it.id == card.id) it.copy(selected = checked) else it }
                                        },
                                    )
                                    val badgeBg = if (card.action == com.stmini.core.model.WiRecommendAction.ADD) palette.success else palette.clay
                                    Box(
                                        Modifier.clip(StminiShapes.Small).background(badgeBg.copy(alpha = 0.15f)).padding(horizontal = 8.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            if (card.action == com.stmini.core.model.WiRecommendAction.ADD) "新增" else "修订 #${card.targetUid ?: "?"}",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = badgeBg,
                                        )
                                    }
                                    Text(
                                        card.proposed.comment.ifBlank { "未命名条目" },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = palette.ink,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 2,
                                    )
                                }

                                if (card.rationale.isNotBlank()) {
                                    Text("推荐理由：${card.rationale}", style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                                }
                                Text(
                                    "主关键词：${card.proposed.keys.joinToString(", ").ifBlank { "无" }}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.tertiary,
                                    maxLines = 2,
                                )

                                // Diff 预览
                                if (card.diffs.isEmpty()) {
                                    Text("与既有条目无字段差异", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                                } else {
                                    card.diffs.forEach { d ->
                                        Column(Modifier.fillMaxWidth().clip(StminiShapes.Small).background(palette.surfaceSunk).padding(8.dp)) {
                                            Text(d.fieldLabel, style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                                            if (d.beforeValue.isNotBlank()) {
                                                Text("- ${d.beforeValue.take(240)}", style = MaterialTheme.typography.labelSmall, color = palette.danger)
                                            }
                                            if (d.afterValue.isNotBlank()) {
                                                Text("+ ${d.afterValue.take(360)}", style = MaterialTheme.typography.labelSmall, color = palette.success)
                                            }
                                        }
                                    }
                                }

                                Text(
                                    if (expanded) "收起交互修订" else "展开交互修订（对话微调此条目）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.clay,
                                    modifier = Modifier.clickable {
                                        expandedRevisionIds = if (expanded) expandedRevisionIds - card.id else expandedRevisionIds + card.id
                                        if (card.id !in sessions) sessions = sessions + (card.id to WiRevisionSession(card = card))
                                    }.padding(vertical = 4.dp),
                                )

                                if (expanded) {
                                    val session = sessions[card.id]
                                    if (session != null && session.history.isNotEmpty()) {
                                        Column(
                                            Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState()).background(palette.surfaceSunk, StminiShapes.Small).padding(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            session.history.takeLast(12).forEach { turn ->
                                                val isUser = turn.role == "user"
                                                Text(
                                                    (if (isUser) "你：" else "助手：") + turn.message.take(500),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (isUser) palette.ink else palette.secondary,
                                                )
                                            }
                                        }
                                    }
                                    EditorialTextField(
                                        value = feedbackInputs[card.id].orEmpty(),
                                        onValueChange = { v -> feedbackInputs = feedbackInputs + (card.id to v) },
                                        placeholder = "例如：把关键词精简为3个，语气更客观",
                                    )
                                    SecondaryOutlineButton(
                                        text = if (revisingCardId == card.id) "正在修订…" else "发送修订意见",
                                        enabled = revisingCardId == null && !running && !applying,
                                        onClick = { reviseOne(card) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !applying && !running && revisingCardId == null && cards.any { it.selected },
                onClick = ::applySelected,
            ) {
                Text(
                    if (applying) "写回中…" else "一键写回世界书 (${cards.count { it.selected }})",
                    color = palette.ink,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !applying, onClick = onDismiss) {
                Text("关闭", color = palette.secondary)
            }
        },
    )
}
