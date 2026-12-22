package com.stmini.app.di

import com.stmini.core.engine.memory.MemoryGardener
import com.stmini.core.engine.memory.RecallCoordinator
import com.stmini.core.model.*
import kotlinx.coroutines.flow.collect

/** LLM-backed memory distillation shared by explicit and post-turn memory operations. */
class AppMemoryDistiller(
    private val llm: LlmClient,
    private val resolver: ModelConfigResolver,
    private val gardener: MemoryGardener,
    private val recall: RecallCoordinator,
    private val store: MemoryStore,
    private val chats: ChatRepository,
    private val clock: Clock,
    private val ids: IdGenerator,
) {
    suspend fun distill(chatId: ChatId, through: MessageId? = null): DomainResult<MemoryCheckpoint> = distill(chatId, through, automatic = false)

    suspend fun distillAutomatically(snapshot: ChatSessionSnapshot): DomainResult<Unit> = when (
        val result = distill(snapshot.summary.id, automatic = true, expectedChatRevision = snapshot.summary.revision)
    ) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> DomainResult.Ok(Unit)
    }

    private suspend fun distill(
        chatId: ChatId,
        through: MessageId? = null,
        automatic: Boolean,
        expectedChatRevision: Long? = null,
    ): DomainResult<MemoryCheckpoint> {
        val profile = when (val result = store.getProfile(MemoryScopeKind.CHAT, chatId.value)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val old = when (val result = store.getCheckpoint(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        if (!profile.distillationEnabled) return old?.let { DomainResult.Ok(it) }
            ?: DomainResult.Err(DomainError.Validation("distillation_disabled", "Memory distillation is disabled for this chat"))
        val plan = when (val result = resolver.resolvePlan(PlanResolveRequest(sessionKey = "memory:${chatId.value}"))) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        if (plan.status != PlanStatus.READY) return DomainResult.Err(DomainError.Validation("memory_model_unavailable", plan.diagnosticMessage ?: "Memory distillation requires a configured default model"))
        val chat = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val expectedRevision = expectedChatRevision ?: chat.summary.revision
        val checkpoint = old ?: MemoryCheckpoint(chatId, "", null, null, clock.nowEpochMs())
        if (old == null) when (val initialized = store.saveProfile(profile, null)) {
            is DomainResult.Ok -> Unit
            is DomainResult.Err -> if (initialized.error !is DomainError.Conflict) return initialized
        }
        val explicit = through?.let { requested ->
            chat.messages.firstOrNull { it.id == requested }
                ?: return DomainResult.Err(DomainError.NotFound("chat_message", requested.value, "Requested distillation message does not exist"))
        }
        val bounded = if (explicit == null) chat.messages else chat.messages.takeWhileInclusive(through)
        val processedIndex = old?.upToMessageId?.let { id ->
            val index = chat.messages.indexOfFirst { it.id.value == id }
            if (index < 0 && old.valid) return DomainResult.Err(DomainError.Conflict.of("memory_checkpoint", chatId.value, setOf("messages"), "Checkpoint message no longer exists"))
            index
        } ?: -1
        val eligible = bounded.drop(processedIndex + 1)
        if (automatic && eligible.size < profile.distillationIntervalMessages.coerceAtLeast(1)) return old?.let { DomainResult.Ok(it) }
            ?: DomainResult.Err(DomainError.Validation("distillation_interval_not_reached", "Memory distillation interval has not been reached"))
        val last = eligible.lastOrNull() ?: return old?.let { DomainResult.Ok(it) }
            ?: DomainResult.Err(DomainError.Validation("empty_chat", "There are no new messages to distill"))
        val atoms = when (val result = store.listAtoms(MemoryScopeKind.CHAT, chatId.value)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val transcript = eligible.joinToString("\n") { "${it.role}: ${it.text}" }
        val scope = "chat:${chatId.value}"
        val prompt = gardener.buildPrompt(scope, transcript, profile, atoms)
        val output = StringBuilder()
        var failure: DomainError? = null
        llm.stream(plan, LlmRequest.of("memory:${chatId.value}", listOf(LlmMessage("system", "Return only JSON with an atoms array. You may include core and monologue fields."), LlmMessage("user", prompt)), SamplingConfig.of(temperature = 0.1, maxOutputTokens = 1200), stream = false)).collect { event ->
            when (event) {
                is LlmStreamEvent.TextDelta -> output.append(event.text)
                is LlmStreamEvent.StructuredOutputDelta -> output.append(event.payload)
                is LlmStreamEvent.Failed -> failure = event.error
                else -> Unit
            }
        }
        failure?.let { return DomainResult.Err(it) }
        val currentChat = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        if (currentChat.summary.revision != expectedRevision) return DomainResult.Err(DomainError.Conflict.of("chat", chatId.value, setOf("revision"), "Chat changed while memory distillation was running"))
        val updatedCheckpoint = checkpoint.copy(upToMessageId = last.id.value, upToTimestampEpochMs = last.createdAtEpochMs, createdAtEpochMs = clock.nowEpochMs(), valid = true)
        return recall.distillAndCommit(scope, output.toString(), transcript, updatedCheckpoint, old?.createdAtEpochMs, expectedProfile = profile, expectedAtomsSnapshot = atoms)
    }


    suspend fun compact(scope: String): DomainResult<CompactionReport> {
        val normalizedScope = if (scope.startsWith("chat:")) scope else "chat:$scope"
        val chatId = ChatId(normalizedScope.removePrefix("chat:"))
        val before = when (val result = store.listAtoms(MemoryScopeKind.CHAT, chatId.value)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val distilled = distill(chatId)
        if (distilled is DomainResult.Err) return distilled
        val after = when (val result = store.listAtoms(MemoryScopeKind.CHAT, chatId.value)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val previousById = before.associateBy { it.id }
        val nextById = after.associateBy { it.id }
        val changedIds = (before.map { it.id } + after.map { it.id }).distinct().filter { id ->
            val previous = previousById[id]
            val next = nextById[id]
            previous == null || next == null || previous.version != next.version || previous.text != next.text
        }
        val createdId = changedIds.firstOrNull { previousById[it] == null && nextById[it] != null }
        return DomainResult.Ok(CompactionReport(normalizedScope, changedIds.size, createdId))
    }

    private fun List<ChatMessage>.takeWhileInclusive(id: MessageId?): List<ChatMessage> = if (id == null) this else takeWhile { it.id != id } + firstOrNull { it.id == id }.let { listOfNotNull(it) }
}
