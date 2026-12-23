package com.stmini.app.platform

import com.stmini.core.model.ModelCatalogCacheStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class FileModelCatalogCacheStore(
    private val file: File,
    private val moveFile: (java.nio.file.Path, java.nio.file.Path, Array<out java.nio.file.CopyOption>) -> java.nio.file.Path = { source, target, options -> Files.move(source, target, *options) },
) : ModelCatalogCacheStore {
    override suspend fun read(): String? = withContext(Dispatchers.IO) {
        try { if (file.isFile) file.readText(Charsets.UTF_8) else null }
        catch (e: CancellationException) { throw e }
        catch (e: Error) { throw e }
    }
    override suspend fun write(serialized: String) { withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp.${UUID.randomUUID()}")
        try {
            FileOutputStream(temp).use { it.write(serialized.toByteArray(Charsets.UTF_8)); it.fd.sync() }
            try {
                moveFile(temp.toPath(), file.toPath(), arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING))
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                moveFile(temp.toPath(), file.toPath(), arrayOf(StandardCopyOption.REPLACE_EXISTING))
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Error) { throw e }
        finally { Files.deleteIfExists(temp.toPath()) }
    } }
    override suspend fun delete() = withContext(Dispatchers.IO) {
        try { Files.deleteIfExists(file.toPath()); Unit }
        catch (e: CancellationException) { throw e }
        catch (e: Error) { throw e }
    }
}
