package com.stmini.core.runtime.tavernhelper

import kotlinx.serialization.json.*

/**
 * Codec for Tavern Helper's special "binding data" entry embedded in a SillyTavern worldbook.
 * A binding entry lives in the normal entries collection, carries extra.tavern_helper = { scripts: [...] }
 * and is restored as the final disabled entry (uid 1_000_001, order 1_000_000).
 */
object WorldbookBindingCodec {
    const val SETTING_FIELD = "tavern_helper"
    const val MAX_UID = 1_000_000
    const val BINDING_UID = 1_000_001
    const val BINDING_ENTRY_NAME = "酒馆助手绑定数据（勿删）"
    const val BINDING_ENTRY_CONTENT = "这里故意没有填写内容, 不用管它. 这个条目保存着酒馆助手绑定在这本世界书上的数据, 请不要删除这个条目.\nThis entry is intentionally left empty, just ignore it. It stores the Tavern Helper data bound to this worldbook, please do not delete it."

    fun isBindingEntry(entry: JsonElement?): Boolean {
        val obj = entry as? JsonObject ?: return false
        val extra = obj["extra"] as? JsonObject ?: return false
        return SETTING_FIELD in extra
    }

    fun readBinding(root: JsonElement?): JsonObject? {
        val rootObj = root as? JsonObject ?: return null
        val entries = entriesOf(rootObj)
        return mergeBindings(entries)
    }

    fun readBindingScripts(root: JsonElement?): List<JsonElement> =
        (readBinding(root)?.get("scripts") as? JsonArray)?.toList() ?: emptyList()

    fun mergeBindings(entries: List<JsonObject>): JsonObject? {
        val bindingEntries = entries.filter { isBindingEntry(it) }
            .sortedBy { entry -> if ((entry["uid"] as? JsonPrimitive)?.intOrNull == BINDING_UID) 0 else 1 }
        if (bindingEntries.isEmpty()) return null
        val seen = LinkedHashSet<String>()
        val scripts = mutableListOf<JsonElement>()
        for (entry in bindingEntries) {
            val binding = ((entry["extra"] as? JsonObject)?.get(SETTING_FIELD) as? JsonObject) ?: continue
            val list = binding["scripts"] as? JsonArray ?: continue
            for (script in list) {
                val id = (script as? JsonObject)?.optString("id")
                val key = id ?: script.toString()
                if (seen.add(key)) scripts += script
            }
        }
        return buildJsonObject { put("scripts", JsonArray(scripts)) }
    }

    fun makeRawBindingEntry(binding: JsonObject, displayIndex: Int): JsonObject = buildJsonObject {
        put("uid", BINDING_UID)
        putJsonArray("key") {}
        putJsonArray("keysecondary") {}
        put("comment", BINDING_ENTRY_NAME)
        put("content", BINDING_ENTRY_CONTENT)
        put("constant", false)
        put("vectorized", true)
        put("selective", true)
        put("selectiveLogic", 0)
        put("addMemo", true)
        put("order", MAX_UID)
        put("position", 0)
        put("disable", true)
        put("excludeRecursion", true)
        put("preventRecursion", true)
        put("delayUntilRecursion", false)
        put("probability", 0)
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
        put("displayIndex", displayIndex)
        put("extra", buildJsonObject { put(SETTING_FIELD, binding) })
    }

    /** Removes all binding entries; appends one normalized binding entry when scripts are non-empty. */
    fun writeBinding(root: JsonObject, binding: JsonObject?): JsonObject {
        val entries = entriesOf(root).toMutableList()
        entries.removeAll { isBindingEntry(it) }
        val scripts = (binding?.get("scripts") as? JsonArray)?.toList().orEmpty()
        if (scripts.isNotEmpty()) {
            val maxDisplay = entries.maxOfOrNull { entry -> (entry["displayIndex"] as? JsonPrimitive)?.intOrNull ?: 0 } ?: -1
            entries += makeRawBindingEntry(buildJsonObject { put("scripts", JsonArray(scripts)) }, maxDisplay + 1)
        }
        return withEntries(root, entries)
    }

    fun writeBindingScripts(root: JsonObject, scripts: List<JsonElement>): JsonObject =
        writeBinding(root, if (scripts.isEmpty()) null else buildJsonObject { put("scripts", JsonArray(scripts)) })

    fun normalizeBinding(root: JsonObject): JsonObject = writeBinding(root, readBinding(root))

    fun entriesOf(root: JsonObject): List<JsonObject> = when (val entries = root["entries"]) {
        is JsonArray -> entries.mapNotNull { it as? JsonObject }
        is JsonObject -> entries.values.mapNotNull { it as? JsonObject }
        else -> emptyList()
    }

    fun withEntries(root: JsonObject, entries: List<JsonObject>): JsonObject {
        val original = root["entries"]
        val encoded: JsonElement = if (original is JsonObject) {
            JsonObject(LinkedHashMap<String, JsonElement>().also { map ->
                entries.forEach { entry ->
                    val uid = (entry["uid"] as? JsonPrimitive)?.contentOrNull ?: (entry["id"] as? JsonPrimitive)?.contentOrNull
                        ?: entry.hashCode().toString()
                    map[uid] = entry
                }
            })
        } else {
            JsonArray(entries)
        }
        return root.with("entries", encoded)
    }
}
