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

    @Test fun `registry restore deletes corrupted cache file`() = runBlocking {
        val dir = Files.createTempDirectory("catalog-cache-bad").toFile()
        try {
            val file = java.io.File(dir, "ai-catalog-v4.json").apply { writeText("not-json") }
            ModelCatalogRegistry(FileModelCatalogCacheStore(file)).restoreFromCache()
            assertFalse(file.exists())
        } finally { dir.deleteRecursively() }
    }
}
