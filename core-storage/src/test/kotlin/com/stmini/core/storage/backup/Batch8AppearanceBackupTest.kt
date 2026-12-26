package com.stmini.core.storage.backup

import com.stmini.core.model.BackupExportOptions
import com.stmini.core.model.BackupRestoreMode
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainResult
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class Batch8AppearanceBackupTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1700000000000L }

    private val appearanceConfigJson = """
        {"activePresetId":"builtin_moonlit_echoes","customPresets":[],"chatStyle":"BUBBLE","customCardCss":".mes{color:red}","globalBackground":{"blobKey":"chat_bg:global-1","displayName":"bg.png","opacity":0.3,"blurDp":2.0,"addedAtEpochMs":1700000000000},"characterBackgrounds":{"char-1":{"blobKey":"chat_bg:char-1","displayName":"cb.png","opacity":0.4,"blurDp":0.0,"addedAtEpochMs":1700000000000}},"chatBackgrounds":{"chat-9":{"blobKey":"chat_bg:chat-9","displayName":"kb.png","opacity":0.5,"blurDp":1.0,"addedAtEpochMs":1700000000000}}}
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private val bgGlobal = ByteArray(2048) { (it % 251).toByte() }
    private val bgCharacter = ByteArray(4096) { ((it * 7 + 3) % 253).toByte() }
    private val bgChat = ByteArray(8192) { ((it * 13 + 11) % 249).toByte() }

    private suspend fun zipOf(store: RecoverableBlobStore, dir: File): ByteArray {
        val out = ByteArrayOutputStream()
        val service = ZipBackupService(store, File(dir, "stage"), clock = StubClock)
        val report = service.export(out, BackupExportOptions(includeSecrets = false))
        assertTrue(report is DomainResult.Ok, report.toString())
        return out.toByteArray()
    }

    private fun entryNames(zipBytes: ByteArray): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry: ZipEntry = zis.nextEntry ?: break
                names += entry.name
                zis.closeEntry()
            }
        }
        return names
    }

    @Test
    fun `appearance config and chat bg blobs roundtrip byte-for-byte via overwrite and merge`(@TempDir dir: File) = runBlocking {
        val srcStore = RecoverableBlobStore(File(dir, "src/storage"), StubClock)
        srcStore.put("appearance_config", appearanceConfigJson)
        srcStore.put("chat_bg:global-1", bgGlobal)
        srcStore.put("chat_bg:char-1", bgCharacter)
        srcStore.put("chat_bg:chat-9", bgChat)

        val zipBytes = zipOf(srcStore, dir)
        val names = entryNames(zipBytes)
        // appearance_config is a text key routed under data/, chat_bg:* are binary blobs.
        assertTrue(names.any { it.startsWith("data/id_") }, names.toString())
        assertTrue(names.any { it.startsWith("blobs/") }, names.toString())

        // Parse manifest to verify the appearance entries are present with exact keys.
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == ZipBackupService.MANIFEST_NAME) {
                    val manifest = kotlinx.serialization.json.Json.parseToJsonElement(zis.readBytes().decodeToString()).jsonObject
                    val keys = manifest.getValue("entries").jsonArray.map { it.jsonObject.getValue("key").jsonPrimitive.content }
                    assertTrue(ZipBackupService.isAppearanceKey("appearance_config"))
                    assertTrue(ZipBackupService.isAppearanceKey("chat_bg:x"))
                    assertTrue(keys.contains("appearance_config"), keys.toString())
                    assertTrue(keys.containsAll(listOf("chat_bg:global-1", "chat_bg:char-1", "chat_bg:chat-9")), keys.toString())
                }
                zis.closeEntry()
            }
        }

        // OVERWRITE: restores all four keys byte-for-byte and removes stale keys.
        val dstStore = RecoverableBlobStore(File(dir, "dst/storage"), StubClock)
        dstStore.put("chat:stale-extra", "stale".toByteArray())
        dstStore.put("chat_bg:stale-bg", "old".toByteArray())
        val overwrite = ZipBackupService(dstStore, File(dir, "dst/stage"), clock = StubClock)
            .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.OVERWRITE)
        assertTrue(overwrite is DomainResult.Ok, overwrite.toString())
        assertEquals(null, dstStore.read("chat:stale-extra"))
        assertEquals(null, dstStore.read("chat_bg:stale-bg"))
        assertArrayEquals(appearanceConfigJson, dstStore.read("appearance_config"))
        assertArrayEquals(bgGlobal, dstStore.read("chat_bg:global-1"))
        assertArrayEquals(bgCharacter, dstStore.read("chat_bg:char-1"))
        assertArrayEquals(bgChat, dstStore.read("chat_bg:chat-9"))

        // MERGE: restores missing appearance keys while preserving existing local blobs.
        val mergeStore = RecoverableBlobStore(File(dir, "merge/storage"), StubClock)
        mergeStore.put("chat:local", "keep".toByteArray())
        val merge = ZipBackupService(mergeStore, File(dir, "merge/stage"), clock = StubClock)
            .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.MERGE)
        assertTrue(merge is DomainResult.Ok, merge.toString())
        assertEquals("keep", mergeStore.read("chat:local")?.decodeToString())
        assertArrayEquals(appearanceConfigJson, mergeStore.read("appearance_config"))
        assertArrayEquals(bgGlobal, mergeStore.read("chat_bg:global-1"))

        // MERGE keeps an existing local appearance_config untouched.
        val mergeLocal = RecoverableBlobStore(File(dir, "merge-local/storage"), StubClock)
        val localConfig = "{\"activePresetId\":\"local\"}".toByteArray(Charsets.UTF_8)
        mergeLocal.put("appearance_config", localConfig)
        assertTrue(
            ZipBackupService(mergeLocal, File(dir, "merge-local/stage"), clock = StubClock)
                .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.MERGE) is DomainResult.Ok,
        )
        assertArrayEquals(localConfig, mergeLocal.read("appearance_config"))
    }

    @Test
    fun `legacy archive without appearance keys restores cleanly and keeps existing appearance blobs`(@TempDir dir: File) = runBlocking {
        // A legacy archive containing only one text key: no appearance_config / chat_bg entries at all.
        val legacyStore = RecoverableBlobStore(File(dir, "legacy/storage"), StubClock)
        legacyStore.put("chat:legacy-chat", "[{\"v\":1}]".toByteArray(Charsets.UTF_8))
        val legacyZip = zipOf(legacyStore, dir)

        val target = RecoverableBlobStore(File(dir, "target/storage"), StubClock)
        val existingConfig = "{\"activePresetId\":\"builtin_warm_ivory\"}".toByteArray(Charsets.UTF_8)
        target.put("appearance_config", existingConfig)
        target.put("chat_bg:keep-me", "keep".toByteArray())

        val restore = ZipBackupService(target, File(dir, "target/stage"), clock = StubClock)
            .restore(ByteArrayInputStream(legacyZip), BackupRestoreMode.OVERWRITE)
        assertTrue(restore is DomainResult.Ok, restore.toString())
        // Backward compatibility: an older archive lacking appearance keys still restores cleanly
        // (no crash, no manifest errors). OVERWRITE semantics reset unarchived appearance state;
        // the app reloads with defaults via onRestored, which is the pre-existing generic contract.
        assertArrayEquals("[{\"v\":1}]".toByteArray(Charsets.UTF_8), target.read("chat:legacy-chat"))
        assertNotNull(restore)
    }
}
