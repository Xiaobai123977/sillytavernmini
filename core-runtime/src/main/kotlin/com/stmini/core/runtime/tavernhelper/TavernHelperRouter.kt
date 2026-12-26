package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.serialization.json.*

/** Authenticated protocol method router. Excluded upstream APIs remain explicit capability errors. */
class TavernHelperRouter(
    private val variables: TavernVariableService? = null,
    private val messages: TavernChatMessageService? = null,
    private val worldbook: TavernWorldbookService? = null,
    private val scripts: ScriptTreeRepository? = null,
    private val mvu: MvuService? = null,
    private val generateDelegate: (suspend (BridgeAuthContext, BridgeRequestEnvelope) -> DomainResult<RawJsonDocument>)? = null,
    private val slashCommandPort: SlashCommandPort? = null,
    private val runtimeApi: TavernRuntimeApiService? = null,
    private val dataApi: TavernDataApiService? = null,
    private val generateApi: TavernGenerateApiService? = null,
) {
    suspend fun route(auth: BridgeAuthContext, request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        if (auth.frameId != request.frameId || auth.runtimeId != request.runtimeId || auth.tokenGeneration != request.tokenGeneration) {
            return DomainResult.Err(DomainError.AuthOrConfig("bridge_auth_mismatch", "Authenticated bridge context does not match request"))
        }
        if (request.method == "tavern.updateCheck" || request.method.contains("developer", true) || request.method.contains("devtab", true)) {
            return unsupported(request.method)
        }
        val context = TavernCallContext(
            requestId = request.requestId,
            frameId = auth.frameId,
            runtimeId = auth.runtimeId,
            scopeEpoch = request.scopeEpoch,
            chatId = request.chatId,
            messageId = request.messageId,
            swipeId = request.swipeId?.toIntOrNull(),
            extensionId = request.extensionId,
        )
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        return when {
            request.method.startsWith("tavern.variables.") -> routeVariables(request)
            request.method.startsWith("tavern.messages.") -> routeMessages(request)
            request.method.startsWith("tavern.worldbook.") -> routeWorldbook(request, context)
            request.method.startsWith("tavern.scripts.") -> routeScripts(request)
            request.method.startsWith("tavern.mvu.") -> routeMvu(request)
            request.method.startsWith("tavern.runtime.") ->
                runtimeApi?.handle(request.method.removePrefix("tavern.runtime."), params, context)?.toDocument()
                    ?: unsupported("tavern.runtime")
            request.method.startsWith("tavern.data.") ->
                dataApi?.handle(request.method.removePrefix("tavern.data."), params, context)?.toDocument()
                    ?: unsupported("tavern.data")
            request.method == "tavern.generate" ->
                generateApi?.handle("generate", params, context)?.toDocument()
                    ?: generateDelegate?.invoke(auth, request)
                    ?: unsupported(request.method)
            request.method == "tavern.generateRaw" ->
                generateApi?.handle("generateRaw", params, context)?.toDocument()
                    ?: unsupported(request.method)
            request.method.startsWith("tavern.generate.") ->
                generateApi?.handle(request.method.removePrefix("tavern.generate."), params, context)?.toDocument()
                    ?: unsupported(request.method)
            request.method == "tavern.triggerSlash" -> routeTriggerSlash(request)
            else -> unsupported(request.method)
        }
    }

    private suspend fun routeVariables(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val service = variables ?: return unsupported("tavern.variables")
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        val scope = parseScope(params, request.chatId) ?: return validation("invalid_variable_scope", "Variable scope is missing or invalid")
        return when (request.method.removePrefix("tavern.variables.")) {
            "get" -> service.readSnapshot(scope, request.scopeEpoch).toPayload { snapshot ->
                JsonObject(mapOf("variables" to snapshot.data.root, "revision" to JsonPrimitive(snapshot.revision), "scopeEpoch" to JsonPrimitive(snapshot.scopeEpoch)))
            }
            "replace" -> service.replaceVariables(scope, request.scopeEpoch, request.baseRevision, rawObject(params["variables"] ?: params["data"]))
                .toCommitPayload()
            "insertOrAssign" -> service.insertOrAssignVariables(scope, request.scopeEpoch, request.baseRevision, rawObject(params["variables"] ?: params["data"]))
                .toCommitPayload()
            "update" -> {
                val operations = (params["operations"] as? JsonArray).orEmpty()
                val result = service.updateVariablesWith(scope, request.scopeEpoch, request.baseRevision) { old ->
                    var root = old.root
                    operations.forEach { op ->
                        val operationObject = op as? JsonObject ?: return@forEach
                        val path = pathParts(operationObject["path"]?.jsonPrimitive?.contentOrNull ?: return@forEach)
                        root = when (operationObject["op"]?.jsonPrimitive?.contentOrNull) {
                            "remove" -> removeJsonPath(root, path)
                            else -> setJsonPath(root, path, operationObject["value"] ?: JsonNull)
                        }
                    }
                    RawJsonDocument.of(root)
                }
                result.toCommitPayload()
            }
            else -> unsupported(request.method)
        }
    }

    private suspend fun routeMessages(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val service = messages ?: return unsupported("tavern.messages")
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        val chatId = request.chatId ?: return validation("missing_chat_id", "chatId is required")
        return when (request.method.removePrefix("tavern.messages.")) {
            "get" -> service.getChatMessages(chatId, params["range"]?.jsonPrimitive?.contentOrNull ?: "0", params["include_swipes"]?.jsonPrimitive?.booleanOrNull ?: false)
                .toPayload { list -> JsonArray(list.map(::messageJson)) }
            "set" -> {
                val patches = (params["patches"] as? JsonArray)?.map(::patchJson) ?: emptyList()
                val refresh = when (params["refresh"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
                    "none" -> ChatMessageRefreshMode.NONE
                    "all" -> ChatMessageRefreshMode.ALL
                    else -> ChatMessageRefreshMode.AFFECTED
                }
                service.setChatMessages(chatId, patches, refresh, request.baseRevision).toPayload { snapshot -> JsonObject(mapOf("revision" to JsonPrimitive(snapshot.summary.revision))) }
            }
            "create" -> {
                val creates = (params["messages"] as? JsonArray)?.map(::createJson) ?: emptyList()
                service.createChatMessages(chatId, creates, params["insert_before"]?.jsonPrimitive?.intOrNull, request.baseRevision).toPayload { snapshot -> JsonObject(mapOf("revision" to JsonPrimitive(snapshot.summary.revision))) }
            }
            "delete" -> {
                val ids = (params["message_ids"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull } ?: emptyList()
                service.deleteChatMessages(chatId, ids, request.baseRevision).toPayload { snapshot -> JsonObject(mapOf("revision" to JsonPrimitive(snapshot.summary.revision))) }
            }
            "deleteSwipe" -> {
                val id = params["message_id"]?.jsonPrimitive?.contentOrNull ?: return validation("missing_message_id", "message_id is required")
                val swipe = params["swipe_id"]?.jsonPrimitive?.intOrNull ?: return validation("missing_swipe_id", "swipe_id is required")
                service.deleteSwipe(chatId, MessageId(id), swipe, request.baseRevision).toPayload { snapshot -> JsonObject(mapOf("revision" to JsonPrimitive(snapshot.summary.revision))) }
            }
            else -> unsupported(request.method)
        }
    }

    private suspend fun routeWorldbook(request: BridgeRequestEnvelope, context: TavernCallContext): DomainResult<RawJsonDocument> {
        val service = worldbook ?: return unsupported("tavern.worldbook")
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        val operation = request.method.removePrefix("tavern.worldbook.")
        fun nameParam(): String? =
            params["worldbook_name"]?.jsonPrimitive?.contentOrNull ?: params["name"]?.jsonPrimitive?.contentOrNull
        suspend fun resolveCharId(): CharacterId? {
            val key = params.optString("character_id", "character", "name", "character_name") ?: "current"
            if (key != "current" && key.isNotBlank()) {
                val fromData = when (val r = dataApi?.resolveCharacter(key, context)) { is DomainResult.Ok -> r.value.summary.id; else -> null }
                if (fromData != null) return fromData
                return runCatching { CharacterId(key.removeSuffix(".png")) }.getOrNull()
            }
            if (key == "current") {
                val fromData = when (val r = dataApi?.resolveCharacter(key, context)) { is DomainResult.Ok -> r.value.summary.id; else -> null }
                if (fromData != null) return fromData
            }
            return null
        }
        suspend fun respondNames(names: List<String>): DomainResult<RawJsonDocument> = DomainResult.Ok(RawJsonDocument.of(JsonObject(mapOf(
            "primary" to (names.firstOrNull()?.let(::JsonPrimitive) ?: JsonNull),
            "additional" to JsonArray(names.drop(1).map(::JsonPrimitive)),
            "names" to JsonArray(names.map(::JsonPrimitive)),
        ))))
        when (operation) {
            "getByName" -> {
                val name = nameParam() ?: return validation("missing_worldbook_name", "name is required")
                val summaries = when (val listed = service.listSummaries()) {
                    is DomainResult.Err -> return listed
                    is DomainResult.Ok -> listed.value
                }
                val matches = summaries.filter { it.name == name }
                if (matches.isEmpty()) return DomainResult.Err(DomainError.NotFound("worldbook", name, "Worldbook was not found"))
                return service.readEntries(matches.first().id).toPayload { entries -> JsonArray(entries.map { it.raw.root }) }
            }
            "list" -> return service.listSummaries().toPayload { summaries ->
                JsonArray(summaries.map { JsonObject(mapOf("id" to JsonPrimitive(it.id.value), "name" to JsonPrimitive(it.name))) })
            }
            "getWorldbookNames", "getLorebooks" -> return service.listNames().toPayload { names -> JsonArray(names.map(::JsonPrimitive)) }
            "getCharWorldbookNames", "getCharLorebooks" -> {
                val key = params.optString("character_id", "character", "name", "character_name")
                if (key == null && context.chatId == null) {
                    return validation("missing_character_id", "character_id is required")
                }
                val charId = resolveCharId()
                val names = if (charId == null) emptyList() else when (val r = service.getCharacterBoundNames(charId)) {
                    is DomainResult.Err -> return r
                    is DomainResult.Ok -> r.value
                }
                return respondNames(names)
            }
            "rebindCharWorldbooks", "setCurrentCharLorebooks" -> {
                val charId = resolveCharId() ?: return validation("missing_character_id", "character_id is required")
                val names = params.optObject("char_worldbooks", "worldbooks", "bindings")?.let { binding ->
                    buildList<String> {
                        binding.optString("primary")?.takeIf { it.isNotBlank() }?.let { add(it) }
                        binding.optArray("additional")?.mapNotNull { it.asStringOrNull() }?.let { addAll(it) }
                    }
                } ?: buildList {
                    params.optString("primary")?.takeIf { it.isNotBlank() }?.let { add(it) }
                    (params.optArray("additional", "worldbook_names", "names") ?: params.optString("worldbook_name")?.let { JsonArray(listOf(JsonPrimitive(it))) })
                        ?.mapNotNull { it.asStringOrNull() }?.let { addAll(it) }
                }
                val distinct = names.distinct()
                return service.rebindCharacterWorldbooks(charId, distinct, request.baseRevision).toPayload { state ->
                    JsonObject(mapOf(
                        "revision" to JsonPrimitive(state.revision),
                        "primary" to (distinct.firstOrNull()?.let(::JsonPrimitive) ?: JsonNull),
                        "additional" to JsonArray(distinct.drop(1).map(::JsonPrimitive)),
                        "names" to JsonArray(distinct.map(::JsonPrimitive)),
                    ))
                }
            }
            "getChatWorldbookName", "getChatLorebook" -> {
                val chatId = context.chatId ?: params.optString("chat_id", "chatId")?.let(::ChatId)
                    ?: return validation("missing_chat_id", "chat_id is required")
                return service.getChatBoundNames(chatId).toPayload { names -> names.firstOrNull()?.let(::JsonPrimitive) ?: JsonNull }
            }
            "rebindChatWorldbook", "setChatLorebook" -> {
                val chatId = context.chatId ?: params.optString("chat_id", "chatId")?.let(::ChatId)
                    ?: return validation("missing_chat_id", "chat_id is required")
                val name = nameParam()?.takeIf { it.isNotBlank() } ?: params.optString("chat_worldbook")
                val names = if (name.isNullOrBlank()) emptyList() else listOf(name)
                return service.rebindChatWorldbooks(chatId, names, request.baseRevision).toPayload { state ->
                    JsonObject(mapOf("revision" to JsonPrimitive(state.revision), "worldbook_name" to (names.firstOrNull()?.let(::JsonPrimitive) ?: JsonNull)))
                }
            }
            "getGlobalWorldbookNames" -> return service.getGlobalBoundNames().toPayload { names -> JsonArray(names.map(::JsonPrimitive)) }
            "rebindGlobalWorldbooks" -> {
                val names = (params.optArray("worldbook_names", "names") ?: params["worldbook_names"]?.let { element ->
                    (element as? JsonPrimitive)?.contentOrNull?.let { JsonArray(listOf(JsonPrimitive(it))) }
                } ?: JsonArray(emptyList())).mapNotNull { it.asStringOrNull() }
                return service.rebindGlobalWorldbooks(names).toPayload { state ->
                    JsonObject(mapOf("revision" to JsonPrimitive(state.revision), "worldbook_names" to JsonArray(names.map(::JsonPrimitive))))
                }
            }
            "getLorebookEntries", "getWorldbookEntries" -> {
                val name = nameParam() ?: return validation("missing_worldbook_name", "worldbook_name is required")
                return service.getLorebookEntries(name).toPayload { entries -> JsonArray(entries) }
            }
            "createLorebookEntries" -> {
                val name = nameParam() ?: return validation("missing_worldbook_name", "worldbook_name is required")
                val entries = (params["entries"] as? JsonArray)?.filterIsInstance<JsonObject>()
                    ?: return validation("missing_entries", "entries array is required")
                return service.createLorebookEntries(name, entries).toPayload { (updated, uids) ->
                    JsonObject(mapOf("entries" to JsonArray(updated), "new_uids" to JsonArray(uids.map(::JsonPrimitive))))
                }
            }
            "setLorebookEntries" -> {
                val name = nameParam() ?: return validation("missing_worldbook_name", "worldbook_name is required")
                val entries = (params["entries"] as? JsonArray)?.filterIsInstance<JsonObject>()
                    ?: return validation("missing_entries", "entries array is required")
                return service.setLorebookEntries(name, entries).toPayload { updated -> JsonArray(updated) }
            }
            "deleteLorebookEntries" -> {
                val name = nameParam() ?: return validation("missing_worldbook_name", "worldbook_name is required")
                val uids = (params["uids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                    ?: (params["entries"] as? JsonArray)?.mapNotNull { ((it as? JsonObject)?.get("uid") as? JsonPrimitive)?.intOrNull }
                    ?: emptyList()
                return service.deleteLorebookEntries(name, uids).toPayload { (updated, deleted) ->
                    JsonObject(mapOf("entries" to JsonArray(updated), "delete_occurred" to JsonPrimitive(deleted)))
                }
            }
            "replaceWorldbook" -> {
                val name = nameParam() ?: return validation("missing_worldbook_name", "worldbook_name is required")
                val entries = ((params["entries"] ?: params["worldbook"]) as? JsonArray)?.filterIsInstance<JsonObject>()
                    ?: return validation("missing_entries", "entries array is required")
                val createIfMissing = params.optBoolean(false, "create_if_missing", "createIfMissing")
                return service.replaceWorldbookEntries(name, entries, createIfMissing).toPayload { updated -> JsonArray(updated) }
            }
            "get", "patchEntry", "createEntry", "deleteEntry", "reorder", "clone", "bindGlobal", "bindCharacter", "bindChat", "unbind" -> Unit
            else -> return unsupported(request.method)
        }
        val id = params["worldbook_id"]?.jsonPrimitive?.contentOrNull?.let(::WorldbookId)
            ?: return validation("missing_worldbook_id", "worldbook_id is required")
        return when (operation) {
            "get" -> service.readEntries(id).toPayload { entries -> JsonArray(entries.map { it.raw.root }) }
            "patchEntry" -> service.patchEntry(id, params["entry_id"]?.jsonPrimitive?.contentOrNull ?: return validation("missing_entry_id", "entry_id is required"), rawObject(params["fields"]), request.baseRevision).toPayload { it.rawDocument.root }
            "createEntry" -> service.createEntry(id, rawObject(params["fields"]), request.baseRevision).toPayload { it.rawDocument.root }
            "deleteEntry" -> service.deleteEntry(id, params["entry_id"]?.jsonPrimitive?.contentOrNull ?: return validation("missing_entry_id", "entry_id is required"), request.baseRevision).toPayload { it.rawDocument.root }
            "reorder" -> service.reorder(id, (params["entry_ids"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(), request.baseRevision).toPayload { it.rawDocument.root }
            "clone" -> service.clone(id, params["new_name"]?.jsonPrimitive?.contentOrNull ?: return validation("missing_worldbook_name", "new_name is required")).toPayload { it.rawDocument.root }
            "bindGlobal" -> service.bindGlobal(id, params["enabled"]?.jsonPrimitive?.booleanOrNull ?: true, request.baseRevision).toPayload { JsonObject(mapOf("revision" to JsonPrimitive(it.revision))) }
            "bindCharacter" -> service.bindCharacter(CharacterId(params["character_id"]?.jsonPrimitive?.contentOrNull ?: return validation("missing_character_id", "character_id is required")), (params["worldbook_ids"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.map(::WorldbookId) ?: emptyList(), request.baseRevision).toPayload { JsonObject(mapOf("revision" to JsonPrimitive(it.revision))) }
            "bindChat" -> service.bindChat(ChatId(params["chat_id"]?.jsonPrimitive?.contentOrNull ?: return validation("missing_chat_id", "chat_id is required")), (params["worldbook_ids"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.map(::WorldbookId) ?: emptyList(), request.baseRevision).toPayload { JsonObject(mapOf("revision" to JsonPrimitive(it.revision))) }
            "unbind" -> service.unbind(id).toPayload { JsonObject(mapOf("revision" to JsonPrimitive(it.revision))) }
            else -> unsupported(request.method)
        }
    }

    private suspend fun routeTriggerSlash(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val port = slashCommandPort ?: return unsupported("stscript")
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        val script = params["script"]?.jsonPrimitive?.contentOrNull
            ?: params["command"]?.jsonPrimitive?.contentOrNull
            ?: return validation("missing_script", "script is required")
        return when (val result = port.execute(script, request.chatId, request.messageId, request.swipeId?.toIntOrNull(), request.extensionId, request.scopeEpoch)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(RawJsonDocument.of(JsonObject(mapOf("result" to JsonPrimitive(result.value)))))
        }
    }
    private suspend fun routeScripts(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val service = scripts ?: return unsupported("tavern.scripts")
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        return when (request.method.removePrefix("tavern.scripts.")) {
            "get" -> service.readTrees().toPayload { JsonArray(it.map { tree -> tree.root }) }
            "replace" -> service.replaceTrees((params["trees"] as? JsonArray)?.map(RawJsonDocument::of) ?: emptyList(), request.baseRevision).toCommitPayload()
            "patch" -> service.patchScript(params["script_id"]?.jsonPrimitive?.contentOrNull ?: return validation("missing_script_id", "script_id is required"), rawObject(params["fields"]), request.baseRevision).toCommitPayload()
            else -> unsupported(request.method)
        }
    }

    private suspend fun routeMvu(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val service = mvu ?: return unsupported("tavern.mvu")
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        return when (request.method.removePrefix("tavern.mvu.")) {
            "parse" -> DomainResult.Ok(RawJsonDocument.of(JsonArray(service.parseCommands(params["message"]?.jsonPrimitive?.contentOrNull ?: "").map { command ->
                JsonObject(mapOf("operation" to JsonPrimitive(command.operation), "path" to JsonPrimitive(command.path), "value" to (command.value ?: JsonNull)))
            })))
            "apply" -> service.applyToData(rawObject(params["variables"]), params["message"]?.jsonPrimitive?.contentOrNull ?: "").toPayload { JsonObject(mapOf("variables" to it.variables.root)) }
            else -> unsupported(request.method)
        }
    }

    private fun parseScope(params: JsonObject, fallbackChatId: ChatId? = null): TavernVariableScope? = runCatching {
        TavernVariableScope.parse(
            params["scope"]?.jsonPrimitive?.contentOrNull ?: params["type"]?.jsonPrimitive?.contentOrNull ?: return null,
            params["id"]?.jsonPrimitive?.contentOrNull,
            params["chat_id"]?.jsonPrimitive?.contentOrNull ?: fallbackChatId?.value,
            params["message_id"]?.jsonPrimitive?.intOrNull,
            params["swipe_id"]?.jsonPrimitive?.intOrNull,
        )
    }.getOrNull()

    private fun patchJson(element: JsonElement): ChatMessagePatch {
        val patchObject = element as? JsonObject ?: JsonObject(emptyMap())
        val id = MessageId(patchObject["message_id"]?.jsonPrimitive?.contentOrNull ?: "0")
        val swipes = (patchObject["swipes"] as? JsonArray)?.map { it.jsonPrimitive.contentOrNull ?: "" }
        val data = (patchObject["swipes_data"] as? JsonArray)?.map(::rawObject)
        val info = (patchObject["swipes_info"] as? JsonArray)?.map(::rawObject)
        return ChatMessagePatch.of(id, patchObject["message"]?.jsonPrimitive?.contentOrNull, swipes, patchObject["swipe_id"]?.jsonPrimitive?.intOrNull, data, info, patchObject["is_hidden"]?.jsonPrimitive?.booleanOrNull, patchObject["extra"]?.let(::rawObject), overrideDuplicates = patchObject["override_duplicates"]?.jsonPrimitive?.booleanOrNull ?: true)
    }

    private fun createJson(element: JsonElement): TavernChatMessageCreate {
        val createObject = element as? JsonObject ?: JsonObject(emptyMap())
        return TavernChatMessageCreate(createObject["role"]?.jsonPrimitive?.contentOrNull ?: "assistant", createObject["message"]?.jsonPrimitive?.contentOrNull ?: "", createObject["name"]?.jsonPrimitive?.contentOrNull, createObject["is_hidden"]?.jsonPrimitive?.booleanOrNull ?: false, rawObject(createObject["data"]), rawObject(createObject["extra"]))
    }

    private fun messageJson(message: TavernChatMessage): JsonObject = JsonObject(linkedMapOf(
        "message_id" to JsonPrimitive(message.messageId), "name" to JsonPrimitive(message.name), "role" to JsonPrimitive(message.role),
        "is_hidden" to JsonPrimitive(message.isHidden), "message" to JsonPrimitive(message.message), "data" to message.data.root, "extra" to message.extra.root,
        "swipe_id" to JsonPrimitive(message.swipeId), "swipes" to JsonArray(message.swipes.map(::JsonPrimitive)),
        "swipes_data" to JsonArray(message.swipesData.map { it.root }), "swipes_info" to JsonArray(message.swipesInfo.map { it.root }),
    ))

    private suspend fun DomainResult<VariableCommitResult>.toCommitPayload(): DomainResult<RawJsonDocument> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> when (val result = value) {
            is VariableCommitResult.Committed -> DomainResult.Ok(RawJsonDocument.of(JsonObject(mapOf(
                "revision" to JsonPrimitive(result.snapshot.revision),
                "scopeEpoch" to JsonPrimitive(result.snapshot.scopeEpoch),
                "data" to result.snapshot.data.root,
            ))))
            is VariableCommitResult.Conflict -> DomainResult.Err(DomainError.Conflict.of(
                "variable", result.current.scopeKey.toString(), setOf("revision"), "Variable revision changed"))
            is VariableCommitResult.ExpiredEpoch -> DomainResult.Err(DomainError.AuthOrConfig(
                "expired_epoch", "Scope epoch ${result.currentEpoch} expired"))
        }
    }

    private fun unsupported(capability: String): DomainResult<RawJsonDocument> = DomainResult.Err(CapabilityUnsupportedError(capability))
    private fun validation(code: String, message: String): DomainResult<RawJsonDocument> = DomainResult.Err(DomainError.Validation(code, message))
    private fun <T> DomainResult<T>.toPayload(map: (T) -> JsonElement): DomainResult<RawJsonDocument> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> DomainResult.Ok(RawJsonDocument.of(map(value)))
    }
    private fun DomainResult<JsonElement>.toDocument(): DomainResult<RawJsonDocument> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> DomainResult.Ok(RawJsonDocument.of(value))
    }
}
