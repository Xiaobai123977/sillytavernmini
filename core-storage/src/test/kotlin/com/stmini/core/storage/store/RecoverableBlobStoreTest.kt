package com.stmini.core.storage.store

import com.stmini.core.model.Clock
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RecoverableBlobStoreTest {
    private val clock = object : Clock { override fun nowEpochMs() = 42L }

    @Test fun `batch replaces single and multiple keys atomically through index`() {
        val dir = Files.createTempDirectory("blob-batch").toFile()
        val store = RecoverableBlobStore(dir, clock)
        store.commitBatch(listOf(BlobBatchOperation.put("one", "old".toByteArray()), BlobBatchOperation.put("two", "two".toByteArray())))
        store.commitBatch(listOf(BlobBatchOperation.put("one", "first".toByteArray()), BlobBatchOperation.put("one", "last".toByteArray()), BlobBatchOperation.delete("two")))
        assertArrayEquals("last".toByteArray(), store.read("one"))
        assertNull(store.read("two"))
        assertEquals(setOf("one"), store.listKeys())
        assertTrue(dir.resolve("index").exists())
        assertFalse(dir.resolve("journal.tsv").exists())
        dir.deleteRecursively()
    }

    @Test fun `startup removes temporary and orphan blobs while preserving indexed data`() {
        val dir = Files.createTempDirectory("blob-recovery").toFile()
        val store = RecoverableBlobStore(dir, clock)
        store.put("key", "value".toByteArray())
        dir.resolve("orphan.blob").writeBytes(byteArrayOf(2))
        dir.resolve(".tmp.stale").writeBytes(byteArrayOf(3))
        RecoverableBlobStore(dir, clock).recoverOnStartup()
        assertArrayEquals("value".toByteArray(), RecoverableBlobStore(dir, clock).read("key"))
        assertFalse(dir.resolve("orphan.blob").exists())
        assertFalse(dir.resolve(".tmp.stale").exists())
        dir.deleteRecursively()
    }

    @Test fun `index replacement fallback and direct read work`() {
        val dir = Files.createTempDirectory("blob-direct").toFile()
        val store = RecoverableBlobStore(dir, clock)
        store.put("key", byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), store.read("key"))
        store.put("key", byteArrayOf(4))
        assertArrayEquals(byteArrayOf(4), store.read("key"))
        dir.deleteRecursively()
    }
}
