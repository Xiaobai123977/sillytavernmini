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

internal fun setJsonPath(root: JsonElement, path: List<String>, value: JsonElement): JsonElement {
    require(path.isNotEmpty())
    fun set(node: JsonObject, index: Int): JsonObject {
        val result = LinkedHashMap(node)
        val key = path[index]
        result[key] = if (index == path.lastIndex) frozen(value)
        else set(node[key] as? JsonObject ?: JsonObject(emptyMap()), index + 1)
        return JsonObject(result)
    }
    return set(root as? JsonObject ?: JsonObject(emptyMap()), 0)
}

internal fun removeJsonPath(root: JsonElement, path: List<String>): JsonElement {
    if (path.isEmpty() || root !is JsonObject) return root
    fun remove(node: JsonObject, index: Int): JsonObject {
        val result = LinkedHashMap(node)
        if (index == path.lastIndex) result.remove(path[index])
        else (node[path[index]] as? JsonObject)?.let { result[path[index]] = remove(it, index + 1) }
        return JsonObject(result)
    }
    return remove(root, 0)
}

internal fun getJsonPath(root: JsonElement, path: List<String>): JsonElement? {
    var current: JsonElement? = root
    path.forEach { key -> current = (current as? JsonObject)?.get(key) }
    return current
}

internal fun pathParts(path: String): List<String> = path
    .replace("[", ".")
    .replace("]", "")
    .split('.')
    .filter { it.isNotEmpty() }

internal fun parseLooseJson(raw: String): JsonElement {
    val text = raw.trim()
    if (text.isEmpty()) return JsonNull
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
