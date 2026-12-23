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
) {
    suspend fun route(auth: BridgeAuthContext, request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        if (auth.frameId != request.frameId || auth.runtimeId != request.runtimeId || auth.tokenGeneration != request.tokenGeneration) {
            return DomainResult.Err(DomainError.AuthOrConfig("bridge_auth_mismatch", "Authenticated bridge context does not match request"))
        }
        return when {
            request.method.startsWith("tavern.variables.") -> routeVariables(request)
            request.method.startsWith("tavern.messages.") -> routeMessages(request)
            request.method.startsWith("tavern.worldbook.") -> routeWorldbook(request)
            request.method.startsWith("tavern.scripts.") -> routeScripts(request)
            request.method.startsWith("tavern.mvu.") -> routeMvu(request)
            request.method == "tavern.generate" -> generateDelegate?.invoke(auth, request)
                ?: unsupported(request.method)
            request.method == "tavern.triggerSlash" -> routeTriggerSlash(request)
            request.method == "tavern.updateCheck" || request.method.contains("developer", true) || request.method.contains("devtab", true) -> unsupported(request.method)
            else -> unsupported(request.method)
        }
    }

    private suspend fun routeVariables(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val service = variables ?: return unsupported("tavern.variables")
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        val scope = parseScope(params) ?: return validation("invalid_variable_scope", "Variable scope is missing or invalid")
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
        return when (request.method.removePrefix("tavern.messages.")) {
            "get" -> service.getChatMessages(params["range"]?.jsonPrimitive?.contentOrNull ?: "0", params["include_swipes"]?.jsonPrimitive?.booleanOrNull ?: false)
                .toPayload { list -> JsonArray(list.map(::messageJson)) }
            "set" -> {
                val patches = (params["patches"] as? JsonArray)?.map(::patchJson) ?: emptyList()
                val refresh = when (params["refresh"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
                    "none" -> ChatMessageRefreshMode.NONE
                    "all" -> ChatMessageRefreshMode.ALL
                    else -> ChatMessageRefreshMode.AFFECTED
                }
                service.setChatMessages(patches, refresh, request.baseRevision).toPayload { snapshot -> JsonObject(mapOf("revision" to JsonPrimitive(snapshot.summary.revision))) }
            }
            "create" -> {
                val creates = (params["messages"] as? JsonArray)?.map(::createJson) ?: emptyList()
                service.createChatMessages(creates, params["insert_before"]?.jsonPrimitive?.intOrNull, request.baseRevision).toPayload { snapshot -> JsonObject(mapOf("revision" to JsonPrimitive(snapshot.summary.revision))) }
            }
            "delete" -> {
                val ids = (params["message_ids"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull } ?: emptyList()
                service.deleteChatMessages(ids, request.baseRevision).toPayload { snapshot -> JsonObject(mapOf("revision" to JsonPrimitive(snapshot.summary.revision))) }
            }
            "deleteSwipe" -> {
                val id = params["message_id"]?.jsonPrimitive?.contentOrNull ?: return validation("missing_message_id", "message_id is required")
                val swipe = params["swipe_id"]?.jsonPrimitive?.intOrNull ?: return validation("missing_swipe_id", "swipe_id is required")
                service.deleteSwipe(MessageId(id), swipe, request.baseRevision).toPayload { snapshot -> JsonObject(mapOf("revision" to JsonPrimitive(snapshot.summary.revision))) }
            }
            else -> unsupported(request.method)
        }
    }

    private suspend fun routeWorldbook(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val service = worldbook ?: return unsupported("tavern.worldbook")
        val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
        val operation = request.method.removePrefix("tavern.worldbook.")
        if (operation == "getByName") {
            val name = params["name"]?.jsonPrimitive?.contentOrNull
                ?: params["worldbook_name"]?.jsonPrimitive?.contentOrNull
                ?: return validation("missing_worldbook_name", "name is required")
            val summaries = when (val listed = service.listSummaries()) {
                is DomainResult.Err -> return listed
                is DomainResult.Ok -> listed.value
            }
            val matches = summaries.filter { it.name == name }
            if (matches.isEmpty()) return DomainResult.Err(DomainError.NotFound("worldbook", name, "Worldbook was not found"))
            if (matches.size > 1) return validation("ambiguous_worldbook_name", "More than one worldbook is named '$name'")
            return service.readEntries(matches.single().id).toPayload { entries -> JsonArray(entries.map { it.raw.root }) }
        }
        val id = params["worldbook_id"]?.jsonPrimitive?.contentOrNull?.let(::WorldbookId)
            ?: return validation("missing_worldbook_id", "worldbook_id is required")
        return when (request.method.removePrefix("tavern.worldbook.")) {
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
        val classification = when (val result = port.classify(script)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        if (classification.tier == SlashPermissionTier.FORBIDDEN) {
            return DomainResult.Err(DomainError.Validation("stscript_command_forbidden", "STscript command is forbidden: ${classification.forbiddenCommand ?: "unknown"}"))
        }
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

    private fun parseScope(params: JsonObject): TavernVariableScope? = runCatching {
        TavernVariableScope.parse(
            params["scope"]?.jsonPrimitive?.contentOrNull ?: params["type"]?.jsonPrimitive?.contentOrNull ?: return null,
            params["id"]?.jsonPrimitive?.contentOrNull,
            params["chat_id"]?.jsonPrimitive?.contentOrNull,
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

    private fun commitJson(result: VariableCommitResult): JsonObject = when (result) {
        is VariableCommitResult.Committed -> JsonObject(mapOf("revision" to JsonPrimitive(result.snapshot.revision), "scopeEpoch" to JsonPrimitive(result.snapshot.scopeEpoch), "data" to result.snapshot.data.root))
        is VariableCommitResult.Conflict -> JsonObject(mapOf("conflict" to JsonPrimitive(true), "revision" to JsonPrimitive(result.current.revision), "data" to result.current.data.root))
        is VariableCommitResult.ExpiredEpoch -> JsonObject(mapOf("expiredEpoch" to JsonPrimitive(true), "scopeEpoch" to JsonPrimitive(result.currentEpoch)))
    }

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
}
