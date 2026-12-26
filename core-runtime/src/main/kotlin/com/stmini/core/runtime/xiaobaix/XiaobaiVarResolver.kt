package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.ScopedVariableRepository
import com.stmini.core.model.VariableCommitResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class XbSetResult(
    val path: String,
    val previous: JsonElement?,
    val current: JsonElement,
    val revision: Long,
)

/** Resolves XiaobaiX variable paths against the runtime's revisioned scope snapshot. */
class XiaobaiVarResolver(private val variables: ScopedVariableRepository) {
    suspend fun resolve(scope: ScopeKey, scopeEpoch: Long, path: String): DomainResult<JsonElement?> {
        if (parsePath(path) == null) return DomainResult.Err(DomainError.Validation("invalid_variable_path", "Invalid XiaobaiX variable path"))
        val result = variables.read(scope, scopeEpoch)
        if (result is DomainResult.Err) return result
        val root = (result as DomainResult.Ok).value.data.root
        return DomainResult.Ok(if (root is JsonObject) resolveInRoot(root, path) else null)
    }

    suspend fun xbgetvar(scope: ScopeKey, epoch: Long, path: String): DomainResult<String> =
        resolve(scope, epoch, path).mapValue { compactValue(it) }

    suspend fun xbgetvarYaml(scope: ScopeKey, epoch: Long, path: String, withArrayIndices: Boolean = false): DomainResult<String> =
        resolve(scope, epoch, path).mapValue { value -> if (value == null) "" else toYaml(value, 0, withArrayIndices) }

    /** Writes a variable path into the scoped snapshot using revision-checked read/modify/write with retry. */
    suspend fun xbsetvar(
        scope: ScopeKey,
        epoch: Long,
        path: String,
        value: JsonElement,
        maxAttempts: Int = 3,
    ): DomainResult<XbSetResult> {
        val segments = parsePath(path) ?: return DomainResult.Err(DomainError.Validation("invalid_variable_path", "Invalid XiaobaiX variable path"))
        if (segments.size > XiaobaiStatePaths.MAX_PATH_DEPTH) {
            return DomainResult.Err(DomainError.Validation("invalid_variable_path", "XiaobaiX variable path is too deep"))
        }
        var lastConflict: DomainResult<XbSetResult>? = null
        repeat(maxAttempts.coerceAtLeast(1)) {
            val read = variables.read(scope, epoch)
            if (read is DomainResult.Err) return read
            val snapshot = (read as DomainResult.Ok).value
            val root = snapshot.data.root as? JsonObject
                ?: return DomainResult.Err(DomainError.Validation("invalid_state_root", "Scoped variable root must be a JSON object"))
            val updated = applyWrite(root, path, value)
                ?: return DomainResult.Err(DomainError.Validation("invalid_variable_path", "Cannot write XiaobaiX variable path"))
            val previous = readValue(root, path, resolveStateBacked = true)
            val write = variables.write(scope, epoch, snapshot.revision, RawJsonDocument.fromJsonObject(updated.first))
            when (write) {
                is DomainResult.Err -> return write
                is DomainResult.Ok -> when (val commit = write.value) {
                    is VariableCommitResult.Committed -> return DomainResult.Ok(
                        XbSetResult(path = path, previous = previous, current = value, revision = commit.snapshot.revision)
                    )
                    is VariableCommitResult.Conflict -> {
                        lastConflict = DomainResult.Err(DomainError.Conflict.of("variable", path, setOf("revision"), "变量版本发生变化，请重试"))
                    }
                    is VariableCommitResult.ExpiredEpoch -> return DomainResult.Err(
                        DomainError.AuthOrConfig("expired_epoch", "作用域周期已过期（当前 " + commit.currentEpoch + "）")
                    )
                }
            }
        }
        return lastConflict ?: DomainResult.Err(DomainError.Conflict.of("variable", path, setOf("revision"), "变量写入冲突"))
    }

    suspend fun replaceMacros(scope: ScopeKey, epoch: Long, text: String): DomainResult<String> {
        val output = StringBuilder()
        var cursor = 0
        for (match in XB_GETVAR_MACRO_REGEX.findAll(text)) {
            output.append(text, cursor, match.range.first)
            val resolved = when (match.groupValues[1].lowercase()) {
                "xbgetvar" -> xbgetvar(scope, epoch, match.groupValues[2])
                "xbgetvar_yaml_idx" -> xbgetvarYaml(scope, epoch, match.groupValues[2], true)
                else -> xbgetvarYaml(scope, epoch, match.groupValues[2])
            }
            if (resolved is DomainResult.Err) return resolved
            output.append((resolved as DomainResult.Ok).value)
            cursor = match.range.last + 1
        }
        output.append(text, cursor, text.length)
        return DomainResult.Ok(output.toString())
    }

    private fun applyWrite(root: JsonObject, path: String, value: JsonElement): Pair<JsonObject, String>? {
        val normalized = normalizeNamespacePath(path)
        if (normalized.second != null) {
            val namespace = normalized.second!!
            val rest = normalized.third ?: return null
            val existing = root[namespace] as? JsonObject
            val doc = LinkedHashMap<String, JsonElement>()
            existing?.let { doc.putAll(it) }
            if (doc["state"] is JsonObject) {
                val state = doc["state"] as? JsonObject ?: JsonObject(emptyMap())
                val assignedState = XiaobaiStatePaths.assign(state, rest, value) ?: return null
                doc["state"] = assignedState
            } else {
                val assignSource = JsonObject(doc)
                val assigned = XiaobaiStatePaths.assign(assignSource, rest, value) ?: return null
                doc.clear()
                doc.putAll(assigned)
            }
            val updatedRoot = LinkedHashMap(root)
            updatedRoot[namespace] = JsonObject(doc)
            return JsonObject(updatedRoot) to rest
        }
        val assigned = XiaobaiStatePaths.assign(root, path, value) ?: return null
        return assigned to path
    }

    private fun readValue(root: JsonObject, path: String, resolveStateBacked: Boolean): JsonElement? {
        if (!resolveStateBacked) return resolveInRoot(root, path)
        return resolveInRoot(root, path)
    }

    private fun normalizeNamespacePath(path: String): Triple<String, String?, String?> {
        val trimmed = path.trim()
        val lower = trimmed.lowercase()
        val prefixPairs = listOf(
            "littlewhitebox_state2." to XiaobaiStateService.STATE2_NAMESPACE,
            "state2." to XiaobaiStateService.STATE2_NAMESPACE,
            "lwb-state3." to XiaobaiStateService.STATE3_NAMESPACE,
            "state3." to XiaobaiStateService.STATE3_NAMESPACE,
        )
        for ((prefix, namespace) in prefixPairs) {
            if (lower.startsWith(prefix)) {
                return Triple(namespace, namespace, trimmed.substring(prefix.length))
            }
        }
        return Triple(trimmed, null, null)
    }

    companion object {
        private val XB_GETVAR_MACRO_REGEX = Regex("\\{\\{(xbgetvar|xbgetvar_yaml_idx|xbgetvar_yaml)::([^}]+)\\}\\}", RegexOption.IGNORE_CASE)
        private val STATE2_PREFIXES = listOf("littlewhitebox_state2.", "state2.", "xbs2.")
        private val STATE3_PREFIXES = listOf("lwb-state3.", "state3.", "xbs3.")
        private sealed interface PathSegment { data class Key(val value: String) : PathSegment; data class Index(val value: Int) : PathSegment }

        private fun parsePath(path: String): List<PathSegment>? {
            val result = mutableListOf<PathSegment>()
            val token = StringBuilder()
            var i = 0
            fun flush() { if (token.isNotEmpty()) { result += PathSegment.Key(token.toString()); token.setLength(0) } }
            while (i < path.length) {
                when (val c = path[i]) {
                    '.' -> { flush(); i++ }
                    '[' -> {
                        flush(); i++
                        while (i < path.length && path[i].isWhitespace()) i++
                        if (i >= path.length) return null
                        val key: String
                        if (path[i] == '\'' || path[i] == '"') {
                            val quote = path[i++]; val value = StringBuilder()
                            while (i < path.length && path[i] != quote) {
                                if (path[i] == '\\' && i + 1 < path.length) i++
                                value.append(path[i++])
                            }
                            if (i >= path.length) return null
                            i++; key = value.toString()
                            while (i < path.length && path[i].isWhitespace()) i++
                            if (i >= path.length || path[i++] != ']') return null
                            result += PathSegment.Key(key)
                        } else {
                            val end = path.indexOf(']', i)
                            if (end < 0) return null
                            val value = path.substring(i, end).trim()
                            val index = value.toIntOrNull()
                            if (index == null || index < 0) return null
                            result += PathSegment.Index(index); i = end + 1
                        }
                        if (i < path.length && path[i] == '.') i++
                    }
                    else -> { token.append(c); i++ }
                }
            }
            flush()
            return result.takeIf { it.isNotEmpty() }
        }

        /** Reads a path from a JSON root including embedded YAML strings, with State 2/State 3 namespace fallback. */
        fun resolveInRoot(root: JsonObject, path: String): JsonElement? {
            val segments = parsePath(path) ?: return null
            navigate(root, segments)?.let { return it }
            val trimmed = path.trim()
            val lower = trimmed.lowercase()
            if (STATE2_PREFIXES.any { lower.startsWith(it) }) {
                val prefix = STATE2_PREFIXES.first { lower.startsWith(it) }
                val rest = trimmed.substring(prefix.length)
                return resolveInNamespace(root, XiaobaiStateService.STATE2_NAMESPACE, rest)
            }
            if (STATE3_PREFIXES.any { lower.startsWith(it) }) {
                val prefix = STATE3_PREFIXES.first { lower.startsWith(it) }
                val rest = trimmed.substring(prefix.length)
                return resolveInNamespace(root, XiaobaiStateService.STATE3_NAMESPACE, rest)
            }
            // Fallback: same path inside state namespace documents
            resolveInNamespace(root, XiaobaiStateService.STATE2_NAMESPACE, trimmed)?.let { return it }
            resolveInNamespace(root, XiaobaiStateService.STATE3_NAMESPACE, trimmed)?.let { return it }
            return null
        }

        private fun resolveInNamespace(root: JsonObject, namespace: String, rest: String): JsonElement? {
            val doc = root[namespace] ?: return null
            val restSegments = parsePath(rest)
            if (rest.isEmpty()) return doc
            if (restSegments == null) {
                // maybe numeric/plain key fallback
                if (doc is JsonObject) return doc[rest]
                return null
            }
            if (doc is JsonObject) {
                val state = doc["state"]
                if (state != null) {
                    navigate(state, restSegments)?.let { return it }
                }
                navigate(doc, restSegments)?.let { return it }
                // doc might itself be the state value when it's a container
            }
            return null
        }

        private fun navigate(start: JsonElement?, segments: List<PathSegment>): JsonElement? {
            var current: JsonElement? = start
            for (segment in segments) {
                current = when (val node = current) {
                    is JsonObject -> (segment as? PathSegment.Key)?.let { node[it.value] }
                    is JsonArray -> (segment as? PathSegment.Index)?.let { node.getOrNull(it.value) }
                    is JsonPrimitive -> node.content.takeIf { node.isString }?.let { parseYaml(it) }?.let { nested -> when (nested) {
                        is JsonObject -> (segment as? PathSegment.Key)?.let { nested[it.value] }
                        is JsonArray -> (segment as? PathSegment.Index)?.let { nested.getOrNull(it.value) }
                        else -> null
                    } }
                    else -> null
                }
                if (current == null) return null
            }
            return current
        }

        private fun readSingle(root: JsonObject, segments: List<PathSegment>): JsonElement? = navigate(root, segments)

        fun compactValue(value: JsonElement?): String = when (value) {
            null -> ""
            is JsonPrimitive -> if (value.isString) value.content else value.toString()
            else -> value.toString()
        }

        private fun toYaml(value: JsonElement, indent: Int, indexed: Boolean): String {
            val pad = "  ".repeat(indent)
            return when (value) {
                is JsonObject -> if (value.isEmpty()) pad + "{}" else value.entries.joinToString("\n") { (key, child) ->
                    val formatted = yamlScalar(JsonPrimitive(key))
                    if (child is JsonObject || child is JsonArray) pad + formatted + ":\n" + toYaml(child, indent + 1, indexed)
                    else pad + formatted + ": " + yamlScalar(child)
                }
                is JsonArray -> if (value.isEmpty()) pad + "[]" else value.mapIndexed { index, child ->
                    val marker = if (indexed) "  # [$index]" else ""
                    when (child) {
                        is JsonObject -> if (child.isEmpty()) pad + "- {}" + marker else {
                            val fields = child.entries.toList()
                            val (firstKey, firstValue) = fields.first()
                            val firstPrefix = pad + "- " + yamlScalar(JsonPrimitive(firstKey)) + ":"
                            val firstLine = if (firstValue is JsonObject || firstValue is JsonArray) firstPrefix + marker + "\n" + toYaml(firstValue, indent + 2, indexed) else firstPrefix + " " + yamlScalar(firstValue) + marker
                            (listOf(firstLine) + fields.drop(1).map { (key, item) ->
                                val prefix = "  ".repeat(indent + 1) + yamlScalar(JsonPrimitive(key)) + ":"
                                if (item is JsonObject || item is JsonArray) prefix + "\n" + toYaml(item, indent + 2, indexed) else prefix + " " + yamlScalar(item)
                            }).joinToString("\n")
                        }
                        is JsonArray -> pad + "-" + marker + "\n" + toYaml(child, indent + 1, indexed)
                        else -> pad + "- " + yamlScalar(child) + marker
                    }
                }.joinToString("\n")
                else -> pad + yamlScalar(value)
            }
        }

        private fun yamlScalar(value: JsonElement): String {
            if (value === JsonNull) return "null"
            val primitive = value as? JsonPrimitive ?: return value.toString()
            if (!primitive.isString) return primitive.toString()
            val text = primitive.content
            return if (text.isEmpty() || text.trim() != text || text in setOf("null", "true", "false", "~") || text.toDoubleOrNull() != null || text.any { it in ":#{}[],&*!|>'\"%@\u0060\n\r" })
                JsonPrimitive(text).toString() else text
        }

        /** Parses the YAML subset used by XiaobaiX state blocks, keeping JSON-compatible scalar types. */
        fun parseYaml(source: String): JsonElement? = runCatching {
            val lines = source.lines().mapIndexedNotNull { index, raw ->
                val content = raw.substringBefore(" # [").trimEnd()
                if (content.isBlank() || content.trimStart().startsWith("#")) null
                else YamlLine(raw.takeWhile { it == ' ' }.length, content.trimStart(), index)
            }
            if (lines.isEmpty()) JsonObject(emptyMap()) else parseYamlNode(lines, 0, lines.first().indent).first
        }.getOrNull()

        private data class YamlLine(val indent: Int, val text: String, val sourceIndex: Int)
        private fun parseYamlNode(lines: List<YamlLine>, start: Int, indent: Int): Pair<JsonElement, Int> {
            if (lines[start].text.startsWith("- ") || lines[start].text == "-") {
                val values = mutableListOf<JsonElement>(); var i = start
                while (i < lines.size && lines[i].indent == indent && lines[i].text.startsWith("-")) {
                    val text = lines[i].text.removePrefix("-").trim()
                    if (text.isEmpty()) {
                        if (i + 1 < lines.size && lines[i + 1].indent > indent) { val parsed = parseYamlNode(lines, i + 1, lines[i + 1].indent); values += parsed.first; i = parsed.second }
                        else { values += JsonNull; i++ }
                    } else if (topLevelColon(text) >= 0) {
                        val (obj, next) = parseYamlNode(listOf(YamlLine(indent + 2, text, lines[i].sourceIndex)) + lines.drop(i + 1), 0, indent + 2)
                        values += obj; i = maxOf(i + 1, next + i)
                    } else { values += parseYamlScalar(text.substringBefore("  # [")); i++ }
                }
                return JsonArray(values) to i
            }
            val values = linkedMapOf<String, JsonElement>(); var i = start
            while (i < lines.size && lines[i].indent == indent && !lines[i].text.startsWith("-")) {
                val split = topLevelColon(lines[i].text)
                if (split < 0) { i++; continue }
                val key = unquote(lines[i].text.substring(0, split).trim())
                val tail = lines[i].text.substring(split + 1).trim()
                if (tail.isNotEmpty()) { values[key] = parseYamlScalar(tail); i++ }
                else if (i + 1 < lines.size && lines[i + 1].indent > indent) { val parsed = parseYamlNode(lines, i + 1, lines[i + 1].indent); values[key] = parsed.first; i = parsed.second }
                else { values[key] = JsonNull; i++ }
            }
            return JsonObject(values) to i
        }
        private fun topLevelColon(text: String): Int { var quote: Char? = null; text.forEachIndexed { index, c -> if (quote != null) { if (c == quote) quote = null } else if (c == '\'' || c == '"') quote = c else if (c == ':') return index }; return -1 }
        private fun unquote(text: String) = if (text.length >= 2 && text.first() in "\"'" && text.last() == text.first()) text.substring(1, text.length - 1) else text
        private fun parseYamlScalar(text: String): JsonElement {
            val value = text.trim()
            if (value == "{}") return JsonObject(emptyMap())
            if (value == "[]") return JsonArray(emptyList())
            if (value == "null" || value == "~") return JsonNull
            if (value == "true" || value == "false") return JsonPrimitive(value.toBoolean())
            value.toLongOrNull()?.let { return JsonPrimitive(it) }
            value.toDoubleOrNull()?.let { return JsonPrimitive(it) }
            return JsonPrimitive(unquote(value))
        }
    }
}

private inline fun <A, B> DomainResult<A>.mapValue(transform: (A) -> B): DomainResult<B> = when (this) {
    is DomainResult.Ok -> DomainResult.Ok(transform(value))
    is DomainResult.Err -> this
}
