package com.stmini.app.platform

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import com.stmini.core.model.ByteSink
import com.stmini.core.model.ByteSource
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SafIoException(val code: String, message: String) : Exception(message)

class SafByteSource(private val resolver: ContentResolver, private val uri: Uri, private val maxBytes: Long = DEFAULT_MAX_BYTES) : ByteSource {
    var displayName: String = "imported_asset.bin"
        private set
    suspend fun readNamed(): Pair<ByteArray,String> { val bytes=readAll(); return bytes to displayName }
    override suspend fun readAll(): ByteArray = withContext(Dispatchers.IO) {
        displayName = sanitizeSafDisplayName(queryName())
        try {
            resolver.openAssetFileDescriptor(uri,"r")?.use { descriptor -> if(descriptor.length > maxBytes) throw SafIoException("file_too_large","Selected file exceeds the supported size") }
            val input = resolver.openInputStream(uri) ?: throw SafIoException("saf_open_failed","Selected file could not be opened")
            input.use { stream ->
                val output=java.io.ByteArrayOutputStream(); val buffer=ByteArray(64*1024); var total=0L
                while(true) { val count=stream.read(buffer); if(count<0) break; total += count; if(total>maxBytes) throw SafIoException("file_too_large","Selected file exceeds the supported size"); output.write(buffer,0,count) }
                output.toByteArray()
            }
        } catch (e: SafIoException) { throw e } catch (e: SecurityException) { throw e } catch (_: IOException) { throw SafIoException("saf_io_failed","Selected file could not be read") }
    }
    private fun queryName(): String? = try { resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { c: Cursor -> if(c.moveToFirst()) c.getString(0) else null } } catch (_: Exception) { null }
    companion object { const val DEFAULT_MAX_BYTES=32L*1024*1024 }
}

fun sanitizeSafDisplayName(value: String?): String {
    val raw=value.orEmpty().substringAfterLast('/').substringAfterLast('\\').replace("..","").filter { it.isLetterOrDigit() || it in "._- " }.trim()
    if(raw.isBlank()) return "imported_asset.bin"
    val dot=raw.lastIndexOf('.')
    return if(dot>0) raw.substring(0,dot)+raw.substring(dot).lowercase() else raw
}

class SafByteSink(private val context: Context, private val resolver: ContentResolver, private val uri: Uri, private val maxBytes: Long = SafByteSource.DEFAULT_MAX_BYTES) : ByteSink {
    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        if(bytes.size.toLong()>maxBytes) throw SafIoException("file_too_large","Export exceeds the supported size")
        val directory=File(context.filesDir,"tmp_export"); if(!directory.exists() && !directory.mkdirs()) throw SafIoException("saf_io_failed","Temporary export could not be prepared")
        val temp=File(directory,"${java.util.UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            if(temp.length()!=bytes.size.toLong()) throw SafIoException("saf_io_failed","Temporary export size validation failed")
            val output=resolver.openOutputStream(uri,"w") ?: throw SafIoException("saf_open_failed","Export destination could not be opened")
            output.use { it.write(temp.readBytes()); it.flush() }
        } catch (e: SafIoException) { throw e } catch (e: SecurityException) { throw e } catch (_: IOException) { throw SafIoException("saf_io_failed","Export destination may be incomplete. Please retry") } finally { temp.delete() }
    }
}

class SafAssetTransferCoordinator {
    suspend fun <T> transfer(block: suspend () -> DomainResult<T>): DomainResult<T> = try { block() } catch (e: OutOfMemoryError) { throw e } catch (e: SafIoException) {
        when(e.code) { "file_too_large" -> DomainResult.Err(DomainError.Validation("file_too_large","File exceeds the 32 MiB limit")); "saf_open_failed" -> DomainResult.Err(DomainError.Validation("saf_open_failed","Selected document could not be opened")); else -> DomainResult.Err(DomainError.Validation("saf_io_failed","Document transfer failed. The SAF destination may be incomplete, please retry")) }
    } catch (_: SecurityException) { DomainResult.Err(DomainError.AuthOrConfig("saf_permission_denied","Document permission expired. Select the file again")) }
}
