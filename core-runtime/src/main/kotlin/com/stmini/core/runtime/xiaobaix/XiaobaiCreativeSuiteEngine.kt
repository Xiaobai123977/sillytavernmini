package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.CreativeInjectionPreview
import com.stmini.core.model.CreativeMessageExcerpt
import com.stmini.core.model.DomainResult
import com.stmini.core.model.EnaPlanSnapshot
import com.stmini.core.model.EnaPlannerConfig
import com.stmini.core.model.EnaPlannerStyle
import com.stmini.core.model.SecondaryTextApiBinding
import com.stmini.core.model.SecondaryTextApiPurpose
import com.stmini.core.model.StoryActStatus
import com.stmini.core.model.StoryOutlineAct
import com.stmini.core.model.StoryOutlineDocument
import com.stmini.core.model.XiaobaiCreativeState
import com.stmini.core.model.XiaobaiCreativeStorePort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

/**
 * Batch 11 · P3-05 小白X 剧情创作套件纯 JVM 引擎。
 * 无 Android / java.io.File / java.nio.file 依赖；上下文清洗采用 ICU4C 安全的线性扫描，
 * 不使用任何正则表达式（AndroidIcuRegexGuardTest 合规）。
 */

/** 确定性上下文过滤器：线性扫描剥离 HTML/代码围栏，按楼层窗口与字符预算裁剪。 */
object CreativeContextFilter {

    /** 返回清洗拼接后的上下文文本；不修改输入。 */
    fun filterMessages(
        messages: List<CreativeMessageExcerpt>,
        windowFloors: Int,
        ignoreHidden: Boolean,
        stripHtml: Boolean,
        maxChars: Int,
    ): String {
        val effectiveFloors = windowFloors.coerceAtLeast(0)
        val visible = messages
            .filter { !ignoreHidden || !it.hidden }
            .filter { it.content.isNotBlank() }
        val windowed = if (effectiveFloors == 0) visible else visible.takeLast(effectiveFloors)
        val budget = maxChars.coerceAtLeast(0)
        val builder = StringBuilder()
        for (message in windowed) {
            val body = compressBlankLines(if (stripHtml) stripHtmlAndFences(message.content) else message.content)
            if (body.isBlank()) continue
            val piece = "[${message.role}] $body"
            if (builder.isNotEmpty()) {
                if (builder.length + 1 + piece.length > budget) break
                builder.append('\n')
            } else if (piece.length > budget) {
                break
            }
            builder.append(piece)
            if (builder.length >= budget) break
        }
        if (builder.length > budget) builder.setLength(budget)
        return builder.toString()
    }

    /** 线性状态机剥离 <script>/<style>/<div>/代码围栏与其余标签，绝不回溯。 */
    fun stripHtmlAndFences(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        val n = raw.length
        var inFence = false
        var fenceMarker = ""
        while (i < n) {
            // 代码围栏检测（行首三反引号或 ~~~）。
            val lineStart = i == 0 || raw[i - 1] == '\n'
            if (lineStart) {
                val marker = fenceMarkerAt(raw, i)
                if (marker != null) {
                    if (!inFence) {
                        inFence = true
                        fenceMarker = marker
                    } else if (marker.startsWith(fenceMarker)) {
                        inFence = false
                        fenceMarker = ""
                    }
                    i = skipToLineEnd(raw, i)
                    continue
                }
            }
            if (inFence) {
                // 围栏内容整体丢弃。
                i = skipToLineEnd(raw, i)
                continue
            }
            if (raw[i] == '<') {
                val tag = htmlBlockTagAt(raw, i)
                if (tag != null) {
                    // 跳过整个块级元素（含嵌套，深度计数，线性前进）。
                    i = skipHtmlBlock(raw, i, tag)
                    continue
                }
                val close = raw.indexOf('>', i)
                if (close >= 0) {
                    i = close + 1 // 丢弃行内标签本体，保留文本。
                } else {
                    i = n
                }
                continue
            }
            out.append(raw[i])
            i++
        }
        return out.toString().trim()
    }

    private fun fenceMarkerAt(raw: String, at: Int): String? {
        if (at >= raw.length || (raw[at] != '`' && raw[at] != '~')) return null
        val ch = raw[at]
        var j = at
        while (j < raw.length && raw[j] == ch) j++
        val len = j - at
        if (len < 3) return null
        return raw.substring(at, j)
    }

    private fun htmlBlockTagAt(raw: String, at: Int): String? {
        val lower = raw.substring(at, minOf(raw.length, at + 10)).lowercase()
        for (name in listOf("script", "style", "div")) {
            val token = "<" + name
            if (lower.startsWith(token)) {
                val next = raw.getOrNull(at + token.length)
                if (next == null || next == '>' || next == ' ' || next == '\t' || next == '\r' || next == '\n' || next == '/') return name
            }
        }
        if (lower.startsWith("<!--")) return "!--"
        return null
    }

    /** 跳过整块 HTML（线性，深度计数处理嵌套 div）。 */
    private fun skipHtmlBlock(raw: String, start: Int, tag: String): Int {
        if (tag == "!--") {
            val end = raw.indexOf("-->", start)
            return if (end >= 0) end + 3 else raw.length
        }
        var depth = 1
        var i = start + 1 + tag.length
        val n = raw.length
        while (i < n && depth > 0) {
            if (raw[i] == '<') {
                if (matchesOpen(raw, i, tag)) {
                    val close = raw.indexOf('>', i)
                    if (close < 0) return n
                    val selfClosed = close > i && raw[close - 1] == '/'
                    if (!selfClosed) depth++
                    i = close + 1
                } else if (matchesClose(raw, i, tag)) {
                    depth--
                    val close = raw.indexOf('>', i)
                    if (close < 0) return n
                    i = close + 1
                } else {
                    i++
                }
            } else {
                i++
            }
        }
        return i
    }

    private fun matchesOpen(raw: String, at: Int, tag: String): Boolean {
        if (at + 1 + tag.length > raw.length) return false
        if (raw[at + 1] == '/' || raw[at + 1] == '!') return false
        for (k in tag.indices) {
            if (raw[at + 1 + k].lowercaseChar() != tag[k]) return false
        }
        val next = raw.getOrNull(at + 1 + tag.length)
        return next == null || next == '>' || next == ' ' || next == '\t' || next == '\r' || next == '\n'
    }

    private fun matchesClose(raw: String, at: Int, tag: String): Boolean {
        if (at + 2 + tag.length > raw.length) return false
        if (raw[at + 1] != '/') return false
        for (k in tag.indices) {
            if (raw[at + 2 + k].lowercaseChar() != tag[k]) return false
        }
        return raw[at + 2 + tag.length] == '>'
    }

    private fun skipToLineEnd(raw: String, i: Int): Int {
        val nl = raw.indexOf('\n', i)
        return if (nl >= 0) nl + 1 else raw.length
    }

    private fun compressBlankLines(text: String): String {
        val out = StringBuilder(text.length)
        var blank = 0
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                if (++blank > 1 && out.isNotEmpty()) out.append('\n')
            } else {
                blank = 0
                out.append(trimmed).append('\n')
            }
        }
        return out.toString().trimEnd()
    }
}

/** 小白X 剧情创作套件无状态引擎：绑定路由、提示词构造与宽松解析。 */
object XiaobaiCreativeSuiteEngine {

    // ---------- 副文本 API 绑定路由 ----------

    fun resolveSecondaryBinding(state: XiaobaiCreativeState, purpose: SecondaryTextApiPurpose): SecondaryTextApiBinding =
        state.secondaryApiPresets.purposeOverrides[purpose] ?: state.secondaryApiPresets.defaultBinding

    // ---------- 小白板大纲 ----------

    fun buildOutlinePrompt(
        premise: String,
        existingOutline: StoryOutlineDocument?,
        filteredContext: String,
        userDirection: String,
    ): Pair<String, String> {
        val systemPrompt = "你是专业的剧情大纲编剧。基于给定材料输出结构化剧情大纲。" +
            "严格按以下 JSON 数组格式输出，不要输出多余说明：" +
            "[{\"act\": 1, \"title\": \"幕标题\", \"summary\": \"本幕梗概\", \"beats\": [\"关键节拍1\", \"关键节拍2\"]}]"
        val user = buildString {
            if (premise.isNotBlank()) {
                appendLine("【故事前提】")
                appendLine(premise.trim())
                appendLine()
            }
            val existing = existingOutline?.acts.orEmpty()
            if (existing.isNotEmpty()) {
                appendLine("【既有大纲（请在此基础上续写或修订）】")
                existing.forEach { act ->
                    appendLine("${act.actNumber}. ${act.title}（${act.status.labelZh}）：${act.summary}")
                }
                appendLine()
            }
            if (filteredContext.isNotBlank()) {
                appendLine("【近期对话上下文】")
                appendLine(filteredContext)
                appendLine()
            }
            if (userDirection.isNotBlank()) {
                appendLine("【用户要求】")
                appendLine(userDirection.trim())
                appendLine()
            }
            append("请输出完整的大纲 JSON 数组。")
        }
        return systemPrompt to user
    }

    /** 宽松解析：优先 JSON 数组，其次逐行编号列表；失败时返回空列表（绝不抛异常）。 */
    fun parseOutlineActs(rawResponse: String, existingActs: List<StoryOutlineAct>): List<StoryOutlineAct> {
        val raw = rawResponse.trim()
        if (raw.isEmpty()) return emptyList()
        val parsed = mutableListOf<StoryOutlineAct>()
        val jsonActs = tryParseJsonActs(raw)
        if (jsonActs != null) {
            parsed += jsonActs
        } else {
            parsed += parseNumberedActs(raw)
        }
        if (parsed.isEmpty()) return emptyList()
        // 解析结果按 actNumber 覆盖同号既有幕，其余保留。
        val byNumber = parsed.associateBy { it.actNumber }
        val kept = existingActs.filter { it.actNumber !in byNumber || it.actNumber == 0 }
        return (kept + parsed).sortedBy { it.actNumber }
    }

    private fun tryParseJsonActs(raw: String): List<StoryOutlineAct>? {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching {
            val element = Json.parseToJsonElement(raw.substring(start, end + 1))
            val array = element as? JsonArray ?: return null
            array.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                fun str(key: String): String? = (obj[key] as? JsonPrimitive)?.contentOrNull
                val title = str("title") ?: return@mapNotNull null
                val beats = (obj["beats"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                StoryOutlineAct(
                    id = newActId(),
                    actNumber = str("act")?.trim()?.toIntOrNull() ?: str("actNumber")?.trim()?.toIntOrNull() ?: 0,
                    title = title.trim(),
                    summary = str("summary").orEmpty(),
                    keyBeats = beats,
                )
            }.filter { it.title.isNotBlank() }
        }.getOrNull()
    }

    private fun parseNumberedActs(raw: String): List<StoryOutlineAct> {
        val acts = mutableListOf<StoryOutlineAct>()
        var current: StoryOutlineAct? = null
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val number = leadingNumber(trimmed)
            if (number != null) {
                current?.let { acts += it }
                current = StoryOutlineAct(
                    id = newActId(),
                    actNumber = number,
                    title = trimmed.dropWhile { it.isDigit() || it == '.' || it == '、' || it == ' ' || it == ':' || it == '：' }.trim(),
                    summary = "",
                )
            } else {
                val c = current
                if (c != null) {
                    current = if (c.summary.isEmpty()) c.copy(summary = trimmed) else c.copy(keyBeats = c.keyBeats + trimmed)
                }
            }
        }
        current?.let { acts += it }
        return acts.filter { it.title.isNotBlank() || it.summary.isNotBlank() }
    }

    private fun leadingNumber(line: String): Int? {
        val digits = line.takeWhile { it.isDigit() }
        if (digits.isEmpty()) return null
        val after = line.getOrNull(digits.length) ?: return null
        return if (after == '.' || after == '、' || after == '：' || after == ':' || after == ' ') digits.toIntOrNull() else null
    }

    fun newActId(): String = "act-" + UUID.randomUUID().toString().replace("-", "").take(12)

    // ---------- Ena 剧情规划器 ----------

    fun buildEnaPlannerPrompt(
        config: EnaPlannerConfig,
        outlineDoc: StoryOutlineDocument?,
        filteredContext: String,
        nextBeatHint: String,
    ): Pair<String, String> {
        val styleDirective = when (config.style) {
            EnaPlannerStyle.CUSTOM -> config.customDirective.ifBlank { "自由发挥，保持人物一致" }
            else -> config.style.directive
        }
        val systemPrompt = "你是 Ena 剧情规划器，负责为本轮对话生成剧情推进规划。" +
            "风格指令：$styleDirective。" +
            "输出格式严格为：" +
            "第一行 PLAN: <一段完整规划文本>；随后逐行输出 CONFLICT: / FORESHADOW: / CHARACTER: 条目（可为多行，可省略）。"
        val user = buildString {
            val acts = outlineDoc?.acts.orEmpty()
            if (outlineDoc != null && acts.isNotEmpty()) {
                appendLine("【当前大纲】")
                acts.forEach { act ->
                    appendLine("${act.actNumber}. ${act.title}（${act.status.labelZh}）：${act.summary}")
                }
                appendLine()
            }
            if (filteredContext.isNotBlank()) {
                appendLine("【近期对话上下文】")
                appendLine(filteredContext)
                appendLine()
            }
            if (nextBeatHint.isNotBlank()) {
                appendLine("【下一节拍提示】")
                appendLine(nextBeatHint.trim())
                appendLine()
            }
            append("请输出本轮剧情规划。")
        }
        return systemPrompt to user
    }

    /** 宽松解析 PLAN/CONFLICT/FORESHADOW/CHARACTER 行；无标记时整体作为 planText。 */
    fun parseEnaPlan(chatId: String, rawResponse: String, nowEpochMs: Long): EnaPlanSnapshot {
        val planLines = mutableListOf<String>()
        val conflicts = mutableListOf<String>()
        val foreshadows = mutableListOf<String>()
        val characters = mutableListOf<String>()
        for (line in rawResponse.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val upper = trimmed.uppercase()
            when {
                upper.startsWith("PLAN:") -> planLines += trimmed.substring(5).trim()
                upper.startsWith("CONFLICT:") -> trimmed.substring(9).trim().takeIf { it.isNotEmpty() }?.let { conflicts += it }
                upper.startsWith("FORESHADOW:") -> trimmed.substring(11).trim().takeIf { it.isNotEmpty() }?.let { foreshadows += it }
                upper.startsWith("CHARACTER:") -> trimmed.substring(10).trim().takeIf { it.isNotEmpty() }?.let { characters += it }
                planLines.isNotEmpty() -> planLines += trimmed // PLAN 段后续自由文本
            }
        }
        val planText = planLines.filter { it.isNotEmpty() }.joinToString("\n").ifBlank { rawResponse.trim() }
        return EnaPlanSnapshot(
            chatId = chatId,
            planText = planText.take(MAX_PLAN_CHARS),
            conflictPoints = conflicts.take(MAX_LIST_ITEMS),
            foreshadowHooks = foreshadows.take(MAX_LIST_ITEMS),
            characterDirectives = characters.take(MAX_LIST_ITEMS),
            activeForInjection = false,
            generatedAtEpochMs = nowEpochMs,
        )
    }

    // ---------- 注入预览（单一接线点） ----------

    fun buildOutlineInjectionBlock(doc: StoryOutlineDocument): String = buildString {
        appendLine("<story_outline depth=${doc.injectDepth}>")
        if (doc.premise.isNotBlank()) appendLine("前提：${doc.premise.trim()}")
        doc.acts.forEach { act ->
            appendLine("${act.actNumber}. ${act.title}【${act.status.labelZh}】${if (act.summary.isBlank()) "" else "：${act.summary}"}")
            act.keyBeats.forEach { beat -> appendLine("  - $beat") }
        }
        append("</story_outline>")
    }

    fun buildEnaInjectionBlock(plan: EnaPlanSnapshot): String = buildString {
        appendLine("<ena_plan>")
        appendLine(plan.planText)
        if (plan.conflictPoints.isNotEmpty()) {
            appendLine("冲突点：")
            plan.conflictPoints.forEach { appendLine("- $it") }
        }
        if (plan.foreshadowHooks.isNotEmpty()) {
            appendLine("伏笔：")
            plan.foreshadowHooks.forEach { appendLine("- $it") }
        }
        if (plan.characterDirectives.isNotEmpty()) {
            appendLine("角色指令：")
            plan.characterDirectives.forEach { appendLine("- $it") }
        }
        append("</ena_plan>")
    }

    fun buildCombinedInjectionPreview(chatId: String, state: XiaobaiCreativeState): CreativeInjectionPreview {
        val outline = state.outlinesByChat[chatId]
        val plan = state.enaPlansByChat[chatId]
        val hasOutline = outline?.enabled == true && outline.acts.isNotEmpty()
        val hasEna = plan?.activeForInjection == true && plan.planText.isNotBlank()
        val outlineBlock = if (hasOutline) buildOutlineInjectionBlock(outline!!) else ""
        val enaBlock = if (hasEna) buildEnaInjectionBlock(plan!!) else ""
        val combined = listOf(outlineBlock, enaBlock).filter { it.isNotBlank() }.joinToString("\n\n")
        return CreativeInjectionPreview(
            chatId = chatId,
            outlineBlock = outlineBlock,
            enaBlock = enaBlock,
            combinedPrompt = combined,
            hasActiveOutline = hasOutline,
            hasActiveEnaPlan = hasEna,
        )
    }

    private const val MAX_PLAN_CHARS = 8000
    private const val MAX_LIST_ITEMS = 20
}

/**
 * 有状态服务：StateFlow 状态、CRUD、生成调用与自动消费。
 * llmInvoker 由宿主绑定到既有 AI 池（无重复 API Key 孤岛），store 为单键可恢复存储。
 */
class XiaobaiCreativeSuiteService(
    private val store: XiaobaiCreativeStorePort,
    private val clock: () -> Long,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(XiaobaiCreativeState())

    val state: StateFlow<XiaobaiCreativeState> = _state.asStateFlow()

    /** 启动/备份恢复后调用：从存储加载。 */
    suspend fun restore() {
        mutex.withLock { _state.value = store.load() }
    }

    private suspend fun mutate(transform: (XiaobaiCreativeState) -> XiaobaiCreativeState) {
        mutex.withLock {
            val next = transform(_state.value)
            store.save(next)
            _state.value = next
        }
    }

    // ---------- 副文本 API 预设 ----------

    suspend fun setDefaultBinding(binding: SecondaryTextApiBinding) =
        mutate { it.copy(secondaryApiPresets = it.secondaryApiPresets.copy(defaultBinding = binding)) }

    suspend fun setPurposeBinding(purpose: SecondaryTextApiPurpose, binding: SecondaryTextApiBinding) {
        if (!binding.hasTarget) {
            mutate { it.copy(secondaryApiPresets = it.secondaryApiPresets.copy(purposeOverrides = it.secondaryApiPresets.purposeOverrides - purpose)) }
        } else {
            mutate { it.copy(secondaryApiPresets = it.secondaryApiPresets.copy(purposeOverrides = it.secondaryApiPresets.purposeOverrides + (purpose to binding))) }
        }
    }

    suspend fun clearPurposeBinding(purpose: SecondaryTextApiPurpose) =
        mutate { it.copy(secondaryApiPresets = it.secondaryApiPresets.copy(purposeOverrides = it.secondaryApiPresets.purposeOverrides - purpose)) }

    fun resolveBinding(purpose: SecondaryTextApiPurpose): SecondaryTextApiBinding =
        XiaobaiCreativeSuiteEngine.resolveSecondaryBinding(_state.value, purpose)

    // ---------- 小白板大纲 ----------

    fun outlineOf(chatId: String): StoryOutlineDocument? = _state.value.outlinesByChat[chatId]

    suspend fun saveOutline(doc: StoryOutlineDocument) = mutate { current ->
        current.copy(outlinesByChat = current.outlinesByChat + (doc.chatId to doc.copy(updatedAtEpochMs = clock())))
    }

    suspend fun setOutlinePremise(chatId: String, premise: String) = mutate { current ->
        val doc = current.outlinesByChat[chatId] ?: StoryOutlineDocument(chatId = chatId)
        current.copy(outlinesByChat = current.outlinesByChat + (chatId to doc.copy(premise = premise, updatedAtEpochMs = clock())))
    }

    suspend fun addAct(chatId: String, title: String, summary: String, keyBeats: List<String> = emptyList()) = mutate { current ->
        val doc = current.outlinesByChat[chatId] ?: StoryOutlineDocument(chatId = chatId)
        val nextNumber = (doc.acts.maxOfOrNull { it.actNumber } ?: 0) + 1
        val act = StoryOutlineAct(id = XiaobaiCreativeSuiteEngine.newActId(), actNumber = nextNumber, title = title, summary = summary, keyBeats = keyBeats)
        current.copy(outlinesByChat = current.outlinesByChat + (chatId to doc.copy(acts = doc.acts + act, updatedAtEpochMs = clock())))
    }

    suspend fun updateAct(chatId: String, act: StoryOutlineAct) = mutate { current ->
        val doc = current.outlinesByChat[chatId] ?: return@mutate current
        current.copy(outlinesByChat = current.outlinesByChat + (chatId to doc.copy(
            acts = doc.acts.map { if (it.id == act.id) act else it },
            updatedAtEpochMs = clock(),
        )))
    }

    suspend fun deleteAct(chatId: String, actId: String) = mutate { current ->
        val doc = current.outlinesByChat[chatId] ?: return@mutate current
        current.copy(outlinesByChat = current.outlinesByChat + (chatId to doc.copy(
            acts = doc.acts.filterNot { it.id == actId },
            updatedAtEpochMs = clock(),
        )))
    }

    suspend fun setActStatus(chatId: String, actId: String, status: StoryActStatus) = mutate { current ->
        val doc = current.outlinesByChat[chatId] ?: return@mutate current
        current.copy(outlinesByChat = current.outlinesByChat + (chatId to doc.copy(
            acts = doc.acts.map { if (it.id == actId) it.copy(status = status) else it },
            updatedAtEpochMs = clock(),
        )))
    }

    suspend fun setOutlineEnabled(chatId: String, enabled: Boolean) = mutate { current ->
        val doc = current.outlinesByChat[chatId] ?: return@mutate current
        current.copy(outlinesByChat = current.outlinesByChat + (chatId to doc.copy(enabled = enabled, updatedAtEpochMs = clock())))
    }

    suspend fun setOutlineInjectDepth(chatId: String, depth: Int) = mutate { current ->
        val doc = current.outlinesByChat[chatId] ?: return@mutate current
        current.copy(outlinesByChat = current.outlinesByChat + (chatId to doc.copy(injectDepth = depth.coerceIn(0, 8), updatedAtEpochMs = clock())))
    }

    suspend fun deleteOutline(chatId: String) = mutate { current ->
        current.copy(outlinesByChat = current.outlinesByChat - chatId)
    }

    // ---------- Ena 规划器 ----------

    suspend fun setEnaConfig(transform: (EnaPlannerConfig) -> EnaPlannerConfig) =
        mutate { it.copy(enaConfig = transform(it.enaConfig)) }

    fun enaPlanOf(chatId: String): EnaPlanSnapshot? = _state.value.enaPlansByChat[chatId]

    suspend fun setEnaPlanActive(chatId: String, active: Boolean) = mutate { current ->
        val plan = current.enaPlansByChat[chatId] ?: return@mutate current
        current.copy(enaPlansByChat = current.enaPlansByChat + (chatId to plan.copy(activeForInjection = active)))
    }

    suspend fun updateEnaPlanText(chatId: String, planText: String) = mutate { current ->
        val plan = current.enaPlansByChat[chatId] ?: return@mutate current
        current.copy(enaPlansByChat = current.enaPlansByChat + (chatId to plan.copy(planText = planText)))
    }

    suspend fun clearEnaPlan(chatId: String) = mutate { current ->
        current.copy(enaPlansByChat = current.enaPlansByChat - chatId)
    }

    /** 每轮生成后自动消费：清除本轮快照（autoConsumeAfterTurn 开启时）。 */
    suspend fun consumeEnaPlanAfterTurn(chatId: String) {
        val cfg = _state.value.enaConfig
        if (!cfg.autoConsumeAfterTurn) return
        clearEnaPlan(chatId)
    }

    /** 注入预览：协调者接线 ChatFacadeImpl 的唯一入口。 */
    fun injectionPreview(chatId: String): CreativeInjectionPreview =
        XiaobaiCreativeSuiteEngine.buildCombinedInjectionPreview(chatId, _state.value)

    // ---------- 生成 ----------

    /**
     * AI 生成/续写大纲。llmInvoker 由宿主绑定到既有 AI 池。
     * 解析失败返回 Validation 错误；不抛异常、不吞取消。
     */
    suspend fun generateOutline(
        chatId: String,
        userDirection: String,
        filteredContext: String,
        llmInvoker: suspend (systemPrompt: String, userPrompt: String, binding: SecondaryTextApiBinding) -> DomainResult<String>,
    ): DomainResult<List<StoryOutlineAct>> {
        val snapshot = _state.value
        val binding = XiaobaiCreativeSuiteEngine.resolveSecondaryBinding(snapshot, SecondaryTextApiPurpose.STORY_OUTLINE)
        val doc = snapshot.outlinesByChat[chatId]
        val (systemPrompt, userPrompt) = XiaobaiCreativeSuiteEngine.buildOutlinePrompt(doc?.premise.orEmpty(), doc, filteredContext, userDirection)
        return when (val raw = llmInvoker(systemPrompt, userPrompt, binding)) {
            is DomainResult.Err -> raw
            is DomainResult.Ok -> {
                val acts = XiaobaiCreativeSuiteEngine.parseOutlineActs(raw.value, doc?.acts.orEmpty())
                if (acts.isEmpty()) {
                    DomainResult.Err(com.stmini.core.model.DomainError.Validation("xiaobaix_outline_parse", "AI 返回内容未能解析出任何大纲幕，请重试或调整提示。"))
                } else {
                    saveOutline((doc ?: StoryOutlineDocument(chatId = chatId)).copy(acts = acts, updatedAtEpochMs = clock()))
                    DomainResult.Ok(acts)
                }
            }
        }
    }

    suspend fun generateEnaPlan(
        chatId: String,
        filteredContext: String,
        nextBeatHint: String,
        outlineDoc: StoryOutlineDocument?,
        llmInvoker: suspend (systemPrompt: String, userPrompt: String, binding: SecondaryTextApiBinding) -> DomainResult<String>,
    ): DomainResult<EnaPlanSnapshot> {
        val snapshot = _state.value
        val binding = XiaobaiCreativeSuiteEngine.resolveSecondaryBinding(snapshot, SecondaryTextApiPurpose.ENA_PLANNER)
        val (systemPrompt, userPrompt) = XiaobaiCreativeSuiteEngine.buildEnaPlannerPrompt(snapshot.enaConfig, outlineDoc, filteredContext, nextBeatHint)
        return when (val raw = llmInvoker(systemPrompt, userPrompt, binding)) {
            is DomainResult.Err -> raw
            is DomainResult.Ok -> {
                if (raw.value.isBlank()) {
                    DomainResult.Err(com.stmini.core.model.DomainError.Validation("xiaobaix_ena_parse", "AI 返回为空，请重试。"))
                } else {
                    val plan = XiaobaiCreativeSuiteEngine.parseEnaPlan(chatId, raw.value, clock())
                    mutate { it.copy(enaPlansByChat = it.enaPlansByChat + (chatId to plan)) }
                    DomainResult.Ok(plan)
                }
            }
        }
    }
}
