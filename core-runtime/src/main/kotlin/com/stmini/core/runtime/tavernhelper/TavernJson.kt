package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.*

internal fun jsonObject(element: JsonElement?, name: String): JsonObject? = element as? JsonObject
internal fun rawObject(element: JsonElement?): RawJsonDocument = RawJsonDocument.of(element ?: JsonObject(emptyMap()))
internal fun jsonString(value: String): JsonPrimitive = JsonPrimitive(value)
internal fun jsonBool(value: Boolean): JsonPrimitive = JsonPrimitive(value)
internal fun jsonInt(value: Int): JsonPrimitive = JsonPrimitive(value)
internal fun jsonLong(value: Long): JsonPrimitive = JsonPrimitive(value)

internal fun frozen(element: JsonElement): JsonElement = RawJsonDocument.of(element).root

internal fun deepMerge(existing: JsonElement, incoming: JsonElement): JsonElement {
    if (existing !is JsonObject || incoming !is JsonObject) return frozen(incoming)
    val merged = LinkedHashMap(existing)
    incoming.forEach { (key, value) ->
        merged[key] = if (existing[key] == null) frozen(value) else deepMerge(existing[key]!!, value)
    }
    return JsonObject(merged)
}

internal sealed interface JsonPathPart {
    data class Key(val value: String) : JsonPathPart
    data class Index(val value: Int) : JsonPathPart
}

data class JsonPathLookup(val found: Boolean, val value: JsonElement?)

internal fun parseJsonPath(path: String): List<JsonPathPart> {
    val result = mutableListOf<JsonPathPart>()
    var index = 0
    fun skipDot() {
        if (index < path.length && path[index] == '.') index++
    }
    while (index < path.length) {
        if (path[index] == '.') {
            index++
            continue
        }
        if (path[index] == '[') {
            index++
            if (index >= path.length) throw IllegalArgumentException("Unclosed path bracket")
            val quote = path[index].takeIf { it == '\'' || it == '"' }
            if (quote != null) {
                index++
                val value = StringBuilder()
                var escaped = false
                while (index < path.length) {
                    val char = path[index++]
                    if (escaped) {
                        value.append(char)
                        escaped = false
                    } else if (char == '\\') escaped = true
                    else if (char == quote) break
                    else value.append(char)
                }
                if (index > path.length || index == 0 || path.getOrNull(index - 1) != quote || path.getOrNull(index) != ']') {
                    throw IllegalArgumentException("Invalid quoted path bracket")
                }
                index++
                result += JsonPathPart.Key(value.toString())
            } else {
                val start = index
                while (index < path.length && path[index] != ']') index++
                if (index >= path.length) throw IllegalArgumentException("Unclosed path bracket")
                val token = path.substring(start, index).trim()
                index++
                val numeric = token.toIntOrNull() ?: throw IllegalArgumentException("Array index must be numeric")
                if (numeric < 0) throw IllegalArgumentException("Array index must be non-negative")
                result += JsonPathPart.Index(numeric)
            }
            skipDot()
            continue
        }
        val start = index
        while (index < path.length && path[index] != '.' && path[index] != '[') index++
        if (start == index) throw IllegalArgumentException("Empty path segment")
        result += JsonPathPart.Key(path.substring(start, index))
        skipDot()
    }
    if (result.isEmpty()) throw IllegalArgumentException("Path cannot be empty")
    return result
}

internal fun pathParts(path: String): List<JsonPathPart> = parseJsonPath(path)

internal fun setJsonPath(root: JsonElement, path: List<JsonPathPart>, value: JsonElement): JsonElement {
    require(path.isNotEmpty())
    fun set(node: JsonElement, at: Int): JsonElement {
        val last = at == path.lastIndex
        return when (val part = path[at]) {
            is JsonPathPart.Key -> {
                val objectValue = node as? JsonObject ?: JsonObject(emptyMap())
                val result = LinkedHashMap(objectValue)
                result[part.value] = if (last) frozen(value) else {
                    val child = objectValue[part.value]
                    set(child ?: if (path[at + 1] is JsonPathPart.Index) JsonArray(emptyList()) else JsonObject(emptyMap()), at + 1)
                }
                JsonObject(result)
            }
            is JsonPathPart.Index -> {
                val array = node as? JsonArray ?: JsonArray(emptyList())
                if (part.value !in array.indices) throw IllegalArgumentException("Array index ${part.value} is out of range")
                val result = array.toMutableList()
                result[part.value] = if (last) frozen(value) else set(result[part.value], at + 1)
                JsonArray(result)
            }
        }
    }
    return set(root, 0)
}

internal fun removeJsonPath(root: JsonElement, path: List<JsonPathPart>): JsonElement {
    if (path.isEmpty()) return root
    fun remove(node: JsonElement, at: Int): JsonElement {
        val last = at == path.lastIndex
        return when (val part = path[at]) {
            is JsonPathPart.Key -> {
                val objectValue = node as? JsonObject ?: return node
                if (part.value !in objectValue) return node
                val result = LinkedHashMap(objectValue)
                if (last) result.remove(part.value)
                else result[part.value] = remove(objectValue.getValue(part.value), at + 1)
                JsonObject(result)
            }
            is JsonPathPart.Index -> {
                val array = node as? JsonArray ?: return node
                if (part.value !in array.indices) return node
                val result = array.toMutableList()
                if (last) result.removeAt(part.value) else result[part.value] = remove(result[part.value], at + 1)
                JsonArray(result)
            }
        }
    }
    return remove(root, 0)
}

internal fun lookupJsonPath(root: JsonElement, path: List<JsonPathPart>): JsonPathLookup {
    var current: JsonElement = root
    for (part in path) {
        current = when (part) {
            is JsonPathPart.Key -> (current as? JsonObject)?.get(part.value) ?: return JsonPathLookup(false, null)
            is JsonPathPart.Index -> (current as? JsonArray)?.getOrNull(part.value) ?: return JsonPathLookup(false, null)
        }
    }
    return JsonPathLookup(true, current)
}

internal fun getJsonPath(root: JsonElement, path: List<JsonPathPart>): JsonElement? = lookupJsonPath(root, path).value

internal fun parseLooseJson(raw: String): JsonElement {
    val text = raw.trim()
    if (text.isEmpty()) return JsonNull
    if (text.length >= 2 && text.first() == '\'' && text.last() == '\'') return JsonPrimitive(text.substring(1, text.lastIndex))
    return runCatching { Json.parseToJsonElement(text) }.getOrElse {
        when (text.lowercase()) {
            "true" -> JsonPrimitive(true)
            "false" -> JsonPrimitive(false)
            "null" -> JsonNull
            else -> text.toLongOrNull()?.let(::JsonPrimitive)
                ?: text.toDoubleOrNull()?.let(::JsonPrimitive)
                ?: JsonPrimitive(text.removeSurrounding("'", "'"))
        }
    }
}

internal fun JsonElement.asObjectOrEmpty(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonObject.withField(name: String, value: JsonElement): JsonObject = JsonObject(LinkedHashMap(this).also { it[name] = frozen(value) })
internal fun JsonObject.withoutField(name: String): JsonObject = JsonObject(LinkedHashMap(this).also { it.remove(name) })

internal fun domainValidation(code: String, message: String) = com.stmini.core.model.DomainResult.Err(
    com.stmini.core.model.DomainError.Validation(code, message),
)
