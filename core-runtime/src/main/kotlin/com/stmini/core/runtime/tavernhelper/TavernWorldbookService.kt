package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.serialization.json.*

/** Stable-ID view of a worldbook entry. raw retains every field supplied by SillyTavern. */
data class TavernWorldbookEntry(val id: String, val raw: RawJsonDocument, val storageKey: String? = null) {
    val fields: JsonObject get() = raw.root as? JsonObject ?: JsonObject(emptyMap())
}

class TavernWorldbookService(
    private val repository: WorldbookRepository,
    private val settings: SettingsRepository? = null,
) {
    suspend fun listSummaries(): DomainResult<List<WorldbookSummary>> {
        val collected = mutableListOf<WorldbookSummary>()
        var cursor: String? = null
        do {
            val page = when (val result = repository.listPage(PageRequest(limit = 200, cursor = cursor))) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            collected += page.items
            cursor = page.nextCursor
        } while (cursor != null)
        return DomainResult.Ok(collected)
    }

    suspend fun getBoundWorldbookNames(characterId: CharacterId?): DomainResult<List<String>> {
        val summaries = when (val listed = listSummaries()) {
            is DomainResult.Err -> return listed
            is DomainResult.Ok -> listed.value
        }
        val byId = summaries.associateBy { it.id }
        val boundIds = if (characterId != null) {
            settings?.activeWorldbookState?.value?.characterBindings?.get(characterId).orEmpty()
        } else emptyList()
        val names = if (boundIds.isNotEmpty()) {
            boundIds.mapNotNull { byId[it]?.name }
        } else {
            summaries.map { it.name }
        }
        return DomainResult.Ok(names)
    }

    suspend fun getWorldbook(id: WorldbookId): DomainResult<List<TavernWorldbookEntry>> = readEntries(id)

    suspend fun readEntries(id: WorldbookId): DomainResult<List<TavernWorldbookEntry>> {
        val detail = when (val result = repository.get(id)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        return DomainResult.Ok(decodeEntries(detail.rawDocument))
    }

    suspend fun patchEntry(
        worldbookId: WorldbookId,
        entryId: String,
        fields: RawJsonDocument,
        baseRevision: Long,
    ): DomainResult<WorldbookDetail> {
        return mutate(worldbookId, baseRevision) { entries ->
            val index = entries.indexOfFirst { it.id == entryId }
            if (index < 0) throw MissingEntry(entryId)
            val updated = RawJsonDocument.of(deepMerge(entries[index].raw.root, fields.root))
            entries.toMutableList().also { it[index] = entries[index].copy(raw = updated) }
        }
    }

    suspend fun createEntry(
        worldbookId: WorldbookId,
        fields: RawJsonDocument,
        baseRevision: Long,
    ): DomainResult<WorldbookDetail> {
        return mutate(worldbookId, baseRevision) { entries ->
            val objectFields = fields.root as? JsonObject ?: throw InvalidEntry("Worldbook entry must be a JSON object")
            val requested = objectFields["uid"]?.jsonPrimitive?.contentOrNull ?: objectFields["id"]?.jsonPrimitive?.contentOrNull
            val id = requested ?: nextId(entries)
            if (entries.any { it.id == id }) throw InvalidEntry("Worldbook entry id already exists: $id")
            entries + TavernWorldbookEntry(id, RawJsonDocument.of(objectFields), id)
        }
    }

    suspend fun deleteEntry(worldbookId: WorldbookId, entryId: String, baseRevision: Long): DomainResult<WorldbookDetail> =
        mutate(worldbookId, baseRevision) { entries ->
            if (entries.none { it.id == entryId }) throw MissingEntry(entryId)
            entries.filterNot { it.id == entryId }
        }

    suspend fun reorder(worldbookId: WorldbookId, orderedEntryIds: List<String>, baseRevision: Long): DomainResult<WorldbookDetail> =
        mutate(worldbookId, baseRevision) { entries ->
            val byId = entries.associateBy { it.id }
            val selected = orderedEntryIds.mapNotNull(byId::get)
            val rest = entries.filterNot { it.id in orderedEntryIds.toSet() }
            selected + rest
        }

    suspend fun clone(worldbookId: WorldbookId, newName: String): DomainResult<WorldbookDetail> {
        val source = repository.get(worldbookId)
        if (source is DomainResult.Err) return source
        return repository.importJson((source as DomainResult.Ok).value.rawDocument.root.toString(), newName)
    }

    suspend fun bindGlobal(id: WorldbookId, enabled: Boolean, baseRevision: Long): DomainResult<ActiveWorldbookState> {
        val repo = settings ?: return DomainResult.Err(DomainError.Validation("settings_repository_required", "Worldbook binding requires a SettingsRepository"))
        return repo.setGlobalWorldbookEnabled(id, enabled, baseRevision)
    }

    suspend fun bindCharacter(characterId: CharacterId, worldbookIds: List<WorldbookId>, baseRevision: Long): DomainResult<ActiveWorldbookState> {
        val repo = settings ?: return DomainResult.Err(DomainError.Validation("settings_repository_required", "Worldbook binding requires a SettingsRepository"))
        return repo.setCharacterWorldbookBindings(characterId, worldbookIds, baseRevision)
    }

    suspend fun bindChat(chatId: ChatId, worldbookIds: List<WorldbookId>, baseRevision: Long): DomainResult<ActiveWorldbookState> {
        val repo = settings ?: return DomainResult.Err(DomainError.Validation("settings_repository_required", "Worldbook binding requires a SettingsRepository"))
        return repo.setChatWorldbookBindings(chatId, worldbookIds, baseRevision)
    }

    suspend fun unbind(id: WorldbookId): DomainResult<ActiveWorldbookState> {
        val repo = settings ?: return DomainResult.Err(DomainError.Validation("settings_repository_required", "Worldbook binding requires a SettingsRepository"))
        return repo.removeWorldbookReferences(id)
    }

    private suspend fun mutate(
        id: WorldbookId,
        baseRevision: Long,
        transform: (List<TavernWorldbookEntry>) -> List<TavernWorldbookEntry>,
    ): DomainResult<WorldbookDetail> {
        val detail = when (val result = repository.get(id)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val oldEntries = decodeEntries(detail.rawDocument)
        val nextEntries = try {
            transform(oldEntries)
        } catch (error: MissingEntry) {
            return DomainResult.Err(DomainError.NotFound("worldbook_entry", error.id, "Worldbook entry not found"))
        } catch (error: InvalidEntry) {
            return DomainResult.Err(DomainError.Validation("invalid_worldbook_entry", error.message ?: "Invalid worldbook entry"))
        }
        val updatedRoot = encodeEntries(detail.rawDocument.root, nextEntries)
        val oldElement = entriesElement(detail.rawDocument.root)
        val expected = if (oldElement == null) PatchExpected.Absent(false) else PatchExpected.Present.of(oldElement)
        val path = listOf("entries")
        val patch = FieldPatch.of(detail.summary.revision, listOf(FieldPatchOp.of(path, expected, PatchValue.Set.of(updatedRoot.entriesElement))))
        return repository.patch(id, patch)
    }

    private fun decodeEntries(document: RawJsonDocument): List<TavernWorldbookEntry> {
        val root = document.root as? JsonObject ?: return emptyList()
        val entries = root["entries"] ?: return emptyList()
        return when (entries) {
            is JsonArray -> entries.mapIndexed { index, element ->
                val item = element as? JsonObject ?: JsonObject(mapOf("content" to element))
                val id = stableId(item, index.toString())
                TavernWorldbookEntry(id, RawJsonDocument.of(item), null)
            }
            is JsonObject -> entries.map { (key, element) ->
                val item = element as? JsonObject ?: JsonObject(mapOf("content" to element))
                TavernWorldbookEntry(stableId(item, key), RawJsonDocument.of(item), key)
            }
            else -> emptyList()
        }
    }

    private fun encodeEntries(root: JsonElement, entries: List<TavernWorldbookEntry>): EncodedEntries {
        val rootObject = root as? JsonObject ?: JsonObject(emptyMap())
        val original = rootObject["entries"]
        val encoded = if (original is JsonObject) {
            JsonObject(LinkedHashMap<String, JsonElement>().also { map -> entries.forEach { map[it.storageKey ?: it.id] = it.raw.root } })
        } else {
            JsonArray(entries.map { it.raw.root })
        }
        return EncodedEntries(rootObject.withField("entries", encoded), encoded)
    }

    private fun entriesElement(root: JsonElement): JsonElement? = (root as? JsonObject)?.get("entries")
    private fun stableId(item: JsonObject, fallback: String): String =
        item["uid"]?.jsonPrimitive?.contentOrNull ?: item["id"]?.jsonPrimitive?.contentOrNull ?: fallback
    private fun nextId(entries: List<TavernWorldbookEntry>): String {
        val numeric = entries.mapNotNull { it.id.toIntOrNull() }
        return if (numeric.size == entries.size) ((numeric.maxOrNull() ?: -1) + 1).toString() else "entry-${entries.size}"
    }

    private data class EncodedEntries(val root: JsonObject, val entriesElement: JsonElement)
    private class MissingEntry(val id: String) : RuntimeException()
    private class InvalidEntry(message: String) : RuntimeException(message)
}
