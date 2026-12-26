package com.stmini.core.engine.worldinfo

import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.*

/** Injection locations supported by SillyTavern's world_info_position enum and CCv3 decorators. */
enum class WorldInfoPosition(val upstreamValue: Int) {
    BEFORE_CHAR(0), AFTER_CHAR(1), AN_TOP(2), AN_BOTTOM(3), AT_DEPTH(4), EM_TOP(5), EM_BOTTOM(6), OUTLET(7);

    companion object {
        fun parseOrNull(raw: String): WorldInfoPosition? = when (raw.trim().lowercase()) {
            "0", "before_char", "before", "beforechar", "before_desc" -> BEFORE_CHAR
            "1", "after_char", "after", "afterchar", "after_desc", "personality", "scenario" -> AFTER_CHAR
            "2", "antop", "an_top" -> AN_TOP
            "3", "anbottom", "an_bottom" -> AN_BOTTOM
            "4", "at_depth", "atdepth" -> AT_DEPTH
            "5", "emtop", "em_top" -> EM_TOP
            "6", "embottom", "em_bottom" -> EM_BOTTOM
            "7", "outlet" -> OUTLET
            else -> null
        }

        fun parse(value: JsonElement?): WorldInfoPosition = when (value) {
            is JsonPrimitive -> parseOrNull(value.content) ?: BEFORE_CHAR
            else -> BEFORE_CHAR
        }
    }
}

data class WorldInfoEntry(
    val uid: String,
    val key: List<String> = emptyList(),
    val secondaryKeys: List<String> = emptyList(),
    val comment: String = "",
    val content: String = "",
    val constant: Boolean = false,
    val selective: Boolean = false,
    val selectiveLogic: Int = 0,
    val order: Int = 0,
    val position: WorldInfoPosition = WorldInfoPosition.BEFORE_CHAR,
    val depth: Int = 4,
    val role: String = "system",
    val disabled: Boolean = false,
    val probability: Double = 100.0,
    val useProbability: Boolean = true,
    val excludeRecursion: Boolean = false,
    val preventRecursion: Boolean = false,
    val delayUntilRecursion: Int = 0,
    val scanDepth: Int? = null,
    val caseSensitive: Boolean? = null,
    val matchWholeWords: Boolean? = null,
    val useGroupScoring: Boolean? = null,
    val group: String = "",
    val groupOverride: Boolean = false,
    val groupWeight: Double = 100.0,
    val sticky: Int? = null,
    val cooldown: Int? = null,
    val delay: Int? = null,
    val ignoreBudget: Boolean = false,
    val outletName: String = "",
    val triggers: List<String> = emptyList(),
    val matchPersonaDescription: Boolean = false,
    val matchCharacterDescription: Boolean = false,
    val matchCharacterPersonality: Boolean = false,
    val matchCharacterDepthPrompt: Boolean = false,
    val matchScenario: Boolean = false,
    val matchCreatorNotes: Boolean = false,
    val matchAuthorsNote: Boolean = false,
    val source: String = "",
    val raw: JsonObject = JsonObject(emptyMap()),
    val useRegex: Boolean = true,
    val priority: Int? = null,
    val automationId: String = "",
    val vectorized: Boolean = false,
    val displayIndex: Int? = null,
    val decorators: WorldInfoDecorators = WorldInfoDecorators(),
) {
    /** Alias matching SillyTavern's "Prioritize Inclusion" UI label for [groupOverride]. */
    val prioritizeInclusion: Boolean
        get() = groupOverride
}

/** Lossless normalizer for standalone World Info files, CCv3 Lorebook V3 files, and V2/V3 character books. */
object WorldInfoParser {
    fun parse(document: RawJsonDocument, source: String = ""): List<WorldInfoEntry> {
        val root = document.root as? JsonObject ?: return emptyList()
        val rootData = root["data"] as? JsonObject
        val standaloneEntries = root["entries"]
        if (standaloneEntries != null) return parseEntries(standaloneEntries, source)
        val book = (root["character_book"] ?: rootData?.get("character_book")) as? JsonObject
        if (book != null) return parseEntries(book["entries"] ?: JsonArray(emptyList()), source)
        val lorebookV3Entries = rootData?.get("entries")
        if (lorebookV3Entries != null) return parseEntries(lorebookV3Entries, source)
        return emptyList()
    }

    private fun parseEntries(element: JsonElement, source: String): List<WorldInfoEntry> {
        val values = when (element) {
            is JsonObject -> element.entries.map { (uid, value) -> uid to value }
            is JsonArray -> element.mapIndexed { index, value -> index.toString() to value }
            else -> emptyList()
        }
        return values.mapNotNull { (mapUid, value) ->
            val o = value as? JsonObject ?: return@mapNotNull null
            fun pick(vararg names: String): JsonElement? = names.firstNotNullOfOrNull { name ->
                val extVal = o["extensions"]?.jsonObjectOrNull()?.get(name)?.takeUnless { it is JsonNull }
                extVal ?: o[name]?.takeUnless { it is JsonNull }
            }
            fun str(vararg names: String, default: String = ""): String =
                pick(*names)?.let { (it as? JsonPrimitive)?.contentOrNull } ?: default
            fun bool(vararg names: String, default: Boolean = false): Boolean =
                pick(*names)?.let { (it as? JsonPrimitive)?.booleanOrNull ?: (it as? JsonPrimitive)?.content?.toBooleanStrictOrNull() } ?: default
            fun int(vararg names: String, default: Int = 0): Int =
                pick(*names)?.jsonPrimitiveOrNull()?.content?.toDoubleOrNull()?.toInt() ?: default
            fun nullableInt(vararg names: String): Int? =
                pick(*names)?.jsonPrimitiveOrNull()?.content?.toDoubleOrNull()?.toInt()
            fun number(vararg names: String, default: Double = 0.0): Double =
                pick(*names)?.jsonPrimitiveOrNull()?.content?.toDoubleOrNull() ?: default
            fun role(): String {
                val rawRole = pick("role")?.jsonPrimitiveOrNull()?.contentOrNull ?: return "system"
                return when (rawRole.trim().lowercase()) {
                    "0", "system" -> "system"
                    "1", "user" -> "user"
                    "2", "assistant" -> "assistant"
                    else -> rawRole.trim().lowercase()
                }
            }
            fun strings(vararg names: String): List<String> {
                val item = pick(*names) ?: return emptyList()
                return when (item) {
                    is JsonArray -> item.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    is JsonPrimitive -> item.content.split(',', '\n').map(String::trim).filter(String::isNotEmpty)
                    else -> emptyList()
                }
            }
            val enabled = pick("enabled")?.jsonPrimitiveOrNull()?.booleanOrNull
            val delayRecursion = pick("delayUntilRecursion", "delay_until_recursion")
            val delayLevel = when (delayRecursion) {
                is JsonPrimitive -> if (delayRecursion.booleanOrNull == true) 1 else delayRecursion.content.toDoubleOrNull()?.toInt() ?: 0
                else -> 0
            }
            val rawContent = str("content", "entry")
            val parsedDecorators = WorldInfoDecoratorParser.parse(rawContent)
            WorldInfoEntry(
                uid = str("uid", "id", default = mapUid),
                key = strings("key", "keys"),
                secondaryKeys = strings("keysecondary", "secondary_keys"),
                comment = str("comment", "name"),
                content = parsedDecorators.content,
                constant = bool("constant"),
                selective = bool("selective"),
                selectiveLogic = int("selectiveLogic", "selective_logic"),
                order = int("order", "insertion_order"),
                position = WorldInfoPosition.parse(pick("position")),
                depth = int("depth", default = 4),
                role = role(),
                disabled = pick("disable")?.jsonPrimitiveOrNull()?.booleanOrNull ?: enabled?.not() ?: false,
                probability = number("probability", default = 100.0),
                useProbability = bool("useProbability", "use_probability", default = true),
                excludeRecursion = bool("excludeRecursion", "exclude_recursion"),
                preventRecursion = bool("preventRecursion", "prevent_recursion"),
                delayUntilRecursion = delayLevel,
                scanDepth = nullableInt("scanDepth", "scan_depth"),
                caseSensitive = pick("caseSensitive", "case_sensitive")?.jsonPrimitiveOrNull()?.booleanOrNull,
                matchWholeWords = pick("matchWholeWords", "match_whole_words")?.jsonPrimitiveOrNull()?.booleanOrNull,
                useGroupScoring = pick("useGroupScoring", "use_group_scoring")?.jsonPrimitiveOrNull()?.booleanOrNull,
                group = str("group"),
                groupOverride = bool("groupOverride", "group_override", "prioritizeInclusion", "prioritize_inclusion"),
                groupWeight = number("groupWeight", "group_weight", default = 100.0),
                sticky = nullableInt("sticky"),
                cooldown = nullableInt("cooldown"),
                delay = nullableInt("delay"),
                ignoreBudget = bool("ignoreBudget", "ignore_budget"),
                outletName = str("outletName", "outlet_name"),
                triggers = strings("triggers"),
                matchPersonaDescription = bool("matchPersonaDescription", "match_persona_description"),
                matchCharacterDescription = bool("matchCharacterDescription", "match_character_description"),
                matchCharacterPersonality = bool("matchCharacterPersonality", "match_character_personality"),
                matchCharacterDepthPrompt = bool("matchCharacterDepthPrompt", "match_character_depth_prompt"),
                matchScenario = bool("matchScenario", "match_scenario"),
                matchCreatorNotes = bool("matchCreatorNotes", "match_creator_notes"),
                matchAuthorsNote = bool("matchAuthorsNote", "match_authors_note"),
                source = source,
                raw = o,
                useRegex = bool("useRegex", "use_regex", default = true),
                priority = nullableInt("priority"),
                automationId = str("automationId", "automation_id"),
                vectorized = bool("vectorized"),
                displayIndex = nullableInt("displayIndex", "display_index"),
                decorators = parsedDecorators.decorators,
            )
        }
    }

    private fun JsonElement.jsonObjectOrNull() = this as? JsonObject
    private fun JsonElement.jsonPrimitiveOrNull() = this as? JsonPrimitive
}
