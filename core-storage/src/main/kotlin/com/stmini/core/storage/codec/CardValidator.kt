package com.stmini.core.storage.codec

import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Mirrors SillyTavern's TavernCardValidator, including JavaScript truthiness/Number rules. */
object CardValidator {
    fun validate(document: RawJsonDocument): CardValidationResult {
        val root = document.root as? JsonObject ?: return CardValidationResult(false, error = "card")
        if (validateV1(root).valid) return CardValidationResult(true, CardSpecVersion.V1)
        if (validateV2(root).valid) return CardValidationResult(true, CardSpecVersion.V2)
        val v3 = validateV3(root)
        return if (v3.valid) CardValidationResult(true, CardSpecVersion.V3) else CardValidationResult(false, error = v3.error)
    }

    private data class Attempt(val valid: Boolean, val error: String?)

    private fun validateV1(o: JsonObject): Attempt {
        val required = listOf("name", "description", "personality", "scenario", "first_mes", "mes_example")
        val missing = required.firstOrNull { !o.containsKey(it) }
        return if (missing == null) Attempt(true, null) else Attempt(false, missing)
    }

    private fun validateV2(o: JsonObject): Attempt {
        if ((o["spec"] as? JsonPrimitive)?.content != "chara_card_v2") return Attempt(false, "spec")
        if ((o["spec_version"] as? JsonPrimitive)?.content != "2.0") return Attempt(false, "spec_version")
        val data = o["data"] as? JsonObject ?: return Attempt(false, "No tavern card data found")
        val fields = listOf("name", "description", "personality", "scenario", "first_mes", "mes_example", "creator_notes", "system_prompt", "post_history_instructions", "alternate_greetings", "tags", "creator", "character_version", "extensions")
        val missing = fields.firstOrNull { !data.containsKey(it) }
        if (missing != null) return Attempt(false, "data.$missing")
        if (data["alternate_greetings"] !is JsonArray) return Attempt(false, "data.alternate_greetings")
        if (data["tags"] !is JsonArray) return Attempt(false, "data.tags")
        if (!isJsObject(data["extensions"])) return Attempt(false, "data.extensions")
        val book = data["character_book"]
        if (isFalsy(book)) return Attempt(true, null)
        val characterBook = book as? JsonObject ?: return Attempt(false, "data.character_book.extensions")
        if (!characterBook.containsKey("extensions")) return Attempt(false, "data.character_book.extensions")
        if (!characterBook.containsKey("entries")) return Attempt(false, "data.character_book.entries")
        if (characterBook["entries"] !is JsonArray) return Attempt(false, "data.character_book.entries")
        if (!isJsObject(characterBook["extensions"])) return Attempt(false, "data.character_book.extensions")
        return Attempt(true, null)
    }

    private fun isFalsy(element: JsonElement?): Boolean = when (element) {
        null, JsonNull -> true
        is JsonPrimitive -> element.booleanOrNull == false || (!element.isString && element.content.toDoubleOrNull() == 0.0) || (element.isString && element.content.isEmpty())
        else -> false
    }

    private fun isJsObject(element: JsonElement?): Boolean = element is JsonObject || element is JsonNull || element is JsonArray

    private fun validateV3(o: JsonObject): Attempt {
        if ((o["spec"] as? JsonPrimitive)?.content != "chara_card_v3") return Attempt(false, "spec")
        val version = jsNumber(o["spec_version"])
        if (version == null || version < 3.0 || version >= 4.0) return Attempt(false, "spec_version")
        if (o["data"] == null || o["data"] is JsonNull || o["data"] is JsonPrimitive) return Attempt(false, "No tavern card data found")
        return Attempt(true, null)
    }

    /** JavaScript Number(value) for JSON values used by card metadata. */
    private fun jsNumber(element: JsonElement?): Double? = when (element) {
        null, JsonNull -> 0.0
        is JsonPrimitive -> when {
            element.booleanOrNull != null -> if (element.booleanOrNull == true) 1.0 else 0.0
            else -> parseJsNumberString(element.content, element.isString)
        }
        is JsonArray -> parseJsNumberString(element.joinToString(",") { javascriptArrayItem(it) }, true)
        is JsonObject -> null
    }

    private fun javascriptArrayItem(element: JsonElement): String = when (element) {
        JsonNull -> ""
        is JsonArray -> element.joinToString(",") { javascriptArrayItem(it) }
        is JsonPrimitive -> element.content
        is JsonObject -> "[object Object]"
    }

    private fun parseJsNumberString(raw: String, quoted: Boolean): Double? {
        val value = raw.trim()
        if (value.isEmpty()) return 0.0
        if (value == "Infinity" || value == "+Infinity") return Double.POSITIVE_INFINITY
        if (value == "-Infinity") return Double.NEGATIVE_INFINITY
        if (value.startsWith("0x", ignoreCase = true)) return value.substring(2).toLongOrNull(16)?.toDouble()
        if (value.startsWith("0b", ignoreCase = true)) return value.substring(2).toLongOrNull(2)?.toDouble()
        if (value.startsWith("0o", ignoreCase = true)) return value.substring(2).toLongOrNull(8)?.toDouble()
        return value.toDoubleOrNull()
    }
}
