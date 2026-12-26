package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.serialization.json.*

/** Identity and routing context available to every Tavern Helper runtime/data/generate call. */
data class TavernCallContext(
    val requestId: String,
    val frameId: String,
    val runtimeId: String,
    val scopeEpoch: Long,
    val chatId: ChatId? = null,
    val messageId: MessageId? = null,
    val swipeId: Int? = null,
    val extensionId: String? = null,
)

internal fun JsonObject.optString(vararg names: String): String? {
    for (name in names) {
        val element = this[name] ?: continue
        if (element is JsonNull) return null
        (element as? JsonPrimitive)?.let { return it.contentOrNull ?: it.content }
    }
    return null
}

internal fun JsonObject.optBoolean(default: Boolean = false, vararg names: String): Boolean {
    for (name in names) {
        val primitive = this[name] as? JsonPrimitive ?: continue
        primitive.booleanOrNull?.let { return it }
    }
    return default
}

internal fun JsonObject.optInt(default: Int? = null, vararg names: String): Int? {
    for (name in names) {
        val primitive = this[name] as? JsonPrimitive ?: continue
        primitive.intOrNull?.let { return it }
        primitive.doubleOrNull?.let { return it.toInt() }
        primitive.contentOrNull?.trim()?.toIntOrNull()?.let { return it }
    }
    return default
}

internal fun JsonObject.optDouble(default: Double? = null, vararg names: String): Double? {
    for (name in names) {
        val primitive = this[name] as? JsonPrimitive ?: continue
        primitive.doubleOrNull?.let { return it }
        primitive.contentOrNull?.trim()?.toDoubleOrNull()?.let { return it }
    }
    return default
}

internal fun JsonObject.optObject(vararg names: String): JsonObject? {
    for (name in names) {
        (this[name] as? JsonObject)?.let { return it }
    }
    return null
}

internal fun JsonObject.optArray(vararg names: String): JsonArray? {
    for (name in names) {
        (this[name] as? JsonArray)?.let { return it }
    }
    return null
}

internal fun JsonElement?.asStringOrNull(): String? = when (this) {
    null, is JsonNull -> null
    is JsonPrimitive -> contentOrNull ?: content
    else -> null
}

internal fun jsonFailValidation(code: String, message: String): DomainResult<Nothing> =
    DomainResult.Err(DomainError.Validation(code, message))

internal fun jsonFailAuth(code: String, message: String): DomainResult<Nothing> =
    DomainResult.Err(DomainError.AuthOrConfig(code, message))

internal fun jsonFailUnsupported(capability: String): DomainResult<Nothing> =
    DomainResult.Err(CapabilityUnsupportedError(capability))

internal fun <T> DomainResult<T>.mapJson(transform: (T) -> JsonElement): DomainResult<JsonElement> = when (this) {
    is DomainResult.Err -> this
    is DomainResult.Ok -> DomainResult.Ok(transform(value))
}

internal fun <T> DomainResult<T>.flatMapJson(transform: (T) -> DomainResult<JsonElement>): DomainResult<JsonElement> = when (this) {
    is DomainResult.Err -> this
    is DomainResult.Ok -> transform(value)
}

internal fun JsonElement.toRawDocument(): RawJsonDocument = RawJsonDocument.of(this)

internal fun JsonObject.with(key: String, value: JsonElement): JsonObject =
    JsonObject(LinkedHashMap(this).also { it[key] = value })

internal fun JsonObject.without(key: String): JsonObject =
    JsonObject(LinkedHashMap(this).also { it.remove(key) })
