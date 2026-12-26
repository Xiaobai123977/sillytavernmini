package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ScopeKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.concurrent.ConcurrentHashMap

internal sealed interface XiaobaiPathSegment {
    data class Key(val value: String) : XiaobaiPathSegment
    data class Index(val value: Int) : XiaobaiPathSegment
}

/** Pure JSON path helpers shared by State 2 / State 3 engines. Never mutates caller snapshots. */
internal object XiaobaiStatePaths {
    fun parse(path: String): List<XiaobaiPathSegment>? {
        val text = path.trim()
        if (text.isEmpty()) return null
        val result = mutableListOf<XiaobaiPathSegment>()
        val token = StringBuilder()
        var i = 0
        fun flush() {
            if (token.isNotEmpty()) {
                result += XiaobaiPathSegment.Key(token.toString())
                token.setLength(0)
            }
        }
        while (i < text.length) {
            when (val c = text[i]) {
                '.' -> {
                    flush()
                    i++
                }
                '[' -> {
                    flush()
                    i++
                    while (i < text.length && text[i].isWhitespace()) i++
                    if (i >= text.length) return null
                    if (text[i] == '\'' || text[i] == '"') {
                        val quote = text[i++]
                        val key = StringBuilder()
                        while (i < text.length && text[i] != quote) {
                            if (text[i] == '\\' && i + 1 < text.length) i++
                            key.append(text[i++])
                        }
                        if (i >= text.length) return null
                        i++
                        while (i < text.length && text[i].isWhitespace()) i++
                        if (i >= text.length || text[i] != ']') return null
                        i++
                        result += XiaobaiPathSegment.Key(key.toString())
                    } else {
                        val end = text.indexOf(']', i)
                        if (end < 0) return null
                        val raw = text.substring(i, end).trim()
                        val index = raw.toIntOrNull()
                        if (index != null) {
                            if (index < 0) return null
                            result += XiaobaiPathSegment.Index(index)
                        } else if (raw.isNotEmpty()) {
                            result += XiaobaiPathSegment.Key(raw)
                        } else {
                            return null
                        }
                        i = end + 1
                    }
                    if (i < text.length && text[i] == '.') i++
                }
                else -> {
                    token.append(c)
                    i++
                }
            }
        }
        flush()
        return result.takeIf { it.isNotEmpty() }
    }

    fun format(segments: List<XiaobaiPathSegment>): String = buildString {
        segments.forEachIndexed { index, segment ->
            when (segment) {
                is XiaobaiPathSegment.Key -> {
                    if (index > 0) append('.')
                    append(segment.value)
                }
                is XiaobaiPathSegment.Index -> append('[').append(segment.value).append(']')
            }
        }
    }

    fun read(root: JsonElement?, path: String): JsonElement? {
        val segments = parse(path) ?: return null
        return read(root, segments)
    }

    fun read(root: JsonElement?, segments: List<XiaobaiPathSegment>): JsonElement? {
        var current: JsonElement? = root
        for (segment in segments) {
            current = when (val node = current) {
                is JsonObject -> (segment as? XiaobaiPathSegment.Key)?.let { node[it.value] }
                is JsonArray -> (segment as? XiaobaiPathSegment.Index)?.let { node.getOrNull(it.value) }
                else -> null
            }
            if (current == null) return null
        }
        return current
    }

    fun assign(root: JsonObject, path: String, value: JsonElement): JsonObject? {
        val segments = parse(path) ?: return null
        if (segments.firstOrNull() !is XiaobaiPathSegment.Key) return null
        if (segments.size > MAX_PATH_DEPTH) return null
        return assignRecursive(root, segments, 0, value) as? JsonObject
    }

    private fun assignRecursive(node: JsonElement?, segments: List<XiaobaiPathSegment>, depth: Int, value: JsonElement): JsonElement {
        val segment = segments[depth]
        val last = depth == segments.lastIndex
        return when (segment) {
            is XiaobaiPathSegment.Key -> {
                val map = LinkedHashMap<String, JsonElement>()
                (node as? JsonObject)?.let { map.putAll(it) }
                if (last) {
                    map[segment.value] = value
                } else {
                    map[segment.value] = assignRecursive(map[segment.value], segments, depth + 1, value)
                }
                JsonObject(map)
            }
            is XiaobaiPathSegment.Index -> {
                val list = mutableListOf<JsonElement>()
                (node as? JsonArray)?.let { list.addAll(it) }
                while (list.size <= segment.value) list.add(JsonNull)
                if (last) list[segment.value] = value
                else list[segment.value] = assignRecursive(list[segment.value], segments, depth + 1, value)
                JsonArray(list)
            }
        }
    }

    fun delete(root: JsonObject, path: String): Pair<JsonObject, JsonElement?> {
        val segments = parse(path) ?: return root to null
        if (segments.isEmpty() || segments.firstOrNull() !is XiaobaiPathSegment.Key || segments.size > MAX_PATH_DEPTH) return root to null
        val (newRoot, removed) = deleteRecursive(root, segments, 0)
        return ((newRoot as? JsonObject) ?: root) to removed
    }

    private fun deleteRecursive(node: JsonElement?, segments: List<XiaobaiPathSegment>, depth: Int): Pair<JsonElement?, JsonElement?> {
        val segment = segments[depth]
        val last = depth == segments.lastIndex
        return when (segment) {
            is XiaobaiPathSegment.Key -> {
                val obj = node as? JsonObject ?: return null to null
                if (last) {
                    if (!obj.containsKey(segment.value)) return null to null
                    val copy = LinkedHashMap(obj)
                    val old = copy.remove(segment.value)
                    return JsonObject(copy) to old
                }
                val (newChild, old) = deleteRecursive(obj[segment.value], segments, depth + 1)
                if (newChild == null && old == null) return null to null
                val copy = LinkedHashMap(obj)
                if (newChild == null) copy.remove(segment.value) else copy[segment.value] = newChild
                return JsonObject(copy) to old
            }
            is XiaobaiPathSegment.Index -> {
                val arr = node as? JsonArray ?: return null to null
                if (segment.value !in arr.indices) return null to null
                if (last) {
                    val copy = arr.toMutableList()
                    val old = copy.removeAt(segment.value)
                    return JsonArray(copy) to old
                }
                val (newChild, old) = deleteRecursive(arr[segment.value], segments, depth + 1)
                if (newChild == null && old == null) return null to null
                val copy = arr.toMutableList()
                if (newChild == null) copy.removeAt(segment.value) else copy[segment.value] = newChild
                return JsonArray(copy) to old
            }
        }
    }

    fun sameValue(left: JsonElement?, right: JsonElement?): Boolean {
        if (left == right) return true
        if (left == null || right == null) return false
        if (left is JsonArray && right is JsonArray) {
            if (left.size != right.size) return false
            return left.indices.all { sameValue(left[it], right[it]) }
        }
        if (left is JsonObject && right is JsonObject) {
            if (left.keys != right.keys) return false
            return left.keys.all { sameValue(left[it], right[it]) }
        }
        if (left is JsonPrimitive && right is JsonPrimitive) {
            if (!left.isString && !right.isString) {
                val a = left.doubleOrNull
                val b = right.doubleOrNull
                if (a != null && b != null) return a == b
                if (left.content == "null" && right.content == "null") return true
            }
            if (left.isString != right.isString) return false
            return left.content == right.content
        }
        return false
    }

    fun deepCopy(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { deepCopy(it.value) })
        is JsonArray -> JsonArray(element.map { deepCopy(it) })
        else -> element
    }

    fun deepMerge(base: JsonElement?, patch: JsonObject): JsonObject {
        val result = LinkedHashMap<String, JsonElement>()
        (base as? JsonObject)?.let { result.putAll(it) }
        for ((key, value) in patch) {
            val current = result[key]
            result[key] = if (current is JsonObject && value is JsonObject) deepMerge(current, value) else deepCopy(value)
        }
        return JsonObject(result)
    }

    const val MAX_PATH_DEPTH = 32
}

data class State2Operation(
    val type: String,
    val path: String,
    val value: JsonElement? = null,
    val min: Double? = null,
    val max: Double? = null,
)

data class State2Guard(
    val path: String,
    val type: String? = null,
    val min: Double? = null,
    val max: Double? = null,
    val maxLength: Int? = null,
    val enumValues: List<String> = emptyList(),
    val readOnly: Boolean = false,
) {
    internal fun matches(segments: List<XiaobaiPathSegment>): Boolean {
        val pattern = XiaobaiStatePaths.parse(path) ?: return false
        if (pattern.size != segments.size) return false
        for (i in pattern.indices) {
            val p = pattern[i]
            val actual = segments[i]
            when (p) {
                is XiaobaiPathSegment.Key -> {
                    if (p.value == "*") continue
                    if (actual !is XiaobaiPathSegment.Key || actual.value != p.value) return false
                }
                is XiaobaiPathSegment.Index -> {
                    if (p.value < 0) continue
                    if (actual !is XiaobaiPathSegment.Index || actual.value != p.value) return false
                }
            }
        }
        return true
    }
}

data class State2OperationResult(
    val index: Int,
    val operation: State2Operation,
    val applied: Boolean,
    val previous: JsonElement? = null,
    val current: JsonElement? = null,
    val errorCode: String? = null,
    val message: String? = null,
)

data class State2ExecutionOutcome(
    val state: JsonObject,
    val applied: List<State2OperationResult>,
    val rejected: List<State2OperationResult>,
    val diagnostics: List<String>,
    val changedPaths: List<String>,
    val diffs: List<VariableDiffEntry> = emptyList(),
)

data class State2Checkpoint(
    val id: String,
    val chatId: String,
    val messageId: String,
    val swipeId: String,
    val floor: Int = -1,
    val sequence: Long = 0L,
    val createdAtEpochMs: Long = 0L,
    val label: String? = null,
    val digest: String = "",
    val state: JsonObject = JsonObject(emptyMap()),
    val guards: List<State2Guard> = emptyList(),
)

data class State2Alignment(
    val chatId: String,
    val messageId: String,
    val swipeId: String,
    val aligned: Boolean,
    val restoredFromMessageId: String? = null,
    val restoredFromSwipeId: String? = null,
    val state: JsonObject,
    val needsRebuild: Boolean = false,
    val diagnostics: List<String> = emptyList(),
)

data class State2RebuildRecord(
    val messageId: String,
    val swipeId: String = "0",
    val floor: Int = -1,
    val text: String = "",
    val operations: List<State2Operation> = emptyList(),
)

data class State2RebuildStep(
    val messageId: String,
    val swipeId: String,
    val operationCount: Int,
    val appliedCount: Int,
    val rejectedCount: Int,
    val changedPaths: List<String>,
    val diagnostics: List<String>,
    val after: JsonObject,
)

data class State2RebuildPreview(
    val before: JsonObject,
    val after: JsonObject,
    val steps: List<State2RebuildStep>,
    val diffs: List<VariableDiffEntry>,
    val diagnostics: List<String>,
)

/**
 * State 2 (LittleWhiteBox_state2) executor:
 * - structured variable mutations with wildcard guards and bounds checks
 * - inline <state2> / <UpdateVariable> block extraction
 * - bounded per-chat checkpoints with floor/swipe alignment and rollback
 * - non-mutating rebuild preview across message history
 */
class XiaobaiState2Engine(
    private val stateService: XiaobaiStateService? = null,
    private val maxCheckpointsPerChat: Int = DEFAULT_MAX_CHECKPOINTS,
    private val maxOperationsPerMessage: Int = DEFAULT_MAX_OPERATIONS,
) {
    private val checkpointsByChat = ConcurrentHashMap<String, ArrayDeque<State2Checkpoint>>()
    private val sequenceCounter = java.util.concurrent.atomic.AtomicLong(0L)

    // ------------------------------------------------------------------ parsing

    fun extractState2Blocks(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val bounded = text.take(MAX_BLOCK_SOURCE_CHARS)
        val blocks = mutableListOf<String>()
        STATE2_BLOCK_REGEX.findAll(bounded).forEach { match ->
            if (blocks.size < MAX_BLOCKS_PER_TEXT) blocks += match.groupValues[1]
        }
        UPDATE_VARIABLE_BLOCK_REGEX.findAll(bounded).forEach { match ->
            if (blocks.size < MAX_BLOCKS_PER_TEXT) blocks += match.groupValues[1]
        }
        return blocks
    }

    fun parseResponse(text: String): DomainResult<List<State2Operation>> {
        val blocks = extractState2Blocks(text)
        val sources = if (blocks.isNotEmpty()) blocks else listOf(stripFences(text))
        val operations = mutableListOf<State2Operation>()
        for (source in sources) {
            val parsed = parseBlock(source) ?: return DomainResult.Err(
                DomainError.Validation("state2_parse_failed", "无法解析状态 2 更新内容")
            )
            operations += parsed
            if (operations.size > maxOperationsPerMessage) {
                return DomainResult.Err(
                    DomainError.Validation("state2_too_many_ops", "状态 2 更新操作超过上限 $maxOperationsPerMessage")
                )
            }
        }
        return DomainResult.Ok(operations)
    }

    /** Parses one block (JSON ops, JSON path map, or line DSL). Returns null only when text is malformed. */
    fun parseBlock(source: String): List<State2Operation>? {
        val text = stripFences(source).trim()
        if (text.isEmpty()) return emptyList()
        if (text.length > MAX_BLOCK_CHARS) return null
        val trimmed = text.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val element = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
            if (element != null) return parseJsonOperations(element)
        }
        return parseDslLines(text)
    }

    private fun parseJsonOperations(element: JsonElement): List<State2Operation>? {
        val out = mutableListOf<State2Operation>()
        fun addFromObject(obj: JsonObject): Boolean {
            val opKey = obj["op"]?.primitiveText() ?: obj["action"]?.primitiveText() ?: obj["type"]?.primitiveText()
            if (opKey != null) {
                val path = obj["path"]?.primitiveText() ?: obj["target"]?.primitiveText() ?: ""
                val op = toOperation(opKey, path, obj["value"] ?: obj["val"], obj["min"], obj["max"]) ?: return false
                out += op
                return true
            }
            val list = (obj["ops"] ?: obj["updates"] ?: obj["operations"]) as? JsonArray
            if (list != null) {
                for (item in list) {
                    val child = item as? JsonObject ?: return false
                    if (!addFromObject(child)) return false
                }
                return true
            }
            val section = obj["state2"] as? JsonObject
            if (section != null) return addFromObject(section)
            val setSection = obj["set"] as? JsonObject
            if (setSection != null && obj.size == 1) {
                var addedSet = false
                for ((key, value) in setSection) {
                    val segments = XiaobaiStatePaths.parse(key) ?: continue
                    if (segments.any { it is XiaobaiPathSegment.Key && it.value == "*" }) continue
                    out += State2Operation("set", key, value)
                    addedSet = true
                }
                return addedSet || setSection.isEmpty()
            }
            var added = false
            for ((key, value) in obj) {
                if (key.startsWith("_") || key.equals("comment", true)) continue
                val segments = XiaobaiStatePaths.parse(key) ?: continue
                if (segments.any { it is XiaobaiPathSegment.Key && it.value == "*" }) continue
                if (value is JsonObject) {
                    val nested = mutableListOf<State2Operation>()
                    val copy = LinkedHashMap(value)
                    copy["path"] = JsonPrimitive(key)
                    if (parseJsonOperationsInternal(JsonObject(copy), nested)) {
                        out += nested
                        added = true
                        continue
                    }
                }
                out += State2Operation("set", key, value)
                added = true
            }
            return added || obj.isEmpty()
        }
        when (element) {
            is JsonArray -> {
                for (item in element) {
                    val child = item as? JsonObject ?: return null
                    if (!addFromObject(child)) return null
                }
            }
            is JsonObject -> if (!addFromObject(element)) return null
            else -> return null
        }
        return out
    }

    private fun parseJsonOperationsInternal(obj: JsonObject, sink: MutableList<State2Operation>): Boolean {
        val opKey = obj["op"]?.primitiveText() ?: obj["action"]?.primitiveText() ?: obj["type"]?.primitiveText() ?: return false
        val path = obj["path"]?.primitiveText() ?: obj["target"]?.primitiveText() ?: ""
        val op = toOperation(opKey, path, obj["value"] ?: obj["val"], obj["min"], obj["max"]) ?: return false
        sink += op
        return true
    }

    private fun parseDslLines(text: String): List<State2Operation>? {
        val operations = mutableListOf<State2Operation>()
        val rawLines = text.lines()
        for (rawLine in rawLines) {
            var line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            if (line.startsWith("- ") || line.startsWith("* ")) line = line.substring(2).trim()
            if (line.isEmpty()) continue
            if (line.startsWith("{")) continue
            val commentIndex = line.indexOf(" //")
            if (commentIndex > 0) line = line.substring(0, commentIndex).trim()
            val parsed = parseDslLine(line) ?: return null
            operations += parsed
            if (operations.size > maxOperationsPerMessage) return null
        }
        return operations
    }

    private fun parseDslLine(line: String): State2Operation? {
        val space = line.indexOfFirst { it.isWhitespace() }
        val firstToken = (if (space < 0) line else line.substring(0, space)).lowercase()
        val knownOps = setOf("set", "add", "sub", "mul", "div", "toggle", "push", "remove", "delete", "del", "merge", "clamp", "inc", "dec")
        val compound = listOf("+=" to "add", "-=" to "sub", "*=" to "mul", "/=" to "div", "=" to "set")
            .firstOrNull { line.contains(" " + it.first + " ") || line.contains(it.first + " ") }
        if (firstToken !in knownOps) {
            if (compound != null) {
                val expectedOp = compound.second
                val marker = compound.first
                val idx = line.indexOf(marker)
                var path = line.substring(0, idx).trim()
                if (path.endsWith("+") || path.endsWith("-") || path.endsWith("*") || path.endsWith("/")) path = path.dropLast(1).trim()
                val valueText = line.substring(idx + marker.length).trim()
                val value = parseValue(valueText) ?: return null
                return toOperation(expectedOp, path, value, null, null)
            }
            val colon = line.indexOf(':')
            if (colon > 0) {
                val path = line.substring(0, colon).trim()
                val valueText = line.substring(colon + 1).trim()
                val value = parseValue(valueText) ?: return null
                return toOperation("set", path, value, null, null)
            }
            return null
        }
        val rest = if (space < 0) "" else line.substring(space).trim()
        if (rest.isEmpty()) return null
        return when (firstToken) {
            "toggle" -> toOperation("toggle", rest.trim().trim('"', '\'', '\u0060'), null, null, null)
            "delete", "del" -> toOperation("delete", rest.trim().trim('"', '\'', '\u0060'), null, null, null)
            else -> {
                var pathEnd = 0
                var depth = 0
                while (pathEnd < rest.length) {
                    val c = rest[pathEnd]
                    if (c == '[') depth++
                    if (c == ']') depth = maxOf(0, depth - 1)
                    if (depth == 0 && (c.isWhitespace() || c == '=' || c == ':' || c == '+' || c == '-')) break
                    pathEnd++
                }
                var path = rest.substring(0, pathEnd).trim().trim('"', '\'', '\u0060')
                var tail = rest.substring(pathEnd).trim()
                for (prefix in listOf("+=", "-=", "*=", "/=", "=", ":")) {
                    if (tail.startsWith(prefix)) {
                        tail = tail.substring(prefix.length).trim()
                        break
                    }
                }
                if (path.isEmpty()) return null
                when (firstToken) {
                    "clamp" -> {
                        val numbers = NUMBER_LIST_REGEX.findAll(tail).map { it.value.toDouble() }.toList()
                        if (numbers.size < 2) return null
                        return toOperation("clamp", path, null, JsonPrimitive(numbers[0]), JsonPrimitive(numbers[1]))
                    }
                    "merge" -> {
                        val value = parseValue(tail) ?: return null
                        return toOperation("merge", path, value, null, null)
                    }
                    else -> {
                        val value = if (tail.isEmpty()) null else parseValue(tail) ?: return null
                        return toOperation(firstToken, path, value, null, null)
                    }
                }
            }
        }
    }

    private fun toOperation(typeRaw: String, pathRaw: String, value: JsonElement?, minRaw: JsonElement?, maxRaw: JsonElement?): State2Operation? {
        val type = when (typeRaw.trim().lowercase()) {
            "set", "assign", "=" -> "set"
            "add", "inc", "increment", "+" -> "add"
            "sub", "dec", "decrement", "-" -> "sub"
            "mul", "multiply", "*" -> "mul"
            "div", "divide", "/" -> "div"
            "toggle", "flip" -> "toggle"
            "push", "append" -> "push"
            "remove", "pull" -> "remove"
            "delete", "del", "unset" -> "delete"
            "merge" -> "merge"
            "clamp" -> "clamp"
            else -> return null
        }
        val path = pathRaw.trim().trim('"', '\'', '\u0060')
        if (path.isEmpty()) return null
        val segments = XiaobaiStatePaths.parse(path) ?: return null
        if (segments.size > XiaobaiStatePaths.MAX_PATH_DEPTH) return null
        if (segments.any { it is XiaobaiPathSegment.Key && it.value == "*" }) return null
        val min = minRaw?.let { asDouble(it) } ?: value?.takeIf { type == "clamp" && it is JsonObject }?.let { asDouble((it as JsonObject)["min"]) }
        val max = maxRaw?.let { asDouble(it) } ?: value?.takeIf { type == "clamp" && it is JsonObject }?.let { asDouble((it as JsonObject)["max"]) }
        val effectiveValue = if (type == "clamp" && value is JsonObject) null else value
        return State2Operation(type, path, effectiveValue, min, max)
    }

    private fun parseValue(text: String): JsonElement? {
        val raw = text.trim().trimEnd(',', ';')
        if (raw.isEmpty()) return null
        if (raw.startsWith("{") || raw.startsWith("[")) {
            val json = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
            if (json != null) return json
            return XiaobaiVarResolver.parseYaml(raw)
        }
        if (raw.length >= 2 && ((raw.first() == '"' && raw.last() == '"') || (raw.first() == '\'' && raw.last() == '\''))) {
            return JsonPrimitive(raw.substring(1, raw.length - 1))
        }
        if (raw.equals("true", true)) return JsonPrimitive(true)
        if (raw.equals("false", true)) return JsonPrimitive(false)
        if (raw.equals("null", true) || raw == "~") return JsonNull
        raw.toLongOrNull()?.let { return JsonPrimitive(it) }
        raw.toDoubleOrNull()?.let { return JsonPrimitive(it) }
        return JsonPrimitive(raw)
    }

    private fun stripFences(source: String): String {
        val fence = "\u0060\u0060\u0060"
        var text = source.trim()
        if (text.startsWith(fence)) {
            val firstLineEnd = text.indexOf('\n')
            text = if (firstLineEnd < 0) text.removePrefix(fence) else text.substring(firstLineEnd + 1)
            val lastFence = text.lastIndexOf(fence)
            if (lastFence >= 0) text = text.substring(0, lastFence)
        }
        return text.trim()
    }

    private fun JsonElement.primitiveText(): String? = (this as? JsonPrimitive)?.contentOrNull?.trim()

    // ---------------------------------------------------------------- execution

    fun execute(
        state: JsonObject,
        operations: List<State2Operation>,
        guards: List<State2Guard> = emptyList(),
    ): State2ExecutionOutcome {
        var current = JsonObject(state.toMap())
        val applied = mutableListOf<State2OperationResult>()
        val rejected = mutableListOf<State2OperationResult>()
        val diagnostics = mutableListOf<String>()
        val changed = LinkedHashSet<String>()
        val limit = minOf(operations.size, maxOperationsPerMessage)
        for (index in operations.indices) {
            val operation = operations[index]
            if (index >= limit) {
                val message = "操作数量超过上限 $maxOperationsPerMessage，已忽略第 " + (index + 1) + " 条"
                rejected += State2OperationResult(index, operation, false, errorCode = "too_many_ops", message = message)
                diagnostics += message
                continue
            }
            val result = applyOne(current, operation, guards)
            if (result.applied) {
                current = (result.current as? JsonObject) ?: current
                applied += State2OperationResult(index, operation, true, result.previous, result.value, null, null)
                changed += operation.path.trim()
            } else {
                rejected += State2OperationResult(index, operation, false, result.previous, result.value, result.errorCode, result.message)
                diagnostics += "[" + operation.type + " " + operation.path + "] " + (result.message ?: result.errorCode ?: "被规则拒绝")
            }
        }
        return State2ExecutionOutcome(
            state = current,
            applied = applied,
            rejected = rejected,
            diagnostics = diagnostics,
            changedPaths = changed.toList(),
            diffs = XiaobaiStateDiff.compute(state, current),
        )
    }

    fun executeText(
        state: JsonObject,
        text: String,
        guards: List<State2Guard> = emptyList(),
    ): DomainResult<State2ExecutionOutcome> {
        val operations = parseResponse(text)
        if (operations is DomainResult.Err) return operations
        return DomainResult.Ok(execute(state, (operations as DomainResult.Ok).value, guards))
    }

    private data class SingleResult(
        val applied: Boolean,
        val previous: JsonElement?,
        val value: JsonElement?,
        val current: JsonElement?,
        val errorCode: String? = null,
        val message: String? = null,
    )

    private fun applyOne(state: JsonObject, op: State2Operation, guards: List<State2Guard>): SingleResult {
        val segments = XiaobaiStatePaths.parse(op.path) ?: return SingleResult(false, null, null, null, "invalid_path", "变量路径无效")
        if (segments.isEmpty() || segments.firstOrNull() !is XiaobaiPathSegment.Key) {
            return SingleResult(false, null, null, null, "invalid_path", "变量路径必须以根变量开头")
        }
        if (segments.size > XiaobaiStatePaths.MAX_PATH_DEPTH) {
            return SingleResult(false, null, null, null, "invalid_path", "变量路径层级过深")
        }
        val matchingGuards = guards.filter { it.matches(segments) }
        if (matchingGuards.any { it.readOnly }) {
            return SingleResult(false, XiaobaiStatePaths.read(state, segments), null, null, "rule_rejected", "该变量已被规则设为只读")
        }
        val previous = XiaobaiStatePaths.read(state, segments)
        var updatedRoot: JsonObject = state
        var newValueForGuard: JsonElement? = previous

        try {
            when (op.type) {
                "set" -> {
                    val value = op.value ?: return SingleResult(false, previous, null, null, "missing_value", "set 操作缺少赋值内容")
                    newValueForGuard = coerceForGuard(value, matchingGuards)
                    updatedRoot = XiaobaiStatePaths.assign(state, op.path, newValueForGuard)
                        ?: return SingleResult(false, previous, null, null, "invalid_path", "无法写入变量路径")
                }
                "add", "sub", "mul", "div" -> {
                    val operand = asDouble(op.value)
                        ?: return SingleResult(false, previous, null, null, "operation_failed", op.type + " 需要数值")
                    val base = numericOrNull(previous) ?: if (previous == null) 0.0 else {
                        return SingleResult(false, previous, null, null, "operation_failed", "当前值不是数值，无法执行 " + op.type)
                    }
                    val next = when (op.type) {
                        "add" -> base + operand
                        "sub" -> base - operand
                        "mul" -> base * operand
                        else -> {
                            if (operand == 0.0) return SingleResult(false, previous, null, null, "division_by_zero", "除数不能为 0")
                            base / operand
                        }
                    }
                    if (next.isNaN() || next.isInfinite()) {
                        return SingleResult(false, previous, null, null, "operation_failed", "计算结果不是有效数值")
                    }
                    val nextElement = numberElement(next)
                    newValueForGuard = coerceForGuard(nextElement, matchingGuards)
                    updatedRoot = XiaobaiStatePaths.assign(state, op.path, newValueForGuard)
                        ?: return SingleResult(false, previous, null, null, "invalid_path", "无法写入变量路径")
                }
                "toggle" -> {
                    val nextBool: Boolean = when (val p = previous) {
                        is JsonPrimitive -> when {
                            p.booleanOrNull != null -> !p.booleanOrNull!!
                            p.isString && p.content.equals("true", true) -> false
                            p.isString && p.content.equals("false", true) -> true
                            else -> return SingleResult(false, previous, null, null, "operation_failed", "当前值不是布尔值，无法切换")
                        }
                        null -> true
                        else -> return SingleResult(false, previous, null, null, "operation_failed", "当前值不是布尔值，无法切换")
                    }
                    val nextElement = JsonPrimitive(nextBool)
                    newValueForGuard = coerceForGuard(nextElement, matchingGuards)
                    updatedRoot = XiaobaiStatePaths.assign(state, op.path, newValueForGuard)
                        ?: return SingleResult(false, previous, null, null, "invalid_path", "无法写入变量路径")
                }
                "push" -> {
                    val value = op.value ?: return SingleResult(false, previous, null, null, "missing_value", "push 操作缺少追加内容")
                    val list = when (previous) {
                        null -> mutableListOf<JsonElement>()
                        is JsonArray -> previous.toMutableList()
                        else -> return SingleResult(false, previous, null, null, "operation_failed", "目标变量不是数组，无法追加")
                    }
                    if (list.size >= MAX_ARRAY_LENGTH) {
                        return SingleResult(false, previous, null, null, "array_limit", "数组长度超过上限 $MAX_ARRAY_LENGTH")
                    }
                    list += XiaobaiStatePaths.deepCopy(value)
                    val nextElement = JsonArray(list)
                    newValueForGuard = nextElement
                    updatedRoot = XiaobaiStatePaths.assign(state, op.path, nextElement)
                        ?: return SingleResult(false, previous, null, null, "invalid_path", "无法写入变量路径")
                }
                "remove" -> {
                    val value = op.value ?: return SingleResult(false, previous, null, null, "missing_value", "remove 操作缺少移除内容")
                    val arr = previous as? JsonArray
                        ?: return SingleResult(false, previous, null, null, "operation_failed", "目标变量不是数组，无法移除")
                    val list = arr.toMutableList()
                    var removedIndex = list.indexOfFirst { XiaobaiStatePaths.sameValue(it, value) }
                    if (removedIndex < 0) {
                        val indexValue = asDouble(value)?.takeIf { it == it.toLong().toDouble() }?.toInt()
                        if (indexValue != null && indexValue in list.indices) removedIndex = indexValue
                    }
                    if (removedIndex < 0) {
                        return SingleResult(false, previous, null, null, "not_found", "数组中没有要移除的内容")
                    }
                    list.removeAt(removedIndex)
                    val nextElement = JsonArray(list)
                    newValueForGuard = nextElement
                    updatedRoot = XiaobaiStatePaths.assign(state, op.path, nextElement)
                        ?: return SingleResult(false, previous, null, null, "invalid_path", "无法写入变量路径")
                }
                "delete" -> {
                    val (newRoot, removed) = XiaobaiStatePaths.delete(state, op.path)
                    if (removed == null) return SingleResult(true, null, newRoot, newRoot)
                    return SingleResult(true, removed, newRoot, newRoot)
                }
                "merge" -> {
                    val patch = op.value as? JsonObject
                        ?: return SingleResult(false, previous, null, null, "operation_failed", "merge 需要对象值")
                    if (previous != null && previous !is JsonObject) {
                        return SingleResult(false, previous, null, null, "operation_failed", "目标变量不是对象，无法合并")
                    }
                    val merged = XiaobaiStatePaths.deepMerge(previous, patch)
                    newValueForGuard = merged
                    updatedRoot = XiaobaiStatePaths.assign(state, op.path, merged)
                        ?: return SingleResult(false, previous, null, null, "invalid_path", "无法写入变量路径")
                }
                "clamp" -> {
                    val base = numericOrNull(previous)
                        ?: return SingleResult(false, previous, null, null, "operation_failed", "clamp 需要数值目标")
                    val guardMin = matchingGuards.mapNotNull { it.min }.maxOrNull()
                    val guardMax = matchingGuards.mapNotNull { it.max }.minOrNull()
                    val lower = op.min ?: guardMin
                    val upper = op.max ?: guardMax
                    if (lower == null && upper == null) {
                        return SingleResult(false, previous, null, null, "missing_bounds", "clamp 缺少上下限")
                    }
                    val clamped = base.coerceAtLeast(lower ?: Double.NEGATIVE_INFINITY).coerceAtMost(upper ?: Double.POSITIVE_INFINITY)
                    val nextElement = numberElement(clamped)
                    newValueForGuard = nextElement
                    updatedRoot = XiaobaiStatePaths.assign(state, op.path, nextElement)
                        ?: return SingleResult(false, previous, null, null, "invalid_path", "无法写入变量路径")
                }
                else -> return SingleResult(false, previous, null, null, "unknown_operation", "未知操作类型 " + op.type)
            }
        } catch (error: Exception) {
            return SingleResult(false, previous, null, null, "operation_failed", error.message ?: "操作失败")
        }

        for (guard in matchingGuards) {
            val value = XiaobaiStatePaths.read(updatedRoot, segments)
            val violation = validateGuard(guard, value)
            if (violation != null) {
                return SingleResult(false, previous, null, null, "rule_rejected", violation)
            }
        }
        val normalizedRoot = coerceNumericStrings(updatedRoot, matchingGuards, segments)
        val finalValue = XiaobaiStatePaths.read(normalizedRoot, segments)
        return SingleResult(true, previous, finalValue ?: newValueForGuard, normalizedRoot)
    }

    private fun coerceNumericStrings(root: JsonObject, guards: List<State2Guard>, segments: List<XiaobaiPathSegment>): JsonObject {
        if (guards.none { it.type == "number" }) return root
        val value = XiaobaiStatePaths.read(root, segments)
        if (value is JsonPrimitive && value.isString) {
            val num = value.content.trim().toDoubleOrNull()
            if (num != null) {
                return XiaobaiStatePaths.assign(root, XiaobaiStatePaths.format(segments), numberElement(num)) ?: root
            }
        }
        return root
    }

    private fun coerceForGuard(value: JsonElement, guards: List<State2Guard>): JsonElement {
        if (value is JsonPrimitive && value.isString && guards.any { it.type == "number" }) {
            val num = value.content.trim().toDoubleOrNull()
            if (num != null) return numberElement(num)
        }
        return value
    }

    private fun validateGuard(guard: State2Guard, value: JsonElement?): String? {
        if (value == null || value is JsonNull) {
            if (guard.type != null && guard.type != "null" && guard.type != "any") return "变量缺失，期望类型 " + guard.type
            return null
        }
        if (guard.type != null && guard.type != "any") {
            val actual = when (value) {
                is JsonObject -> "object"
                is JsonArray -> "array"
                is JsonPrimitive -> when {
                    value.isString -> "string"
                    value.content == "true" || value.content == "false" -> "boolean"
                    value.content == "null" -> "null"
                    value.doubleOrNull != null -> "number"
                    else -> "string"
                }
                else -> "unknown"
            }
            val allowed = if (guard.type == "number" && value is JsonPrimitive && value.isString) value.content.toDoubleOrNull() != null else actual == guard.type
            if (!allowed) return "类型不匹配，期望 " + guard.type + "，实际 " + actual
        }
        if (value is JsonPrimitive && !value.isString) {
            val numeric = value.doubleOrNull
            if (numeric != null) {
                if (guard.min != null && numeric < guard.min) return "数值低于下限 " + formatNumber(guard.min)
                if (guard.max != null && numeric > guard.max) return "数值高于上限 " + formatNumber(guard.max)
            }
        }
        if (value is JsonPrimitive && value.isString) {
            if (guard.min != null || guard.max != null) {
                val numeric = value.content.toDoubleOrNull()
                if (numeric != null) {
                    if (guard.min != null && numeric < guard.min) return "数值低于下限 " + formatNumber(guard.min)
                    if (guard.max != null && numeric > guard.max) return "数值高于上限 " + formatNumber(guard.max)
                }
            }
            if (guard.maxLength != null && value.content.length > guard.maxLength) return "字符串长度超过上限 " + guard.maxLength
            if (guard.enumValues.isNotEmpty() && value.content !in guard.enumValues) return "取值不在允许范围内"
        }
        if (value is JsonArray && guard.maxLength != null && value.size > guard.maxLength) return "数组长度超过上限 " + guard.maxLength
        if (value is JsonObject && guard.maxLength != null && value.size > guard.maxLength) return "对象字段数超过上限 " + guard.maxLength
        return null
    }

    // ---------------------------------------------------------------- rebuild

    fun previewRebuild(
        initialState: JsonObject,
        guards: List<State2Guard> = emptyList(),
        records: List<State2RebuildRecord>,
    ): DomainResult<State2RebuildPreview> {
        var replay = JsonObject(initialState.mapValues { XiaobaiStatePaths.deepCopy(it.value) })
        val before = replay
        val steps = mutableListOf<State2RebuildStep>()
        val diagnostics = mutableListOf<String>()
        for (record in records) {
            val operations = mutableListOf<State2Operation>()
            operations += record.operations
            if (record.text.isNotBlank()) {
                val parsed = parseResponse(record.text)
                if (parsed is DomainResult.Err) {
                    diagnostics += record.messageId + ": " + parsed.error.message
                } else {
                    operations += (parsed as DomainResult.Ok).value
                }
            }
            val outcome = execute(replay, operations, guards)
            replay = outcome.state
            if (outcome.diagnostics.isNotEmpty()) {
                diagnostics += outcome.diagnostics.map { record.messageId + ": " + it }
            }
            steps += State2RebuildStep(
                messageId = record.messageId,
                swipeId = record.swipeId,
                operationCount = operations.size,
                appliedCount = outcome.applied.size,
                rejectedCount = outcome.rejected.size,
                changedPaths = outcome.changedPaths,
                diagnostics = outcome.diagnostics,
                after = replay,
            )
        }
        return DomainResult.Ok(
            State2RebuildPreview(
                before = before,
                after = replay,
                steps = steps,
                diffs = XiaobaiStateDiff.compute(before, replay),
                diagnostics = diagnostics,
            )
        )
    }

    // ------------------------------------------------------------ checkpoints

    fun appendCheckpoint(
        chatId: String,
        messageId: String,
        swipeId: String = "0",
        state: JsonObject,
        guards: List<State2Guard> = emptyList(),
        label: String? = null,
        floor: Int = -1,
        createdAtEpochMs: Long = System.currentTimeMillis(),
    ): State2Checkpoint {
        val sequence = sequenceCounter.incrementAndGet()
        val checkpoint = State2Checkpoint(
            id = "s2-" + chatId + "-" + sequence,
            chatId = chatId,
            messageId = messageId,
            swipeId = swipeId,
            floor = floor,
            sequence = sequence,
            createdAtEpochMs = createdAtEpochMs,
            label = label,
            digest = digestState(state, guards),
            state = JsonObject(state.mapValues { XiaobaiStatePaths.deepCopy(it.value) }),
            guards = guards,
        )
        synchronized(checkpointsByChat) {
            val deque = checkpointsByChat.getOrPut(chatId) { ArrayDeque() }
            deque.addLast(checkpoint)
            while (deque.size > maxCheckpointsPerChat.coerceAtLeast(1)) deque.removeFirst()
        }
        return checkpoint
    }

    fun checkpoints(chatId: String): List<State2Checkpoint> = synchronized(checkpointsByChat) {
        checkpointsByChat[chatId]?.toList() ?: emptyList()
    }

    fun findCheckpoint(chatId: String, messageId: String, swipeId: String = "0"): State2Checkpoint? = synchronized(checkpointsByChat) {
        checkpointsByChat[chatId]?.lastOrNull { it.messageId == messageId && it.swipeId == swipeId }
    }

    fun latestCheckpoint(chatId: String): State2Checkpoint? = synchronized(checkpointsByChat) {
        checkpointsByChat[chatId]?.lastOrNull()
    }

    fun alignSwipe(chatId: String, messageId: String, swipeId: String, currentState: JsonObject): State2Alignment {
        val list = checkpoints(chatId)
        val exact = list.lastOrNull { it.messageId == messageId && it.swipeId == swipeId }
        if (exact != null) {
            return State2Alignment(
                chatId = chatId, messageId = messageId, swipeId = swipeId, aligned = true,
                restoredFromMessageId = exact.messageId, restoredFromSwipeId = exact.swipeId,
                state = JsonObject(exact.state), needsRebuild = false,
            )
        }
        val base = list.lastOrNull { it.messageId != messageId }
        return State2Alignment(
            chatId = chatId, messageId = messageId, swipeId = swipeId, aligned = false,
            restoredFromMessageId = base?.messageId, restoredFromSwipeId = base?.swipeId,
            state = base?.let { JsonObject(it.state) } ?: currentState,
            needsRebuild = true,
            diagnostics = listOf("未找到该候选人对应的状态检查点，将从最近检查点重建"),
        )
    }

    fun alignAfterDeleteFloors(chatId: String, remainingMessageIds: List<String>, currentState: JsonObject): State2Alignment {
        val keep = remainingMessageIds.toSet()
        var removedCount = 0
        val surviving = mutableListOf<State2Checkpoint>()
        synchronized(checkpointsByChat) {
            val deque = checkpointsByChat[chatId]
            if (deque != null) {
                val iter = deque.iterator()
                while (iter.hasNext()) {
                    val cp = iter.next()
                    if (cp.messageId.isBlank() || cp.messageId in keep) surviving += cp else { iter.remove(); removedCount++ }
                }
            }
        }
        val latest = surviving.lastOrNull()
        return State2Alignment(
            chatId = chatId, messageId = latest?.messageId.orEmpty(), swipeId = latest?.swipeId.orEmpty(),
            aligned = true, restoredFromMessageId = latest?.messageId, restoredFromSwipeId = latest?.swipeId,
            state = latest?.let { JsonObject(it.state) } ?: currentState,
            needsRebuild = latest == null,
            diagnostics = if (removedCount > 0) listOf("已清理 " + removedCount + " 个已删除楼层的检查点") else emptyList(),
        )
    }

    // ------------------------------------------------------- persistent store

    suspend fun loadState(scope: ScopeKey, epoch: Long): DomainResult<JsonObject?> {
        val service = stateService ?: return DomainResult.Ok(null)
        val snapshot = service.readState(scope, epoch, XiaobaiStateService.STATE2_NAMESPACE)
        if (snapshot is DomainResult.Err) return snapshot
        val root = (snapshot as DomainResult.Ok).value.value as? JsonObject ?: return DomainResult.Ok(null)
        return DomainResult.Ok(root["state"] as? JsonObject)
    }

    suspend fun loadPersistedCheckpoints(scope: ScopeKey, epoch: Long): DomainResult<List<State2Checkpoint>> {
        val service = stateService ?: return DomainResult.Ok(emptyList())
        val snapshot = service.readState(scope, epoch, XiaobaiStateService.STATE2_NAMESPACE)
        if (snapshot is DomainResult.Err) return snapshot
        val root = (snapshot as DomainResult.Ok).value.value as? JsonObject ?: return DomainResult.Ok(emptyList())
        return DomainResult.Ok(parseCheckpoints(root["checkpoints"]))
    }

    suspend fun saveState(
        scope: ScopeKey,
        epoch: Long,
        state: JsonObject,
        guards: List<State2Guard> = emptyList(),
    ): DomainResult<JsonObject> {
        val service = stateService ?: return DomainResult.Err(DomainError.Validation("state_service_unavailable", "状态存储服务不可用"))
        val snapshot = service.readState(scope, epoch, XiaobaiStateService.STATE2_NAMESPACE)
        if (snapshot is DomainResult.Err) return snapshot
        val existing = (snapshot as DomainResult.Ok).value.value as? JsonObject ?: JsonObject(emptyMap())
        val root = LinkedHashMap<String, JsonElement>()
        root.putAll(existing)
        root["version"] = JsonPrimitive(2)
        root["state"] = state
        root["guards"] = guardsToJson(guards)
        if (!root.containsKey("checkpoints")) root["checkpoints"] = JsonArray(emptyList())
        val write = service.writeState(scope, epoch, XiaobaiStateService.STATE2_NAMESPACE, JsonObject(root), 0L)
        if (write is DomainResult.Err) return write
        return when (val commit = (write as DomainResult.Ok).value) {
            is com.stmini.core.model.VariableCommitResult.Committed -> DomainResult.Ok(state)
            is com.stmini.core.model.VariableCommitResult.Conflict -> DomainResult.Err(DomainError.Conflict.of("xiaobai_state2", XiaobaiStateService.STATE2_NAMESPACE, setOf("revision"), "状态 2 写入冲突"))
            is com.stmini.core.model.VariableCommitResult.ExpiredEpoch -> DomainResult.Err(DomainError.AuthOrConfig("expired_epoch", "状态作用域周期已过期"))
        }
    }

    suspend fun persistCheckpoint(
        scope: ScopeKey,
        epoch: Long,
        chatId: String,
        messageId: String,
        swipeId: String = "0",
        state: JsonObject,
        guards: List<State2Guard> = emptyList(),
        label: String? = null,
        floor: Int = -1,
    ): DomainResult<State2Checkpoint> {
        val service = stateService
        if (service == null) return DomainResult.Ok(appendCheckpoint(chatId, messageId, swipeId, state, guards, label, floor))
        val snapshot = service.readState(scope, epoch, XiaobaiStateService.STATE2_NAMESPACE)
        if (snapshot is DomainResult.Err) return snapshot
        val existing = (snapshot as DomainResult.Ok).value.value as? JsonObject ?: JsonObject(emptyMap())
        val persisted = parseCheckpoints(existing["checkpoints"]).toMutableList()
        val sequence = maxOf(sequenceCounter.incrementAndGet(), (persisted.maxOfOrNull { it.sequence } ?: 0L) + 1L)
        val checkpoint = State2Checkpoint(
            id = "s2-" + chatId + "-" + sequence,
            chatId = chatId,
            messageId = messageId,
            swipeId = swipeId,
            floor = floor,
            sequence = sequence,
            createdAtEpochMs = System.currentTimeMillis(),
            label = label,
            digest = digestState(state, guards),
            state = JsonObject(state.mapValues { XiaobaiStatePaths.deepCopy(it.value) }),
            guards = guards,
        )
        persisted.add(checkpoint)
        val chatScoped = persisted.filter { it.chatId == chatId }
        val overflow = chatScoped.size - maxCheckpointsPerChat.coerceAtLeast(1)
        val trimmed = if (overflow > 0) {
            val dropIds = chatScoped.sortedBy { it.sequence }.take(overflow).map { it.id }.toSet()
            persisted.filterNot { it.id in dropIds }
        } else persisted
        val root = LinkedHashMap<String, JsonElement>()
        root.putAll(existing)
        root["version"] = JsonPrimitive(2)
        root["state"] = state
        root["guards"] = guardsToJson(guards)
        root["checkpoints"] = checkpointsToJson(trimmed)
        val write = service.writeState(scope, epoch, XiaobaiStateService.STATE2_NAMESPACE, JsonObject(root), 0L)
        if (write is DomainResult.Err) return write
        return when (val commit = (write as DomainResult.Ok).value) {
            is com.stmini.core.model.VariableCommitResult.Committed -> {
                synchronized(checkpointsByChat) {
                    val deque = checkpointsByChat.getOrPut(chatId) { ArrayDeque() }
                    deque.addLast(checkpoint)
                    while (deque.size > maxCheckpointsPerChat.coerceAtLeast(1)) deque.removeFirst()
                }
                DomainResult.Ok(checkpoint)
            }
            is com.stmini.core.model.VariableCommitResult.Conflict -> DomainResult.Err(DomainError.Conflict.of("xiaobai_state2", XiaobaiStateService.STATE2_NAMESPACE, setOf("revision"), "状态 2 检查点写入冲突"))
            is com.stmini.core.model.VariableCommitResult.ExpiredEpoch -> DomainResult.Err(DomainError.AuthOrConfig("expired_epoch", "状态作用域周期已过期"))
        }
    }

    suspend fun rollbackToCheckpoint(scope: ScopeKey, epoch: Long, checkpointId: String): DomainResult<JsonObject> {
        val service = stateService ?: return DomainResult.Err(DomainError.Validation("state_service_unavailable", "状态存储服务不可用"))
        val snapshot = service.readState(scope, epoch, XiaobaiStateService.STATE2_NAMESPACE)
        if (snapshot is DomainResult.Err) return snapshot
        val existing = (snapshot as DomainResult.Ok).value.value as? JsonObject ?: JsonObject(emptyMap())
        val persisted = parseCheckpoints(existing["checkpoints"])
        val checkpoint = persisted.firstOrNull { it.id == checkpointId }
            ?: return DomainResult.Err(DomainError.Validation("checkpoint_not_found", "未找到指定的状态检查点"))
        val root = LinkedHashMap<String, JsonElement>()
        root.putAll(existing)
        root["state"] = checkpoint.state
        root["guards"] = guardsToJson(checkpoint.guards)
        val write = service.writeState(scope, epoch, XiaobaiStateService.STATE2_NAMESPACE, JsonObject(root), 0L)
        if (write is DomainResult.Err) return write
        return when ((write as DomainResult.Ok).value) {
            is com.stmini.core.model.VariableCommitResult.Committed -> DomainResult.Ok(checkpoint.state)
            is com.stmini.core.model.VariableCommitResult.Conflict -> DomainResult.Err(DomainError.Conflict.of("xiaobai_state2", checkpointId, setOf("revision"), "回滚写入冲突"))
            is com.stmini.core.model.VariableCommitResult.ExpiredEpoch -> DomainResult.Err(DomainError.AuthOrConfig("expired_epoch", "状态作用域周期已过期"))
        }
    }

    // ------------------------------------------------------------ serialization

    internal fun parseCheckpoints(element: JsonElement?): List<State2Checkpoint> {
        val array = element as? JsonArray ?: return emptyList()
        return array.takeLast(maxCheckpointsPerChat.coerceAtLeast(1) * 4).mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return@mapNotNull null
            val state = obj["state"] as? JsonObject ?: JsonObject(emptyMap())
            State2Checkpoint(
                id = id,
                chatId = obj["chatId"]?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                messageId = obj["messageId"]?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                swipeId = obj["swipeId"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "0",
                floor = (obj["floor"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: -1,
                sequence = (obj["sequence"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                createdAtEpochMs = (obj["createdAtEpochMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                label = (obj["label"] as? JsonPrimitive)?.contentOrNull,
                digest = (obj["digest"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                state = state,
                guards = parseGuards(obj["guards"]),
            )
        }
    }

    internal fun checkpointsToJson(list: List<State2Checkpoint>): JsonArray = JsonArray(list.map { cp ->
        JsonObject(linkedMapOf(
            "id" to JsonPrimitive(cp.id),
            "chatId" to JsonPrimitive(cp.chatId),
            "messageId" to JsonPrimitive(cp.messageId),
            "swipeId" to JsonPrimitive(cp.swipeId),
            "floor" to JsonPrimitive(cp.floor),
            "sequence" to JsonPrimitive(cp.sequence),
            "createdAtEpochMs" to JsonPrimitive(cp.createdAtEpochMs),
            "label" to (cp.label?.let { JsonPrimitive(it) } ?: JsonNull),
            "digest" to JsonPrimitive(cp.digest),
            "state" to cp.state,
            "guards" to guardsToJson(cp.guards),
        ))
    })

    fun parseGuards(element: JsonElement?): List<State2Guard> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val path = obj["path"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return@mapNotNull null
            State2Guard(
                path = path,
                type = (obj["type"] as? JsonPrimitive)?.contentOrNull,
                min = (obj["min"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull(),
                max = (obj["max"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull(),
                maxLength = (obj["maxLength"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull(),
                enumValues = (obj["enum"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                readOnly = ((obj["readOnly"] as? JsonPrimitive)?.booleanOrNull) ?: false,
            )
        }
    }

    internal fun guardsToJson(guards: List<State2Guard>): JsonArray = JsonArray(guards.map { guard ->
        val map = linkedMapOf<String, JsonElement>()
        map["path"] = JsonPrimitive(guard.path)
        guard.type?.let { map["type"] = JsonPrimitive(it) }
        guard.min?.let { map["min"] = JsonPrimitive(it) }
        guard.max?.let { map["max"] = JsonPrimitive(it) }
        guard.maxLength?.let { map["maxLength"] = JsonPrimitive(it) }
        if (guard.enumValues.isNotEmpty()) map["enum"] = JsonArray(guard.enumValues.map { JsonPrimitive(it) })
        if (guard.readOnly) map["readOnly"] = JsonPrimitive(true)
        JsonObject(map)
    })

    private fun digestState(state: JsonObject, guards: List<State2Guard>): String {
        var hash = 1125899906842597L
        val text = state.toString() + "|" + guardsToJson(guards).toString()
        for (ch in text) hash = 31 * hash + ch.code
        return java.lang.Long.toHexString(hash)
    }

    private fun numericOrNull(value: JsonElement?): Double? = when (value) {
        is JsonPrimitive -> if (value.isString) value.content.trim().toDoubleOrNull() else value.doubleOrNull ?: value.content.toDoubleOrNull()
        else -> null
    }

    private fun asDouble(value: JsonElement?): Double? = when (value) {
        is JsonPrimitive -> if (value.isString) value.content.trim().toDoubleOrNull() else value.doubleOrNull ?: value.content.toDoubleOrNull()
        else -> null
    }

    private fun numberElement(value: Double): JsonPrimitive {
        if (!value.isFinite()) return JsonPrimitive(0)
        return if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 9.0E15) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
    }

    private fun formatNumber(value: Double): String = if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()

    companion object {
        const val DEFAULT_MAX_CHECKPOINTS = 100
        const val DEFAULT_MAX_OPERATIONS = 512
        const val MAX_ARRAY_LENGTH = 4096
        const val MAX_BLOCK_CHARS = 65_536
        const val MAX_BLOCK_SOURCE_CHARS = 262_144
        const val MAX_BLOCKS_PER_TEXT = 64

        private val STATE2_BLOCK_REGEX = Regex("(?i)<state2\\b[^>]*>([\\s\\S]*?)</state2\\s*>")
        private val UPDATE_VARIABLE_BLOCK_REGEX = Regex("(?i)<UpdateVariable\\b[^>]*>([\\s\\S]*?)</UpdateVariable\\s*>")
        private val NUMBER_LIST_REGEX = Regex("-?\\d+(?:\\.\\d+)?")
    }
}
