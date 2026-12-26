package com.stmini.core.storage.databank

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private class FixedClock : Clock { override fun nowEpochMs() = 1000L }

class Batch9DataBankStoreTest {

    private class Doc(id: String, title: String = "t") {
        val value = DataBankDocument(
            id = id, title = title, fileName = "$title.txt", mimeType = "text/plain",
            scope = DataBankScope.GLOBAL, scopeId = null, enabled = true,
            charCount = 10, chunkCount = 1, addedAtEpochMs = 1L, updatedAtEpochMs = 1L,
        )
    }

    private fun chunk(docId: String, index: Int, text: String) =
        DataBankChunk(id = "$docId:c$index", documentId = docId, chunkIndex = index, text = text, charCount = text.length)

    @Test
    fun `snapshot and vectors persist across store reload`() = runBlocking {
        val dir = File(tempDir, "reload").apply { mkdirs() }
        val doc = Doc("d1", "手册").value
        val chunks = listOf(chunk("d1", 0, "第一段内容"), chunk("d1", 1, "第二段内容"))
        val snapshot = DataBankSnapshot(
            config = DataBankRecallConfig(topK = 6, minScore = 0.3),
            documents = listOf(doc),
            chunksByDocId = mapOf("d1" to chunks),
        )
        val vectors = mapOf("d1:c0" to floatArrayOf(0.1f, 0.2f, 0.3f), "d1:c1" to floatArrayOf(0.4f, 0.5f, 0.6f))

        val first = JvmDataBankStore(RecoverableBlobStore(dir, FixedClock()), FixedClock())
        first.saveSnapshot(snapshot)
        first.saveVectors(vectors)

        // Simulate backup restore: a brand-new store over the same directory.
        val second = JvmDataBankStore(RecoverableBlobStore(dir, FixedClock()), FixedClock())
        second.reloadFromStore()
        val reloaded = second.loadSnapshot()
        assertEquals(1, reloaded.documents.size)
        assertEquals("手册", reloaded.documents.first().title)
        assertEquals(2, reloaded.chunksByDocId["d1"]?.size)
        assertEquals(6, reloaded.config.topK)
        val reloadedVectors = second.loadVectors()
        assertEquals(2, reloadedVectors.size)
        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.3f), reloadedVectors["d1:c0"]!!)
    }

    @Test
    fun `delete cleanup removes document chunks and stale vectors`() = runBlocking {
        val dir = File(tempDir, "delete").apply { mkdirs() }
        val store = JvmDataBankStore(RecoverableBlobStore(dir, FixedClock()), FixedClock())
        val doc = Doc("d1").value
        val doc2 = Doc("d2", "另一份").value
        store.saveSnapshot(
            DataBankSnapshot(
                documents = listOf(doc, doc2),
                chunksByDocId = mapOf("d1" to listOf(chunk("d1", 0, "a")), "d2" to listOf(chunk("d2", 0, "b"))),
            ),
        )
        store.saveVectors(
            mapOf("d1:c0" to floatArrayOf(1f, 0f), "d2:c0" to floatArrayOf(0f, 1f)),
        )

        // Service-level delete contract: snapshot without d1 + vectors filtered.
        val snapshot = store.loadSnapshot()
        val afterDelete = snapshot.copy(
            documents = snapshot.documents.filterNot { it.id == "d1" },
            chunksByDocId = snapshot.chunksByDocId - "d1",
        )
        store.saveSnapshot(afterDelete)
        val vectors = store.loadVectors()
        store.saveVectors(vectors.filterKeys { it != "d1:c0" })

        val reloaded = store.loadSnapshot()
        assertNull(reloaded.documents.firstOrNull { it.id == "d1" })
        assertFalse(reloaded.chunksByDocId.containsKey("d1"))
        assertEquals(1, reloaded.documents.size)
        val remainingVectors = store.loadVectors()
        assertFalse(remainingVectors.containsKey("d1:c0"))
        assertTrue(remainingVectors.containsKey("d2:c0"))
    }

    @Test
    fun `corrupt blobs fall back gracefully to defaults`() = runBlocking {
        val dir = File(tempDir, "corrupt").apply { mkdirs() }
        val blobs = RecoverableBlobStore(dir, FixedClock())
        blobs.put(JvmDataBankStore.KEY_STATE, "this is { not json".toByteArray(Charsets.UTF_8))
        blobs.put(JvmDataBankStore.KEY_VECTORS, byteArrayOf(0x00, 0x01, 0x02))
        val store = JvmDataBankStore(blobs, FixedClock())
        val snapshot = store.loadSnapshot()
        assertEquals(DataBankSnapshot(), snapshot)
        assertTrue(store.loadVectors().isEmpty())

        // Saving valid data afterwards still works.
        store.saveSnapshot(DataBankSnapshot(documents = listOf(Doc("ok").value)))
        assertEquals(1, store.loadSnapshot().documents.size)
    }

    @Test
    fun `codec tolerates out-of-range data and unknown fields`() {
        val raw = """{"unknownTopLevel": 1, "config": {"topK": 999, "minScore": 5.0, "bogus": true}, "documents": [], "chunksByDocId": {}}"""
        val decoded = DataBankCodec.decodeSnapshot(raw)
        assertNotNull(decoded)
        // Decode itself does not throw; range clamping happens in service.updateConfig.
        assertEquals(999, decoded.config.topK)
    }

    companion object {
        @TempDir
        lateinit var tempDir: File
    }
}
