package com.stmini.core.storage.codec

import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object CardValidator {
    fun validate(document: RawJsonDocument): CardValidationResult {
        val root = document.root as? JsonObject ?: return CardValidationResult(false, error = "card")
        if (v1(root)) return CardValidationResult(true, CardSpecVersion.V1)
        if (v2(root)) return CardValidationResult(true, CardSpecVersion.V2)
        if (v3(root)) return CardValidationResult(true, CardSpecVersion.V3)
        return CardValidationResult(false, error = lastError(root))
    }

    private fun v1(o: JsonObject) = listOf("name", "description", "personality", "scenario", "first_mes", "mes_example").all(o::containsKey)
    private fun v2(o: JsonObject): Boolean {
        if ((o["spec"] as? JsonPrimitive)?.content != "chara_card_v2" || (o["spec_version"] as? JsonPrimitive)?.content != "2.0") return false
        val d = o["data"] as? JsonObject ?: return false
        val fields = listOf("name", "description", "personality", "scenario", "first_mes", "mes_example", "creator_notes", "system_prompt", "post_history_instructions", "alternate_greetings", "tags", "creator", "character_version", "extensions")
        if (!fields.all(d::containsKey)) return false
        if (d["alternate_greetings"] !is JsonArray || d["tags"] !is JsonArray || !isJsObject(d["extensions"])) return false
        val book = d["character_book"] ?: return true
        val b = book as? JsonObject ?: return false
        return listOf("extensions", "entries").all(b::containsKey) && b["entries"] is JsonArray && isJsObject(b["extensions"])
    }
    private fun isJsObject(element: kotlinx.serialization.json.JsonElement?): Boolean = element is JsonObject || element is kotlinx.serialization.json.JsonNull
    private fun v3(o: JsonObject): Boolean {
        if ((o["spec"] as? JsonPrimitive)?.content != "chara_card_v3") return false
        val v = (o["spec_version"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return false
        return v >= 3.0 && v < 4.0 && o["data"] is JsonObject
    }
    private fun lastError(o: JsonObject): String = when {
        o["spec"] == null -> "spec"
        o["data"] == null -> "No tavern card data found"
        else -> "card"
    }
}
