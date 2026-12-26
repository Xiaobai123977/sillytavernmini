package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import java.util.UUID
import kotlinx.serialization.json.*

/**
 * Tavern Helper data CRUD API (P1-04): characters, presets, personas, regexes, displayed messages.
 * Pure JVM: depends only on :core-model repository ports plus local worldbook/chat-message services.
 */
class TavernDataApiService(
    private val characters: CharacterRepository? = null,
    private val presets: PresetRepository? = null,
    private val personas: PersonaRepository? = null,
    private val regexes: RegexRepository? = null,
    private val settings: SettingsRepository? = null,
    private val chats: ChatRepository? = null,
    private val worldbooks: WorldbookRepository? = null,
    private val worldbookService: TavernWorldbookService? = null,
    private val macros: ((String) -> String)? = null,
    private val displayRefresh: ((ChatId, Int) -> Unit)? = null,
) {
    suspend fun handle(operation: String, params: JsonObject, context: TavernCallContext): DomainResult<JsonElement> {
        return when (operation) {
            // Characters
            "getCharacter" -> {
                val key = params.optString("name", "character", "character_id", "id") ?: "current"
                resolveCharacter(key, context).mapToJson { characterToJson(it) }
            }
            "getCharacterNames" -> requireCharacters().mapToJson { repo ->
                collectAll { page -> repo.listPage(page) }.mapToJson { list -> DomainResult.Ok(JsonArray(list.map { JsonPrimitive(it.name) })) }
            }
            "getCharacterIds" -> requireCharacters().mapToJson { repo ->
                collectAll { page -> repo.listPage(page) }.mapToJson { list -> DomainResult.Ok(JsonArray(list.map { JsonPrimitive(it.id.value) })) }
            }
            "getCurrentCharacterName" -> currentCharacter(context).mapToJson { detail -> DomainResult.Ok(detail?.let { JsonPrimitive(it.summary.name) } ?: JsonNull) }
            "getCurrentCharacterId" -> currentCharacter(context).mapToJson { detail -> DomainResult.Ok(detail?.let { JsonPrimitive(it.summary.id.value) } ?: JsonNull) }
            "createCharacter", "createOrReplaceCharacter" -> {
                val name = params.optString("name", "character_name") ?: return jsonFailValidation("missing_character_name", "name is required")
                val payload = params.optObject("character", "data", "fields")
                if (operation == "createOrReplaceCharacter") {
                    val existing = findCharacterByName(name)
                    if (existing != null) replaceCharacter(existing.summary.id.value, payload ?: params, context).mapToJson { characterJsonByKey(existing.summary.id.value, context) }
                    else createCharacter(name, payload)
                } else createCharacter(name, payload)
            }
            "replaceCharacter" -> {
                val key = params.optString("name", "character_id", "id") ?: return jsonFailValidation("missing_character", "character name or id is required")
                val payload = params.optObject("character", "data") ?: params.without("name").without("character_id").without("id")
                replaceCharacter(key, payload, context)
            }
            "deleteCharacter" -> {
                val key = params.optString("name", "character_id", "id") ?: return jsonFailValidation("missing_character", "character name or id is required")
                val detail = when (val r = resolveCharacter(key, context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
                requireCharacters().mapToJson { repo -> when (val d = repo.delete(detail.summary.id)) { is DomainResult.Err -> d; is DomainResult.Ok -> DomainResult.Ok(JsonPrimitive(true)) } }
            }
            "getRawCharacter" -> {
                val key = params.optString("name", "character_id", "id") ?: "current"
                resolveCharacter(key, context).mapToJson { DomainResult.Ok(it.rawDocument.root) }
            }
            "updateRawCharacter", "updateCharacterWith" -> {
                val key = params.optString("name", "character_id", "id") ?: "current"
                val raw = params["raw_character"] ?: params["character"] ?: params["document"] ?: params["raw"]
                    ?: return jsonFailValidation("missing_character_document", "raw character document is required")
                updateRawCharacter(key, raw, context)
            }

            // Presets
            "getPreset" -> {
                val name = params.optString("name", "preset_name") ?: "in_use"
                resolvePreset(name).mapToJson { DomainResult.Ok(it.rawDocument.root) }
            }
            "getPresetNames" -> requirePresets().mapToJson { repo ->
                collectAll { page -> repo.listPage(page) }.mapToJson { list -> DomainResult.Ok(JsonArray(list.map { JsonPrimitive(it.name) })) }
            }
            "getLoadedPresetName" -> loadedPresetName().mapToJson { DomainResult.Ok(it?.let(::JsonPrimitive) ?: JsonNull) }
            "loadPreset" -> {
                val name = params.optString("name", "preset_name") ?: return jsonFailValidation("missing_preset_name", "preset name is required")
                loadPreset(name)
            }
            "createPreset", "createOrReplacePreset" -> {
                val name = params.optString("name", "preset_name") ?: return jsonFailValidation("missing_preset_name", "preset name is required")
                val payload = params.optObject("preset", "data") ?: params.without("name").without("preset_name").without("kind")
                val kind = params.optString("kind")?.let { raw -> PresetKind.entries.firstOrNull { it.name.equals(raw, true) } } ?: PresetKind.OPENAI
                createPreset(name, payload, kind, replace = operation == "createOrReplacePreset")
            }
            "replacePreset", "setPreset", "updatePresetWith" -> {
                val name = params.optString("name", "preset_name") ?: "in_use"
                val payload = params.optObject("preset", "data") ?: params.without("name").without("preset_name")
                replacePreset(name, payload)
            }
            "deletePreset" -> {
                val name = params.optString("name", "preset_name") ?: return jsonFailValidation("missing_preset_name", "preset name is required")
                deletePreset(name)
            }
            "renamePreset" -> {
                val name = params.optString("name", "preset_name") ?: return jsonFailValidation("missing_preset_name", "preset name is required")
                val newName = params.optString("new_name", "newName") ?: return jsonFailValidation("missing_new_name", "new_name is required")
                renamePreset(name, newName)
            }
            "getPresetPrompts" -> {
                val name = params.optString("name", "preset_name") ?: "in_use"
                resolvePreset(name).mapToJson { detail ->
                    val root = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                    DomainResult.Ok(root["prompts"] ?: JsonArray(emptyList()))
                }
            }
            "setPresetPrompts" -> {
                val name = params.optString("name", "preset_name") ?: "in_use"
                val prompts = params.optArray("prompts") ?: return jsonFailValidation("missing_prompts", "prompts array is required")
                setPresetPrompts(name, prompts)
            }

            // Personas
            "getPersona" -> {
                val key = params.optString("persona_id", "name", "id") ?: "current"
                resolvePersona(key, context).mapToJson { DomainResult.Ok(personaToJson(it)) }
            }
            "getPersonaNames" -> requirePersonas().mapToJson { repo ->
                collectAll { page -> repo.listPage(page) }.mapToJson { list -> DomainResult.Ok(JsonArray(list.map { JsonPrimitive(it.name) })) }
            }
            "getPersonaIds" -> requirePersonas().mapToJson { repo ->
                collectAll { page -> repo.listPage(page) }.mapToJson { list -> DomainResult.Ok(JsonArray(list.map { JsonPrimitive(it.id.value) })) }
            }
            "getCurrentPersonaName" -> currentPersona(context).mapToJson { detail -> DomainResult.Ok(detail?.let { JsonPrimitive(it.summary.name) } ?: JsonNull) }
            "getCurrentPersonaId" -> currentPersona(context).mapToJson { detail -> DomainResult.Ok(detail?.let { JsonPrimitive(it.summary.id.value) } ?: JsonNull) }
            "setPersona", "replacePersona", "updatePersonaWith" -> {
                val key = params.optString("persona_id", "name", "id") ?: ""
                val payload = params.optObject("persona", "descriptor", "data") ?: params.without("persona_id").without("name").without("id")
                setPersona(key.ifBlank { payload.optString("name") ?: "default" }, payload, context, createIfMissing = true)
            }
            "createPersona", "createOrReplacePersona" -> {
                val name = params.optString("name", "persona_name") ?: return jsonFailValidation("missing_persona_name", "persona name is required")
                val payload = params.optObject("persona", "data", "descriptor") ?: params.without("name")
                setPersona(name, payload, context, createIfMissing = true)
            }
            "deletePersona" -> {
                val key = params.optString("persona_id", "name", "id") ?: return jsonFailValidation("missing_persona", "persona name or id is required")
                val detail = when (val r = resolvePersona(key, context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
                requirePersonas().mapToJson { repo -> when (val d = repo.delete(detail.summary.id)) { is DomainResult.Err -> d; is DomainResult.Ok -> DomainResult.Ok(JsonPrimitive(true)) } }
            }

            // Tavern regex
            "getTavernRegexes" -> {
                val option = params.optObject("option") ?: params
                getTavernRegexes(option, context).mapToJson { DomainResult.Ok(JsonArray(it)) }
            }
            "replaceTavernRegexes", "updateTavernRegexesWith" -> {
                val option = params.optObject("option") ?: JsonObject(mapOf("type" to JsonPrimitive("global")))
                val list = params.optArray("regexes") ?: return jsonFailValidation("missing_regexes", "regexes array is required")
                replaceTavernRegexes(list.filterIsInstance<JsonObject>(), option, context)
            }
            "formatAsTavernRegexedString" -> {
                val text = params.optString("text") ?: ""
                val source = params.optString("source") ?: "ai_output"
                val destination = params.optString("destination") ?: "prompt"
                val options = params.optObject("options") ?: params
                val option = params.optObject("option")
                formatAsTavernRegexedString(text, source, destination, option, options, context).mapToJson { DomainResult.Ok(JsonPrimitive(it)) }
            }

            // Displayed messages
            "formatAsDisplayedMessage" -> {
                val text = params.optString("text") ?: ""
                formatAsDisplayedMessage(text, params, context)
            }
            "retrieveDisplayedMessage" -> retrieveDisplayedMessage(params, context)
            "refreshOneMessage" -> refreshOneMessage(params, context)
            else -> jsonFailUnsupported("tavern.data." + operation)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Characters
    // ---------------------------------------------------------------------------------------------

    private suspend fun requireCharacters(): DomainResult<CharacterRepository> =
        characters?.let { DomainResult.Ok(it) } ?: jsonFailValidation("characters_repository_required", "CharacterRepository is not wired")

    suspend fun findCharacterByName(name: String): CharacterDetail? {
        val repo = characters ?: return null
        val list = (collectAll { page -> repo.listPage(page) } as? DomainResult.Ok)?.value ?: return null
        val match = list.firstOrNull { it.name.equals(name, true) } ?: return null
        return (repo.get(match.id) as? DomainResult.Ok)?.value
    }

    private suspend fun currentCharacter(context: TavernCallContext): DomainResult<CharacterDetail?> {
        val chatId = context.chatId ?: return DomainResult.Ok(null)
        val chatResult = chats?.get(chatId) ?: return DomainResult.Ok(null)
        val snapshot = when (chatResult) { is DomainResult.Err -> return DomainResult.Ok(null); is DomainResult.Ok -> chatResult.value }
        val characterId = snapshot.summary.characterId ?: return DomainResult.Ok(null)
        return characters?.get(characterId) ?: DomainResult.Ok(null)
    }

    suspend fun resolveCharacter(key: String, context: TavernCallContext): DomainResult<CharacterDetail> {
        val repo = when (val r = requireCharacters()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        if (key == "current" || key.isBlank()) {
            val current = currentCharacter(context) as? DomainResult.Ok
            return current?.value?.let { DomainResult.Ok(it) }
                ?: DomainResult.Err(DomainError.Validation("no_current_character", "No current character is available"))
        }
        val normalized = key.removeSuffix(".png")
        val list = when (val r = collectAll { page -> repo.listPage(page) }) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val summary = list.firstOrNull { it.id.value == key || it.id.value == normalized || it.name.equals(key, true) || it.name.equals(normalized, true) }
            ?: return DomainResult.Err(DomainError.NotFound("character", key, "Character was not found"))
        return repo.get(summary.id)
    }

    private suspend fun characterJsonByKey(key: String, context: TavernCallContext): DomainResult<JsonElement> =
        resolveCharacter(key, context).mapToJson { characterToJson(it) }

    private suspend fun characterToJson(detail: CharacterDetail): DomainResult<JsonElement> {
        val raw = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val data = raw["data"] as? JsonObject ?: raw
        val extensions = normalizeExtensions(data["extensions"] as? JsonObject)
        val boundResult = worldbookService?.getCharacterBoundNames(detail.summary.id)
        val worldbook = when (boundResult) { is DomainResult.Ok -> boundResult.value.firstOrNull(); else -> null }
            ?: detail.linkedWorldbookName ?: (extensions["world"] as? JsonPrimitive)?.contentOrNull
        val firstMessages = buildList {
            if (detail.firstMessage.isNotEmpty()) add(JsonPrimitive(detail.firstMessage))
            detail.alternateGreetings.forEach { add(JsonPrimitive(it)) }
        }
        val json = buildJsonObject {
            put("id", detail.summary.id.value)
            put("avatar", detail.summary.id.value + ".png")
            put("name", detail.summary.name)
            put("version", data.optString("character_version", "version") ?: "")
            put("creator", data.optString("creator") ?: detail.summary.creator)
            put("creator_notes", data.optString("creator_notes") ?: detail.creatorNotes)
            put("description", detail.description)
            put("personality", detail.personality)
            put("scenario", detail.scenario)
            put("system_prompt", detail.systemPrompt)
            put("post_history_instructions", detail.postHistoryInstructions)
            put("first_messages", JsonArray(firstMessages))
            put("worldbook", worldbook?.let(::JsonPrimitive) ?: JsonNull)
            put("extensions", extensions)
            (data["tags"] as? JsonArray)?.let { put("tags", it) }
            put("spec", raw.optString("spec") ?: "chara_card_v3")
        }
        return DomainResult.Ok(json)
    }

    private fun normalizeExtensions(extensions: JsonObject?): JsonObject {
        val base = extensions ?: return JsonObject(emptyMap())
        val helper = base["tavern_helper"]
        if (helper is JsonArray) {
            // Legacy array-of-pairs representation becomes a JSON object.
            val obj = LinkedHashMap<String, JsonElement>()
            helper.forEach { item ->
                val pair = item as? JsonArray ?: return@forEach
                val key = (pair.getOrNull(0) as? JsonPrimitive)?.contentOrNull ?: return@forEach
                obj[key] = pair.getOrNull(1) ?: JsonNull
            }
            return base.with("tavern_helper", JsonObject(obj))
        }
        return base
    }

    private fun characterDataFromJson(payload: JsonObject, existing: JsonObject? = null): JsonObject {
        val data = LinkedHashMap<String, JsonElement>(existing ?: emptyMap())
        payload.optString("name", "ch_name")?.let { data["name"] = JsonPrimitive(it) }
        listOf("description", "personality", "scenario", "system_prompt", "post_history_instructions", "creator", "character_version", "version", "creator_notes", "mes_example", "talkativeness").forEach { key ->
            payload.optString(key)?.let { value ->
                val target = if (key == "version") "character_version" else key
                data[target] = JsonPrimitive(value)
            }
        }
        payload.optArray("first_messages")?.let { messages ->
            val texts = messages.mapNotNull { it.asStringOrNull() }
            if (texts.isNotEmpty()) {
                data["first_mes"] = JsonPrimitive(texts.first())
                data["alternate_greetings"] = JsonArray(texts.drop(1).map(::JsonPrimitive))
            }
        }
        payload.optString("first_mes")?.let { data["first_mes"] = JsonPrimitive(it) }
        payload.optArray("alternate_greetings")?.let { data["alternate_greetings"] = it }
        payload.optArray("tags")?.let { data["tags"] = it }
        val existingExt = data["extensions"] as? JsonObject
        val payloadExt = payload["extensions"] as? JsonObject
        if (payloadExt != null) {
            data["extensions"] = if (existingExt != null) deepMerge(existingExt, payloadExt) as? JsonObject ?: payloadExt else payloadExt
        }
        payload.optString("worldbook")?.let { wb ->
            val ext = (data["extensions"] as? JsonObject) ?: JsonObject(emptyMap())
            data["extensions"] = ext.with("world", JsonPrimitive(wb))
        }
        return JsonObject(data)
    }

    suspend fun createCharacter(name: String, payload: JsonObject?): DomainResult<JsonElement> {
        val repo = when (val r = requireCharacters()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        if (name.isBlank()) return jsonFailValidation("missing_character_name", "Character name cannot be blank")
        val data = characterDataFromJson(payload ?: JsonObject(emptyMap()))
        val fields = LinkedHashMap<String, JsonElement>(data).also { it["name"] = JsonPrimitive(name) }
        return repo.create(name, fields).mapToJson { characterToJson(it) }
    }

    suspend fun replaceCharacter(key: String, payload: JsonObject, context: TavernCallContext): DomainResult<JsonElement> {
        val repo = when (val r = requireCharacters()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val current = when (val r = resolveCharacter(key, context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val oldRoot = current.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val oldData = oldRoot["data"] as? JsonObject ?: oldRoot
        val newData = characterDataFromJson(payload, oldData).with("name", JsonPrimitive(current.summary.name))
        val newRoot = oldRoot.with("data", newData)
        return replaceTopLevel(current.summary.revision, oldRoot, newRoot) { patch -> repo.patch(current.summary.id, patch) }
            .mapToJson { characterToJson(it) }
    }

    suspend fun updateRawCharacter(key: String, rawElement: JsonElement, context: TavernCallContext): DomainResult<JsonElement> {
        val repo = when (val r = requireCharacters()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val current = when (val r = resolveCharacter(key, context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val newRoot = rawElement as? JsonObject ?: return jsonFailValidation("invalid_character_document", "Raw character document must be a JSON object")
        val oldRoot = current.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        return replaceTopLevel(current.summary.revision, oldRoot, newRoot) { patch -> repo.patch(current.summary.id, patch) }
            .mapToJson { DomainResult.Ok(it.rawDocument.root) }
    }

    // ---------------------------------------------------------------------------------------------
    // Presets
    // ---------------------------------------------------------------------------------------------

    private suspend fun requirePresets(): DomainResult<PresetRepository> =
        presets?.let { DomainResult.Ok(it) } ?: jsonFailValidation("presets_repository_required", "PresetRepository is not wired")

    private suspend fun activePresetId(): PresetId? =
        settings?.activePresetId?.value ?: (collectAll { page -> presets?.listPage(page) ?: DomainResult.Err(DomainError.Validation("unused", "unused")) } as? DomainResult.Ok)?.value?.firstOrNull { it.isActive }?.id

    suspend fun resolvePreset(key: String): DomainResult<PresetDetail> {
        val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        if (key == "in_use" || key == "current") {
            val id = activePresetId() ?: return DomainResult.Err(DomainError.NotFound("preset", key, "No preset is currently loaded"))
            return repo.get(id)
        }
        val list = when (val r = collectAll { page -> repo.listPage(page) }) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val summary = list.firstOrNull { it.id.value == key || it.name.equals(key, true) }
            ?: return DomainResult.Err(DomainError.NotFound("preset", key, "Preset was not found"))
        return repo.get(summary.id)
    }

    suspend fun loadedPresetName(): DomainResult<String?> {
        val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val id = activePresetId() ?: return DomainResult.Ok(null)
        val list = when (val r = collectAll { page -> repo.listPage(page) }) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        return DomainResult.Ok(list.firstOrNull { it.id == id }?.name)
    }

    suspend fun loadPreset(name: String): DomainResult<JsonElement> {
        val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val detail = when (val r = resolvePreset(name)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val settingsRepo = settings ?: return jsonFailValidation("settings_repository_required", "SettingsRepository is not wired")
        return when (val r = settingsRepo.setActivePreset(detail.summary.id)) {
            is DomainResult.Err -> r
            is DomainResult.Ok -> DomainResult.Ok(JsonPrimitive(true))
        }
    }

    suspend fun createPreset(name: String, payload: JsonObject?, kind: PresetKind = PresetKind.OPENAI, replace: Boolean = false): DomainResult<JsonElement> {
        val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val list = when (val r = collectAll { page -> repo.listPage(page) }) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val existing = list.firstOrNull { it.name.equals(name, true) }
        if (existing != null) {
            return if (replace) replacePreset(existing.id.value, payload ?: JsonObject(emptyMap())) else DomainResult.Err(
                DomainError.Conflict.of("preset", name, setOf("name"), "Preset already exists"),
            )
        }
        val created = when (val r = repo.create(name, kind)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val doc = (payload ?: JsonObject(emptyMap())).with("name", JsonPrimitive(name))
        val oldRoot = created.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        if (oldRoot == doc) return DomainResult.Ok(doc)
        return replaceTopLevel(created.summary.revision, oldRoot, doc) { patch -> repo.patch(created.summary.id, patch) }
            .mapToJson { DomainResult.Ok(it.rawDocument.root) }
    }

    suspend fun replacePreset(key: String, payload: JsonObject): DomainResult<JsonElement> {
        val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val current = when (val r = resolvePreset(key)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val oldRoot = current.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val newDoc = payload.with("name", JsonPrimitive(current.summary.name))
        return replaceTopLevel(current.summary.revision, oldRoot, newDoc) { patch -> repo.patch(current.summary.id, patch) }
            .mapToJson { DomainResult.Ok(it.rawDocument.root) }
    }

    suspend fun deletePreset(name: String): DomainResult<JsonElement> {
        val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val detail = when (val r = resolvePreset(name)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        if (settings?.activePresetId?.value == detail.summary.id) settings?.setActivePreset(null)
        return when (val r = repo.delete(detail.summary.id)) {
            is DomainResult.Err -> r
            is DomainResult.Ok -> DomainResult.Ok(JsonPrimitive(true))
        }
    }

    suspend fun renamePreset(oldName: String, newName: String): DomainResult<JsonElement> {
        val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        if (newName.isBlank()) return jsonFailValidation("missing_new_name", "new_name is required")
        val current = when (val r = resolvePreset(oldName)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val list = when (val r = collectAll { page -> repo.listPage(page) }) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        if (list.any { it.id != current.summary.id && it.name.equals(newName, true) }) {
            return DomainResult.Err(DomainError.Conflict.of("preset", newName, setOf("name"), "Preset already exists"))
        }
        val oldRoot = current.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val newDoc = oldRoot.with("name", JsonPrimitive(newName))
        return replaceTopLevel(current.summary.revision, oldRoot, newDoc) { patch -> repo.patch(current.summary.id, patch) }
            .mapToJson { DomainResult.Ok(JsonPrimitive(it.summary.name == newName)) }
    }

    suspend fun setPresetPrompts(key: String, prompts: JsonArray): DomainResult<JsonElement> {
        val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val current = when (val r = resolvePreset(key)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val root = current.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val old = root["prompts"]
        val expected = if (old == null) PatchExpected.Absent(false) else PatchExpected.Present.of(old)
        val patch = FieldPatch.of(current.summary.revision, listOf(FieldPatchOp.of(listOf("prompts"), expected, PatchValue.Set.of(prompts))))
        return repo.patch(current.summary.id, patch).mapToJson { DomainResult.Ok(it.rawDocument.root.let { doc -> ((doc as? JsonObject)?.get("prompts") ?: JsonArray(emptyList())) }) }
    }

    // ---------------------------------------------------------------------------------------------
    // Personas
    // ---------------------------------------------------------------------------------------------

    private suspend fun requirePersonas(): DomainResult<PersonaRepository> =
        personas?.let { DomainResult.Ok(it) } ?: jsonFailValidation("personas_repository_required", "PersonaRepository is not wired")

    private suspend fun currentPersona(context: TavernCallContext): DomainResult<PersonaDetail?> {
        val repo = personas ?: return DomainResult.Ok(null)
        val list = (collectAll { page -> repo.listPage(page) } as? DomainResult.Ok)?.value.orEmpty()
        val activeId = context.chatId?.let { chatId ->
            when (val result = chats?.get(chatId)) { is DomainResult.Ok -> result.value.activePersonaId; else -> null }
        } ?: list.firstOrNull { it.isDefault }?.id
        return activeId?.let { repo.get(it) } ?: DomainResult.Ok(null)
    }

    suspend fun resolvePersona(key: String, context: TavernCallContext): DomainResult<PersonaDetail> {
        val repo = when (val r = requirePersonas()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        if (key == "current" || key.isBlank()) {
            val current = currentPersona(context) as? DomainResult.Ok
            return current?.value?.let { DomainResult.Ok(it) }
                ?: DomainResult.Err(DomainError.Validation("no_current_persona", "No current persona is available"))
        }
        val normalized = key.removeSuffix(".png")
        val list = when (val r = collectAll { page -> repo.listPage(page) }) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val summary = list.firstOrNull { it.id.value == key || it.id.value == normalized || it.name.equals(key, true) || it.name.equals(normalized, true) }
            ?: return DomainResult.Err(DomainError.NotFound("persona", key, "Persona was not found"))
        return repo.get(summary.id)
    }

    private fun personaToJson(detail: PersonaDetail): JsonObject {
        val raw = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        return buildJsonObject {
            put("avatar_id", detail.summary.id.value)
            put("avatar", detail.summary.id.value + ".png")
            put("name", detail.summary.name)
            put("title", raw.optString("title") ?: "")
            put("description", detail.description)
            put("position", raw.optInt(0, "position") ?: 0)
            put("depth", raw.optInt(2, "depth") ?: 2)
            put("role", raw.optInt(0, "role") ?: 0)
            put("lorebook", raw.optString("lorebook") ?: "")
            put("connections", raw["connections"] as? JsonArray ?: JsonArray(emptyList()))
            put("is_default", detail.summary.isDefault)
        }
    }

    private fun personaDocument(name: String, payload: JsonObject, existing: JsonObject? = null): JsonObject {
        val merged = LinkedHashMap<String, JsonElement>(existing ?: emptyMap())
        merged["name"] = JsonPrimitive(payload.optString("name")?.takeIf { it.isNotBlank() } ?: name)
        payload.optString("title")?.let { merged["title"] = JsonPrimitive(it) }
        payload.optString("description")?.let { merged["description"] = JsonPrimitive(it) }
        payload.optInt(null, "position")?.let { merged["position"] = JsonPrimitive(it) }
        payload.optInt(null, "depth")?.let { merged["depth"] = JsonPrimitive(it) }
        payload.optInt(null, "role")?.let { merged["role"] = JsonPrimitive(it) }
        payload.optString("lorebook")?.let { merged["lorebook"] = JsonPrimitive(it) }
        payload.optArray("connections")?.let { merged["connections"] = it }
        if ("is_default" in payload) merged["isDefault"] = JsonPrimitive(payload.optBoolean(false, "is_default"))
        if ("isDefault" in payload) merged["isDefault"] = JsonPrimitive(payload.optBoolean(false, "isDefault"))
        return JsonObject(merged)
    }

    suspend fun setPersona(key: String, payload: JsonObject, context: TavernCallContext, createIfMissing: Boolean = true): DomainResult<JsonElement> {
        val repo = when (val r = requirePersonas()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val resolved = resolvePersona(key, context)
        val detail = when (resolved) {
            is DomainResult.Ok -> resolved.value
            is DomainResult.Err -> if (!createIfMissing) return resolved else {
                when (val created = repo.create(payload.optString("name")?.takeIf { it.isNotBlank() } ?: key.ifBlank { "default" })) {
                    is DomainResult.Err -> return created
                    is DomainResult.Ok -> created.value
                }
            }
        }
        val oldRoot = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val newDoc = personaDocument(detail.summary.name, payload, oldRoot)
        return replaceTopLevel(detail.summary.revision, oldRoot, newDoc) { patch -> repo.patch(detail.summary.id, patch) }
            .mapToJson { DomainResult.Ok(personaToJson(it)) }
    }

    // ---------------------------------------------------------------------------------------------
    // Tavern regex
    // ---------------------------------------------------------------------------------------------

    private suspend fun requireRegexes(): DomainResult<RegexRepository> =
        regexes?.let { DomainResult.Ok(it) } ?: jsonFailValidation("regex_repository_required", "RegexRepository is not wired")

    private fun tavernRegexFromScript(doc: JsonObject, fallbackId: String): JsonObject {
        if (doc["find_regex"] != null && doc["script_name"] != null) return doc
        val placement = (doc["placement"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }.orEmpty()
        val sourceObj = doc["source"] as? JsonObject
        fun sourceFlag(name: String, code: Int): Boolean {
            if (sourceObj != null) return sourceObj.optBoolean(false, name)
            return code in placement
        }
        val destinationObj = doc["destination"] as? JsonObject
        val markdownOnly = (doc["markdownOnly"] as? JsonPrimitive)?.booleanOrNull
        val promptOnly = (doc["promptOnly"] as? JsonPrimitive)?.booleanOrNull
        return buildJsonObject {
            put("id", doc.optString("id") ?: fallbackId)
            put("script_name", doc.optString("scriptName", "name", "script_name") ?: "")
            put("enabled", if ("enabled" in doc) doc.optBoolean(true, "enabled") else !doc.optBoolean(false, "disabled"))
            put("find_regex", doc.optString("findRegex", "find_regex") ?: "")
            put("trim_strings", doc["trimStrings"] as? JsonArray ?: doc["trim_strings"] as? JsonArray ?: JsonArray(emptyList()))
            put("replace_string", doc.optString("replaceString", "replace_string") ?: "")
            put("source", sourceObj ?: buildJsonObject {
                put("user_input", sourceFlag("user_input", 1))
                put("ai_output", sourceFlag("ai_output", 2))
                put("slash_command", sourceFlag("slash_command", 3))
                put("world_info", sourceFlag("world_info", 5))
                put("reasoning", sourceFlag("reasoning", 6))
            })
            put("destination", destinationObj ?: buildJsonObject {
                put("display", markdownOnly ?: true)
                put("prompt", promptOnly ?: false)
            })
            put("run_on_edit", doc.optBoolean(false, "runOnEdit", "run_on_edit"))
            put("min_depth", (doc["minDepth"]?.takeUnless { it is JsonNull } ?: doc["min_depth"]?.takeUnless { it is JsonNull }) ?: JsonNull)
            put("max_depth", (doc["maxDepth"]?.takeUnless { it is JsonNull } ?: doc["max_depth"]?.takeUnless { it is JsonNull }) ?: JsonNull)
        }
    }

    private fun regexScriptFromTavern(regex: JsonObject): JsonObject {
        if (regex["findRegex"] != null) return regex.with("name", JsonPrimitive(regex.optString("scriptName", "name") ?: ""))
        val source = regex["source"] as? JsonObject ?: JsonObject(emptyMap())
        val destination = regex["destination"] as? JsonObject ?: JsonObject(emptyMap())
        val placement = buildList {
            if (source.optBoolean(false, "user_input")) add(1)
            if (source.optBoolean(false, "ai_output")) add(2)
            if (source.optBoolean(false, "slash_command")) add(3)
            if (source.optBoolean(false, "world_info")) add(5)
            if (source.optBoolean(false, "reasoning")) add(6)
        }
        return buildJsonObject {
            put("id", regex.optString("id") ?: UUID.randomUUID().toString().replace("-", "").take(12))
            put("name", regex.optString("script_name", "scriptName", "name") ?: "")
            put("scriptName", regex.optString("script_name", "scriptName", "name") ?: "")
            put("disabled", !regex.optBoolean(true, "enabled"))
            put("runOnEdit", regex.optBoolean(false, "run_on_edit", "runOnEdit"))
            put("findRegex", regex.optString("find_regex", "findRegex") ?: "")
            put("trimStrings", regex["trim_strings"] as? JsonArray ?: regex["trimStrings"] as? JsonArray ?: JsonArray(emptyList()))
            put("replaceString", regex.optString("replace_string", "replaceString") ?: "")
            put("placement", JsonArray(placement.map(::JsonPrimitive)))
            put("substituteRegex", 0)
            put("minDepth", regex["min_depth"] ?: regex["minDepth"] ?: JsonNull)
            put("maxDepth", regex["max_depth"] ?: regex["maxDepth"] ?: JsonNull)
            put("markdownOnly", destination.optBoolean(true, "display"))
            put("promptOnly", destination.optBoolean(false, "prompt"))
        }
    }

    private suspend fun globalRegexDetails(): DomainResult<List<Pair<RegexScriptSummary, JsonObject>>> {
        val repo = when (val r = requireRegexes()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val list = when (val r = collectAll { page -> repo.listPage(page) }) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val out = mutableListOf<Pair<RegexScriptSummary, JsonObject>>()
        for (summary in list) {
            val detail = when (val r = repo.get(summary.id)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
            out += summary to (detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap()))
        }
        return DomainResult.Ok(out)
    }

    suspend fun getTavernRegexes(option: JsonObject, context: TavernCallContext): DomainResult<List<JsonObject>> {
        val type = option.optString("type", "scope") ?: "global"
        return when (type) {
            "character" -> {
                val name = option.optString("name") ?: "current"
                val detail = when (val r = resolveCharacter(name, context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
                val data = (detail.rawDocument.root as? JsonObject)?.get("data") as? JsonObject
                val extensions = data?.get("extensions") as? JsonObject
                val scripts = extensions?.get("regex_scripts") as? JsonArray ?: JsonArray(emptyList())
                DomainResult.Ok(scripts.mapIndexedNotNull { index, element -> (element as? JsonObject)?.let { tavernRegexFromScript(it, "character-regex-" + index) } })
            }
            "preset" -> {
                val name = option.optString("name") ?: "in_use"
                val detail = when (val r = resolvePreset(name)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
                val extensions = (detail.rawDocument.root as? JsonObject)?.get("extensions") as? JsonObject
                val scripts = extensions?.get("regex_scripts") as? JsonArray ?: JsonArray(emptyList())
                DomainResult.Ok(scripts.mapIndexedNotNull { index, element -> (element as? JsonObject)?.let { tavernRegexFromScript(it, "preset-regex-" + index) } })
            }
            else -> globalRegexDetails().mapList { pairs ->
                pairs.map { (summary, doc) -> tavernRegexFromScript(doc, summary.id.value) }
            }
        }
    }

    suspend fun replaceTavernRegexes(regexes: List<JsonObject>, option: JsonObject, context: TavernCallContext): DomainResult<JsonElement> {
        val type = option.optString("type", "scope") ?: "global"
        return when (type) {
            "character" -> {
                val name = option.optString("name") ?: "current"
                val detail = when (val r = resolveCharacter(name, context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
                replaceCharacterRegexes(detail, regexes)
            }
            "preset" -> {
                val name = option.optString("name") ?: "in_use"
                val detail = when (val r = resolvePreset(name)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
                val repo = when (val r = requirePresets()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
                val oldRoot = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val oldExt = oldRoot["extensions"] as? JsonObject ?: JsonObject(emptyMap())
                val newRoot = oldRoot.with("extensions", oldExt.with("regex_scripts", JsonArray(regexes.map { regexScriptFromTavern(it) })))
                replaceTopLevel(detail.summary.revision, oldRoot, newRoot) { patch -> repo.patch(detail.summary.id, patch) }.mapJson { JsonPrimitive(true) }
            }
            else -> replaceGlobalRegexes(regexes)
        }
    }

    private suspend fun replaceCharacterRegexes(detail: CharacterDetail, regexes: List<JsonObject>): DomainResult<JsonElement> {
        val repo = when (val r = requireCharacters()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val oldRoot = detail.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
        val oldData = oldRoot["data"] as? JsonObject ?: oldRoot
        val oldExt = oldData["extensions"] as? JsonObject ?: JsonObject(emptyMap())
        val newData = oldData.with("extensions", oldExt.with("regex_scripts", JsonArray(regexes.map { regexScriptFromTavern(it) })))
        val newRoot = oldRoot.with("data", newData)
        return replaceTopLevel(detail.summary.revision, oldRoot, newRoot) { patch -> repo.patch(detail.summary.id, patch) }.mapJson { JsonPrimitive(true) }
    }

    private suspend fun replaceGlobalRegexes(regexes: List<JsonObject>): DomainResult<JsonElement> {
        val repo = when (val r = requireRegexes()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val existing = when (val r = globalRegexDetails()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val byTavernId = existing.associateBy { (summary, doc) -> doc.optString("id") ?: summary.id.value }
        val incomingIds = mutableSetOf<String>()
        for (regex in regexes) {
            val scriptDoc = regexScriptFromTavern(regex)
            val tavernId = scriptDoc.optString("id") ?: UUID.randomUUID().toString().replace("-", "").take(12)
            incomingIds += tavernId
            val match = existing.firstOrNull { (summary, doc) -> (doc.optString("id") ?: summary.id.value) == tavernId }
                ?: existing.firstOrNull { (_, doc) -> (doc.optString("scriptName", "name") ?: "") == (scriptDoc.optString("scriptName", "name") ?: "") }
            if (match != null) {
                val (summary, oldDoc) = match
                val merged = oldDoc.let { old ->
                    val combined = LinkedHashMap<String, JsonElement>(old)
                    scriptDoc.forEach { (k, v) -> combined[k] = v }
                    JsonObject(combined)
                }.with("name", JsonPrimitive(scriptDoc.optString("scriptName") ?: ""))
                val updated = replaceTopLevel(summary.revision, oldDoc, merged) { patch -> repo.patch(summary.id, patch) }
                if (updated is DomainResult.Err) return updated
            } else {
                val created = when (val r = repo.create(scriptDoc.optString("scriptName", "name") ?: "regex")) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
                val oldRoot = created.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val newDoc = scriptDoc.with("name", JsonPrimitive(scriptDoc.optString("scriptName", "name") ?: "regex"))
                val updated = replaceTopLevel(created.summary.revision, oldRoot, newDoc) { patch -> repo.patch(created.summary.id, patch) }
                if (updated is DomainResult.Err) return updated
            }
        }
        for ((summary, doc) in existing) {
            val id = doc.optString("id") ?: summary.id.value
            if (id !in incomingIds) {
                val deleted = repo.delete(summary.id)
                if (deleted is DomainResult.Err) return deleted
            }
        }
        return DomainResult.Ok(JsonPrimitive(true))
    }

    suspend fun formatAsTavernRegexedString(
        text: String,
        source: String,
        destination: String,
        option: JsonObject?,
        options: JsonObject,
        context: TavernCallContext,
    ): DomainResult<String> {
        val scripts = if (option != null && option.isNotEmpty()) {
            when (val r = getTavernRegexes(option, context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        } else {
            val global = when (val r = globalRegexDetails()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value.map { (s, d) -> tavernRegexFromScript(d, s.id.value) } }
            val characterScripts = if (context.chatId != null) {
                val current = runCatching { getTavernRegexes(JsonObject(mapOf("type" to JsonPrimitive("character"), "name" to JsonPrimitive("current"))), context) }.getOrNull()
                (current as? DomainResult.Ok)?.value.orEmpty()
            } else emptyList()
            global + characterScripts
        }
        val result = TavernRegexEngine.apply(
            text = text,
            scripts = scripts,
            source = source,
            destination = destination,
            depth = options.optInt(null, "depth"),
            macros = macros,
        )
        return DomainResult.Ok(result)
    }

    // ---------------------------------------------------------------------------------------------
    // Displayed messages
    // ---------------------------------------------------------------------------------------------

    private suspend fun chatSnapshot(context: TavernCallContext, params: JsonObject): DomainResult<ChatSessionSnapshot> {
        val repo = chats ?: return jsonFailValidation("chats_repository_required", "ChatRepository is not wired")
        val chatId = context.chatId ?: params.optString("chat_id", "chatId")?.let(::ChatId)
            ?: return jsonFailValidation("missing_chat_id", "chatId is required")
        return repo.get(chatId)
    }

    private fun resolveMessageIndex(raw: JsonElement?, snapshot: ChatSessionSnapshot): DomainResult<Int> {
        val messages = snapshot.messages
        if (messages.isEmpty()) return jsonFailValidation("no_messages", "No chat messages are available")
        val text = (raw as? JsonPrimitive)?.contentOrNull ?: "last"
        val index = when (text.lowercase()) {
            "last" -> messages.lastIndex
            "last_user" -> messages.indexOfLast { !it.isSystem && it.role.equals("user", true) }
            "last_char", "last_assistant" -> messages.indexOfLast { !it.isSystem && !it.role.equals("user", true) }
            else -> {
                val number = text.toIntOrNull() ?: return jsonFailValidation("invalid_message_id", "message_id is invalid: " + text)
                if (number < 0) messages.size + number else number
            }
        }
        if (index !in messages.indices) return jsonFailValidation("invalid_message_id", "message_id is out of range: " + text)
        return DomainResult.Ok(index)
    }

    private suspend fun displayScripts(context: TavernCallContext): DomainResult<List<JsonObject>> {
        val global = when (val r = globalRegexDetails()) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value.map { (s, d) -> tavernRegexFromScript(d, s.id.value) } }
        val characterScripts = if (context.chatId != null) {
            (runCatching { getTavernRegexes(JsonObject(mapOf("type" to JsonPrimitive("character"))), context) }.getOrNull() as? DomainResult.Ok)?.value.orEmpty()
        } else emptyList()
        return DomainResult.Ok(global + characterScripts)
    }

    private suspend fun formatDisplayText(text: String, snapshot: ChatSessionSnapshot, index: Int, context: TavernCallContext): DomainResult<String> {
        val message = snapshot.messages[index]
        val source = if (!message.isSystem && message.role.equals("user", true)) "user_input" else "ai_output"
        val scripts = when (val r = displayScripts(context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        return DomainResult.Ok(TavernRegexEngine.apply(text, scripts, source, "display", snapshot.messages.lastIndex - index, macros))
    }

    suspend fun formatAsDisplayedMessage(text: String, params: JsonObject, context: TavernCallContext): DomainResult<JsonElement> {
        val snapshot = when (val r = chatSnapshot(context, params)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val index = when (val r = resolveMessageIndex(params["message_id"] ?: params["messageId"], snapshot)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        return formatDisplayText(text, snapshot, index, context).mapJson { JsonPrimitive(it) }
    }

    suspend fun retrieveDisplayedMessage(params: JsonObject, context: TavernCallContext): DomainResult<JsonElement> {
        val snapshot = when (val r = chatSnapshot(context, params)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val raw = params["message_id"] ?: params["messageId"] ?: JsonPrimitive("last")
        val index = when (val r = resolveMessageIndex(raw, snapshot)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val message = snapshot.messages[index]
        val formatted = when (val r = formatDisplayText(message.text, snapshot, index, context)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val result = buildJsonObject {
            put("message_id", index)
            put("name", message.speakerName)
            put("role", if (message.isSystem) "system" else if (message.role.equals("user", true)) "user" else "assistant")
            put("is_hidden", message.isHidden)
            put("message", message.text)
            put("display_message", formatted)
            put("swipe_id", message.activeSwipeIndex)
        }
        return DomainResult.Ok(result)
    }

    suspend fun refreshOneMessage(params: JsonObject, context: TavernCallContext): DomainResult<JsonElement> {
        val snapshot = when (val r = chatSnapshot(context, params)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        val index = when (val r = resolveMessageIndex(params["message_id"] ?: params["messageId"], snapshot)) { is DomainResult.Err -> return r; is DomainResult.Ok -> r.value }
        displayRefresh?.invoke(snapshot.summary.id, index)
        return DomainResult.Ok(JsonObject(mapOf("message_id" to JsonPrimitive(index), "refreshed" to JsonPrimitive(true))))
    }

    // ---------------------------------------------------------------------------------------------
    // Shared helpers
    // ---------------------------------------------------------------------------------------------

    private suspend fun <T> DomainResult<T>.mapToJson(transform: suspend (T) -> DomainResult<JsonElement>): DomainResult<JsonElement> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> transform(value)
    }

    private suspend fun <T> replaceTopLevel(
        revision: Long,
        currentRoot: JsonElement,
        newRoot: JsonObject,
        apply: suspend (FieldPatch) -> DomainResult<T>,
    ): DomainResult<T> {
        val oldObj = currentRoot as? JsonObject ?: JsonObject(emptyMap())
        val ops = mutableListOf<FieldPatchOp>()
        val keys = LinkedHashSet<String>().also { it.addAll(oldObj.keys); it.addAll(newRoot.keys) }
        for (key in keys) {
            val old = oldObj[key]
            val new = newRoot[key]
            when {
                new == null && old != null -> ops += FieldPatchOp.of(listOf(key), PatchExpected.Present.of(old), PatchValue.Remove)
                new != null && old == null -> ops += FieldPatchOp.of(listOf(key), PatchExpected.Absent(false), PatchValue.Set.of(new))
                new != null && !RawJsonDocument.of(new).canonicalEquals(RawJsonDocument.of(old!!)) ->
                    ops += FieldPatchOp.of(listOf(key), PatchExpected.Present.of(old), PatchValue.Set.of(new))
            }
        }
        return apply(FieldPatch.of(revision, ops))
    }

    private suspend fun <T> collectAll(load: suspend (PageRequest) -> DomainResult<PageResult<T>>): DomainResult<List<T>> {
        val out = mutableListOf<T>()
        var cursor: String? = null
        do {
            val page = when (val r = load(PageRequest(limit = 200, cursor = cursor))) {
                is DomainResult.Err -> return r
                is DomainResult.Ok -> r.value
            }
            out += page.items
            cursor = page.nextCursor
        } while (cursor != null)
        return DomainResult.Ok(out)
    }

    private fun <T, R> DomainResult<List<T>>.mapList(transform: (List<T>) -> List<R>): DomainResult<List<R>> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> DomainResult.Ok(transform(value))
    }

}

/** Pure-JVM regex pipeline used by formatAsTavernRegexedString/formatAsDisplayedMessage. */
object TavernRegexEngine {
    fun apply(
        text: String,
        scripts: List<JsonObject>,
        source: String,
        destination: String,
        depth: Int? = null,
        macros: ((String) -> String)? = null,
    ): String {
        var result = text
        val sourceFlag = when (source.trim().lowercase()) {
            "user_input" -> "user_input"
            "ai_output" -> "ai_output"
            "slash_command" -> "slash_command"
            "world_info" -> "world_info"
            "reasoning" -> "reasoning"
            else -> "ai_output"
        }
        for (script in scripts) {
            if (!script.optBoolean(true, "enabled")) continue
            val sourceObj = script["source"] as? JsonObject
            val sourceEnabled = if (sourceObj != null) sourceObj.optBoolean(false, sourceFlag) else placementCode(sourceFlag) in placementCodes(script)
            if (!sourceEnabled) continue
            val destObj = script["destination"] as? JsonObject
            val display = destObj?.optBoolean(false, "display") ?: script.optBoolean(false, "markdownOnly", "display")
            val prompt = destObj?.optBoolean(false, "prompt") ?: script.optBoolean(false, "promptOnly", "prompt")
            val anyDest = display || prompt
            if (anyDest) {
                if (destination == "display" && !display) continue
                if (destination == "prompt" && !prompt) continue
            }
            val minDepth = (script["min_depth"] as? JsonPrimitive)?.intOrNull
            val maxDepth = (script["max_depth"] as? JsonPrimitive)?.intOrNull
            if (depth != null && minDepth != null && depth < minDepth) continue
            if (depth != null && maxDepth != null && depth > maxDepth) continue
            val findRegex = script.optString("find_regex", "findRegex") ?: ""
            if (findRegex.isEmpty()) continue
            val parsed = parseRegex(findRegex) ?: continue
            val replacement = script.optString("replace_string", "replaceString") ?: ""
            val trimStrings = (script["trim_strings"] as? JsonArray ?: script["trimStrings"] as? JsonArray)
                ?.mapNotNull { it.asStringOrNull() }.orEmpty()
            result = try {
                val replaced = parsed.replace(result) { match ->
                    expandReplacement(replacement, match)
                }
                if (trimStrings.isEmpty()) replaced else trimStrings.fold(replaced) { acc, trim ->
                    if (trim.isEmpty()) acc else acc.replace(trim, "")
                }
            } catch (_: Throwable) {
                result
            }
        }
        return macros?.let { runCatching { it(result) }.getOrElse { result } } ?: result
    }

    private fun placementCode(source: String): Int = when (source) {
        "user_input" -> 1
        "ai_output" -> 2
        "slash_command" -> 3
        "world_info" -> 5
        "reasoning" -> 6
        else -> 0
    }

    private fun placementCodes(script: JsonObject): List<Int> =
        (script["placement"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }.orEmpty()

    private fun parseRegex(raw: String): Regex? {
        val trimmed = raw.trim()
        val pattern: String
        val flags: String
        if (trimmed.startsWith("/")) {
            val last = trimmed.lastIndexOf('/')
            if (last <= 0) return null
            pattern = trimmed.substring(1, last)
            flags = trimmed.substring(last + 1)
        } else {
            pattern = raw
            flags = ""
        }
        val options = buildSet {
            if ('i' in flags) add(RegexOption.IGNORE_CASE)
            if ('m' in flags) add(RegexOption.MULTILINE)
            if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
        }
        return runCatching { Regex(pattern, options) }.getOrNull()
    }

    private fun expandReplacement(template: String, match: MatchResult): String {
        val raw = template.replace("{{match}}", "\u0000")
        val out = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch != '$' || i == raw.length - 1) { out.append(ch); i++; continue }
            val next = raw[i + 1]
            when {
                next == '$' -> { out.append('$'); i += 2 }
                next == '&' -> { out.append(match.value); i += 2 }
                next in '0'..'9' -> {
                    var digits = next.digitToInt()
                    var consumed = 1
                    if (i + 2 < raw.length && raw[i + 2] in '0'..'9') {
                        val two = digits * 10 + raw[i + 2].digitToInt()
                        if (two <= match.groupValues.lastIndex) { digits = two; consumed = 2 }
                    }
                    out.append(match.groupValues.getOrElse(digits) { "" })
                    i += 1 + consumed
                }
                else -> { out.append(ch); i++ }
            }
        }
        return out.toString().replace("\u0000", match.value)
    }
}
