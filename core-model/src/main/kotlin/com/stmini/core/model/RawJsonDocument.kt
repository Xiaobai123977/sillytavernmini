package com.stmini.core.model

import java.math.BigDecimal
import kotlinx.serialization.json.*

class RawJsonDocument private constructor(val root: JsonElement) {
    fun canonicalEquals(other: RawJsonDocument): Boolean = canonical(root, other.root)

    fun patchAt(path: List<String>, op: PatchValue): DomainResult<RawJsonDocument> {
        if (path.isEmpty()) return DomainResult.Err(DomainError.Validation("empty_path", "Path cannot be empty"))
        fun update(node: JsonObject, index: Int): JsonObject? {
            val key = path[index]
            val copy = LinkedHashMap(node)
            if (index == path.lastIndex) {
                when (op) {
                    is PatchValue.Set -> copy[key] = deepFreeze(op.element)
                    PatchValue.Remove -> copy.remove(key)
                }
                return JsonObject(copy)
            }
            val child = node[key]
            if (child == null && op is PatchValue.Set) {
                copy[key] = update(JsonObject(emptyMap()), index + 1) ?: return null
                return JsonObject(copy)
            }
            if (child !is JsonObject) return null
            copy[key] = update(child, index + 1) ?: return null
            return JsonObject(copy)
        }
        if (root !is JsonObject) return DomainResult.Err(DomainError.Validation("path_type_mismatch", "Root is not an object"))
        val result = update(root, 0) ?: return DomainResult.Err(DomainError.Validation("path_type_mismatch", "Path parent is missing or not an object"))
        return DomainResult.Ok(of(result))
    }

    companion object {
        fun empty() = RawJsonDocument(JsonObject(emptyMap()))
        fun fromJsonString(raw: String): RawJsonDocument = of(Json.parseToJsonElement(raw))
        fun fromJsonObject(obj: JsonObject): RawJsonDocument = of(obj)
        fun of(element: JsonElement) = RawJsonDocument(deepFreeze(element))
        internal fun deepFreeze(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(LinkedHashMap(element.mapValues { deepFreeze(it.value) }))
            is JsonArray -> JsonArray(element.map(::deepFreeze))
            else -> element
        }
        private fun canonical(a: JsonElement, b: JsonElement): Boolean = when {
            a is JsonObject && b is JsonObject -> a.keys == b.keys && a.all { (k, v) -> canonical(v, b[k]!!) }
            a is JsonArray && b is JsonArray -> a.size == b.size && a.indices.all { canonical(a[it], b[it]) }
            a is JsonPrimitive && b is JsonPrimitive -> when {
                a.isString != b.isString -> false
                a.booleanOrNull != null || b.booleanOrNull != null -> a.booleanOrNull == b.booleanOrNull
                a.isString -> a.content == b.content
                else -> runCatching { BigDecimal(a.content).compareTo(BigDecimal(b.content)) == 0 }.getOrDefault(a.content == b.content)
            }
            else -> a == b
        }
    }
}
