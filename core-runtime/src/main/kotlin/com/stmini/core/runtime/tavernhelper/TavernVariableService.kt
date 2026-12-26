package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import kotlinx.coroutines.CancellationException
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
 *
 * Variable JSON Schema rules are persisted separately by [ExtensionDocumentStoreImpl] and can
 * optionally validate/fill defaults on writes (validateSchema = true).
 */
class TavernVariableService(
    private val repository: ScopedVariableRepository,
    private val chats: ChatRepository? = null,
    private val schemaStore: ExtensionDocumentStoreImpl = ExtensionDocumentStoreImpl(),
    private val eventSink: suspend (TavernEvent) -> Unit = {},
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
        validateSchema: Boolean = false,
        fillSchemaDefaults: Boolean = true,
    ): DomainResult<VariableCommitResult> =
        resolve(scope).flatMap { key -> replaceVariables(key, scopeEpoch, baseRevision, variables, validateSchema, fillSchemaDefaults) }

    suspend fun replaceVariables(
        scopeKey: ScopeKey,
        scopeEpoch: Long,
        baseRevision: Long,
        variables: RawJsonDocument,
        validateSchema: Boolean = false,
        fillSchemaDefaults: Boolean = true,
    ): DomainResult<VariableCommitResult> {
        if (!validateSchema) return writeAndEmit(scopeKey, repository.write(scopeKey, scopeEpoch, baseRevision, variables))
        return when (val prepared = prepareVariables(scopeKey, variables, validateSchema, fillSchemaDefaults)) {
            is DomainResult.Err -> prepared
            is DomainResult.Ok -> writeAndEmit(scopeKey, repository.write(scopeKey, scopeEpoch, baseRevision, prepared.value))
        }
    }

    suspend fun insertOrAssignVariables(
        scope: TavernVariableScope,
        scopeEpoch: Long,
        baseRevision: Long,
        variables: RawJsonDocument,
        validateSchema: Boolean = false,
        fillSchemaDefaults: Boolean = true,
    ): DomainResult<VariableCommitResult> =
        resolve(scope).flatMap { key -> insertOrAssignVariables(key, scopeEpoch, baseRevision, variables, validateSchema, fillSchemaDefaults) }

    suspend fun insertOrAssignVariables(
        scopeKey: ScopeKey,
        scopeEpoch: Long,
        baseRevision: Long,
        variables: RawJsonDocument,
        validateSchema: Boolean = false,
        fillSchemaDefaults: Boolean = true,
    ): DomainResult<VariableCommitResult> = updateVariablesWith(scopeKey, scopeEpoch, baseRevision, validateSchema, fillSchemaDefaults) { old ->
        RawJsonDocument.of(deepMerge(old.root, variables.root))
    }

    suspend fun updateVariablesWith(
        scope: TavernVariableScope,
        scopeEpoch: Long,
        baseRevision: Long,
        updater: suspend (RawJsonDocument) -> RawJsonDocument,
    ): DomainResult<VariableCommitResult> = updateVariablesWith(scope, scopeEpoch, baseRevision, false, true, updater)

    suspend fun updateVariablesWith(
        scope: TavernVariableScope,
        scopeEpoch: Long,
        baseRevision: Long,
        validateSchema: Boolean,
        fillSchemaDefaults: Boolean = true,
        updater: suspend (RawJsonDocument) -> RawJsonDocument,
    ): DomainResult<VariableCommitResult> = resolve(scope).flatMap { key ->
        updateVariablesWith(key, scopeEpoch, baseRevision, validateSchema, fillSchemaDefaults, updater)
    }

    suspend fun updateVariablesWith(
        scopeKey: ScopeKey,
        scopeEpoch: Long,
        baseRevision: Long,
        updater: suspend (RawJsonDocument) -> RawJsonDocument,
    ): DomainResult<VariableCommitResult> = updateVariablesWith(scopeKey, scopeEpoch, baseRevision, false, true, updater)

    suspend fun updateVariablesWith(
        scopeKey: ScopeKey,
        scopeEpoch: Long,
        baseRevision: Long,
        validateSchema: Boolean,
        fillSchemaDefaults: Boolean = true,
        updater: suspend (RawJsonDocument) -> RawJsonDocument,
    ): DomainResult<VariableCommitResult> {
        val current = repository.read(scopeKey, scopeEpoch)
        return when (current) {
            is DomainResult.Err -> current
            is DomainResult.Ok -> {
                val next = updater(current.value.data)
                if (!validateSchema) return writeAndEmit(scopeKey, repository.write(scopeKey, scopeEpoch, baseRevision, next))
                when (val prepared = prepareVariables(scopeKey, next, validateSchema, fillSchemaDefaults)) {
                    is DomainResult.Err -> prepared
                    is DomainResult.Ok -> writeAndEmit(scopeKey, repository.write(scopeKey, scopeEpoch, baseRevision, prepared.value))
                }
            }
        }
    }

    // ---- Variable schema persistence & validation ----

    suspend fun registerVariableSchema(scopeKey: ScopeKey, schema: RawJsonDocument, scopeEpoch: Long = 0L): DomainResult<VariableSchemaRecord> {
        val key = VariableSchemaKey.of(scopeKey)
            ?: return DomainResult.Err(DomainError.Validation("unsupported_variable_schema_scope", "Variable schemas support global/preset/character/chat/message scopes"))
        return schemaStore.registerVariableSchema(key, schema, scopeEpoch)
    }

    suspend fun registerVariableSchema(key: VariableSchemaKey, schema: RawJsonDocument, scopeEpoch: Long = 0L): DomainResult<VariableSchemaRecord> =
        schemaStore.registerVariableSchema(key, schema, scopeEpoch)

    suspend fun registerVariableSchema(scope: TavernVariableScope, schema: RawJsonDocument, scopeEpoch: Long = 0L): DomainResult<VariableSchemaRecord> =
        when (val key = schemaKeyFor(scope)) {
            is DomainResult.Err -> key
            is DomainResult.Ok -> schemaStore.registerVariableSchema(key.value, schema, scopeEpoch)
        }

    suspend fun getVariableSchema(scopeKey: ScopeKey, scopeEpoch: Long = 0L): DomainResult<RawJsonDocument?> {
        val key = VariableSchemaKey.of(scopeKey)
            ?: return DomainResult.Err(DomainError.Validation("unsupported_variable_schema_scope", "Variable schemas support global/preset/character/chat/message scopes"))
        return readSchemaDocument(key, scopeEpoch)
    }

    suspend fun getVariableSchema(key: VariableSchemaKey, scopeEpoch: Long = 0L): DomainResult<RawJsonDocument?> =
        readSchemaDocument(key, scopeEpoch)

    suspend fun getVariableSchema(scope: TavernVariableScope, scopeEpoch: Long = 0L): DomainResult<RawJsonDocument?> =
        when (val key = schemaKeyFor(scope)) {
            is DomainResult.Err -> key
            is DomainResult.Ok -> readSchemaDocument(key.value, scopeEpoch)
        }

    suspend fun removeVariableSchema(scopeKey: ScopeKey, scopeEpoch: Long = 0L): DomainResult<Boolean> {
        val key = VariableSchemaKey.of(scopeKey)
            ?: return DomainResult.Err(DomainError.Validation("unsupported_variable_schema_scope", "Variable schemas support global/preset/character/chat/message scopes"))
        return schemaStore.removeVariableSchema(key, scopeEpoch)
    }

    suspend fun removeVariableSchema(key: VariableSchemaKey, scopeEpoch: Long = 0L): DomainResult<Boolean> =
        schemaStore.removeVariableSchema(key, scopeEpoch)

    suspend fun removeVariableSchema(scope: TavernVariableScope, scopeEpoch: Long = 0L): DomainResult<Boolean> =
        when (val key = schemaKeyFor(scope)) {
            is DomainResult.Err -> key
            is DomainResult.Ok -> schemaStore.removeVariableSchema(key.value, scopeEpoch)
        }

    suspend fun validateAgainstSchema(
        scopeKey: ScopeKey,
        data: RawJsonDocument,
        schema: RawJsonDocument? = null,
        scopeEpoch: Long = 0L,
        fillDefaults: Boolean = true,
    ): VariableSchemaValidation {
        if (schema != null) return VariableSchemaValidator.validate(data, schema, fillDefaults)
        val key = VariableSchemaKey.of(scopeKey) ?: return VariableSchemaValidation(true, data, emptyList())
        val resolved = when (val found = schemaStore.resolveVariableSchema(key, scopeEpoch)) {
            is DomainResult.Ok -> found.value?.schema
            is DomainResult.Err -> null
        } ?: return VariableSchemaValidation(true, data, emptyList())
        return VariableSchemaValidator.validate(data, resolved, fillDefaults)
    }

    suspend fun validateAgainstSchema(
        key: VariableSchemaKey,
        data: RawJsonDocument,
        schema: RawJsonDocument? = null,
        scopeEpoch: Long = 0L,
        fillDefaults: Boolean = true,
    ): VariableSchemaValidation {
        if (schema != null) return VariableSchemaValidator.validate(data, schema, fillDefaults)
        val resolved = when (val found = schemaStore.resolveVariableSchema(key, scopeEpoch)) {
            is DomainResult.Ok -> found.value?.schema
            is DomainResult.Err -> null
        } ?: return VariableSchemaValidation(true, data, emptyList())
        return VariableSchemaValidator.validate(data, resolved, fillDefaults)
    }

    suspend fun validateAgainstSchema(
        scope: TavernVariableScope,
        data: RawJsonDocument,
        schema: RawJsonDocument? = null,
        scopeEpoch: Long = 0L,
        fillDefaults: Boolean = true,
    ): VariableSchemaValidation = when (val resolved = resolve(scope)) {
        is DomainResult.Err -> VariableSchemaValidation(false, data, listOf(VariableSchemaIssue("$", resolved.error.code, resolved.error.message)))
        is DomainResult.Ok -> validateAgainstSchema(resolved.value, data, schema, scopeEpoch, fillDefaults)
    }

    fun validateAgainstSchema(data: RawJsonDocument, schema: RawJsonDocument, fillDefaults: Boolean = true): VariableSchemaValidation =
        VariableSchemaValidator.validate(data, schema, fillDefaults)

    // ---- Swipe deletion synchronization ----

    /**
     * Removes the message-variable slot for [deletedSwipeIndex] and shifts every later swipe slot
     * down by one so message variables stay aligned with [ChatMessage.withoutSwipe] data.
     * Returns the number of variable slots cleared or shifted.
     */
    suspend fun syncSwipeDeletion(
        chatId: ChatId,
        messageId: MessageId,
        deletedSwipeIndex: Int,
        previousSwipeCount: Int,
        scopeEpoch: Long = 0L,
    ): DomainResult<Int> {
        if (previousSwipeCount <= 0 || deletedSwipeIndex !in 0 until previousSwipeCount) {
            return DomainResult.Err(DomainError.Validation("invalid_swipe_index", "Swipe index is out of range"))
        }
        val count = previousSwipeCount.coerceAtMost(MAX_SWIPE_SLOTS)
        if (deletedSwipeIndex >= count) return DomainResult.Err(DomainError.Validation("invalid_swipe_index", "Swipe index is out of range"))
        fun slotKey(index: Int) = ScopeKey.of(VariableScopeKind.MESSAGE, chatId = chatId, messageId = messageId, swipeId = index.toString())
        val snapshots = arrayOfNulls<VariableSnapshot>(count)
        for (index in deletedSwipeIndex until count) {
            when (val read = repository.read(slotKey(index), scopeEpoch)) {
                is DomainResult.Err -> return read
                is DomainResult.Ok -> snapshots[index] = read.value
            }
        }
        val cleared = BooleanArray(count)
        var updated = 0
        for (index in deletedSwipeIndex until count) {
            val snapshot = snapshots[index]!!
            if (snapshot.revision > 0L || snapshot.data.root != JsonObject(emptyMap())) {
                when (val clearedResult = repository.write(slotKey(index), scopeEpoch, snapshot.revision, RawJsonDocument.empty())) {
                    is DomainResult.Err -> return clearedResult
                    is DomainResult.Ok -> when (val commit = clearedResult.value) {
                        is VariableCommitResult.Committed -> { cleared[index] = true; updated++ }
                        is VariableCommitResult.Conflict -> return DomainResult.Err(DomainError.Conflict.of("variable_scope", slotKey(index).toString(), setOf("revision"), "Variable revision conflict during swipe deletion"))
                        is VariableCommitResult.ExpiredEpoch -> return DomainResult.Err(DomainError.Conflict.of("variable_scope", slotKey(index).toString(), setOf("scopeEpoch"), "Scope epoch expired during swipe deletion"))
                    }
                }
            }
        }
        for (oldIndex in deletedSwipeIndex + 1 until count) {
            val old = snapshots[oldIndex]!!
            if (old.data.root == JsonObject(emptyMap())) continue
            val targetIndex = oldIndex - 1
            val targetBase = snapshots[targetIndex]!!.revision + if (cleared[targetIndex]) 1L else 0L
            when (val shifted = repository.write(slotKey(targetIndex), scopeEpoch, targetBase, old.data)) {
                is DomainResult.Err -> return shifted
                is DomainResult.Ok -> when (shifted.value) {
                    is VariableCommitResult.Committed -> updated++
                    is VariableCommitResult.Conflict -> return DomainResult.Err(DomainError.Conflict.of("variable_scope", slotKey(targetIndex).toString(), setOf("revision"), "Variable revision conflict while shifting swipe slot"))
                    is VariableCommitResult.ExpiredEpoch -> return DomainResult.Err(DomainError.Conflict.of("variable_scope", slotKey(targetIndex).toString(), setOf("scopeEpoch"), "Scope epoch expired while shifting swipe slot"))
                }
            }
        }
        for (index in deletedSwipeIndex until count) {
            if (snapshots[index]!!.revision > 0L || snapshots[index]!!.data.root != JsonObject(emptyMap()) || cleared[index]) {
                emitVariableUpdated(slotKey(index), maxOf(snapshots[index]!!.revision, 1L), reason = "swipe_deleted")
            }
        }
        return DomainResult.Ok(updated)
    }

    private suspend fun prepareVariables(
        scopeKey: ScopeKey,
        variables: RawJsonDocument,
        validateSchema: Boolean,
        fillSchemaDefaults: Boolean,
    ): DomainResult<RawJsonDocument> {
        if (!validateSchema) return DomainResult.Ok(variables)
        val schemaKey = VariableSchemaKey.of(scopeKey) ?: return DomainResult.Ok(variables)
        return when (val found = schemaStore.resolveVariableSchema(schemaKey)) {
            is DomainResult.Err -> found
            is DomainResult.Ok -> {
                val schema = found.value?.schema ?: return DomainResult.Ok(variables)
                val validation = VariableSchemaValidator.validate(variables, schema, fillSchemaDefaults)
                if (validation.valid) DomainResult.Ok(validation.data) else DomainResult.Err(validation.toDomainError())
            }
        }
    }

    private suspend fun writeAndEmit(scopeKey: ScopeKey, result: DomainResult<VariableCommitResult>): DomainResult<VariableCommitResult> {
        if (result is DomainResult.Ok) {
            val commit = result.value
            if (commit is VariableCommitResult.Committed) emitVariableUpdated(scopeKey, commit.snapshot.revision)
        }
        return result
    }

    private suspend fun emitVariableUpdated(scopeKey: ScopeKey, revision: Long, reason: String? = null) {
        val payload = linkedMapOf(
            "scope" to scopeKey.kind.name.lowercase(),
            "scopeKey" to scopeKey.toString(),
            "revision" to revision.toString(),
        )
        reason?.let { payload["reason"] = it }
        try {
            eventSink(TavernEvent.of(TavernEventType.VARIABLE_UPDATED, chatId = scopeKey.chatId, payload = payload))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Event delivery must never roll back a committed variable write.
        }
    }

    private suspend fun readSchemaDocument(key: VariableSchemaKey, scopeEpoch: Long): DomainResult<RawJsonDocument?> =
        when (val found = schemaStore.resolveVariableSchema(key, scopeEpoch)) {
            is DomainResult.Err -> found
            is DomainResult.Ok -> DomainResult.Ok(found.value?.schema)
        }

    private suspend fun schemaKeyFor(scope: TavernVariableScope): DomainResult<VariableSchemaKey> =
        when (val resolved = resolve(scope)) {
            is DomainResult.Err -> resolved
            is DomainResult.Ok -> VariableSchemaKey.of(resolved.value)?.let { DomainResult.Ok(it) }
                ?: DomainResult.Err(DomainError.Validation("unsupported_variable_schema_scope", "Variable schemas support global/preset/character/chat/message scopes"))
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

    companion object {
        private const val MAX_SWIPE_SLOTS = 4096
    }
}
