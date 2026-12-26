package com.stmini.core.engine.macro

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Variable store operations for Macro 2.0: scalar read/write/add/sub/inc/dec/has/delete,
 * plus JSON object/array key & index operations and multi-level path access (`a.b[0].c`).
 */
internal object MacroVariables {
    private const val MAX_ARRAY_INDEX = 10_000
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private sealed interface PathSegment {
        data class Property(val name: String) : PathSegment
        data class Index(val index: Int) : PathSegment
    }

    fun get(map: Map<String, String>, rawName: String, keyPath: String? = null): String {
        val name = rawName.trim()
        if (name.isEmpty()) return ""

        if (keyPath != null) {
            val rawRoot = map[name] ?: return ""
            val rootJson = parseJsonOrNull(rawRoot) ?: return ""
            val segments = parseKeyPath(keyPath.trim())
            if (segments.isEmpty()) return ""
            val target = resolvePath(rootJson, segments) ?: return ""
            return jsonElementToString(target)
        }

        // Exact key match takes precedence to preserve literal dotted variable names
        map[name]?.let { return it }

        val (rootName, segments) = splitVariablePath(name) ?: return ""
        val rawRoot = map[rootName] ?: return ""
        val rootJson = parseJsonOrNull(rawRoot) ?: return ""
        val target = resolvePath(rootJson, segments) ?: return ""
        return jsonElementToString(target)
    }

    fun has(map: Map<String, String>, rawName: String): Boolean {
        val name = rawName.trim()
        if (name.isEmpty()) return false
        if (map.containsKey(name)) return true

        val (rootName, segments) = splitVariablePath(name) ?: return false
        val rawRoot = map[rootName] ?: return false
        val rootJson = parseJsonOrNull(rawRoot) ?: return false
        return resolvePath(rootJson, segments) != null
    }

    fun set(map: MutableMap<String, String>, rawName: String, value: String, keyPath: String? = null) {
        val name = rawName.trim()
        if (name.isEmpty()) return

        if (keyPath != null) {
            val segments = parseKeyPath(keyPath.trim())
            if (segments.isEmpty()) return
            val existingRoot = map[name]?.let(::parseJsonOrNull)
            val updated = writePath(existingRoot, segments, toJsonElement(value)) ?: return
            map[name] = json.encodeToString(JsonElement.serializer(), updated)
            return
        }

        // If a multi-level path targets an existing JSON container root, mutate inside it
        val split = splitVariablePath(name)
        if (split != null && !map.containsKey(name)) {
            val (rootName, segments) = split
            val existingRoot = map[rootName]?.let(::parseJsonOrNull)
            if (existingRoot is JsonObject || existingRoot is JsonArray) {
                val updated = writePath(existingRoot, segments, toJsonElement(value))
                if (updated != null) {
                    map[rootName] = json.encodeToString(JsonElement.serializer(), updated)
                    return
                }
            }
        }

        map[name] = value
    }

    fun delete(map: MutableMap<String, String>, rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        if (map.containsKey(name)) {
            map.remove(name)
            return
        }
        val (rootName, segments) = splitVariablePath(name) ?: return
        val existingRoot = map[rootName]?.let(::parseJsonOrNull) ?: return
        val updated = deletePath(existingRoot, segments) ?: return
        map[rootName] = json.encodeToString(JsonElement.serializer(), updated)
    }

    fun add(map: MutableMap<String, String>, rawName: String, value: String): String {
        val name = rawName.trim()
        if (name.isEmpty()) return ""
        val current = get(map, name)

        // If current variable is a JSON array, append the new item (SillyTavern behavior)
        val parsedCurrent = parseJsonOrNull(current)
        if (parsedCurrent is JsonArray) {
            val nextArray = JsonArray(parsedCurrent + toJsonElement(value))
            val serialized = json.encodeToString(JsonElement.serializer(), nextArray)
            set(map, name, serialized)
            return serialized
        }

        val a = if (current.isEmpty()) 0.0 else current.trim().toDoubleOrNull()
        val b = value.trim().toDoubleOrNull()
        val next = if (a != null && b != null && a.isFinite() && b.isFinite()) {
            formatNumber(a + b)
        } else {
            current + value
        }
        set(map, name, next)
        return next
    }

    fun subtract(map: MutableMap<String, String>, rawName: String, value: String): String? {
        val name = rawName.trim()
        if (name.isEmpty()) return null
        val numValue = value.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return add(map, name, formatNumber(-numValue))
    }

    fun increment(map: MutableMap<String, String>, rawName: String): String = add(map, rawName, "1")

    fun decrement(map: MutableMap<String, String>, rawName: String): String = add(map, rawName, "-1")

    fun formatNumber(value: Double): String {
        if (!value.isFinite()) return value.toString()
        val normalized = if (value == -0.0) 0.0 else value
        return if (normalized % 1.0 == 0.0 && normalized >= Long.MIN_VALUE.toDouble() && normalized <= Long.MAX_VALUE.toDouble()) {
            normalized.toLong().toString()
        } else {
            normalized.toString()
        }
    }

    private fun parseJsonOrNull(raw: String): JsonElement? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val first = trimmed[0]
        if (first != '{' && first != '[' && first != '"' && first != '-' && !first.isDigit() &&
            trimmed != "true" && trimmed != "false" && trimmed != "null"
        ) {
            return null
        }
        return runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
    }

    private fun toJsonElement(value: String): JsonElement {
        val trimmed = value.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            parseJsonOrNull(trimmed)?.let { return it }
        }
        return JsonPrimitive(value)
    }

    private fun jsonElementToString(element: JsonElement): String = when (element) {
        is JsonNull -> ""
        is JsonPrimitive -> {
            if (element.isString) {
                element.content
            } else {
                element.longOrNull?.toString()
                    ?: element.doubleOrNull?.let(::formatNumber)
                    ?: element.booleanOrNull?.toString()
                    ?: element.content
            }
        }
        is JsonObject, is JsonArray -> json.encodeToString(JsonElement.serializer(), element)
    }

    /**
     * Splits a variable path like `player.stats.hp` or `party[0].name` into `(rootName, segments)`.
     * Returns null if there are no path separators.
     */
    private fun splitVariablePath(path: String): Pair<String, List<PathSegment>>? {
        if ('.' !in path && '[' !in path) return null
        val segments = parseKeyPath(path)
        if (segments.size < 2) return null
        val first = segments.first() as? PathSegment.Property ?: return null
        return first.name to segments.drop(1)
    }

    private fun parseKeyPath(raw: String): List<PathSegment> {
        if (raw.isEmpty()) return emptyList()
        if ('.' !in raw && '[' !in raw) {
            val numericIndex = raw.toIntOrNull()
            return if (numericIndex != null && numericIndex >= 0) {
                listOf(PathSegment.Index(numericIndex))
            } else {
                listOf(PathSegment.Property(raw))
            }
        }

        val result = mutableListOf<PathSegment>()
        val token = StringBuilder()
        var i = 0

        fun flushToken() {
            if (token.isNotEmpty()) {
                val text = token.toString()
                token.clear()
                val num = text.toIntOrNull()
                if (num != null && num >= 0 && result.isNotEmpty()) {
                    result += PathSegment.Index(num)
                } else {
                    result += PathSegment.Property(text)
                }
            }
        }

        while (i < raw.length) {
            when (val ch = raw[i]) {
                '.' -> {
                    flushToken()
                    i++
                }
                '[' -> {
                    flushToken()
                    val close = raw.indexOf(']', i + 1)
                    if (close < 0) {
                        token.append(raw.substring(i))
                        break
                    }
                    val inside = raw.substring(i + 1, close).trim().removeSurrounding("\"").removeSurrounding("'")
                    val num = inside.toIntOrNull()
                    if (num != null && num >= 0) {
                        result += PathSegment.Index(num)
                    } else if (inside.isNotEmpty()) {
                        result += PathSegment.Property(inside)
                    }
                    i = close + 1
                }
                else -> {
                    token.append(ch)
                    i++
                }
            }
        }
        flushToken()
        return result
    }

    private fun resolvePath(root: JsonElement, segments: List<PathSegment>): JsonElement? {
        var current: JsonElement = root
        for (segment in segments) {
            current = when (segment) {
                is PathSegment.Property -> {
                    when (current) {
                        is JsonObject -> current[segment.name] ?: return null
                        is JsonArray -> {
                            val idx = segment.name.toIntOrNull() ?: return null
                            current.getOrNull(idx) ?: return null
                        }
                        else -> return null
                    }
                }
                is PathSegment.Index -> {
                    when (current) {
                        is JsonArray -> current.getOrNull(segment.index) ?: return null
                        is JsonObject -> current[segment.index.toString()] ?: return null
                        else -> return null
                    }
                }
            }
        }
        return current
    }

    private fun writePath(current: JsonElement?, segments: List<PathSegment>, value: JsonElement): JsonElement? {
        if (segments.isEmpty()) return value
        val head = segments.first()
        val tail = segments.drop(1)

        return when (head) {
            is PathSegment.Index -> {
                if (head.index < 0 || head.index > MAX_ARRAY_INDEX) return null
                when (current) {
                    is JsonObject -> {
                        val key = head.index.toString()
                        val updatedChild = writePath(current[key], tail, value) ?: return null
                        JsonObject(current + (key to updatedChild))
                    }
                    is JsonArray, null, is JsonNull -> {
                        val list = (current as? JsonArray)?.toMutableList() ?: mutableListOf()
                        val existingChild = list.getOrNull(head.index)
                        val updatedChild = writePath(existingChild, tail, value) ?: return null
                        while (list.size <= head.index) list.add(JsonNull)
                        list[head.index] = updatedChild
                        JsonArray(list)
                    }
                    else -> return null
                }
            }
            is PathSegment.Property -> {
                when (current) {
                    is JsonObject, null, is JsonNull -> {
                        val map = (current as? JsonObject)?.toMutableMap() ?: linkedMapOf()
                        val updatedChild = writePath(map[head.name], tail, value) ?: return null
                        map[head.name] = updatedChild
                        JsonObject(map)
                    }
                    is JsonArray -> {
                        val idx = head.name.toIntOrNull() ?: return null
                        if (idx < 0 || idx > MAX_ARRAY_INDEX) return null
                        val list = current.toMutableList()
                        val updatedChild = writePath(list.getOrNull(idx), tail, value) ?: return null
                        while (list.size <= idx) list.add(JsonNull)
                        list[idx] = updatedChild
                        JsonArray(list)
                    }
                    else -> return null
                }
            }
        }
    }

    private fun deletePath(current: JsonElement, segments: List<PathSegment>): JsonElement? {
        if (segments.isEmpty()) return null
        val head = segments.first()
        val tail = segments.drop(1)

        return when (head) {
            is PathSegment.Property -> {
                val obj = current as? JsonObject ?: return null
                if (!obj.containsKey(head.name)) return null
                if (tail.isEmpty()) {
                    JsonObject(obj - head.name)
                } else {
                    val child = obj[head.name] ?: return null
                    val updated = deletePath(child, tail) ?: return null
                    JsonObject(obj + (head.name to updated))
                }
            }
            is PathSegment.Index -> {
                when (current) {
                    is JsonArray -> {
                        if (head.index !in current.indices) return null
                        val list = current.toMutableList()
                        if (tail.isEmpty()) {
                            list.removeAt(head.index)
                        } else {
                            val updated = deletePath(list[head.index], tail) ?: return null
                            list[head.index] = updated
                        }
                        JsonArray(list)
                    }
                    is JsonObject -> {
                        val key = head.index.toString()
                        if (!current.containsKey(key)) return null
                        if (tail.isEmpty()) {
                            JsonObject(current - key)
                        } else {
                            val updated = deletePath(current[key] ?: return null, tail) ?: return null
                            JsonObject(current + (key to updated))
                        }
                    }
                    else -> null
                }
            }
        }
    }
}
