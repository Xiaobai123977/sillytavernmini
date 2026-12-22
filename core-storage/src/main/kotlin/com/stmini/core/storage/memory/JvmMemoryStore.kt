package com.stmini.core.storage.memory

import com.stmini.core.model.*
import com.stmini.core.storage.repository.JvmAssetTransactionRunner
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.File
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** BASS memory state stored as one logical record so every memory commit is atomic. */
class JvmMemoryStore(
    private val store: RecoverableBlobStore,
    private val transactionRunner: JvmAssetTransactionRunner,
    private val clock: Clock,
) : MemoryStore {
    constructor(directory: File, clock: Clock, transactionRunner: JvmAssetTransactionRunner) :
        this(RecoverableBlobStore(directory, clock), transactionRunner, clock)

    private data class State(
        val atoms: LinkedHashMap<String, RecallAtom> = LinkedHashMap(),
        val profiles: LinkedHashMap<String, RecallProfile> = LinkedHashMap(),
        val checkpoints: LinkedHashMap<String, MemoryCheckpoint> = LinkedHashMap(),
    )

    private val mutex = Mutex()
    private var state = State()
    private var loadError: Throwable? = null

    private suspend fun <T> isolatedWrite(block: suspend () -> T): T = transactionRunner.withWriteLock { mutex.withLock { block() } }

    init {
        runCatching {
            store.recoverOnStartup()
            store.read(KEY)?.let { state = decodeState(it) }
        }.onFailure { loadError = it }
        transactionRunner.register(object : JvmAssetTransactionRunner.Participant {
            override fun snapshot(): Any = store.snapshotContents(setOf(KEY)) to copyState(state)
            @Suppress("UNCHECKED_CAST")
            override fun restore(snapshot: Any) {
                val saved = snapshot as Pair<Map<String, ByteArray>, State>
                store.restoreContents(saved.first, setOf(KEY))
                state = copyState(saved.second)
            }
        })
    }

    override suspend fun list(scopeKind: MemoryScopeKind, scopeId: String, page: PageRequest): DomainResult<PageResult<RecallAtom>> = mutex.withLock {
        loaded()?.let { return@withLock it }
        val all = state.atoms.values.filter { it.scopeKind == scopeKind && it.scopeId == scopeId }.sortedWith(compareByDescending<RecallAtom> { it.updatedAtEpochMs }.thenBy { it.id })
        val start = page.cursor?.let { cursor -> all.indexOfFirst { it.id == decodeCursor(cursor) }.let { if (it < 0) return@withLock invalid("Invalid memory page cursor") else it + 1 } } ?: 0
        val items = all.drop(start).take(page.limit)
        val next = if (start + items.size < all.size && items.isNotEmpty()) encodeCursor(items.last().id) else null
        DomainResult.Ok(PageResult.of(items, next, all.size))
    }

    override suspend fun get(atomId: String): DomainResult<RecallAtom> = mutex.withLock {
        loaded()?.let { return@withLock it }
        state.atoms[atomId]?.let { DomainResult.Ok(it) } ?: missing("recall_atom", atomId)
    }

    override suspend fun save(atom: RecallAtom, expectedRevision: Long?): DomainResult<RecallAtom> = isolatedWrite {
        loaded()?.let { return@isolatedWrite it }
        val old = state.atoms[atom.id]
        if (old == null && expectedRevision != null) return@isolatedWrite missing("recall_atom", atom.id)
        if (old != null && expectedRevision != old.version) return@isolatedWrite conflict("recall_atom", atom.id)
        if (old != null && old.scope != atom.scope) return@isolatedWrite invalid("A recall atom cannot change scope")
        if (atom.version != (old?.version ?: 0L) + 1L) return@isolatedWrite conflict("recall_atom", atom.id)
        val next = copyState(state).also { it.atoms[atom.id] = atom }
        persist(next)?.let { return@isolatedWrite it }
        DomainResult.Ok(atom)
    }

    override suspend fun delete(atomId: String, expectedRevision: Long?): DomainResult<Unit> = isolatedWrite {
        loaded()?.let { return@isolatedWrite it }
        val old = state.atoms[atomId] ?: return@isolatedWrite missing("recall_atom", atomId)
        if (expectedRevision != old.version) return@isolatedWrite conflict("recall_atom", atomId)
        val next = copyState(state).also { it.atoms.remove(atomId) }
        persist(next)?.let { return@isolatedWrite it }
        DomainResult.Ok(Unit)
    }

    override suspend fun listAtoms(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<List<RecallAtom>> = mutex.withLock {
        loaded()?.let { return@withLock it }
        DomainResult.Ok(state.atoms.values.filter { it.scopeKind == scopeKind && it.scopeId == scopeId })
    }

    override suspend fun getProfile(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<RecallProfile> = mutex.withLock {
        loaded()?.let { return@withLock it }
        val scope = scopeString(scopeKind, scopeId)
        DomainResult.Ok(state.profiles[scope] ?: state.profiles.values.firstOrNull { it.scopeKind == scopeKind && it.scopeId == scopeId } ?: RecallProfile.of(scope))
    }

    override suspend fun saveProfile(profile: RecallProfile, expectedRevision: Long?): DomainResult<RecallProfile> = isolatedWrite {
        loaded()?.let { return@isolatedWrite it }
        val old = state.profiles[profile.scope]
        if (old == null && expectedRevision != null) return@isolatedWrite missing("recall_profile", profile.scope)
        if (old != null && expectedRevision != old.version) return@isolatedWrite conflict("recall_profile", profile.scope)
        if (profile.version != (old?.version ?: 0L) + 1L) return@isolatedWrite conflict("recall_profile", profile.scope)
        val next = copyState(state).also { it.profiles[profile.scope] = profile }
        persist(next)?.let { return@isolatedWrite it }
        DomainResult.Ok(profile)
    }

    override suspend fun getCheckpoint(chatId: ChatId): DomainResult<MemoryCheckpoint?> = mutex.withLock {
        loaded()?.let { return@withLock it }
        DomainResult.Ok(state.checkpoints[chatId.value])
    }

    override suspend fun saveCheckpoint(checkpoint: MemoryCheckpoint, expectedRevision: Long?): DomainResult<MemoryCheckpoint> =
        commitCheckpoint(checkpoint, expectedRevision)

    override suspend fun commitCheckpoint(checkpoint: MemoryCheckpoint, expectedRevision: Long?): DomainResult<MemoryCheckpoint> = isolatedWrite {
        loaded()?.let { return@isolatedWrite it }
        if (!checkpointRevisionMatches(state.checkpoints[checkpoint.chatId.value], expectedRevision)) return@isolatedWrite conflict("memory_checkpoint", checkpoint.chatId.value)
        val next = copyState(state).also { it.checkpoints[checkpoint.chatId.value] = checkpoint }
        persist(next)?.let { return@isolatedWrite it }
        DomainResult.Ok(checkpoint)
    }

    override suspend fun commitDistillation(
        profile: RecallProfile, expectedProfileVersion: Long?, expectedAtoms: List<RecallAtom>, upsertAtoms: List<RecallAtom>,
        deleteAtomIds: List<String>, checkpoint: MemoryCheckpoint, expectedCheckpointRevision: Long?, globalProfile: RecallProfile?,
        expectedGlobalVersion: Long?, globalUpsertAtoms: List<RecallAtom>, globalDeleteAtomIds: Set<String>,
    ): DomainResult<MemoryCheckpoint> = isolatedWrite {
        loaded()?.let { return@isolatedWrite it }
        val currentProfile = state.profiles[profile.scope]
        if (currentProfile?.version != expectedProfileVersion) return@isolatedWrite conflict("recall_profile", profile.scope)
        if (profile.version != (currentProfile?.version ?: 0L) + 1L) return@isolatedWrite conflict("recall_profile", profile.scope)
        if (globalProfile != null) {
            val currentGlobal = state.profiles[globalProfile.scope]
            if (currentGlobal?.version != expectedGlobalVersion) return@isolatedWrite conflict("recall_profile", globalProfile.scope)
            if (globalProfile.version != (currentGlobal?.version ?: 0L) + 1L) return@isolatedWrite conflict("recall_profile", globalProfile.scope)
        }
        if (!checkpointRevisionMatches(state.checkpoints[checkpoint.chatId.value], expectedCheckpointRevision)) return@isolatedWrite conflict("memory_checkpoint", checkpoint.chatId.value)
        val expectedById = expectedAtoms.associateBy { it.id }
        if (expectedById.size != expectedAtoms.size) return@isolatedWrite invalid("Distillation contains duplicate expected atom ids")
        if (expectedAtoms.any { expected -> state.atoms[expected.id]?.let { sameAtom(it, expected) } != true }) return@isolatedWrite conflict("recall_atom", "distillation")
        val deletes = deleteAtomIds.toSet() + globalDeleteAtomIds
        for (id in deletes) {
            val current = state.atoms[id] ?: return@isolatedWrite conflict("recall_atom", id)
            val expected = expectedById[id] ?: return@isolatedWrite conflict("recall_atom", id)
            if (!sameAtom(current, expected)) return@isolatedWrite conflict("recall_atom", id)
        }
        val writes = upsertAtoms + globalUpsertAtoms
        if (writes.map { it.id }.toSet().size != writes.size) return@isolatedWrite invalid("Distillation contains duplicate atom ids")
        for (atom in writes) {
            val old = state.atoms[atom.id]
            if (old != null) {
                val expected = expectedById[atom.id] ?: return@isolatedWrite conflict("recall_atom", atom.id)
                if (!sameAtom(old, expected)) return@isolatedWrite conflict("recall_atom", atom.id)
                if (old.scope != atom.scope) return@isolatedWrite invalid("A recall atom cannot change scope")
                if (atom.version != old.version + 1L) return@isolatedWrite conflict("recall_atom", atom.id)
            } else if (atom.version != 1L) return@isolatedWrite conflict("recall_atom", atom.id)
        }
        val next = copyState(state)
        deletes.forEach(next.atoms::remove)
        writes.forEach { next.atoms[it.id] = it }
        next.profiles[profile.scope] = profile
        globalProfile?.let { next.profiles[it.scope] = it }
        next.checkpoints[checkpoint.chatId.value] = checkpoint
        persist(next)?.let { return@isolatedWrite it }
        DomainResult.Ok(checkpoint)
    }

    suspend fun invalidateCheckpoint(chatId: ChatId): DomainResult<Unit> = isolatedWrite {
        loaded()?.let { return@isolatedWrite it }
        val next = copyState(state)
        next.checkpoints[chatId.value]?.let { old -> next.checkpoints[chatId.value] = old.invalidate().copy(createdAtEpochMs = maxOf(clock.nowEpochMs(), old.createdAtEpochMs + 1)) }
        persist(next)?.let { return@isolatedWrite it }
        DomainResult.Ok(Unit)
    }

    override suspend fun clearHistory(chatId: ChatId): DomainResult<Unit> = isolatedWrite {
        loaded()?.let { return@isolatedWrite it }
        val next = copyState(state)
        next.checkpoints[chatId.value]?.let { old -> next.checkpoints[chatId.value] = old.clearHistory().copy(createdAtEpochMs = maxOf(clock.nowEpochMs(), old.createdAtEpochMs + 1)) }
        val rawChatScope = "chat:${chatId.value}"
        next.profiles[rawChatScope]?.let { old -> next.profiles[rawChatScope] = RecallProfile.of(
            old.scope, version = old.version + 1, accessPolicy = old.accessPolicy, capacity = old.capacity,
            distillationEnabled = old.distillationEnabled, distillationIntervalMessages = old.distillationIntervalMessages,
            core = old.core, monologue = old.monologue, extra = old.extra,
        ) }
        persist(next)?.let { return@isolatedWrite it }
        DomainResult.Ok(Unit)
    }

    override suspend fun deleteScope(scopeKind: MemoryScopeKind, scopeId: String): DomainResult<Unit> = isolatedWrite {
        loaded()?.let { return@isolatedWrite it }
        val rawScope = scopeString(scopeKind, scopeId)
        val next = copyState(state)
        next.atoms.entries.removeAll { it.value.scope == rawScope || it.value.scopeKind == scopeKind && it.value.scopeId == scopeId }
        next.profiles.entries.removeAll { it.value.scope == rawScope || it.value.scopeKind == scopeKind && it.value.scopeId == scopeId }
        if (scopeKind == MemoryScopeKind.CHAT) next.checkpoints.remove(scopeId)
        persist(next)?.let { return@isolatedWrite it }
        DomainResult.Ok(Unit)
    }

    override suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>): DomainResult<T> = transactionRunner.inTransaction(block)

    private suspend fun persist(next: State): DomainResult.Err? = try {
        val bytes = encodeState(next)
        if (transactionRunner.stage(store, KEY, bytes).not()) store.put(KEY, bytes)
        state = next
        null
    } catch (failure: Throwable) {
        DomainResult.Err(DomainError.IntegrityFailed("memory_persist_failed", failure.message ?: "Memory persistence failed"))
    }

    private fun loaded(): DomainResult.Err? = loadError?.let {
        DomainResult.Err(DomainError.IntegrityFailed("memory_load_failed", it.message ?: "Memory load failed"))
    }

    private fun checkpointRevisionMatches(current: MemoryCheckpoint?, expected: Long?): Boolean =
        if (current == null) expected == null else expected == current.createdAtEpochMs

    private fun sameAtom(a: RecallAtom, b: RecallAtom): Boolean = a.id == b.id && a.scope == b.scope && a.kind == b.kind && a.text == b.text && a.triggers == b.triggers && a.locked == b.locked && a.alwaysOn == b.alwaysOn && a.version == b.version && a.createdAtEpochMs == b.createdAtEpochMs && a.updatedAtEpochMs == b.updatedAtEpochMs && a.extra.root == b.extra.root

    private fun copyState(value: State) = State(LinkedHashMap(value.atoms), LinkedHashMap(value.profiles), LinkedHashMap(value.checkpoints))

    private fun scopeString(kind: MemoryScopeKind, id: String): String = when (kind) {
        MemoryScopeKind.GLOBAL -> "global"
        MemoryScopeKind.CHARACTER -> "character:$id"
        MemoryScopeKind.CHAT -> "chat:$id"
    }

    private fun encodeCursor(value: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
    private fun decodeCursor(value: String): String = runCatching { String(Base64.getUrlDecoder().decode(value)) }.getOrElse { "" }

    private fun encodeState(value: State): ByteArray = buildJsonObject {
        put("atoms", JsonArray(value.atoms.values.map(::atomJson)))
        put("profiles", JsonArray(value.profiles.values.map(::profileJson)))
        put("checkpoints", JsonArray(value.checkpoints.values.map(::checkpointJson)))
    }.toString().toByteArray()

    private fun decodeState(bytes: ByteArray): State {
        val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        val result = State()
        root.arrayOrEmpty("atoms").forEach { val atom = readAtom(it.jsonObject); require(result.atoms.put(atom.id, atom) == null) }
        root.arrayOrEmpty("profiles").forEach { val profile = readProfile(it.jsonObject); require(result.profiles.put(profile.scope, profile) == null) }
        root.arrayOrEmpty("checkpoints").forEach { val checkpoint = readCheckpoint(it.jsonObject); require(result.checkpoints.put(checkpoint.chatId.value, checkpoint) == null) }
        return result
    }

    private fun atomJson(a: RecallAtom) = buildJsonObject {
        put("id", a.id); put("scope", a.scope); put("kind", a.kind.name); put("text", a.text); put("triggers", JsonArray(a.triggers.map(::JsonPrimitive)))
        put("locked", a.locked); put("alwaysOn", a.alwaysOn); put("version", a.version); put("created", a.createdAtEpochMs); put("updated", a.updatedAtEpochMs); put("extra", a.extra.root)
    }
    private fun readAtom(o: JsonObject) = RecallAtom.of(o.str("id"), o.str("scope"), RecallKind.valueOf(o.str("kind")), o.str("text"), o.arrayOrEmpty("triggers").map { it.jsonPrimitive.content }, o.bool("locked"), o.bool("alwaysOn"), o.long("version"), o.long("created"), o.long("updated"), RawJsonDocument.of(o["extra"] ?: JsonObject(emptyMap())))
    private fun profileJson(p: RecallProfile) = buildJsonObject {
        put("scope", p.scope); put("distilledThrough", p.distilledThrough); put("distilledAt", p.distilledAtEpochMs); put("version", p.version); put("policy", p.accessPolicy.name); put("capacity", p.capacity); put("enabled", p.distillationEnabled); put("interval", p.distillationIntervalMessages); put("core", p.core); put("monologue", p.monologue); put("extra", p.extra.root)
    }
    private fun readProfile(o: JsonObject) = RecallProfile.of(o.str("scope"), o.optionalStr("distilledThrough"), o.optionalLong("distilledAt"), o.long("version"), MemoryAccessPolicy.valueOf(o.str("policy")), o.int("capacity"), o.bool("enabled"), o.int("interval"), o.str("core"), o.str("monologue"), RawJsonDocument.of(o["extra"] ?: JsonObject(emptyMap())))
    private fun checkpointJson(c: MemoryCheckpoint) = buildJsonObject {
        put("chatId", c.chatId.value); put("summary", c.summary); put("messageId", c.upToMessageId); put("timestamp", c.upToTimestampEpochMs); put("created", c.createdAtEpochMs); put("digest", c.reasoningDigest); put("valid", c.valid)
    }
    private fun readCheckpoint(o: JsonObject) = MemoryCheckpoint(ChatId(o.str("chatId")), o.str("summary"), o.optionalStr("messageId"), o.optionalLong("timestamp"), o.long("created"), o.optionalStr("digest"), o.bool("valid"))

    private fun JsonObject.arrayOrEmpty(key: String) = (this[key] as? JsonArray) ?: JsonArray(emptyList())
    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content ?: error("Missing $key")
    private fun JsonObject.optionalStr(key: String) = this[key]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
    private fun JsonObject.long(key: String) = this[key]?.jsonPrimitive?.longOrNull ?: error("Missing $key")
    private fun JsonObject.optionalLong(key: String) = this[key]?.takeUnless { it == JsonNull }?.jsonPrimitive?.longOrNull
    private fun JsonObject.int(key: String) = this[key]?.jsonPrimitive?.intOrNull ?: error("Missing $key")
    private fun JsonObject.bool(key: String) = this[key]?.jsonPrimitive?.booleanOrNull ?: error("Missing $key")

    private fun invalid(message: String) = DomainResult.Err(DomainError.Validation("invalid_memory_input", message))
    private fun conflict(kind: String, id: String) = DomainResult.Err(DomainError.Conflict.of(kind, id, setOf("version"), "Memory revision conflict"))
    private fun missing(kind: String, id: String) = DomainResult.Err(DomainError.NotFound(kind, id, "$kind was not found"))

    private companion object { const val KEY = "memory.bass.state" }
}
