package com.stmini.core.engine.memory

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

interface ChatMemoryHook {
    suspend fun recallContext(chatId: ChatId, characterId: CharacterId?, query: String): DomainResult<String>
    suspend fun onTurnCompleted(chatId: ChatId, characterId: CharacterId?, snapshot: ChatSessionSnapshot): DomainResult<Unit>
}

class MemoryFacadeImpl(
    private val store: MemoryStore,
    private val coordinator: RecallCoordinator,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val compactor: (suspend (String) -> DomainResult<CompactionReport>)? = null,
    private val distiller: (suspend (ChatId, MessageId?) -> DomainResult<MemoryCheckpoint>)? = null,
    private val turnDistiller: (suspend (ChatSessionSnapshot) -> DomainResult<Unit>)? = null,
    private val rerankClient: RerankClient? = null,
    private val queryRewriter: MemoryQueryRewriter? = null,
    private val rerankConfig: RerankConfig = RerankConfig(),
    private val queryRewriteConfig: QueryRewriteConfig = QueryRewriteConfig(),
) : MemoryFacade, ChatMemoryHook {
    private val _summary = MutableStateFlow(MemoryCenterSnapshot(0, false, RawJsonDocument.empty()))
    override val summary: StateFlow<MemoryCenterSnapshot> = _summary.asStateFlow()

    override suspend fun listMemories(scopeId: String, page: PageRequest): DomainResult<PageResult<MemoryEntrySummary>> {
        val (kind, id) = decodeScope(scopeId)
        return when (val result = store.list(kind, id, page)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> {
                _summary.value = _summary.value.copy(totalEntries = result.value.totalCount)
                DomainResult.Ok(PageResult.of(result.value.items.map { MemoryEntrySummary(it.id, it.scope, it.text, it.updatedAtEpochMs) }, result.value.nextCursor, result.value.totalCount))
            }
        }
    }

    override suspend fun previewRecall(scopeId: String, query: String, topK: Int): DomainResult<List<MemoryRecallHit>> = coordinator.recallForTurn(scopeId, query, topK)

    override suspend fun triggerCompaction(scopeId: String): DomainResult<CompactionReport> {
        val operation = compactor ?: return DomainResult.Err(DomainError.Validation("compactor_unavailable", "Memory compaction requires a configured distillation provider"))
        return operation(scopeId)
    }

    override suspend fun deleteMemory(entryId: String): DomainResult<Unit> {
        val atom = when (val result = store.get(entryId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val deleted = store.delete(entryId, atom.version)
        if (deleted is DomainResult.Ok) refreshSummary()
        return deleted
    }

    override suspend fun updateMemoryConfig(patch: FieldPatch): DomainResult<MemoryCenterSnapshot> {
        val current = _summary.value.config.root as? JsonObject ?: JsonObject(emptyMap())
        val next = current.toMutableMap()
        for (operation in patch.ops) {
            val key = operation.path.joinToString(".")
            when (val value = operation.value) {
                is PatchValue.Set -> next[key] = value.element
                PatchValue.Remove -> next.remove(key)
            }
        }
        val updated = _summary.value.copy(embeddingEnabled = (next["embeddingEnabled"] as? JsonPrimitive)?.booleanOrNull ?: _summary.value.embeddingEnabled, config = RawJsonDocument.fromJsonObject(JsonObject(next)))
        _summary.value = updated
        return DomainResult.Ok(updated)
    }

    override suspend fun listRecallAtoms(scopeKind: MemoryScopeKind, scopeId: String, page: PageRequest) = store.list(scopeKind, scopeId, page)
    override suspend fun saveRecallAtom(atom: RecallAtom, expectedRevision: Long?): DomainResult<RecallAtom> {
        val result = store.save(atom, expectedRevision)
        if (result is DomainResult.Ok) refreshSummary()
        return result
    }
    override suspend fun deleteRecallAtom(atomId: String, expectedRevision: Long?): DomainResult<Unit> {
        val result = store.delete(atomId, expectedRevision)
        if (result is DomainResult.Ok) refreshSummary()
        return result
    }
    override suspend fun getRecallProfile(scopeKind: MemoryScopeKind, scopeId: String) = store.getProfile(scopeKind, scopeId)
    override suspend fun saveRecallProfile(profile: RecallProfile, expectedRevision: Long?): DomainResult<RecallProfile> = store.saveProfile(profile, expectedRevision)
    override suspend fun getMemoryCheckpoint(chatId: ChatId) = store.getCheckpoint(chatId)
    override suspend fun distillMemories(chatId: ChatId, throughMessageId: MessageId?): DomainResult<MemoryCheckpoint> {
        val operation = distiller ?: return DomainResult.Err(DomainError.Validation("distiller_unavailable", "Memory distillation requires a configured model provider"))
        return operation(chatId, throughMessageId)
    }

    override suspend fun recallContext(chatId: ChatId, characterId: CharacterId?, query: String): DomainResult<String> = when (val result = coordinator.recallForTurn("chat:${chatId.value}", query)) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> DomainResult.Ok(result.value.joinToString("\n") { "- ${it.snippet}" })
    }

    override suspend fun onTurnCompleted(chatId: ChatId, characterId: CharacterId?, snapshot: ChatSessionSnapshot): DomainResult<Unit> {
        val hook = turnDistiller ?: return DomainResult.Ok(Unit)
        return try { hook(snapshot) } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Throwable) {
            DomainResult.Err(DomainError.IntegrityFailed("memory_distillation_failed", failure.message ?: "Memory distillation failed"))
        }
    }

    override suspend fun backfillSummaries(
        chatId: ChatId,
        messages: List<ChatMessage>,
        batchSize: Int,
        forceReDistill: Boolean,
        onProgress: suspend (BatchBackfillProgress) -> Unit,
    ): DomainResult<BatchBackfillResult> {
        val targets = messages.filterNot { it.text.isBlank() || it.isHidden }
        if (targets.isEmpty()) return DomainResult.Ok(BatchBackfillResult(0, 0, 0, messages.size - targets.size, 0))
        suspend fun atomCount(): Int = when (val listed = store.list(MemoryScopeKind.CHAT, chatId.value, PageRequest(limit = 200))) {
            is DomainResult.Ok -> listed.value.items.size
            is DomainResult.Err -> 0
        }
        val engine = BatchBackfillEngine { window, force ->
            if (distiller == null) throw IllegalStateException("Memory distillation requires a configured model provider")
            val through = window.lastOrNull()?.first?.let { MessageId(it) }
            val before = atomCount()
            val checkpoint = distiller(chatId, through)
            if (checkpoint is DomainResult.Err) throw IllegalStateException(checkpoint.error.message)
            val after = atomCount()
            (0 until (after - before).coerceAtLeast(0)).map { "" }
        }
        val result = try {
            engine.run(
                chatId = chatId.value,
                messages = targets.map { it.id.value to it.text },
                batchSize = batchSize,
                forceReDistill = forceReDistill,
                alreadyDistilled = { messageId -> !forceReDistill && hasFloorAtom(chatId, messageId) },
                onProgress = onProgress,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return DomainResult.Err(DomainError.IntegrityFailed("memory_backfill_failed", failure.message ?: "Batch backfill failed"))
        }
        return DomainResult.Ok(result)
    }

    override suspend fun floorSummaries(chatId: ChatId, page: PageRequest): DomainResult<List<FloorInlineSummary>> {
        return when (val result = store.list(MemoryScopeKind.CHAT, chatId.value, PageRequest(limit = 200))) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(FloorSummaryMapper.buildFloorSummaries(chatId.value, result.value.items) { clock.nowEpochMs() })
        }
    }

    override suspend fun structuredEntities(scopeKind: MemoryScopeKind, scopeId: String, page: PageRequest): DomainResult<Map<MemoryEntityCategory, List<MemoryStructuredEntity>>> {
        return when (val result = store.list(scopeKind, scopeId, page)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(MemoryEntityExtractor.extract(result.value.items))
        }
    }

    private suspend fun hasFloorAtom(chatId: ChatId, messageId: String): Boolean {
        return when (val result = store.list(MemoryScopeKind.CHAT, chatId.value, PageRequest(limit = 200))) {
            is DomainResult.Err -> false
            is DomainResult.Ok -> result.value.items.any { atom ->
                val extra = atom.extra.root as? JsonObject
                extra?.get("sourceMessageId")?.jsonPrimitive?.contentOrNull == messageId ||
                    extra?.get("messageId")?.jsonPrimitive?.contentOrNull == messageId
            }
        }
    }

    private suspend fun refreshSummary() {
        val (kind, id) = decodeScope("global")
        val total = when (val result = store.listAtoms(kind, id)) { is DomainResult.Ok -> result.value.size; is DomainResult.Err -> _summary.value.totalEntries }
        _summary.value = _summary.value.copy(totalEntries = total)
    }

    private fun decodeScope(value: String): Pair<MemoryScopeKind, String> = when {
        value == "global" -> MemoryScopeKind.GLOBAL to "global"
        value.startsWith("character:") -> MemoryScopeKind.CHARACTER to value.removePrefix("character:")
        value.startsWith("chat:") -> MemoryScopeKind.CHAT to value.removePrefix("chat:")
        else -> MemoryScopeKind.CHAT to value
    }
}
