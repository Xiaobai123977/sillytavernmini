package com.stmini.app.di

import com.stmini.core.engine.stscript.StscriptExecutor
import com.stmini.core.engine.stscript.StscriptHostBridge
import com.stmini.core.engine.stscript.StscriptClosure
import com.stmini.core.model.*
import com.stmini.core.runtime.xiaobaix.VareventEngine
import com.stmini.core.runtime.xiaobaix.XiaobaiState2Engine
import com.stmini.core.runtime.xiaobaix.XiaobaiState3Engine
import com.stmini.core.runtime.xiaobaix.XiaobaiVariableUpdater
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class Batch6XiaobaiSlashCommandsTest {
    private suspend fun <T> withTempContainer(block: suspend (File) -> T): T {
        val dir = Files.createTempDirectory("batch6-xiaobai-slash-").toFile()
        return try { block(dir) } finally { dir.deleteRecursively() }
    }

    private fun <T> ok(result: DomainResult<T>): T = when (result) {
        is DomainResult.Ok -> result.value
        is DomainResult.Err -> error("Unexpected error " + result.error.code + ": " + result.error.message)
    }

    private fun text(result: DomainResult<ScriptExecutionResult>): String = when (result) {
        is DomainResult.Ok -> result.value.output.orEmpty()
        is DomainResult.Err -> error("Unexpected error " + result.error.code + ": " + result.error.message)
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private suspend fun invoke(
        bridge: StscriptHostBridge,
        name: String,
        args: List<String> = emptyList(),
        named: Map<String, String> = emptyMap(),
        input: String? = null,
    ): DomainResult<ScriptExecutionResult> = bridge.execute(
        name,
        ScriptCommandContext.of(name, arguments = args, input = input),
        named,
        emptyMap(),
        null,
    )

    private fun bridgeFor(container: StminiAppContainer): AppStscriptHostBridge = AppStscriptHostBridge(
        chat = container.chatFacade,
        characters = container.characterFacade,
        resources = container.resourceFacade,
        groups = container.groupFacade,
        extensions = container.extensionFacade,
        xiaobaiStateService = container.xiaobaiStateService,
        xiaobaiVarResolver = container.xiaobaiVarResolver,
        xiaobaiVariableRepository = container.scopedVariableRepository,
        xiaobaiState2Engine = XiaobaiState2Engine(container.xiaobaiStateService),
        xiaobaiState3Engine = XiaobaiState3Engine(container.xiaobaiStateService),
        xiaobaiVariableUpdater = XiaobaiVariableUpdater(),
        vareventEngine = VareventEngine(),
    )

    @Test fun xbgetvarAndXbsetvarWorkThroughParserAndNamespaceFallback() = runBlocking {
        withTimeout(30_000) {
            withTempContainer { dir ->
                val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
                val character = ok(container.characterFacade.createCharacter("Alice"))
                val chat = ok(container.chatFacade.createSession(character.summary.id))
                val chatId = chat.summary.id.value
                val bridge = bridgeFor(container)
                val executor = StscriptExecutor(container.scopedVariableRepository, hostBridge = bridge)

                val setResult = text(executor.execute("/xbsetvar path=player.hp value=100 chatId=" + chatId))
                assertTrue(setResult.contains("\"ok\": true"), setResult)
                assertEquals("100", text(executor.execute("/xbgetvar path=player.hp chatId=" + chatId)))

                text(executor.execute("/xbsetvar path=player.name value=Ada chatId=" + chatId))
                assertEquals("Ada", text(executor.execute("/xbgetvar path=player.name chatId=" + chatId)))
                val yaml = text(executor.execute("/xbgetvar path=player format=yaml chatId=" + chatId))
                assertTrue(yaml.contains("hp: 100"), yaml)
                assertTrue(yaml.contains("name: Ada"), yaml)

                val scope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId(chatId))
                val root = (container.scopedVariableRepository.read(scope, 0) as DomainResult.Ok).value.data.root as JsonObject
                assertEquals(JsonPrimitive(100), (root["player"] as JsonObject)["hp"])

                // State 2 namespace fallback lookup
                val engine2 = XiaobaiState2Engine(container.xiaobaiStateService)
                val saved2 = engine2.saveState(scope, 0, JsonObject(mapOf("hp" to JsonPrimitive(42))))
                assertTrue(saved2 is DomainResult.Ok<*>, saved2.toString())
                assertEquals("42", text(executor.execute("/xbgetvar path=state2.hp chatId=" + chatId)))
                assertEquals("42", text(executor.execute("/xbgetvar path=LittleWhiteBox_state2.hp chatId=" + chatId)))
                assertEquals("42", text(executor.execute("/xbgetvar path=hp chatId=" + chatId)))

                // State 3 namespace fallback lookup
                val saved3 = container.xiaobaiStateService.writeState(
                    scope, 0, com.stmini.core.runtime.xiaobaix.XiaobaiStateService.STATE3_NAMESPACE,
                    JsonObject(mapOf("state" to JsonObject(mapOf("mood" to JsonPrimitive("平静"))))), 0L,
                )
                assertTrue(saved3 is DomainResult.Ok<*>, saved3.toString())
                assertEquals("平静", text(executor.execute("/xbgetvar path=state3.mood chatId=" + chatId)))

                // Missing variable is an empty string, not an error
                assertEquals("", text(executor.execute("/xbgetvar path=missing.path chatId=" + chatId)))

                // /xbsetvar without a resolver fails cleanly instead of crashing
                val plainBridge = AppStscriptHostBridge(
                    container.chatFacade, container.characterFacade, container.resourceFacade, container.groupFacade, container.extensionFacade,
                )
                val plainResult = invoke(plainBridge, "xbsetvar", args = listOf("path=hp", "value=5"), named = mapOf("chatId" to chatId))
                assertTrue(plainResult is DomainResult.Err)
                assertEquals("xiaobai_vars_service_unavailable", (plainResult as DomainResult.Err).error.code)
            }
        }
    }

    @Test fun xbState2RebuildSlashCommandReturnsPreviewAndDiff() = runBlocking {
        withTimeout(30_000) {
            withTempContainer { dir ->
                val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
                val bridge = bridgeFor(container)
                val request = """{"initialState":{"hp":10},"records":[{"messageId":"m1","text":"<state2>add hp -3</state2>"},{"messageId":"m2","operations":[{"op":"set","path":"mood","value":"平静"}]}]}"""
                val result = ok(invoke(bridge, "xb-state2-rebuild", input = request))
                val payload = json(result.output.orEmpty())
                assertEquals(true, payload["ok"]!!.toString().toBoolean())
                assertEquals(JsonPrimitive(10), (payload["before"] as JsonObject)["hp"])
                assertEquals(JsonPrimitive(7), (payload["after"] as JsonObject)["hp"])
                assertEquals(JsonPrimitive("平静"), (payload["after"] as JsonObject)["mood"])
                assertEquals(2, (payload["steps"] as JsonArray).size)
                val diffs = payload["diffs"] as JsonArray
                assertEquals(2, diffs.size)
                assertTrue(diffs.map { it as JsonObject }.any { (it["path"] as JsonPrimitive).content == "hp" && (it["kind"] as JsonPrimitive).content == "MODIFIED" })
                assertTrue(diffs.map { it as JsonObject }.any { (it["path"] as JsonPrimitive).content == "mood" && (it["kind"] as JsonPrimitive).content == "ADDED" })
                assertTrue(result.value != null && result.value!!.root is JsonObject)

                // Text-only input works too
                val textOnly = ok(invoke(bridge, "xb-state2-rebuild", input = """{"initialState":{"hp":5},"text":"<state2>set hp = 8</state2>"}"""))
                val textPayload = json(textOnly.output.orEmpty())
                assertEquals(JsonPrimitive(8), (textPayload["after"] as JsonObject)["hp"])
            }
        }
    }

    @Test fun xbState3EvalSlashCommandSettlesEvaluatesAndWorksWithDefaultBridge() = runBlocking {
        withTimeout(30_000) {
            withTempContainer { dir ->
                val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
                val bridge = bridgeFor(container)
                val definition = """{"id":"t","title":"测试","fields":[{"key":"hp","type":"number","default":10,"min":0,"max":100},{"key":"mood","type":"string","default":"平静"}],"settlement":{"rules":[{"name":"low","when":"hp <= 5","set":{"mood":"紧张"},"message":"生命过低"}]}}"""
                val settleRequest = "{\"definition\":" + definition + ",\"state\":{\"hp\":3,\"mood\":\"平静\"},\"event\":\"battle\"}"
                val settled = ok(invoke(bridge, "xb-state3-eval", input = settleRequest))
                val payload = json(settled.output.orEmpty())
                assertEquals(true, payload["valid"]!!.toString().toBoolean())
                assertEquals("battle", (payload["event"] as JsonPrimitive).content)
                assertEquals(1, (payload["appliedRules"] as JsonArray).size)
                assertEquals("low", ((payload["appliedRules"] as JsonArray)[0] as JsonPrimitive).content)
                assertEquals(JsonPrimitive("紧张"), (payload["after"] as JsonObject)["mood"])
                assertEquals(JsonPrimitive(3), (payload["after"] as JsonObject)["hp"])
                val view = payload["view"] as JsonObject
                assertTrue((view["text"] as JsonPrimitive).content.contains("紧张"))

                val exprRequest = "{\"definition\":" + definition + ",\"state\":{\"hp\":3},\"action\":\"expr\",\"expression\":\"hp * 2 + 1\"}"
                val evaluated = ok(invoke(bridge, "xb-state3-eval", input = exprRequest))
                val exprPayload = json(evaluated.output.orEmpty())
                assertEquals(JsonPrimitive(7), exprPayload["value"])

                val compileRequest = "{\"definition\":" + definition + ",\"action\":\"compile\"}"
                val compiled = ok(invoke(bridge, "xb-state3-eval", input = compileRequest))
                val compiledPayload = json(compiled.output.orEmpty())
                assertEquals("t", (compiledPayload["id"] as JsonPrimitive).content)
                assertEquals(2, (compiledPayload["fields"] as JsonArray).size)

                // Default container bridge (no explicit XiaobaiX services) still handles stateless evaluation
                val defaultResult = ok(invoke(container.appStscriptHostBridge, "xb-state3-eval", input = settleRequest))
                assertEquals(true, json(defaultResult.output.orEmpty())["valid"]!!.toString().toBoolean())

                val bad = invoke(bridge, "xb-state3-eval", input = """{"state":{"hp":1}}""")
                assertTrue(bad is DomainResult.Err)
                assertEquals("xb_state3_definition_required", (bad as DomainResult.Err).error.code)
            }
        }
    }

    @Test fun xbVarDiffSlashCommandComputesStructuredDiff() = runBlocking {
        withTimeout(30_000) {
            withTempContainer { dir ->
                val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
                val bridge = bridgeFor(container)
                val result = ok(invoke(bridge, "xb-var-diff", input = """{"before":{"hp":100,"tags":["a"]},"after":{"hp":80,"tags":["a","b"],"mood":"紧张"}}"""))
                val payload = json(result.output.orEmpty())
                assertEquals(3, (payload["diffs"] as JsonArray).size)
                val kinds = (payload["diffs"] as JsonArray).map { it as JsonObject }.associate { (it["path"] as JsonPrimitive).content to (it["kind"] as JsonPrimitive).content }
                assertEquals("MODIFIED", kinds["hp"])
                assertEquals("ADDED", kinds["tags[1]"])
                assertEquals("ADDED", kinds["mood"])
                val lines = (payload["lines"] as JsonArray).joinToString("\n") { (it as JsonPrimitive).content }
                assertTrue(lines.contains("修改 hp"), lines)
                assertTrue(lines.contains("新增 mood"), lines)

                val missing = invoke(bridge, "xb-var-diff", input = """{"before":{"hp":1}}""")
                assertTrue(missing is DomainResult.Err)
                assertEquals("xb_var_diff_input_required", (missing as DomainResult.Err).error.code)
            }
        }
    }

    @Test fun xbVareventSlashCommandParsesTestsActionsAndFormats() = runBlocking {
        withTimeout(30_000) {
            withTempContainer { dir ->
                val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
                val bridge = bridgeFor(container)
                val source = listOf(
                    "<varevent>",
                    "[event.low]",
                    "condition: var('hp') < 50 && contains(var('bag'), '药水')",
                    "display: 伤口在疼痛",
                    "setvar: status.wounded = true",
                    "addvar: pain = 3",
                    "state2: set gold = 10",
                    "slash: /echo wounded",
                    "</varevent>",
                ).joinToString("\n")

                val parsed = ok(invoke(bridge, "xb-varevent", args = listOf("parse", source)))
                val parsePayload = json(parsed.output.orEmpty())
                assertEquals(1, (parsePayload["count"] as JsonPrimitive).content.toInt())
                val event = (parsePayload["events"] as JsonArray)[0] as JsonObject
                assertEquals("low", (event["id"] as JsonPrimitive).content)
                assertEquals("伤口在疼痛", ((event["actions"] as JsonObject)["display"] as JsonPrimitive).content)

                val values = """{"hp":30,"bag":["药水"]}"""
                val tested = ok(invoke(bridge, "xb-varevent", args = listOf("test", source), named = mapOf("values" to values)))
                val testPayload = json(tested.output.orEmpty())
                assertEquals(1, (testPayload["matched"] as JsonPrimitive).content.toInt())
                assertEquals("伤口在疼痛", (testPayload["display"] as JsonPrimitive).content)
                val actions = testPayload["actions"] as JsonArray
                val kinds = actions.map { (it as JsonObject)["kind"] as JsonPrimitive }.map { it.content }.toSet()
                assertTrue(kinds.containsAll(listOf("display", "setvar", "addvar", "state2", "slash")), kinds.toString())

                val applied = ok(invoke(bridge, "xb-varevent", args = listOf("actions", source), named = mapOf("values" to values, "state" to """{"pain":1,"status":{"wounded":false}}""")))
                val appliedPayload = json(applied.output.orEmpty())
                val state = appliedPayload["state"] as JsonObject
                assertEquals(JsonPrimitive(10), state["gold"])
                assertEquals(JsonPrimitive(4), state["pain"])
                assertEquals(JsonPrimitive(true), (state["status"] as JsonObject)["wounded"])
                assertEquals("echo wounded", ((appliedPayload["slashCommands"] as JsonArray)[0] as JsonPrimitive).content)

                val eventsJson = """[{"id":"e1","condition":"var('hp') < 50","actions":{"display":"低血量","setvar":"x=1"}}]"""
                val formatted = ok(invoke(bridge, "xb-varevent", args = listOf("format"), named = mapOf("events" to eventsJson)))
                val formatPayload = json(formatted.output.orEmpty())
                val block = (formatPayload["block"] as JsonPrimitive).content
                assertTrue(block.contains("<varevent>"), block)
                assertTrue(block.contains("[event.e1]"), block)
                assertTrue(block.contains("setvar: x=1"), block)
                assertEquals(1, (formatPayload["roundtripCount"] as JsonPrimitive).content.toInt())

                // Non-matching values -> no winner / empty display
                val noMatch = ok(invoke(bridge, "xb-varevent", args = listOf("test", source), named = mapOf("values" to """{"hp":90,"bag":["药水"]}""")))
                assertEquals("", (json(noMatch.output.orEmpty())["display"] as JsonPrimitive).content)

                val invalid = invoke(bridge, "xb-varevent", args = listOf("test", "<varevent>\n[event.bad]\ncondition: @@@\ndisplay: x\n</varevent>"))
                assertTrue(invalid is DomainResult.Err)
                assertEquals("varevent_unsupported_condition", (invalid as DomainResult.Err).error.code)
            }
        }
    }

    private class ReadyResolver(private val model: String = "gpt-4o") : ModelConfigResolver {
        override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
            GenerationPlan.of(
                PlanStatus.READY,
                listOf(
                    ResolvedExecutionTarget.of(
                        PoolEntryId("pool"), ProviderId("provider"), ProviderKind.OPENAI_COMPATIBLE,
                        "https://example.com", OpenAiWireMode.CHAT_COMPLETIONS, model, emptyMap(), emptySet(),
                        SecretMaterial.of("secret"), SamplingConfig.of(),
                    ),
                ),
                AiRoutingConfig(),
            ),
        )
    }

    private class CapturingLlm : LlmClient {
        override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
            emit(LlmStreamEvent.TextDelta("GEN"))
            emit(LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), "gpt-4o", "stop", null))
        }
        override suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> = DomainResult.Ok(emptyList())
        override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?): DomainResult<ConnectivityDiagnosticReport> =
            DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
    }
}
