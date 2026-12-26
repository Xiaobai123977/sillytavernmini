package com.stmini.core.engine.worldinfo

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmClient
import com.stmini.core.model.LlmErrorCode
import com.stmini.core.model.LlmMessage
import com.stmini.core.model.LlmRequest
import com.stmini.core.model.LlmStreamEvent
import com.stmini.core.model.ModelConfigResolver
import com.stmini.core.model.PlanResolveRequest
import com.stmini.core.model.PlanStatus
import com.stmini.core.model.SamplingConfig
import com.stmini.core.model.WiApplyResult
import com.stmini.core.model.WiEntryDiffField
import com.stmini.core.model.WiEntryDraft
import com.stmini.core.model.WiRecommendAction
import com.stmini.core.model.WiRecommendRequest
import com.stmini.core.model.WiRecommendationCard
import com.stmini.core.model.WiRevisionSession
import com.stmini.core.model.WiRevisionTurn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** 世界书 AI 推荐会话键前缀（与聊天主会话隔离，不污染聊天上下文）。 */
const val WI_RECOMMENDER_SESSION_PREFIX = "wi-recommender:"

/**
 * AI 世界书推荐与交互修订服务（纯 JVM，无 Android 依赖）。
 *
 * - 复用 LlmClient + ModelConfigResolver 或注入 executor（测试友好），绝不自建密钥管理；
 * - 上下文有界：剧情摘录上限 [MAX_STORY_CHARS] 字符，建议数量上限 [MAX_SUGGESTIONS]；
 * - 容错解析：支持围栏代码块、裸数组、{"suggestions":[...]} 或单草稿 JSON 对象；
 * - 无损合并：不可变重建 entries（支持对象映射与数组两种格式），保留未知字段与 extensions。
 */
class WorldInfoRecommenderService private constructor(
    private val executor: suspend (LlmRequest) -> DomainResult<String>,
    private val sessionKeyOverride: String?,
) {
    constructor(executor: suspend (LlmRequest) -> DomainResult<String>) : this(executor, null)

    constructor(
        resolver: ModelConfigResolver,
        llmClient: LlmClient,
        sessionKeyOverride: String? = null,
    ) : this({ request -> resolveAndCollect(resolver, llmClient, request) }, sessionKeyOverride)

    /** 生成世界书推荐建议卡片列表。 */
    suspend fun recommend(request: WiRecommendRequest): DomainResult<List<WiRecommendationCard>> {
        currentCoroutineContext().ensureActive()
        val limit = request.maxSuggestions.coerceIn(1, MAX_SUGGESTIONS)
        val excerpt = boundedExcerpt(request.storyExcerpt, MAX_STORY_CHARS)
        if (excerpt.isBlank()) {
            return DomainResult.Err(DomainError.Validation("wi_excerpt_empty", "剧情摘录为空，请先提供剧情文本或选择当前聊天楼层"))
        }
        val root = parseRootOrNull(request.rawWorldbookJson)
        val existingEntries = extractEntriesContainer(root)?.let { collectEntries(it) }.orEmpty()
        val worldbookName = request.worldbookName.ifBlank { "未命名世界书" }
        val sessionKey = resolveSessionKey("recommend-" + request.worldbookId)

        val prompt = buildRecommendPrompt(worldbookName, existingEntries, excerpt, request.userFocus, limit)
        val raw = when (val r = executor(
            LlmRequest.of(
                sessionKey = sessionKey,
                messages = listOf(LlmMessage(role = "user", content = prompt)),
                samplingOverride = SamplingConfig.of(temperature = 0.4),
                stream = false,
            ),
        )) {
            is DomainResult.Err -> return r
            is DomainResult.Ok -> r.value
        }
        currentCoroutineContext().ensureActive()
        if (raw.isBlank()) return DomainResult.Ok(emptyList())

        val parsed = parseLenientRoot(raw) ?: return DomainResult.Ok(emptyList())
        val array: JsonArray = when (parsed) {
            is JsonArray -> parsed
            is JsonObject -> {
                val wrapper = parsed["suggestions"] ?: parsed["recommendations"] ?: parsed["items"] ?: parsed["entries"] ?: parsed["cards"]
                when (wrapper) {
                    is JsonArray -> wrapper
                    else -> if (looksLikeDraft(parsed)) JsonArray(listOf(parsed)) else return DomainResult.Ok(emptyList())
                }
            }
            else -> return DomainResult.Ok(emptyList())
        }

        val out = ArrayList<WiRecommendationCard>()
        for ((idx, el) in array.take(limit).withIndex()) {
            currentCoroutineContext().ensureActive()
            val obj = el as? JsonObject ?: continue
            val card = parseRecommendationCard(obj, idx, existingEntries) ?: continue
            out += card
        }
        return DomainResult.Ok(out)
    }

    /** 针对单张卡片进行多轮交互修订，追加历史并重算 diff。 */
    suspend fun reviseCard(
        session: WiRevisionSession,
        userFeedback: String,
        storyExcerpt: String,
    ): DomainResult<WiRevisionSession> {
        currentCoroutineContext().ensureActive()
        val feedback = userFeedback.trim()
        if (feedback.isEmpty()) {
            return DomainResult.Err(DomainError.Validation("wi_feedback_empty", "修订意见不能为空"))
        }
        val now = System.currentTimeMillis()
        val userTurn = WiRevisionTurn(role = "user", message = feedback, timestampEpochMs = now)
        val prompt = buildRevisionPrompt(session, feedback, boundedExcerpt(storyExcerpt, MAX_STORY_CHARS))
        val raw = when (val r = executor(
            LlmRequest.of(
                sessionKey = resolveSessionKey("revise-" + session.card.id),
                messages = listOf(LlmMessage(role = "user", content = prompt)),
                samplingOverride = SamplingConfig.of(temperature = 0.3),
                stream = false,
            ),
        )) {
            is DomainResult.Err -> return r
            is DomainResult.Ok -> r.value
        }
        currentCoroutineContext().ensureActive()
        val parsed = parseLenientRoot(raw)
        val draftObj: JsonObject? = when (parsed) {
            is JsonObject -> {
                val candidate = (parsed["draft"] as? JsonObject)
                    ?: (parsed["proposed"] as? JsonObject)
                    ?: ((parsed["suggestions"] as? JsonArray)?.firstOrNull() as? JsonObject)
                    ?: (if (looksLikeDraft(parsed)) parsed else null)
                candidate?.let { obj -> if (obj.values.any { it is JsonObject || it is JsonArray || looksLikeDraft(obj) }) obj else null }
                    ?.takeIf { obj -> looksLikeDraft(obj) || obj.containsKey("comment") }
            }
            is JsonArray -> parsed.firstOrNull() as? JsonObject
            else -> null
        }
        val assistantSummary: String
        val newDraft: WiEntryDraft
        if (draftObj != null) {
            newDraft = parseDraft(draftObj, fallback = session.card.proposed)
            assistantSummary = "已根据你的意见更新条目草稿（${newDraft.comment.ifBlank { "未命名条目" }}，主关键词 ${newDraft.keys.size} 个，正文 ${newDraft.content.length} 字）。"
        } else {
            // 模型未返回合法 JSON 时不丢弃卡片：保留原草稿并记录回复文本，避免丢失上下文。
            newDraft = session.card.proposed
            assistantSummary = raw.trim().take(800).ifBlank { "模型未返回有效 JSON，已保留原草稿，请换一种表述重试。" }
        }
        val assistantTurn = WiRevisionTurn(
            role = "assistant",
            message = assistantSummary,
            timestampEpochMs = System.currentTimeMillis(),
        )
        val updatedCard = updateCardDraft(session.card, newDraft)
        val updatedHistory = session.history.takeLast(MAX_HISTORY_TURNS - 2) + listOf(userTurn, assistantTurn)
        return DomainResult.Ok(WiRevisionSession(card = updatedCard, history = updatedHistory))
    }

    /**
     * 将已批准的卡片无损写回世界书原始 JSON。
     * 支持 entries 为 SillyTavern 对象映射（{"0": {...}}）或 CCv3 数组（[{...}]）。
     * 所有未触及的顶层字段、未修改条目、extensions 与未知字段原样保留。
     */
    fun applyRecommendationsToWorldbookJson(
        rawWorldbookJson: String,
        approvedCards: List<WiRecommendationCard>,
    ): DomainResult<WiApplyResult> {
        val root = parseRootOrNull(rawWorldbookJson)
            ?: return DomainResult.Err(DomainError.Validation("wi_invalid_json", "世界书 JSON 无法解析为对象，已中止写回以保护原数据"))
        val existingContainer = extractEntriesContainer(root) ?: JsonObject(emptyMap())
        val entries = collectEntries(existingContainer)
        val selected = approvedCards.filter { it.selected }.take(MAX_SUGGESTIONS * 4)
        if (selected.isEmpty()) {
            return DomainResult.Ok(
                WiApplyResult(
                    updatedWorldbookJson = encodePretty(root),
                    addedCount = 0,
                    updatedCount = 0,
                    appliedUids = emptyList(),
                ),
            )
        }

        val isArray = existingContainer is JsonArray
        val arrayItems: MutableList<JsonElement>? = if (isArray) existingContainer.toMutableList() else null
        val mapItems: LinkedHashMap<String, JsonElement>? = if (!isArray) {
            LinkedHashMap<String, JsonElement>().apply {
                (existingContainer as JsonObject).forEach { (k, v) -> put(k, v) }
            }
        } else null

        fun findIndexByUidOrComment(uid: Int?, comment: String): Int {
            if (uid != null) {
                val byUid = entries.indexOfFirst { it.draft.uid == uid }
                if (byUid >= 0) return byUid
            }
            if (comment.isBlank()) return -1
            return entries.indexOfFirst { it.draft.comment.trim().equals(comment.trim(), ignoreCase = true) }
        }

        val usedUids = entries.mapNotNullTo(HashSet()) { it.draft.uid }
        val usedMapKeys = LinkedHashSet<String>()
        if (mapItems != null) usedMapKeys.addAll(mapItems.keys)
        var nextUid = ((usedUids.maxOrNull() ?: -1) + 1).coerceAtLeast(0)
        fun allocateUid(): Int {
            while (nextUid in usedUids) nextUid++
            usedUids.add(nextUid)
            return nextUid++
        }
        fun allocateMapKey(): String {
            var candidate = ((usedMapKeys.mapNotNull { it.toIntOrNull() }.maxOrNull() ?: -1) + 1).coerceAtLeast(0).toString()
            while (candidate in usedMapKeys) {
                val n = (candidate.toIntOrNull() ?: 0) + 1
                candidate = n.toString()
            }
            usedMapKeys.add(candidate)
            return candidate
        }

        val appliedUids = ArrayList<Int>()
        val updatedIndices = HashSet<Int>()
        var addedCount = 0
        var updatedCount = 0

        for (card in selected) {
            val p = card.proposed
            val proposedUid = p.uid
            val targetIndex: Int? = when {
                card.action == WiRecommendAction.ADD -> null
                card.targetUid != null -> findIndexByUidOrComment(card.targetUid, "").let { if (it >= 0) it else null }
                else -> {
                    val snapUid = card.existingSnapshot?.uid
                    val bySnap = if (snapUid != null) findIndexByUidOrComment(snapUid, "") else -1
                    if (bySnap >= 0) bySnap
                    else findIndexByUidOrComment(proposedUid, card.existingSnapshot?.comment ?: p.comment).let { if (it >= 0) it else null }
                }
            }

            if (targetIndex != null) {
                val existing = entries[targetIndex]
                val merged = mergeDraftIntoEntry(existing.obj, p, existing.draft.uid)
                if (arrayItems != null) {
                    arrayItems[targetIndex] = merged
                } else if (mapItems != null) {
                    mapItems[existing.mapKey] = merged
                }
                if (targetIndex !in updatedIndices) {
                    updatedIndices.add(targetIndex)
                    updatedCount++
                    existing.draft.uid?.let { appliedUids.add(it) }
                }
            } else {
                val assignedUid = if (proposedUid != null && proposedUid !in usedUids) {
                    usedUids.add(proposedUid)
                    proposedUid
                } else {
                    allocateUid()
                }
                val fresh = buildNewEntry(assignedUid, p)
                if (arrayItems != null) {
                    arrayItems.add(fresh)
                } else if (mapItems != null) {
                    val baseKey = assignedUid.toString()
                    val key = if (baseKey !in usedMapKeys) {
                        usedMapKeys.add(baseKey)
                        baseKey
                    } else {
                        allocateMapKey()
                    }
                    mapItems[key] = fresh
                }
                addedCount++
                appliedUids.add(assignedUid)
            }
        }

        val newContainer: JsonElement = when {
            arrayItems != null -> JsonArray(arrayItems)
            mapItems != null -> JsonObject(mapItems)
            else -> JsonArray(emptyList())
        }
        val outRoot = putEntriesContainer(root, newContainer)
        return DomainResult.Ok(
            WiApplyResult(
                updatedWorldbookJson = encodePretty(outRoot),
                addedCount = addedCount,
                updatedCount = updatedCount,
                appliedUids = appliedUids.distinct(),
            ),
        )
    }

    /** 计算 before -> after 在受支持字段上的差异列表（before 为 null 表示新增，对比空默认值）。 */
    fun computeDiffs(before: WiEntryDraft?, after: WiEntryDraft): List<WiEntryDiffField> {
        val out = ArrayList<WiEntryDiffField>()
        fun add(label: String, b: String, a: String) {
            if (b != a) out += WiEntryDiffField(label, b, a)
        }
        val bComment = before?.comment.orEmpty()
        val bKeys = before?.keys?.joinToString(", ").orEmpty()
        val bSec = before?.secondaryKeys?.joinToString(", ").orEmpty()
        val bContent = before?.content.orEmpty()
        val bConst = (before?.constant ?: false).toString()
        val bSel = (before?.selective ?: false).toString()
        val bOrder = (before?.order ?: 100).toString()
        add("标题/备注", bComment, after.comment)
        add("主关键词", bKeys, after.keys.joinToString(", "))
        add("次关键词", bSec, after.secondaryKeys.joinToString(", "))
        add("正文内容", bContent, after.content)
        add("常驻", bConst, after.constant.toString())
        add("选择性", bSel, after.selective.toString())
        add("排序权重", bOrder, after.order.toString())
        return out
    }

    private fun updateCardDraft(card: WiRecommendationCard, draft: WiEntryDraft): WiRecommendationCard {
        return card.copy(proposed = draft, diffs = computeDiffs(card.existingSnapshot, draft))
    }

    // ---------- 内部模型解析 ----------

    private data class ExistingEntry(val mapKey: String, val draft: WiEntryDraft, val obj: JsonObject)

    private fun collectEntries(container: JsonElement): List<ExistingEntry> {
        val pairs: List<Pair<String, JsonElement>> = when (container) {
            is JsonObject -> container.entries.map { it.key to it.value }
            is JsonArray -> container.mapIndexed { i, v -> i.toString() to v }
            else -> emptyList()
        }
        return pairs.mapNotNull { (k, v) ->
            val obj = v as? JsonObject ?: return@mapNotNull null
            ExistingEntry(k, readDraftFromEntry(obj, k.toIntOrNull()), obj)
        }
    }

    private fun extractEntriesContainer(root: JsonObject?): JsonElement? {
        root ?: return null
        root["entries"]?.let { return it }
        val charBook = root["character_book"] as? JsonObject
        if (charBook?.get("entries") != null) return charBook["entries"]
        val data = root["data"] as? JsonObject
        val dataBook = data?.get("character_book") as? JsonObject
        if (dataBook?.get("entries") != null) return dataBook["entries"]
        if (data?.get("entries") != null) return data["entries"]
        return null
    }

    private fun putEntriesContainer(root: JsonObject, entries: JsonElement): JsonObject {
        val map = LinkedHashMap(root)
        if (map.containsKey("entries")) {
            map["entries"] = entries
            return JsonObject(map)
        }
        val charBook = map["character_book"] as? JsonObject
        if (charBook != null && charBook.containsKey("entries")) {
            map["character_book"] = JsonObject(LinkedHashMap(charBook).apply { put("entries", entries) })
            return JsonObject(map)
        }
        val data = map["data"] as? JsonObject
        val dataBook = data?.get("character_book") as? JsonObject
        if (data != null && dataBook != null && dataBook.containsKey("entries")) {
            val nb = LinkedHashMap(dataBook).apply { put("entries", entries) }
            val nd = LinkedHashMap(data).apply { put("character_book", JsonObject(nb)) }
            map["data"] = JsonObject(nd)
            return JsonObject(map)
        }
        if (data != null && data.containsKey("entries")) {
            map["data"] = JsonObject(LinkedHashMap(data).apply { put("entries", entries) })
            return JsonObject(map)
        }
        map["entries"] = entries
        return JsonObject(map)
    }

    private fun pickField(obj: JsonObject, vararg names: String): JsonElement? {
        val ext = obj["extensions"] as? JsonObject
        for (n in names) {
            val e = ext?.get(n)
            if (e != null && e !is JsonNull) return e
        }
        for (n in names) {
            val v = obj[n]
            if (v != null && v !is JsonNull) return v
        }
        return null
    }

    private fun readDraftFromEntry(obj: JsonObject, fallbackUid: Int?): WiEntryDraft {
        val p = pickField(obj, "uid", "id")
        val uid = (p as? JsonPrimitive)?.intOrNullSafe() ?: fallbackUid
        return WiEntryDraft(
            uid = uid,
            comment = strField(obj, listOf("comment", "name", "title")),
            keys = stringListField(obj, listOf("key", "keys")),
            secondaryKeys = stringListField(obj, listOf("keysecondary", "secondary_keys", "secondaryKeys")),
            content = strField(obj, listOf("content", "entry", "text")),
            constant = boolField(obj, listOf("constant"), false),
            selective = boolField(obj, listOf("selective"), false),
            position = intField(obj, listOf("position"), 0).coerceIn(0, 7),
            order = intField(obj, listOf("order", "insertion_order"), 100),
            enabled = readEnabled(obj),
        )
    }

    private fun readEnabled(obj: JsonObject): Boolean {
        val enabled = (pickField(obj, "enabled") as? JsonPrimitive)?.booleanOrNull
        val disable = (pickField(obj, "disable") as? JsonPrimitive)?.booleanOrNull
        return enabled ?: (disable?.not()) ?: true
    }

    private fun parseDraft(obj: JsonObject, fallback: WiEntryDraft? = null): WiEntryDraft {
        val pUid = (obj["uid"] as? JsonPrimitive)?.intOrNullSafe() ?: fallback?.uid
        fun keysOf(vararg names: String, default: List<String>): List<String> {
            for (n in names) {
                val el = obj[n] ?: continue
                return when (el) {
                    is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it.isNotEmpty() }
                    is JsonPrimitive -> el.content.split(',', '，', '\n').map(String::trim).filter { it.isNotEmpty() }
                    else -> default
                }
            }
            return default
        }
        fun strOf(vararg names: String, default: String): String {
            for (n in names) {
                val el = obj[n] as? JsonPrimitive ?: continue
                el.contentOrNull?.let { return it }
            }
            return default
        }
        fun boolOf(name: String, default: Boolean): Boolean =
            (obj[name] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.content.toBooleanStrictOrNull() } ?: default
        fun intOf(names: List<String>, default: Int): Int {
            for (n in names) {
                val p = obj[n] as? JsonPrimitive ?: continue
                p.intOrNullSafe()?.let { return it }
            }
            return default
        }
        return WiEntryDraft(
            uid = pUid,
            comment = strOf("comment", "title", "name", default = fallback?.comment.orEmpty()),
            keys = keysOf("keys", "key", default = fallback?.keys.orEmpty()),
            secondaryKeys = keysOf("secondary_keys", "keysecondary", "secondaryKeys", default = fallback?.secondaryKeys.orEmpty()),
            content = strOf("content", "text", "entry", default = fallback?.content.orEmpty()),
            constant = boolOf("constant", fallback?.constant ?: false),
            selective = boolOf("selective", fallback?.selective ?: false),
            position = intOf(listOf("position"), fallback?.position ?: 0).coerceIn(0, 7),
            order = intOf(listOf("order", "insertion_order"), fallback?.order ?: 100),
            enabled = boolOf("enabled", fallback?.enabled ?: true),
        )
    }

    private fun looksLikeDraft(obj: JsonObject): Boolean =
        obj.containsKey("content") || obj.containsKey("keys") || obj.containsKey("key") || obj.containsKey("comment") || obj.containsKey("proposed") || obj.containsKey("draft")

    private fun parseRecommendationCard(
        obj: JsonObject,
        index: Int,
        existing: List<ExistingEntry>,
    ): WiRecommendationCard? {
        if (!looksLikeDraft(obj) && obj["proposed"] !is JsonObject && obj["draft"] !is JsonObject) return null
        if ((obj.containsKey("draft") && obj["draft"] !is JsonObject) || (obj.containsKey("proposed") && obj["proposed"] !is JsonObject)) return null
        val nested = (obj["proposed"] as? JsonObject) ?: (obj["draft"] as? JsonObject) ?: obj
        val actionRaw = listOf("action", "type", "mode").firstNotNullOfOrNull { (obj[it] as? JsonPrimitive)?.contentOrNull }
            ?.trim()?.uppercase()
        val targetUidRaw = listOf("target_uid", "targetUid").firstNotNullOfOrNull { obj[it] }?.let {
            (it as? JsonPrimitive)?.intOrNullSafe() ?: (it as? JsonPrimitive)?.content?.toIntOrNull()
        }
        val isUpdate = actionRaw == "UPDATE" || actionRaw == "MODIFY" || actionRaw == "REVISE" || targetUidRaw != null
        val action = if (isUpdate) WiRecommendAction.UPDATE else WiRecommendAction.ADD

        val matched: ExistingEntry? = if (action == WiRecommendAction.UPDATE) {
            val byUid = targetUidRaw?.let { tu -> existing.firstOrNull { it.draft.uid == tu } }
                ?: (nested["uid"] as? JsonPrimitive)?.intOrNullSafe()?.let { du -> existing.firstOrNull { it.draft.uid == du } }
            val commentHint = listOf("target_comment", "existing_comment", "original_comment", "match_comment")
                .firstNotNullOfOrNull { (obj[it] as? JsonPrimitive)?.contentOrNull }?.trim()
                ?: (obj["comment"] as? JsonPrimitive)?.contentOrNull?.trim()
            val byComment = commentHint?.takeIf { it.isNotBlank() }?.let { c ->
                existing.firstOrNull { it.draft.comment.trim().equals(c, ignoreCase = true) }
            }
            byUid ?: byComment
        } else null

        // UPDATE 匹配不到目标条目时降级为 ADD，避免用户批准后出现无法定位或误覆盖。
        val effectiveAction = if (action == WiRecommendAction.UPDATE && matched == null) WiRecommendAction.ADD else action
        val targetUid = if (effectiveAction == WiRecommendAction.UPDATE) matched?.draft?.uid else null
        val existingSnapshot = matched?.draft
        val baseFallback = existingSnapshot ?: WiEntryDraft(uid = null)
        val draft = if (nested === obj) {
            parseDraft(obj, baseFallback)
        } else {
            val merged = JsonObject(baseFallbackJsonFields(baseFallback) + nested)
            parseDraft(merged, baseFallback)
        }.copy(uid = targetUid)
        if (draft.comment.isBlank() && draft.content.isBlank() && draft.keys.isEmpty()) return null

        val rationale = listOf("rationale", "reason", "why").firstNotNullOfOrNull {
            (obj[it] as? JsonPrimitive)?.contentOrNull
        }?.trim().orEmpty()

        val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "wi-rec-${index + 1}-${absHash(draft.comment + draft.content)}"

        return WiRecommendationCard(
            id = id,
            action = effectiveAction,
            targetUid = targetUid,
            rationale = rationale,
            proposed = draft,
            existingSnapshot = existingSnapshot,
            diffs = computeDiffs(existingSnapshot, draft),
            selected = (obj["selected"] as? JsonPrimitive)?.booleanOrNull ?: true,
        )
    }

    private fun baseFallbackJsonFields(base: WiEntryDraft): Map<String, JsonElement> = mapOf(
        "comment" to JsonPrimitive(base.comment),
        "keys" to JsonArray(base.keys.map(::JsonPrimitive)),
        "secondary_keys" to JsonArray(base.secondaryKeys.map(::JsonPrimitive)),
        "content" to JsonPrimitive(base.content),
        "constant" to JsonPrimitive(base.constant),
        "selective" to JsonPrimitive(base.selective),
        "position" to JsonPrimitive(base.position),
        "order" to JsonPrimitive(base.order),
        "enabled" to JsonPrimitive(base.enabled),
    )

    private fun mergeDraftIntoEntry(original: JsonObject, draft: WiEntryDraft, uid: Int?): JsonObject {
        val rootMap = LinkedHashMap(original)
        val origExt = original["extensions"] as? JsonObject
        val extMap = origExt?.let { LinkedHashMap(it) }

        fun putRespectingLocation(primary: String, aliases: List<String>, value: JsonElement) {
            val extKey = (listOf(primary) + aliases).firstOrNull { extMap?.containsKey(it) == true }
            val rootKey = (listOf(primary) + aliases).firstOrNull { rootMap.containsKey(it) }
            when {
                extKey != null && extMap != null -> extMap[extKey] = value
                rootKey != null -> rootMap[rootKey] = value
                else -> rootMap[primary] = value
            }
        }

        putRespectingLocation("comment", listOf("name", "title"), JsonPrimitive(draft.comment))
        putRespectingLocation("key", listOf("keys"), JsonArray(draft.keys.map(::JsonPrimitive)))
        putRespectingLocation("keysecondary", listOf("secondary_keys", "secondaryKeys"), JsonArray(draft.secondaryKeys.map(::JsonPrimitive)))
        putRespectingLocation("content", listOf("entry", "text"), JsonPrimitive(draft.content))
        putRespectingLocation("constant", emptyList(), JsonPrimitive(draft.constant))
        putRespectingLocation("selective", emptyList(), JsonPrimitive(draft.selective))
        putRespectingLocation("position", emptyList(), JsonPrimitive(draft.position.coerceIn(0, 7)))
        putRespectingLocation("order", listOf("insertion_order"), JsonPrimitive(draft.order))
        putRespectingLocation("disable", emptyList(), JsonPrimitive(!draft.enabled))
        if (rootMap.containsKey("enabled") || extMap?.containsKey("enabled") == true) {
            putRespectingLocation("enabled", emptyList(), JsonPrimitive(draft.enabled))
        }
        if (uid != null && rootMap.containsKey("uid")) {
            rootMap["uid"] = JsonPrimitive(uid)
        }
        if (extMap != null) rootMap["extensions"] = JsonObject(extMap)
        return JsonObject(rootMap)
    }

    private fun buildNewEntry(uid: Int, draft: WiEntryDraft): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>(
            "uid" to JsonPrimitive(uid),
            "key" to JsonArray(draft.keys.map(::JsonPrimitive)),
            "keysecondary" to JsonArray(draft.secondaryKeys.map(::JsonPrimitive)),
            "comment" to JsonPrimitive(draft.comment),
            "content" to JsonPrimitive(draft.content),
            "constant" to JsonPrimitive(draft.constant),
            "selective" to JsonPrimitive(draft.selective),
            "selectiveLogic" to JsonPrimitive(0),
            "addMemo" to JsonPrimitive(true),
            "order" to JsonPrimitive(draft.order),
            "position" to JsonPrimitive(draft.position.coerceIn(0, 7)),
            "depth" to JsonPrimitive(4),
            "role" to JsonPrimitive(0),
            "disable" to JsonPrimitive(!draft.enabled),
            "probability" to JsonPrimitive(100),
            "useProbability" to JsonPrimitive(true),
            "extensions" to JsonObject(emptyMap()),
        ),
    )

    // ---------- JSON 容错解析（纯字符扫描，无 JVM 专属正则特性） ----------

    private fun parseLenientRoot(raw: String): JsonElement? {
        val cleaned = stripCodeFence(raw)
        runCatching { jsonLenient.parseToJsonElement(cleaned) }.getOrNull()?.let { return it }

        // 提取首个完整 [...] 或 {...} 平衡片段
        val start = cleaned.indexOfFirst { it == '[' || it == '{' }
        if (start >= 0) {
            val open = cleaned[start]
            val close = if (open == '[') ']' else '}'
            var depth = 0
            var inStr = false
            var escaped = false
            for (i in start until cleaned.length) {
                val ch = cleaned[i]
                if (inStr) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') inStr = false
                    continue
                }
                when (ch) {
                    '"' -> inStr = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) {
                            val slice = cleaned.substring(start, i + 1)
                            runCatching { jsonLenient.parseToJsonElement(slice) }.getOrNull()?.let { return it }
                            break
                        }
                    }
                }
            }
        }

        // 容错处理对象数组：逐个提取顶层平衡 {...} 对象并解析，跳过损坏项
        val items = ArrayList<JsonElement>()
        var depth = 0
        var objStart = -1
        var inStr = false
        var escaped = false
        for (i in cleaned.indices) {
            val ch = cleaned[i]
            if (inStr) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> {
                    if (depth == 0) objStart = i
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && objStart >= 0) {
                            val slice = cleaned.substring(objStart, i + 1)
                            runCatching { jsonLenient.parseToJsonElement(slice) }.getOrNull()
                                ?.let { if (it is JsonObject) items.add(it) }
                            objStart = -1
                        }
                    }
                }
            }
        }
        if (items.isNotEmpty()) return JsonArray(items)
        return null
    }

    private fun stripCodeFence(raw: String): String {
        val fence = "\u0060\u0060\u0060"
        var t = raw.trim()
        if (t.startsWith(fence)) {
            val firstNl = t.indexOf('\n')
            val lastFence = t.lastIndexOf(fence)
            if (firstNl > 0 && lastFence > firstNl) {
                t = t.substring(firstNl + 1, lastFence).trim()
            } else if (firstNl > 0) {
                t = t.substring(firstNl + 1).trim()
            }
        }
        return t.trim()
    }

    private fun parseRootOrNull(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun strField(obj: JsonObject, names: List<String>): String =
        names.firstNotNullOfOrNull { (pickField(obj, it) as? JsonPrimitive)?.contentOrNull }.orEmpty()

    private fun stringListField(obj: JsonObject, names: List<String>): List<String> {
        val el = pickField(obj, *names.toTypedArray()) ?: return emptyList()
        return when (el) {
            is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it.isNotEmpty() }
            is JsonPrimitive -> el.content.split(',', '，', '\n').map(String::trim).filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }

    private fun boolField(obj: JsonObject, names: List<String>, default: Boolean): Boolean =
        names.firstNotNullOfOrNull { n ->
            (pickField(obj, n) as? JsonPrimitive)?.let { it.booleanOrNull ?: it.content.toBooleanStrictOrNull() }
        } ?: default

    private fun intField(obj: JsonObject, names: List<String>, default: Int): Int =
        names.firstNotNullOfOrNull { n ->
            (pickField(obj, n) as? JsonPrimitive)?.intOrNullSafe()
        } ?: default

    private fun JsonPrimitive.intOrNullSafe(): Int? =
        contentOrNull?.toIntOrNull() ?: content.toDoubleOrNull()?.toInt()

    private fun absHash(text: String): Int {
        val h = text.hashCode()
        return if (h == Int.MIN_VALUE) 0 else kotlin.math.abs(h)
    }

    private fun boundedExcerpt(raw: String, maxChars: Int): String {
        val trimmed = raw.trim()
        if (trimmed.length <= maxChars) return trimmed
        val keep = (maxChars - 16).coerceAtLeast(1)
        return "[前文已截断]\n" + trimmed.takeLast(keep)
    }

    private fun encodePretty(obj: JsonObject): String = prettyJson.encodeToString(JsonObject.serializer(), obj)

    // ---------- 提示词构建 ----------

    private fun buildRecommendPrompt(
        worldbookName: String,
        entries: List<ExistingEntry>,
        excerpt: String,
        userFocus: String,
        limit: Int,
    ): String = buildString {
        appendLine("你是 SillyTavern 世界书（WorldInfo / Lorebook）整理助手。请根据给定剧情摘录，提出最多 $limit 条有价值的世界书条目建议。")
        appendLine("优先提炼重要人物、地点、势力、物品、规则与设定；避免重复已有条目，若已有条目信息明显过时或不完整可给出 UPDATE。")
        appendLine()
        appendLine("【世界书名称】$worldbookName")
        appendLine("【已有条目摘要】（uid | comment | keys | 正文摘要）")
        if (entries.isEmpty()) appendLine("（空世界书）")
        else entries.take(MAX_EXISTING_SUMMARY).forEach { e ->
            val d = e.draft
            val keyText = d.keys.take(8).joinToString("/")
            val snippet = d.content.replace('\n', ' ').take(160)
            appendLine("- uid=${d.uid ?: e.mapKey} | ${d.comment.take(80)} | $keyText | $snippet")
        }
        appendLine()
        if (userFocus.isNotBlank()) {
            appendLine("【用户重点关注】")
            appendLine(userFocus.take(1000))
            appendLine()
        }
        appendLine("【剧情摘录】")
        appendLine(excerpt)
        appendLine()
        appendLine("【输出格式要求】只输出一个 JSON 对象，不要输出任何解释或 Markdown 代码围栏，结构如下：")
        appendLine("{\"suggestions\":[")
        appendLine("  {\"action\":\"ADD\",\"rationale\":\"推荐理由\",\"draft\":{\"comment\":\"条目标题\",\"keys\":[\"主词1\",\"主词2\"],\"secondary_keys\":[],\"content\":\"条目正文（客观第三人称设定描述）\",\"constant\":false,\"selective\":false,\"position\":0,\"order\":100,\"enabled\":true}},")
        appendLine("  {\"action\":\"UPDATE\",\"target_uid\":0,\"rationale\":\"修订理由\",\"draft\":{\"comment\":\"标题\",\"keys\":[\"关键词\"],\"secondary_keys\":[],\"content\":\"修订后完整正文\",\"constant\":false,\"selective\":false,\"position\":0,\"order\":100,\"enabled\":true}}")
        appendLine("]}")
    }

    private fun buildRevisionPrompt(session: WiRevisionSession, feedback: String, excerpt: String): String = buildString {
        appendLine("你是世界书条目修订助手。请根据用户的修订意见，修改当前条目草稿并输出修订后的完整草稿 JSON。")
        appendLine("注意：只调整用户要求或相关内容，未提及的字段尽量保持原值；不要改变条目的 action 与目标。")
        appendLine()
        appendLine("【当前动作】${session.card.action.name}（targetUid=${session.card.targetUid ?: "无"}）")
        appendLine("【当前草稿 JSON】")
        appendLine(draftToJson(session.card.proposed))
        appendLine()
        if (session.history.isNotEmpty()) {
            appendLine("【最近修订历史】")
            session.history.takeLast(8).forEach { t ->
                val who = if (t.role == "user") "用户" else "助手"
                appendLine("$who：${t.message.take(600)}")
            }
            appendLine()
        }
        if (excerpt.isNotBlank()) {
            appendLine("【相关剧情背景（节选）】")
            appendLine(excerpt.take(4000))
            appendLine()
        }
        appendLine("【本轮用户修订意见】")
        appendLine(feedback)
        appendLine()
        appendLine("【输出格式要求】只输出一个 JSON 对象，不要输出解释或代码围栏：")
        appendLine("{\"draft\":{\"comment\":\"标题\",\"keys\":[\"关键词\"],\"secondary_keys\":[],\"content\":\"正文\",\"constant\":false,\"selective\":false,\"position\":0,\"order\":100,\"enabled\":true}}")
    }

    private fun draftToJson(d: WiEntryDraft): String {
        val obj = JsonObject(
            mapOf(
                "uid" to (d.uid?.let(::JsonPrimitive) ?: JsonNull),
                "comment" to JsonPrimitive(d.comment),
                "keys" to JsonArray(d.keys.map(::JsonPrimitive)),
                "secondary_keys" to JsonArray(d.secondaryKeys.map(::JsonPrimitive)),
                "content" to JsonPrimitive(d.content),
                "constant" to JsonPrimitive(d.constant),
                "selective" to JsonPrimitive(d.selective),
                "position" to JsonPrimitive(d.position),
                "order" to JsonPrimitive(d.order),
                "enabled" to JsonPrimitive(d.enabled),
            ),
        )
        return prettyJson.encodeToString(JsonObject.serializer(), obj)
    }

    private fun resolveSessionKey(scope: String): String =
        (sessionKeyOverride?.takeIf { it.isNotBlank() }?.plus(":$scope")) ?: (WI_RECOMMENDER_SESSION_PREFIX + scope)

    companion object {
        const val MAX_STORY_CHARS = 12_000
        const val MAX_SUGGESTIONS = 20
        const val MAX_EXISTING_SUMMARY = 80
        const val MAX_HISTORY_TURNS = 40

        private val json = Json { ignoreUnknownKeys = true }
        private val jsonLenient = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }
        private val prettyJson = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
        }
    }
}

/** 便捷执行器：复用 ModelConfigResolver 与 LlmClient，无独立密钥配置。 */
private suspend fun resolveAndCollect(
    resolver: ModelConfigResolver,
    llmClient: LlmClient,
    request: LlmRequest,
): DomainResult<String> {
    val sessionKey = WI_RECOMMENDER_SESSION_PREFIX + "current"
    val plan = when (val resolved = resolver.resolvePlan(PlanResolveRequest(sessionKey = sessionKey))) {
        is DomainResult.Err -> return resolved
        is DomainResult.Ok -> resolved.value
    }
    if (plan.status != PlanStatus.READY || plan.targets.isEmpty()) {
        return DomainResult.Err(
            DomainError.AuthOrConfig(
                "wi_plan_" + plan.status.name.lowercase(),
                plan.diagnosticMessage ?: "当前没有可用的模型配置（${plan.status.name.lowercase()}），请先在设置中配置模型池。",
            ),
        )
    }
    val output = StringBuilder()
    var failure: DomainError? = null
    try {
        llmClient.stream(plan, request).collect { event ->
            when (event) {
                is LlmStreamEvent.TextDelta -> output.append(event.text)
                is LlmStreamEvent.Failed -> failure = event.error
                else -> Unit
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        return DomainResult.Err(
            DomainError.LlmFailure(
                llmCode = LlmErrorCode.PROVIDER_ERROR,
                message = t.message ?: "世界书推荐模型调用失败",
                retryable = false,
                allowCredentialFailover = false,
            ),
        )
    }
    failure?.let { return DomainResult.Err(it) }
    return DomainResult.Ok(output.toString())
}
