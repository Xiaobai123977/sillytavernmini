package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.*
import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import com.stmini.core.runtime.ScopedVariableRepositoryImpl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class XiaobaiXProtocolTest {
    private fun fixture(name: String): RawJsonDocument = checkNotNull(javaClass.getResourceAsStream("/test_cards/$name"))
        .bufferedReader().use { RawJsonDocument.fromJsonString(it.readText()) }

    private fun strings(element: kotlinx.serialization.json.JsonElement): List<String> = when (element) {
        is JsonPrimitive -> if (element.isString) listOf(element.content) else emptyList()
        is JsonObject -> element.values.flatMap(::strings)
        is JsonArray -> element.flatMap(::strings)
        kotlinx.serialization.json.JsonNull -> emptyList()
    }

    private fun assertIsOk(result: DomainResult<*>) { assertTrue(result is DomainResult.Ok<*>) }

    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(10_000) { block() } }

    @Test fun chicagoWorldbookRoundTripsAndExposesRealVareventsAndMacros() = run {
        val card = fixture("xiaobaix_chicago_world.json")
        val bridge = XiaobaiWorldbookBridge(object : WorldbookRepository {
            override val worldbooks = kotlinx.coroutines.flow.MutableStateFlow(emptyList<WorldbookSummary>())
            override suspend fun listPage(page: PageRequest) = error("unused")
            override suspend fun get(id: WorldbookId) = error("unused")
            override suspend fun create(name: String) = error("unused")
            override suspend fun importJson(rawJson: String, nameHint: String?) = error("unused")
            override suspend fun exportJson(id: WorldbookId) = error("unused")
            override suspend fun patch(id: WorldbookId, patch: FieldPatch) = error("unused")
            override suspend fun delete(id: WorldbookId) = error("unused")
        })
        val document = (bridge.decode(card.root.toString()) as DomainResult.Ok).value
        assertTrue(document.entriesAreObject)
        assertTrue(document.entries.isNotEmpty())
        assertEquals(card.root.toString(), document.raw.root.toString())
        val changed = bridge.replaceEntry(document, 0, document.entries.first() as JsonObject) as DomainResult.Ok
        assertTrue(document.raw.canonicalEquals(changed.value))
        assertEquals((card.root as JsonObject)["originalData"], (changed.value.root as JsonObject)["originalData"])

        val allText = strings(card.root).joinToString("\n")
        assertTrue(allText.contains("{{xbgetvar::"))
        val engine = VareventEngine()
        val events = engine.parse(allText)
        assertTrue(events.size >= 10, "real fixture varevents should all be kept in order")
        assertTrue(events.zipWithNext().all { (a, b) -> a.order < b.order })
        assertTrue(events.any { it.condition?.contains("声望.混乱") == true }, events.map { it.condition }.toString())
        val eventValues = mapOf("声望.混乱" to JsonPrimitive(100), "声望.秩序" to JsonPrimitive(20), "可攻略.角色列表" to JsonArray(emptyList()))
        val evaluated = engine.evaluate(events) { path ->
            eventValues[path] ?: if (path.contains("角色列表")) JsonArray(emptyList()) else JsonPrimitive(20)
        }
        assertTrue(evaluated is DomainResult.Ok<*>, evaluated.toString())
        val parsedEvents = events
        val winners = (evaluated as DomainResult.Ok).value
        assertEquals(parsedEvents.blocks[1].events[1].actions["display"], winners.first { it.event.blockIndex == 1 }.display)
        assertEquals(parsedEvents.blocks[3].events[2].actions["display"], winners.first { it.event.blockIndex == 3 }.display)
        assertTrue(winners.none { it.event.blockIndex == 3 && it.event.id != parsedEvents.blocks[3].events[2].id })
        val unsupportedAction = engine.evaluate(listOf(VareventEngine.EventDescriptor(0, "x", null, emptyList(), mapOf("unsupported" to "run()"), "unsupported: run()"))) { null }
        assertTrue(unsupportedAction is DomainResult.Err && unsupportedAction.error.code == "varevent_unsupported_action")

        val rawState = XiaobaiVarResolver.parseYaml("""状态栏:
  声望:
    秩序: 25
  roster:
    - 名字: Ada
      统计: [ignored]""")
        assertNotNull(rawState)
        val variableRepo = ScopedVariableRepositoryImpl()
        val scope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("fixture-chat"))
        variableRepo.write(scope, 1, 0, RawJsonDocument.of(checkNotNull(rawState)))
        val resolver = XiaobaiVarResolver(variableRepo)
        assertEquals("25", (resolver.xbgetvar(scope, 1, "状态栏.声望.秩序") as DomainResult.Ok).value)
        assertEquals("Ada", (resolver.xbgetvar(scope, 1, "状态栏.roster[0].名字") as DomainResult.Ok).value)
        val yaml = (resolver.xbgetvarYaml(scope, 1, "状态栏.roster") as DomainResult.Ok).value
        val indexedYaml = (resolver.xbgetvarYaml(scope, 1, "状态栏.roster", true) as DomainResult.Ok).value
        assertTrue(yaml.contains("名字: Ada"))
        assertTrue(indexedYaml.contains("# [0]"))
        assertEquals("", (resolver.xbgetvar(scope, 1, "状态栏.unknown") as DomainResult.Ok).value)
        val expanded = (resolver.replaceMacros(scope, 1, "order={{xbgetvar::状态栏.声望.秩序}} yaml={{xbgetvar_yaml::状态栏.roster}} idx={{xbgetvar_yaml_idx::状态栏.roster}}") as DomainResult.Ok).value
        assertTrue(expanded.contains("order=25") && expanded.contains("名字: Ada") && expanded.contains("# [0]"))
    }

    @Test fun worldSimulatorCardSelectsInteractiveFrameAndRespectsExternalLinkPolicy() {
        val text = strings(fixture("world_simulator_render_card.json").root).joinToString("\n")
        val decisionEngine = HtmlRenderDecisionEngine()
        val manifest = CapabilityManifest.of(CapabilityLevel.L2, setOf("html_script"))
        val interactive = decisionEngine.decide(text, manifest, BridgeSecurityPolicy.of(allowExternalHttps = true))
        assertEquals(HtmlRenderDecisionEngine.RenderMode.SANDBOXED_INTERACTIVE_IFRAME, interactive.mode)
        val blocked = decisionEngine.decide("<html><script>run()</script><a href=\"https://outside.example/path\">go</a></html>", manifest, BridgeSecurityPolicy.of())
        assertEquals(HtmlRenderDecisionEngine.RenderMode.STATIC_HTML, blocked.mode)
        assertTrue(blocked.reasons.any { it.contains("blocked") })
        assertEquals(HtmlRenderDecisionEngine.RenderMode.MARKDOWN, decisionEngine.decide("**plain**", manifest, BridgeSecurityPolicy.of()).mode)
    }

    @Test fun contextBridgeFifoAndEpochFrameCleanup() = run {
        val delivered = mutableListOf<XiaobaiContextBridge.ContextEvent>()
        val bridge = XiaobaiContextBridge(maxPendingPerFrame = 8) { _, event -> delivered += event }
        bridge.registerFrame("frame", 10)
        val names = listOf("chat_created", "chat_branched", "chat_deleted", "message_swiped", "message_updated", "variables_updated")
        names.forEach { assertTrue(bridge.publish("frame", 10, it)) }
        assertEquals(6, bridge.markReady("frame", 10))
        assertEquals(names, delivered.map { it.name })
        assertTrue(delivered.zipWithNext().all { (a, b) -> a.sequence < b.sequence })

        bridge.registerFrame("frame", 11, recreating = true)
        bridge.publish("frame", 11, "message_updated")
        assertEquals(1, bridge.revokeEpoch(11))
        assertEquals(0, bridge.pendingCount("frame", 11))
        bridge.registerFrame("frame", 12)
        bridge.publish("frame", 12, "chat_deleted")
        assertEquals(1, bridge.unregisterFrame("frame"))
    }

    @Test fun contextBridgePreservesInterruptedHeadOnRecreation() = run {
        val firstDeliveryEntered = CompletableDeferred<Unit>()
        val firstAttempt = java.util.concurrent.atomic.AtomicBoolean(true)
        val delivered = mutableListOf<Long>()
        val bridge = XiaobaiContextBridge(maxPendingPerFrame = 8) { _, event ->
            if (event.sequence == 1L && firstAttempt.compareAndSet(true, false)) {
                firstDeliveryEntered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            delivered += event.sequence
        }
        bridge.registerFrame("frame", 21)
        assertTrue(bridge.publish("frame", 21, "message_updated"))
        assertTrue(bridge.publish("frame", 21, "variables_updated"))
        val scope = kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext)
        val draining = scope.async { bridge.markReady("frame", 21) }
        firstDeliveryEntered.await()
        bridge.markRecreating("frame", 21)
        draining.join()
        assertEquals(2, bridge.pendingCount("frame", 21))

        assertEquals(2, bridge.markReady("frame", 21))
        assertEquals(listOf(1L, 2L), delivered)
        assertEquals(0, bridge.pendingCount("frame", 21))
    }

    @Test fun vareventSkipsMatchingNoOpAndKeepsEarlierVisibleEvent() = run {
        val engine = VareventEngine()
        val events = listOf(
            VareventEngine.EventDescriptor(0, "visible", "true", emptyList(), mapOf("display" to "Visible"), "display: Visible"),
            VareventEngine.EventDescriptor(1, "noop", "true", emptyList(), mapOf("display" to "  ", "js_execute" to ""), "display: blank, js_execute: blank"),
        )
        val result = engine.evaluate(events) { null }
        assertTrue(result is DomainResult.Ok<*>)
        assertEquals("Visible", (result as DomainResult.Ok).value.single().display)
        assertEquals("visible", result.value.single().event.id)
    }

    @Test fun contextBridgeRetainsEventsUntilActivationAndRecreationAreDeliverable() = run {
        val frameActivated = java.util.concurrent.atomic.AtomicBoolean(false)
        val delivered = mutableListOf<Long>()
        val bridge = XiaobaiContextBridge(maxPendingPerFrame = 8) { _, event ->
            check(frameActivated.get()) { "frame is not published as activated" }
            delivered += event.sequence
        }
        bridge.registerFrame("frame", 30)
        listOf("chat_created", "chat_branched", "message_updated").forEach { name ->
            assertTrue(bridge.publish("frame", 30, name))
        }
        var activationDeliveryFailed = false
        try { bridge.markReady("frame", 30) } catch (_: IllegalStateException) { activationDeliveryFailed = true }
        assertTrue(activationDeliveryFailed, "markReady must report a failed event sink")
        assertEquals(3, bridge.pendingCount("frame", 30), "failed sink attempts must leave queued events intact")
        frameActivated.set(true)
        assertEquals(3, bridge.markReady("frame", 30))

        frameActivated.set(false)
        bridge.markRecreating("frame", 30)
        listOf("variables_updated", "message_swiped", "chat_deleted").forEach { name ->
            assertTrue(bridge.publish("frame", 30, name))
        }
        var recreationDeliveryFailed = false
        try { bridge.markReady("frame", 30) } catch (_: IllegalStateException) { recreationDeliveryFailed = true }
        assertTrue(recreationDeliveryFailed, "markReady must report a failed event sink during recreation")
        assertEquals(3, bridge.pendingCount("frame", 30))
        frameActivated.set(true)
        assertEquals(3, bridge.markReady("frame", 30))

        assertEquals((1L..6L).toList(), delivered)
        assertEquals(0, bridge.pendingCount("frame", 30))
    }

    @Test fun routerDeduplicatesConcurrentRequestsWithSameEventId() = run {
        val handlerEntered = CompletableDeferred<Unit>()
        val releaseHandler = CompletableDeferred<Unit>()
        val executions = java.util.concurrent.atomic.AtomicInteger()
        val expected = RawJsonDocument.fromJsonString("{\"result\":\"shared\"}")
        val router = XiaobaiXRouter(mapOf("xiaobai.context" to {
            executions.incrementAndGet()
            handlerEntered.complete(Unit)
            releaseHandler.await()
            DomainResult.Ok(expected)
        }))
        val auth = BridgeAuthContext.of("proxy", "runtime", "frame", "token", "https://appassets.androidplatform.net")
        fun request(id: String) = BridgeRequestEnvelope.of(id, "frame", "xiaobai.context", 1, 0,
            RawJsonDocument.fromJsonString("{\"eventId\":\"same-event\"}"), runtimeId = "runtime")
        val scope = kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext)
        val first = scope.async { router.route(auth, request("first")) }
        handlerEntered.await()
        val second = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { router.route(auth, request("second")) }
        assertEquals(1, executions.get())
        releaseHandler.complete(Unit)
        val firstResponse = first.await()
        val secondResponse = second.await()
        assertEquals(1, executions.get())
        assertEquals(firstResponse, secondResponse)
        assertEquals(BridgeResponseStatus.OK, firstResponse.status)
        assertTrue(firstResponse.payload!!.canonicalEquals(expected))
    }

    @Test fun contextBridgeCancelsInflightDrainAcrossUnregisterAndReregistration() = run {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delivered = mutableListOf<XiaobaiContextBridge.ContextEvent>()
        val bridge = XiaobaiContextBridge(maxPendingPerFrame = 8) { _, event ->
            entered.complete(Unit)
            release.await()
            delivered += event
        }
        bridge.registerFrame("frame", 20)
        assertTrue(bridge.publish("frame", 20, "message_updated"))
        assertTrue(bridge.publish("frame", 20, "variables_updated"))
        val draining = kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext).async { bridge.markReady("frame", 20) }
        entered.await()
        assertEquals(2, bridge.pendingCount("frame", 20))
        assertEquals(2, bridge.unregisterFrame("frame"))
        bridge.registerFrame("frame", 20)
        release.complete(Unit)
        draining.await()
        assertTrue(delivered.isEmpty())
        assertEquals(0, bridge.pendingCount("frame", 20))
    }

    @Test fun stateNamespacesStayIsolatedAndExcludedRoutesReturnUnsupported() = run {
        val repo = ScopedVariableRepositoryImpl()
        val docs = ExtensionDocumentStoreImpl()
        val state = XiaobaiStateService(docs, repo)
        val scope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("state-chat"))
        val seed = RawJsonDocument.fromJsonString("""{"opaque":{"keep":true},"LittleWhiteBox_state2":{"v":2},"lwb-state3":{"v":3}}""")
        repo.write(scope, 4, 0, seed)
        val next2 = state.writeState(scope, 4, XiaobaiStateService.STATE2_NAMESPACE, JsonObject(mapOf("v" to JsonPrimitive(20))), 1)
        assertTrue(next2 is DomainResult.Ok<*>)
        val reread = (repo.read(scope, 4) as DomainResult.Ok).value.data.root as JsonObject
        assertEquals("3", (reread["lwb-state3"] as JsonObject)["v"].toString())
        assertEquals("true", ((reread["opaque"] as JsonObject)["keep"]).toString())

        val docsSeed = RawJsonDocument.fromJsonString("""{"unknown":{"keep":true},"other":{"sibling":7}}""")
        assertIsOk(docs.writeRaw("extension", 4, docsSeed))
        assertIsOk(state.writeNamespace("extension", XiaobaiStateService.STATE2_NAMESPACE, 4, 0, RawJsonDocument.fromJsonString("""{"state":{"n":2}}""")))
        val storedRaw = (docs.readRaw("extension", 4) as DomainResult.Ok).value.root as JsonObject
        assertEquals("7", (storedRaw["other"] as JsonObject)["sibling"].toString())
        assertEquals("true", ((storedRaw["unknown"] as JsonObject)["keep"]).toString())
        assertEquals("2", (((storedRaw[XiaobaiStateService.STATE2_NAMESPACE] as JsonObject)["state"] as JsonObject)["n"]).toString())

        val auth = BridgeAuthContext.of("proxy", "r", "f", "token", "https://appassets.androidplatform.net")
        val routerHandlers = mutableMapOf<String, suspend (BridgeRequestEnvelope) -> DomainResult<RawJsonDocument>>()
        listOf("context", "worldbook", "generate", "state", "varevent").forEach { tail ->
            routerHandlers["xiaobai.$tail"] = { DomainResult.Ok(RawJsonDocument.fromJsonString("{\"method\":\"$tail\"}")) }
        }
        val router = XiaobaiXRouter(routerHandlers)
        listOf("xiaobai", "xiaobaix").forEach { prefix ->
            listOf("context", "worldbook", "generate", "state", "varevent").forEach { tail ->
                val request = BridgeRequestEnvelope.of("q-$prefix-$tail", "f", "$prefix.$tail", 4, 0, RawJsonDocument.empty(), runtimeId = "r")
                assertEquals(BridgeResponseStatus.OK, router.route(auth, request).status)
            }
        }
        listOf("xiaobai", "xiaobaix").forEach { prefix ->
            listOf("ebook", "xiaobai_os", "assistant_agent", "cloud_tasks").forEach { feature ->
                val request = BridgeRequestEnvelope.of("q-$prefix-$feature", "f", "$prefix.$feature.open", 4, 0, RawJsonDocument.empty(), runtimeId = "r")
                val response = router.route(auth, request)
                assertEquals("capability_unsupported", response.errorCode)
                assertTrue(response.errorMessage.orEmpty().contains(feature))
            }
        }
        val unbound = XiaobaiCallGenerateBridge({ 4 }).callGenerate(4, JsonPrimitive("request"))
        assertTrue(unbound is DomainResult.Err && unbound.error is CapabilityUnsupportedError)
        var epoch = 4L
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val generator = XiaobaiCallGenerateBridge({ epoch }) { _, _ -> entered.complete(Unit); release.await(); JsonPrimitive("late") }
        val pending = kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext).async { generator.callGenerate(4, JsonPrimitive("request")) }
        entered.await()
        epoch = 5L
        release.complete(Unit)
        val late = pending.await()
        assertTrue(late is DomainResult.Err && late.error is DomainError.Cancelled)
    }
}
