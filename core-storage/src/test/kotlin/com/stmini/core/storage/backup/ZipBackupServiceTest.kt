package com.stmini.core.storage.backup

import com.stmini.core.model.*
import com.stmini.core.storage.image.JvmImageGenRepository
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ZipBackupServiceTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1700000000000L }

    @Test fun `exports hybrid zip with sha256 dedup and restores atomically in overwrite and merge modes`(@TempDir dir: File) = runBlocking {
        val srcDir = File(dir, "src").apply { mkdirs() }
        val srcStore = RecoverableBlobStore(File(srcDir, "storage"), StubClock)
        val srcAi = File(srcDir, "ai-config.json").apply { writeText("""{"schemaVersion":1,"providers":[]}""") }
        val srcSpeech = File(srcDir, "speech-config.json").apply { writeText("""{"schemaVersion":1,"engine":"SYSTEM"}""") }
        val srcSecrets = linkedMapOf("prov-1" to "sk-secret-123")

        // Populate chats, runtime state, BaiBai Image data, and duplicate PNG media blobs
        srcStore.put("chat:c1", """{"id":"m1","text":"hello"}""".toByteArray())
        srcStore.put("variable-abc", """{"hp":100}""".toByteArray())
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        srcStore.put("media_att:img1", pngBytes)
        srcStore.put("media_att:img2", pngBytes) // identical bytes -> must dedup to 1 STORED entry

        val imgRepo = JvmImageGenRepository(srcStore)
        imgRepo.saveConfig(ImageGenConfig(backend = ImageBackendKind.COMFYUI, autoPlanOnReply = true))
        imgRepo.saveFloorImages(ChatId("c1"), listOf(FloorImageRecord("r1", ChatId("c1"), MessageId("m1"), prompt = "1girl", mediaId = "img1", status = ImageRecordStatus.READY)))

        val exporter = ZipBackupService(
            blobStore = srcStore,
            stagingRoot = File(srcDir, "stage"),
            configFiles = mapOf("ai-config.json" to srcAi, "speech-config.json" to srcSpeech),
            exportSecrets = { srcSecrets },
            clock = StubClock,
        )

        val zipBytes = ByteArrayOutputStream().also { out ->
            val report = (exporter.export(out, BackupExportOptions(includeSecrets = true)) as DomainResult.Ok).value
            assertEquals(1, report.blobsCount)
            assertTrue(report.includedSecrets)
            assertEquals(listOf("ai-config.json", "speech-config.json"), report.restoredConfigs)
        }.toByteArray()

        // Verify hybrid compression methods: blobs/ is STORED, text/manifest is DEFLATED
        val methods = linkedMapOf<String, Int>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                methods[e.name] = e.method
                zis.closeEntry()
            }
        }
        val blobEntries = methods.keys.filter { it.startsWith("blobs/") }
        assertEquals(1, blobEntries.size)
        assertEquals(ZipEntry.STORED, methods[blobEntries.single()])
        assertEquals(ZipEntry.DEFLATED, methods["manifest.json"])

        // OVERWRITE restore into populated target wipes extra keys and restores 100% faithfully
        val dstDir = File(dir, "dst").apply { mkdirs() }
        val dstStore = RecoverableBlobStore(File(dstDir, "storage"), StubClock)
        dstStore.put("chat:old-extra", "stale".toByteArray())
        val dstAi = File(dstDir, "ai-config.json")
        val dstSpeech = File(dstDir, "speech-config.json")
        val dstSecrets = linkedMapOf<String, String>()
        var reloaded = false
        val restorer = ZipBackupService(
            blobStore = dstStore,
            stagingRoot = File(dstDir, "stage"),
            configFiles = mapOf("ai-config.json" to dstAi, "speech-config.json" to dstSpeech),
            importSecrets = { map, overwrite -> map.forEach { (k, v) -> if (overwrite || k !in dstSecrets) dstSecrets[k] = v } },
            onRestored = { reloaded = true },
            clock = StubClock,
        )
        val overwriteReport = (restorer.restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.OVERWRITE) as DomainResult.Ok).value
        assertTrue(reloaded)
        assertTrue(overwriteReport.includedSecrets)
        assertNull(dstStore.read("chat:old-extra"))
        assertEquals("""{"id":"m1","text":"hello"}""", dstStore.read("chat:c1")?.decodeToString())
        assertArrayEquals(pngBytes, dstStore.read("media_att:img1"))
        assertArrayEquals(pngBytes, dstStore.read("media_att:img2"))
        assertEquals("sk-secret-123", dstSecrets["prov-1"])
        assertEquals(srcAi.readText(), dstAi.readText())
        val restoredImgRepo = JvmImageGenRepository(dstStore)
        assertEquals(ImageBackendKind.COMFYUI, restoredImgRepo.config.value.backend)
        assertEquals(1, restoredImgRepo.floorImages.value[ChatId("c1")]?.size)

        // MERGE restore preserves existing local modifications and adds missing keys
        dstStore.put("chat:c1", "LOCAL_EDITED".toByteArray())
        dstStore.remove("variable-abc")
        val mergeReport = (restorer.restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.MERGE) as DomainResult.Ok).value
        assertTrue(mergeReport.skippedKeys > 0)
        assertEquals("LOCAL_EDITED", dstStore.read("chat:c1")?.decodeToString())
        assertEquals("""{"hp":100}""", dstStore.read("variable-abc")?.decodeToString())
    }

    @Test fun `excludes secrets when disabled and rejects corrupt or zip-slip archives without touching live db`(@TempDir dir: File) = runBlocking {
        val store = RecoverableBlobStore(File(dir, "storage"), StubClock)
        store.put("chat:keep", "precious".toByteArray())
        val svc = ZipBackupService(store, File(dir, "stage"), exportSecrets = { mapOf("k" to "v") }, clock = StubClock)

        // includeSecrets = false omits secrets.json and reports clearly
        val noSecretZip = ByteArrayOutputStream().also { out ->
            val r = (svc.export(out, BackupExportOptions(includeSecrets = false)) as DomainResult.Ok).value
            assertFalse(r.includedSecrets)
            assertTrue(r.warnings.any { it.contains("excluded", ignoreCase = true) })
        }.toByteArray()
        assertTrue(svc.restore(ByteArrayInputStream(noSecretZip), BackupRestoreMode.MERGE) is DomainResult.Ok)

        // ZIP Slip archive rejected, live DB untouched
        val slipZip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("../evil.txt"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()
        val slipResult = svc.restore(ByteArrayInputStream(slipZip), BackupRestoreMode.OVERWRITE)
        assertTrue(slipResult is DomainResult.Err)
        assertEquals("precious", store.read("chat:keep")?.decodeToString())

        // Missing manifest rejected, live DB untouched
        val noManifestZip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("data/x.json"))
                zos.write("{}".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()
        assertTrue(svc.restore(ByteArrayInputStream(noManifestZip), BackupRestoreMode.OVERWRITE) is DomainResult.Err)
        assertEquals("precious", store.read("chat:keep")?.decodeToString())

        // Checksum mismatch rejected, live DB untouched
        val badShaZip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("data/a.json"))
                zos.write("tampered".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write("""{"kind":"stmini.backup","version":1,"entries":[{"key":"chat:keep","path":"data/a.json","size":8,"sha256":"0000"}]}""".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()
        val badShaResult = svc.restore(ByteArrayInputStream(badShaZip), BackupRestoreMode.OVERWRITE)
        assertTrue(badShaResult is DomainResult.Err)
        assertEquals("precious", store.read("chat:keep")?.decodeToString())
    }

    @Test fun `live repositories immediately reflect restored chats and worldbooks in memory`(@TempDir dir: File) = runBlocking {
        val ids = object : IdGenerator { private var n = 0; override fun nextId(prefix: String) = "$prefix-${++n}"; override fun nextToken(bytes: Int) = "t" }
        val srcStore = RecoverableBlobStore(File(dir, "src/storage"), StubClock)
        val srcWb = com.stmini.core.storage.repository.JvmWorldbookRepository(srcStore, StubClock, ids)
        val srcChats = com.stmini.core.storage.repository.JvmChatRepository(srcStore, StubClock, ids)
        val createdWb = (srcWb.create("Restored Book") as DomainResult.Ok).value
        val chat = ChatSessionSnapshot.of(ChatSessionSummary(ChatId("c-live"), null, null, "Restored Chat", 0, 0, 10L), emptyList(), null, emptyList())
        assertTrue(srcChats.save(chat, null) is DomainResult.Ok)

        val zipBytes = ByteArrayOutputStream().also { out ->
            assertTrue(ZipBackupService(srcStore, File(dir, "src/stage"), clock = StubClock).export(out) is DomainResult.Ok)
        }.toByteArray()

        val dstStore = RecoverableBlobStore(File(dir, "dst/storage"), StubClock)
        val dstWb = com.stmini.core.storage.repository.JvmWorldbookRepository(dstStore, StubClock, ids)
        val dstChats = com.stmini.core.storage.repository.JvmChatRepository(dstStore, StubClock, ids)
        dstWb.create("Old Stale Book")
        assertEquals(listOf("Old Stale Book"), dstWb.worldbooks.value.map { it.name })

        val restorer = ZipBackupService(
            dstStore, File(dir, "dst/stage"),
            onRestored = { dstWb.reloadFromStore(); dstChats.reloadFromStore() },
            clock = StubClock,
        )
        assertTrue(restorer.restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.OVERWRITE) is DomainResult.Ok)
        assertEquals(listOf(createdWb.summary.name), dstWb.worldbooks.value.map { it.name })
        assertEquals(listOf("Restored Chat"), dstChats.sessions.value.map { it.title })
        assertTrue(dstChats.get(ChatId("c-live")) is DomainResult.Ok)
    }
}
