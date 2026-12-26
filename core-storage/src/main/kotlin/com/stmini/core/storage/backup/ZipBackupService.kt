package com.stmini.core.storage.backup

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Streaming hybrid-compression lossless full backup & restore service (BASS-inspired).
 * - Text/JSON/JSONL entries use DEFLATE (level 6).
 * - Pre-compressed binary media entries use STORED (noCompress) with sha256 content dedup.
 * - Fixed 64 KiB streaming buffer avoids whole-archive RAM buffering.
 * - Restore validates the entire archive in a staging directory before performing a single
 *   atomic RecoverableBlobStore.commitStreamingBatch index switch.
 */
class ZipBackupService(
    private val blobStore: RecoverableBlobStore,
    private val stagingRoot: File,
    private val configFiles: Map<String, File> = emptyMap(),
    private val exportSecrets: (suspend () -> Map<String, String>)? = null,
    private val importSecrets: (suspend (Map<String, String>, Boolean) -> Unit)? = null,
    private val onRestored: (suspend () -> Unit)? = null,
    private val clock: Clock = object : Clock { override fun nowEpochMs() = System.currentTimeMillis() },
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun export(output: OutputStream, options: BackupExportOptions = BackupExportOptions()): DomainResult<BackupReport> =
        withContext(Dispatchers.IO) {
            try {
                val keys = blobStore.listKeys().sorted()
                val manifestEntries = mutableListOf<JsonObject>()
                val blobDedup = linkedMapOf<String, String>() // sha256 -> archivePath
                val blobMeta = linkedMapOf<String, Pair<Long, String>>() // archivePath -> (size, sha256)
                val exportedConfigs = mutableListOf<String>()
                val warnings = mutableListOf<String>()
                var includedSecrets = false

                ZipOutputStream(BufferedOutputStream(output, BUFFER_SIZE)).use { zos ->
                    zos.setLevel(6)
                    for (key in keys) {
                        val binary = isBinaryBlob(key)
                        if (binary) {
                            val stats = scanBlobStats(key) ?: continue
                            val existingPath = blobDedup[stats.sha256]
                            val archivePath = if (existingPath != null) {
                                existingPath
                            } else {
                                val path = "blobs/${stats.sha256.take(16)}_${safeFileName(key)}"
                                blobDedup[stats.sha256] = path
                                blobMeta[path] = stats.size to stats.sha256
                                val entry = ZipEntry(path).apply {
                                    method = ZipEntry.STORED
                                    size = stats.size
                                    compressedSize = stats.size
                                    crc = stats.crc32
                                }
                                zos.putNextEntry(entry)
                                blobStore.openInputStream(key)?.use { streamCopy(it, zos) }
                                zos.closeEntry()
                                path
                            }
                            manifestEntries += buildJsonObject {
                                put("key", key)
                                put("path", archivePath)
                                put("size", stats.size)
                                put("sha256", stats.sha256)
                                put("stored", true)
                            }
                        } else {
                            val archivePath = archivePathForTextKey(key)
                            val entry = ZipEntry(archivePath).apply { method = ZipEntry.DEFLATED }
                            zos.putNextEntry(entry)
                            val stats = blobStore.openInputStream(key)?.use { copyAndHash(it, zos) } ?: StreamStats(0L, 0L, sha256Empty())
                            zos.closeEntry()
                            manifestEntries += buildJsonObject {
                                put("key", key)
                                put("path", archivePath)
                                put("size", stats.size)
                                put("sha256", stats.sha256)
                                put("stored", false)
                            }
                        }
                    }

                    val configManifest = mutableListOf<JsonObject>()
                    for ((name, file) in configFiles.entries.sortedBy { it.key }) {
                        if (!file.isFile) continue
                        val archivePath = "config/${safeFileName(name)}"
                        zos.putNextEntry(ZipEntry(archivePath).apply { method = ZipEntry.DEFLATED })
                        val stats = FileInputStream(file).use { copyAndHash(it, zos) }
                        zos.closeEntry()
                        exportedConfigs += name
                        configManifest += buildJsonObject {
                            put("name", name)
                            put("path", archivePath)
                            put("size", stats.size)
                            put("sha256", stats.sha256)
                        }
                    }

                    var secretsEntry: JsonObject? = null
                    if (options.includeSecrets) {
                        val secretsMap = exportSecrets?.invoke().orEmpty()
                        if (secretsMap.isNotEmpty()) {
                            val bytes = JsonObject(secretsMap.mapValues { JsonPrimitive(it.value) }).toString().toByteArray(Charsets.UTF_8)
                            val path = "config/secrets.json"
                            zos.putNextEntry(ZipEntry(path).apply { method = ZipEntry.DEFLATED })
                            zos.write(bytes)
                            zos.closeEntry()
                            includedSecrets = true
                            secretsEntry = buildJsonObject {
                                put("path", path)
                                put("size", bytes.size.toLong())
                                put("sha256", sha256(bytes))
                            }
                        } else {
                            warnings += "No API keys found to export."
                        }
                    } else {
                        warnings += "API keys were excluded (includeSecrets=false)."
                    }

                    val manifest = buildJsonObject {
                        put("kind", BACKUP_KIND)
                        put("version", BACKUP_VERSION)
                        put("exportedAtEpochMs", clock.nowEpochMs())
                        put("includeSecrets", includedSecrets)
                        put("entries", JsonArray(manifestEntries))
                        put("blobs", JsonArray(blobMeta.map { (path, info) ->
                            buildJsonObject { put("path", path); put("size", info.first); put("sha256", info.second) }
                        }))
                        put("configs", JsonArray(configManifest))
                        if (secretsEntry != null) put("secrets", secretsEntry)
                    }.toString().toByteArray(Charsets.UTF_8)

                    zos.putNextEntry(ZipEntry(MANIFEST_NAME).apply { method = ZipEntry.DEFLATED })
                    zos.write(manifest)
                    zos.closeEntry()
                    zos.finish()
                }

                DomainResult.Ok(
                    BackupReport(
                        restoredKeys = keys.size,
                        skippedKeys = 0,
                        blobsCount = blobDedup.size,
                        restoredConfigs = exportedConfigs,
                        includedSecrets = includedSecrets,
                        warnings = warnings,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DomainResult.Err(DomainError.IntegrityFailed("backup_export_failed", failure.message ?: "Backup export failed"))
            }
        }

    suspend fun restore(input: InputStream, mode: BackupRestoreMode): DomainResult<BackupReport> =
        withContext(Dispatchers.IO) {
            stagingRoot.mkdirs()
            val stageDir = File(stagingRoot, "backup-stage-${UUID.randomUUID()}")
            stageDir.mkdirs()
            try {
                // Stage 1: Stream-extract and verify entire archive before touching live storage
                val stagedFiles = linkedMapOf<String, Pair<File, String>>() // entryPath -> (stagedFile, sha256)
                var entryCount = 0
                ZipInputStream(BufferedInputStream(input, BUFFER_SIZE)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) {
                            zis.closeEntry()
                            continue
                        }
                        if (++entryCount > MAX_ENTRIES) {
                            return@withContext DomainResult.Err(DomainError.Validation("backup_too_many_entries", "Backup exceeds $MAX_ENTRIES entries"))
                        }
                        val normalized = validateZipEntryPath(entry.name)
                            ?: return@withContext DomainResult.Err(DomainError.Validation("backup_invalid_path", "Unsafe backup entry path: ${entry.name}"))
                        val outFile = File(stageDir, "entry_${entryCount}.bin")
                        val stats = FileOutputStream(outFile).use { copyAndHash(zis, it) }
                        zis.closeEntry()
                        stagedFiles[normalized] = outFile to stats.sha256
                    }
                }

                val manifestStaged = stagedFiles[MANIFEST_NAME]?.first
                    ?: return@withContext DomainResult.Err(DomainError.Validation("backup_missing_manifest", "Backup archive is missing $MANIFEST_NAME"))
                val manifest = runCatching { json.parseToJsonElement(manifestStaged.readText(Charsets.UTF_8)).jsonObject }
                    .getOrElse { return@withContext DomainResult.Err(DomainError.Validation("backup_invalid_manifest", "Invalid manifest.json: ${it.message}")) }
                if (manifest["kind"]?.jsonPrimitive?.contentOrNull != BACKUP_KIND) {
                    return@withContext DomainResult.Err(DomainError.Validation("backup_unsupported_kind", "Unsupported backup kind"))
                }
                if (manifest["version"]?.jsonPrimitive?.intOrNull != BACKUP_VERSION) {
                    return@withContext DomainResult.Err(DomainError.Validation("backup_unsupported_version", "Unsupported backup version"))
                }

                val entriesArray = manifest["entries"]?.jsonArray
                    ?: return@withContext DomainResult.Err(DomainError.Validation("backup_invalid_manifest", "Manifest missing entries array"))
                val verifiedStoreEntries = mutableListOf<Pair<String, File>>()
                val referencedBlobs = linkedSetOf<String>()
                for (el in entriesArray) {
                    val obj = el as? JsonObject ?: return@withContext DomainResult.Err(DomainError.Validation("backup_invalid_manifest", "Invalid entry item"))
                    val key = obj["key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: return@withContext DomainResult.Err(DomainError.Validation("backup_invalid_manifest", "Entry missing key"))
                    val path = obj["path"]?.jsonPrimitive?.contentOrNull
                        ?: return@withContext DomainResult.Err(DomainError.Validation("backup_invalid_manifest", "Entry missing path"))
                    val expectedSha = obj["sha256"]?.jsonPrimitive?.contentOrNull
                        ?: return@withContext DomainResult.Err(DomainError.Validation("backup_invalid_manifest", "Entry missing sha256"))
                    val staged = stagedFiles[path]
                        ?: return@withContext DomainResult.Err(DomainError.Validation("backup_missing_entry", "Referenced backup file missing: $path"))
                    if (staged.second != expectedSha) {
                        return@withContext DomainResult.Err(DomainError.IntegrityFailed("backup_checksum_mismatch", "Checksum mismatch for $path"))
                    }
                    if (obj["stored"]?.jsonPrimitive?.booleanOrNull == true) referencedBlobs += path
                    verifiedStoreEntries += key to staged.first
                }

                val verifiedConfigs = mutableListOf<Pair<String, File>>()
                for (el in manifest["configs"]?.jsonArray.orEmpty()) {
                    val obj = el as? JsonObject ?: continue
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: continue
                    val path = obj["path"]?.jsonPrimitive?.contentOrNull ?: continue
                    val expectedSha = obj["sha256"]?.jsonPrimitive?.contentOrNull ?: continue
                    val staged = stagedFiles[path]
                        ?: return@withContext DomainResult.Err(DomainError.Validation("backup_missing_config", "Referenced config missing: $path"))
                    if (staged.second != expectedSha) {
                        return@withContext DomainResult.Err(DomainError.IntegrityFailed("backup_checksum_mismatch", "Checksum mismatch for $path"))
                    }
                    if (name in configFiles) verifiedConfigs += name to staged.first
                }

                var parsedSecrets: Map<String, String>? = null
                val secretsMeta = manifest["secrets"] as? JsonObject
                if (secretsMeta != null) {
                    val path = secretsMeta["path"]?.jsonPrimitive?.contentOrNull
                    val expectedSha = secretsMeta["sha256"]?.jsonPrimitive?.contentOrNull
                    val staged = path?.let(stagedFiles::get)
                        ?: return@withContext DomainResult.Err(DomainError.Validation("backup_missing_secrets", "Referenced secrets.json missing"))
                    if (expectedSha != null && staged.second != expectedSha) {
                        return@withContext DomainResult.Err(DomainError.IntegrityFailed("backup_checksum_mismatch", "Checksum mismatch for secrets.json"))
                    }
                    val obj = runCatching { json.parseToJsonElement(staged.first.readText(Charsets.UTF_8)).jsonObject }
                        .getOrElse { return@withContext DomainResult.Err(DomainError.Validation("backup_invalid_secrets", "Invalid secrets.json: ${it.message}")) }
                    parsedSecrets = obj.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }.toMap()
                }

                // Stage 2: Single atomic blobStore commit + rollback-protected config writes
                val existingKeys = blobStore.listKeys()
                val puts = mutableListOf<Pair<String, File>>()
                var skipped = 0
                val incomingKeys = linkedSetOf<String>()
                for ((key, file) in verifiedStoreEntries) {
                    incomingKeys += key
                    if (mode == BackupRestoreMode.MERGE && key in existingKeys) {
                        skipped++
                    } else {
                        puts += key to file
                    }
                }
                val deletes = if (mode == BackupRestoreMode.OVERWRITE) existingKeys - incomingKeys else emptySet()
                blobStore.commitStreamingBatch(puts, deletes)

                // Restore external config files with in-memory rollback if any write fails
                val previousConfigs = linkedMapOf<File, ByteArray?>()
                val restoredConfigNames = mutableListOf<String>()
                try {
                    for ((name, stagedFile) in verifiedConfigs) {
                        val target = configFiles[name] ?: continue
                        if (mode == BackupRestoreMode.MERGE && target.isFile) continue
                        previousConfigs[target] = target.takeIf(File::isFile)?.readBytes()
                        writeFileAtomic(stagedFile, target)
                        restoredConfigNames += name
                    }
                    if (parsedSecrets != null && importSecrets != null) {
                        importSecrets.invoke(parsedSecrets, mode == BackupRestoreMode.OVERWRITE)
                    }
                } catch (failure: Exception) {
                    previousConfigs.forEach { (target, oldBytes) ->
                        runCatching {
                            if (oldBytes == null) Files.deleteIfExists(target.toPath())
                            else writeBytesAtomic(oldBytes, target)
                        }
                    }
                    throw failure
                }

                onRestored?.invoke()

                val warnings = mutableListOf<String>()
                if (parsedSecrets == null) warnings += "Backup did not include API keys."
                DomainResult.Ok(
                    BackupReport(
                        restoredKeys = puts.size,
                        skippedKeys = skipped,
                        blobsCount = referencedBlobs.size,
                        restoredConfigs = restoredConfigNames,
                        includedSecrets = parsedSecrets != null,
                        warnings = warnings,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DomainResult.Err(DomainError.IntegrityFailed("backup_restore_failed", failure.message ?: "Backup restore failed"))
            } finally {
                runCatching { stageDir.deleteRecursively() }
            }
        }

    private fun isBinaryBlob(key: String): Boolean {
        if (key.startsWith("media_att:") || key.startsWith(CHAT_BG_KEY_PREFIX) || key.startsWith(CHAR_SPRITE_KEY_PREFIX) || key.startsWith(AUDIO_TRACK_KEY_PREFIX)) return true
        val head = ByteArray(8)
        val n = blobStore.openInputStream(key)?.use { it.read(head) } ?: return false
        if (n < 4) return false
        // PNG, JPEG, GIF, ZIP, PDF, WebP
        return (head[0] == 0x89.toByte() && head[1] == 0x50.toByte() && head[2] == 0x4E.toByte() && head[3] == 0x47.toByte()) ||
            (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()) ||
            (head[0] == 0x47.toByte() && head[1] == 0x49.toByte() && head[2] == 0x46.toByte()) ||
            (head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() && head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) ||
            (head[0] == 0x25.toByte() && head[1] == 0x50.toByte() && head[2] == 0x44.toByte() && head[3] == 0x46.toByte()) ||
            (head[0] == 0x52.toByte() && head[1] == 0x49.toByte() && head[2] == 0x46.toByte() && head[3] == 0x46.toByte())
    }

    private data class StreamStats(val size: Long, val crc32: Long, val sha256: String)

    private fun scanBlobStats(key: String): StreamStats? = blobStore.openInputStream(key)?.use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
            crc.update(buf, 0, read)
            total += read
        }
        StreamStats(total, crc.value, digest.digest().joinToString("") { "%02x".format(it) })
    }

    private fun copyAndHash(input: InputStream, output: OutputStream): StreamStats {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
            digest.update(buf, 0, read)
            total += read
        }
        return StreamStats(total, 0L, digest.digest().joinToString("") { "%02x".format(it) })
    }

    private fun streamCopy(input: InputStream, output: OutputStream) {
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
        }
    }

    private fun writeFileAtomic(source: File, target: File) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp.${UUID.randomUUID()}")
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(temp).use { output ->
                    streamCopy(input, output)
                    output.fd.sync()
                }
            }
            moveAtomic(temp, target)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun writeBytesAtomic(bytes: ByteArray, target: File) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp.${UUID.randomUUID()}")
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            moveAtomic(temp, target)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun moveAtomic(temp: File, target: File) {
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun archivePathForTextKey(key: String): String {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray(Charsets.UTF_8))
        return when {
            key.startsWith("chat:") || key.startsWith("chats/") -> "chats/id_$encoded.jsonl"
            key.startsWith("imagegen-") -> "imagegen/id_$encoded.json"
            key.startsWith("memory") -> "memory/id_$encoded.json"
            key.startsWith("variable-") || key.startsWith("extension-") -> "runtime/id_$encoded.json"
            // runtime.state.extension-documents carries all XiaobaiX runtime documents
            // (scheduled tasks / message templates / script trees) and must stay lossless.
            key.startsWith("runtime.state.") -> "runtime/id_$encoded.json"
            else -> "data/id_$encoded.json"
        }
    }

    private fun safeFileName(raw: String): String {
        val cleaned = raw.replace('\\', '/').substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
        return cleaned.ifEmpty { "blob" }.takeLast(120)
    }

    private fun validateZipEntryPath(raw: String): String? {
        if (raw.isBlank() || raw.startsWith("/") || raw.startsWith("\\") || ':' in raw) return null
        val parts = raw.replace('\\', '/').split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return parts.joinToString("/")
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun sha256Empty(): String = sha256(ByteArray(0))

    companion object {
        const val BACKUP_KIND = "stmini.backup"
        const val BACKUP_VERSION = 1
        const val MANIFEST_NAME = "manifest.json"

        /** Batch 8B (P2-04): appearance config JSON document and chat background image blob keys. */
        const val APPEARANCE_CONFIG_KEY = "appearance_config"
        const val CHAT_BG_KEY_PREFIX = "chat_bg:"

        fun isAppearanceKey(key: String): Boolean =
            key == APPEARANCE_CONFIG_KEY || key.startsWith(CHAT_BG_KEY_PREFIX)

        /** Batch 9A (P2-06): expression sprites and BGM/ambient audio tracks + their config JSON keys. */
        const val EXPRESSIONS_CONFIG_KEY = "expressions_config"
        const val AUDIO_PLAYER_CONFIG_KEY = "audio_player_config"
        const val CHAR_SPRITE_KEY_PREFIX = "char_sprite:"
        const val AUDIO_TRACK_KEY_PREFIX = "audio_track:"

        fun isExpressionAudioKey(key: String): Boolean =
            key == EXPRESSIONS_CONFIG_KEY || key == AUDIO_PLAYER_CONFIG_KEY ||
                key.startsWith(CHAR_SPRITE_KEY_PREFIX) || key.startsWith(AUDIO_TRACK_KEY_PREFIX)

        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_ENTRIES = 10_000
    }
}
