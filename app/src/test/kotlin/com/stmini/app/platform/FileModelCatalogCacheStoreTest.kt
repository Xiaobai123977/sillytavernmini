package com.stmini.app.platform

import com.stmini.core.llm.ModelCatalogRegistry
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FileModelCatalogCacheStoreTest {
    @Test fun `cache write is readable and delete removes actual file`() = runBlocking {
        val dir = Files.createTempDirectory("catalog-cache").toFile()
        try {
            val file = java.io.File(dir, "ai-catalog-v4.json")
            val store = FileModelCatalogCacheStore(file)
            store.write("{\"v\":4,\"at\":1,\"data\":{}}")
            assertEquals("{\"v\":4,\"at\":1,\"data\":{}}", store.read())
            store.delete()
            assertFalse(file.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun `atomic move falls back when file system does not support it`() = runBlocking {
        val dir = Files.createTempDirectory("catalog-cache-fallback").toFile()
        try {
            val file = java.io.File(dir, "ai-catalog-v4.json")
            val moves = mutableListOf<Boolean>()
            val store = FileModelCatalogCacheStore(file) { source, target, options ->
                val atomic = options.any { it == java.nio.file.StandardCopyOption.ATOMIC_MOVE }
                moves += atomic
                if (atomic) throw java.nio.file.AtomicMoveNotSupportedException(source.toString(), target.toString(), "test provider")
                Files.move(source, target, *options)
            }
            store.write("fallback-data")
            assertEquals(listOf(true, false), moves)
            assertEquals("fallback-data", store.read())
        } finally { dir.deleteRecursively() }
    }

    @Test fun `registry restore deletes corrupted cache file`() = runBlocking {
        val dir = Files.createTempDirectory("catalog-cache-bad").toFile()
        try {
            val file = java.io.File(dir, "ai-catalog-v4.json").apply { writeText("not-json") }
            ModelCatalogRegistry(FileModelCatalogCacheStore(file)).restoreFromCache()
            assertFalse(file.exists())
        } finally { dir.deleteRecursively() }
    }
}
