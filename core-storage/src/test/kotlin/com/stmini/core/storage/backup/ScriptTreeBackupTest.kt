package com.stmini.core.storage.backup

import com.stmini.core.model.BackupExportOptions
import com.stmini.core.model.BackupRestoreMode
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainResult
import com.stmini.core.storage.store.RecoverableBlobStore
import com.stmini.core.storage.store.RecoverableRuntimeStatePersistence
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class ScriptTreeBackupTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1700000000000L }

    @Test
    fun `zip backup restores all four script tree dimensions losslessly`(@TempDir dir: File) = runBlocking {
        val namespaces = listOf(
            Triple("scripts:global", "g-script", "global-content"),
            Triple("scripts:character:c1", "c-script", "character-content"),
            Triple("scripts:preset:p1", "p-script", "preset-content"),
            Triple("scripts:worldbook:w1", "w-script", "worldbook-content"),
        )
        val documents = buildJsonArray {
            namespaces.forEachIndexed { index, (namespace, id, content) ->
                add(buildJsonObject {
                    put("extensionId", "tavern_helper")
                    put("namespace", namespace)
                    put("revision", index + 1)
                    putJsonObject("document") {
                        putJsonArray("scripts") {
                            add(buildJsonObject {
                                put("type", "script")
                                put("id", id)
                                put("name", id)
                                put("enabled", true)
                                put("info", "note-$id")
                                put("content", content)
                                putJsonObject("button") {
                                    put("enabled", true)
                                    putJsonArray("buttons") {
                                        add(buildJsonObject {
                                            put("name", "btn-$id")
                                            put("visible", true)
                                        })
                                    }
                                }
                            })
                        }
                    }
                })
            }
        }
        val srcStore = RecoverableBlobStore(File(dir, "src/storage"), StubClock)
        val srcPersistence = RecoverableRuntimeStatePersistence(srcStore)
        srcPersistence.save("extension-documents", documents.toString().toByteArray(Charsets.UTF_8))
        // Other runtime state ensures the script document shares the same streaming backup path.
        srcPersistence.save("other-state", "{\"hp\":42}".toByteArray(Charsets.UTF_8))

        val zipBytes = ByteArrayOutputStream().also { out ->
            val exporter = ZipBackupService(srcStore, File(dir, "src/stage"), clock = StubClock)
            val report = (exporter.export(out, BackupExportOptions(includeSecrets = false)) as DomainResult.Ok).value
            assertTrue(report.restoredKeys >= 2)
        }.toByteArray()

        val dstStore = RecoverableBlobStore(File(dir, "dst/storage"), StubClock)
        val restorer = ZipBackupService(dstStore, File(dir, "dst/stage"), clock = StubClock)
        assertTrue(restorer.restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.OVERWRITE) is DomainResult.Ok)

        val dstPersistence = RecoverableRuntimeStatePersistence(dstStore)
        val restoredBytes = dstPersistence.load("extension-documents")
        assertTrue(restoredBytes != null)
        val restored = Json.parseToJsonElement(restoredBytes!!.decodeToString()).jsonArray
        assertEquals(
            namespaces.map { it.first }.toSet(),
            restored.map { it.jsonObject.getValue("namespace").jsonPrimitive.content }.toSet(),
        )
        for ((namespace, id, content) in namespaces) {
            val doc = restored.first { it.jsonObject.getValue("namespace").jsonPrimitive.content == namespace }
            val script = doc.jsonObject.getValue("document").jsonObject.getValue("scripts").jsonArray.single().jsonObject
            assertEquals(id, script.getValue("id").jsonPrimitive.content)
            assertEquals(content, script.getValue("content").jsonPrimitive.content)
            assertEquals("note-$id", script.getValue("info").jsonPrimitive.content)
            val button = script.getValue("button").jsonObject.getValue("buttons").jsonArray.single().jsonObject
            assertEquals("btn-$id", button.getValue("name").jsonPrimitive.content)
            assertEquals("true", button.getValue("visible").jsonPrimitive.content)
        }
        assertEquals("{\"hp\":42}", dstPersistence.load("other-state")?.decodeToString())
    }
}
