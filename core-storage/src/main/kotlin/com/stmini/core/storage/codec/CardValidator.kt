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
    var lastValidationError: String? = null
        private set

    fun validate(document: RawJsonDocument): CardValidationResult {
        lastValidationError = null
        val root = document.root as? JsonObject
            ?: return CardValidationResult(false, error = "spec").also { lastValidationError = "spec" }

        if (validateV1Internal(root).valid) return CardValidationResult(true, CardSpecVersion.V1)
        if (validateV2Internal(root).valid) return CardValidationResult(true, CardSpecVersion.V2)
        val v3 = validateV3Internal(root)
        return if (v3.valid) {
            CardValidationResult(true, CardSpecVersion.V3)
        } else {
            CardValidationResult(false, error = lastValidationError)
        }
    }

    fun validateV1(document: RawJsonDocument): Boolean {
        lastValidationError = null
        return validateV1Internal(document.root as? JsonObject).valid
    }

    fun validateV1(root: JsonObject): Boolean {
        lastValidationError = null
        return validateV1Internal(root).valid
    }

    fun validateV2(document: RawJsonDocument): Boolean {
        lastValidationError = null
        return (document.root as? JsonObject)?.let { validateV2Internal(it).valid } ?: run {
            lastValidationError = "spec"
            false
        }
    }

    fun validateV2(root: JsonObject): Boolean {
        lastValidationError = null
        return validateV2Internal(root).valid
    }

    fun validateV3(document: RawJsonDocument): Boolean {
        lastValidationError = null
        return (document.root as? JsonObject)?.let { validateV3Internal(it).valid } ?: run {
            lastValidationError = "spec"
            false
        }
    }

    fun validateV3(root: JsonObject): Boolean {
        lastValidationError = null
        return validateV3Internal(root).valid
    }

    private data class Attempt(val valid: Boolean)

    private fun validateV1Internal(o: JsonObject?): Attempt {
        val required = listOf("name", "description", "personality", "scenario", "first_mes", "mes_example")
        val missing = required.firstOrNull { o == null || !o.containsKey(it) }
        return if (missing == null) Attempt(true) else failed(missing)
    }

    private fun validateV2Internal(o: JsonObject): Attempt {
        if ((o["spec"] as? JsonPrimitive)?.content != "chara_card_v2") return failed("spec")
        if ((o["spec_version"] as? JsonPrimitive)?.content != "2.0") return failed("spec_version")

        val dataElement = o["data"]
        if (isFalsy(dataElement)) return failed("No tavern card data found")
        val data = dataElement as? JsonObject
            ?: return failed("data.name")

        val fields = listOf("name", "description", "personality", "scenario", "first_mes", "mes_example", "creator_notes", "system_prompt", "post_history_instructions", "alternate_greetings", "tags", "creator", "character_version", "extensions")
        val missing = fields.firstOrNull { !data.containsKey(it) }
        if (missing != null) return failed("data.$missing")

        // Upstream returns false here without changing lastValidationError.
        if (data["alternate_greetings"] !is JsonArray) return Attempt(false)
        if (data["tags"] !is JsonArray) return Attempt(false)
        if (!isJsObject(data["extensions"])) return Attempt(false)

        val book = data["character_book"]
        if (isFalsy(book)) return Attempt(true)
        val characterBook = book as? JsonObject
            ?: return failed("data.character_book.extensions")
        if (!characterBook.containsKey("extensions")) return failed("data.character_book.extensions")
        if (!characterBook.containsKey("entries")) return failed("data.character_book.entries")
        if (characterBook["entries"] !is JsonArray) return failed("data.character_book.entries")
        if (!isJsObject(characterBook["extensions"])) return failed("data.character_book.extensions")
        return Attempt(true)
    }

    private fun isFalsy(element: JsonElement?): Boolean = when (element) {
        null, JsonNull -> true
        is JsonPrimitive -> element.booleanOrNull == false ||
            (!element.isString && element.content.toDoubleOrNull() == 0.0) ||
            (element.isString && element.content.isEmpty())
        else -> false
    }

    private fun isJsObject(element: JsonElement?): Boolean = element is JsonObject || element is JsonNull || element is JsonArray

    private fun validateV3Internal(o: JsonObject): Attempt {
        if ((o["spec"] as? JsonPrimitive)?.content != "chara_card_v3") return failed("spec")
        val version = jsNumber(o["spec_version"])
        if (version == null || version < 3.0 || version >= 4.0) return failed("spec_version")
        val data = o["data"]
        if (isFalsy(data) || (data !is JsonObject && data !is JsonArray)) return failed("No tavern card data found")
        return Attempt(true)
    }

    private fun failed(error: String): Attempt {
        lastValidationError = error
        return Attempt(false)
    }

    /** JavaScript Number(value) for JSON values used by card metadata. */
    private fun jsNumber(element: JsonElement?): Double? = when (element) {
        null, JsonNull -> 0.0
        is JsonPrimitive -> when {
            element.booleanOrNull != null -> if (element.booleanOrNull == true) 1.0 else 0.0
            else -> parseJsNumberString(element.content)
        }
        is JsonArray -> parseJsNumberString(element.joinToString(",") { javascriptArrayItem(it) })
        is JsonObject -> null
    }

    private fun javascriptArrayItem(element: JsonElement): String = when (element) {
        JsonNull -> ""
        is JsonArray -> element.joinToString(",") { javascriptArrayItem(it) }
        is JsonPrimitive -> element.content
        is JsonObject -> "[object Object]"
    }

    private fun parseJsNumberString(raw: String): Double? {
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
