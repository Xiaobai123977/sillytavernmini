package com.stmini.core.storage.media

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class JvmMediaAttachmentStoreTest {
    @Test fun putGetDeleteAndRecoverAcrossStoreInstances()= runBlocking {
        val dir=Files.createTempDirectory("media-store").toFile()
        val clock=object:Clock { override fun nowEpochMs()=123L }
        val store=JvmMediaAttachmentStore(RecoverableBlobStore(dir,clock));val bytes=byteArrayOf(1,2,3)
        assertEquals(DomainResult.Ok(Unit),store.put("id1",bytes));bytes[0]=9
        assertArrayEquals(byteArrayOf(1,2,3),(store.get("id1") as DomainResult.Ok).value)
        val reopened=JvmMediaAttachmentStore(RecoverableBlobStore(dir,clock));assertArrayEquals(byteArrayOf(1,2,3),(reopened.get("id1") as DomainResult.Ok).value)
        assertEquals(DomainResult.Ok(Unit),reopened.delete("id1"));assertNull((reopened.get("id1") as DomainResult.Ok).value)
        dir.deleteRecursively()
    }
}
