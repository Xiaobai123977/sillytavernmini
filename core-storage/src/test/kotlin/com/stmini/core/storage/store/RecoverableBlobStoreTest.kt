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
}
