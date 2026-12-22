package com.stmini.core.model

enum class MemoryScopeKind { GLOBAL, CHARACTER, CHAT }
enum class MemoryAccessPolicy { PRIVATE, CHARACTER_SHARED, GLOBAL_READ_ONLY, GLOBAL_READ_WRITE }
enum class RecallKind { FACT, PREFERENCE, EVENT, RELATION }

class RecallAtom private constructor(
    val id: String,
    val scopeKind: MemoryScopeKind,
    val scopeId: String,
    val kind: RecallKind,
    val text: String,
    val triggers: List<String>,
    val locked: Boolean,
    val alwaysOn: Boolean,
    val version: Long,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val extra: RawJsonDocument,
) {
    companion object {
        fun of(id: String, scopeKind: MemoryScopeKind, scopeId: String, kind: RecallKind, text: String,
               triggers: List<String> = emptyList(), locked: Boolean = false, alwaysOn: Boolean = false,
               version: Long = 1, createdAtEpochMs: Long, updatedAtEpochMs: Long,
               extra: RawJsonDocument = RawJsonDocument.empty()): RecallAtom {
            require(id.isNotBlank() && scopeId.isNotBlank() && text.isNotBlank())
            require(version >= 1)
            return RecallAtom(id, scopeKind, scopeId, kind, text, freezeList(triggers), locked, alwaysOn,
                version, createdAtEpochMs, updatedAtEpochMs, extra)
        }
    }
}

class RecallProfile private constructor(
    val scopeKind: MemoryScopeKind,
    val scopeId: String,
    val distilledThrough: String?,
    val distilledAtEpochMs: Long?,
    val version: Long,
    val accessPolicy: MemoryAccessPolicy,
    val capacity: Int,
    val distillationEnabled: Boolean,
    val distillationIntervalMessages: Int,
    val core: String,
    val monologue: String,
    val extra: RawJsonDocument,
) {
    companion object {
        fun of(scopeKind: MemoryScopeKind, scopeId: String, distilledThrough: String? = null,
               distilledAtEpochMs: Long? = null, version: Long = 1,
               accessPolicy: MemoryAccessPolicy = MemoryAccessPolicy.PRIVATE, capacity: Int = 256,
               distillationEnabled: Boolean = true, distillationIntervalMessages: Int = 20,
               core: String = "", monologue: String = "", extra: RawJsonDocument = RawJsonDocument.empty()) =
            RecallProfile(scopeKind, scopeId, distilledThrough, distilledAtEpochMs, version, accessPolicy,
                capacity.also { require(it >= 0) }, distillationEnabled,
                distillationIntervalMessages.also { require(it >= 0) }, core, monologue, extra)
    }
}

data class MemoryCheckpoint(
    val chatId: ChatId,
    val summary: String,
    val upToMessageId: String?,
    val upToTimestampEpochMs: Long?,
    val createdAtEpochMs: Long,
    val reasoningDigest: String? = null,
    val valid: Boolean = true,
) {
    fun invalidate() = copy(upToMessageId = null, upToTimestampEpochMs = null, valid = false)
    fun clearHistory() = invalidate()
}

class EmbeddingVector private constructor(private val values: FloatArray) {
    val size: Int get() = values.size
    fun copyValues(): FloatArray = values.copyOf()
    operator fun get(index: Int): Float = values[index]
    override fun equals(other: Any?): Boolean = other is EmbeddingVector && values.contentEquals(other.values)
    override fun hashCode(): Int = values.contentHashCode()
    companion object { fun of(values: FloatArray) = EmbeddingVector(values.copyOf()) }
}

data class EmbeddingModelIdentity(val modelTag: String, val generation: Long, val dimensions: Int) {
    init { require(modelTag.isNotBlank() && generation >= 0 && dimensions > 0) }
}

class VectorIndexBatchResult private constructor(
    succeededIds: List<String>, failedItems: Map<String, String>, val retryable: Boolean,
) {
    val succeededIds: List<String> = freezeList(succeededIds)
    val failedItems: Map<String, String> = freezeMap(failedItems)
    companion object {
    fun of(succeededIds: List<String>, failedItems: Map<String, String>, retryable: Boolean) =
        VectorIndexBatchResult(succeededIds, failedItems, retryable)
    }
}

/** Vector state is derived. Implementations report item failures without affecting durable memory commits. */
interface DerivedVectorIndex {
    suspend fun upsert(atom: RecallAtom, vector: EmbeddingVector, identity: EmbeddingModelIdentity): DomainResult<VectorIndexBatchResult>
    suspend fun delete(atomId: String, identity: EmbeddingModelIdentity): DomainResult<VectorIndexBatchResult>
    suspend fun search(scopeKind: MemoryScopeKind, scopeId: String, query: EmbeddingVector,
                       identity: EmbeddingModelIdentity, limit: Int): DomainResult<List<MemoryRecallHit>>
    suspend fun rebuild(atoms: List<RecallAtom>, identity: EmbeddingModelIdentity,
                        embed: suspend (RecallAtom) -> EmbeddingVector): DomainResult<VectorIndexBatchResult>
}
