package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.ChatId
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmToolCall
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.VariableScopeKind
import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import com.stmini.core.runtime.ScopedVariableRepositoryImpl
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch6XiaobaiState3EngineTest {
    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(15_000) { block() } }
    private fun compile(engine: XiaobaiState3Engine, text: String): State3Definition {
        val result = engine.compileDefinition(text)
        assertTrue(result is DomainResult.Ok<*>, result.toString())
        return (result as DomainResult.Ok).value
    }
    private fun json(text: String): JsonObject = kotlinx.serialization.json.Json.parseToJsonElement(text) as JsonObject

    private val heroDefinition = """
        {
          "id": "hero",
          "title": "角色状态",
          "version": 3,
          "fields": [
            {"key": "hp", "type": "number", "default": 100, "min": 0, "max": 100, "label": "生命"},
            {"key": "maxHp", "type": "number", "default": 100, "min": 1, "label": "生命上限"},
            {"key": "mood", "type": "string", "default": "平静", "enum": ["平静", "愤怒", "紧张"], "maxLength": 10, "label": "心情"},
            {"key": "alive", "type": "boolean", "default": true, "label": "存活"},
            {"key": "flags", "type": "array", "default": [], "label": "标记"},
            {"key": "meta", "type": "object", "default": {}, "label": "附加"},
            {"key": "hpPercent", "type": "number", "expression": "round(hp / maxHp * 100)", "label": "生命百分比"}
          ],
          "settlement": {
            "enabled": true,
            "clamp": true,
            "maxRuleSteps": 8,
            "rules": [
              {"name": "low-hp", "when": "hp <= 20", "set": {"mood": "紧张"}, "message": "生命垂危"},
              {"name": "dead", "when": "hp <= 0", "set": {"alive": false, "mood": "平静"}, "add": {"maxHp": -1}}
            ],
            "validation": [
              {"name": "mood-required", "path": "mood", "required": true},
              {"name": "hp-range", "path": "hp", "min": 0, "max": 100, "message": "生命越界"}
            ]
          }
        }
    """.trimIndent()

    @Test fun compilesJsonYamlAndLineDefinitions() {
        val engine = XiaobaiState3Engine()
        val def = compile(engine, heroDefinition)
        assertEquals("hero", def.id)
        assertEquals("角色状态", def.title)
        assertEquals(7, def.fields.size)
        val hp = def.fields.first { it.key == "hp" }
        assertEquals(State3ValueType.NUMBER, hp.type)
        assertEquals(0.0, hp.min)
        assertEquals(100.0, hp.max)
        assertEquals(JsonPrimitive(100), hp.defaultValue)
        assertEquals(listOf("平静", "愤怒", "紧张"), def.fields.first { it.key == "mood" }.enumValues)
        assertTrue(def.fields.first { it.key == "hpPercent" }.computed)
        assertEquals(2, def.settlement.rules.size)
        assertEquals(2, def.settlement.validationRules.size)
        assertTrue(def.digest.isNotBlank())

        val yaml = """
            title: 测试状态
            fields:
              hp:
                type: number
                default: 10
                min: 0
                max: 20
              name:
                type: string
                default: 旅人
              ready:
                type: boolean
                default: true
        """.trimIndent()
        val yamlDef = compile(engine, yaml)
        assertEquals("测试状态", yamlDef.title)
        assertEquals(3, yamlDef.fields.size)
        assertEquals(State3ValueType.NUMBER, yamlDef.fields.first { it.key == "hp" }.type)
        assertEquals(20.0, yamlDef.fields.first { it.key == "hp" }.max)
        assertEquals("旅人", (yamlDef.fields.first { it.key == "name" }.defaultValue as JsonPrimitive).content)

        val lines = """
            title: 冒险者
            hp: number = 100 [0..100]
            mood: string = 平静
            power: number <- hp * 2
        """.trimIndent()
        val lineDef = compile(engine, lines)
        assertEquals("冒险者", lineDef.title)
        assertEquals(3, lineDef.fields.size)
        assertEquals(0.0, lineDef.fields.first { it.key == "hp" }.min)
        assertEquals(100.0, lineDef.fields.first { it.key == "hp" }.max)
        assertTrue(lineDef.fields.first { it.key == "power" }.computed)

        assertTrue(engine.compileDefinition("") is DomainResult.Err)
        assertTrue(engine.compileDefinition("{not-json") is DomainResult.Err)
    }

    @Test fun initializeAndEvaluateBoundedExpressions() {
        val engine = XiaobaiState3Engine()
        val def = compile(engine, heroDefinition)
        val init = engine.initializeState(def)
        assertTrue(init is DomainResult.Ok<*>, init.toString())
        val state = (init as DomainResult.Ok).value
        assertEquals(JsonPrimitive(100), state["hp"])
        assertEquals("平静", (state["mood"] as JsonPrimitive).content)
        assertEquals(JsonPrimitive(true), state["alive"])
        assertEquals(JsonPrimitive(100), state["hpPercent"])

        val sample = json("""{"hp":75,"maxHp":100,"name":"Ada","flags":["x","y"],"player":{"stats":{"hp":30}}}""")
        fun eval(expr: String): String {
            val result = engine.evaluateExpression(expr, sample)
            assertTrue(result is DomainResult.Ok<*>, expr + " -> " + result)
            val value = (result as DomainResult.Ok).value
            return if (value is JsonPrimitive) value.content else value.toString()
        }
        assertEquals("7", eval("1 + 2 * 3"))
        assertEquals("75", eval("round(hp / maxHp * 100)"))
        assertEquals("true", eval("contains(flags, 'x')"))
        assertEquals("true", eval("'Ada' == name"))
        assertEquals("high", eval("hp > 50 ? 'high' : 'low'"))
        assertEquals("true", eval("not (hp < 10)"))
        assertEquals("0", eval("clamp(hp - 100, 0, 50)"))
        assertEquals("100", eval("state.maxHp"))
        assertEquals("31", eval("player.stats.hp + 1"))
        assertEquals("true", eval("hp >= 75 && hp <= 100 && (hp == 75 || hp == 1)"))
        assertEquals("true", eval("! (hp == 1)"))
        assertTrue(engine.evaluateExpression("1 / 0", sample) is DomainResult.Err)
        assertTrue(engine.evaluateExpression("unknownFn(hp)", sample) is DomainResult.Err)
        val deep = "(".repeat(50) + "1" + ")".repeat(50)
        assertTrue(engine.evaluateExpression(deep, sample) is DomainResult.Err)
        val longExpr = "1" + "+1".repeat(5000)
        assertTrue(engine.evaluateExpression(longExpr, sample) is DomainResult.Err)
    }

    @Test fun settlementAppliesRulesClampsComputesAndValidates() {
        val engine = XiaobaiState3Engine()
        val def = compile(engine, heroDefinition)

        val mild = engine.settle(json("""{"hp":15,"maxHp":100,"mood":"平静","alive":true}"""), def, "turn")
        assertTrue(mild is DomainResult.Ok<*>, mild.toString())
        val mildResult = (mild as DomainResult.Ok).value
        assertTrue(mildResult.changed)
        assertTrue(mildResult.valid, mildResult.diagnostics.toString())
        assertEquals(listOf("low-hp"), mildResult.appliedRules)
        assertEquals("紧张", (mildResult.after["mood"] as JsonPrimitive).content)
        assertEquals(JsonPrimitive(15), mildResult.after["hpPercent"])
        assertEquals(JsonArray(emptyList()), mildResult.after["flags"])
        assertTrue(mildResult.diagnostics.any { it.code == "rule_applied" && it.message.contains("生命垂危") })
        assertTrue(mildResult.diffs.any { it.path == "mood" && it.kind == VariableDiffKind.MODIFIED })

        val dead = engine.settle(json("""{"hp":0,"maxHp":100,"mood":"平静","alive":true}"""), def, "battle")
        val deadResult = (dead as DomainResult.Ok).value
        assertEquals("battle", deadResult.event)
        assertEquals(listOf("low-hp", "dead"), deadResult.appliedRules)
        assertEquals(JsonPrimitive(false), deadResult.after["alive"])
        assertEquals(JsonPrimitive(99), deadResult.after["maxHp"])
        assertEquals("平静", (deadResult.after["mood"] as JsonPrimitive).content)
        assertTrue(deadResult.valid, deadResult.diagnostics.toString())

        val clamped = engine.settle(json("""{"hp":999,"mood":"愤怒"}"""), def)
        val clampedResult = (clamped as DomainResult.Ok).value
        assertEquals(JsonPrimitive(100), clampedResult.after["hp"])
        assertTrue(clampedResult.diagnostics.any { it.code == "field_clamped" && it.severity == State3DiagnosticSeverity.INFO })

        val enumBad = engine.settle(json("""{"hp":50,"mood":"未知"}"""), def)
        val enumBadResult = (enumBad as DomainResult.Ok).value
        assertFalse(enumBadResult.valid)
        assertTrue(enumBadResult.diagnostics.any { it.code == "field_enum" })

        val typed = engine.settle(json("""{"hp":"42","mood":"平静"}"""), def)
        assertEquals(JsonPrimitive(42), ((typed as DomainResult.Ok).value).after["hp"])
        val reset = engine.settle(json("""{"hp":"abc","mood":"平静"}"""), def)
        val resetResult = (reset as DomainResult.Ok).value
        assertEquals(JsonPrimitive(100), resetResult.after["hp"])
        assertTrue(resetResult.diagnostics.any { it.code == "field_type" && it.severity == State3DiagnosticSeverity.WARNING })
        assertTrue(resetResult.valid)

        val strictDef = compile(engine, """{"fields":[{"key":"hp","type":"number","default":100,"min":0,"max":100}],"settlement":{"clamp":false}}""")
        val strict = engine.settle(json("""{"hp":150}"""), strictDef)
        val strictResult = (strict as DomainResult.Ok).value
        assertFalse(strictResult.valid)
        assertEquals(JsonPrimitive(150), strictResult.after["hp"])
        assertTrue(strictResult.diagnostics.any { it.code == "field_above_max" && it.severity == State3DiagnosticSeverity.ERROR })

        val brokenRuleDef = compile(engine, """{"fields":[{"key":"hp","type":"number","default":10}],"settlement":{"rules":[{"name":"bad","when":"missingFn(hp)"}]}}""")
        val broken = engine.settle(json("""{"hp":10}"""), brokenRuleDef)
        val brokenResult = (broken as DomainResult.Ok).value
        assertFalse(brokenResult.valid)
        assertTrue(brokenResult.diagnostics.any { it.code == "rule_failed" })

        val validationDef = compile(engine, """{"fields":[{"key":"hp","type":"number","default":10,"min":0,"max":100}],"validation":[{"name":"positive","path":"hp","min":1,"required":true,"message":"生命必须大于零"}]}""")
        val invalid = engine.settle(json("""{"hp":0}"""), validationDef)
        val invalidResult = (invalid as DomainResult.Ok).value
        assertFalse(invalidResult.valid)
        assertTrue(invalidResult.diagnostics.any { it.code == "validation_failed" && it.message.contains("生命必须大于零") })
    }

    @Test fun hostViewProjectionContainsFieldsAndLiteralText() {
        val engine = XiaobaiState3Engine()
        val def = compile(engine, heroDefinition)
        val view = engine.projectHostView(json("""{"hp":15,"maxHp":100,"mood":"紧张","alive":true,"hpPercent":15}"""), def)
        assertEquals("hero", (view["id"] as JsonPrimitive).content)
        assertEquals("角色状态", (view["title"] as JsonPrimitive).content)
        val fields = view["fields"] as JsonArray
        assertEquals(7, fields.size)
        val hpView = fields.map { it as JsonObject }.first { (it["key"] as JsonPrimitive).content == "hp" }
        assertEquals(JsonPrimitive(15), hpView["value"])
        assertEquals(0.0, (hpView["min"] as JsonPrimitive).content.toDouble())
        val computed = fields.map { it as JsonObject }.first { (it["key"] as JsonPrimitive).content == "hpPercent" }
        assertEquals(JsonPrimitive(true), computed["computed"])
        val values = view["values"] as JsonObject
        assertEquals(JsonPrimitive(15), values["hp"])
        val text = (view["text"] as JsonPrimitive).content
        assertTrue(text.contains("生命：15"), text)
        assertTrue(text.contains("生命百分比：15"), text)
    }

    @Test fun toolDefinitionsAndDispatcherAreCompatibleWithToolCallingLoop() = run {
        val engine = XiaobaiState3Engine()
        val def = compile(engine, heroDefinition)
        val tools = engine.toolDefinitions(def)
        assertEquals(setOf("lwb_state3_read", "lwb_state3_patch", "lwb_state3_settle", "lwb_state3_view"), tools.map { it.name }.toSet())
        val patchTool = tools.first { it.name == "lwb_state3_patch" }
        val properties = patchTool.parameters["properties"] as JsonObject
        val stateSchema = properties["state"] as JsonObject
        assertTrue((stateSchema["properties"] as JsonObject).containsKey("hp"))

        val session = State3ToolSession(state = (engine.initializeState(def) as DomainResult.Ok).value, definition = def)
        val changedStates = mutableListOf<JsonObject>()
        val read = engine.dispatchToolCall(LlmToolCall("1", "lwb_state3_read", """{"fields":["hp","mood"]}"""), session) { changedStates += it }
        assertFalse(read.isError, read.content)
        assertTrue(read.content.contains("\"hp\""))
        assertEquals("lwb_state3_read", read.name)

        val patch = engine.dispatchToolCall(LlmToolCall("2", "lwb_state3_patch", """{"updates":[{"op":"add","path":"hp","value":-10}]}"""), session) { changedStates += it }
        assertFalse(patch.isError, patch.content)
        assertTrue(Json.parseToJsonElement(patch.content).toString().contains("90"))
        assertEquals(90, ((session.state["hp"]) as JsonPrimitive).content.toInt())
        assertTrue(changedStates.isNotEmpty())
        assertEquals(90, ((changedStates.last()["hp"]) as JsonPrimitive).content.toInt())

        val clampPatch = engine.dispatchToolCall(LlmToolCall("3", "lwb_state3_patch", """{"state":{"hp":200}}"""), session)
        assertFalse(clampPatch.isError, clampPatch.content)
        assertEquals(100, ((session.state["hp"]) as JsonPrimitive).content.toInt())

        val computedPatch = engine.dispatchToolCall(LlmToolCall("4", "lwb_state3_patch", """{"updates":[{"op":"set","path":"hpPercent","value":50}]}"""), session)
        assertTrue(computedPatch.isError)
        assertTrue(computedPatch.content.contains("patch_rejected"))

        val settleCall = engine.dispatchToolCall(LlmToolCall("5", "lwb_state3_settle", """{"event":"battle","state":{"hp":0,"maxHp":100,"mood":"平静","alive":true}}"""), session)
        assertFalse(settleCall.isError, settleCall.content)
        assertEquals("battle", "battle")
        assertEquals(JsonPrimitive(false), session.state["alive"])
        assertTrue(settleCall.content.contains("battle"))

        val viewCall = engine.dispatchToolCall(LlmToolCall("6", "lwb_state3_view", "{}"), session)
        assertFalse(viewCall.isError, viewCall.content)
        assertTrue(viewCall.content.contains("\"view\""))

        val unknown = engine.dispatchToolCall(LlmToolCall("7", "not_a_tool", "{}"), session)
        assertTrue(unknown.isError)
        assertTrue(unknown.content.contains("unknown_tool"))
    }

    @Test fun checkpointsBoundsAlignmentAndPersistence() = run {
        val engine = XiaobaiState3Engine(maxCheckpointsPerChat = 2)
        val def = compile(engine, heroDefinition)
        engine.appendCheckpoint("chat", "m1", "0", 1, json("""{"hp":10}"""), def)
        engine.appendCheckpoint("chat", "m2", "0", 2, json("""{"hp":20}"""), def)
        engine.appendCheckpoint("chat", "m2", "1", 2, json("""{"hp":30}"""), def)
        assertEquals(2, engine.checkpoints("chat").size)
        val exact = engine.alignSwipe("chat", "m2", "1", json("""{"hp":99}"""))
        assertTrue(exact.aligned)
        assertEquals(JsonPrimitive(30), exact.state["hp"])
        val unseen = engine.alignSwipe("chat", "m2", "2", json("""{"hp":99}"""))
        assertFalse(unseen.aligned)
        assertTrue(unseen.needsRebuild)
        val deleted = engine.alignAfterDeleteFloors("chat", listOf("m2"), json("""{"hp":99}"""))
        assertTrue(deleted.aligned)
        assertEquals(JsonPrimitive(30), deleted.state["hp"])

        val docs = ExtensionDocumentStoreImpl()
        val repo = ScopedVariableRepositoryImpl()
        val service = XiaobaiStateService(docs, repo)
        val scope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("s3-chat"))
        repo.write(scope, 5, 0, RawJsonDocument.fromJsonString("""{"other":{"keep":true}}"""))
        val persistentEngine = XiaobaiState3Engine(service, maxCheckpointsPerChat = 2)
        val state = (persistentEngine.initializeState(def) as DomainResult.Ok).value
        val saved = persistentEngine.saveState(scope, 5, state, def)
        assertTrue(saved is DomainResult.Ok<*>, saved.toString())
        val loaded = persistentEngine.loadState(scope, 5)
        assertEquals(JsonPrimitive(100), ((loaded as DomainResult.Ok).value)?.get("hp"))

        persistentEngine.persistCheckpoint(scope, 5, "s3-chat", "m1", "0", 1, json("""{"hp":10}"""), def)
        persistentEngine.persistCheckpoint(scope, 5, "s3-chat", "m2", "0", 2, json("""{"hp":20}"""), def)
        persistentEngine.persistCheckpoint(scope, 5, "s3-chat", "m2", "1", 2, json("""{"hp":30}"""), def)
        val persisted = persistentEngine.loadPersistedCheckpoints(scope, 5)
        val points = (persisted as DomainResult.Ok).value
        assertEquals(2, points.size)
        assertTrue(points.all { it.definitionId == "hero" && it.definitionDigest == def.digest })

        val aligned = persistentEngine.alignSwipePersisted(scope, 5, "s3-chat", "m2", "1", json("""{"hp":99}"""))
        assertTrue(aligned is DomainResult.Ok<*>, aligned.toString())
        assertTrue((aligned as DomainResult.Ok).value.aligned)
        assertEquals(JsonPrimitive(30), aligned.value.state["hp"])

        val deletedPersist = persistentEngine.alignDeletePersisted(scope, 5, "s3-chat", listOf("m2"))
        val delValue = (deletedPersist as DomainResult.Ok).value
        assertEquals(JsonPrimitive(30), delValue.state["hp"])
        val remaining = (persistentEngine.loadPersistedCheckpoints(scope, 5) as DomainResult.Ok).value
        assertEquals(2, remaining.size)

        val root = (repo.read(scope, 5) as DomainResult.Ok).value.data.root as JsonObject
        assertEquals(JsonPrimitive(true), (root["other"] as JsonObject)["keep"])
        val doc = root[XiaobaiStateService.STATE3_NAMESPACE] as JsonObject
        assertEquals("hero", (doc["definitionId"] as JsonPrimitive).content)
        assertNotNull(doc["checkpoints"] as? JsonArray)
    }
}
