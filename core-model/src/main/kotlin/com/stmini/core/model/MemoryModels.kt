package com.stmini.core.model

enum class MemoryScopeKind { GLOBAL, CHARACTER, CHAT }
enum class MemoryAccessPolicy { PRIVATE, CHARACTER_SHARED, GLOBAL_READ_ONLY, GLOBAL_READ_WRITE }

class RecallAtom private constructor(
    val id: String, val scopeKind: MemoryScopeKind, val scopeId: String, val category: String,
    val content: String, val importance: Double, val confidence: Double, val tags: Set<String>,
    val sourceChatId: ChatId?, val sourceMessageIds: List<MessageId>, val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long, val revision: Long, val extra: RawJsonDocument,
) {
    companion object {
        fun of(id: String, scopeKind: MemoryScopeKind, scopeId: String, category: String, content: String, importance: Double, confidence: Double, tags: Set<String> = emptySet(), sourceChatId: ChatId? = null, sourceMessageIds: List<MessageId> = emptyList(), createdAtEpochMs: Long, updatedAtEpochMs: Long, revision: Long, extra: RawJsonDocument = RawJsonDocument.empty()): RecallAtom {
            require(id.isNotBlank() && scopeId.isNotBlank() && category.isNotBlank())
            require(importance in 0.0..1.0 && confidence in 0.0..1.0)
            return RecallAtom(id, scopeKind, scopeId, category, content, importance, confidence, freezeSet(tags), sourceChatId, freezeList(sourceMessageIds), createdAtEpochMs, updatedAtEpochMs, revision, extra)
        }
    }
}

class RecallProfile private constructor(
    val scopeKind: MemoryScopeKind, val scopeId: String, val accessPolicy: MemoryAccessPolicy,
    val capacity: Int, val distillationEnabled: Boolean, val distillationIntervalMessages: Int,
    val core: String, val monologue: String, val revision: Long, val extra: RawJsonDocument,
) {
    companion object {
        fun of(scopeKind: MemoryScopeKind, scopeId: String, accessPolicy: MemoryAccessPolicy = MemoryAccessPolicy.PRIVATE, capacity: Int = 256, distillationEnabled: Boolean = true, distillationIntervalMessages: Int = 20, core: String = "", monologue: String = "", revision: Long = 0, extra: RawJsonDocument = RawJsonDocument.empty()) =
            RecallProfile(scopeKind, scopeId, accessPolicy, capacity.also { require(it >= 0) }, distillationEnabled, distillationIntervalMessages.also { require(it >= 0) }, core, monologue, revision, extra)
    }
}

data class MemoryCheckpoint(val chatId: ChatId, val lastDistilledMessageId: MessageId?, val lastDistilledRevision: Long, val valid: Boolean, val updatedAtEpochMs: Long) {
    fun invalidate(nowEpochMs: Long = updatedAtEpochMs) = copy(valid = false, updatedAtEpochMs = nowEpochMs)
}

class EmbeddingVector private constructor(private val values: FloatArray) {
    val size: Int get() = values.size
    fun copyValues(): FloatArray = values.copyOf()
    operator fun get(index: Int): Float = values[index]
    override fun equals(other: Any?): Boolean = other is EmbeddingVector && values.contentEquals(other.values)
    override fun hashCode(): Int = values.contentHashCode()
    companion object { fun of(values: FloatArray) = EmbeddingVector(values.copyOf()) }
}

/** Rebuildable derived index. Index errors must never roll back a durable MemoryStore commit. */
interface DerivedVectorIndex {
    suspend fun upsert(atomId: String, vector: EmbeddingVector): DomainResult<Unit>
    suspend fun delete(atomId: String): DomainResult<Unit>
    suspend fun search(scopeKind: MemoryScopeKind, scopeId: String, query: EmbeddingVector, limit: Int): DomainResult<List<Pair<String, Double>>>
    suspend fun rebuild(atoms: List<RecallAtom>, embed: suspend (RecallAtom) -> EmbeddingVector): DomainResult<Unit>
}
