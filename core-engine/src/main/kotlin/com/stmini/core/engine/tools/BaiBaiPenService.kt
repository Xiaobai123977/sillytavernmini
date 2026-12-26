package com.stmini.core.engine.tools

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmClient
import com.stmini.core.model.LlmErrorCode
import com.stmini.core.model.LlmMessage
import com.stmini.core.model.LlmRequest
import com.stmini.core.model.LlmStreamEvent
import com.stmini.core.model.ModelConfigResolver
import com.stmini.core.model.PenDiffKind
import com.stmini.core.model.PenDiffSegment
import com.stmini.core.model.PenRewriteRequest
import com.stmini.core.model.PenRewriteResult
import com.stmini.core.model.PenSelectionRange
import com.stmini.core.model.PlanResolveRequest
import com.stmini.core.model.PlanStatus
import com.stmini.core.model.SamplingConfig
import kotlinx.coroutines.CancellationException

/** 柏宝砚统一会话键前缀。 */
const val PEN_SESSION_PREFIX = "baibai-pen:"

/**
 * 柏宝砚（BaiBai Pen）：AI 局部批注改写引擎。纯 JVM。
 *
 * 核心保证：
 * - 无损替换：[applyReplacement] 保证选区外每个字符逐字节保留；
 * - 有界上下文：只送出选区前后 contextRadiusChars 字符；
 * - 干净输出：[sanitizeRewriteOutput] 剥离围栏代码块/包裹引号/<rewrite> 标签。
 *
 * executor 为 suspend (LlmRequest) -> DomainResult<String>：生产环境由容器
 * 基于 LlmClient + ModelConfigResolver 组装（复用统一模型池与密钥管理，无平行烟囱）；
 * 单元测试可直接注入桩 lambda。
 */
class BaiBaiPenService(
    private val executor: suspend (LlmRequest) -> DomainResult<String>,
) {

    /**
     * 便捷构造：由 GenerationPlan 解析器与流式 LlmClient 组装执行器。
     * 生产容器直接传 resolver/llmClient；sessionKey 使用 PEN_SESSION_PREFIX + chatId。
     */
    constructor(
        resolver: ModelConfigResolver,
        llmClient: LlmClient,
    ) : this({ request -> resolveAndCollect(resolver, llmClient, request) })

    suspend fun rewrite(request: PenRewriteRequest): DomainResult<PenRewriteResult> {
        val fullText = request.fullText
        if (!request.selection.isValidFor(fullText.length)) {
            return DomainResult.Err(
                DomainError.Validation(
                    "pen_invalid_selection",
                    "选区越界：需要 0 <= " + request.selection.startIndex + " < " + request.selection.endIndex + " <= " + fullText.length,
                ),
            )
        }
        val instruction = request.instruction.trim()
        if (instruction.isEmpty()) {
            return DomainResult.Err(DomainError.Validation("pen_empty_instruction", "批注指令不能为空"))
        }

        val selection = request.selection
        val radius = request.contextRadiusChars.coerceAtLeast(0)
        val beforeStart = (selection.startIndex - radius).coerceAtLeast(0)
        val afterEnd = (selection.endIndex + radius).coerceAtMost(fullText.length)
        val before = fullText.substring(beforeStart, selection.startIndex)
        val selected = fullText.substring(selection.startIndex, selection.endIndex)
        val after = fullText.substring(selection.endIndex, afterEnd)

        val prompt = buildPrompt(before, selected, after, instruction, beforeStart > 0, afterEnd < fullText.length)
        val llmRequest = LlmRequest.of(
            sessionKey = PEN_SESSION_PREFIX + request.chatId,
            messages = listOf(LlmMessage(role = "user", content = prompt)),
            samplingOverride = SamplingConfig.of(temperature = 0.7),
            stream = false,
        )
        val raw = when (val result = executor(llmRequest)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val rewritten = sanitizeRewriteOutput(raw)
        if (rewritten.isEmpty()) {
            return DomainResult.Err(
                DomainError.LlmFailure(
                    llmCode = LlmErrorCode.INVALID_RESPONSE_FORMAT,
                    message = "模型返回了空改写结果",
                    retryable = true,
                    allowCredentialFailover = false,
                ),
            )
        }
        val updated = applyReplacement(fullText, selection, rewritten)
        return DomainResult.Ok(
            PenRewriteResult(
                originalSelection = selection,
                rewrittenSelection = PenSelectionRange(selection.startIndex, selection.startIndex + rewritten.length),
                updatedFullText = updated,
                diffSegments = computeDiff(selected, rewritten),
            ),
        )
    }

    /** 无损精确替换：选区 [startIndex, endIndex) 之外的每个字符逐字节保留。 */
    fun applyReplacement(fullText: String, selection: PenSelectionRange, replacement: String): String {
        require(selection.isValidFor(fullText.length)) { "Invalid selection for fullText" }
        val sb = StringBuilder(fullText.length - selection.length + replacement.length)
        sb.append(fullText, 0, selection.startIndex)
        sb.append(replacement)
        sb.append(fullText, selection.endIndex, fullText.length)
        return sb.toString()
    }

    /** 剥离围栏代码块、包裹引号与 rewrite 标签。 */
    fun sanitizeRewriteOutput(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        val openTag = "<rewrite>"
        val closeTag = "</rewrite>"
        val openIdx = text.indexOf(openTag)
        val closeIdx = text.lastIndexOf(closeTag)
        if (openIdx >= 0 && closeIdx > openIdx) {
            text = text.substring(openIdx + openTag.length, closeIdx).trim()
        } else if (openIdx >= 0 || closeIdx >= 0) {
            text = text.replace(openTag, "").replace(closeTag, "").trim()
        }
        val fence = "\u0060\u0060\u0060"
        if (text.startsWith(fence)) {
            val firstNewline = text.indexOf('\n')
            val closingFence = text.lastIndexOf(fence)
            if (closingFence >= fence.length && closingFence == text.length - fence.length && firstNewline in fence.length until closingFence) {
                text = text.substring(firstNewline + 1, closingFence).trim()
            } else if (firstNewline >= 0) {
                text = text.substring(firstNewline + 1).trim()
            }
        }
        return stripWrappingQuotes(text).trim()
    }

    /** 计算 original -> rewritten 的分段差异（前缀/后缀收缩 + 行级 LCS）。 */
    fun computeDiff(original: String, rewritten: String): List<PenDiffSegment> {
        if (original == rewritten) return listOf(PenDiffSegment(PenDiffKind.UNCHANGED, original))
        if (original.isEmpty()) return listOf(PenDiffSegment(PenDiffKind.ADDED, rewritten))
        if (rewritten.isEmpty()) return listOf(PenDiffSegment(PenDiffKind.REMOVED, original))

        val prefix = commonPrefixLength(original, rewritten)
        val suffix = commonSuffixLength(original.substring(prefix), rewritten.substring(prefix))
        val coreOriginal = original.substring(prefix, original.length - suffix)
        val coreRewritten = rewritten.substring(prefix, rewritten.length - suffix)

        val segments = mutableListOf<PenDiffSegment>()
        if (prefix > 0) segments += PenDiffSegment(PenDiffKind.UNCHANGED, original.substring(0, prefix))
        if (coreOriginal.isNotEmpty() || coreRewritten.isNotEmpty()) segments += diffCore(coreOriginal, coreRewritten)
        if (suffix > 0) segments += PenDiffSegment(PenDiffKind.UNCHANGED, original.substring(original.length - suffix))
        return mergeAdjacent(segments)
    }

    // ---------- 内部实现 ----------

    private fun buildPrompt(before: String, selected: String, after: String, instruction: String, hasBefore: Boolean, hasAfter: Boolean): String =
        buildString {
            appendLine("你是一位细致的中文文本润色助手。请只改写下面标记的【待改写选区】，并严格满足批注指令。")
            appendLine()
            appendLine("【批注指令】")
            appendLine(instruction)
            appendLine()
            if (hasBefore) {
                appendLine("【上文（仅供理解语境，不要输出）】")
                appendLine(before)
                appendLine()
            }
            appendLine("【待改写选区（唯一需要输出改写结果的部分）】")
            appendLine(selected)
            appendLine()
            if (hasAfter) {
                appendLine("【下文（仅供理解语境，不要输出）】")
                appendLine(after)
                appendLine()
            }
            appendLine("【输出要求】")
            appendLine("1. 只输出改写后的选区文本本身，不要输出任何解释、前后缀、引号或代码围栏。")
            appendLine("2. 保持与选区相同的语言（中文改中文），保持人称与视角一致。")
            appendLine("3. 不要重复输出上文或下文的任何内容。")
        }

    private fun stripWrappingQuotes(text: String): String {
        var t = text
        while (t.length >= 2) {
            val first = t.first()
            val last = t.last()
            val paired = (first == '"' && last == '"') ||
                (first == '\u201C' && last == '\u201D') ||
                (first == '\u2018' && last == '\u2019')
            if (!paired) break
            t = t.substring(1, t.length - 1).trim()
        }
        return t
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return i
    }

    private fun commonSuffixLength(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        var i = 0
        while (i < n && a[a.length - 1 - i] == b[b.length - 1 - i]) i++
        return i
    }

    /** 行级 LCS diff；无行结构且较短时退化为整块 REMOVED+ADDED。 */
    private fun diffCore(coreOriginal: String, coreRewritten: String): List<PenDiffSegment> {
        val aLines = splitKeepLines(coreOriginal)
        val bLines = splitKeepLines(coreRewritten)
        if (aLines.size == 1 && bLines.size == 1) {
            val out = mutableListOf<PenDiffSegment>()
            if (aLines[0].isNotEmpty()) out += PenDiffSegment(PenDiffKind.REMOVED, aLines[0])
            if (bLines[0].isNotEmpty()) out += PenDiffSegment(PenDiffKind.ADDED, bLines[0])
            return out
        }
        // 有界 LCS：行数乘积超大时退化为整块替换，防 OOM。
        if (aLines.size.toLong() * bLines.size.toLong() > 1_000_000L) {
            val out = mutableListOf<PenDiffSegment>()
            if (coreOriginal.isNotEmpty()) out += PenDiffSegment(PenDiffKind.REMOVED, coreOriginal)
            if (coreRewritten.isNotEmpty()) out += PenDiffSegment(PenDiffKind.ADDED, coreRewritten)
            return out
        }
        val n = aLines.size
        val m = bLines.size
        val lcs = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                lcs[i][j] = if (aLines[i] == bLines[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
        }
        val out = mutableListOf<PenDiffSegment>()
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                aLines[i] == bLines[j] -> { out += PenDiffSegment(PenDiffKind.UNCHANGED, aLines[i]); i++; j++ }
                lcs[i + 1][j] >= lcs[i][j + 1] -> { out += PenDiffSegment(PenDiffKind.REMOVED, aLines[i]); i++ }
                else -> { out += PenDiffSegment(PenDiffKind.ADDED, bLines[j]); j++ }
            }
        }
        while (i < n) { out += PenDiffSegment(PenDiffKind.REMOVED, aLines[i]); i++ }
        while (j < m) { out += PenDiffSegment(PenDiffKind.ADDED, bLines[j]); j++ }
        return out
    }

    /** 按行切分并保留行尾换行符，使 diff 拼接与原文逐字节一致。 */
    private fun splitKeepLines(text: String): List<String> {
        if (text.isEmpty()) return listOf("")
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (ch in text) {
            sb.append(ch)
            if (ch == '\n') { out += sb.toString(); sb.clear() }
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }

    private fun mergeAdjacent(segments: List<PenDiffSegment>): List<PenDiffSegment> {
        if (segments.size <= 1) return segments
        val out = mutableListOf<PenDiffSegment>()
        for (seg in segments) {
            val last = out.lastOrNull()
            if (last != null && last.kind == seg.kind) out[out.lastIndex] = PenDiffSegment(last.kind, last.text + seg.text)
            else out += seg
        }
        return out
    }
}

/**
 * 便捷执行器：解析 GenerationPlan 并收集非流式文本（顶层函数，避免构造期实例引用）。
 */
private suspend fun resolveAndCollect(
    resolver: ModelConfigResolver,
    llmClient: LlmClient,
    request: LlmRequest,
): DomainResult<String> {
    val plan = when (val resolved = resolver.resolvePlan(PlanResolveRequest(sessionKey = PEN_SESSION_PREFIX + "current"))) {
        is DomainResult.Err -> return resolved
        is DomainResult.Ok -> resolved.value
    }
    if (plan.status != PlanStatus.READY || plan.targets.isEmpty()) {
        return DomainResult.Err(
            DomainError.AuthOrConfig(
                plan.status.name.lowercase(),
                plan.diagnosticMessage ?: "No AI configuration is ready (" + plan.status.name.lowercase() + ")",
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
    } catch (failureThrowable: Throwable) {
        return DomainResult.Err(
            DomainError.LlmFailure(
                llmCode = LlmErrorCode.PROVIDER_ERROR,
                message = failureThrowable.message ?: "Rewrite request failed",
                retryable = false,
                allowCredentialFailover = false,
            ),
        )
    }
    failure?.let { return DomainResult.Err(it) }
    return DomainResult.Ok(output.toString())
}
