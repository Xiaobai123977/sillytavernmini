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
    suspend fun distill(chatId: ChatId, through: MessageId? = null): DomainResult<MemoryCheckpoint> {
        val plan = when (val result = resolver.resolvePlan(PlanResolveRequest(sessionKey = "memory:${chatId.value}"))) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        if (plan.status != PlanStatus.READY) return DomainResult.Err(DomainError.Validation("memory_model_unavailable", plan.diagnosticMessage ?: "Memory distillation requires a configured default model"))
        val chat = when (val result = chats.get(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val eligible = chat.messages.takeWhileInclusive(through)
        val last = eligible.lastOrNull() ?: return DomainResult.Err(DomainError.Validation("empty_chat", "Cannot distill an empty chat"))
        val old = when (val result = store.getCheckpoint(chatId)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val checkpoint = old ?: MemoryCheckpoint(chatId, "", null, null, clock.nowEpochMs())
        val transcript = eligible.joinToString("\n") { "${it.role}: ${it.text}" }
        val scope = "chat:${chatId.value}"
        val profile = when (val result = store.getProfile(MemoryScopeKind.CHAT, chatId.value)) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
        val prompt = gardener.buildPrompt(scope, transcript, profile, store.listAtoms(MemoryScopeKind.CHAT, chatId.value).let { (it as? DomainResult.Ok)?.value.orEmpty() })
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
        val lastId = last.id.value
        val updatedCheckpoint = checkpoint.copy(upToMessageId = lastId, upToTimestampEpochMs = last.createdAtEpochMs, createdAtEpochMs = clock.nowEpochMs(), valid = true)
        val result = recall.distillAndCommit(scope, output.toString(), transcript, updatedCheckpoint, old?.createdAtEpochMs)
        return result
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
