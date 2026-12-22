package com.stmini.core.storage.repository

import com.stmini.core.model.*
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal data class PageKey(val updatedAt: Long, val id: String)

internal fun <T> paginate(items: List<T>, page: PageRequest, key: (T) -> PageKey): DomainResult<PageResult<T>> {
    val sorted = items.sortedWith(compareByDescending<T> { key(it).updatedAt }.thenBy { key(it).id })
    val cursorKey = page.cursor?.let { cursor ->
        runCatching {
            val parts = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)) as JsonArray
            require(parts.size == 2)
            PageKey(parts[0].jsonPrimitive.content.toLong(), parts[1].jsonPrimitive.content)
        }.getOrElse { return DomainResult.Err(DomainError.Validation("invalid_cursor", "Invalid page cursor")) }
    }
    val remaining = if (cursorKey == null) sorted else sorted.dropWhile { item ->
        val k = key(item)
        !(k.updatedAt < cursorKey.updatedAt || (k.updatedAt == cursorKey.updatedAt && k.id > cursorKey.id))
    }
    val selected = remaining.take(page.limit)
    val more = remaining.size > selected.size
    val next = if (more && selected.isNotEmpty()) key(selected.last()).let {
        val encoded = JsonArray(listOf(JsonPrimitive(it.updatedAt), JsonPrimitive(it.id))).toString()
        Base64.getUrlEncoder().withoutPadding().encodeToString(encoded.toByteArray(StandardCharsets.UTF_8))
    } else null
    return DomainResult.Ok(PageResult.of(selected, next, sorted.size))
}

internal fun notFound(kind: String, id: String) = DomainResult.Err(DomainError.NotFound(kind, id, "$kind not found"))
internal fun conflict(kind: String, id: String, field: String = "revision") = DomainResult.Err(DomainError.Conflict.of(kind, id, setOf(field), "Revision conflict"))
