package com.stmini.core.engine.prompt

import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.*

data class OpenAiPromptOrderEntry(val identifier: String, val enabled: Boolean)
data class OpenAiPrompt(
    val identifier: String,
    val name: String = identifier,
    val role: String = "system",
    val content: String = "",
    val systemPrompt: Boolean = false,
    val marker: Boolean = false,
    val injectionPosition: Int = 0,
    val injectionDepth: Int = 4,
    val injectionOrder: Int = 100,
    val forbidOverrides: Boolean = false,
    val enabled: Boolean = true,
    val raw: JsonObject,
)
data class OpenAiPreset(
    val prompts: List<OpenAiPrompt>,
    val promptOrder: List<OpenAiPromptOrderEntry>,
    val raw: JsonObject,
    val unknownFields: JsonObject,
)

/** Reads OpenAI Chat Completion preset JSON without discarding unrecognized fields. */
object OpenAiPresetParser {
    fun parse(document: RawJsonDocument, characterId: String? = null): OpenAiPreset {
        val root = document.root.jsonObject
        val prompts = root["prompts"]?.jsonArray.orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.string("identifier") ?: return@mapNotNull null
            OpenAiPrompt(id, obj.string("name") ?: id, obj.string("role") ?: "system", obj.string("content") ?: "",
                obj.boolean("system_prompt"), obj.boolean("marker"), obj.int("injection_position") ?: 0,
                obj.int("injection_depth") ?: 4, obj.int("injection_order") ?: 100,
                obj.boolean("forbid_overrides"), obj.boolean("enabled", true), obj)
        }
        val orders = root["prompt_order"]?.jsonArray.orEmpty()
        val preferred = characterId?.let { id -> orders.firstOrNull { it is JsonObject && it["character_id"]?.toString()?.trim('"') == id } }
        val chosen = preferred ?: orders.firstOrNull { it is JsonObject && it["character_id"]?.jsonPrimitive?.contentOrNull in setOf("100001", "100000") } ?: orders.firstOrNull()
        val order = chosen?.jsonObject?.get("order")?.jsonArray.orEmpty().mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.string("identifier") ?: return@mapNotNull null
            OpenAiPromptOrderEntry(id, obj.boolean("enabled", true))
        }
        val known = setOf("prompts", "prompt_order", "system_prompt", "jailbreak_prompt", "new_chat_prompt", "impersonation_prompt", "wi_format", "scenario_format", "personality_format")
        return OpenAiPreset(prompts, order, root, JsonObject(root.filterKeys { it !in known }))
    }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.boolean(key: String, default: Boolean = false) = this[key]?.jsonPrimitive?.booleanOrNull ?: default
    private fun JsonObject.int(key: String) = this[key]?.jsonPrimitive?.intOrNull
}
