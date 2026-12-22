package com.stmini.app.di

import com.stmini.core.engine.stscript.StscriptHostBridge
import com.stmini.core.model.*
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Routes host-dependent STscript commands through application facades. */
class AppStscriptHostBridge(
    private val chat: ChatFacade,
    private val characters: CharacterFacade,
    private val resources: ResourceFacade,
    private val groups: GroupFacade,
    private val extensions: ExtensionFacade,
    private val executorAbort: (() -> Unit)? = null,
) : StscriptHostBridge {
    override suspend fun execute(commandName: String, context: ScriptCommandContext): DomainResult<ScriptExecutionResult> {
        val name = commandName.removePrefix("/").lowercase()
        val activeChat = chat.activeSession.value?.summary?.id
        val result = when (name) {
            "abort", "stop" -> {
                if (activeChat != null) chat.cancelGeneration(activeChat)
                executorAbort?.invoke()
                DomainResult.Ok(ScriptExecutionResult("", RawJsonDocument.empty(), true))
            }
            "send" -> {
                val id = activeChat ?: return unsupported(name)
                val text = context.arguments.joinToString(" ").ifBlank { context.input.orEmpty() }
                when (val sent = chat.sendUserMessage(id, text, "stscript-${System.nanoTime()}")) {
                    is DomainResult.Err -> sent
                    is DomainResult.Ok -> DomainResult.Ok(ScriptExecutionResult(sent.value.value, RawJsonDocument.fromJsonString("{\"messageId\":${kotlinx.serialization.json.JsonPrimitive(sent.value.value)}}")))
                }
            }
            "sys" -> DomainResult.Ok(ScriptExecutionResult(context.arguments.joinToString(" ").ifBlank { context.input.orEmpty() }, RawJsonDocument.empty()))
            "instruct-state" -> DomainResult.Ok(ScriptExecutionResult(resources.activePresetId.value?.value.orEmpty(), RawJsonDocument.empty()))
            "instruct-on" -> {
                val selected = context.arguments.firstOrNull()?.let(::PresetId) ?: resources.presets.value.firstOrNull()?.id
                if (selected == null) validation("stscript.preset_unavailable", "No preset is available to enable")
                else resources.setActivePreset(selected).mapScript { ScriptExecutionResult(selected.value, RawJsonDocument.empty()) }
            }
            "instruct-off" -> resources.setActivePreset(null).mapScript { ScriptExecutionResult("", RawJsonDocument.empty()) }
            "instruct" -> DomainResult.Ok(ScriptExecutionResult(resources.presets.value.firstOrNull { it.id == resources.activePresetId.value }?.name.orEmpty(), RawJsonDocument.empty()))
            "char-find" -> {
                val query = context.arguments.joinToString(" ").lowercase()
                val matches = characters.characters.value.filter { query.isBlank() || it.name.lowercase().contains(query) }
                DomainResult.Ok(ScriptExecutionResult(matches.joinToString("\n") { "${it.id.value} ${it.name}" }, RawJsonDocument.of(JsonArray(matches.map { character -> buildJsonObject { put("id", character.id.value); put("name", character.name) } }))))
            }
            "char-duplicate" -> {
                val id = context.arguments.firstOrNull() ?: return validation("stscript.char_id_required", "/char-duplicate requires a character id")
                val source = when (val result = characters.getCharacter(CharacterId(id))) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
                val fields = source.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val name = context.arguments.drop(1).joinToString(" ").ifBlank { "${source.summary.name} (copy)" }
                characters.createCharacter(name, fields).mapScript { ScriptExecutionResult(it.summary.id.value, it.rawDocument) }
            }
            "char-get" -> {
                val id = context.arguments.firstOrNull() ?: return validation("stscript.char_id_required", "/char-get requires a character id")
                characters.getCharacter(CharacterId(id)).mapScript { ScriptExecutionResult(it.rawDocument.root.toString(), it.rawDocument) }
            }
            "char-create" -> {
                val name = context.arguments.joinToString(" ").ifBlank { return validation("stscript.char_name_required", "/char-create requires a name") }
                characters.createCharacter(name).mapScript { ScriptExecutionResult(it.summary.id.value, it.rawDocument) }
            }
            "char-update", "rename-char" -> {
                val id = context.arguments.firstOrNull() ?: return validation("stscript.char_id_required", "/$name requires a character id")
                val newName = context.arguments.drop(1).joinToString(" ").ifBlank { return validation("stscript.char_name_required", "/$name requires a new name") }
                val character = when (val result = characters.getCharacter(CharacterId(id))) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
                val root = character.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val data = root["data"] as? JsonObject
                val path = if (data != null) listOf("data", "name") else listOf("name")
                val existing = data?.get("name") ?: root["name"]
                val expected = existing?.let { PatchExpected.Present.of(it) } ?: PatchExpected.Absent()
                val patch = FieldPatch.of(character.summary.revision, listOf(FieldPatchOp.of(path, expected, PatchValue.Set.of(kotlinx.serialization.json.JsonPrimitive(newName)))))
                characters.patchCharacter(CharacterId(id), patch).mapScript { ScriptExecutionResult(it.summary.id.value, it.rawDocument) }
            }
            "char-delete" -> {
                val id = context.arguments.firstOrNull() ?: return validation("stscript.char_id_required", "/char-delete requires a character id")
                characters.deleteCharacter(CharacterId(id)).mapScript { ScriptExecutionResult(id, RawJsonDocument.empty()) }
            }
            "delchat" -> {
                val id = context.arguments.firstOrNull()?.let(::ChatId) ?: activeChat ?: return unsupported(name)
                chat.deleteSession(id).mapScript { ScriptExecutionResult(id.value, RawJsonDocument.empty()) }
            }
            "getchatname" -> DomainResult.Ok(ScriptExecutionResult(chat.activeSession.value?.summary?.title.orEmpty(), RawJsonDocument.empty()))
            "context" -> {
                val state = extensions.runtimeState.value
                DomainResult.Ok(ScriptExecutionResult(state.activeFrameCount.toString(), RawJsonDocument.fromJsonObject(buildJsonObject {
                    put("activeFrameCount", state.activeFrameCount)
                    put("settings", state.settings.root)
                })))
            }
            "closechat" -> {
                val id = activeChat ?: return unsupported(name)
                chat.cancelGeneration(id).mapScript { ScriptExecutionResult(id.value, RawJsonDocument.empty()) }
            }
            "member-count", "member-get", "member-disable", "member-enable", "member-add", "member-remove", "member-up", "member-down", "member-peek" -> {
                val groupId = chat.activeSession.value?.summary?.groupId ?: return validation("stscript.group_chat_required", "/$name requires an active group chat")
                val group = when (val result = groups.getGroup(groupId)) {
                    is DomainResult.Err -> return result
                    is DomainResult.Ok -> result.value
                }
                val memberId = context.arguments.firstOrNull()?.let(::CharacterId)
                when (name) {
                    "member-count" -> DomainResult.Ok(ScriptExecutionResult(group.summary.memberIds.size.toString(), RawJsonDocument.empty()))
                    "member-get" -> {
                        val position = context.arguments.firstOrNull()?.toIntOrNull()
                        val member = memberId?.let { id -> group.summary.memberIds.firstOrNull { it == id } } ?: position?.let { group.summary.memberIds.getOrNull(it) }
                        DomainResult.Ok(ScriptExecutionResult(member?.value.orEmpty(), RawJsonDocument.empty()))
                    }
                    "member-peek" -> DomainResult.Ok(ScriptExecutionResult(group.rawDocument.root.toString(), group.rawDocument))
                    "member-up", "member-down" -> {
                        val index = memberId?.let(group.summary.memberIds::indexOf) ?: context.arguments.firstOrNull()?.toIntOrNull() ?: -1
                        if (index !in group.summary.memberIds.indices) validation("stscript.member_not_found", "Group member was not found")
                        else {
                            val destination = (index + if (name == "member-up") -1 else 1).coerceIn(0, group.summary.memberIds.lastIndex)
                            val members = group.summary.memberIds.toMutableList().also { list -> val item = list.removeAt(index); list.add(destination, item) }
                            groups.setGroupMembers(groupId, group.summary.revision, members, group.disabledMemberIds).mapScript { ScriptExecutionResult(destination.toString(), it.rawDocument) }
                        }
                    }
                    else -> {
                        val members = group.summary.memberIds.toMutableList()
                        val disabled = group.disabledMemberIds.toMutableSet()
                        when (name) {
                            "member-add" -> if (memberId != null && memberId !in members) members += memberId
                            "member-remove" -> if (memberId != null) { members.remove(memberId); disabled.remove(memberId) }
                            "member-disable" -> if (memberId != null && memberId in members) disabled += memberId
                            "member-enable" -> if (memberId != null) disabled.remove(memberId)
                        }
                        groups.setGroupMembers(groupId, group.summary.revision, members, disabled).mapScript { ScriptExecutionResult(it.summary.memberIds.size.toString(), it.rawDocument) }
                    }
                }
            }
            "regenerate", "continue" -> {
                val id = activeChat ?: return unsupported(name)
                chat.regenerate(id, null).mapScript { ScriptExecutionResult(id.value, RawJsonDocument.empty()) }
            }
            else -> {
                @Suppress("UNUSED_VARIABLE") val boundFacades = listOf(extensions)
                if (name in com.stmini.core.engine.stscript.StscriptCommandNames.browserUi) unsupported(name)
                else DomainResult.Err(DomainError.Validation("stscript_command_unimplemented", "STscript command /$name has no native facade binding"))
            }
        }
        return result
    }

    private fun validation(code: String, message: String): DomainResult.Err = DomainResult.Err(DomainError.Validation(code, message))
    private fun unsupported(name: String): DomainResult.Err = DomainResult.Err(CapabilityUnsupportedError("stscript.$name", "STscript command /$name is unavailable in the native host"))
}

private fun <A> DomainResult<A>.mapScript(transform: (A) -> ScriptExecutionResult): DomainResult<ScriptExecutionResult> = when (this) {
    is DomainResult.Err -> this
    is DomainResult.Ok -> DomainResult.Ok(transform(value))
}
