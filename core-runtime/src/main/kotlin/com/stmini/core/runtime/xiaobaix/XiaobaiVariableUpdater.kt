package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmToolCall
import com.stmini.core.model.LlmToolDefinition
import com.stmini.core.model.ScopeKey
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

enum class VariableDiffKind { ADDED, MODIFIED, REMOVED, UNCHANGED }

data class VariableDiffEntry(
    val path: String,
    val kind: VariableDiffKind,
    val oldValue: JsonElement? = null,
    val newValue: JsonElement? = null,
)

data class VariableDiffSection(
    val section: String,
    val diffs: List<VariableDiffEntry>,
)

/** Structured field-level diff over flattened dot/bracket paths. */
object XiaobaiStateDiff {
    fun compute(
        before: JsonElement?,
        after: JsonElement?,
        includeUnchanged: Boolean = false,
    ): List<VariableDiffEntry> {
        val beforeFlat = flatten(before)
        val afterFlat = flatten(after)
        val paths = LinkedHashSet<String>()
        paths += beforeFlat.keys
        paths += afterFlat.keys
        val result = mutableListOf<VariableDiffEntry>()
        for (path in paths) {
            val hasBefore = beforeFlat.containsKey(path)
            val hasAfter = afterFlat.containsKey(path)
            val old = if (hasBefore) beforeFlat[path] else null
            val new = if (hasAfter) afterFlat[path] else null
            when {
                !hasBefore && hasAfter -> result += VariableDiffEntry(path, VariableDiffKind.ADDED, null, new)
                hasBefore && !hasAfter -> result += VariableDiffEntry(path, VariableDiffKind.REMOVED, old, null)
                XiaobaiStatePaths.sameValue(old, new) -> if (includeUnchanged) {
                    if (old != null) result += VariableDiffEntry(path, VariableDiffKind.UNCHANGED, old, new)
                }
                else -> result += VariableDiffEntry(path, VariableDiffKind.MODIFIED, old, new)
            }
        }
        return result
    }

    fun flatten(root: JsonElement?): LinkedHashMap<String, JsonElement> {
        val out = LinkedHashMap<String, JsonElement>()
        if (root == null) return out
        flattenInto(root, "", out)
        return out
    }

    private fun flattenInto(element: JsonElement, prefix: String, sink: LinkedHashMap<String, JsonElement>) {
        when (element) {
            is JsonObject -> {
                if (element.isEmpty()) {
                    if (prefix.isNotEmpty()) sink[prefix] = element
                } else {
                    for ((key, value) in element) {
                        val path = if (prefix.isEmpty()) key else prefix + "." + key
                        flattenInto(value, path, sink)
                    }
                }
            }
            is JsonArray -> {
                if (element.isEmpty()) {
                    if (prefix.isNotEmpty()) sink[prefix] = element
                } else {
                    element.forEachIndexed { index, value ->
                        flattenInto(value, prefix + "[" + index + "]", sink)
                    }
                }
            }
            is JsonNull -> if (prefix.isNotEmpty()) sink[prefix] = element
            is JsonPrimitive -> if (prefix.isNotEmpty()) sink[prefix] = element
        }
    }

    fun describe(entry: VariableDiffEntry): String {
        val label = when (entry.kind) {
            VariableDiffKind.ADDED -> "新增"
            VariableDiffKind.MODIFIED -> "修改"
            VariableDiffKind.REMOVED -> "删除"
            VariableDiffKind.UNCHANGED -> "未变"
        }
        val oldText = entry.oldValue?.let { "旧值 " + compact(it) } ?: ""
        val newText = entry.newValue?.let { "新值 " + compact(it) } ?: ""
        val detail = listOf(oldText, newText).filter { it.isNotEmpty() }.joinToString(" → ")
        return label + " " + entry.path + if (detail.isEmpty()) "" else "：" + detail
    }

    private fun compact(element: JsonElement): String = when (element) {
        is JsonPrimitive -> if (element.isString) element.content else element.toString()
        else -> element.toString()
    }
}

data class UpdaterMessage(val role: String, val content: String)

data class VariableUpdateInput(
    val state2: JsonObject = JsonObject(emptyMap()),
    val state3: JsonObject = JsonObject(emptyMap()),
    val scopedVariables: JsonObject = JsonObject(emptyMap()),
    val recentMessages: List<UpdaterMessage> = emptyList(),
    val customInstructions: String = "",
    val state3Definition: JsonObject? = null,
    val tools: List<LlmToolDefinition> = emptyList(),
)

data class VariableUpdaterConfig(
    val maxPromptChars: Int = 24_000,
    val maxMessageChars: Int = 6_000,
    val maxRecentMessages: Int = 12,
    val maxResponseChars: Int = 64_000,
    val maxPatchOps: Int = 256,
    val includeUnchanged: Boolean = false,
)

data class VariableUpdatePrompt(
    val systemPrompt: String,
    val userPrompt: String,
    val fullPrompt: String,
    val tools: List<LlmToolDefinition>,
    val truncated: Boolean = false,
)

data class VariableUpdateProposal(
    val prompt: VariableUpdatePrompt,
    val updates: List<State2Operation>,
    val beforeState2: JsonObject,
    val beforeState3: JsonObject,
    val beforeVariables: JsonObject,
    val afterState2: JsonObject,
    val afterState3: JsonObject,
    val afterVariables: JsonObject,
    val sectionDiffs: List<VariableDiffSection>,
    val diffs: List<VariableDiffEntry>,
    val diagnostics: List<String>,
    val reason: String? = null,
    val rawResponse: String = "",
    val truncated: Boolean = false,
    val usedToolCalls: List<LlmToolCall> = emptyList(),
)

data class VariableUpdateCommitResult(
    val commitId: String,
    val previewOnly: Boolean,
    val beforeState2: JsonObject,
    val beforeState3: JsonObject,
    val beforeVariables: JsonObject,
    val afterState2: JsonObject,
    val afterState3: JsonObject,
    val afterVariables: JsonObject,
    val sectionDiffs: List<VariableDiffSection>,
    val diffs: List<VariableDiffEntry>,
    val checkpoint: State2Checkpoint? = null,
    val committedAtEpochMs: Long = 0L,
    val diagnostics: List<String> = emptyList(),
)

data class VariableUpdateCommit(
    val id: String,
    val chatId: String,
    val messageId: String,
    val swipeId: String,
    val createdAtEpochMs: Long,
    val beforeState2: JsonObject,
    val beforeState3: JsonObject,
    val beforeVariables: JsonObject,
    val afterState2: JsonObject,
    val afterState3: JsonObject,
    val afterVariables: JsonObject,
)

/**
 * Pure-JVM model-driven AI variable updater.
 * Accepts a pluggable suspend generation callback and never touches Android/HTTP APIs directly.
 */
class XiaobaiVariableUpdater(
    private val generator: (suspend (VariableUpdatePrompt) -> String)? = null,
    private val state2Engine: XiaobaiState2Engine = XiaobaiState2Engine(),
    private val maxHistoryPerChat: Int = DEFAULT_MAX_HISTORY,
) {
    private val commitsByChat = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<VariableUpdateCommit>>()
    private val commitCounter = java.util.concurrent.atomic.AtomicLong(0L)

    fun buildPrompt(input: VariableUpdateInput, config: VariableUpdaterConfig = VariableUpdaterConfig()): VariableUpdatePrompt {
        val state2Json = compactJson(input.state2, config.maxPromptChars / 4)
        val state3Json = compactJson(input.state3, config.maxPromptChars / 4)
        val varsJson = compactJson(input.scopedVariables, config.maxPromptChars / 4)
        val definitionJson = input.state3Definition?.let { compactJson(it, config.maxPromptChars / 6) }
        val tools = input.tools.ifEmpty { defaultToolDefinitions() }
        val systemPrompt = buildString {
            append("你是一个严谨的变量更新助手，负责根据最近的对话内容更新角色状态变量。")
            append("\n仅输出一个 JSON 对象，不要输出解释文字或代码块标记。")
            append("\n输出格式：{\"state2\":{...增量字段...},\"state3\":{...增量字段...},\"variables\":{...增量字段...},\"updates\":[{\"op\":\"set|add|sub|mul|div|toggle|push|remove|delete|merge|clamp\",\"path\":\"点号路径\",\"value\":任意值}],\"reason\":\"简短原因\"}")
            append("\n规则：")
            append("\n1. 只修改确实发生变化或需要维护的字段，未变化的字段可以省略。")
            append("\n2. state2 对应 legacy 变量 2.0，state3 对应 lwb-state3 状态字段，variables 对应其他作用域变量。")
            append("\n3. 数值增减优先使用 updates 中的 add/sub 操作，避免自行猜测最终数值。")
            append("\n4. 保持原有数据类型，不要随意删除未提及的字段，不要编造对话中没有发生的事件。")
            append("\n5. 所有字段路径使用点号层级，例如 player.hp 或 inventory[0]。")
            if (input.customInstructions.isNotBlank()) {
                append("\n附加要求：")
                append("\n" + input.customInstructions.trim().take(2000))
            }
        }
        val userBuilder = StringBuilder()
        userBuilder.append("当前状态 2（LittleWhiteBox_state2）：\n").append(state2Json).append("\n\n")
        userBuilder.append("当前状态 3（lwb-state3）：\n").append(state3Json).append("\n\n")
        if (definitionJson != null) {
            userBuilder.append("状态 3 字段定义：\n").append(definitionJson).append("\n\n")
        }
        userBuilder.append("其他作用域变量：\n").append(varsJson).append("\n\n")
        userBuilder.append("最近对话：\n")
        val messages = input.recentMessages.takeLast(config.maxRecentMessages.coerceAtLeast(1))
        if (messages.isEmpty()) {
            userBuilder.append("（无）\n")
        } else {
            for (message in messages) {
                val content = message.content.take(config.maxMessageChars.coerceAtLeast(200))
                userBuilder.append("[").append(message.role).append("] ").append(content).append("\n")
            }
        }
        userBuilder.append("\n请基于以上信息输出变量更新 JSON。")
        var userPrompt = userBuilder.toString()
        var truncated = false
        val fullPrompt = systemPrompt + "\n\n" + userPrompt
        if (fullPrompt.length > config.maxPromptChars.coerceAtLeast(1000)) {
            truncated = true
            val allowedUser = (config.maxPromptChars - systemPrompt.length - 200).coerceAtLeast(400)
            userPrompt = userPrompt.take(allowedUser) + "\n…（内容过长已截断）"
        }
        val finalFull = systemPrompt + "\n\n" + userPrompt
        return VariableUpdatePrompt(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            fullPrompt = finalFull,
            tools = tools,
            truncated = truncated,
        )
    }

    fun defaultToolDefinitions(): List<LlmToolDefinition> = listOf(
        LlmToolDefinition(
            name = "lwb_update_variables",
            description = "提交状态 2、状态 3 与作用域变量的结构化更新补丁",
            parameters = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("state2", buildJsonObject { put("type", "object"); put("description", "状态 2 增量补丁") })
                    put("state3", buildJsonObject { put("type", "object"); put("description", "状态 3 增量补丁") })
                    put("variables", buildJsonObject { put("type", "object"); put("description", "其他作用域变量增量补丁") })
                    put("updates", buildJsonObject { put("type", "array"); put("description", "结构化操作列表") })
                    put("reason", buildJsonObject { put("type", "string") })
                })
            },
        ),
        LlmToolDefinition(
            name = "lwb_state2_update",
            description = "对状态 2 变量执行 set/add/sub/toggle/push 等操作",
            parameters = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("updates", buildJsonObject { put("type", "array") })
                    put("reason", buildJsonObject { put("type", "string") })
                })
            },
        ),
    )

    suspend fun propose(
        input: VariableUpdateInput,
        config: VariableUpdaterConfig = VariableUpdaterConfig(),
    ): DomainResult<VariableUpdateProposal> {
        val prompt = buildPrompt(input, config)
        val provider = generator ?: return DomainResult.Err(
            DomainError.Validation("updater_generator_unavailable", "未绑定模型生成回调，无法执行 AI 变量更新")
        )
        val raw = try {
            provider(prompt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return DomainResult.Err(DomainError.Validation("updater_generation_failed", error.message ?: "变量更新模型调用失败"))
        }
        return proposeFromResponse(input, raw, config, prompt)
    }

    fun proposeFromResponse(
        input: VariableUpdateInput,
        rawResponse: String,
        config: VariableUpdaterConfig = VariableUpdaterConfig(),
        prompt: VariableUpdatePrompt = buildPrompt(input, config),
    ): DomainResult<VariableUpdateProposal> {
        val limitedRaw = rawResponse.take(config.maxResponseChars.coerceAtLeast(1000))
        val truncated = limitedRaw.length < rawResponse.length
        val cleaned = stripThinkBlocks(limitedRaw).trim()
        val diagnostics = mutableListOf<String>()
        if (truncated) diagnostics += "模型输出过长，已截断到 " + config.maxResponseChars + " 字符"
        val state2 = JsonObject(input.state2.mapValues { XiaobaiStatePaths.deepCopy(it.value) })
        val state3 = JsonObject(input.state3.mapValues { XiaobaiStatePaths.deepCopy(it.value) })
        val variables = JsonObject(input.scopedVariables.mapValues { XiaobaiStatePaths.deepCopy(it.value) })
        val working = mutableMapOf(
            SECTION_STATE2 to state2,
            SECTION_STATE3 to state3,
            SECTION_VARS to variables,
        )
        val ops = mutableListOf<State2Operation>()
        val toolCalls = mutableListOf<LlmToolCall>()
        var parsedAnything = false
        var reason: String? = null

        fun recordSection(section: String, value: JsonElement) {
            val target = resolveSection(working, section)
            val next = mergeSection(target, value, section) ?: run {
                diagnostics += "无法解析 " + section + " 补丁内容"
                return
            }
            working[section] = next
            parsedAnything = true
        }

        fun recordOps(rawOps: List<State2Operation>, defaultSection: String = SECTION_STATE2) {
            parsedAnything = true
            for (op in rawOps) {
                if (ops.size >= config.maxPatchOps) {
                    diagnostics += "更新操作超过上限 " + config.maxPatchOps + "，多余操作已忽略"
                    break
                }
                val routed = routeOperation(op, defaultSection)
                val target = resolveSection(working, routed.first)
                val outcome = state2Engine.execute(target, listOf(routed.second))
                ops += routed.second
                if (outcome.applied.isNotEmpty()) {
                    working[routed.first] = outcome.state
                } else {
                    diagnostics += "操作被拒绝：" + (outcome.diagnostics.firstOrNull() ?: (routed.second.type + " " + routed.second.path))
                }
            }
        }

        // 1) JSON response body
        val jsonElement = extractJson(cleaned)?.takeIf { it is JsonObject || it is JsonArray }
        if (jsonElement != null) {
            val handled = handleJsonRoot(jsonElement, ::recordSection, ::recordOps, ::handleToolCallValue, toolCalls, diagnostics) { r ->
                if (r.isNotBlank()) reason = r
            }
            if (handled) parsedAnything = true
            else diagnostics += "JSON 结构未包含可识别的变量更新字段"
        }

        // 2) Inline blocks (<state2>, <UpdateVariable>, <state3>, <lwb-state3>, <variables>)
        val state2Blocks = state2Engine.extractState2Blocks(cleaned)
        for (block in state2Blocks) {
            val parsed = state2Engine.parseBlock(block)
            if (parsed == null) {
                diagnostics += "内联状态 2 区块解析失败"
            } else {
                recordOps(parsed, SECTION_STATE2)
            }
        }
        for ((section, regex) in BLOCK_REGEX_BY_SECTION) {
            for (match in regex.findAll(cleaned)) {
                val body = match.groupValues[1].trim()
                if (body.isEmpty()) continue
                val element = runCatching { Json.parseToJsonElement(stripFences(body)) }.getOrNull()
                if (element != null) {
                    recordSection(section, element)
                } else {
                    val parsedOps = state2Engine.parseBlock(body)
                    if (parsedOps == null) diagnostics += "内联 " + section + " 区块解析失败"
                    else recordOps(parsedOps, section)
                }
            }
        }

        // 3) Bare update lines inside <UpdateVariable> handled above; if nothing parsed try DSL fallback on cleaned
        if (!parsedAnything && cleaned.isNotBlank()) {
            val parsedOps = state2Engine.parseBlock(cleaned)
            if (!parsedOps.isNullOrEmpty()) {
                recordOps(parsedOps, SECTION_STATE2)
                diagnostics += "已按宽松行格式解析模型输出"
            }
        }

        if (!parsedAnything) {
            return DomainResult.Err(
                DomainError.Validation("updater_parse_failed", "无法从模型输出中解析变量更新内容")
            )
        }

        val after2 = working[SECTION_STATE2] ?: state2
        val after3 = working[SECTION_STATE3] ?: state3
        val afterVars = working[SECTION_VARS] ?: variables
        val sectionDiffs = listOf(
            VariableDiffSection(SECTION_STATE2, XiaobaiStateDiff.compute(state2, after2, config.includeUnchanged)),
            VariableDiffSection(SECTION_STATE3, XiaobaiStateDiff.compute(state3, after3, config.includeUnchanged)),
            VariableDiffSection(SECTION_VARS, XiaobaiStateDiff.compute(variables, afterVars, config.includeUnchanged)),
        ).filter { it.diffs.isNotEmpty() || config.includeUnchanged }
        val combined = listOf(
            sectionDiffsEntry("state2", state2, after2, config.includeUnchanged),
            sectionDiffsEntry("state3", state3, after3, config.includeUnchanged),
            sectionDiffsEntry("variables", variables, afterVars, config.includeUnchanged),
        ).flatten()
        return DomainResult.Ok(
            VariableUpdateProposal(
                prompt = prompt,
                updates = ops,
                beforeState2 = state2,
                beforeState3 = state3,
                beforeVariables = variables,
                afterState2 = after2,
                afterState3 = after3,
                afterVariables = afterVars,
                sectionDiffs = sectionDiffs,
                diffs = combined,
                diagnostics = diagnostics,
                reason = reason,
                rawResponse = limitedRaw,
                truncated = truncated || prompt.truncated,
                usedToolCalls = toolCalls,
            )
        )
    }

    private fun sectionDiffsEntry(prefix: String, before: JsonObject, after: JsonObject, includeUnchanged: Boolean): List<VariableDiffEntry> =
        XiaobaiStateDiff.compute(before, after, includeUnchanged).map { it.copy(path = prefix + "." + it.path) }

    private fun resolveSection(working: Map<String, JsonObject>, section: String): JsonObject = when (section) {
        SECTION_STATE2 -> working[SECTION_STATE2] ?: JsonObject(emptyMap())
        SECTION_STATE3 -> working[SECTION_STATE3] ?: JsonObject(emptyMap())
        else -> working[SECTION_VARS] ?: JsonObject(emptyMap())
    }

    private fun normalizeSection(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        null, "" -> null
        "state2", "littlewhitebox_state2", "var2", "variables2", "legacy" -> SECTION_STATE2
        "state3", "lwb-state3", "var3", "variables3", "state" -> SECTION_STATE3
        "variables", "vars", "scoped", "scopedvariables", "global", "other" -> SECTION_VARS
        else -> null
    }

    private fun routeOperation(op: State2Operation, defaultSection: String): Pair<String, State2Operation> {
        val path = op.path.trim()
        val lower = path.lowercase()
        val prefixes = listOf(
            "state2." to SECTION_STATE2,
            "littlewhitebox_state2." to SECTION_STATE2,
            "state3." to SECTION_STATE3,
            "lwb-state3." to SECTION_STATE3,
            "variables." to SECTION_VARS,
            "vars." to SECTION_VARS,
            "scoped." to SECTION_VARS,
        )
        for ((prefix, section) in prefixes) {
            if (lower.startsWith(prefix)) {
                return section to op.copy(path = path.substring(prefix.length))
            }
        }
        return defaultSection to op
    }

    private fun mergeSection(target: JsonObject, patch: JsonElement, section: String): JsonObject? {
        if (patch is JsonObject) {
            val list = (patch["ops"] ?: patch["updates"] ?: patch["operations"]) as? JsonArray
            if (list != null) {
                var current = target
                for (item in list) {
                    val obj = item as? JsonObject ?: continue
                    val opKey = obj["op"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                        ?: obj["action"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                        ?: obj["type"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: continue
                    val path = obj["path"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                        ?: obj["target"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: continue
                    val op = state2Engine.parseBlock(JsonObject(linkedMapOf("op" to JsonPrimitive(opKey), "path" to JsonPrimitive(path), "value" to (obj["value"] ?: JsonNull))).toString())
                    if (!op.isNullOrEmpty()) {
                        val outcome = state2Engine.execute(current, op)
                        current = outcome.state
                    }
                }
                return current
            }
            val nested = patch[section] ?: when (section) {
                SECTION_STATE2 -> patch["state2"]
                SECTION_STATE3 -> patch["state3"]
                else -> patch["variables"] ?: patch["vars"]
            }
            if (nested is JsonObject && nested !== patch) return mergeSection(target, nested, section)
            // patch can be a flat path map or nested object; keys containing dot/bracket are paths
            val aliasKeys = when (section) {
                SECTION_STATE2 -> setOf("state", "state2", "LittleWhiteBox_state2")
                SECTION_STATE3 -> setOf("state", "state3", "lwb-state3")
                else -> setOf("variables", "vars", "scopedVariables")
            }
            var current: JsonObject = target
            for ((key, value) in patch) {
                if (key.equals("reason", true) || key.equals("comment", true) || key.equals("explanation", true)) continue
                if (key.startsWith("_")) continue
                val isPath = key.contains('.') || key.contains('[')
                val existing = current[key]
                if (!isPath && value is JsonObject && key in aliasKeys) {
                    val merged = mergeSection(current, value, section)
                    if (merged != null) {
                        current = merged
                        continue
                    }
                }
                if (!isPath && value is JsonObject && existing is JsonObject) {
                    val merged = mergeSection(existing, value, section)
                    if (merged != null) {
                        val map = LinkedHashMap(current)
                        map[key] = merged
                        current = JsonObject(map)
                        continue
                    }
                }
                val assigned = XiaobaiStatePaths.assign(current, key, XiaobaiStatePaths.deepCopy(value))
                if (assigned == null) {
                    // unsupported key: keep as literal key by merging
                    current = XiaobaiStatePaths.deepMerge(current, JsonObject(mapOf(key to XiaobaiStatePaths.deepCopy(value))))
                } else {
                    current = assigned
                }
            }
            return current
        }
        if (patch is JsonArray) {
            // array of ops or root array replacement not supported as section patch
            var current = target
            for (item in patch) {
                val obj = item as? JsonObject ?: continue
                val opKey = obj["op"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: continue
                val path = obj["path"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: continue
                val parsed = state2Engine.parseBlock(
                    JsonObject(linkedMapOf(
                        "op" to JsonPrimitive(opKey), "path" to JsonPrimitive(path), "value" to (obj["value"] ?: JsonNull)
                    )).toString()
                )
                if (!parsed.isNullOrEmpty()) current = state2Engine.execute(current, parsed).state
            }
            return current
        }
        return null
    }

    private fun parseToolArguments(arguments: String): JsonElement? {
        val cleaned = stripThinkBlocks(arguments).trim()
        if (cleaned.isEmpty()) return JsonObject(emptyMap())
        extractJson(cleaned)?.let { return it }
        val ops = state2Engine.parseBlock(cleaned)
        if (!ops.isNullOrEmpty()) {
            return JsonObject(mapOf("updates" to JsonArray(ops.map { state2OperationToJson(it) })))
        }
        return null
    }

    private fun state2OperationToJson(op: State2Operation): JsonObject {
        val map = linkedMapOf<String, JsonElement>("op" to JsonPrimitive(op.type), "path" to JsonPrimitive(op.path))
        op.value?.let { map["value"] = it }
        op.min?.let { map["min"] = JsonPrimitive(it) }
        op.max?.let { map["max"] = JsonPrimitive(it) }
        return JsonObject(map)
    }

    private fun handleToolCallValue(
        name: String,
        arguments: String,
        recordSection: (String, JsonElement) -> Unit,
        recordOps: (List<State2Operation>, String) -> Unit,
        diagnostics: MutableList<String>,
    ) {
        val lower = name.lowercase()
        val section = when {
            lower.contains("state2") || lower.contains("var2") -> SECTION_STATE2
            lower.contains("state3") || lower.contains("var3") || lower.contains("lwb-state") -> SECTION_STATE3
            lower.contains("variable") || lower.contains("vars") || lower.contains("scoped") -> SECTION_VARS
            else -> SECTION_STATE2
        }
        val parsed = parseToolArguments(arguments)
        if (parsed == null) {
            diagnostics += "工具调用 " + name + " 的参数无法解析"
            return
        }
        val opKeyHint = lower.contains("patch") || lower.contains("update") || lower.contains("set")
        if (opKeyHint && parsed is JsonObject && (parsed["updates"] != null || parsed["ops"] != null || parsed["path"] != null || parsed["op"] != null)) {
            if (parsed["updates"] != null || parsed["ops"] != null) {
                val effective = parsed["updates"] ?: parsed["ops"]
                recordSection(section, JsonObject(mapOf("updates" to effective!!)))
            } else {
                recordOps(listOf(parseOperationObject(parsed) ?: return), section)
            }
            return
        }
        recordSection(section, parsed)
    }

    private fun parseOperationObject(obj: JsonObject): State2Operation? {
        val opKey = obj["op"]?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: obj["action"]?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: obj["type"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return null
        val path = obj["path"]?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: obj["target"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return null
        val parsed = state2Engine.parseBlock(
            JsonObject(linkedMapOf(
                "op" to JsonPrimitive(opKey),
                "path" to JsonPrimitive(path),
                "value" to (obj["value"] ?: obj["val"] ?: JsonNull),
                "min" to (obj["min"] ?: JsonNull),
                "max" to (obj["max"] ?: JsonNull),
            )).toString()
        )
        return parsed?.firstOrNull()
    }

    private fun handleJsonRoot(
        element: JsonElement,
        recordSection: (String, JsonElement) -> Unit,
        recordOps: (List<State2Operation>, String) -> Unit,
        toolCallHandler: (String, String, (String, JsonElement) -> Unit, (List<State2Operation>, String) -> Unit, MutableList<String>) -> Unit,
        toolCalls: MutableList<LlmToolCall>,
        diagnostics: MutableList<String>,
        onReason: (String) -> Unit,
    ): Boolean {
        var handled = false
        if (element is JsonArray) {
            val ops = mutableListOf<State2Operation>()
            for (item in element) {
                val obj = item as? JsonObject ?: continue
                val op = parseOperationObject(obj)
                if (op != null) ops += op else {
                    val name = obj["name"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: continue
                    val args = obj["arguments"]?.let { argText(it) } ?: continue
                    val id = obj["id"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "call-" + toolCalls.size
                    toolCalls += LlmToolCall(id, name, args)
                    toolCallHandler(name, args, recordSection, recordOps, diagnostics)
                }
            }
            if (ops.isNotEmpty()) recordOps(ops, SECTION_STATE2)
            return ops.isNotEmpty() || toolCalls.isNotEmpty()
        }
        if (element !is JsonObject) return false
        element["tool_calls"]?.let { rawCalls ->
            val calls = (rawCalls as? JsonArray)?.mapNotNull { it as? JsonObject }
                ?: listOfNotNull(rawCalls as? JsonObject)
            for (call in calls) {
                val fn = call["function"] as? JsonObject
                val name = fn?.get("name")?.let { (it as? JsonPrimitive)?.contentOrNull }
                    ?: call["name"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: continue
                val args = fn?.get("arguments")?.let { argText(it) }
                    ?: call["arguments"]?.let { argText(it) }
                    ?: call["params"]?.let { argText(it) }
                    ?: "{}"
                val id = call["id"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "call-" + toolCalls.size
                toolCalls += LlmToolCall(id, name, args)
                toolCallHandler(name, args, recordSection, recordOps, diagnostics)
                handled = true
            }
        }
        element["toolCalls"]?.let { rawCalls ->
            (rawCalls as? JsonArray)?.forEach { item ->
                val call = item as? JsonObject ?: return@forEach
                val name = call["name"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return@forEach
                val args = call["arguments"]?.let { argText(it) } ?: "{}"
                val id = call["id"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "call-" + toolCalls.size
                toolCalls += LlmToolCall(id, name, args)
                toolCallHandler(name, args, recordSection, recordOps, diagnostics)
                handled = true
            }
        }
        val selfName = element["name"]?.let { (it as? JsonPrimitive)?.contentOrNull }
        val selfArgs = element["arguments"] ?: element["parameters"] ?: element["args"]
        if (selfName != null && selfArgs != null && element["op"] == null && element["state2"] == null && element["state3"] == null) {
            val args = argText(selfArgs)
            val id = element["id"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "call-" + toolCalls.size
            toolCalls += LlmToolCall(id, selfName, args)
            toolCallHandler(selfName, args, recordSection, recordOps, diagnostics)
            handled = true
        }
        element["reason"]?.let { r -> (r as? JsonPrimitive)?.contentOrNull?.let(onReason) }
        element["summary"]?.let { r -> (r as? JsonPrimitive)?.contentOrNull?.let(onReason) }
        element["comment"]?.let { r -> (r as? JsonPrimitive)?.contentOrNull?.let(onReason) }

        // Explicit sections
        val explicitSections = listOf(
            "state2" to SECTION_STATE2,
            "LittleWhiteBox_state2" to SECTION_STATE2,
            "state3" to SECTION_STATE3,
            "lwb-state3" to SECTION_STATE3,
            "lwb_state3" to SECTION_STATE3,
            "variables" to SECTION_VARS,
            "vars" to SECTION_VARS,
            "scopedVariables" to SECTION_VARS,
            "scoped_variables" to SECTION_VARS,
        )
        for ((key, section) in explicitSections) {
            val value = element[key] ?: continue
            if (value is JsonNull) continue
            val obj = value as? JsonObject
            if (obj != null && (obj["updates"] != null || obj["ops"] != null || obj["operations"] != null) && obj["op"] == null) {
                val list = (obj["updates"] ?: obj["ops"] ?: obj["operations"]) as? JsonArray ?: continue
                val ops = list.mapNotNull { item -> (item as? JsonObject)?.let { parseOperationObject(it) } }.toMutableList()
                if (ops.isNotEmpty()) recordOps(ops, section)
                handled = true
            } else {
                recordSection(section, value)
                handled = true
            }
        }
        val patchValue = element["patch"]
        if (patchValue != null && patchValue !is JsonNull) {
            if (patchValue is JsonObject && (patchValue["state2"] != null || patchValue["state3"] != null || patchValue["variables"] != null)) {
                handled = handleJsonRoot(patchValue, recordSection, recordOps, toolCallHandler, toolCalls, diagnostics, onReason) || handled
            } else if (patchValue is JsonObject && (patchValue["updates"] != null || patchValue["ops"] != null)) {
                recordSection(SECTION_STATE2, patchValue)
                handled = true
            } else {
                recordSection(SECTION_VARS, patchValue)
                handled = true
            }
        }

        // Operation arrays at root
        val opList = (element["updates"] ?: element["ops"] ?: element["operations"] ?: element["changes"]) as? JsonArray
        if (opList != null) {
            val ops = mutableListOf<State2Operation>()
            val defaultSection = opList.mapNotNull { item ->
                (item as? JsonObject)?.get("section")?.let { (it as? JsonPrimitive)?.contentOrNull?.let(::normalizeSection) }
            }.firstOrNull() ?: SECTION_STATE2
            var currentSection = defaultSection
            for (item in opList) {
                val obj = item as? JsonObject ?: continue
                val explicitSection = obj["section"]?.let { (it as? JsonPrimitive)?.contentOrNull?.let(::normalizeSection) }
                if (explicitSection != null) {
                    currentSection = explicitSection
                    val op = parseOperationObject(obj)
                    if (op != null) {
                        recordOps(listOf(op), currentSection)
                        handled = true
                    }
                    continue
                }
                val op = parseOperationObject(obj)
                if (op != null) {
                    ops += op
                } else {
                    // update entry style: {"path":"hp","value":90} default set
                    val path = obj["path"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: continue
                    val value = obj["value"] ?: JsonNull
                    val parsed = state2Engine.parseBlock(JsonObject(linkedMapOf("op" to JsonPrimitive("set"), "path" to JsonPrimitive(path), "value" to value)).toString())
                    if (!parsed.isNullOrEmpty()) ops += parsed
                }
            }
            if (ops.isNotEmpty()) {
                val normalized = ops.map { routeOperation(it, defaultSection) }
                val grouped = normalized.groupBy({ it.first }, { it.second })
                for ((section, sectionOps) in grouped) recordOps(sectionOps, section)
                handled = true
            }
            if (ops.isNotEmpty() || opList.isNotEmpty()) handled = true
        }

        // Single operation at root
        if (element["op"] != null || element["action"] != null) {
            val op = parseOperationObject(element)
            if (op != null) {
                val section = (element["section"]?.let { (it as? JsonPrimitive)?.contentOrNull?.let(::normalizeSection) }) ?: SECTION_STATE2
                recordOps(listOf(op), section)
                handled = true
            }
        }

        // Generic set map
        val setMap = element["set"] as? JsonObject
        if (setMap != null) {
            val section = (element["section"]?.let { (it as? JsonPrimitive)?.contentOrNull?.let(::normalizeSection) }) ?: SECTION_STATE2
            recordSection(section, setMap)
            handled = true
        }

        // Flat object form: {"hp": 90, "mood": "开心"} when no recognized keys present
        if (!handled) {
            val skip = setOf("reason", "summary", "comment", "explanation", "success", "ok", "status")
            val flat = element.filterKeys { it !in skip && !it.startsWith("_") }
            if (flat.isEmpty()) {
                handled = true // valid empty update
            } else {
                recordSection(SECTION_STATE2, JsonObject(flat))
                handled = true
            }
        }
        return handled
    }

    private fun argText(value: JsonElement): String = when (value) {
        is JsonPrimitive -> value.content
        else -> value.toString()
    }

    private fun extractJson(text: String): JsonElement? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()?.let { return it }
        var start = -1
        for (i in trimmed.indices) {
            val c = trimmed[i]
            if (c == '{' || c == '[') {
                start = i
                break
            }
        }
        if (start < 0) return null
        val end = findBalancedEnd(trimmed, start)
        if (end < 0) return null
        val candidate = trimmed.substring(start, end + 1)
        return runCatching { Json.parseToJsonElement(candidate) }.getOrNull()
    }

    private fun findBalancedEnd(text: String, start: Int): Int {
        val open = text[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var inString = false
        var quote = '"'
        var escaped = false
        for (i in start until minOf(text.length, start + 262_144)) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == quote) {
                    inString = false
                }
                continue
            }
            if (c == '"' || c == '\'') {
                inString = true
                quote = c
                continue
            }
            if (c == open) depth++
            if (c == close) {
                depth--
                if (depth == 0) return i
            }
        }
        return -1
    }

    private fun stripThinkBlocks(text: String): String {
        if (text.isEmpty()) return text
        var cleaned = THINK_BLOCK_REGEX.replace(text, "")
        THINK_UNCLOSED_REGEX.find(cleaned)?.let { match ->
            cleaned = cleaned.removeRange(match.range)
        }
        var trimmed = cleaned.trim()
        if (trimmed.startsWith("\u0060\u0060\u0060")) {
            val firstLineEnd = trimmed.indexOf('\n')
            trimmed = if (firstLineEnd < 0) trimmed.removePrefix("\u0060\u0060\u0060") else trimmed.substring(firstLineEnd + 1)
            val fence = trimmed.lastIndexOf("\u0060\u0060\u0060")
            if (fence >= 0) trimmed = trimmed.substring(0, fence)
        }
        return trimmed.trim()
    }

    private fun stripFences(text: String): String {
        var trimmed = text.trim()
        if (trimmed.startsWith("\u0060\u0060\u0060")) {
            val firstLineEnd = trimmed.indexOf('\n')
            trimmed = if (firstLineEnd < 0) trimmed.removePrefix("\u0060\u0060\u0060") else trimmed.substring(firstLineEnd + 1)
            val fence = trimmed.lastIndexOf("\u0060\u0060\u0060")
            if (fence >= 0) trimmed = trimmed.substring(0, fence)
        }
        return trimmed.trim()
    }

    private fun compactJson(element: JsonElement, maxChars: Int): String {
        val text = element.toString()
        if (text.length <= maxChars.coerceAtLeast(200)) return text
        return text.take(maxChars.coerceAtLeast(200)) + "…"
    }

    // ------------------------------------------------------------ preview/commit

    fun preview(proposal: VariableUpdateProposal): VariableUpdateCommitResult =
        VariableUpdateCommitResult(
            commitId = "preview",
            previewOnly = true,
            beforeState2 = proposal.beforeState2,
            beforeState3 = proposal.beforeState3,
            beforeVariables = proposal.beforeVariables,
            afterState2 = proposal.afterState2,
            afterState3 = proposal.afterState3,
            afterVariables = proposal.afterVariables,
            sectionDiffs = proposal.sectionDiffs,
            diffs = proposal.diffs,
            checkpoint = null,
            committedAtEpochMs = 0L,
            diagnostics = proposal.diagnostics,
        )

    suspend fun commit(
        proposal: VariableUpdateProposal,
        chatId: String,
        messageId: String = "",
        swipeId: String = "0",
        scope: ScopeKey? = null,
        epoch: Long = 0L,
        stateService: XiaobaiStateService? = null,
        state2Engine: XiaobaiState2Engine? = null,
        state3Engine: XiaobaiState3Engine? = null,
    ): DomainResult<VariableUpdateCommitResult> {
        val now = System.currentTimeMillis()
        val diagnostics = proposal.diagnostics.toMutableList()
        val checkpoint: State2Checkpoint?
        if (state2Engine != null) {
            if (scope != null) {
                val saved = state2Engine.persistCheckpoint(
                    scope = scope, epoch = epoch, chatId = chatId, messageId = messageId, swipeId = swipeId,
                    state = proposal.beforeState2, label = "AI 变量更新前",
                )
                if (saved is DomainResult.Err) return saved
                checkpoint = (saved as DomainResult.Ok).value
            } else {
                checkpoint = state2Engine.appendCheckpoint(
                    chatId = chatId, messageId = messageId, swipeId = swipeId,
                    state = proposal.beforeState2, label = "AI 变量更新前",
                )
            }
        } else {
            checkpoint = null
        }
        val service = stateService
        if (scope != null && service != null) {
            val rootWrite = service.updateRoot(scope, epoch) { root ->
                val updated = LinkedHashMap<String, JsonElement>(root)
                // Preserve namespace sibling metadata by replacing only the state field
                val existing2 = updated[XiaobaiStateService.STATE2_NAMESPACE] as? JsonObject
                val merged2 = LinkedHashMap<String, JsonElement>()
                existing2?.let { merged2.putAll(it) }
                merged2["version"] = JsonPrimitive(2)
                merged2["state"] = proposal.afterState2
                updated[XiaobaiStateService.STATE2_NAMESPACE] = JsonObject(merged2)

                val existing3 = updated[XiaobaiStateService.STATE3_NAMESPACE] as? JsonObject
                val merged3 = LinkedHashMap<String, JsonElement>()
                existing3?.let { merged3.putAll(it) }
                merged3["version"] = JsonPrimitive(3)
                merged3["state"] = proposal.afterState3
                updated[XiaobaiStateService.STATE3_NAMESPACE] = JsonObject(merged3)

                // Apply generic variable changes: keys removed from beforeVariables are removed,
                // keys in afterVariables are merged. Namespaces are never overwritten here.
                val reserved = setOf(XiaobaiStateService.STATE2_NAMESPACE, XiaobaiStateService.STATE3_NAMESPACE)
                val removedKeys = proposal.beforeVariables.keys - proposal.afterVariables.keys
                for (key in removedKeys) if (key !in reserved) updated.remove(key)
                for ((key, value) in proposal.afterVariables) if (key !in reserved) updated[key] = value
                JsonObject(updated)
            }
            if (rootWrite is DomainResult.Err) return rootWrite
        } else if (scope != null && service == null) {
            diagnostics += "未注入状态存储服务，本次更新仅记录在内存提交历史中"
        } else if (proposal.beforeState2 != proposal.afterState2 || proposal.beforeState3 != proposal.afterState3) {
            diagnostics += "未指定作用域，本次更新仅记录在内存提交历史中"
        }
        val commitId = "upd-" + commitCounter.incrementAndGet()
        val record = VariableUpdateCommit(
            id = commitId, chatId = chatId, messageId = messageId, swipeId = swipeId, createdAtEpochMs = now,
            beforeState2 = proposal.beforeState2, beforeState3 = proposal.beforeState3, beforeVariables = proposal.beforeVariables,
            afterState2 = proposal.afterState2, afterState3 = proposal.afterState3, afterVariables = proposal.afterVariables,
        )
        synchronized(commitsByChat) {
            val deque = commitsByChat.getOrPut(chatId) { ArrayDeque() }
            deque.addLast(record)
            while (deque.size > maxHistoryPerChat.coerceAtLeast(1)) deque.removeFirst()
        }
        return DomainResult.Ok(
            VariableUpdateCommitResult(
                commitId = commitId,
                previewOnly = false,
                beforeState2 = proposal.beforeState2,
                beforeState3 = proposal.beforeState3,
                beforeVariables = proposal.beforeVariables,
                afterState2 = proposal.afterState2,
                afterState3 = proposal.afterState3,
                afterVariables = proposal.afterVariables,
                sectionDiffs = proposal.sectionDiffs,
                diffs = proposal.diffs,
                checkpoint = checkpoint,
                committedAtEpochMs = now,
                diagnostics = diagnostics,
            )
        )
    }

    fun commitHistory(chatId: String): List<VariableUpdateCommit> = synchronized(commitsByChat) {
        commitsByChat[chatId]?.toList() ?: emptyList()
    }

    fun latestCommit(chatId: String): VariableUpdateCommit? = synchronized(commitsByChat) {
        commitsByChat[chatId]?.lastOrNull()
    }

    suspend fun rollbackLatest(
        chatId: String,
        scope: ScopeKey? = null,
        epoch: Long = 0L,
        stateService: XiaobaiStateService? = null,
    ): DomainResult<VariableUpdateCommit> {
        val record = synchronized(commitsByChat) {
            val deque = commitsByChat[chatId] ?: return@synchronized null
            val last = deque.removeLastOrNull()
            if (deque.isEmpty()) commitsByChat.remove(chatId)
            last
        } ?: return DomainResult.Err(DomainError.Validation("updater_no_commit", "没有可回滚的变量更新记录"))
        if (scope != null && stateService != null) {
            val restored = stateService.updateRoot(scope, epoch) { root ->
                val updated = LinkedHashMap<String, JsonElement>(root)
                val existing2 = updated[XiaobaiStateService.STATE2_NAMESPACE] as? JsonObject
                val merged2 = LinkedHashMap<String, JsonElement>()
                existing2?.let { merged2.putAll(it) }
                merged2["state"] = record.beforeState2
                updated[XiaobaiStateService.STATE2_NAMESPACE] = JsonObject(merged2)

                val existing3 = updated[XiaobaiStateService.STATE3_NAMESPACE] as? JsonObject
                val merged3 = LinkedHashMap<String, JsonElement>()
                existing3?.let { merged3.putAll(it) }
                merged3["state"] = record.beforeState3
                updated[XiaobaiStateService.STATE3_NAMESPACE] = JsonObject(merged3)

                val reserved = setOf(XiaobaiStateService.STATE2_NAMESPACE, XiaobaiStateService.STATE3_NAMESPACE)
                val addedKeys = record.afterVariables.keys - record.beforeVariables.keys
                for (key in addedKeys) if (key !in reserved) updated.remove(key)
                for ((key, value) in record.beforeVariables) if (key !in reserved) updated[key] = value
                JsonObject(updated)
            }
            if (restored is DomainResult.Err) return restored
        }
        return DomainResult.Ok(record)
    }

    companion object {
        const val SECTION_STATE2 = "state2"
        const val SECTION_STATE3 = "state3"
        const val SECTION_VARS = "variables"
        const val DEFAULT_MAX_HISTORY = 100

        private val THINK_BLOCK_REGEX = Regex("(?is)<think\\b[^>]*>[\\s\\S]*?</think\\s*>")
        private val THINK_UNCLOSED_REGEX = Regex("(?is)<think\\b[^>]*>[\\s\\S]*$")
        private val STATE3_BLOCK_REGEX = Regex("(?i)<state3\\b[^>]*>([\\s\\S]*?)</state3\\s*>")
        private val LWB_STATE3_BLOCK_REGEX = Regex("(?i)<lwb-state3\\b[^>]*>([\\s\\S]*?)</lwb-state3\\s*>")
        private val VARIABLES_BLOCK_REGEX = Regex("(?i)<variables\\b[^>]*>([\\s\\S]*?)</variables\\s*>")
        private val BLOCK_REGEX_BY_SECTION: List<Pair<String, Regex>> = listOf(
            SECTION_STATE3 to STATE3_BLOCK_REGEX,
            SECTION_STATE3 to LWB_STATE3_BLOCK_REGEX,
            SECTION_VARS to VARIABLES_BLOCK_REGEX,
        )
    }
}
