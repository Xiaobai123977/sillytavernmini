package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.ChatId
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.VariableScopeKind
import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import com.stmini.core.runtime.ScopedVariableRepositoryImpl
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch6XiaobaiState2EngineTest {
    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(15_000) { block() } }
    private fun obj(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject = JsonObject(linkedMapOf(*pairs))

    @Test fun parsesStructuredJsonAndLineDslAndExecutesAllMutationTypes() {
        val engine = XiaobaiState2Engine()
        val start = obj(
            "hp" to JsonPrimitive(10),
            "flag" to JsonPrimitive(false),
            "items" to JsonArray(listOf(JsonPrimitive("apple"), JsonPrimitive("pear"))),
            "stats" to obj("atk" to JsonPrimitive(5)),
            "temp" to JsonPrimitive(1),
        )
        val text = listOf(
            "set player.name = \"Ada\"",
            "add hp 5",
            "sub hp 3",
            "mul hp 2",
            "div hp 4",
            "toggle flag",
            "push items orange",
            "remove items apple",
            "merge stats {\"def\":2}",
            "clamp hp 0 10",
            "delete temp",
            "add player.level 1",
        ).joinToString("\n")
        val ops = engine.parseResponse(text)
        assertTrue(ops is DomainResult.Ok<*>, ops.toString())
        val outcome = engine.execute(start, (ops as DomainResult.Ok).value)
        assertTrue(outcome.rejected.isEmpty(), outcome.diagnostics.toString())
        assertEquals(12, outcome.applied.size)
        assertEquals(JsonPrimitive(6), outcome.state["hp"])
        assertEquals(JsonPrimitive(true), outcome.state["flag"])
        assertEquals(JsonArray(listOf(JsonPrimitive("pear"), JsonPrimitive("orange"))), outcome.state["items"])
        assertEquals(JsonPrimitive(2), (outcome.state["stats"] as JsonObject)["def"])
        assertEquals(JsonPrimitive(1), (outcome.state["player"] as JsonObject)["level"])
        assertEquals("Ada", ((outcome.state["player"] as JsonObject)["name"] as JsonPrimitive).content)
        assertFalse(outcome.state.containsKey("temp"))
        assertTrue(outcome.changedPaths.contains("hp"))
        // input snapshot is never mutated
        assertEquals(JsonPrimitive(10), start["hp"])

        // JSON op array + flat path map + compound assignment
        val jsonOps = engine.parseResponse("""[{"op":"set","path":"a.b","value":2},{"op":"add","path":"a.b","value":3}]""")
        val jsonOutcome = engine.execute(JsonObject(emptyMap()), (jsonOps as DomainResult.Ok).value)
        assertEquals(JsonPrimitive(5), (jsonOutcome.state["a"] as JsonObject)["b"])
        val flat = engine.parseResponse("""{"player.hp": 30}""")
        assertEquals(1, (flat as DomainResult.Ok).value.size)
        val compound = engine.parseResponse("hp += 4\nhp *= 2")
        val compoundOutcome = engine.execute(obj("hp" to JsonPrimitive(3)), (compound as DomainResult.Ok).value)
        assertEquals(JsonPrimitive(14), compoundOutcome.state["hp"])
    }

    @Test fun extractsInlineState2AndUpdateVariableBlocks() {
        val engine = XiaobaiState2Engine()
        val message = """
            叙述文字
            <state2>
            set hp = 90
            add exp 10
            </state2>
            中间文字
            <UpdateVariable>
            {"op":"push","path":"bag","value":"药水"}
            </UpdateVariable>
        """.trimIndent()
        val blocks = engine.extractState2Blocks(message)
        assertEquals(2, blocks.size)
        val result = engine.executeText(obj("hp" to JsonPrimitive(100)), message)
        assertTrue(result is DomainResult.Ok<*>, result.toString())
        val outcome = (result as DomainResult.Ok).value
        assertEquals(JsonPrimitive(90), outcome.state["hp"])
        assertEquals(JsonPrimitive(10), outcome.state["exp"])
        assertEquals(JsonArray(listOf(JsonPrimitive("药水"))), outcome.state["bag"])

        // Markdown fences around JSON are tolerated
        val fenced = engine.parseResponse("<state2>\n" + "\u0060\u0060\u0060json\n" + "{\"set\":{\"x\":1,\"y\":2}}" + "\n\u0060\u0060\u0060\n</state2>")
        assertTrue(fenced is DomainResult.Ok<*>)
        val merged = engine.execute(JsonObject(emptyMap()), (fenced as DomainResult.Ok).value)
        assertEquals(JsonPrimitive(1), merged.state["x"])
        assertEquals(JsonPrimitive(2), merged.state["y"])
    }

    @Test fun guardsEnforceTypeBoundsWildcardAndReadOnly() {
        val engine = XiaobaiState2Engine()
        val guards = listOf(
            State2Guard(path = "player.*.hp", type = "number", min = 0.0, max = 100.0),
            State2Guard(path = "secret", readOnly = true),
            State2Guard(path = "mood", type = "string", enumValues = listOf("平静", "愤怒"), maxLength = 4),
        )
        val start = obj("player" to obj("ada" to obj("hp" to JsonPrimitive(80))), "secret" to JsonPrimitive("x"))
        val ops = listOf(
            State2Operation("add", "player.ada.hp", JsonPrimitive(30)),
            State2Operation("sub", "player.ada.hp", JsonPrimitive(80)),
            State2Operation("set", "player.ada.hp", JsonPrimitive("not-number")),
            State2Operation("set", "player.ada.hp", JsonPrimitive("55")),
            State2Operation("set", "secret", JsonPrimitive("y")),
            State2Operation("set", "mood", JsonPrimitive("平静")),
            State2Operation("set", "mood", JsonPrimitive("未知")),
            State2Operation("clamp", "player.ada.hp", min = 0.0, max = 10.0),
            State2Operation("div", "player.ada.hp", JsonPrimitive(0)),
        )
        val outcome = engine.execute(start, ops, guards)
        assertEquals(4, outcome.applied.size, outcome.diagnostics.toString())
        assertEquals(5, outcome.rejected.size)
        assertEquals(listOf("rule_rejected", "rule_rejected", "rule_rejected", "rule_rejected", "division_by_zero"), outcome.rejected.map { it.errorCode })
        assertEquals(JsonPrimitive(10), ((outcome.state["player"] as JsonObject)["ada"] as JsonObject)["hp"])
        assertEquals("平静", ((outcome.state["mood"]) as JsonPrimitive).content)
        assertEquals("x", ((outcome.state["secret"]) as JsonPrimitive).content)

        val typed = engine.execute(JsonObject(emptyMap()), listOf(State2Operation("set", "player.bob.hp", JsonPrimitive("60"))), guards)
        assertEquals(JsonPrimitive(60), ((typed.state["player"] as JsonObject)["bob"] as JsonObject)["hp"])
    }

    @Test fun boundsOperationCountAndCheckpointHistory() {
        val engine = XiaobaiState2Engine(maxCheckpointsPerChat = 3, maxOperationsPerMessage = 4)
        val ops = (1..6).map { State2Operation("set", "v" + it, JsonPrimitive(it)) }
        val outcome = engine.execute(JsonObject(emptyMap()), ops)
        assertEquals(4, outcome.applied.size)
        assertEquals(2, outcome.rejected.size)
        assertTrue(outcome.rejected.all { it.errorCode == "too_many_ops" })

        val tooManyText = (1..6).joinToString("\n") { "set k" + it + " = " + it }
        assertTrue(engine.parseResponse(tooManyText) is DomainResult.Err)

        for (i in 1..5) {
            engine.appendCheckpoint("chat-1", "m" + i, "0", obj("step" to JsonPrimitive(i)))
        }
        assertEquals(3, engine.checkpoints("chat-1").size)
        assertEquals("m3", engine.checkpoints("chat-1").first().messageId)
        assertEquals("m5", engine.latestCheckpoint("chat-1")?.messageId)
        assertNotNull(engine.findCheckpoint("chat-1", "m4", "0"))
        assertNull(engine.findCheckpoint("chat-1", "m1", "0"))
    }

    @Test fun swipeAndFloorAlignmentRestoreOrRequestRebuild() {
        val engine = XiaobaiState2Engine()
        engine.appendCheckpoint("chat", "m1", "0", obj("hp" to JsonPrimitive(10)))
        engine.appendCheckpoint("chat", "m2", "0", obj("hp" to JsonPrimitive(20)))
        engine.appendCheckpoint("chat", "m2", "1", obj("hp" to JsonPrimitive(25)))

        val exact = engine.alignSwipe("chat", "m2", "1", obj("hp" to JsonPrimitive(99)))
        assertTrue(exact.aligned)
        assertFalse(exact.needsRebuild)
        assertEquals(JsonPrimitive(25), exact.state["hp"])
        assertEquals("m2", exact.restoredFromMessageId)

        val unseen = engine.alignSwipe("chat", "m2", "2", obj("hp" to JsonPrimitive(99)))
        assertFalse(unseen.aligned)
        assertTrue(unseen.needsRebuild)
        assertEquals(JsonPrimitive(10), unseen.state["hp"])
        assertEquals("m1", unseen.restoredFromMessageId)

        val deleted = engine.alignAfterDeleteFloors("chat", listOf("m2"), obj("hp" to JsonPrimitive(99)))
        assertTrue(deleted.aligned)
        assertEquals(JsonPrimitive(25), deleted.state["hp"])
        assertEquals(2, engine.checkpoints("chat").size)
        assertTrue(engine.checkpoints("chat").all { it.messageId == "m2" })
        assertTrue(deleted.diagnostics.any { it.contains("已删除楼层") })
    }

    @Test fun rebuildPreviewIsNonMutatingAndProducesStepsAndDiffs() {
        val engine = XiaobaiState2Engine()
        val initial = obj("hp" to JsonPrimitive(10), "name" to JsonPrimitive("旅行者"))
        val r1Text = "<state2>\nset hp = 20\nset mood = \"开心\"\n</state2>"
        val records = listOf(
            State2RebuildRecord(messageId = "m1", swipeId = "0", floor = 0, text = r1Text),
            State2RebuildRecord(messageId = "m2", swipeId = "0", floor = 1, operations = listOf(
                State2Operation("add", "hp", JsonPrimitive(5)),
                State2Operation("delete", "name"),
            )),
            State2RebuildRecord(messageId = "m3", swipeId = "0", floor = 2, text = "set hp = 999"),
        )
        val guards = listOf(State2Guard(path = "hp", type = "number", min = 0.0, max = 100.0))
        val result = engine.previewRebuild(initial, guards, records)
        assertTrue(result is DomainResult.Ok<*>, result.toString())
        val preview = (result as DomainResult.Ok).value
        assertEquals(3, preview.steps.size)
        assertEquals(JsonPrimitive(10), preview.before["hp"])
        assertEquals(JsonPrimitive(25), preview.after["hp"])
        assertEquals(JsonPrimitive("开心"), preview.after["mood"])
        assertFalse(preview.after.containsKey("name"))
        assertEquals(1, preview.steps[2].rejectedCount)
        assertTrue(preview.steps[2].diagnostics.isNotEmpty())
        val hpDiff = preview.diffs.first { it.path == "hp" }
        assertEquals(VariableDiffKind.MODIFIED, hpDiff.kind)
        assertEquals(JsonPrimitive(10), hpDiff.oldValue)
        assertEquals(JsonPrimitive(25), hpDiff.newValue)
        assertTrue(preview.diffs.any { it.path == "mood" && it.kind == VariableDiffKind.ADDED })
        assertTrue(preview.diffs.any { it.path == "name" && it.kind == VariableDiffKind.REMOVED })
        // initial snapshot unchanged
        assertEquals(JsonPrimitive(10), initial["hp"])
    }

    @Test fun persistentCheckpointsSurviveRollbackAndPreserveSiblings() = run {
        val docs = ExtensionDocumentStoreImpl()
        val repo = ScopedVariableRepositoryImpl()
        val service = XiaobaiStateService(docs, repo)
        val scope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("persist-chat"))
        val seed = RawJsonDocument.fromJsonString("""{"opaque":{"keep":true},"lwb-state3":{"v":3}}""")
        assertTrue(repo.write(scope, 2, 0, seed) is DomainResult.Ok<*>)
        val engine = XiaobaiState2Engine(service, maxCheckpointsPerChat = 2)

        val saved = engine.saveState(scope, 2, obj("hp" to JsonPrimitive(50)), listOf(State2Guard("hp", "number", 0.0, 100.0)))
        assertTrue(saved is DomainResult.Ok<*>, saved.toString())
        val loaded = engine.loadState(scope, 2)
        assertEquals(JsonPrimitive(50), (loaded as DomainResult.Ok).value?.get("hp"))

        val cp1 = engine.persistCheckpoint(scope, 2, "persist-chat", "m1", "0", obj("hp" to JsonPrimitive(50)), floor = 1)
        assertTrue(cp1 is DomainResult.Ok<*>, cp1.toString())
        engine.persistCheckpoint(scope, 2, "persist-chat", "m2", "0", obj("hp" to JsonPrimitive(70)), floor = 2)
        engine.persistCheckpoint(scope, 2, "persist-chat", "m3", "1", obj("hp" to JsonPrimitive(80)), floor = 3)
        val listed = engine.loadPersistedCheckpoints(scope, 2)
        assertEquals(2, (listed as DomainResult.Ok).value.size)

        val rollbackId = (cp1 as DomainResult.Ok).value.id
        // cp1 was trimmed out (limit 2), so rollback must reject cleanly
        assertTrue(engine.rollbackToCheckpoint(scope, 2, rollbackId) is DomainResult.Err)

        val remaining = engine.loadPersistedCheckpoints(scope, 2)
        val latestId = (remaining as DomainResult.Ok).value.last().id
        val rolled = engine.rollbackToCheckpoint(scope, 2, latestId)
        assertTrue(rolled is DomainResult.Ok<*>, rolled.toString())
        assertEquals(JsonPrimitive(80), ((rolled as DomainResult.Ok).value)["hp"])

        val root = (repo.read(scope, 2) as DomainResult.Ok).value.data.root as JsonObject
        assertEquals(JsonPrimitive(true), (root["opaque"] as JsonObject)["keep"])
        assertEquals(JsonPrimitive(3), (root["lwb-state3"] as JsonObject)["v"])
        val docState = ((root[XiaobaiStateService.STATE2_NAMESPACE] as JsonObject)["state"]) as JsonObject
        assertEquals(JsonPrimitive(80), docState["hp"])
    }

    @Test fun serviceAlignsSwipeAndDeletesFloorsPersistently() = run {
        val docs = ExtensionDocumentStoreImpl()
        val repo = ScopedVariableRepositoryImpl()
        val service = XiaobaiStateService(docs, repo)
        val scope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("align-chat"))
        repo.write(scope, 3, 0, RawJsonDocument.fromJsonString("{}"))
        val doc = """{"version":2,"state":{"hp":1},"checkpoints":[
            {"id":"a","chatId":"align-chat","messageId":"m1","swipeId":"0","state":{"hp":10}},
            {"id":"b","chatId":"align-chat","messageId":"m2","swipeId":"0","state":{"hp":20}},
            {"id":"c","chatId":"align-chat","messageId":"m2","swipeId":"1","state":{"hp":30}}
        ]}"""
        assertTrue(service.writeState(scope, 3, XiaobaiStateService.STATE2_NAMESPACE, kotlinx.serialization.json.Json.parseToJsonElement(doc), 0L) is DomainResult.Ok<*>)

        val aligned = service.alignStateToSwipe(scope, 3, XiaobaiStateService.STATE2_NAMESPACE, "align-chat", "m2", "1")
        assertTrue(aligned is DomainResult.Ok<*>, aligned.toString())
        val exact = (aligned as DomainResult.Ok).value
        assertTrue(exact.aligned)
        assertEquals(JsonPrimitive(30), exact.state["hp"])
        val active = service.readActiveState(scope, 3, XiaobaiStateService.STATE2_NAMESPACE)
        assertEquals(JsonPrimitive(30), ((active as DomainResult.Ok).value)?.get("hp"))

        val missing = service.alignStateToSwipe(scope, 3, XiaobaiStateService.STATE2_NAMESPACE, "align-chat", "m3", "0")
        val missValue = (missing as DomainResult.Ok).value
        assertFalse(missValue.aligned)
        assertTrue(missValue.needsRebuild)
        assertEquals(JsonPrimitive(30), missValue.state["hp"])

        val deleted = service.alignStateAfterDeleteFloors(scope, 3, XiaobaiStateService.STATE2_NAMESPACE, "align-chat", listOf("m1"))
        val delValue = (deleted as DomainResult.Ok).value
        assertTrue(delValue.aligned)
        assertEquals(JsonPrimitive(10), delValue.state["hp"])
        val points = (service.listCheckpoints(scope, 3, XiaobaiStateService.STATE2_NAMESPACE) as DomainResult.Ok).value
        assertEquals(1, points.size)
        assertEquals("m1", (points.single()["messageId"] as JsonPrimitive).content)
    }
}
