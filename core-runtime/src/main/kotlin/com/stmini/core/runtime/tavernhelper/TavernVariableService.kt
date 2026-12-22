package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.serialization.json.JsonObject

/** A Tavern Helper variable selector. Message selectors use the full chat array for numeric indices. */
sealed class TavernVariableScope private constructor(val kind: VariableScopeKind) {
    data object Global : TavernVariableScope(VariableScopeKind.GLOBAL)
    data class Preset(val id: PresetId) : TavernVariableScope(VariableScopeKind.PRESET)
    data class Character(val id: CharacterId) : TavernVariableScope(VariableScopeKind.CHARACTER)
    data class Chat(val id: ChatId) : TavernVariableScope(VariableScopeKind.CHAT)
    data class Message(val chatId: ChatId, val message: MessageIndexTarget = MessageIndexTarget.LatestNonSystem, val swipeId: Int? = null) : TavernVariableScope(VariableScopeKind.MESSAGE)
    data class Script(val id: String) : TavernVariableScope(VariableScopeKind.SCRIPT)
    data class Extension(val id: String) : TavernVariableScope(VariableScopeKind.EXTENSION)

    companion object {
        fun parse(type: String, id: String? = null, chatId: String? = null, messageId: Int? = null, swipeId: Int? = null): TavernVariableScope {
            return when (type.lowercase()) {
                "global" -> Global
                "preset" -> Preset(PresetId(requireNotNull(id)))
                "character" -> Character(CharacterId(requireNotNull(id)))
                "chat" -> Chat(ChatId(requireNotNull(chatId ?: id)))
                "message" -> Message(ChatId(requireNotNull(chatId)), messageId?.let(MessageIndexTarget::NumericIndex) ?: MessageIndexTarget.LatestNonSystem, swipeId)
                "script" -> Script(requireNotNull(id))
                "extension" -> Extension(requireNotNull(id))
                else -> error("Unknown Tavern Helper variable scope: $type")
            }
        }
    }
}

/**
 * Adapts the neutral seven-scope repository to the object semantics used by JS-Slash-Runner.
 * Every write is delegated with the caller's epoch and revision, so stale writes are reported.
 */
class TavernVariableService(
    private val repository: ScopedVariableRepository,
    private val chats: ChatRepository? = null,
) {
    suspend fun getVariables(scope: TavernVariableScope, scopeEpoch: Long): DomainResult<RawJsonDocument> =
        readSnapshot(scope, scopeEpoch).mapData()

    suspend fun getVariables(scopeKey: ScopeKey, scopeEpoch: Long): DomainResult<RawJsonDocument> =
        repository.read(scopeKey, scopeEpoch).mapData()

    suspend fun readSnapshot(scope: TavernVariableScope, scopeEpoch: Long): DomainResult<VariableSnapshot> =
        resolve(scope).flatMap { repository.read(it, scopeEpoch) }

    suspend fun replaceVariables(
        scope: TavernVariableScope,
        scopeEpoch: Long,
        baseRevision: Long,
        variables: RawJsonDocument,
    ): DomainResult<VariableCommitResult> =
        resolve(scope).flatMap { key -> repository.write(key, scopeEpoch, baseRevision, variables) }

    suspend fun replaceVariables(
        scopeKey: ScopeKey,
        scopeEpoch: Long,
        baseRevision: Long,
        variables: RawJsonDocument,
    ): DomainResult<VariableCommitResult> = repository.write(scopeKey, scopeEpoch, baseRevision, variables)

    suspend fun insertOrAssignVariables(
        scope: TavernVariableScope,
        scopeEpoch: Long,
        baseRevision: Long,
        variables: RawJsonDocument,
    ): DomainResult<VariableCommitResult> = updateVariablesWith(scope, scopeEpoch, baseRevision) { old ->
        RawJsonDocument.of(deepMerge(old.root, variables.root))
    }

    suspend fun insertOrAssignVariables(
        scopeKey: ScopeKey,
        scopeEpoch: Long,
        baseRevision: Long,
        variables: RawJsonDocument,
    ): DomainResult<VariableCommitResult> = updateVariablesWith(scopeKey, scopeEpoch, baseRevision) { old ->
        RawJsonDocument.of(deepMerge(old.root, variables.root))
    }

    suspend fun updateVariablesWith(
        scope: TavernVariableScope,
        scopeEpoch: Long,
        baseRevision: Long,
        updater: suspend (RawJsonDocument) -> RawJsonDocument,
    ): DomainResult<VariableCommitResult> = resolve(scope).flatMap { key -> updateVariablesWith(key, scopeEpoch, baseRevision, updater) }

    suspend fun updateVariablesWith(
        scopeKey: ScopeKey,
        scopeEpoch: Long,
        baseRevision: Long,
        updater: suspend (RawJsonDocument) -> RawJsonDocument,
    ): DomainResult<VariableCommitResult> {
        val current = repository.read(scopeKey, scopeEpoch)
        return when (current) {
            is DomainResult.Err -> current
            is DomainResult.Ok -> {
                val next = updater(current.value.data)
                repository.write(scopeKey, scopeEpoch, baseRevision, next)
            }
        }
    }

    private val scopeKeys = mutableMapOf<String, ScopeKey>()

    private fun intern(key: ScopeKey): ScopeKey {
        val fingerprint = listOf(key.kind.name, key.chatId?.value, key.messageId?.value, key.swipeId, key.characterId?.value, key.presetId?.value, key.scriptId, key.extensionId, key.scopeId).joinToString("|")
        return scopeKeys.getOrPut(fingerprint) { key }
    }

    private suspend fun resolve(scope: TavernVariableScope): DomainResult<ScopeKey> {
        val resolved = when (scope) {
            TavernVariableScope.Global -> DomainResult.Ok(ScopeKey.of(VariableScopeKind.GLOBAL))
            is TavernVariableScope.Preset -> DomainResult.Ok(ScopeKey.of(VariableScopeKind.PRESET, presetId = scope.id))
            is TavernVariableScope.Character -> DomainResult.Ok(ScopeKey.of(VariableScopeKind.CHARACTER, characterId = scope.id))
            is TavernVariableScope.Chat -> DomainResult.Ok(ScopeKey.of(VariableScopeKind.CHAT, chatId = scope.id))
            is TavernVariableScope.Script -> DomainResult.Ok(ScopeKey.of(VariableScopeKind.SCRIPT, scriptId = scope.id))
            is TavernVariableScope.Extension -> DomainResult.Ok(ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = scope.id))
            is TavernVariableScope.Message -> resolveMessage(scope)
        }
        return when (resolved) {
            is DomainResult.Err -> resolved
            is DomainResult.Ok -> DomainResult.Ok(intern(resolved.value))
        }
    }

    private suspend fun resolveMessage(scope: TavernVariableScope.Message): DomainResult<ScopeKey> {
        val chat = chats ?: return DomainResult.Err(DomainError.Validation("chat_repository_required", "Message variable scopes require a ChatRepository"))
        val snapshot = when (val result = chat.get(scope.chatId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val index = scope.message.resolveIndex(snapshot.messages)
            ?: return DomainResult.Err(DomainError.Validation("message_index_out_of_range", "Message index is out of range"))
        val message = snapshot.messages[index]
        val swipe = scope.swipeId ?: message.activeSwipeIndex
        if (swipe !in message.swipes.indices) {
            return DomainResult.Err(DomainError.Validation("swipe_index_out_of_range", "Swipe index is out of range"))
        }
        return DomainResult.Ok(ScopeKey.of(
            VariableScopeKind.MESSAGE,
            chatId = scope.chatId,
            messageId = message.id,
            swipeId = swipe.toString(),
        ))
    }

    private fun DomainResult<VariableSnapshot>.mapData(): DomainResult<RawJsonDocument> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> DomainResult.Ok(value.data)
    }

    private suspend fun <T> DomainResult<ScopeKey>.flatMap(
        block: suspend (ScopeKey) -> DomainResult<T>,
    ): DomainResult<T> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> block(value)
    }
}
