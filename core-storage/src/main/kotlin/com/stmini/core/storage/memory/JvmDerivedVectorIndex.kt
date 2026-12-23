package com.stmini.core.storage.memory

import com.stmini.core.model.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Rebuildable cosine index kept in an independent derived-data file. */
class JvmDerivedVectorIndex(private val file: File) : DerivedVectorIndex {
    private data class Item(val scope: String, val atomId: String, val snippet: String, val vector: FloatArray)
    private val mutex = Mutex()
    private var identity: EmbeddingModelIdentity? = null
    private val items = LinkedHashMap<String, Item>()
    private var loaded = false

    override suspend fun upsert(atom: RecallAtom, vector: EmbeddingVector, identity: EmbeddingModelIdentity): DomainResult<VectorIndexBatchResult> = mutex.withLock {
        load()
        validate(vector, identity)?.let { error ->
            return@withLock DomainResult.Ok(VectorIndexBatchResult.of(emptyList(), mapOf(atom.id to error.error.message), false))
        }
        identityMismatch(identity)?.let { return@withLock it }
        val previous = items[atom.id]
        try {
            items[atom.id] = Item(atom.scope, atom.id, atom.text, vector.copyValues())
            persist(identity)
            DomainResult.Ok(VectorIndexBatchResult.of(listOf(atom.id), emptyMap(), false))
        } catch (failure: Throwable) {
            if (previous == null) items.remove(atom.id) else items[atom.id] = previous
            DomainResult.Ok(VectorIndexBatchResult.of(emptyList(), mapOf(atom.id to (failure.message ?: "Vector index write failed")), true))
        }
    }

    override suspend fun delete(atomId: String, identity: EmbeddingModelIdentity): DomainResult<VectorIndexBatchResult> = mutex.withLock {
        load()
        identityMismatch(identity)?.let { return@withLock it }
        val previous = items.remove(atomId)
        try {
            persist(identity)
            DomainResult.Ok(VectorIndexBatchResult.of(listOf(atomId), emptyMap(), false))
        } catch (failure: Throwable) {
            if (previous != null) items[atomId] = previous
            DomainResult.Ok(VectorIndexBatchResult.of(emptyList(), mapOf(atomId to (failure.message ?: "Vector index write failed")), true))
        }
    }

    override suspend fun search(
        scopeKind: MemoryScopeKind, scopeId: String, query: EmbeddingVector, identity: EmbeddingModelIdentity, limit: Int,
    ): DomainResult<List<MemoryRecallHit>> = mutex.withLock {
        load()
        validate(query, identity)?.let { return@withLock it }
        identityMismatch(identity)?.let { return@withLock it }
        if (limit < 0) return@withLock DomainResult.Err(DomainError.Validation("invalid_vector_limit", "Vector search limit cannot be negative"))
        val scope = when (scopeKind) {
            MemoryScopeKind.GLOBAL -> "global"
            MemoryScopeKind.CHARACTER -> "character:$scopeId"
            MemoryScopeKind.CHAT -> "chat:$scopeId"
        }
        val queryValues = query.copyValues()
        val ranked = items.values.asSequence().filter { it.scope == scope }.map { item ->
            MemoryRecallHit(item.atomId, cosine(queryValues, item.vector), item.snippet)
        }.filter { it.score.isFinite() }.sortedWith(compareByDescending<MemoryRecallHit> { it.score }.thenBy { it.entryId }).take(limit).toList()
        DomainResult.Ok(ranked)
    }

    override suspend fun rebuild(
        atoms: List<RecallAtom>, identity: EmbeddingModelIdentity, embed: suspend (RecallAtom) -> EmbeddingVector,
    ): DomainResult<VectorIndexBatchResult> = mutex.withLock {
        val rebuilt = LinkedHashMap<String, Item>()
        val succeeded = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        for (atom in atoms) {
            try {
                val vector = embed(atom)
                validate(vector, identity)?.let { throw IllegalArgumentException(it.error.message) }
                if (atom.alwaysOn) {
                    failed[atom.id] = "Always-on atoms are not indexed"
                } else {
                    rebuilt[atom.id] = Item(atom.scope, atom.id, atom.text, vector.copyValues())
                    succeeded += atom.id
                }
            } catch (failure: Throwable) {
                failed[atom.id] = failure.message ?: "Embedding failed"
            }
        }
        val previous = LinkedHashMap(items)
        val previousIdentity = this.identity
        try {
            items.clear()
            items.putAll(rebuilt)
            this.identity = identity
            persist(identity)
            DomainResult.Ok(VectorIndexBatchResult.of(succeeded, failed, failed.isNotEmpty()))
        } catch (failure: Throwable) {
            items.clear()
            items.putAll(previous)
            this.identity = previousIdentity
            DomainResult.Ok(VectorIndexBatchResult.of(emptyList(), failed + ("_index" to (failure.message ?: "Vector index write failed")), true))
        }
    }

    private fun validate(vector: EmbeddingVector, expected: EmbeddingModelIdentity): DomainResult.Err? = try {
        vector.validateAgainst(expected)
        null
    } catch (failure: IllegalArgumentException) {
        DomainResult.Err(DomainError.Validation("embedding_dimension_mismatch", failure.message ?: "Embedding dimension mismatch"))
    }

    private fun identityMismatch(expected: EmbeddingModelIdentity): DomainResult.Err? =
        if (identity == null || identity == expected) null
        else DomainResult.Err(DomainError.Validation("embedding_identity_mismatch", "Derived vector index belongs to a different embedding model identity"))

    private fun cosine(left: FloatArray, right: FloatArray): Double {
        if (left.size != right.size) return Double.NaN
        var dot = 0.0
        var leftNorm = 0.0
        var rightNorm = 0.0
        for (index in left.indices) {
            dot += left[index].toDouble() * right[index].toDouble()
            leftNorm += left[index].toDouble() * left[index].toDouble()
            rightNorm += right[index].toDouble() * right[index].toDouble()
        }
        if (leftNorm == 0.0 || rightNorm == 0.0) return 0.0
        return dot / (kotlin.math.sqrt(leftNorm) * kotlin.math.sqrt(rightNorm))
    }

    private fun load() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        runCatching {
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            val modelTag = root.getValue("modelTag").jsonPrimitive.content
            val generation = root.getValue("generation").jsonPrimitive.long
            val dimensions = root.getValue("dimensions").jsonPrimitive.int
            val readIdentity = EmbeddingModelIdentity(modelTag, generation, dimensions)
            val parsed = LinkedHashMap<String, Item>()
            root.getValue("items").jsonArray.forEach { element ->
                val item = element.jsonObject
                val id = item.getValue("id").jsonPrimitive.content
                val scope = item.getValue("scope").jsonPrimitive.content
                val snippet = item["snippet"]?.jsonPrimitive?.content ?: id
                val values = item.getValue("vector").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
                require(values.size == dimensions && values.all(Float::isFinite))
                parsed[id] = Item(scope, id, snippet, values)
            }
            identity = readIdentity
            items.putAll(parsed)
        }.onFailure {
            identity = null
            items.clear()
        }
    }

    private fun persist(identity: EmbeddingModelIdentity) {
        file.parentFile?.mkdirs()
        val bytes = buildJsonObject {
            put("modelTag", identity.modelTag)
            put("generation", identity.generation)
            put("dimensions", identity.dimensions)
            put("items", JsonArray(items.values.map { item -> buildJsonObject {
                put("id", item.atomId); put("scope", item.scope); put("snippet", item.snippet); put("vector", JsonArray(item.vector.map(::JsonPrimitive)))
            } }))
        }.toString().toByteArray()
        val temp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
        try {
            Files.write(temp.toPath(), bytes)
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            this.identity = identity
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }
}
