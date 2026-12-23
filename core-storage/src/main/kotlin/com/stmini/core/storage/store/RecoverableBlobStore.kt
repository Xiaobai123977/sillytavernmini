package com.stmini.core.storage.store

import com.stmini.core.model.BlobCommitState
import com.stmini.core.model.BlobOperationRecord
import com.stmini.core.model.ByteSink
import com.stmini.core.model.ByteSource
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainError
import com.stmini.core.model.RecoverySummary
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.AtomicMoveNotSupportedException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal enum class BlobCrashPoint {
    AFTER_BLOB_WRITE,
    BEFORE_INDEX_COMMIT,
    AFTER_INDEX_REPLACE,
    BEFORE_COMMITTED_JOURNAL,
    BEFORE_OLD_BLOB_CLEANUP,
    AFTER_DELETE_INDEX_REPLACE,
    BEFORE_COMMITTED_DELETE_JOURNAL,
}

fun interface BlobFaultInjector { fun hit(point: String) }

/** Exception form used by the JVM adapter for DomainError.IntegrityFailed. */
class BlobStoreIntegrityException(
    val domainError: DomainError.IntegrityFailed,
) : IllegalStateException(domainError.message)

/** A put with a non-null payload, or a delete with a null payload. */
data class BlobBatchOperation(val key: String, val bytes: ByteArray?) {
    init { require(key.isNotBlank() && '\t' !in key && '\n' !in key && '\r' !in key) }

    companion object {
        fun put(key: String, bytes: ByteArray) = BlobBatchOperation(key, bytes.copyOf())
        fun delete(key: String) = BlobBatchOperation(key, null)
    }
}

/**
 * A crash-recoverable content-addressed pointer store.
 *
 * Every index and journal record has a SHA-256 checksum. Index replacement and
 * blob replacement use ATOMIC_MOVE only. A provider that cannot perform an
 * atomic rename fails with IntegrityFailed, because copy-delete could expose a
 * mixed state to a fresh process.
 */
class RecoverableBlobStore(
    private val directory: File,
    private val clock: Clock,
    private val faultInjector: BlobFaultInjector = BlobFaultInjector { },
) {
    private val lock = Any()
    private val journal = File(directory, "journal.tsv")
    private val index = File(directory, "index.tsv")
    private val processLockFile = File(directory, ".store.lock")
    private val processLockDepth = ThreadLocal.withInitial { 0 }

    init {
        directory.mkdirs()
        require(directory.isDirectory)
    }

    /** A single durable transaction record covers every operation in [ops]. */
    fun commitBatch(ops: List<BlobBatchOperation>): List<BlobOperationRecord> = synchronized(lock) { withProcessLock {
        if (ops.isEmpty()) return@withProcessLock emptyList()
        val duplicate = ops.groupBy { it.key }.filterValues { it.size > 1 }.keys
        if (duplicate.isNotEmpty()) integrity("Duplicate batch keys: ${duplicate.joinToString()}")

        val current = readIndex()
        val txId = UUID.randomUUID().toString()
        val planned = ops.map { operation ->
            val old = current[operation.key]
            val version = (old?.second ?: 0L) + 1L
            val fileName = if (operation.bytes == null) "" else "$txId-${safeFilePart(operation.key)}.blob"
            PlannedOperation(
                key = operation.key,
                fileName = fileName,
                sha256 = operation.bytes?.let(::sha256) ?: "",
                version = version,
                oldFileName = old?.first ?: "",
            )
        }
        val pendingPayload = encodePlan(planned)
        appendJournal(JournalRecord(JournalState.PENDING_TX, txId, pendingPayload, clock.nowEpochMs()))

        try {
            ops.zip(planned).forEach { (operation, plan) ->
                operation.bytes?.let { bytes ->
                    atomicReplace(File(directory, plan.fileName), bytes)
                    faultInjector.hit("afterBlobWrite")
                    faultInjector.hit(BlobCrashPoint.AFTER_BLOB_WRITE.name)
                }
            }
            faultInjector.hit("beforeIndexCommit")
            faultInjector.hit(BlobCrashPoint.BEFORE_INDEX_COMMIT.name)
            val updated = current.toMutableMap()
            planned.forEach { plan ->
                if (plan.fileName.isEmpty()) updated.remove(plan.key)
                else updated[plan.key] = plan.fileName to plan.version
            }
            writeIndexEntries(updated)
            faultInjector.hit("afterIndexReplace")
            faultInjector.hit(BlobCrashPoint.AFTER_INDEX_REPLACE.name)
            faultInjector.hit("beforeCommittedJournal")
            faultInjector.hit(BlobCrashPoint.BEFORE_COMMITTED_JOURNAL.name)
            appendJournal(JournalRecord(JournalState.COMMITTED_TX, txId, pendingPayload, clock.nowEpochMs()))
            if (planned.any { it.oldFileName.isNotEmpty() }) {
                faultInjector.hit("beforeOldBlobCleanup")
                faultInjector.hit(BlobCrashPoint.BEFORE_OLD_BLOB_CLEANUP.name)
            }
            cleanupOldFiles(planned, updated)
            planned.map { plan ->
                BlobOperationRecord(
                    operationId = txId,
                    sha256 = plan.sha256,
                    version = plan.version,
                    state = BlobCommitState.COMMITTED,
                    createdAtEpochMs = clock.nowEpochMs(),
                )
            }
        } catch (failure: Throwable) {
            throw failure
        }
    }}

    fun put(key: String, bytes: ByteArray): BlobOperationRecord =
        commitBatch(listOf(BlobBatchOperation.put(key, bytes))).single()

    fun remove(key: String) = synchronized(lock) { withProcessLock {
        val current = readIndex()
        if (current[key] == null) return@withProcessLock
        val old = current.getValue(key)
        val txId = UUID.randomUUID().toString()
        val plan = PlannedOperation(key, "", "", old.second + 1L, old.first)
        val payload = encodePlan(listOf(plan))
        appendJournal(JournalRecord(JournalState.PENDING_DELETE, txId, payload, clock.nowEpochMs()))
        val updated = current.toMutableMap().also { it.remove(key) }
        writeIndexEntries(updated)
        faultInjector.hit("afterDeleteIndexReplace")
        faultInjector.hit("duringRemove")
        faultInjector.hit(BlobCrashPoint.AFTER_DELETE_INDEX_REPLACE.name)
        faultInjector.hit("beforeCommittedDeleteJournal")
        faultInjector.hit(BlobCrashPoint.BEFORE_COMMITTED_DELETE_JOURNAL.name)
        appendJournal(JournalRecord(JournalState.COMMITTED_DELETE, txId, payload, clock.nowEpochMs()))
        faultInjector.hit("beforeOldBlobCleanup")
        faultInjector.hit(BlobCrashPoint.BEFORE_OLD_BLOB_CLEANUP.name)
        File(directory, old.first).delete()
    }}

    fun read(key: String): ByteArray? = synchronized(lock) { withProcessLock {
        val pointer = readIndex()[key] ?: return@withProcessLock null
        val records = readJournal().asSequence()
            .map { decodePlan(it.payload) }
            .flatten()
        val matching = records.lastOrNull { it.key == key && it.fileName == pointer.first }
            ?: integrity("Index pointer has no journal record for $key")
        val blob = File(directory, pointer.first)
        if (!blob.isFile) integrity("Missing blob for $key")
        val bytes = blob.readBytes()
        if (sha256(bytes) != matching.sha256) integrity("Blob SHA-256 integrity failure for $key")
        bytes
    }}

    /** Captures logical store contents for a transaction rollback. */
    fun snapshotContents(): Map<String, ByteArray> = synchronized(lock) { withProcessLock {
        readIndex().keys.associateWith { key -> read(key) ?: error("Missing blob for $key") }
    }}

    fun snapshotContents(keys: Set<String>): Map<String, ByteArray> = synchronized(lock) { withProcessLock {
        readIndex().keys.filter { it in keys }.associateWith { key -> read(key) ?: error("Missing blob for $key") }
    }}

    fun listKeys(): Set<String> = synchronized(lock) { withProcessLock { readIndex().keys.toSet() } }

    /** Restores logical contents using one durable batch. */
    fun restoreContents(snapshot: Map<String, ByteArray>) = synchronized(lock) { withProcessLock {
        restoreContentsUnlocked(snapshot, null)
    }}

    fun restoreContents(snapshot: Map<String, ByteArray>, managedKeys: Set<String>) = synchronized(lock) { withProcessLock {
        restoreContentsUnlocked(snapshot, managedKeys)
    }}

    private fun <T> withProcessLock(block: () -> T): T {
        if (processLockDepth.get() > 0) return block()
        try {
            FileChannel.open(
                processLockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            ).use { channel ->
                val fileLock = try {
                    channel.lock()
                } catch (_: OverlappingFileLockException) {
                    integrity("Store directory is already owned by another store operation")
                }
                processLockDepth.set(1)
                try { return block() } finally {
                    processLockDepth.set(0)
                    fileLock.release()
                }
            }
        } catch (failure: BlobStoreIntegrityException) {
            throw failure
        } catch (failure: IOException) {
            integrity("Could not acquire store lock: ${failure.message}")
        }
    }

    private fun restoreContentsUnlocked(snapshot: Map<String, ByteArray>, managedKeys: Set<String>?) {
        val current = readIndex()
        val operations = ArrayList<BlobBatchOperation>()
        val scope = managedKeys ?: current.keys
        current.keys.filter { it in scope && it !in snapshot }.forEach { operations += BlobBatchOperation.delete(it) }
        snapshot.forEach { (key, bytes) ->
            if (managedKeys == null || key in managedKeys) operations += BlobBatchOperation.put(key, bytes)
        }
        if (operations.isNotEmpty()) commitBatchUnlocked(operations)
    }

    suspend fun write(key: String, source: ByteSource): BlobOperationRecord = put(key, source.readAll())

    suspend fun read(key: String, sink: ByteSink): Boolean {
        val bytes = read(key) ?: return false
        sink.write(bytes)
        return true
    }

    /**
     * Replays the single transaction record state machine. A pending transaction
     * is promoted when the atomic index already contains its complete result.
     * Otherwise its newly written blobs are discarded. No unverified blob is
     * treated as an orphan, and index or journal corruption fails closed.
     */
    fun recoverOnStartup(): RecoverySummary = synchronized(lock) { withProcessLock {
        directory.listFiles { file -> file.name.startsWith(".tmp.") }?.forEach {
            Files.deleteIfExists(it.toPath())
        }
        val pointers = readIndex()
        val records = readJournal()
        if ((!index.exists() || index.length() == 0L) && records.any { it.state == JournalState.COMMITTED_TX || it.state == JournalState.COMMITTED_DELETE }) {
            integrity("Index is missing or empty while the journal contains committed records")
        }
        validateRecoveryState(pointers, records)
        var committed = 0
        var orphaned = 0
        var pending = 0
        records.groupBy { it.txId }.values.forEach { history ->
            val latest = history.last()
            val plan = decodePlan(latest.payload)
            val expected = applyPlan(pointers, plan)
            when (latest.state) {
                JournalState.PENDING_TX, JournalState.PENDING_DELETE -> {
                    if (pointers == expected && validatePlanBlobs(plan)) {
                        appendJournal(latest.copy(state = if (latest.state == JournalState.PENDING_DELETE) JournalState.COMMITTED_DELETE else JournalState.COMMITTED_TX))
                        cleanupOldFiles(plan, pointers)
                        committed++
                    } else {
                        plan.filter { it.fileName.isNotEmpty() && pointers.values.none { pointer -> pointer.first == it.fileName } }
                            .forEach { Files.deleteIfExists(File(directory, it.fileName).toPath()) }
                        appendJournal(latest.copy(state = JournalState.ORPHANED))
                        pending++
                    }
                }
                JournalState.COMMITTED_TX, JournalState.COMMITTED_DELETE -> {
                    if (plan.all { item ->
                            if (item.fileName.isEmpty()) pointers[item.key] == null
                            else pointers[item.key] == (item.fileName to item.version)
                        }) committed++
                    cleanupOldFiles(plan, pointers)
                }
                JournalState.ORPHANED -> orphaned++
            }
        }
        RecoverySummary(committed, orphaned, pending)
    }}

    private fun commitBatchUnlocked(ops: List<BlobBatchOperation>): List<BlobOperationRecord> {
        return commitBatch(ops)
    }

    private fun applyPlan(index: Map<String, Pair<String, Long>>, plan: List<PlannedOperation>): Map<String, Pair<String, Long>> {
        val result = index.toMutableMap()
        plan.forEach { item ->
            if (item.fileName.isEmpty()) result.remove(item.key)
            else result[item.key] = item.fileName to item.version
        }
        return result
    }

    private fun validateRecoveryState(
        pointers: Map<String, Pair<String, Long>>,
        records: List<JournalRecord>,
    ) {
        val plans = records.map { it to decodePlan(it.payload) }
        pointers.forEach { (key, pointer) ->
            val reference = plans.asSequence().flatMap { (_, plan) -> plan.asSequence() }
                .firstOrNull { it.key == key && it.fileName == pointer.first && it.version == pointer.second }
                ?: integrity("Index pointer has no journal record for $key")
            if (!validatePlanBlobs(listOf(reference))) integrity("Indexed blob is corrupted for $key")
        }
        val latestActive = LinkedHashMap<String, Pair<JournalRecord, PlannedOperation>>()
        records.filter { it.state != JournalState.ORPHANED }
            .forEach { record -> decodePlan(record.payload).forEach { item -> latestActive[item.key] = record to item } }
        latestActive.values.forEach { (record, item) ->
            val actual = pointers[item.key]
            val expected = if (item.fileName.isEmpty()) null else item.fileName to item.version
            if (record.state == JournalState.COMMITTED_TX || record.state == JournalState.COMMITTED_DELETE) {
                if (actual != expected) integrity("Committed transaction ${record.txId} is missing from the index")
                if (!validatePlanBlobs(listOf(item))) integrity("Committed blob is corrupted for ${item.key}")
            } else if (actual == expected && !validatePlanBlobs(listOf(item))) {
                integrity("Pending indexed blob is corrupted for ${item.key}")
            }
        }
    }
    private fun validatePlanBlobs(plan: List<PlannedOperation>): Boolean = plan.all { item ->
        item.fileName.isEmpty() || runCatching {
            val file = File(directory, item.fileName)
            file.isFile && sha256(file.readBytes()) == item.sha256
        }.getOrDefault(false)
    }

    private fun validateCommittedPlan(index: Map<String, Pair<String, Long>>, plan: List<PlannedOperation>): Boolean {
        val relevant = plan.filter { item ->
            if (item.fileName.isEmpty()) index[item.key] == null
            else index[item.key] == (item.fileName to item.version)
        }
        if (relevant.isEmpty()) return true
        return relevant.all { item ->
            item.fileName.isEmpty() || validatePlanBlobs(listOf(item))
        }
    }

    private fun cleanupOldFiles(plan: List<PlannedOperation>, current: Map<String, Pair<String, Long>>) {
        plan.map { it.oldFileName }.filter { it.isNotEmpty() }.distinct().forEach { old ->
            if (current.values.none { it.first == old }) Files.deleteIfExists(File(directory, old).toPath())
        }
    }

    private fun readIndex(): Map<String, Pair<String, Long>> {
        if (!index.exists()) return emptyMap()
        val bytes = index.readBytes()
        if (bytes.isEmpty()) return emptyMap()
        val text = try { bytes.toString(Charsets.UTF_8) } catch (failure: Throwable) { integrity("Index is not valid UTF-8") }
        if (!text.endsWith('\n')) integrity("Index has an incomplete trailing record")
        val result = LinkedHashMap<String, Pair<String, Long>>()
        text.dropLast(1).split('\n').forEach { line ->
            val fields = line.split('|')
            if (fields.size != 5 || fields[0] != "I1") integrity("Corrupted index record")
            val payload = fields.subList(0, 4).joinToString("|")
            if (sha256(payload.toByteArray()) != fields[4]) integrity("Index record checksum failure")
            val key = decode(fields[1])
            val file = decode(fields[2])
            val version = fields[3].toLongOrNull() ?: integrity("Invalid index version")
            if (key == EMPTY_INDEX_MARKER && file.isEmpty() && version == 0L) return@forEach
            if (result.put(key, file to version) != null) integrity("Duplicate index key $key")
        }
        return result
    }

    private fun writeIndexEntries(entries: Map<String, Pair<String, Long>>) {
        val effective = if (entries.isEmpty()) mapOf(EMPTY_INDEX_MARKER to ("" to 0L)) else entries
        val text = effective.entries.joinToString(separator = "", postfix = "") { (key, value) ->
            val payload = listOf("I1", encode(key), encode(value.first), value.second.toString()).joinToString("|")
            "$payload|${sha256(payload.toByteArray())}\n"
        }
        atomicReplace(index, text.toByteArray())
    }

    private fun readJournal(): List<JournalRecord> {
        if (!journal.exists()) return emptyList()
        val bytes = journal.readBytes()
        if (bytes.isEmpty()) return emptyList()
        var usable = bytes
        if (bytes.last() != '\n'.code.toByte()) {
            val lastNewline = bytes.indexOfLast { it == '\n'.code.toByte() }
            usable = if (lastNewline < 0) ByteArray(0) else bytes.copyOf(lastNewline + 1)
            atomicReplace(journal, usable)
        }
        if (usable.isEmpty()) return emptyList()
        return usable.toString(Charsets.UTF_8).dropLast(1).split('\n').map { line ->
            val fields = line.split('|')
            if (fields.size != 5 || fields[0] != "J1") integrity("Corrupted journal record")
            val payload = fields.subList(0, 4).joinToString("|")
            if (sha256(payload.toByteArray()) != fields[4]) integrity("Journal record checksum failure")
            val state = runCatching { JournalState.valueOf(fields[1]) }.getOrElse { integrity("Unknown journal state") }
            val txId = decode(fields[2])
            val content = decode(fields[3])
            val created = content.substringBefore('\u0001').toLongOrNull() ?: integrity("Invalid journal timestamp")
            JournalRecord(state, txId, content.substringAfter('\u0001'), created)
        }
    }

    private fun appendJournal(record: JournalRecord) {
        val content = "${record.createdAtEpochMs}\u0001${record.payload}"
        val payload = listOf("J1", record.state.name, encode(record.txId), encode(content)).joinToString("|")
        val line = "$payload|${sha256(payload.toByteArray())}\n".toByteArray()
        FileChannel.open(journal.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { channel ->
            var buffer = ByteBuffer.wrap(line)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
    }

    private fun encodePlan(plan: List<PlannedOperation>): String =
        plan.joinToString("\u0002") { listOf(it.key, it.fileName, it.sha256, it.version.toString(), it.oldFileName).joinToString("\u0001") }

    private fun decodePlan(value: String): List<PlannedOperation> = value.split("\u0002").map { item ->
        val fields = item.split('\u0001')
        if (fields.size != 5) integrity("Corrupted transaction payload")
        PlannedOperation(fields[0], fields[1], fields[2], fields[3].toLongOrNull() ?: integrity("Invalid transaction version"), fields[4])
    }

    private fun atomicReplace(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, ".tmp.${UUID.randomUUID()}")
        try {
            FileChannel.open(temp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                var buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (failure: IOException) {
                integrity("Atomic rename failed for ${target.name}: ${failure.message}")
            }
            syncDirectory()
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun syncDirectory() {
        try {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: AccessDeniedException) {
            // Windows commonly disallows directory channels. The file move was still atomic.
        } catch (_: UnsupportedOperationException) {
            // The provider does not expose directory fsync.
        }
    }

    private fun safeFilePart(value: String): String = sha256(value.toByteArray()).take(16)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun encode(value: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
    private fun decode(value: String): String = runCatching { String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8) }
        .getOrElse { integrity("Invalid durable record encoding") }

    private fun integrity(message: String): Nothing {
        throw BlobStoreIntegrityException(DomainError.IntegrityFailed("storage_integrity", message))
    }

    private companion object {
        const val EMPTY_INDEX_MARKER = "__recoverable_blob_store_empty_index__"
    }

    private data class PlannedOperation(
        val key: String,
        val fileName: String,
        val sha256: String,
        val version: Long,
        val oldFileName: String,
    )

    private data class JournalRecord(
        val state: JournalState,
        val txId: String,
        val payload: String,
        val createdAtEpochMs: Long,
    )

    private enum class JournalState { PENDING_TX, COMMITTED_TX, PENDING_DELETE, COMMITTED_DELETE, ORPHANED }
}
