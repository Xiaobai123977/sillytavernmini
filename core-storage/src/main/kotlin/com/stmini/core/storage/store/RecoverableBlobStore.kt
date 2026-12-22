package com.stmini.core.storage.store

import com.stmini.core.model.*
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.AccessDeniedException
import java.security.MessageDigest
import java.util.UUID

internal enum class BlobCrashPoint { AFTER_BLOB_WRITE, BEFORE_INDEX_COMMIT, BEFORE_OLD_BLOB_CLEANUP }
fun interface BlobFaultInjector { fun hit(point: String) }

/** Filesystem details remain inside this JVM adapter. Each key resolves through a durable text index. */
class RecoverableBlobStore(
    private val directory: File,
    private val clock: Clock,
    private val faultInjector: BlobFaultInjector = BlobFaultInjector { },
) {
    private val lock = Any()
    private val journal = File(directory, "journal.tsv")
    private val index = File(directory, "index.tsv")

    init { directory.mkdirs(); require(directory.isDirectory) }

    fun put(key: String, bytes: ByteArray): BlobOperationRecord = synchronized(lock) {
        require(key.isNotBlank() && '\t' !in key && '\n' !in key)
        val current = readIndex()[key]
        val version = (current?.second ?: 0L) + 1L
        val operationId = UUID.randomUUID().toString()
        val digest = sha256(bytes)
        val fileName = "$operationId.blob"
        val record = BlobOperationRecord(operationId, digest, version, BlobCommitState.PENDING, clock.nowEpochMs())
        appendJournal(key, fileName, record)
        atomicReplace(File(directory, fileName), bytes)
        faultInjector.hit("afterBlobWrite")
        faultInjector.hit(BlobCrashPoint.AFTER_BLOB_WRITE.name)
        faultInjector.hit("beforeIndexCommit")
        faultInjector.hit(BlobCrashPoint.BEFORE_INDEX_COMMIT.name)
        writeIndex(key, fileName, version)
        appendJournal(key, fileName, record.copy(state = BlobCommitState.COMMITTED))
        if (current != null) {
            faultInjector.hit("beforeOldBlobCleanup")
            faultInjector.hit(BlobCrashPoint.BEFORE_OLD_BLOB_CLEANUP.name)
            File(directory, current.first).delete()
        }
        record.copy(state = BlobCommitState.COMMITTED)
    }

    fun read(key: String): ByteArray? = synchronized(lock) {
        val pointer = readIndex()[key] ?: return null
        val content = File(directory, pointer.first).readBytes()
        require(sha256(content) == latestRecords().lastOrNull { it.second == pointer.first }?.third?.sha256) { "Blob SHA-256 integrity failure" }
        content
    }

    fun remove(key: String) = synchronized(lock) {
        val entries = readIndex().toMutableMap()
        val removed = entries.remove(key)
        if (removed != null) {
            writeIndexEntries(entries)
            File(directory, removed.first).delete()
        }
    }

    /** Captures logical store contents for transaction rollback, including the durable pointer set. */
    fun snapshotContents(): Map<String, ByteArray> = synchronized(lock) {
        readIndex().mapValues { (_, pointer) -> File(directory, pointer.first).readBytes() }
    }

    /** Restores both the durable pointers and their bytes from a prior snapshot. */
    fun restoreContents(snapshot: Map<String, ByteArray>) = synchronized(lock) {
        val previous = readIndex()
        val restored = linkedMapOf<String, Pair<String, Long>>()
        snapshot.forEach { (key, bytes) ->
            val operationId = UUID.randomUUID().toString()
            val version = (previous[key]?.second ?: 0L) + 1L
            val fileName = "$operationId.blob"
            val record = BlobOperationRecord(operationId, sha256(bytes), version, BlobCommitState.PENDING, clock.nowEpochMs())
            appendJournal(key, fileName, record)
            atomicReplace(File(directory, fileName), bytes)
            restored[key] = fileName to version
            appendJournal(key, fileName, record.copy(state = BlobCommitState.COMMITTED))
        }
        writeIndexEntries(restored)
        (previous.values.map { it.first } - restored.values.map { it.first }.toSet()).forEach { File(directory, it).delete() }
    }

    suspend fun write(key: String, source: ByteSource): BlobOperationRecord = put(key, source.readAll())
    suspend fun read(key: String, sink: ByteSink): Boolean {
        val bytes = read(key) ?: return false
        sink.write(bytes)
        return true
    }

    fun recoverOnStartup(): RecoverySummary = synchronized(lock) {
        directory.listFiles { file -> file.name.startsWith(".tmp.") }?.forEach { it.delete() }
        val pointers = readIndex()
        val records = latestRecords()
        var committed = 0
        var orphaned = 0
        var pending = 0
        records.forEach { (key, fileName, record) ->
            if (pointers[key]?.first == fileName) {
                val blob = File(directory, fileName)
                if (!blob.isFile || sha256(blob.readBytes()) != record.sha256) throw IllegalStateException("Committed blob integrity failure for ${record.operationId}")
                committed++
            } else {
                if (record.state == BlobCommitState.PENDING) pending++ else orphaned++
                File(directory, fileName).delete()
                if (record.state != BlobCommitState.ORPHANED) appendJournal(key, fileName, record.copy(state = BlobCommitState.ORPHANED))
            }
        }
        RecoverySummary(committed, orphaned, pending)
    }

    private fun readIndex(): Map<String, Pair<String, Long>> = if (!index.exists()) emptyMap() else index.readLines().mapNotNull {
        val parts = it.split('\t')
        if (parts.size != 3) null else parts[0] to (parts[1] to parts[2].toLong())
    }.toMap()

    private fun writeIndex(key: String, fileName: String, version: Long) {
        writeIndexEntries(readIndex().toMutableMap().apply { put(key, fileName to version) })
    }

    private fun writeIndexEntries(entries: Map<String, Pair<String, Long>>) {
        val text = entries.entries.joinToString("\n") { "${it.key}\t${it.value.first}\t${it.value.second}" }.toByteArray()
        atomicReplace(index, text)
    }

    private fun latestRecords(): List<Triple<String, String, BlobOperationRecord>> {
        if (!journal.exists()) return emptyList()
        return journal.readLines().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size != 6) null else runCatching { Triple(p[0], p[1], BlobOperationRecord(p[2], p[3], p[4].toLong(), BlobCommitState.valueOf(p[5].substringBefore('|')), p[5].substringAfter('|').toLong())) }.getOrNull()
        }.groupBy { it.third.operationId }.values.map { it.last() }
    }

    private fun appendJournal(key: String, fileName: String, record: BlobOperationRecord) {
        journal.appendText("$key\t$fileName\t${record.operationId}\t${record.sha256}\t${record.version}\t${record.state.name}|${record.createdAtEpochMs}\n")
        FileChannel.open(journal.toPath(), java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
    }

    private fun atomicReplace(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, ".tmp.${UUID.randomUUID()}")
        try {
            FileChannel.open(temp.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { channel ->
                var buffer = java.nio.ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            var moved = false
            var attempt = 0
            while (!moved) {
                try {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    moved = true
                } catch (unsupported: AtomicMoveNotSupportedException) {
                    if (!temp.renameTo(target)) throw unsupported
                    moved = true
                } catch (denied: AccessDeniedException) {
                    attempt++
                    if (attempt >= 5) throw denied
                    Thread.sleep(20L * attempt)
                }
            }
        } finally { Files.deleteIfExists(temp.toPath()) }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
