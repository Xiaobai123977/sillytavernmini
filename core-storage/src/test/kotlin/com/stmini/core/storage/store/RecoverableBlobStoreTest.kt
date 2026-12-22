package com.stmini.core.storage.store

import com.stmini.core.model.Clock
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class RecoverableBlobStoreTest {
    private val clock = object : Clock { override fun nowEpochMs() = 42L }

    @Test fun `pending write is cleaned after crash before index commit`() {
        val dir = Files.createTempDirectory("blob-pending").toFile()
        val once = AtomicBoolean()
        val store = RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
            if (point == "beforeIndexCommit" && once.compareAndSet(false, true)) error("crash")
        })
        assertThrows<IllegalStateException> { store.put("asset", "payload".toByteArray()) }
        val recovery = RecoverableBlobStore(dir, clock).recoverOnStartup()
        assertEquals(0, recovery.committedCount)
        assertEquals(1, recovery.pendingCount)
        assertNull(RecoverableBlobStore(dir, clock).read("asset"))
        dir.deleteRecursively()
    }

    @Test fun `new pointer remains committed after crash before old blob cleanup`() {
        val dir = Files.createTempDirectory("blob-old-gc").toFile()
        RecoverableBlobStore(dir, clock).put("asset", "old".toByteArray())
        val once = AtomicBoolean()
        assertThrows<IllegalStateException> {
            RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
                if (point == "beforeOldBlobCleanup" && once.compareAndSet(false, true)) error("crash")
            }).put("asset", "new".toByteArray())
        }
        val reopened = RecoverableBlobStore(dir, clock)
        val recovery = reopened.recoverOnStartup()
        assertEquals(1, recovery.committedCount)
        assertArrayEquals("new".toByteArray(), reopened.read("asset"))
        dir.deleteRecursively()
    }

    @Test fun `committed content corruption is detected`() {
        val dir = Files.createTempDirectory("blob-corrupt").toFile()
        RecoverableBlobStore(dir, clock).put("asset", "good".toByteArray())
        val blob = dir.listFiles()!!.single { it.extension == "blob" }
        blob.writeBytes("evil".toByteArray())
        assertThrows<IllegalStateException> { RecoverableBlobStore(dir, clock).recoverOnStartup() }
        dir.deleteRecursively()
    }

    @Test fun `crash immediately after blob write leaves recoverable pending record`() {
        val dir = Files.createTempDirectory("blob-after-write").toFile()
        val once = AtomicBoolean()
        assertThrows<IllegalStateException> {
            RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
                if (point == "afterBlobWrite" && once.compareAndSet(false, true)) error("crash")
            }).put("asset", byteArrayOf(1))
        }
        assertEquals(1, RecoverableBlobStore(dir, clock).recoverOnStartup().pendingCount)
        dir.deleteRecursively()
    }

    @Test fun `index commit crash is promoted to committed on restart`() {
        val dir = Files.createTempDirectory("blob-index-promote").toFile()
        val once = AtomicBoolean()
        assertThrows<IllegalStateException> {
            RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
                if (point == "afterIndexReplace" && once.compareAndSet(false, true)) error("crash")
            }).put("asset", "new".toByteArray())
        }
        val reopened = RecoverableBlobStore(dir, clock)
        assertEquals(1, reopened.recoverOnStartup().committedCount)
        assertArrayEquals("new".toByteArray(), reopened.read("asset"))
        dir.deleteRecursively()
    }

    @Test fun `remove index truncation fails closed and keeps the old blob`() {
        val dir = Files.createTempDirectory("blob-remove-crash").toFile()
        RecoverableBlobStore(dir, clock).put("asset", "old".toByteArray())
        val blob = dir.listFiles { file -> file.extension == "blob" }!!.single()
        dir.resolve("index.tsv").writeBytes(ByteArray(0))
        assertThrows<IllegalStateException> { RecoverableBlobStore(dir, clock).recoverOnStartup() }
        assertTrue(blob.exists())
        dir.deleteRecursively()
    }

    @Test fun `zero byte index with committed journal fails closed`() {
        val dir = Files.createTempDirectory("blob-empty-index-committed").toFile()
        RecoverableBlobStore(dir, clock).put("asset", "payload".toByteArray())
        val blobs = dir.listFiles { file -> file.extension == "blob" }!!.map { it.name }.toSet()
        dir.resolve("index.tsv").writeBytes(ByteArray(0))
        assertThrows<IllegalStateException> { RecoverableBlobStore(dir, clock).recoverOnStartup() }
        assertEquals(blobs, dir.listFiles { file -> file.extension == "blob" }!!.map { it.name }.toSet())
        dir.deleteRecursively()
    }

    @Test fun `indexed pending batch corruption halts before deleting its valid sibling`() {
        val dir = Files.createTempDirectory("blob-pending-corrupt-sibling").toFile()
        val once = AtomicBoolean()
        assertThrows<IllegalStateException> {
            RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
                if (point == "afterIndexReplace" && once.compareAndSet(false, true)) error("crash")
            }).commitBatch(listOf(BlobBatchOperation.put("first", "one".toByteArray()), BlobBatchOperation.put("second", "two".toByteArray())))
        }
        val firstBlob = dir.listFiles { file -> file.extension == "blob" }!!.first { it.readBytes().contentEquals("one".toByteArray()) }
        dir.listFiles { file -> file.extension == "blob" }!!.first { it.readBytes().contentEquals("two".toByteArray()) }.writeBytes("corrupt".toByteArray())
        assertThrows<IllegalStateException> { RecoverableBlobStore(dir, clock).recoverOnStartup() }
        assertArrayEquals("one".toByteArray(), firstBlob.readBytes())
        dir.deleteRecursively()
    }
    @Test fun `corrupted index fails closed without deleting valid blobs`() {
        val dir = Files.createTempDirectory("blob-corrupt-index").toFile()
        val store = RecoverableBlobStore(dir, clock)
        store.put("first", "one".toByteArray())
        store.put("second", "two".toByteArray())
        val blobs = dir.listFiles { file -> file.extension == "blob" }!!.map { it.name }.toSet()
        val index = dir.resolve("index.tsv")
        val lines = index.readLines().toMutableList()
        lines[0] = lines[0].replaceFirst("I1", "I9")
        index.writeText(lines.joinToString("\n") + "\n")
        assertThrows<IllegalStateException> { RecoverableBlobStore(dir, clock).recoverOnStartup() }
        assertEquals(blobs, dir.listFiles { file -> file.extension == "blob" }!!.map { it.name }.toSet())
        dir.deleteRecursively()
    }

    @Test fun `middle journal corruption fails closed`() {
        val dir = Files.createTempDirectory("blob-corrupt-journal").toFile()
        val store = RecoverableBlobStore(dir, clock)
        store.put("first", "one".toByteArray())
        store.put("second", "two".toByteArray())
        val journal = dir.resolve("journal.tsv")
        val lines = journal.readLines().toMutableList()
        lines[0] = lines[0].replaceFirst("J1", "J9")
        journal.writeText(lines.joinToString("\n") + "\n")
        val blobs = dir.listFiles { file -> file.extension == "blob" }!!.map { it.name }.toSet()
        assertThrows<IllegalStateException> { RecoverableBlobStore(dir, clock).recoverOnStartup() }
        assertEquals(blobs, dir.listFiles { file -> file.extension == "blob" }!!.map { it.name }.toSet())
    }

    @Test fun `batch crash before durable index leaves every key absent`() {
        val dir = Files.createTempDirectory("blob-batch-crash").toFile()
        val once = AtomicBoolean()
        assertThrows<IllegalStateException> {
            RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
                if (point == "afterBlobWrite" && once.compareAndSet(false, true)) error("crash")
            }).commitBatch(listOf(BlobBatchOperation.put("first", "one".toByteArray()), BlobBatchOperation.put("second", "two".toByteArray())))
        }
        val reopened = RecoverableBlobStore(dir, clock)
        reopened.recoverOnStartup()
        assertNull(reopened.read("first"))
        assertNull(reopened.read("second"))
        dir.deleteRecursively()
    }

    @Test fun `batch index commit crash promotes all keys together`() {
        val dir = Files.createTempDirectory("blob-batch-promote").toFile()
        val once = AtomicBoolean()
        assertThrows<IllegalStateException> {
            RecoverableBlobStore(dir, clock, BlobFaultInjector { point ->
                if (point == "afterIndexReplace" && once.compareAndSet(false, true)) error("crash")
            }).commitBatch(listOf(BlobBatchOperation.put("first", "one".toByteArray()), BlobBatchOperation.put("second", "two".toByteArray())))
        }
        val reopened = RecoverableBlobStore(dir, clock)
        assertEquals(1, reopened.recoverOnStartup().committedCount)
        assertArrayEquals("one".toByteArray(), reopened.read("first"))
        assertArrayEquals("two".toByteArray(), reopened.read("second"))
        dir.deleteRecursively()
    }
}
