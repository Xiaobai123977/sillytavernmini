package com.stmini.core.engine.ejs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Lenient JSON repair/parsing (`parseJSON`), RFC 6902 JSON Patch (`jsonPatch`),
 * and lightweight YAML parsing for `@@initial_variables` World Info entries.
 */
object EjsJsonPatch {
    private val strictJson = Json { ignoreUnknownKeys = true }

    private val FENCE_OPEN_REGEX = Regex("""^[ \t]*```[a-zA-Z0-9_-]*[ \t]*\r?\n""")
    private val FENCE_CLOSE_REGEX = Regex("""\r?\n[ \t]*```[ \t]*$""")
    private val FENCE_EXTRACT_REGEX = Regex("""```(?:json|json5|jsonc|yaml|yml)?[ \t]*\r?\n([\s\S]*?)\r?\n[ \t]*```""")

    /**
     * Parses potentially messy LLM-generated JSON (with Markdown code fences, comments,
     * single-quoted strings, unquoted object keys, trailing commas, Python/JS literals) into [EjsValue].
     */
    fun parseJsonLenient(raw: String): EjsValue {
        val repaired = repairJson(raw)
        val element = try {
            strictJson.parseToJsonElement(repaired)
        } catch (e: Exception) {
            throw EjsRuntimeException("Failed to parse JSON: ${e.message}", cause = e)
        }
        return EjsValues.fromJsonElement(element)
    }

    /**
     * Parses potentially messy JSON into a [JsonElement].
     */
    fun parseJsonElementLenient(raw: String): JsonElement =
        EjsValues.toJsonElement(parseJsonLenient(raw))

    /**
     * Repairs common non-standard JSON constructs into strict RFC 8259 JSON.
     */
    fun repairJson(raw: String): String {
        var text = raw.trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return text

        // 1. Strip markdown code fence if wrapped or embedded
        if (text.startsWith("```")) {
            text = FENCE_OPEN_REGEX.replaceFirst(text, "")
            text = FENCE_CLOSE_REGEX.replaceFirst(text, "").trim()
        } else {
            val fenced = FENCE_EXTRACT_REGEX.find(text)
            if (fenced != null && !text.startsWith("{") && !text.startsWith("[")) {
                text = fenced.groupValues[1].trim()
            }
        }

        // 2. Scan character by character: strip comments, convert single quotes, quote unquoted keys,
        //    convert Python/JS bareword literals (True/False/None/undefined)
        val pass1 = normalizeTokens(text)

        // 3. Remove trailing commas before `}` or `]`
        return stripTrailingCommas(pass1).trim()
    }

    private fun normalizeTokens(input: String): String {
        val out = StringBuilder(input.length + 32)
        val len = input.length
        var i = 0

        fun prevNonWsChar(): Char {
            for (j in out.length - 1 downTo 0) {
                val c = out[j]
                if (!c.isWhitespace()) return c
            }
            return '\u0000'
        }

        while (i < len) {
            val ch = input[i]

            // Double-quoted string: preserve escapes, escape raw control chars
            if (ch == '"') {
                out.append('"')
                i++
                while (i < len) {
                    val c = input[i]
                    if (c == '\\' && i + 1 < len) {
                        val next = input[i + 1]
                        if (next == '\'') {
                            out.append('\'')
                        } else {
                            out.append('\\').append(next)
                        }
                        i += 2
                        continue
                    }
                    if (c == '"') {
                        out.append('"')
                        i++
                        break
                    }
                    when (c) {
                        '\n' -> out.append("\\n")
                        '\r' -> out.append("\\r")
                        '\t' -> out.append("\\t")
                        else -> out.append(c)
                    }
                    i++
                }
                continue
            }

            // Single-quoted string -> double-quoted string
            if (ch == '\'') {
                out.append('"')
                i++
                while (i < len) {
                    val c = input[i]
                    if (c == '\\' && i + 1 < len) {
                        val next = input[i + 1]
                        when (next) {
                            '\'' -> out.append('\'')
                            '"' -> out.append("\\\"")
                            else -> out.append('\\').append(next)
                        }
                        i += 2
                        continue
                    }
                    if (c == '\'') {
                        out.append('"')
                        i++
                        break
                    }
                    when (c) {
                        '"' -> out.append("\\\"")
                        '\n' -> out.append("\\n")
                        '\r' -> out.append("\\r")
                        '\t' -> out.append("\\t")
                        else -> out.append(c)
                    }
                    i++
                }
                continue
            }

            // Line comment `// ...`
            if (ch == '/' && i + 1 < len && input[i + 1] == '/') {
                i += 2
                while (i < len && input[i] != '\n') i++
                continue
            }

            // Block comment `/* ... */`
            if (ch == '/' && i + 1 < len && input[i + 1] == '*') {
                i += 2
                while (i + 1 < len && !(input[i] == '*' && input[i + 1] == '/')) i++
                if (i + 1 < len) i += 2
                continue
            }

            // Unquoted identifier: could be object key (followed by ':') or bareword literal
            if (isBareIdentStart(ch)) {
                val start = i
                i++
                while (i < len && isBareIdentPart(input[i])) i++
                val word = input.substring(start, i)

                var look = i
                while (look < len && input[look].isWhitespace()) look++
                val isKeyPosition = look < len && input[look] == ':' && prevNonWsChar().let { it == '{' || it == ',' }

                if (isKeyPosition) {
                    out.append('"').append(escapeJsonString(word)).append('"')
                } else {
                    when (word) {
                        "true", "True", "TRUE" -> out.append("true")
                        "false", "False", "FALSE" -> out.append("false")
                        "null", "None", "NULL", "undefined", "NaN", "Infinity" -> out.append("null")
                        else -> out.append('"').append(escapeJsonString(word)).append('"')
                    }
                }
                continue
            }

            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun stripTrailingCommas(input: String): String {
        val out = StringBuilder(input.length)
        val len = input.length
        var i = 0
        var inString = false
        while (i < len) {
            val ch = input[i]
            if (inString) {
                out.append(ch)
                if (ch == '\\' && i + 1 < len) {
                    out.append(input[i + 1])
                    i += 2
                    continue
                }
                if (ch == '"') inString = false
                i++
                continue
            }
            if (ch == '"') {
                inString = true
                out.append(ch)
                i++
                continue
            }
            if (ch == ',') {
                var look = i + 1
                while (look < len && input[look].isWhitespace()) look++
                if (look < len && (input[look] == '}' || input[look] == ']')) {
                    i++
                    continue
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun isBareIdentStart(ch: Char): Boolean =
        ch == '_' || ch == '$' || Character.isLetter(ch)

    private fun isBareIdentPart(ch: Char): Boolean =
        ch == '_' || ch == '$' || ch == '-' || Character.isLetterOrDigit(ch)

    private fun escapeJsonString(s: String): String = buildString(s.length) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    /**
     * Decodes an RFC 6901 JSON Pointer (e.g. `"/a/b~1c/0"` -> `["a", "b/c", "0"]`).
     * Empty pointer `""` returns an empty list referring to the root document.
     */
    fun decodeJsonPointer(pointer: String): List<String> {
        if (pointer.isEmpty()) return emptyList()
        if (!pointer.startsWith('/')) {
            throw EjsRuntimeException("Invalid JSON Pointer '$pointer': must start with '/'")
        }
        return pointer.substring(1).split('/').map { segment ->
            segment.replace("~1", "/").replace("~0", "~")
        }
    }

    /**
     * Applies an RFC 6902 JSON Patch array to [doc] without mutating [doc].
     *
     * Supports all 6 standard RFC 6902 operations (`add`, `remove`, `replace`, `move`, `copy`, `test`),
     * plus ST-Prompt-Template aliases (`set`, `assign`), JSON Pointer `~0`/`~1` escaping, and `-` array append.
     */
    fun applyJsonPatch(
        doc: EjsValue,
        patches: EjsValue,
        strictTest: Boolean = false,
    ): EjsValue {
        val patchList = when (patches) {
            is EjsValue.Arr -> patches.elements
            is EjsValue.Str -> {
                val parsed = parseJsonLenient(patches.value)
                (parsed as? EjsValue.Arr)?.elements
                    ?: throw EjsRuntimeException("JSON Patch must be an array of operations")
            }
            else -> throw EjsRuntimeException("JSON Patch must be an array of operations")
        }

        var root = EjsValues.deepClone(doc)

        for (opVal in patchList) {
            val opObj = opVal as? EjsValue.Obj
                ?: throw EjsRuntimeException("Each JSON Patch operation must be an object")
            val op = EjsValues.toJsString(opObj.getProp("op")).lowercase()
            val pathStr = EjsValues.toJsString(opObj.getProp("path"))
            val segments = decodeJsonPointer(pathStr)
            val value = EjsValues.deepClone(opObj.getProp("value"))

            when (op) {
                "add", "set", "assign" -> {
                    root = applyAdd(root, segments, value, insertIntoArray = (op == "add"))
                }
                "replace" -> {
                    root = applyReplace(root, segments, value)
                }
                "remove" -> {
                    root = applyRemove(root, segments)
                }
                "move" -> {
                    val fromStr = EjsValues.toJsString(opObj.getProp("from"))
                    val fromSegments = decodeJsonPointer(fromStr)
                    val moved = getAtPointer(root, fromSegments)
                    if (moved === EjsValue.Undefined) continue
                    root = applyRemove(root, fromSegments)
                    root = applyAdd(root, segments, EjsValues.deepClone(moved), insertIntoArray = true)
                }
                "copy" -> {
                    val fromStr = EjsValues.toJsString(opObj.getProp("from"))
                    val fromSegments = decodeJsonPointer(fromStr)
                    val copied = getAtPointer(root, fromSegments)
                    if (copied === EjsValue.Undefined) continue
                    root = applyAdd(root, segments, EjsValues.deepClone(copied), insertIntoArray = true)
                }
                "test" -> {
                    val existing = getAtPointer(root, segments)
                    if (!EjsValues.deepEquals(existing, value)) {
                        if (strictTest) {
                            throw EjsRuntimeException("JSON Patch test failed at '$pathStr'")
                        }
                        return doc
                    }
                }
                else -> {
                    // Ignore unknown ops leniently (matching upstream json-patch.ts)
                }
            }
        }

        return root
    }

    private fun getAtPointer(root: EjsValue, segments: List<String>): EjsValue {
        var cur = root
        for (seg in segments) {
            cur = when (cur) {
                is EjsValue.Obj -> if (cur.hasOwn(seg)) cur.getProp(seg) else return EjsValue.Undefined
                is EjsValue.Arr -> {
                    val idx = seg.toIntOrNull() ?: return EjsValue.Undefined
                    if (idx in cur.elements.indices) cur.elements[idx] else return EjsValue.Undefined
                }
                else -> return EjsValue.Undefined
            }
        }
        return cur
    }

    private fun applyAdd(
        root: EjsValue,
        segments: List<String>,
        value: EjsValue,
        insertIntoArray: Boolean,
    ): EjsValue {
        if (segments.isEmpty()) return value
        val parent = ensureParent(root, segments)
        val last = segments.last()
        when (parent) {
            is EjsValue.Arr -> {
                if (last == "-") {
                    parent.elements.add(value)
                } else {
                    val idx = last.toIntOrNull()
                        ?: throw EjsRuntimeException("Invalid array index '$last' in JSON Patch")
                    if (insertIntoArray) {
                        val clamped = idx.coerceIn(0, parent.elements.size)
                        parent.elements.add(clamped, value)
                    } else {
                        while (parent.elements.size <= idx) parent.elements.add(EjsValue.Undefined)
                        parent.elements[idx] = value
                    }
                }
            }
            is EjsValue.Obj -> {
                parent.setProp(last, value)
            }
            else -> {
                throw EjsRuntimeException("Cannot apply add at path '/${segments.joinToString("/")}' on non-container")
            }
        }
        return root
    }

    private fun applyReplace(root: EjsValue, segments: List<String>, value: EjsValue): EjsValue {
        if (segments.isEmpty()) return value
        val parent = ensureParent(root, segments)
        val last = segments.last()
        when (parent) {
            is EjsValue.Arr -> {
                if (last == "-") {
                    parent.elements.add(value)
                } else {
                    val idx = last.toIntOrNull()
                        ?: throw EjsRuntimeException("Invalid array index '$last' in JSON Patch replace")
                    if (idx in parent.elements.indices) {
                        parent.elements[idx] = value
                    } else {
                        while (parent.elements.size < idx) parent.elements.add(EjsValue.Undefined)
                        parent.elements.add(value)
                    }
                }
            }
            is EjsValue.Obj -> parent.setProp(last, value)
            else -> throw EjsRuntimeException("Cannot apply replace at '/${segments.joinToString("/")}'")
        }
        return root
    }

    private fun applyRemove(root: EjsValue, segments: List<String>): EjsValue {
        if (segments.isEmpty()) return EjsValue.Undefined
        val parent = getAtPointer(root, segments.dropLast(1))
        val last = segments.last()
        when (parent) {
            is EjsValue.Arr -> {
                val idx = last.toIntOrNull()
                if (idx != null && idx in parent.elements.indices) {
                    parent.elements.removeAt(idx)
                }
            }
            is EjsValue.Obj -> parent.removeProp(last)
            else -> Unit
        }
        return root
    }

    private fun ensureParent(root: EjsValue, segments: List<String>): EjsValue {
        var cur = root
        for (i in 0 until segments.lastIndex) {
            val seg = segments[i]
            val nextSeg = segments[i + 1]
            cur = when (cur) {
                is EjsValue.Obj -> {
                    val existing = cur.getProp(seg)
                    if (existing is EjsValue.Obj || existing is EjsValue.Arr) {
                        existing
                    } else {
                        val created: EjsValue = if (nextSeg == "-" || nextSeg.toIntOrNull() != null) {
                            EjsValue.Arr()
                        } else {
                            EjsValue.Obj()
                        }
                        cur.setProp(seg, created)
                        created
                    }
                }
                is EjsValue.Arr -> {
                    val idx = seg.toIntOrNull()
                        ?: throw EjsRuntimeException("Invalid array index '$seg' in JSON Pointer")
                    while (cur.elements.size <= idx) cur.elements.add(EjsValue.Undefined)
                    val existing = cur.elements[idx]
                    if (existing is EjsValue.Obj || existing is EjsValue.Arr) {
                        existing
                    } else {
                        val created: EjsValue = if (nextSeg == "-" || nextSeg.toIntOrNull() != null) {
                            EjsValue.Arr()
                        } else {
                            EjsValue.Obj()
                        }
                        cur.elements[idx] = created
                        created
                    }
                }
                else -> throw EjsRuntimeException("Cannot traverse non-container at segment '$seg'")
            }
        }
        return cur
    }

    /**
     * Lightweight indentation-based YAML parser sufficient for ST-Prompt-Template `@@initial_variables`
     * entries (nested objects, lists, inline JSON/flow collections, quoted & unquoted scalars, block scalars).
     */
    fun parseYamlLite(raw: String): EjsValue {
        var text = raw.trim().removePrefix("\uFEFF")
        if (text.startsWith("```")) {
            text = FENCE_OPEN_REGEX.replaceFirst(text, "")
            text = FENCE_CLOSE_REGEX.replaceFirst(text, "").trim()
        }
        if (text.isEmpty()) return EjsValue.Obj()

        // Strip leading `---` document marker if present
        val rawLines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val lines = mutableListOf<Pair<Int, String>>()
        for (line in rawLines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed == "---" || trimmed == "...") continue
            val indent = line.indexOfFirst { it != ' ' && it != '\t' }.let { if (it == -1) 0 else it }
            lines += indent to line.substring(indent)
        }
        if (lines.isEmpty()) return EjsValue.Obj()

        val cursor = intArrayOf(0)
        return parseYamlBlock(lines, cursor, lines[0].first)
    }

    private fun parseYamlBlock(lines: List<Pair<Int, String>>, cursor: IntArray, baseIndent: Int): EjsValue {
        if (cursor[0] >= lines.size) return EjsValue.Null
        val firstContent = lines[cursor[0]].second
        return if (firstContent.startsWith("- ") || firstContent == "-") {
            parseYamlList(lines, cursor, baseIndent)
        } else {
            parseYamlMap(lines, cursor, baseIndent)
        }
    }

    private fun parseYamlList(lines: List<Pair<Int, String>>, cursor: IntArray, baseIndent: Int): EjsValue.Arr {
        val items = mutableListOf<EjsValue>()
        while (cursor[0] < lines.size) {
            val (indent, content) = lines[cursor[0]]
            if (indent < baseIndent) break
            if (indent > baseIndent) break
            if (!content.startsWith("- ") && content != "-") break
            val rest = if (content == "-") "" else content.substring(2).trim()
            cursor[0]++
            if (rest.isEmpty()) {
                if (cursor[0] < lines.size && lines[cursor[0]].first > baseIndent) {
                    items += parseYamlBlock(lines, cursor, lines[cursor[0]].first)
                } else {
                    items += EjsValue.Null
                }
            } else {
                val colonIdx = findYamlMappingColon(rest)
                if (colonIdx != -1) {
                    // Inline map item starting on the `- key: value` line
                    val obj = EjsValue.Obj()
                    val key = unquoteYamlKey(rest.substring(0, colonIdx).trim())
                    val valPart = stripYamlInlineComment(rest.substring(colonIdx + 1).trim())
                    if (valPart.isEmpty() && cursor[0] < lines.size && lines[cursor[0]].first > baseIndent + 2) {
                        obj.setProp(key, parseYamlBlock(lines, cursor, lines[cursor[0]].first))
                    } else {
                        obj.setProp(key, parseYamlScalarOrFlow(valPart))
                    }
                    if (cursor[0] < lines.size && lines[cursor[0]].first > baseIndent) {
                        val childIndent = lines[cursor[0]].first
                        val nested = parseYamlMap(lines, cursor, childIndent)
                        for ((k, v) in nested.properties) obj.setProp(k, v)
                    }
                    items += obj
                } else {
                    items += parseYamlScalarOrFlow(stripYamlInlineComment(rest))
                }
            }
        }
        return EjsValue.Arr(items)
    }

    private fun parseYamlMap(lines: List<Pair<Int, String>>, cursor: IntArray, baseIndent: Int): EjsValue.Obj {
        val map = LinkedHashMap<String, EjsValue>()
        while (cursor[0] < lines.size) {
            val (indent, content) = lines[cursor[0]]
            if (indent < baseIndent) break
            if (indent > baseIndent) break
            if (content.startsWith("- ") || content == "-") break

            val colonIdx = findYamlMappingColon(content)
            if (colonIdx == -1) {
                throw EjsRuntimeException("Invalid YAML line (missing ':'): $content")
            }
            val key = unquoteYamlKey(content.substring(0, colonIdx).trim())
            val rawVal = content.substring(colonIdx + 1).trim()
            cursor[0]++

            if (rawVal == "|" || rawVal == ">" || rawVal == "|-" || rawVal == ">-") {
                val blockLines = mutableListOf<String>()
                var blockIndent: Int? = null
                while (cursor[0] < lines.size && lines[cursor[0]].first > baseIndent) {
                    val (li, lc) = lines[cursor[0]]
                    if (blockIndent == null) blockIndent = li
                    val prefix = " ".repeat((li - blockIndent).coerceAtLeast(0))
                    blockLines += prefix + lc
                    cursor[0]++
                }
                val joined = if (rawVal.startsWith(">")) blockLines.joinToString(" ") else blockLines.joinToString("\n")
                map[key] = EjsValue.Str(joined)
            } else {
                val cleaned = stripYamlInlineComment(rawVal)
                if (cleaned.isEmpty()) {
                    if (cursor[0] < lines.size && lines[cursor[0]].first > baseIndent) {
                        map[key] = parseYamlBlock(lines, cursor, lines[cursor[0]].first)
                    } else {
                        map[key] = EjsValue.Null
                    }
                } else {
                    map[key] = parseYamlScalarOrFlow(cleaned)
                }
            }
        }
        return EjsValue.Obj(map)
    }

    private fun findYamlMappingColon(line: String): Int {
        var inSingle = false
        var inDouble = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '\'' && !inDouble) inSingle = !inSingle
            else if (c == '"' && !inSingle) inDouble = !inDouble
            else if (c == ':' && !inSingle && !inDouble) {
                if (i == line.lastIndex || line[i + 1] == ' ' || line[i + 1] == '\t') {
                    return i
                }
            }
        }
        return -1
    }

    private fun stripYamlInlineComment(raw: String): String {
        var inSingle = false
        var inDouble = false
        for (i in raw.indices) {
            val c = raw[i]
            if (c == '\'' && !inDouble) inSingle = !inSingle
            else if (c == '"' && !inSingle) inDouble = !inDouble
            else if (c == '#' && !inSingle && !inDouble && (i == 0 || raw[i - 1].isWhitespace())) {
                return raw.substring(0, i).trimEnd()
            }
        }
        return raw.trim()
    }

    private fun unquoteYamlKey(key: String): String {
        if (key.length >= 2 && ((key.startsWith('"') && key.endsWith('"')) || (key.startsWith('\'') && key.endsWith('\'')))) {
            return key.substring(1, key.length - 1)
        }
        return key
    }

    private fun parseYamlScalarOrFlow(raw: String): EjsValue {
        if (raw.isEmpty() || raw == "null" || raw == "~" || raw == "Null" || raw == "NULL") return EjsValue.Null
        if (raw == "true" || raw == "True" || raw == "TRUE") return EjsValue.Bool(true)
        if (raw == "false" || raw == "False" || raw == "FALSE") return EjsValue.Bool(false)
        if ((raw.startsWith("{") && raw.endsWith("}")) || (raw.startsWith("[") && raw.endsWith("]"))) {
            return runCatching { parseJsonLenient(raw) }.getOrElse { EjsValue.Str(raw) }
        }
        if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
            return runCatching { parseJsonLenient(raw) }.getOrElse { EjsValue.Str(raw.substring(1, raw.length - 1)) }
        }
        if (raw.length >= 2 && raw.startsWith('\'') && raw.endsWith('\'')) {
            return EjsValue.Str(raw.substring(1, raw.length - 1).replace("''", "'"))
        }
        raw.toLongOrNull()?.let { return EjsValue.Num(it.toDouble()) }
        raw.toDoubleOrNull()?.let { if (!it.isNaN() && !it.isInfinite()) return EjsValue.Num(it) }
        return EjsValue.Str(raw)
    }
}
