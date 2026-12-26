package com.stmini.core.runtime.xiaobaix.tasks

import com.stmini.core.model.ChatId
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ExtensionDocumentStore
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.RuntimeStatePersistencePort
import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch6XiaobaiScheduledTasksTest {
    private class MemoryPersistence : RuntimeStatePersistencePort {
        val data = linkedMapOf<String, ByteArray>()
        override suspend fun load(key: String): ByteArray? = data[key]?.copyOf()
        override suspend fun save(key: String, bytes: ByteArray) { data[key] = bytes.copyOf() }
        override suspend fun delete(key: String) { data.remove(key) }
    }

    private fun task(
        id: String,
        name: String = id,
        scope: XiaobaiScheduledTaskScope = XiaobaiScheduledTaskScope.GLOBAL,
        ownerId: String = "",
        commands: String = "/echo " + id,
        interval: Int = 1,
        trigger: XiaobaiScheduledTaskTrigger = XiaobaiScheduledTaskTrigger.AFTER_AI,
        floorType: XiaobaiScheduledTaskFloorType = XiaobaiScheduledTaskFloorType.ALL,
        skipFirst: Boolean = false,
        maxRuns: Int? = null,
        order: Int = 0,
        enabled: Boolean = true,
        rawExtra: JsonObject = JsonObject(emptyMap()),
    ) = XiaobaiScheduledTask(
        id = id,
        name = name,
        scope = scope,
        ownerId = ownerId,
        enabled = enabled,
        commands = commands,
        intervalTurns = interval,
        triggerType = trigger,
        floorType = floorType,
        skipFirstTurn = skipFirst,
        maxRuns = maxRuns,
        order = order,
        rawExtra = rawExtra,
    )

    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(15_000) { block() } }

    @Test
    fun `three scopes persist independently survive store reload and reject blank owners`() = run {
        val persistence = MemoryPersistence()
        val store = ExtensionDocumentStoreImpl(persistence)
        val service = XiaobaiScheduledTasksService(store)
        val global = service.saveTask(task("g1", "全局任务", scope = XiaobaiScheduledTaskScope.GLOBAL))
        assertTrue(global is DomainResult.Ok)
        val character = service.saveTask(task("c1", "角色任务", scope = XiaobaiScheduledTaskScope.CHARACTER, ownerId = "char-1"))
        assertTrue(character is DomainResult.Ok)
        val preset = service.saveTask(task("p1", "预设任务", scope = XiaobaiScheduledTaskScope.PRESET, ownerId = "preset-1"))
        assertTrue(preset is DomainResult.Ok)

        val globalDoc = (store.read(XiaobaiScheduledTasksNamespaces.EXTENSION_ID, XiaobaiScheduledTasksNamespaces.GLOBAL, 0L) as DomainResult.Ok).value
        assertNotNull(globalDoc)
        assertEquals(1, (globalDoc!!.root as JsonObject)["tasks"]!!.jsonArray.size)
        val characterNamespace = XiaobaiScheduledTasksNamespaces.of(XiaobaiScheduledTaskScope.CHARACTER, "char-1")
        assertTrue(characterNamespace.startsWith("xiaobaix_scheduled_tasks_character_"))
        assertEquals(1, ((store.read(XiaobaiScheduledTasksNamespaces.EXTENSION_ID, characterNamespace, 0L) as DomainResult.Ok).value!!.root as JsonObject)["tasks"]!!.jsonArray.size)

        assertTrue(service.listTasks(XiaobaiScheduledTaskScope.CHARACTER, "char-2") is DomainResult.Ok)
        assertTrue((service.listTasks(XiaobaiScheduledTaskScope.CHARACTER, "char-2") as DomainResult.Ok).value.isEmpty())
        assertTrue((service.listTasks(XiaobaiScheduledTaskScope.PRESET, "preset-2") as DomainResult.Ok).value.isEmpty())
        assertTrue(service.saveTask(task("bad", scope = XiaobaiScheduledTaskScope.CHARACTER, ownerId = " ")) is DomainResult.Err)
        assertTrue(service.listTasks(XiaobaiScheduledTaskScope.PRESET, "") is DomainResult.Err)

        val reloaded = XiaobaiScheduledTasksService(ExtensionDocumentStoreImpl(persistence))
        assertEquals(listOf("g1"), (reloaded.listTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value.map { it.id })
        assertEquals(listOf("c1"), (reloaded.listTasks(XiaobaiScheduledTaskScope.CHARACTER, "char-1") as DomainResult.Ok).value.map { it.id })
        assertEquals(listOf("p1"), (reloaded.listTasks(XiaobaiScheduledTaskScope.PRESET, "preset-1") as DomainResult.Ok).value.map { it.id })
        val globalSnapshot = (store.readSnapshot(XiaobaiScheduledTasksNamespaces.EXTENSION_ID, XiaobaiScheduledTasksNamespaces.GLOBAL, 0L) as DomainResult.Ok).value
        assertTrue(store.delete(XiaobaiScheduledTasksNamespaces.EXTENSION_ID, XiaobaiScheduledTasksNamespaces.GLOBAL, 0L, globalSnapshot.revision) is DomainResult.Ok)
        assertTrue((store.read(XiaobaiScheduledTasksNamespaces.EXTENSION_ID, XiaobaiScheduledTasksNamespaces.GLOBAL, 0L) as DomainResult.Ok).value == null)
        val afterDelete = XiaobaiScheduledTasksService(ExtensionDocumentStoreImpl(persistence))
        assertTrue((afterDelete.listTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value.isEmpty())
    }

    @Test
    fun `deterministic merge order floor intervals skip first max runs and per chat isolation`() = run {
        val service = XiaobaiScheduledTasksService(ExtensionDocumentStoreImpl())
        service.saveTask(task("g5", scope = XiaobaiScheduledTaskScope.GLOBAL, order = 5))
        service.saveTask(task("g1", scope = XiaobaiScheduledTaskScope.GLOBAL, order = 1))
        service.saveTask(task("p0", scope = XiaobaiScheduledTaskScope.PRESET, ownerId = "preset-1", order = 0))
        service.saveTask(task("c-5", scope = XiaobaiScheduledTaskScope.CHARACTER, ownerId = "char-1", order = -5))
        val context = XiaobaiTaskTriggerContext(
            chatId = ChatId("chat-a"),
            trigger = XiaobaiScheduledTaskTrigger.AFTER_AI,
            floor = 1,
            totalFloors = 2,
            userFloors = 1,
            aiFloors = 1,
            characterId = "char-1",
            presetId = "preset-1",
        )
        val report = (service.trigger(context) { task, _ -> DomainResult.Ok("ok:" + task.id) } as DomainResult.Ok).value
        assertEquals(listOf("g1", "g5", "p0", "c-5"), report.executions.map { it.task.id })
        assertEquals(listOf("ok:g1", "ok:g5", "ok:p0", "ok:c-5"), report.executions.map { it.output })
        assertEquals(1, (service.listTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value.first { it.id == "g1" }.runCount)
    }

    @Test
    fun `floor type intervals skip first max runs duplicate dedupe and chat isolation`() = run {
        val service = XiaobaiScheduledTasksService(ExtensionDocumentStoreImpl())
        service.saveTask(task("all2", floorType = XiaobaiScheduledTaskFloorType.ALL, interval = 2, maxRuns = 1))
        service.saveTask(task("user1", floorType = XiaobaiScheduledTaskFloorType.USER, interval = 1, skipFirst = true))
        service.saveTask(task("ai2", floorType = XiaobaiScheduledTaskFloorType.AI, interval = 2))

        fun ctx(chat: String, floor: Int, total: Int, user: Int, ai: Int) = XiaobaiTaskTriggerContext(
            chatId = ChatId(chat),
            trigger = XiaobaiScheduledTaskTrigger.AFTER_AI,
            floor = floor,
            totalFloors = total,
            userFloors = user,
            aiFloors = ai,
        )
        val first = (service.trigger(ctx("chat-a", 1, 2, 1, 1)) { _, _ -> DomainResult.Ok(null) } as DomainResult.Ok).value
        assertEquals(listOf("all2"), first.executions.map { it.task.id })
        val second = (service.trigger(ctx("chat-a", 3, 4, 2, 2)) { _, _ -> DomainResult.Ok(null) } as DomainResult.Ok).value
        assertEquals(listOf("user1", "ai2"), second.executions.map { it.task.id })
        val duplicate = (service.trigger(ctx("chat-a", 3, 4, 2, 2)) { _, _ -> DomainResult.Ok(null) } as DomainResult.Ok).value
        assertTrue(duplicate.duplicateSkipped)
        assertTrue(duplicate.executions.isEmpty())
        val otherChat = (service.trigger(ctx("chat-b", 3, 4, 2, 2)) { _, _ -> DomainResult.Ok(null) } as DomainResult.Ok).value
        assertEquals(listOf("user1", "ai2"), otherChat.executions.map { it.task.id })
        val allTask = (service.listTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value.first { it.id == "all2" }
        assertEquals(1, allTask.runCount)
        val userTask = (service.listTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value.first { it.id == "user1" }
        assertEquals(2, userTask.runCount)
    }

    @Test
    fun `reentrant trigger is skipped and task count per trigger is bounded`() = run {
        val service = XiaobaiScheduledTasksService(ExtensionDocumentStoreImpl(), maxTasksPerTrigger = 2)
        service.saveTask(task("r1", trigger = XiaobaiScheduledTaskTrigger.MANUAL))
        // MANUAL tasks never fire from events; use AFTER_AI for reentrancy validation.
        service.saveTask(task("r2", trigger = XiaobaiScheduledTaskTrigger.AFTER_AI, order = 0))
        service.saveTask(task("r3", trigger = XiaobaiScheduledTaskTrigger.AFTER_AI, order = 1))
        service.saveTask(task("r4", trigger = XiaobaiScheduledTaskTrigger.AFTER_AI, order = 2))
        service.saveTask(task("r5", trigger = XiaobaiScheduledTaskTrigger.AFTER_AI, order = 3))

        var nestedReport: XiaobaiTaskTriggerReport? = null
        val context = XiaobaiTaskTriggerContext(ChatId("chat-reentrant"), XiaobaiScheduledTaskTrigger.AFTER_AI, floor = 1, totalFloors = 2, userFloors = 1, aiFloors = 1)
        val outer = (service.trigger(context) { task, _ ->
            if (task.id == "r2") {
                val nested = service.trigger(context.copy(floor = 99)) { _, _ -> DomainResult.Ok("nested") }
                nestedReport = (nested as DomainResult.Ok).value
            }
            DomainResult.Ok("outer:" + task.id)
        } as DomainResult.Ok).value
        assertEquals(2, outer.executions.size)
        assertEquals(listOf("r2", "r3"), outer.executions.map { it.task.id })
        assertEquals(2, outer.truncatedCount)
        assertNotNull(nestedReport)
        assertTrue(nestedReport!!.reentrantSkipped)
        assertTrue(nestedReport!!.executions.isEmpty())
        val r4 = (service.listTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value.first { it.id == "r4" }
        assertEquals(0, r4.runCount)
    }

    @Test
    fun `manual run increments run count and respects max runs`() = run {
        val service = XiaobaiScheduledTasksService(ExtensionDocumentStoreImpl())
        service.saveTask(task("manual-1", trigger = XiaobaiScheduledTaskTrigger.MANUAL, maxRuns = 1, commands = "/echo manual"))
        val ran = service.runTaskNow(
            scope = XiaobaiScheduledTaskScope.GLOBAL,
            ownerId = "",
            taskId = "manual-1",
            chatId = ChatId("chat-1"),
            floor = 4,
        ) { _, commands -> DomainResult.Ok("ran:" + commands) }
        assertTrue(ran is DomainResult.Ok)
        val execution = (ran as DomainResult.Ok).value
        assertEquals("ran:/echo manual", execution.output)
        assertEquals(4, execution.task.lastTriggeredFloor)
        assertEquals(1, execution.task.runCount)
        val again = service.runTaskNow(XiaobaiScheduledTaskScope.GLOBAL, "", "manual-1", ChatId("chat-1"), floor = 5)
        assertTrue(again is DomainResult.Err)
        val missing = service.runTaskNow(XiaobaiScheduledTaskScope.GLOBAL, "", "missing", ChatId("chat-1"))
        assertTrue(missing is DomainResult.Err)
    }

    @Test
    fun `json export import roundtrip preserves littlewhitebox field names and unknown fields`() = run {
        val service = XiaobaiScheduledTasksService(ExtensionDocumentStoreImpl())
        val extra = buildJsonObject {
            put("x", buildJsonObject { put("presetStart", true) })
            put("customField", JsonPrimitive("保留字段"))
        }
        service.saveTask(
            task(
                id = "j1",
                name = "导入任务",
                commands = "/echo hi",
                interval = 3,
                floorType = XiaobaiScheduledTaskFloorType.USER,
                skipFirst = true,
                maxRuns = 5,
                order = 2,
                rawExtra = extra,
            ),
        )
        val exported = (service.exportScopeJson(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value
        assertTrue(exported.contains("\"interval\": 3"))
        assertTrue(exported.contains("\"intervalTurns\": 3"))
        assertTrue(exported.contains("\"triggerTiming\": \"after_ai\""))
        assertTrue(exported.contains("\"disabled\": false"))
        assertTrue(exported.contains("customField"))
        assertTrue(exported.contains("presetStart"))

        val littleWhiteBoxJson = """
            [
              {"id":"lb-1","name":"旧任务","commands":"/echo old","interval":4,"triggerTiming":"after_user","disabled":true,"floorType":"llm","skipFirst":true,"maxRuns":2,"x":{"presetStart":true}},
              {"name":"手动任务","interval":0,"triggerTiming":"after_ai","commands":"/echo m"}
            ]
        """.trimIndent()
        val importedResult = service.importScopeJson(XiaobaiScheduledTaskScope.CHARACTER, "char-9", littleWhiteBoxJson)
        assertTrue(importedResult is DomainResult.Ok)
        val imported = (importedResult as DomainResult.Ok).value
        assertEquals(2, imported.size)
        val first = imported.first { it.id == "lb-1" }
        assertEquals(4, first.intervalTurns)
        assertEquals(XiaobaiScheduledTaskTrigger.AFTER_USER, first.triggerType)
        assertFalse(first.enabled)
        assertEquals(XiaobaiScheduledTaskFloorType.AI, first.floorType)
        assertTrue(first.skipFirstTurn)
        assertEquals(2, first.maxRuns)
        assertTrue((first.rawExtra["x"] as? JsonObject)?.get("presetStart") != null)
        val manual = imported.first { it.name == "手动任务" }
        assertEquals(XiaobaiScheduledTaskTrigger.MANUAL, manual.triggerType)
        assertEquals(1, manual.intervalTurns)

        val wrapped = """{"tasks":[{"id":"wrapped-1","name":"封装任务","commands":"/echo","interval":2,"triggerTiming":"chat_changed"}]}"""
        val wrappedImported = (service.importScopeJson(XiaobaiScheduledTaskScope.PRESET, "preset-9", wrapped, replace = true) as DomainResult.Ok).value
        assertEquals(1, wrappedImported.size)
        assertEquals(XiaobaiScheduledTaskTrigger.ON_CHAT_CHANGED, wrappedImported.single().triggerType)

        val roundtripService = XiaobaiScheduledTasksService(ExtensionDocumentStoreImpl())
        assertTrue(roundtripService.importScopeJson(XiaobaiScheduledTaskScope.GLOBAL, "", exported, replace = true) is DomainResult.Ok)
        val roundtripped = (roundtripService.listTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value.single()
        assertEquals("j1", roundtripped.id)
        assertEquals("导入任务", roundtripped.name)
        assertEquals("/echo hi", roundtripped.commands)
        assertEquals(3, roundtripped.intervalTurns)
        assertEquals(XiaobaiScheduledTaskFloorType.USER, roundtripped.floorType)
        assertTrue(roundtripped.skipFirstTurn)
        assertEquals(5, roundtripped.maxRuns)
        assertEquals("保留字段", roundtripped.rawExtra["customField"]?.jsonPrimitive?.content)
        assertTrue(service.importScopeJson(XiaobaiScheduledTaskScope.GLOBAL, "", "not-json") is DomainResult.Err)
    }

    @Test
    fun `scope task capacity is bounded without infinite loops`() = run {
        var sequence = 0
        val service = XiaobaiScheduledTasksService(
            documents = ExtensionDocumentStoreImpl(),
            maxTasksPerScope = 2,
            idGenerator = { "task-" + (++sequence) },
        )
        assertTrue(service.saveTask(task("", name = "A")) is DomainResult.Ok)
        assertTrue(service.saveTask(task("", name = "B")) is DomainResult.Ok)
        assertTrue(service.saveTask(task("", name = "C")) is DomainResult.Err)
        val tasks = (service.listTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value
        assertEquals(2, tasks.size)
        assertEquals(2, tasks.map { it.id }.toSet().size)
    }
}
