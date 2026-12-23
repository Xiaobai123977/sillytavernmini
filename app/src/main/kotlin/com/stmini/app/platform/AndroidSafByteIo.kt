package com.stmini.app.platform

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import com.stmini.core.model.BoundedByteSource
import com.stmini.core.model.ByteSink
import com.stmini.core.model.ByteSource
import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CharacterFacade
import com.stmini.core.model.CharacterId
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.PresetKind
import com.stmini.core.model.ResourceFacade
import com.stmini.core.model.WorldbookId
import com.stmini.core.model.PresetId
import com.stmini.core.model.QuickReplySetId
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SafIoException(val code: String, message: String) : Exception(message)

class SafByteSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
 ) : BoundedByteSource {
    var displayName: String = "imported_asset.bin"
        private set

    suspend fun prepareDisplayName(): String = withContext(Dispatchers.IO) {
        displayName = sanitizeSafDisplayName(queryName())
        displayName
    }

    suspend fun readNamed(): Pair<ByteArray, String> {
        prepareDisplayName()
        return readAll() to displayName
    }

    override suspend fun readUpTo(maxBytes: Long): ByteArray? = withContext(Dispatchers.IO) {
        require(maxBytes >= 0)
        try {
            resolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                if (descriptor.length >= 0 && descriptor.length > maxBytes) return@withContext null
            }
            val input = resolver.openInputStream(uri) ?: throw SafIoException("saf_open_failed", "Selected file could not be opened")
            input.use { stream ->
                if (maxBytes == 0L) return@withContext if (stream.read() < 0) ByteArray(0) else null
                val chunks = ArrayList<ByteArray>()
                var total = 0L
                while (true) {
                    val buffer = ByteArray(minOf(64L * 1024L, maxBytes - total).toInt())
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    if (count.toLong() > maxBytes - total) return@withContext null
                    chunks += buffer.copyOf(count)
                    total += count
                    if (total == maxBytes && stream.read() >= 0) return@withContext null
                }
                ByteArray(total.toInt()).also { result -> var offset = 0; chunks.forEach { chunk -> chunk.copyInto(result, offset); offset += chunk.size } }
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Error) { throw e }
    }

    override suspend fun readAll(): ByteArray = withContext(Dispatchers.IO) {
        displayName = sanitizeSafDisplayName(queryName())
        try {
            try {
                resolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                    if (descriptor.length >= 0 && descriptor.length > maxBytes) {
                        throw SafIoException("file_too_large", "Selected file exceeds the supported size")
                    }
                }
            } catch (_: FileNotFoundException) {
                throw SafIoException("saf_open_failed", "Selected file could not be opened")
            }
            val input = try {
                resolver.openInputStream(uri)
            } catch (_: FileNotFoundException) {
                throw SafIoException("saf_open_failed", "Selected file could not be opened")
            } ?: throw SafIoException("saf_open_failed", "Selected file could not be opened")
            input.use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count.toLong()
                    if (total > maxBytes) throw SafIoException("file_too_large", "Selected file exceeds the supported size")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        } catch (e: SafIoException) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: FileNotFoundException) {
            throw SafIoException("saf_open_failed", "Selected file could not be opened")
        } catch (e: IOException) {
            throw SafIoException("saf_io_failed", e.message ?: "Selected file could not be read")
        }
    }

    private fun queryName(): String? = querySafDisplayName {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor: Cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 128L * 1024 * 1024
    }
}

internal fun querySafDisplayName(query: () -> String?): String? = try {
    query()
} catch (e: CancellationException) {
    throw e
} catch (e: SecurityException) {
    throw e
} catch (_: Exception) {
    null
}

fun sanitizeSafDisplayName(value: String?): String {
    val raw = value.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        .replace("..", "")
        .filter { it.isLetterOrDigit() || it in "._- " }
        .trim()
    if (raw.isBlank()) return "imported_asset.bin"
    val dot = raw.lastIndexOf('.')
    return if (dot > 0) raw.substring(0, dot) + raw.substring(dot).lowercase() else raw
}

class SafByteSink(
    private val context: Context,
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val maxBytes: Long = SafByteSource.DEFAULT_MAX_BYTES,
) : ByteSink {
    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        if (bytes.size.toLong() > maxBytes) throw SafIoException("file_too_large", "Export exceeds the supported size")
        val directory = File(context.filesDir, "tmp_export")
        if (!directory.exists() && !directory.mkdirs()) {
            throw SafIoException("saf_io_failed", "Temporary export could not be prepared")
        }
        val temp = File(directory, "${java.util.UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            if (temp.length() != bytes.size.toLong()) {
                throw SafIoException("saf_io_failed", "Temporary export size validation failed")
            }
            val output = try {
                resolver.openOutputStream(uri, "w")
            } catch (_: FileNotFoundException) {
                throw SafIoException("saf_open_failed", "Export destination could not be opened")
            } ?: throw SafIoException("saf_open_failed", "Export destination could not be opened")
            output.use { stream ->
                FileInputStreamCompat(temp).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        stream.write(buffer, 0, count)
                    }
                }
                stream.flush()
            }
        } catch (e: SafIoException) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: FileNotFoundException) {
            throw SafIoException("saf_open_failed", "Export destination could not be opened")
        } catch (e: IOException) {
            throw SafIoException("saf_io_failed", e.message ?: "Export destination may be incomplete. Please retry")
        } finally {
            temp.delete()
        }
    }
}

private class FileInputStreamCompat(file: File) : java.io.FileInputStream(file)

/** App-layer boundary for all Character and supported JSON SAF transfers. */
class SafAssetTransferCoordinator(
    private val characterFacade: CharacterFacade? = null,
    private val resourceFacade: ResourceFacade? = null,
    private val context: Context? = null,
) {
    suspend fun <T> transfer(block: suspend () -> DomainResult<T>): DomainResult<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (e: SafIoException) {
        when (e.code) {
            "file_too_large" -> DomainResult.Err(DomainError.Validation("file_too_large", e.message ?: "File exceeds the 128 MiB limit"))
            "saf_open_failed" -> DomainResult.Err(DomainError.Validation("saf_open_failed", e.message ?: "Selected document could not be opened"))
            else -> DomainResult.Err(DomainError.Validation("saf_io_failed", e.message ?: "Document transfer failed"))
        }
    } catch (e: SecurityException) {
        DomainResult.Err(DomainError.AuthOrConfig("saf_permission_denied", "Document permission expired. Select the file again"))
    } catch (_: IOException) {
        DomainResult.Err(DomainError.Validation("saf_io_failed", "Document transfer failed. The SAF destination may be incomplete, please retry"))
    }

    suspend fun importCard(uri: Uri): DomainResult<com.stmini.core.model.CardImportResult> = transfer {
        val platform = context ?: return@transfer missingContext()
        val facade = characterFacade ?: return@transfer missingFacade()
        val source = SafByteSource(platform.contentResolver, uri)
        val name = source.prepareDisplayName()
        facade.importCard(source, name)
    }

    suspend fun exportCard(id: CharacterId, format: CardContainerFormat, uri: Uri): DomainResult<Unit> = transfer {
        val platform = context ?: return@transfer missingContext()
        val facade = characterFacade ?: return@transfer missingFacade()
        facade.exportCard(id, format, SafByteSink(platform, platform.contentResolver, uri))
    }

    suspend fun importWorldbook(uri: Uri, nameHint: String? = null): DomainResult<com.stmini.core.model.WorldbookDetail> = transfer {
        val raw = readJson(uri) ?: return@transfer missingContext()
        val facade = resourceFacade ?: return@transfer missingFacade()
        facade.importWorldbook(raw, nameHint)
    }

    suspend fun exportWorldbook(id: WorldbookId, uri: Uri): DomainResult<Unit> = transfer {
        val facade = resourceFacade ?: return@transfer missingFacade()
        exportJson(facade.exportWorldbook(id), uri)
    }

    suspend fun importPreset(uri: Uri, kind: PresetKind): DomainResult<com.stmini.core.model.PresetDetail> = transfer {
        val raw = readJson(uri) ?: return@transfer missingContext()
        val facade = resourceFacade ?: return@transfer missingFacade()
        facade.importPreset(raw, kind)
    }

    suspend fun exportPreset(id: PresetId, uri: Uri): DomainResult<Unit> = transfer {
        val facade = resourceFacade ?: return@transfer missingFacade()
        exportJson(facade.exportPreset(id), uri)
    }

    suspend fun importQuickReplySet(uri: Uri): DomainResult<com.stmini.core.model.QuickReplySetDetail> = transfer {
        val raw = readJson(uri) ?: return@transfer missingContext()
        val facade = resourceFacade ?: return@transfer missingFacade()
        facade.importQuickReplySet(raw)
    }

    suspend fun exportQuickReplySet(id: QuickReplySetId, uri: Uri): DomainResult<Unit> = transfer {
        val facade = resourceFacade ?: return@transfer missingFacade()
        exportJson(facade.exportQuickReplySet(id), uri)
    }

    private suspend fun readJson(uri: Uri): String? {
        val platform = context ?: return null
        return SafByteSource(platform.contentResolver, uri).readAll().decodeToString()
    }

    private suspend fun writeJson(uri: Uri, value: String): Boolean {
        val platform = context ?: return false
        SafByteSink(platform, platform.contentResolver, uri).write(value.toByteArray())
        return true
    }

    private suspend fun exportJson(result: DomainResult<String>, uri: Uri): DomainResult<Unit> = when (result) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> {
            if (!writeJson(uri, result.value)) missingContext() else DomainResult.Ok(Unit)
        }
    }

    private fun missingContext(): DomainResult<Nothing> = DomainResult.Err(DomainError.Validation("saf_context_unavailable", "SAF transfer context is unavailable"))
    private fun missingFacade(): DomainResult<Nothing> = DomainResult.Err(DomainError.Validation("saf_facade_unavailable", "SAF transfer facade is unavailable"))
}
