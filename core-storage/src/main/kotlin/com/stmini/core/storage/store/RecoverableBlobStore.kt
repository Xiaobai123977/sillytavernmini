package com.stmini.core.storage.store

import com.stmini.core.model.BlobCommitState
import com.stmini.core.model.BlobOperationRecord
import com.stmini.core.model.ByteSink
import com.stmini.core.model.ByteSource
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainError
import com.stmini.core.model.RecoverySummary
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BlobStoreIntegrityException(val domainError: DomainError.IntegrityFailed) : IllegalStateException(domainError.message)

data class BlobBatchOperation(val key: String, val bytes: ByteArray?) {
    init { require(key.isNotBlank()) }
    companion object {
        fun put(key: String, bytes: ByteArray) = BlobBatchOperation(key, bytes)
        fun delete(key: String) = BlobBatchOperation(key, null)
    }
}

/** Durable blob files are immutable. Replacing the index is the sole commit point. */
class RecoverableBlobStore(private val directory: File, private val clock: Clock) {
    private val state = directory.canonicalFile.absolutePath.let { path -> directoryStates.computeIfAbsent(path) { DirectoryState() } }
    private val lock get() = state.lock
    private val indexFile = File(directory, "index")

    init {
        directory.mkdirs()
        require(directory.isDirectory)
    }

    fun commitBatch(ops: List<BlobBatchOperation>): List<BlobOperationRecord> = synchronized(lock) {
        if (ops.isEmpty()) return@synchronized emptyList()
        val current = loadIndex()
        val latest = LinkedHashMap<String, BlobBatchOperation>()
        ops.forEach { latest[it.key] = it }
        val operationId = UUID.randomUUID().toString()
        val updated = current.toMutableMap()
        val created = mutableListOf<String>()
        val results = mutableListOf<BlobOperationRecord>()
        try {
            latest.values.forEach { operation ->
                val version = (current[operation.key]?.second ?: 0L) + 1L
                val name = operation.bytes?.let { "${UUID.randomUUID()}.blob" } ?: ""
                operation.bytes?.let { bytes ->
                    writeAtomic(File(directory, name), bytes)
                    created += name
                }
                if (name.isEmpty()) updated.remove(operation.key) else updated[operation.key] = name to version
                val digest = operation.bytes?.let(::sha256).orEmpty()
                results += BlobOperationRecord(operationId, digest, version, BlobCommitState.COMMITTED, clock.nowEpochMs())
            }
            writeIndex(updated)
        } catch (failure: Throwable) {
            created.forEach { runCatching { Files.deleteIfExists(File(directory, it).toPath()) } }
            throw failure
        }
        state.pointers = LinkedHashMap(updated)
        current.values.map { it.first }.filter { it.isNotEmpty() && updated.values.none { value -> value.first == it } }.distinct()
            .forEach { old -> runCatching { Files.deleteIfExists(File(directory, old).toPath()) } }
        results
    }

    fun put(key: String, bytes: ByteArray): BlobOperationRecord = commitBatch(listOf(BlobBatchOperation.put(key, bytes))).single()
    fun remove(key: String) { commitBatch(listOf(BlobBatchOperation.delete(key))) }

    fun read(key: String): ByteArray? = synchronized(lock) {
        val pointer = loadIndex()[key] ?: return@synchronized null
        val blob = File(directory, pointer.first)
        if (!blob.isFile) integrity("Missing blob for $key")
        blob.readBytes()
    }


    fun listKeys(): Set<String> = synchronized(lock) { loadIndex().keys.toSet() }

    fun openInputStream(key: String): InputStream? = synchronized(lock) {
        val pointer = loadIndex()[key] ?: return@synchronized null
        val blob = File(directory, pointer.first)
        if (!blob.isFile) integrity("Missing blob for $key")
        FileInputStream(blob)
    }

    fun blobSize(key: String): Long? = synchronized(lock) {
        val pointer = loadIndex()[key] ?: return@synchronized null
        val blob = File(directory, pointer.first)
        if (!blob.isFile) integrity("Missing blob for $key")
        blob.length()
    }

    /** Atomically commits staged files and deletes in one single index replacement without loading payloads into RAM. */
    fun commitStreamingBatch(puts: List<Pair<String, File>>, deletes: Set<String>): Unit = synchronized(lock) {
        if (puts.isEmpty() && deletes.isEmpty()) return@synchronized
        val current = loadIndex()
        val updated = LinkedHashMap(current)
        val created = mutableListOf<String>()
        try {
            for (key in deletes) {
                require(key.isNotBlank())
                updated.remove(key)
            }
            for ((key, sourceFile) in puts) {
                require(key.isNotBlank())
                val version = (current[key]?.second ?: 0L) + 1L
                val name = "${UUID.randomUUID()}.blob"
                copyAtomic(sourceFile, File(directory, name))
                created += name
                updated[key] = name to version
            }
            writeIndex(updated)
        } catch (failure: Throwable) {
            created.forEach { runCatching { Files.deleteIfExists(File(directory, it).toPath()) } }
            throw failure
        }
        state.pointers = LinkedHashMap(updated)
        current.values.map { it.first }
            .filter { it.isNotEmpty() && updated.values.none { value -> value.first == it } }
            .distinct()
            .forEach { old -> runCatching { Files.deleteIfExists(File(directory, old).toPath()) } }
    }

    suspend fun write(key: String, source: ByteSource): BlobOperationRecord = put(key, source.readAll())
    suspend fun read(key: String, sink: ByteSink): Boolean {
        val bytes = read(key) ?: return false
        sink.write(bytes)
        return true
    }

    fun recoverOnStartup(): RecoverySummary = synchronized(lock) {
        if (state.recovered) return@synchronized RecoverySummary(0, 0, 0)
        directory.listFiles()?.filter { it.name.startsWith(".tmp.") }?.forEach { Files.deleteIfExists(it.toPath()) }
        val loaded = readIndexFile()
        val legacyIndex = File(directory, "index.tsv")
        if (!indexFile.exists() && legacyIndex.isFile) {
            writeIndex(loaded)
            Files.deleteIfExists(legacyIndex.toPath())
        }
        Files.deleteIfExists(File(directory, "journal.tsv").toPath())
        val referenced = loaded.values.map { it.first }.toSet()
        var removed = 0
        directory.listFiles { file -> file.name.endsWith(".blob") }?.filter { it.name !in referenced }?.forEach {
            Files.deleteIfExists(it.toPath())
            removed++
        }
        state.pointers = loaded
        state.pointers = loaded
        state.recovered = true
        RecoverySummary(0, removed, 0)
    }

    private fun loadIndex(): LinkedHashMap<String, Pair<String, Long>> = state.pointers ?: readIndexFile().also { state.pointers = it }

    private fun readIndexFile(): LinkedHashMap<String, Pair<String, Long>> {
        val source = if (indexFile.isFile) indexFile else File(directory, "index.tsv")
        if (!source.isFile) return linkedMapOf()
        val result = linkedMapOf<String, Pair<String, Long>>()
        if (source.name == "index.tsv") {
            source.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }.forEach { line ->
                val parts = line.split('|')
                if (parts.size != 5 || parts[0] != "I1") integrity("Corrupted legacy index record")
                val payload = parts.take(4).joinToString("|")
                if (sha256(payload.toByteArray()) != parts[4]) integrity("Legacy index checksum failure")
                val key = decode(parts[1])
                val file = decode(parts[2])
                require(file.isEmpty() || file.matches(Regex("[A-Za-z0-9-]+\\.blob"))) { "Unsafe blob filename" }
                val version = parts[3].toLongOrNull() ?: integrity("Invalid legacy index version")
                if (key != "__recoverable_blob_store_empty_index__" && result.put(key, file to version) != null) integrity("Duplicate index key $key")
            }
            return result
        }
        indexFile.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }.forEach { line ->
            val parts = line.split('|')
            if (parts.size != 3) integrity("Corrupted index record")
            val key = decode(parts[0])
            val file = decode(parts[1])
            require(file.isEmpty() || file.matches(Regex("[A-Za-z0-9-]+\\.blob"))) { "Unsafe blob filename" }
            val version = parts[2].toLongOrNull() ?: integrity("Invalid index version")
            if (result.put(key, file to version) != null) integrity("Duplicate index key $key")
        }
        return result
    }

    private fun writeIndex(entries: Map<String, Pair<String, Long>>) {
        val text = entries.entries.joinToString(separator = "", postfix = "") { (key, value) ->
            "${encode(key)}|${encode(value.first)}|${value.second}\n"
        }
        writeAtomic(indexFile, text.toByteArray(Charsets.UTF_8))
    }

    private fun copyAtomic(source: File, target: File) {
        val temp = File(directory, ".tmp.${UUID.randomUUID()}")
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            syncDirectory()
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val temp = File(directory, ".tmp.${UUID.randomUUID()}")
        try {
            FileChannel.open(temp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            syncDirectory()
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun syncDirectory() {
        try { FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        catch (_: AccessDeniedException) { }
        catch (_: IOException) { }
        catch (_: UnsupportedOperationException) { }
    }

    private fun sha256(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun encode(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
    private fun decode(value: String): String = runCatching { String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8) }
        .getOrElse { integrity("Invalid durable record encoding") }
    private fun integrity(message: String): Nothing = throw BlobStoreIntegrityException(DomainError.IntegrityFailed("storage_integrity", message))

    private companion object {
        val directoryStates = ConcurrentHashMap<String, DirectoryState>()
    }
    private class DirectoryState {
        val lock = Any()
        var pointers: LinkedHashMap<String, Pair<String, Long>>? = null
        var recovered: Boolean = false
    }
}
