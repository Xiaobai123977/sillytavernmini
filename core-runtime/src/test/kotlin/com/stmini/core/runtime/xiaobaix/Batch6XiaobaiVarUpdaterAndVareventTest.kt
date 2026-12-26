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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch6XiaobaiVarUpdaterAndVareventTest {
    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(15_000) { block() } }
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    @Test fun structuredDiffReportsAddedModifiedRemovedAndUnchanged() {
        val before = obj("""{"hp":10,"name":"Ada","nested":{"a":1,"b":2},"gone":true,"tags":["x","y"]}""")
        val after = obj("""{"hp":12,"name":"Ada","nested":{"a":1,"b":3},"tags":["x","y","z"],"newKey":"新"}""")
        val diffs = XiaobaiStateDiff.compute(before, after)
        val byPath = diffs.associateBy { it.path }
        assertTrue(byPath.containsKey("hp"))
        assertEquals(VariableDiffKind.MODIFIED, byPath["hp"]!!.kind)
        assertEquals(JsonPrimitive(10), byPath["hp"]!!.oldValue)
        assertEquals(JsonPrimitive(12), byPath["hp"]!!.newValue)
        assertEquals(VariableDiffKind.MODIFIED, byPath["nested.b"]!!.kind)
        assertEquals(VariableDiffKind.REMOVED, byPath["gone"]!!.kind)
        assertEquals(VariableDiffKind.ADDED, byPath["tags[2]"]!!.kind)
        assertTrue(byPath.containsKey("newKey"))
        assertEquals(VariableDiffKind.ADDED, byPath["newKey"]!!.kind)
        assertFalse(byPath.containsKey("name"))
        assertFalse(byPath.containsKey("nested.a"))

        val include = XiaobaiStateDiff.compute(before, after, includeUnchanged = true)
        assertTrue(include.any { it.path == "name" && it.kind == VariableDiffKind.UNCHANGED })
        assertTrue(include.any { it.path == "nested.a" && it.kind == VariableDiffKind.UNCHANGED })
        assertTrue(XiaobaiStateDiff.describe(byPath["hp"]!!).contains("修改 hp"))
    }

    @Test fun buildsBoundedPromptWithCurrentStatesMessagesAndInstructions() {
        val updater = XiaobaiVariableUpdater()
        val input = VariableUpdateInput(
            state2 = obj("""{"hp":100,"player":{"name":"Ada"}}"""),
            state3 = obj("""{"mood":"平静"}"""),
            scopedVariables = obj("""{"gold":50}"""),
            recentMessages = listOf(UpdaterMessage("user", "我受到伤害"), UpdaterMessage("assistant", "你失去了 20 点生命")),
            customInstructions = "每次对话最多变化一次",
        )
        val prompt = updater.buildPrompt(input)
        assertTrue(prompt.systemPrompt.contains("变量更新助手"))
        assertTrue(prompt.userPrompt.contains("\"hp\":100"))
        assertTrue(prompt.userPrompt.contains("lwb-state3"))
        assertTrue(prompt.userPrompt.contains("我受到伤害"))
        assertTrue(prompt.systemPrompt.contains("每次对话最多变化一次"))
        assertTrue(prompt.tools.any { it.name == "lwb_update_variables" })
        assertFalse(prompt.truncated)

        val tiny = VariableUpdaterConfig(maxPromptChars = 1200, maxMessageChars = 200)
        val big = VariableUpdateInput(
            state2 = obj("{\"blob\":\"" + "x".repeat(3000) + "\"}"),
            recentMessages = (1..30).map { UpdaterMessage("user", "消息 " + it + " " + "y".repeat(500)) },
        )
        val bounded = updater.buildPrompt(big, tiny)
        assertTrue(bounded.truncated)
        assertTrue(bounded.fullPrompt.length <= 1400)
        assertTrue(bounded.userPrompt.contains("已截断"))
    }

    @Test fun parsesLenientModelResponseIntoStructuredProposal() = run {
        val updater = XiaobaiVariableUpdater()
        val input = VariableUpdateInput(
            state2 = obj("""{"hp":100,"mood":"平静"}"""),
            state3 = obj("""{"stamina":50}"""),
            scopedVariables = obj("""{"gold":10}"""),
            recentMessages = listOf(UpdaterMessage("assistant", "战斗结束")),
        )
        val response = """
            <think>我需要降低生命并增加金币</think>
            \u0060\u0060\u0060json
            {
              "state2": {"hp": 80, "mood": "疲惫"},
              "state3": {"stamina": 30},
              "variables": {"gold": 25},
              "updates": [
                {"section": "state2", "op": "add", "path": "hp", "value": -5},
                {"section": "variables", "op": "push", "path": "log", "value": "战斗"}
              ],
              "reason": "战斗消耗"
            }
            \u0060\u0060\u0060
        """.trimIndent()
        val parsed = updater.proposeFromResponse(input, response)
        assertTrue(parsed is DomainResult.Ok<*>, parsed.toString())
        val proposal = (parsed as DomainResult.Ok).value
        assertEquals(2, proposal.updates.size)
        assertEquals(JsonPrimitive(75), proposal.afterState2["hp"])
        assertEquals("疲惫", (proposal.afterState2["mood"] as JsonPrimitive).content)
        assertEquals(JsonPrimitive(30), proposal.afterState3["stamina"])
        assertEquals(JsonPrimitive(25), proposal.afterVariables["gold"])
        assertEquals(JsonArray(listOf(JsonPrimitive("战斗"))), proposal.afterVariables["log"])
        assertEquals("战斗消耗", proposal.reason)
        assertEquals(5, proposal.diffs.size, proposal.diffs.toString())
        assertEquals("state2.hp", proposal.diffs.first { it.path == "state2.hp" }.path)
        assertTrue(proposal.sectionDiffs.any { it.section == "variables" && it.diffs.any { d -> d.path == "gold" && d.kind == VariableDiffKind.MODIFIED } })
        assertEquals(JsonPrimitive(100), input.state2["hp"])
        assertEquals(JsonPrimitive(10), input.scopedVariables["gold"])
        assertTrue(proposal.diagnostics.isEmpty(), proposal.diagnostics.toString())
    }

    @Test fun parsesToolCallsBlocksAndRejectsGarbage() {
        val updater = XiaobaiVariableUpdater()
        val input = VariableUpdateInput(state2 = obj("""{"hp":100}"""), state3 = obj("""{"mood":"平静"}"""))
        val toolResponse = """
            {"tool_calls":[
              {"id":"c1","function":{"name":"lwb_state2_update","arguments":"{\"updates\":[{\"op\":\"add\",\"path\":\"hp\",\"value\":-30}]}"}},
              {"id":"c2","function":{"name":"lwb_state3_update","arguments":"{\"state\":{\"mood\":\"愤怒\"}}"}}
            ],"reason":"受击"}
        """.trimIndent()
        val toolParsed = updater.proposeFromResponse(input, toolResponse)
        assertTrue(toolParsed is DomainResult.Ok<*>, toolParsed.toString())
        val toolProposal = (toolParsed as DomainResult.Ok).value
        assertEquals(2, toolProposal.usedToolCalls.size)
        assertEquals(JsonPrimitive(70), toolProposal.afterState2["hp"])
        assertEquals("愤怒", (toolProposal.afterState3["mood"] as JsonPrimitive).content)

        val blockResponse = """
            正文
            <state2>
            add hp -10
            </state2>
            <state3>{"mood":"紧张"}</state3>
            <variables>{"gold":99}</variables>
        """.trimIndent()
        val blockParsed = updater.proposeFromResponse(input, blockResponse)
        assertTrue(blockParsed is DomainResult.Ok<*>, blockParsed.toString())
        val blockProposal = (blockParsed as DomainResult.Ok).value
        assertEquals(JsonPrimitive(90), blockProposal.afterState2["hp"])
        assertEquals("紧张", (blockProposal.afterState3["mood"] as JsonPrimitive).content)
        assertEquals(JsonPrimitive(99), blockProposal.afterVariables["gold"])

        val flat = updater.proposeFromResponse(input, """{"hp":55}""")
        assertEquals(JsonPrimitive(55), ((flat as DomainResult.Ok).value).afterState2["hp"])

        val garbage = updater.proposeFromResponse(input, "这不是任何合法更新")
        assertTrue(garbage is DomainResult.Err)
    }

    @Test fun proposeUsesPluggableSuspendGenerator() = run {
        val updater = XiaobaiVariableUpdater(generator = { prompt ->
            assertTrue(prompt.fullPrompt.contains("hp"))
            """{"state2":{"hp":60},"reason":"测试生成"}"""
        })
        val proposal = updater.propose(VariableUpdateInput(state2 = obj("""{"hp":100}""")))
        assertTrue(proposal is DomainResult.Ok<*>, proposal.toString())
        assertEquals(JsonPrimitive(60), ((proposal as DomainResult.Ok).value).afterState2["hp"])

        val unbound = XiaobaiVariableUpdater().propose(VariableUpdateInput(state2 = obj("""{"hp":100}""")))
        assertTrue(unbound is DomainResult.Err)
    }

    @Test fun previewCommitCheckpointAndRollback() = run {
        val docs = ExtensionDocumentStoreImpl()
        val repo = ScopedVariableRepositoryImpl()
        val service = XiaobaiStateService(docs, repo)
        val scope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("upd-chat"))
        repo.write(scope, 7, 0, RawJsonDocument.fromJsonString("""{"gold":10,"keep":"me"}"""))
        val engine2 = XiaobaiState2Engine(service)
        val updater = XiaobaiVariableUpdater(state2Engine = engine2)
        val input = VariableUpdateInput(
            state2 = obj("""{"hp":100}"""),
            state3 = obj("""{"mood":"平静"}"""),
            scopedVariables = obj("""{"gold":10}"""),
        )
        val proposal = (updater.proposeFromResponse(input, """{"state2":{"hp":70},"state3":{"mood":"紧张"},"variables":{"gold":20},"updates":[{"section":"state2","op":"set","path":"hp","value":65}]}""") as DomainResult.Ok).value

        val preview = updater.preview(proposal)
        assertTrue(preview.previewOnly)
        assertNull(preview.checkpoint)
        assertEquals(JsonPrimitive(65), preview.afterState2["hp"])
        val beforeRoot = (repo.read(scope, 7) as DomainResult.Ok).value.data.root as JsonObject
        assertFalse(beforeRoot.containsKey(XiaobaiStateService.STATE2_NAMESPACE))

        val committed = updater.commit(
            proposal = proposal, chatId = "upd-chat", messageId = "m1", swipeId = "0",
            scope = scope, epoch = 7, stateService = service, state2Engine = engine2,
        )
        assertTrue(committed is DomainResult.Ok<*>, committed.toString())
        val commitResult = (committed as DomainResult.Ok).value
        assertFalse(commitResult.previewOnly)
        assertNotNull(commitResult.checkpoint)
        assertEquals("upd-chat", commitResult.checkpoint?.chatId)
        assertNotNull(commitResult.committedAtEpochMs.takeIf { it > 0 })

        val afterRoot = (repo.read(scope, 7) as DomainResult.Ok).value.data.root as JsonObject
        assertEquals(JsonPrimitive(65), ((afterRoot[XiaobaiStateService.STATE2_NAMESPACE] as JsonObject)["state"] as JsonObject)["hp"])
        assertEquals(JsonPrimitive("紧张"), ((((afterRoot[XiaobaiStateService.STATE3_NAMESPACE] as JsonObject)["state"]) as JsonObject)["mood"]) as JsonPrimitive)
        assertEquals(JsonPrimitive(20), afterRoot["gold"])
        assertEquals(JsonPrimitive("me"), afterRoot["keep"])
        assertEquals(1, updater.commitHistory("upd-chat").size)

        val rolled = updater.rollbackLatest("upd-chat", scope, 7, service)
        assertTrue(rolled is DomainResult.Ok<*>, rolled.toString())
        val rollbackRoot = (repo.read(scope, 7) as DomainResult.Ok).value.data.root as JsonObject
        assertEquals(JsonPrimitive(100), ((rollbackRoot[XiaobaiStateService.STATE2_NAMESPACE] as JsonObject)["state"] as JsonObject)["hp"])
        assertEquals(JsonPrimitive(10), rollbackRoot["gold"])
        assertTrue(updater.commitHistory("upd-chat").isEmpty())

        val tiny = XiaobaiVariableUpdater(maxHistoryPerChat = 2)
        repeat(4) { index ->
            val p = (tiny.proposeFromResponse(input, "{\"state2\":{\"hp\":" + (100 - index) + "}}") as DomainResult.Ok).value
            assertTrue(tiny.commit(p, chatId = "mem-chat", messageId = "m" + index) is DomainResult.Ok)
        }
        assertEquals(2, tiny.commitHistory("mem-chat").size)
        assertEquals("m3", tiny.latestCommit("mem-chat")?.messageId)
    }

    @Test fun vareventRoundtripBroaderOperatorsAndMultiActions() {
        val engine = VareventEngine()
        val source = """
            <varevent>
            [event.low]
            condition: var('hp') < 50 && (var('mood') == '愤怒' || !var('calm'))
            display: 伤口在疼痛
            setvar: status.wounded = true
            addvar: pain = 3
            slash: /echo wounded
            state3: {"tension": 2}
            </varevent>
            <varevent>
            [event.item]
            condition: 'apple' in var('bag') && var('bag') contains 'apple'
            display: 找到了苹果
            state2: set gold = 10
            </varevent>
        """.trimIndent()
        val parsed = engine.parse(source)
        assertEquals(2, parsed.size)
        assertEquals(2, parsed.blocks.size)
        val values = obj("""{"hp":30,"mood":"愤怒","calm":false,"bag":["apple","pear"]}""")
        val readPath: (String) -> kotlinx.serialization.json.JsonElement? = { path -> XiaobaiVarResolver.resolveInRoot(values, path) }
        val evaluated = engine.evaluate(parsed, readPath)
        assertTrue(evaluated is DomainResult.Ok<*>, evaluated.toString())
        assertEquals(2, (evaluated as DomainResult.Ok).value.size)
        val low = evaluated.value[0]
        assertEquals("low", low.event.id)
        assertEquals("伤口在疼痛", low.display)
        assertTrue(low.actions.any { it.kind == "setvar" && it.path == "status.wounded" && (it.payload as JsonPrimitive).content == "true" })
        assertTrue(low.actions.any { it.kind == "addvar" && it.path == "pain" && it.payload == JsonPrimitive(3) })
        assertTrue(low.actions.any { it.kind == "slash" && it.value == "echo wounded" })
        assertTrue(low.actions.any { it.kind == "state3" && (it.payload as JsonObject)["tension"] == JsonPrimitive(2) })
        val item = evaluated.value[1]
        assertEquals("item", item.event.id)
        assertTrue(item.actions.any { it.kind == "state2" && it.operations.single().path == "gold" })

        val applied = engine.applyActions(low.actions + item.actions, obj("""{"status":{"wounded":false},"pain":1,"gold":5}"""))
        assertEquals(listOf("伤口在疼痛", "找到了苹果"), applied.displays)
        assertEquals(listOf("echo wounded"), applied.slashCommands)
        assertTrue("status.wounded" in applied.setvarPaths)
        assertTrue("pain" in applied.addvarPaths)
        assertEquals(JsonPrimitive(true), ((applied.state["status"] as JsonObject)["wounded"]))
        assertEquals(JsonPrimitive(4), applied.state["pain"])
        assertEquals(JsonPrimitive(10), applied.state["gold"])
        assertEquals(JsonPrimitive(2), applied.state["tension"])
        assertEquals(1, applied.state3Patches.size)

        val dry = engine.dryRun(source, readPath)
        assertTrue(dry is DomainResult.Ok<*>, dry.toString())
        assertEquals("伤口在疼痛\n找到了苹果", (dry as DomainResult.Ok).value.display)
        val formatted = engine.formatVareventBlock(parsed.toList())
        val reparsed = engine.parse(formatted)
        assertEquals(parsed.size, reparsed.size)
        assertEquals(parsed.map { it.id }, reparsed.map { it.id })
        assertEquals(parsed.map { it.condition }, reparsed.map { it.condition })
        assertEquals(parsed.map { it.actions }, reparsed.map { it.actions })

        assertTrue(engine.evaluate(engine.parse("<varevent>\n[event.bad]\ncondition: weird syntax here\n[event.x]\ndisplay: x\n</varevent>")) { null } is DomainResult.Ok)
        assertTrue(engine.evaluate(listOf(VareventEngine.EventDescriptor(0, "bad", "@@@", emptyList(), mapOf("display" to "x"), ""))) { null } is DomainResult.Err)
        val noop = engine.evaluate(listOf(
            VareventEngine.EventDescriptor(0, "visible", "true", emptyList(), mapOf("display" to "V"), ""),
            VareventEngine.EventDescriptor(1, "noop", "true", emptyList(), mapOf("display" to "  "), ""),
        )) { null }
        assertEquals("V", ((noop as DomainResult.Ok).value).single().display)
    }

    @Test fun vareventStringAndNumericComparisonsNegationAndContainsFunction() {
        val engine = VareventEngine()
        val source = "<varevent>\n[event.t]\ndisplay: ok\ncondition: var('name') > 'abc' && contains(var('items'), 'x') && var('hp') <= 10 && var('hp') >= 10\n</varevent>"
        val values = obj("""{"name":"bob","items":["x","y"],"hp":10}""")
        val result = engine.dryRun(source) { path -> XiaobaiVarResolver.resolveInRoot(values, path) }
        assertTrue(result is DomainResult.Ok<*>, result.toString())
        assertEquals("ok", (result as DomainResult.Ok).value.display)
        val failure = engine.dryRun("<varevent>\n[event.t]\ndisplay: bad\ncondition: !(var('hp') <= 10)\n</varevent>") { path -> XiaobaiVarResolver.resolveInRoot(values, path) }
        assertNull((failure as DomainResult.Ok).value.display)
    }
}
