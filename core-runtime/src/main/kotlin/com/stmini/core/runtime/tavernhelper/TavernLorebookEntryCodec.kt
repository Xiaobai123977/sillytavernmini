package com.stmini.core.runtime.tavernhelper

import kotlinx.serialization.json.*

/** Bidirectional mapping between SillyTavern raw worldbook entries and Tavern Helper's LorebookEntry/WorldbookEntry API shapes. */
object TavernLorebookEntryCodec {
    private val defaultOriginalEntry: JsonObject = buildJsonObject {
        putJsonArray("key") {}
        putJsonArray("keysecondary") {}
        put("comment", "")
        put("content", "")
        put("constant", false)
        put("vectorized", false)
        put("selective", true)
        put("selectiveLogic", 0)
        put("addMemo", true)
        put("order", 100)
        put("position", 0)
        put("disable", false)
        put("excludeRecursion", false)
        put("preventRecursion", false)
        put("delayUntilRecursion", false)
        put("probability", 100)
        put("useProbability", true)
        put("depth", 4)
        put("group", "")
        put("groupOverride", false)
        put("groupWeight", 100)
        put("scanDepth", JsonNull)
        put("caseSensitive", JsonNull)
        put("matchWholeWords", JsonNull)
        put("useGroupScoring", JsonNull)
        put("automationId", "")
        put("role", 0)
        put("sticky", JsonNull)
        put("cooldown", JsonNull)
        put("delay", JsonNull)
        put("displayIndex", 0)
    }

    private val positionNames = mapOf(
        0 to "before_character_definition",
        1 to "after_character_definition",
        5 to "before_example_messages",
        6 to "after_example_messages",
        2 to "before_author_note",
        3 to "after_author_note",
        4 to "at_depth",
    )

    private val positionCodes = mapOf(
        "before_character_definition" to 0,
        "after_character_definition" to 1,
        "before_example_messages" to 5,
        "after_example_messages" to 6,
        "before_author_note" to 2,
        "after_author_note" to 3,
        "at_depth" to 4,
        "outlet" to 7,
    )

    private val logicNames = mapOf(0 to "and_any", 1 to "not_all", 2 to "not_any", 3 to "and_all")
    private val logicCodes = mapOf("and_any" to 0, "not_all" to 1, "not_any" to 2, "and_all" to 3)

    fun uidOf(entry: JsonObject, fallback: String): String =
        entry.optString("uid") ?: entry.optString("id") ?: fallback

    fun intUid(raw: JsonObject): Int? = raw.optString("uid")?.toIntOrNull()

    fun toLorebookEntry(raw: JsonObject): JsonObject {
        val positionCode = raw.optInt(0, "position") ?: 0
        val role = raw.optInt(0, "role") ?: 0
        val position = if (positionCode == 4) {
            if (role == 1) "at_depth_as_user" else if (role == 2) "at_depth_as_assistant" else "at_depth_as_system"
        } else positionNames[positionCode] ?: "at_depth_as_system"
        val keys = raw.optArray("key", "keys") ?: JsonArray(emptyList())
        val filters = raw.optArray("keysecondary", "filter", "filters") ?: JsonArray(emptyList())
        val logicCode = raw.optInt(0, "selectiveLogic") ?: 0
        val scanDepth: JsonElement = raw["scanDepth"]?.takeIf { it !is JsonNull } ?: JsonPrimitive("same_as_global")
        val caseSensitive: JsonElement = raw["caseSensitive"]?.takeIf { it !is JsonNull } ?: JsonPrimitive("same_as_global")
        val wholeWords: JsonElement = raw["matchWholeWords"]?.takeIf { it !is JsonNull } ?: JsonPrimitive("same_as_global")
        val groupScoring: JsonElement = raw["useGroupScoring"]?.takeIf { it !is JsonNull } ?: JsonPrimitive("same_as_global")
        val automation: JsonElement = raw.optString("automationId", "automation_id")?.takeIf { it.isNotBlank() }?.let(::JsonPrimitive) ?: JsonNull
        val sticky: JsonElement = raw["sticky"]?.let { (it as? JsonPrimitive)?.intOrNull }?.takeIf { it > 0 }?.let(::JsonPrimitive) ?: JsonNull
        val cooldown: JsonElement = raw["cooldown"]?.let { (it as? JsonPrimitive)?.intOrNull }?.takeIf { it > 0 }?.let(::JsonPrimitive) ?: JsonNull
        val delay: JsonElement = raw["delay"]?.let { (it as? JsonPrimitive)?.intOrNull }?.takeIf { it > 0 }?.let(::JsonPrimitive) ?: JsonNull
        val constant = (raw["constant"] as? JsonPrimitive)?.booleanOrNull ?: false
        val vectorized = (raw["vectorized"] as? JsonPrimitive)?.booleanOrNull ?: false
        val disable = (raw["disable"] as? JsonPrimitive)?.booleanOrNull ?: false
        val depthValue: JsonElement = raw["depth"]?.let { (it as? JsonPrimitive)?.intOrNull }?.let(::JsonPrimitive) ?: JsonPrimitive(4)
        return buildJsonObject {
            put("uid", intUid(raw) ?: 0)
            put("display_index", raw.optInt(0, "displayIndex", "display_index") ?: 0)
            put("comment", raw.optString("comment", "name") ?: "")
            put("enabled", !disable)
            put("type", if (constant) "constant" else if (vectorized) "vectorized" else "selective")
            put("position", position)
            put("depth", if (positionCode == 4) depthValue else JsonNull)
            put("order", raw.optInt(100, "order") ?: 100)
            put("probability", raw.optInt(100, "probability") ?: 100)
            put("key", JsonArray(keys.toList()))
            put("keys", JsonArray(keys.toList()))
            put("logic", logicNames[logicCode] ?: "and_any")
            put("filter", JsonArray(filters.toList()))
            put("filters", JsonArray(filters.toList()))
            put("scan_depth", scanDepth)
            put("case_sensitive", caseSensitive)
            put("match_whole_words", wholeWords)
            put("use_group_scoring", groupScoring)
            put("automation_id", automation)
            put("exclude_recursion", (raw["excludeRecursion"] as? JsonPrimitive)?.booleanOrNull ?: false)
            put("prevent_recursion", (raw["preventRecursion"] as? JsonPrimitive)?.booleanOrNull ?: false)
            put("delay_until_recursion", raw["delayUntilRecursion"] ?: JsonPrimitive(false))
            put("content", raw.optString("content") ?: "")
            put("group", raw.optString("group") ?: "")
            put("group_prioritized", (raw["groupOverride"] as? JsonPrimitive)?.booleanOrNull ?: false)
            put("group_weight", raw.optInt(100, "groupWeight") ?: 100)
            put("sticky", sticky)
            put("cooldown", cooldown)
            put("delay", delay)
        }
    }

    /** Accepts either LorebookEntry or WorldbookEntry shapes and merges onto [existing] raw entry. */
    fun fromAnyEntry(entry: JsonObject, uid: Int, displayIndex: Int, existing: JsonObject? = null): JsonObject {
        val isWorldbookShape = entry["strategy"] is JsonObject || entry["recursion"] is JsonObject || entry["effect"] is JsonObject || entry["position"] is JsonObject
        val base = existing ?: defaultOriginalEntry
        val mapped = if (isWorldbookShape) fromWorldbookEntry(entry) else fromLorebookEntry(entry)
        val merged = LinkedHashMap<String, JsonElement>(base)
        mapped.forEach { (key, value) -> merged[key] = value }
        merged["uid"] = JsonPrimitive(uid)
        merged["displayIndex"] = JsonPrimitive(displayIndex)
        return JsonObject(merged)
    }

    fun fromLorebookEntry(entry: JsonObject): JsonObject {
        val result = LinkedHashMap<String, JsonElement>(defaultOriginalEntry)
        result["uid"] = JsonPrimitive(entry.optInt(0, "uid") ?: 0)
        result["displayIndex"] = JsonPrimitive(entry.optInt(0, "display_index", "displayIndex") ?: 0)
        entry.optString("comment", "name")?.let { result["comment"] = JsonPrimitive(it) }
        if ("enabled" in entry) result["disable"] = JsonPrimitive(!(entry["enabled"] as? JsonPrimitive)?.booleanOrNull.orFalse())
        entry.optString("type")?.let { type ->
            result["constant"] = JsonPrimitive(type == "constant")
            result["vectorized"] = JsonPrimitive(type == "vectorized")
            result["selective"] = JsonPrimitive(type == "selective")
        }
        entry.optString("position")?.let { position ->
            if (position.startsWith("at_depth")) {
                result["position"] = JsonPrimitive(4)
                result["role"] = JsonPrimitive(
                    when (position) {
                        "at_depth_as_user" -> 1
                        "at_depth_as_assistant" -> 2
                        else -> 0
                    },
                )
            } else if (position in positionCodes) {
                result["position"] = JsonPrimitive(positionCodes.getValue(position))
                result["role"] = JsonPrimitive(entry.optInt(0, "role") ?: 0)
            }
        }
        if ("depth" in entry) {
            val depth = (entry["depth"] as? JsonPrimitive)?.intOrNull
            result["depth"] = JsonPrimitive(depth ?: 4)
        }
        entry.optInt(null, "order")?.let { result["order"] = JsonPrimitive(it) }
        entry.optInt(null, "probability")?.let { result["probability"] = JsonPrimitive(it) }
        entry.optArray("keys", "key")?.let { keys ->
            result["key"] = JsonArray(keys.toList())
            if ("keys" in entry) result["key"] = JsonArray(keys.toList())
        }
        entry.optString("logic")?.let { logic ->
            logicCodes[logic]?.let { result["selectiveLogic"] = JsonPrimitive(it) }
        }
        entry.optArray("filters", "filter", "keysecondary")?.let { filters ->
            result["keysecondary"] = JsonArray(filters.toList())
        }
        entry["scan_depth"]?.let { result["scanDepth"] = if (it == JsonPrimitive("same_as_global")) JsonNull else it }
        entry["case_sensitive"]?.let { result["caseSensitive"] = if (it == JsonPrimitive("same_as_global")) JsonNull else it }
        entry["match_whole_words"]?.let { result["matchWholeWords"] = if (it == JsonPrimitive("same_as_global")) JsonNull else it }
        entry["use_group_scoring"]?.let { result["useGroupScoring"] = if (it == JsonPrimitive("same_as_global")) JsonNull else it }
        if ("automation_id" in entry) {
            result["automationId"] = JsonPrimitive(entry.optString("automation_id") ?: "")
        }
        entry["exclude_recursion"]?.let { result["excludeRecursion"] = it }
        entry["prevent_recursion"]?.let { result["preventRecursion"] = it }
        entry["delay_until_recursion"]?.let { result["delayUntilRecursion"] = it }
        entry.optString("content")?.let { result["content"] = JsonPrimitive(it) }
        entry.optString("group")?.let { result["group"] = JsonPrimitive(it) }
        entry["group_prioritized"]?.let { result["groupOverride"] = it }
        entry.optInt(null, "group_weight")?.let { result["groupWeight"] = JsonPrimitive(it) }
        entry["sticky"]?.let { result["sticky"] = it }
        entry["cooldown"]?.let { result["cooldown"] = it }
        entry["delay"]?.let { result["delay"] = it }
        return JsonObject(result)
    }

    fun fromWorldbookEntry(entry: JsonObject): JsonObject {
        val result = LinkedHashMap<String, JsonElement>(defaultOriginalEntry)
        entry.optInt(0, "uid")?.let { result["uid"] = JsonPrimitive(it) }
        entry.optInt(0, "display_index", "displayIndex")?.let { result["displayIndex"] = JsonPrimitive(it) }
        entry.optString("name", "comment")?.let { result["comment"] = JsonPrimitive(it) }
        if ("enabled" in entry) result["disable"] = JsonPrimitive(!(entry["enabled"] as? JsonPrimitive)?.booleanOrNull.orFalse())
        val strategy = entry["strategy"] as? JsonObject
        if (strategy != null) {
            val type = strategy.optString("type") ?: "selective"
            result["constant"] = JsonPrimitive(type == "constant")
            result["vectorized"] = JsonPrimitive(type == "vectorized")
            result["selective"] = JsonPrimitive(type == "selective")
            strategy.optArray("keys")?.let { result["key"] = JsonArray(it.toList().map(::plainKey)) }
            val secondary = strategy.optObject("keys_secondary")
            if (secondary != null) {
                logicCodes[secondary.optString("logic")]?.let { result["selectiveLogic"] = JsonPrimitive(it) }
                secondary.optArray("keys")?.let { result["keysecondary"] = JsonArray(it.toList().map(::plainKey)) }
            }
            strategy["scan_depth"]?.let { result["scanDepth"] = if (it == JsonPrimitive("same_as_global")) JsonNull else it }
        } else {
            entry.optArray("keys", "key")?.let { result["key"] = JsonArray(it.toList()) }
            entry.optString("logic")?.let { logic -> logicCodes[logic]?.let { result["selectiveLogic"] = JsonPrimitive(it) } }
            entry.optArray("filters", "filter")?.let { result["keysecondary"] = JsonArray(it.toList()) }
        }
        val position = entry["position"]
        if (position is JsonObject) {
            val type = position.optString("type") ?: "at_depth"
            result["position"] = JsonPrimitive(positionCodes[type] ?: 4)
            val roleName = position.optString("role") ?: "system"
            result["role"] = JsonPrimitive(when (roleName) { "user" -> 1; "assistant" -> 2; else -> 0 })
            position.optInt(null, "depth")?.let { result["depth"] = JsonPrimitive(it) }
            position.optInt(null, "order")?.let { result["order"] = JsonPrimitive(it) }
        } else {
            entry.optString("position")?.let { positionName ->
                result["position"] = JsonPrimitive(positionCodes[positionName] ?: 4)
                if (positionName.startsWith("at_depth")) {
                    result["role"] = JsonPrimitive(when (positionName) { "at_depth_as_user" -> 1; "at_depth_as_assistant" -> 2; else -> 0 })
                }
                entry.optInt(null, "depth")?.let { result["depth"] = JsonPrimitive(it) }
                entry.optInt(null, "order")?.let { result["order"] = JsonPrimitive(it) }
            }
        }
        entry.optString("content")?.let { result["content"] = JsonPrimitive(it) }
        entry.optInt(null, "probability")?.let { result["probability"] = JsonPrimitive(it) }
        entry.optObject("recursion")?.let { recursion ->
            recursion["prevent_incoming"]?.let { result["excludeRecursion"] = it }
            recursion["prevent_outgoing"]?.let { result["preventRecursion"] = it }
            recursion["delay_until"]?.let { result["delayUntilRecursion"] = if (it is JsonNull) JsonPrimitive(false) else it }
        }
        entry.optObject("effect")?.let { effect ->
            effect["sticky"]?.let { result["sticky"] = it }
            effect["cooldown"]?.let { result["cooldown"] = it }
            effect["delay"]?.let { result["delay"] = it }
        }
        // Copy known implicit keys directly.
        listOf("addMemo", "group", "groupOverride", "groupWeight", "caseSensitive", "matchWholeWords", "useGroupScoring", "automationId", "ignoreBudget", "outletName", "triggers", "characterFilter", "scanDepth").forEach { key ->
            entry[key]?.let { result[key] = it }
        }
        (entry["extra"] as? JsonObject)?.let { result["extra"] = it }
        return JsonObject(result)
    }

    private fun plainKey(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> element["key"] ?: element["source"] ?: JsonPrimitive(element.toString())
        else -> element
    }

    private fun Boolean?.orFalse(): Boolean = this ?: false
}
