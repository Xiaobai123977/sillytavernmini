package com.stmini.app.di

import com.stmini.core.engine.stscript.StscriptHostBridge
import com.stmini.core.model.*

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
            "char-get" -> {
                val id = context.arguments.firstOrNull() ?: return validation("stscript.char_id_required", "/char-get requires a character id")
                characters.getCharacter(CharacterId(id)).mapScript { ScriptExecutionResult(it.rawDocument.root.toString(), it.rawDocument) }
            }
            "char-create" -> {
                val name = context.arguments.joinToString(" ").ifBlank { return validation("stscript.char_name_required", "/char-create requires a name") }
                characters.createCharacter(name).mapScript { ScriptExecutionResult(it.summary.id.value, it.rawDocument) }
            }
            "char-delete" -> {
                val id = context.arguments.firstOrNull() ?: return validation("stscript.char_id_required", "/char-delete requires a character id")
                characters.deleteCharacter(CharacterId(id)).mapScript { ScriptExecutionResult(id, RawJsonDocument.empty()) }
            }
            "delchat" -> {
                val id = context.arguments.firstOrNull()?.let(::ChatId) ?: activeChat ?: return unsupported(name)
                chat.deleteSession(id).mapScript { ScriptExecutionResult(id.value, RawJsonDocument.empty()) }
            }
            "regenerate", "continue" -> {
                val id = activeChat ?: return unsupported(name)
                chat.regenerate(id, null).mapScript { ScriptExecutionResult(id.value, RawJsonDocument.empty()) }
            }
            else -> {
                @Suppress("UNUSED_VARIABLE") val boundFacades = listOf(resources, groups, extensions)
                unsupported(name)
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
