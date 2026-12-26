package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

data class VareventAction(
    val kind: String,
    val value: String,
    val path: String? = null,
    val payload: JsonElement? = null,
    val operations: List<State2Operation> = emptyList(),
)

data class VareventActionResult(
    val displays: List<String>,
    val slashCommands: List<String>,
    val setvarPaths: List<String>,
    val addvarPaths: List<String>,
    val state2Operations: List<State2Operation>,
    val state3Patches: List<JsonObject>,
    val state: JsonObject,
    val diagnostics: List<String>,
    val executedActions: List<VareventAction>,
)

data class VareventDryRun(
    val events: List<VareventEngine.EventDescriptor>,
    val winners: List<VareventEngine.Evaluation>,
    val display: String?,
    val actions: List<VareventAction>,
    val diagnostics: List<String>,
)

class VareventEngine {
    data class EventDescriptor(
        val order: Int,
        val id: String,
        val condition: String?,
        val variableTargets: List<String>,
        val actions: Map<String, String>,
        val rawPayload: String,
        val blockIndex: Int = 0,
    )
    data class VareventBlock(val events: List<EventDescriptor>)
    class ParsedVarevents internal constructor(val blocks: List<VareventBlock>) : AbstractList<EventDescriptor>() {
        private val flattened = blocks.flatMap { it.events }
        override val size: Int get() = flattened.size
        override fun get(index: Int): EventDescriptor = flattened[index]
    }
    data class Evaluation(
        val event: EventDescriptor,
        val matched: Boolean,
        val display: String?,
        val actions: List<VareventAction> = emptyList(),
    )

    fun parse(source: String): ParsedVarevents {
        val bounded = source.take(MAX_SOURCE_CHARS)
        val blocks = VAREVENT_BLOCK_REGEX.findAll(bounded)
        val output = mutableListOf<VareventBlock>()
        var order = 0
        blocks.forEachIndexed { blockIndex, block ->
            val body = block.groupValues[1]
            val sections = EVENT_SECTION_REGEX.findAll(body).toList()
            val events = mutableListOf<EventDescriptor>()
            sections.forEachIndexed { index, heading ->
                val start = heading.range.last + 1
                val end = sections.getOrNull(index + 1)?.range?.first ?: body.length
                val raw = body.substring(start, end).trim()
                val fields = linkedMapOf<String, String>()
                raw.lineSequence().forEach { line ->
                    val split = line.indexOf(':')
                    if (split > 0) {
                        val key = line.substring(0, split).trim()
                        val value = line.substring(split + 1).trim()
                        fields[key] = if (key.equals("condition", true)) unquoteCondition(value) else unquote(value)
                    }
                }
                val targets = VAR_CALL_REGEX
                    .findAll(fields["condition"].orEmpty()).map { it.groupValues[1] }.distinct().toList()
                events += EventDescriptor(order++, heading.groupValues[1], fields["condition"], targets,
                    fields.filterKeys { it !in setOf("condition", "once", "trigger") }, raw, blockIndex)
            }
            output += VareventBlock(events)
        }
        return ParsedVarevents(output)
    }

    /** Serializes events into a single editable <varevent> block; parse(format(events)) roundtrips. */
    fun formatVareventBlock(events: List<EventDescriptor>): String {
        val builder = StringBuilder("<varevent>\n")
        events.sortedBy { it.order }.forEachIndexed { index, event ->
            if (index > 0) builder.append('\n')
            builder.append("[event.").append(sanitizeId(event.id)).append("]\n")
            event.condition?.takeIf { it.isNotBlank() }?.let { condition ->
                builder.append("condition: ").append(sanitizeValue(condition)).append('\n')
            }
            for ((key, value) in event.actions) {
                if (key.equals("condition", true) || key.equals("once", true) || key.equals("trigger", true)) continue
                if (value.isBlank()) continue
                builder.append(sanitizeKey(key)).append(": ").append(sanitizeValue(value)).append('\n')
            }
        }
        builder.append("</varevent>")
        return builder.toString()
    }

    fun serialize(events: List<EventDescriptor>): String = formatVareventBlock(events)

    fun parseFormattedBlock(events: List<EventDescriptor>): String = formatVareventBlock(events)

    fun formatSingleEvent(event: EventDescriptor): String {
        val builder = StringBuilder()
        builder.append("[event.").append(sanitizeId(event.id)).append("]\n")
        event.condition?.takeIf { it.isNotBlank() }?.let { builder.append("condition: ").append(sanitizeValue(it)).append('\n') }
        for ((key, value) in event.actions) {
            if (key.equals("condition", true) || key.equals("once", true) || key.equals("trigger", true)) continue
            if (value.isBlank()) continue
            builder.append(sanitizeKey(key)).append(": ").append(sanitizeValue(value)).append('\n')
        }
        return builder.toString().trimEnd()
    }

    fun evaluate(events: ParsedVarevents, readPath: (String) -> JsonElement?): DomainResult<List<Evaluation>> =
        evaluateBlocks(events.blocks, readPath)

    fun evaluate(events: List<EventDescriptor>, readPath: (String) -> JsonElement?): DomainResult<List<Evaluation>> =
        evaluateBlocks(listOf(VareventBlock(events)), readPath)

    private fun evaluateBlocks(blocks: List<VareventBlock>, readPath: (String) -> JsonElement?): DomainResult<List<Evaluation>> {
        val result = mutableListOf<Evaluation>()
        for (block in blocks) {
            for (event in block.events.asReversed()) {
                if (event.actions.values.all(String::isBlank)) continue
                val condition = event.condition
                val matched = if (condition.isNullOrBlank()) true else try {
                    ConditionParser(condition, readPath).parse()
                } catch (error: UnsupportedOperationException) {
                    return DomainResult.Err(DomainError.Validation("varevent_unsupported_condition", error.message ?: "Unsupported varevent condition"))
                } catch (error: IllegalArgumentException) {
                    return DomainResult.Err(DomainError.Validation("varevent_invalid_condition", error.message ?: "Invalid varevent condition"))
                }
                if (matched) {
                    result += Evaluation(event, true, event.actions["display"], parseActions(event))
                    break
                }
            }
        }
        return DomainResult.Ok(result)
    }

    /** Dry-run test used by the visual editor: parse, evaluate and expand actions without side effects. */
    fun dryRun(source: String, readPath: (String) -> JsonElement?): DomainResult<VareventDryRun> {
        val parsed = parse(source)
        val evaluated = evaluate(parsed, readPath)
        if (evaluated is DomainResult.Err) return evaluated
        val winners = (evaluated as DomainResult.Ok).value
        val actions = winners.flatMap { it.actions }
        val display = winners.mapNotNull { it.display?.takeIf { text -> text.isNotBlank() } }
            .takeIf { it.isNotEmpty() }?.joinToString("\n")
        val diagnostics = mutableListOf<String>()
        if (parsed.isEmpty()) diagnostics += "未发现 <varevent> 事件区块"
        else if (winners.isEmpty()) diagnostics += "没有事件满足触发条件"
        return DomainResult.Ok(VareventDryRun(parsed.toList(), winners, display, actions, diagnostics))
    }

    fun parseActions(event: EventDescriptor): List<VareventAction> {
        val output = mutableListOf<VareventAction>()
        var count = 0
        for ((key, rawValue) in event.actions) {
            if (count >= MAX_ACTIONS_PER_EVENT) break
            val value = rawValue.trim()
            if (value.isEmpty()) continue
            when (key.trim().lowercase()) {
                "display" -> {
                    output += VareventAction("display", unquote(value))
                    count++
                }
                "setvar" -> {
                    val assignment = parseAssignment(value)
                    if (assignment != null) {
                        val parsedValue = parseActionValue(assignment.second)
                        output += VareventAction("setvar", assignment.second, assignment.first, parsedValue)
                        count++
                    }
                }
                "addvar" -> {
                    val assignment = parseAssignment(value)
                    if (assignment != null) {
                        val parsedValue = parseActionValue(assignment.second)
                        output += VareventAction("addvar", assignment.second, assignment.first, parsedValue)
                        count++
                    }
                }
                "state2" -> {
                    val ops = parseState2Ops(value)
                    output += VareventAction("state2", unquote(value), null, null, ops)
                    count++
                }
                "state3" -> {
                    val trimmed = unquote(value).trim()
                    val json = if (trimmed.startsWith("{")) runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject else null
                    val ops = if (json == null) parseState2Ops(trimmed) else emptyList()
                    output += VareventAction("state3", trimmed, null, json, ops)
                    count++
                }
                "slash" -> {
                    output += VareventAction("slash", unquote(value).trim().removePrefix("/"))
                    count++
                }
            }
        }
        return output
    }

    /** Applies display/setvar/addvar/state2/state3/slash actions deterministically to a bounded working state. */
    fun applyActions(
        actions: List<VareventAction>,
        initialState: JsonObject = JsonObject(emptyMap()),
        state2Engine: XiaobaiState2Engine = XiaobaiState2Engine(),
    ): VareventActionResult {
        var state = JsonObject(initialState.mapValues { XiaobaiStatePaths.deepCopy(it.value) })
        val displays = mutableListOf<String>()
        val slashes = mutableListOf<String>()
        val setvarPaths = mutableListOf<String>()
        val addvarPaths = mutableListOf<String>()
        val state2Ops = mutableListOf<State2Operation>()
        val state3Patches = mutableListOf<JsonObject>()
        val diagnostics = mutableListOf<String>()
        val executed = mutableListOf<VareventAction>()
        for (action in actions.take(MAX_ACTIONS_PER_EVENT * 2)) {
            when (action.kind) {
                "display" -> {
                    displays += action.value
                    executed += action
                }
                "setvar" -> {
                    val path = action.path
                    if (path.isNullOrBlank()) {
                        diagnostics += "setvar 缺少变量路径：" + action.value
                    } else {
                        val value = action.payload ?: JsonPrimitive(action.value)
                        val assigned = XiaobaiStatePaths.assign(state, path, XiaobaiStatePaths.deepCopy(value))
                        if (assigned == null) diagnostics += "setvar 无法写入路径：" + path
                        else {
                            state = assigned
                            setvarPaths += path
                            executed += action
                        }
                    }
                }
                "addvar" -> {
                    val path = action.path
                    if (path.isNullOrBlank()) {
                        diagnostics += "addvar 缺少变量路径：" + action.value
                    } else {
                        val current = XiaobaiStatePaths.read(state, path)
                        val numeric = action.payload?.let { asNumber(it) }
                        if (numeric != null) {
                            val base = asNumber(current) ?: 0.0
                            val assigned = XiaobaiStatePaths.assign(state, path, numberElement(base + numeric))
                            if (assigned == null) diagnostics += "addvar 无法写入路径：" + path
                            else {
                                state = assigned
                                addvarPaths += path
                                executed += action
                            }
                        } else {
                            val suffix = action.payload?.let { scalarText(it) } ?: action.value
                            val base = scalarText(current)
                            val assigned = XiaobaiStatePaths.assign(state, path, JsonPrimitive(base + suffix))
                            if (assigned == null) diagnostics += "addvar 无法写入路径：" + path
                            else {
                                state = assigned
                                addvarPaths += path
                                executed += action
                            }
                        }
                    }
                }
                "state2" -> {
                    val operations = action.operations
                    if (operations.isEmpty()) {
                        diagnostics += "state2 动作没有可执行的操作"
                    } else {
                        val outcome = state2Engine.execute(state, operations)
                        state = outcome.state
                        state2Ops += outcome.applied.map { it.operation }
                        diagnostics += outcome.diagnostics
                        executed += action
                    }
                }
                "state3" -> {
                    if (action.payload is JsonObject) {
                        val patch = action.payload
                        state3Patches += patch
                        var current = state
                        for ((key, value) in patch) {
                            current = XiaobaiStatePaths.assign(current, key, XiaobaiStatePaths.deepCopy(value)) ?: current
                        }
                        state = current
                        executed += action
                    } else if (action.operations.isNotEmpty()) {
                        val outcome = state2Engine.execute(state, action.operations)
                        state = outcome.state
                        state2Ops += outcome.applied.map { it.operation }
                        diagnostics += outcome.diagnostics
                        executed += action
                    } else {
                        diagnostics += "state3 动作内容无法解析"
                    }
                }
                "slash" -> {
                    val command = action.value.trim()
                    if (command.isNotEmpty()) {
                        slashes += command
                        executed += action
                    }
                }
            }
        }
        return VareventActionResult(
            displays = displays,
            slashCommands = slashes,
            setvarPaths = setvarPaths,
            addvarPaths = addvarPaths,
            state2Operations = state2Ops,
            state3Patches = state3Patches,
            state = state,
            diagnostics = diagnostics,
            executedActions = executed,
        )
    }

    private fun parseAssignment(value: String): Pair<String, String>? {
        val text = value.trim()
        if (text.isEmpty()) return null
        var quote: Char? = null
        var splitIndex = -1
        for (i in text.indices) {
            val c = text[i]
            if (quote != null) {
                if (c == quote) quote = null
                continue
            }
            if (c == '\'' || c == '"') {
                quote = c
                continue
            }
            if (c == '=' || c == ':') {
                splitIndex = i
                break
            }
        }
        if (splitIndex <= 0) return null
        val path = text.substring(0, splitIndex).trim().trim('"', '\'', '\u0060')
        val raw = text.substring(splitIndex + 1).trim()
        if (path.isEmpty()) return null
        return path to raw
    }

    private fun parseActionValue(text: String): JsonElement {
        val raw = unquote(text.trim())
        if (raw.equals("true", true)) return JsonPrimitive(true)
        if (raw.equals("false", true)) return JsonPrimitive(false)
        if (raw.equals("null", true) || raw == "~") return JsonNull
        if (raw.startsWith("{") || raw.startsWith("[")) {
            runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.let { return it }
        }
        raw.toLongOrNull()?.let { return JsonPrimitive(it) }
        raw.toDoubleOrNull()?.let { return JsonPrimitive(it) }
        return JsonPrimitive(raw)
    }

    private fun parseState2Ops(text: String): List<State2Operation> {
        val engine = XiaobaiState2Engine()
        val raw = unquote(text.trim())
        val result = engine.parseResponse(raw)
        return when (result) {
            is DomainResult.Ok -> result.value
            is DomainResult.Err -> emptyList()
        }
    }

    private fun asNumber(element: JsonElement?): Double? = when (element) {
        is JsonPrimitive -> if (element.isString) element.content.trim().toDoubleOrNull() else element.content.toDoubleOrNull()
        else -> null
    }

    private fun scalarText(element: JsonElement?): String = when (element) {
        null, is JsonNull -> ""
        is JsonPrimitive -> if (element.isString) element.content else element.content
        else -> element.toString()
    }

    private fun numberElement(value: Double): JsonElement {
        if (!value.isFinite()) return JsonPrimitive(0)
        return if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 9.0E15) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
    }

    private fun unquote(value: String): String {
        val trimmed = value.trim()
        return if (trimmed.length >= 2 && trimmed.first() in "\"'" && trimmed.last() == trimmed.first()) trimmed.substring(1, trimmed.length - 1) else trimmed
    }

    private fun unquoteCondition(value: String): String {
        val trimmed = value.trim()
        if (trimmed.length < 2) return trimmed
        val first = trimmed.first()
        if (first !in "\"'" || trimmed.last() != first) return trimmed
        val inner = trimmed.substring(1, trimmed.length - 1)
        // Keep outer quotes when the expression itself contains the same quote character
        if (inner.contains(first)) return trimmed
        return inner
    }

    private fun sanitizeId(id: String): String = id.replace(Regex("[\\r\\n\\[\\]]"), "_").trim().ifBlank { "event" }

    private fun sanitizeKey(key: String): String = key.replace(Regex("[\\r\\n:]"), "_").trim()

    private fun sanitizeValue(value: String): String = value.replace("\r", " ").replace("\n", " ").trim()

    private class ConditionParser(private val source: String, private val readPath: (String) -> JsonElement?) {
        private val tokens = CONDITION_TOKEN_REGEX
            .findAll(source).map { it.value }.toList()
        private var index = 0
        fun parse(): Boolean {
            if (tokens.isEmpty()) throw UnsupportedOperationException("Unsupported varevent condition syntax")
            val value = parseOr()
            if (index != tokens.size) throw UnsupportedOperationException("Unsupported varevent condition near '" + tokens[index] + "'")
            return truth(value)
        }
        private fun parseOr(): Any? {
            var value = parseAnd()
            while (take("||")) {
                val right = parseAnd()
                value = truth(value) || truth(right)
            }
            return value
        }
        private fun parseAnd(): Any? {
            var value = parseCompare()
            while (take("&&")) {
                val right = parseCompare()
                value = truth(value) && truth(right)
            }
            return value
        }
        private fun parseCompare(): Any? {
            var left = parseUnary()
            while (index < tokens.size) {
                val token = tokens[index]
                when (token) {
                    ">", "<", ">=", "<=", "==", "!=" -> {
                        index++
                        val right = parseUnary()
                        left = compareValues(left, right, token)
                    }
                    "contains" -> {
                        index++
                        val right = parseUnary()
                        left = containsValue(left, right)
                    }
                    "in" -> {
                        index++
                        val right = parseUnary()
                        left = containsValue(right, left)
                    }
                    else -> return left
                }
            }
            return left
        }
        private fun parseUnary(): Any? {
            if (take("!") || take("not")) return !truth(parseUnary())
            return parseAtom()
        }
        private fun parseAtom(): Any? {
            if (take("(")) { val value = parseOr(); if (!take(")")) throw IllegalArgumentException("Missing ')' in varevent condition"); return value }
            if (index >= tokens.size) throw IllegalArgumentException("Incomplete varevent condition")
            val token = tokens[index++]
            if (token.startsWith("var")) {
                val path = QUOTED_VAR_PATH_REGEX.find(token)?.groupValues?.get(1) ?: throw IllegalArgumentException("Invalid var() expression")
                val value = readPath(path)
                return if (token.endsWith(".length")) when (value) {
                    is JsonArray -> value.size
                    is JsonObject -> value.size
                    else -> throw UnsupportedOperationException(".length requires a YAML/JSON array or object")
                } else primitive(value)
            }
            if (token.equals("contains", true)) {
                if (!take("(")) return true
                val haystack = parseOr()
                if (take(",")) {
                    val needle = parseOr()
                    if (!take(")")) throw IllegalArgumentException("Missing ')' in contains()")
                    return containsValue(haystack, needle)
                }
                if (!take(")")) throw IllegalArgumentException("Missing ')' in contains()")
                return truth(haystack)
            }
            return when {
                token.equals("true", true) -> true
                token.equals("false", true) -> false
                token.firstOrNull() in listOf('\'', '"') -> token.substring(1, token.length - 1)
                token.toDoubleOrNull() != null -> token.toDouble()
                else -> throw UnsupportedOperationException("Unsupported varevent token '" + token + "'")
            }
        }
        private fun compareValues(left: Any?, right: Any?, operator: String): Any? {
            val a = number(left)
            val b = number(right)
            val bothNumeric = !a.isNaN() && !b.isNaN() && (left is Number || left is String) && (right is Number || right is String)
            return when (operator) {
                ">" -> if (bothNumeric) a > b else textOf(left).compareTo(textOf(right)) > 0
                "<" -> if (bothNumeric) a < b else textOf(left).compareTo(textOf(right)) < 0
                ">=" -> if (bothNumeric) a >= b else textOf(left).compareTo(textOf(right)) >= 0
                "<=" -> if (bothNumeric) a <= b else textOf(left).compareTo(textOf(right)) <= 0
                "==" -> if (left is Number && right is Number) a == b else if (left is Boolean || right is Boolean) truth(left) == truth(right) else if (bothNumeric && left !is Boolean && right !is Boolean) a == b else left == right
                else -> if (left is Number && right is Number) a != b else if (left is Boolean || right is Boolean) truth(left) != truth(right) else if (bothNumeric && left !is Boolean && right !is Boolean) a != b else left != right
            }
        }
        private fun containsValue(haystack: Any?, needle: Any?): Boolean {
            return when (haystack) {
                null -> false
                is Boolean -> truth(haystack) && truth(needle) || (!truth(haystack) && !truth(needle))
                is String -> haystack.contains(textOf(needle))
                is JsonArray -> haystack.any { element ->
                    when (val p = element as? JsonPrimitive) {
                        null -> false
                        else -> if (p.isString) p.content == textOf(needle) else primitive(p)?.let { it == needle || textOf(it) == textOf(needle) } ?: false
                    }
                }
                is JsonObject -> haystack.containsKey(textOf(needle))
                is List<*> -> haystack.any { it == needle || textOf(it) == textOf(needle) }
                is Map<*, *> -> haystack.keys.any { it.toString() == textOf(needle) }
                else -> textOf(haystack).contains(textOf(needle))
            }
        }
        private fun take(token: String): Boolean = if (tokens.getOrNull(index)?.equals(token, true) == true) { index++; true } else false
        private fun primitive(value: JsonElement?): Any? = when (value) {
            is JsonPrimitive -> value.booleanOrNull ?: value.content.toDoubleOrNull() ?: value.contentOrNull
            null -> null
            else -> value.toString()
        }
        private fun truth(value: Any?): Boolean = when (value) {
            is Boolean -> value
            is Number -> value.toDouble() != 0.0
            null -> false
            else -> value.toString().isNotEmpty()
        }
        private fun number(value: Any?): Double = (value as? Number)?.toDouble() ?: value?.toString()?.toDoubleOrNull() ?: Double.NaN
        private fun textOf(value: Any?): String = when (value) {
            null -> ""
            is Number -> if (value.toDouble() == value.toLong().toDouble()) value.toLong().toString() else value.toString()
            else -> value.toString()
        }
    }

    private companion object {
        const val MAX_SOURCE_CHARS = 262_144
        const val MAX_ACTIONS_PER_EVENT = 64
        val VAREVENT_BLOCK_REGEX = Regex("<varevent\\b[^>]*>([\\s\\S]*?)</varevent>", RegexOption.IGNORE_CASE)
        val EVENT_SECTION_REGEX = Regex("(?m)^\\s*\\[event\\.([^\\]]+)\\]\\s*$")
        val VAR_CALL_REGEX = Regex("var\\s*\\(\\s*[\\u0060'\"]([^\\u0060'\"]+)[\\u0060'\"]\\s*\\)")
        val CONDITION_TOKEN_REGEX = Regex(
            "var\\s*\\(\\s*[\\u0060'\"]([^\\u0060'\"]+)[\\u0060'\"]\\s*\\)(?:\\.length)?|&&|\\|\\||>=|<=|==|!=|>|<|\\(|\\)|,|contains|in|not|!|-?\\d+(?:\\.\\d+)?|true|false|'[^']*'|\"[^\"]*\"",
            RegexOption.IGNORE_CASE,
        )
        val QUOTED_VAR_PATH_REGEX = Regex("[\\u0060'\"]([^\\u0060'\"]+)[\\u0060'\"]")
    }
}
