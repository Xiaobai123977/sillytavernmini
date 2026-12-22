package com.stmini.core.storage.repository

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class RepositorySupportTest {
    private data class Row(val id: String, val timestamp: Long)

    @Test fun `cursor pagination is stable with timestamp ties`() {
        val rows = listOf(Row("c", 9), Row("b", 10), Row("a", 10), Row("d", 8))
        val first = paginate(rows, PageRequest(2)) { PageKey(it.timestamp, it.id) } as DomainResult.Ok
        assertEquals(listOf("a", "b"), first.value.items.map { it.id })
        val second = paginate(rows, PageRequest(2, first.value.nextCursor)) { PageKey(it.timestamp, it.id) } as DomainResult.Ok
        assertEquals(listOf("c", "d"), second.value.items.map { it.id })
        assertNull(second.value.nextCursor)
    }

    @Test fun `transaction failure restores state flow and durable store`() = runBlocking {
        val directory = Files.createTempDirectory("asset-txn").toFile()
        val clock = object : Clock { override fun nowEpochMs() = 1L }
        val store = com.stmini.core.storage.store.RecoverableBlobStore(directory, clock)
        store.put("first", "old".toByteArray())
        val flow = MutableStateFlow("old")
        val participant = object : JvmAssetTransactionRunner.Participant {
            override fun snapshot(): Any = Pair(flow.value, store.snapshotContents())
            @Suppress("UNCHECKED_CAST")
            override fun restore(snapshot: Any) {
                val saved = snapshot as Pair<String, Map<String, ByteArray>>
                flow.value = saved.first
                store.restoreContents(saved.second)
            }
        }
        val runner = JvmAssetTransactionRunner().also { it.register(participant) }
        val result = runner.inTransaction {
            flow.value = "changed"
            store.put("first", "new".toByteArray())
            store.put("second", "created".toByteArray())
            DomainResult.Err(DomainError.Validation("test", "rollback"))
        }
        assertTrue(result is DomainResult.Err)
        assertEquals("old", flow.value)
        assertArrayEquals("old".toByteArray(), store.read("first"))
        assertNull(store.read("second"))
        assertArrayEquals("old".toByteArray(), com.stmini.core.storage.store.RecoverableBlobStore(directory, clock).read("first"))
        directory.deleteRecursively()
        Unit
    }
}
