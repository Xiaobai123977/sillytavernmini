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

    suspend fun listNames(): DomainResult<List<String>> = listSummaries().mapList { summaries -> summaries.map { it.name } }

    suspend fun resolveByName(name: String): DomainResult<WorldbookSummary> {
        val summaries = when (val listed = listSummaries()) {
            is DomainResult.Err -> return listed
            is DomainResult.Ok -> listed.value
        }
        return summaries.firstOrNull { it.name == name }?.let { DomainResult.Ok(it) }
            ?: DomainResult.Err(DomainError.NotFound("worldbook", name, "Worldbook was not found"))
    }

    suspend fun getCharacterBoundNames(characterId: CharacterId): DomainResult<List<String>> {
        val summaries = when (val listed = listSummaries()) {
            is DomainResult.Err -> return listed
            is DomainResult.Ok -> listed.value
        }
        val byId = summaries.associateBy { it.id }
        val boundIds = settings?.activeWorldbookState?.value?.characterBindings?.get(characterId).orEmpty()
        return DomainResult.Ok(boundIds.mapNotNull { byId[it]?.name })
    }

    suspend fun getChatBoundNames(chatId: ChatId): DomainResult<List<String>> {
        val summaries = when (val listed = listSummaries()) {
            is DomainResult.Err -> return listed
            is DomainResult.Ok -> listed.value
        }
        val byId = summaries.associateBy { it.id }
        val boundIds = settings?.activeWorldbookState?.value?.chatBindings?.get(chatId).orEmpty()
        return DomainResult.Ok(boundIds.mapNotNull { byId[it]?.name })
    }

    suspend fun getGlobalBoundNames(): DomainResult<List<String>> {
        val summaries = when (val listed = listSummaries()) {
            is DomainResult.Err -> return listed
            is DomainResult.Ok -> listed.value
        }
        val byId = summaries.associateBy { it.id }
        val boundIds = settings?.activeWorldbookState?.value?.globalEnabledIds.orEmpty()
        return DomainResult.Ok(boundIds.mapNotNull { byId[it]?.name })
    }

    private suspend fun resolveNamesToIds(names: List<String>): DomainResult<List<WorldbookId>> {
        val summaries = when (val listed = listSummaries()) {
            is DomainResult.Err -> return listed
            is DomainResult.Ok -> listed.value
        }
        val byName = summaries.associateBy { it.name }
        val ids = mutableListOf<WorldbookId>()
        for (name in names) {
            val match = byName[name] ?: return DomainResult.Err(DomainError.NotFound("worldbook", name, "Worldbook was not found"))
            if (match.id !in ids) ids += match.id
        }
        return DomainResult.Ok(ids)
    }

    suspend fun rebindCharacterWorldbooks(characterId: CharacterId, names: List<String>, baseRevision: Long): DomainResult<ActiveWorldbookState> {
        val ids = when (val resolved = resolveNamesToIds(names)) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value
        }
        return bindCharacter(characterId, ids, baseRevision)
    }

    suspend fun rebindChatWorldbooks(chatId: ChatId, names: List<String>, baseRevision: Long): DomainResult<ActiveWorldbookState> {
        val ids = when (val resolved = resolveNamesToIds(names)) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value
        }
        return bindChat(chatId, ids, baseRevision)
    }

    suspend fun rebindGlobalWorldbooks(names: List<String>): DomainResult<ActiveWorldbookState> {
        val repo = settings ?: return DomainResult.Err(DomainError.Validation("settings_repository_required", "Worldbook binding requires a SettingsRepository"))
        val targetIds = when (val resolved = resolveNamesToIds(names)) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value.toSet()
        }
        var state = repo.activeWorldbookState.value
        val current = state.globalEnabledIds.toSet()
        for (id in current - targetIds) {
            val result = repo.setGlobalWorldbookEnabled(id, false, state.revision)
            if (result is DomainResult.Err) return result
            state = (result as DomainResult.Ok).value
        }
        for (id in targetIds - state.globalEnabledIds.toSet()) {
            val result = repo.setGlobalWorldbookEnabled(id, true, state.revision)
            if (result is DomainResult.Err) return result
            state = (result as DomainResult.Ok).value
        }
        return DomainResult.Ok(state)
    }

    suspend fun deleteWorldbookByName(name: String): DomainResult<Boolean> {
        val summary = when (val resolved = resolveByName(name)) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value
        }
        val deleted = repository.delete(summary.id)
        if (deleted is DomainResult.Err) return deleted
        settings?.removeWorldbookReferences(summary.id)
        return DomainResult.Ok(true)
    }

    suspend fun replaceWorldbookEntries(name: String, entries: List<JsonObject>, createIfMissing: Boolean = false): DomainResult<List<JsonObject>> {
        val summary = when (val resolved = resolveByName(name)) {
            is DomainResult.Err -> {
                if (!createIfMissing) return resolved
                val created = repository.create(name)
                if (created is DomainResult.Err) return created
                (created as DomainResult.Ok).value.summary
            }
            is DomainResult.Ok -> resolved.value
        }
        val detail = when (val fetched = repository.get(summary.id)) {
            is DomainResult.Err -> return fetched
            is DomainResult.Ok -> fetched.value
        }
        val oldRoot = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val binding = WorldbookBindingCodec.readBinding(oldRoot)
        val used = LinkedHashSet<Int>()
        var nextUid = 0
        fun allocate(): Int {
            while (nextUid in used) nextUid++
            used += nextUid
            return nextUid++
        }
        val mapped = entries.mapIndexed { index, entry ->
            val requested = entry.optInt(null, "uid")
            val uid = if (requested != null && requested != WorldbookBindingCodec.BINDING_UID && used.add(requested)) requested else allocate()
            TavernLorebookEntryCodec.fromAnyEntry(entry, uid, index)
        }
        val bindingRoot = WorldbookBindingCodec.writeBinding(WorldbookBindingCodec.withEntries(oldRoot, mapped), binding)
        return when (val updated = writeEntriesRoot(summary.id, detail, bindingRoot["entries"] ?: JsonArray(emptyList()))) {
            is DomainResult.Err -> updated
            is DomainResult.Ok -> DomainResult.Ok(decodeAllEntries(updated.value))
        }
    }

    suspend fun getLorebookEntries(name: String): DomainResult<List<JsonObject>> {
        val summary = when (val resolved = resolveByName(name)) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value
        }
        val detail = when (val fetched = repository.get(summary.id)) {
            is DomainResult.Err -> return fetched
            is DomainResult.Ok -> fetched.value
        }
        val root = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        return DomainResult.Ok(decodeAllEntries(detail))
    }

    suspend fun createLorebookEntries(name: String, entries: List<JsonObject>): DomainResult<Pair<List<JsonObject>, List<Int>>> {
        val summary = when (val resolved = resolveByName(name)) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value
        }
        val detail = when (val fetched = repository.get(summary.id)) {
            is DomainResult.Err -> return fetched
            is DomainResult.Ok -> fetched.value
        }
        val root = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val oldEntries = WorldbookBindingCodec.entriesOf(root)
        val binding = WorldbookBindingCodec.readBinding(root)
        val used = oldEntries.mapNotNull { TavernLorebookEntryCodec.intUid(it) }.toMutableSet()
        var cursor = 0
        fun allocate(): Int {
            while (cursor in used || cursor >= WorldbookBindingCodec.MAX_UID) cursor++
            used += cursor
            return cursor++
        }
        val maxDisplay = oldEntries.maxOfOrNull { (it["displayIndex"] as? JsonPrimitive)?.intOrNull ?: 0 } ?: -1
        val newUids = mutableListOf<Int>()
        val normalOld = oldEntries.filterNot { WorldbookBindingCodec.isBindingEntry(it) }
        val appended = entries.mapIndexed { index, entry ->
            val uid = allocate()
            newUids += uid
            TavernLorebookEntryCodec.fromAnyEntry(entry, uid, maxDisplay + 1 + index)
        }
        val newRoot = WorldbookBindingCodec.writeBinding(WorldbookBindingCodec.withEntries(root, normalOld + appended), binding)
        return when (val updated = writeEntriesRoot(summary.id, detail, newRoot["entries"] ?: JsonArray(emptyList()))) {
            is DomainResult.Err -> updated
            is DomainResult.Ok -> DomainResult.Ok(decodeAllEntries(updated.value) to newUids)
        }
    }

    suspend fun setLorebookEntries(name: String, patches: List<JsonObject>): DomainResult<List<JsonObject>> {
        val summary = when (val resolved = resolveByName(name)) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value
        }
        val detail = when (val fetched = repository.get(summary.id)) {
            is DomainResult.Err -> return fetched
            is DomainResult.Ok -> fetched.value
        }
        val root = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val oldEntries = WorldbookBindingCodec.entriesOf(root)
        val byUid = patches.mapNotNull { patch ->
            val uid = patch.optInt(null, "uid") ?: return@mapNotNull null
            uid to patch
        }.toMap()
        val updatedRaw = oldEntries.map { raw ->
            val uid = TavernLorebookEntryCodec.intUid(raw) ?: return@map raw
            val patch = byUid[uid] ?: return@map raw
            val merged = JsonObject(LinkedHashMap(TavernLorebookEntryCodec.toLorebookEntry(raw)).also { map ->
                patch.forEach { (key, value) -> map[key] = value }
            })
            val display = raw.optInt(0, "displayIndex") ?: 0
            TavernLorebookEntryCodec.fromAnyEntry(merged, uid, display, existing = raw)
        }
        val newRoot = WorldbookBindingCodec.normalizeBinding(WorldbookBindingCodec.withEntries(root, updatedRaw))
        return when (val updated = writeEntriesRoot(summary.id, detail, newRoot["entries"] ?: JsonArray(emptyList()))) {
            is DomainResult.Err -> updated
            is DomainResult.Ok -> DomainResult.Ok(decodeAllEntries(updated.value))
        }
    }

    suspend fun deleteLorebookEntries(name: String, uids: List<Int>): DomainResult<Pair<List<JsonObject>, Boolean>> {
        val summary = when (val resolved = resolveByName(name)) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value
        }
        val detail = when (val fetched = repository.get(summary.id)) {
            is DomainResult.Err -> return fetched
            is DomainResult.Ok -> fetched.value
        }
        val root = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val oldEntries = WorldbookBindingCodec.entriesOf(root)
        val target = uids.toSet()
        val kept = oldEntries.filterNot { entry -> TavernLorebookEntryCodec.intUid(entry)?.let { it in target } == true }
        val deleted = kept.size != oldEntries.size
        if (!deleted) return DomainResult.Ok(decodeAllEntries(detail) to false)
        val newRoot = WorldbookBindingCodec.normalizeBinding(WorldbookBindingCodec.withEntries(root, kept))
        return when (val updated = writeEntriesRoot(summary.id, detail, newRoot["entries"] ?: JsonArray(emptyList()))) {
            is DomainResult.Err -> updated
            is DomainResult.Ok -> DomainResult.Ok(decodeAllEntries(updated.value) to true)
        }
    }

    private suspend fun writeEntriesRoot(id: WorldbookId, detail: WorldbookDetail, encodedEntries: JsonElement): DomainResult<WorldbookDetail> {
        val rootObject = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val oldElement = rootObject["entries"]
        val expected = if (oldElement == null) PatchExpected.Absent(false) else PatchExpected.Present.of(oldElement)
        val updatedRoot = rootObject.withField("entries", encodedEntries)
        val patch = FieldPatch.of(detail.summary.revision, listOf(FieldPatchOp.of(listOf("entries"), expected, PatchValue.Set.of(encodedEntries))))
        return repository.patch(id, patch)
    }

    private fun decodeAllEntries(detail: WorldbookDetail): List<JsonObject> {
        val root = detail.rawDocument.root as? JsonObject ?: return emptyList()
        return WorldbookBindingCodec.entriesOf(root)
            .sortedWith(compareBy<JsonObject> { if (WorldbookBindingCodec.isBindingEntry(it)) 1 else 0 }
                .thenBy { it.optInt(Int.MAX_VALUE, "displayIndex") ?: Int.MAX_VALUE })
            .map { raw -> TavernLorebookEntryCodec.toLorebookEntry(raw) }
    }

    private suspend fun <T> DomainResult<T>.mapList(transform: (T) -> List<String>): DomainResult<List<String>> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> DomainResult.Ok(transform(value))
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
