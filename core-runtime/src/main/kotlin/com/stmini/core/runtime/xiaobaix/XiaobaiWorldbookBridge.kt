package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.FieldPatch
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.WorldbookId
import com.stmini.core.model.WorldbookRepository
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Lossless adapter for XiaobaiX's { entries, originalData } worldbook envelope. */
class XiaobaiWorldbookBridge(private val repository: WorldbookRepository) {
    data class Document(val raw: RawJsonDocument, val entries: List<JsonElement>, val entriesAreObject: Boolean, val originalData: JsonElement?)

    fun decode(rawJson: String): DomainResult<Document> = try {
        val raw = RawJsonDocument.fromJsonString(rawJson)
        val root = raw.root as? JsonObject ?: return DomainResult.Err(DomainError.Validation("invalid_xiaobaix_worldbook", "Worldbook root must be a JSON object"))
        val entriesValue = root["entries"] ?: return DomainResult.Err(DomainError.Validation("invalid_xiaobaix_worldbook", "Worldbook entries are missing"))
        val entries = when (entriesValue) {
            is JsonArray -> entriesValue.toList()
            is JsonObject -> entriesValue.values.toList()
            else -> return DomainResult.Err(DomainError.Validation("invalid_xiaobaix_worldbook", "Worldbook entries must be an array or ordered object"))
        }
        DomainResult.Ok(Document(raw, entries, entriesValue is JsonObject, root["originalData"]))
    } catch (error: IllegalArgumentException) {
        DomainResult.Err(DomainError.Validation("invalid_xiaobaix_worldbook", error.message ?: "Invalid worldbook JSON"))
    }

    suspend fun import(rawJson: String, nameHint: String? = null) = repository.importJson(rawJson, nameHint)
    suspend fun export(id: WorldbookId) = repository.exportJson(id)
    suspend fun patch(id: WorldbookId, patch: FieldPatch) = repository.patch(id, patch)

    /** Replacing an entry keeps its ordering, identity fields, originalData, and unmentioned fields. */
    fun replaceEntry(document: Document, index: Int, replacement: JsonObject): DomainResult<RawJsonDocument> {
        if (index !in document.entries.indices) return DomainResult.Err(DomainError.Validation("worldbook_entry_missing", "Worldbook entry index is out of range"))
        val root = document.raw.root as JsonObject
        val entries = document.entries.toMutableList()
        entries[index] = mergeEntry(entries[index] as? JsonObject, replacement)
        val updated = LinkedHashMap(root)
        updated["entries"] = if (document.entriesAreObject) {
            val oldEntries = root["entries"] as JsonObject
            JsonObject(LinkedHashMap<String, JsonElement>().apply {
                oldEntries.keys.forEachIndexed { position, key -> put(key, entries[position]) }
            })
        } else JsonArray(entries)
        return DomainResult.Ok(RawJsonDocument.fromJsonObject(JsonObject(updated)))
    }

    private fun mergeEntry(existing: JsonObject?, incoming: JsonObject): JsonObject {
        val merged = LinkedHashMap(existing.orEmpty())
        incoming.forEach { (key, value) ->
            val prior = existing?.get(key)
            merged[key] = if (prior is JsonObject && value is JsonObject) mergeEntry(prior, value) else value
        }
        existing?.forEach { (key, value) -> if (key in STABLE_ID_FIELDS) merged[key] = value }
        return JsonObject(merged)
    }

    companion object { private val STABLE_ID_FIELDS = setOf("id", "uid", "entryId", "entry_id") }
}
