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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class Batch6ScheduledTasksBackupTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1700000000000L }

    private fun taskJson(id: String, name: String, scope: String, owner: String = "", extra: Boolean = false): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("scope", scope)
        if (owner.isNotEmpty()) put("ownerId", owner)
        put("commands", "/echo " + id)
        put("interval", 3)
        put("triggerTiming", "after_ai")
        put("floorType", "llm")
        put("disabled", false)
        put("skipFirstTurn", true)
        put("maxRuns", 5)
        put("order", 2)
        put("runCount", 4)
        put("lastTriggeredFloor", 7)
        if (extra) putJsonObject("x") { put("presetStart", true) }
    }

    private fun seedDocuments(): String = buildJsonArray {
        add(buildJsonObject {
            put("extensionId", "xiaobaix")
            put("namespace", "xiaobaix_scheduled_tasks_global")
            put("revision", 2)
            putJsonObject("document") {
                put("version", 1)
                put("scope", "global")
                putJsonArray("tasks") { add(taskJson("g1", "全局提醒", "global", extra = true)) }
            }
        })
        add(buildJsonObject {
            put("extensionId", "xiaobaix")
            put("namespace", "xiaobaix_scheduled_tasks_character_c1")
            put("revision", 1)
            putJsonObject("document") {
                put("version", 1)
                put("scope", "character")
                put("ownerId", "c1")
                putJsonArray("tasks") { add(taskJson("c1-task", "角色任务", "character", "c1")) }
            }
        })
        add(buildJsonObject {
            put("extensionId", "xiaobaix")
            put("namespace", "xiaobaix_scheduled_tasks_preset_p1")
            put("revision", 1)
            putJsonObject("document") {
                put("version", 1)
                put("scope", "preset")
                put("ownerId", "p1")
                putJsonArray("tasks") { add(taskJson("p1-task", "预设任务", "preset", "p1")) }
            }
        })
        add(buildJsonObject {
            put("extensionId", "xiaobaix")
            put("namespace", "xiaobaix_scheduled_tasks_runtime")
            put("revision", 1)
            putJsonObject("document") {
                put("version", 1)
                putJsonObject("chats") {
                    putJsonObject("chat-1") {
                        put("totalTurns", 8)
                        put("userTurns", 4)
                        put("aiTurns", 4)
                        put("lastEventFloor", 7)
                        put("lastTrigger", "after_ai")
                        put("updatedAtEpochMs", 1700000000000L)
                        putJsonArray("processedKeys") { add(kotlinx.serialization.json.JsonPrimitive("after_ai:7")) }
                        putJsonObject("taskStates") {
                            putJsonObject("global::g1") {
                                put("lastEventKey", "after_ai:7")
                                put("lastFloor", 4)
                                put("lastTrigger", "after_ai")
                                put("runs", 4)
                            }
                        }
                    }
                }
            }
        })
        add(buildJsonObject {
            put("extensionId", "xiaobaix")
            put("namespace", "xiaobaix_message_templates")
            put("revision", 1)
            putJsonObject("document") {
                put("version", 1)
                putJsonArray("templates") {
                    add(buildJsonObject {
                        put("id", "tpl-1")
                        put("name", "状态栏模板")
                        put("scope", "user")
                        put("kind", "status_block")
                        put("content", "[状态]HP: [[hp]] 心情: {{mood}}[/状态]")
                        put("enabled", true)
                        put("updatedAtEpochMs", 1700000000000L)
                        putJsonObject("defaultFields") {
                            put("hp", "100")
                            put("mood", "平静")
                        }
                    })
                }
            }
        })
    }.toString()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `zip backup roundtrips xiaobaix scheduled tasks templates and runtime with archive version 1`(@TempDir dir: File) = runBlocking {
        val sourceDocuments = seedDocuments()
        val srcStore = RecoverableBlobStore(File(dir, "src/storage"), StubClock)
        val srcPersistence = RecoverableRuntimeStatePersistence(srcStore)
        srcPersistence.save("extension-documents", sourceDocuments.toByteArray(Charsets.UTF_8))
        srcPersistence.save("xiaoBaiX-settings", """{"enabled":true}""".toByteArray(Charsets.UTF_8))

        val zipBytes = ByteArrayOutputStream().also { out ->
            val exporter = ZipBackupService(srcStore, File(dir, "src/stage"), clock = StubClock)
            val report = (exporter.export(out, BackupExportOptions(includeSecrets = false)) as DomainResult.Ok).value
            assertEquals(2, report.restoredKeys)
        }.toByteArray()

        var manifest: JsonObject? = null
        val entryNames = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryNames += entry.name
                if (entry.name == ZipBackupService.MANIFEST_NAME) {
                    manifest = Json.parseToJsonElement(zis.readBytes().toString(Charsets.UTF_8)).jsonObject
                }
                zis.closeEntry()
            }
        }
        assertNotNull(manifest)
        assertEquals(ZipBackupService.BACKUP_KIND, manifest!!.getValue("kind").jsonPrimitive.content)
        assertEquals(1, manifest!!.getValue("version").jsonPrimitive.content.toInt())
        assertTrue(entryNames.any { it.startsWith("runtime/id_") }, entryNames.toString())

        // OVERWRITE restores all runtime namespaces byte-for-byte and removes stale keys.
        val dstStore = RecoverableBlobStore(File(dir, "dst/storage"), StubClock)
        dstStore.put("chat:stale-extra", "stale".toByteArray())
        val overwrite = ZipBackupService(dstStore, File(dir, "dst/stage"), clock = StubClock)
            .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.OVERWRITE)
        assertTrue(overwrite is DomainResult.Ok, overwrite.toString())
        val dstPersistence = RecoverableRuntimeStatePersistence(dstStore)
        val restoredBytes = dstPersistence.load("extension-documents")
        assertNotNull(restoredBytes)
        assertArrayEquals(sourceDocuments.toByteArray(Charsets.UTF_8), restoredBytes)
        assertEquals(null, dstStore.read("chat:stale-extra"))
        assertEquals("""{"enabled":true}""", dstPersistence.load("xiaoBaiX-settings")?.decodeToString())

        val restoredArray = Json.parseToJsonElement(restoredBytes!!.decodeToString()).jsonArray
        val namespaceMap = restoredArray.associate { item ->
            val obj = item.jsonObject
            obj.getValue("namespace").jsonPrimitive.content to obj.getValue("document").jsonObject
        }
        assertEquals(
            setOf(
                "xiaobaix_scheduled_tasks_global",
                "xiaobaix_scheduled_tasks_character_c1",
                "xiaobaix_scheduled_tasks_preset_p1",
                "xiaobaix_scheduled_tasks_runtime",
                "xiaobaix_message_templates",
            ),
            namespaceMap.keys,
        )
        val globalTask = namespaceMap.getValue("xiaobaix_scheduled_tasks_global")
            .getValue("tasks").jsonArray.single().jsonObject
        assertEquals("g1", globalTask.getValue("id").jsonPrimitive.content)
        assertEquals("/echo g1", globalTask.getValue("commands").jsonPrimitive.content)
        assertEquals("3", globalTask.getValue("interval").jsonPrimitive.content)
        assertTrue(globalTask.getValue("x").jsonObject.getValue("presetStart").jsonPrimitive.content == "true")
        val template = namespaceMap.getValue("xiaobaix_message_templates")
            .getValue("templates").jsonArray.single().jsonObject
        assertEquals("[状态]HP: [[hp]] 心情: {{mood}}[/状态]", template.getValue("content").jsonPrimitive.content)
        assertEquals("100", template.getValue("defaultFields").jsonObject.getValue("hp").jsonPrimitive.content)
        val chatRuntime = namespaceMap.getValue("xiaobaix_scheduled_tasks_runtime")
            .getValue("chats").jsonObject.getValue("chat-1").jsonObject
        assertEquals("8", chatRuntime.getValue("totalTurns").jsonPrimitive.content)
        assertEquals("after_ai:7", chatRuntime.getValue("processedKeys").jsonArray.single().jsonPrimitive.content)

        // MERGE restores the missing runtime document while preserving existing local blobs.
        val mergeStore = RecoverableBlobStore(File(dir, "merge/storage"), StubClock)
        mergeStore.put("chat:local", "keep".toByteArray())
        val merge = ZipBackupService(mergeStore, File(dir, "merge/stage"), clock = StubClock)
            .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.MERGE)
        assertTrue(merge is DomainResult.Ok)
        assertEquals("keep", mergeStore.read("chat:local")?.decodeToString())
        assertArrayEquals(sourceDocuments.toByteArray(Charsets.UTF_8), mergeStore.read("runtime.state.extension-documents"))

        // Existing local extension-documents are kept untouched in MERGE mode.
        val mergeLocal = RecoverableBlobStore(File(dir, "merge-local/storage"), StubClock)
        val localBytes = """[{"extensionId":"xiaobaix","namespace":"local-only","revision":1,"document":{"keep":true}}]""".toByteArray(Charsets.UTF_8)
        mergeLocal.put("runtime.state.extension-documents", localBytes)
        assertTrue(
            ZipBackupService(mergeLocal, File(dir, "merge-local/stage"), clock = StubClock)
                .restore(ByteArrayInputStream(zipBytes), BackupRestoreMode.MERGE) is DomainResult.Ok,
        )
        assertArrayEquals(localBytes, mergeLocal.read("runtime.state.extension-documents"))
    }

    @Test
    fun `archive version 1 with legacy data path still restores runtime extension documents`(@TempDir dir: File) = runBlocking {
        val bytes = seedDocuments().toByteArray(Charsets.UTF_8)
        val legacyManifest = buildJsonObject {
            put("kind", ZipBackupService.BACKUP_KIND)
            put("version", 1)
            put("exportedAtEpochMs", 1700000000000L)
            put("includeSecrets", false)
            putJsonArray("entries") {
                add(buildJsonObject {
                    put("key", "runtime.state.extension-documents")
                    put("path", "data/id_legacy.json")
                    put("size", bytes.size)
                    put("sha256", sha256(bytes))
                    put("stored", false)
                })
            }
            put("blobs", JsonArray(emptyList()))
            put("configs", JsonArray(emptyList()))
        }.toString().toByteArray(Charsets.UTF_8)
        val legacyZip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry(ZipBackupService.MANIFEST_NAME).apply { method = ZipEntry.DEFLATED })
                zos.write(legacyManifest)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("data/id_legacy.json").apply { method = ZipEntry.DEFLATED })
                zos.write(bytes)
                zos.closeEntry()
                zos.finish()
            }
        }.toByteArray()

        val dstStore = RecoverableBlobStore(File(dir, "legacy/storage"), StubClock)
        val restored = ZipBackupService(dstStore, File(dir, "legacy/stage"), clock = StubClock)
            .restore(ByteArrayInputStream(legacyZip), BackupRestoreMode.OVERWRITE)
        assertTrue(restored is DomainResult.Ok, restored.toString())
        assertArrayEquals(bytes, RecoverableRuntimeStatePersistence(dstStore).load("extension-documents"))
    }
}
