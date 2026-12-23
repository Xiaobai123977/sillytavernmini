package com.stmini.core.runtime

import com.stmini.core.model.*
import com.stmini.core.runtime.tavernhelper.MvuApplyResult
import com.stmini.core.runtime.tavernhelper.MvuLifecycle
import com.stmini.core.runtime.tavernhelper.MvuService
import com.stmini.core.runtime.tavernhelper.TavernHelperRouter
import com.stmini.core.runtime.xiaobaix.HtmlRenderDecisionEngine
import com.stmini.core.runtime.xiaobaix.XiaobaiContextBridge
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class Phase5A1RuntimeRegressionTest {
    @Test fun `resource reference tags are detected while ordinary links stay ordinary`() {
        val detector = CapabilityManifestDetector()
        fun caps(text: String) = detector.detect(RawJsonDocument.fromJsonString("""{"description":${JsonPrimitive(text)}}""")).capabilities
        assertTrue("external_https_resources" in caps("<link href=\"https://cdn.test/a.css\">"))
        assertTrue("external_https_resources" in caps("<script src='https://cdn.test/a.js'></script>"))
        assertTrue("external_https_resources" in caps("<img src=\"https://cdn.test/a.png\">"))
        assertTrue("external_https_resources" in caps("@font-face { src: url(https://cdn.test/a.woff2) }"))
        assertFalse("external_https_resources" in caps("Read <a href=\"https://example.test\">this link</a>"))
        assertFalse("external_https_resources" in caps("https://cdn.test/file.js"))
    }

    @Test fun `external render decision requires enabled policy and explicit nonempty allowlist`() {
        val engine = HtmlRenderDecisionEngine()
        val manifest = CapabilityManifest.of(CapabilityLevel.L2, setOf("html_script"))
        val html = "<html><script>run()</script><img src=\"https://cdn.test/a.png\"></html>"
        assertEquals(HtmlRenderDecisionEngine.RenderMode.STATIC_HTML, engine.decide(html, manifest, BridgeSecurityPolicy.of(allowExternalHttps = true)).mode)
        assertEquals(HtmlRenderDecisionEngine.RenderMode.SANDBOXED_INTERACTIVE_IFRAME,
            engine.decide(html, manifest, BridgeSecurityPolicy.of(allowExternalHttps = true, allowedExternalHttpsHosts = setOf("cdn.test"))).mode)
        assertEquals(HtmlRenderDecisionEngine.RenderMode.STATIC_HTML,
            engine.decide(html, manifest, BridgeSecurityPolicy.of(allowExternalHttps = false, allowedExternalHttpsHosts = setOf("cdn.test"))).mode)
    }

    @Test fun `mvu updates support array and quoted unicode paths unset and atomic failure`() = runBlocking {
        val service = MvuService()
        val input = RawJsonDocument.fromJsonString("""{"inventory":[{"name":"sword"}],"stats":{"a.b":1},"状态":{"生命.当前":100}}""")
        val applied = service.applyToData(input,
            "_.set('inventory[0].name', 'blade'); _.set('stats[\"a.b\"]', 2); _.set('状态[\"生命.当前\"]', 90); _.unset('stats[\"a.b\"]')")
        assertTrue(applied is DomainResult.Ok, applied.toString())
        val data = (applied as DomainResult.Ok).value.variables.root.jsonObject
        assertEquals("blade", data["inventory"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertFalse("a.b" in data["stats"]!!.jsonObject)
        assertEquals(90, data["状态"]!!.jsonObject["生命.当前"]!!.jsonPrimitive.int)

        val events = mutableListOf<MvuApplyResult>()
        service.on(MvuLifecycle.COMMAND_PARSED) { events += it as MvuApplyResult }
        val failed = service.applyToData(input, "_.set('stats.good', 2); _.set('inventory[8].name', 'bad')")
        assertTrue(failed is DomainResult.Err)
        assertEquals("invalid_mvu_path", (failed as DomainResult.Err).error.code)
        assertTrue(events.isEmpty(), "failed command blocks must not publish intermediate MVU state")
    }

    @Test fun `worldbook by name resolves absent and ambiguous names and slash rejects before execute`() = runBlocking {
        val worldbooks = object : WorldbookRepository {
            override val worldbooks = kotlinx.coroutines.flow.MutableStateFlow(listOf(
                WorldbookSummary(WorldbookId("a"), "same", 0, 1, 0), WorldbookSummary(WorldbookId("b"), "same", 0, 1, 0)))
            override suspend fun listPage(page: PageRequest) = DomainResult.Ok(PageResult.of(worldbooks.value, null, worldbooks.value.size))
            override suspend fun get(id: WorldbookId) = DomainResult.Err(DomainError.NotFound("worldbook", id.value, "missing")) as DomainResult<WorldbookDetail>
            override suspend fun create(name: String) = error("unused")
            override suspend fun importJson(rawJson: String, nameHint: String?) = error("unused")
            override suspend fun exportJson(id: WorldbookId) = error("unused")
            override suspend fun patch(id: WorldbookId, patch: FieldPatch) = error("unused")
            override suspend fun delete(id: WorldbookId) = error("unused")
        }
        val executions = AtomicInteger()
        val slash = object : SlashCommandPort {
            override fun classify(script: String) = DomainResult.Ok(SlashClassification(SlashPermissionTier.FORBIDDEN, null, "deletechat"))
            override suspend fun execute(script: String, chatId: ChatId?, messageId: MessageId?, swipeIndex: Int?, extensionId: String?, scopeEpoch: Long): DomainResult<String> {
                executions.incrementAndGet()
                return DomainResult.Ok("ran")
            }
        }
        val router = TavernHelperRouter(worldbook = com.stmini.core.runtime.tavernhelper.TavernWorldbookService(worldbooks), slashCommandPort = slash)
        val auth = BridgeAuthContext.of("proxy", "runtime", "frame", "token", "https://example.test")
        val ambiguous = router.route(auth, request("tavern.worldbook.getByName", "{\"name\":\"same\"}")) as DomainResult.Err
        assertEquals("ambiguous_worldbook_name", ambiguous.error.code)
        val missing = router.route(auth, request("tavern.worldbook.getByName", "{\"name\":\"absent\"}")) as DomainResult.Err
        assertTrue(missing.error is DomainError.NotFound)
        val forbidden = router.route(auth, request("tavern.triggerSlash", "{\"script\":\"/deletechat\"}")) as DomainResult.Err
        assertEquals("stscript_command_forbidden", forbidden.error.code)
        assertEquals(0, executions.get())
    }

    @Test fun `chat changed is an accepted context event`() = runBlocking {
        val bridge = XiaobaiContextBridge { _, _ -> }
        bridge.registerFrame("f", 2)
        assertTrue(bridge.publish("f", 2, "chat_changed"))
    }

    private fun request(method: String, params: String) = BridgeRequestEnvelope.of(
        "r", "frame", method, 1, 0, RawJsonDocument.fromJsonString(params), runtimeId = "runtime")
}
