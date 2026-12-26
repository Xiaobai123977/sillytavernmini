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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class Batch9ExpressionAudioBackupTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1700000000000L }

    private val expressionsConfig = "{\"displayMode\":\"VISUAL_NOVEL\",\"defaultEmotion\":\"joy\"}".toByteArray(Charsets.UTF_8)
    private val audioConfig = "{\"bgm\":{\"volume\":0.5,\"tracks\":[]}}".toByteArray(Charsets.UTF_8)
    private val spriteBytes = ByteArray(3072) { ((it * 11 + 7) % 251).toByte() }
    private val audioBytes = ByteArray(16384) { ((it * 5 + 19) % 253).toByte() } // arbitrary non-magic mp3 bytes

    private suspend fun zipOf(store: RecoverableBlobStore, dir: File): ByteArray {
        val out = ByteArrayOutputStream()
        val report = ZipBackupService(store, File(dir, "stage"), clock = StubClock)
            .export(out, BackupExportOptions(includeSecrets = false))
        assertTrue(report is DomainResult.Ok, report.toString())
        return out.toByteArray()
    }

    @Test
    fun `expressions audio config and blobs roundtrip byte-for-byte via overwrite and merge`(@TempDir dir: File) = runBlocking {
        val src = RecoverableBlobStore(File(dir, "src/storage"), StubClock)
        src.put("expressions_config", expressionsConfig)
        src.put("audio_player_config", audioConfig)
        src.put("char_sprite:c1-joy", spriteBytes)
        src.put("audio_track:t1", audioBytes)

        val zipBytes = zipOf(src, dir)
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == ZipBackupService.MANIFEST_NAME) {
                    val manifest = kotlinx.serialization.json.Json.parseToJsonElement(zis.readBytes().decodeToString()).jsonObject
                    val keys = manifest.getValue("entries").jsonArray.map { it.jsonObject.getValue("key").jsonPrimitive.content }
                    assertTrue(ZipBackupService.isExpressionAudioKey("expressions_config"))
                    assertTrue(ZipBackupService.isExpressionAudioKey("audio_player_config"))
                    assertTrue(ZipBackupService.isExpressionAudioKey("char_sprite:c1-joy"))
                    assertTrue(ZipBackupService.isExpressionAudioKey("audio_track:t1"))
                    assertTrue(keys.containsAll(listOf("expressions_config", "audio_player_config", "char_sprite:c1-joy", "audio_track:t1")))
                }
                zis.closeEntry()
            }
        }

        // OVERWRITE replaces stale state and restores all 4 keys byte-for-byte.
        val dst = RecoverableBlobStore(File(dir, "dst/storage"), StubClock)
        dst.put("char_sprite:stale", byteArrayOf(1, 2, 3))
        dst.put("audio_track:stale", byteArrayOf(4))
        assertTrue(ZipBackupService(dst, File(dir, "dst/stage"), clock = StubClock)
            .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.OVERWRITE) is DomainResult.Ok)
        assertNull(dst.read("char_sprite:stale"))
        assertNull(dst.read("audio_track:stale"))
        assertArrayEquals(expressionsConfig, dst.read("expressions_config"))
        assertArrayEquals(audioConfig, dst.read("audio_player_config"))
        assertArrayEquals(spriteBytes, dst.read("char_sprite:c1-joy"))
        assertArrayEquals(audioBytes, dst.read("audio_track:t1"))

        // MERGE keeps existing local values and fills missing keys.
        val merge = RecoverableBlobStore(File(dir, "merge/storage"), StubClock)
        val localCfg = "{\"displayMode\":\"OFF\"}".toByteArray(Charsets.UTF_8)
        merge.put("expressions_config", localCfg)
        assertTrue(ZipBackupService(merge, File(dir, "merge/stage"), clock = StubClock)
            .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.MERGE) is DomainResult.Ok)
        assertArrayEquals(localCfg, merge.read("expressions_config"))
        assertArrayEquals(audioConfig, merge.read("audio_player_config"))
        assertArrayEquals(spriteBytes, merge.read("char_sprite:c1-joy"))
        assertArrayEquals(audioBytes, merge.read("audio_track:t1"))
    }

    @Test
    fun `legacy archive without expression audio keys restores cleanly in both modes`(@TempDir dir: File) = runBlocking {
        val legacy = RecoverableBlobStore(File(dir, "legacy/storage"), StubClock)
        legacy.put("chat:old-1", "[{\"role\":\"assistant\"}]".toByteArray(Charsets.UTF_8))
        val legacyZip = zipOf(legacy, dir)

        for (mode in listOf(BackupRestoreMode.OVERWRITE, BackupRestoreMode.MERGE)) {
            val target = RecoverableBlobStore(File(dir, "target-${mode.name}/storage"), StubClock)
            target.put("expressions_config", expressionsConfig)
            target.put("char_sprite:keep", spriteBytes)
            val result = ZipBackupService(target, File(dir, "target-${mode.name}/stage"), clock = StubClock)
                .restore(ByteArrayInputStream(legacyZip), mode)
            assertTrue(result is DomainResult.Ok, result.toString())
            assertEquals("[{\"role\":\"assistant\"}]", target.read("chat:old-1")?.decodeToString())
            if (mode == BackupRestoreMode.MERGE) {
                assertArrayEquals(expressionsConfig, target.read("expressions_config"))
                assertArrayEquals(spriteBytes, target.read("char_sprite:keep"))
            }
        }
    }
}
