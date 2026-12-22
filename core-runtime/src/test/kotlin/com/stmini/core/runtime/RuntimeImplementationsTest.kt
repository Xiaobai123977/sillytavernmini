package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RuntimeImplementationsTest {
    private fun <T> run(block: suspend CoroutineScope.() -> T): T = runBlocking(block = block)
    private fun key(kind: VariableScopeKind, i: Int) = when (kind) {
        VariableScopeKind.GLOBAL -> ScopeKey.of(kind, scopeId = "g$i")
        VariableScopeKind.PRESET -> ScopeKey.of(kind, presetId = PresetId("p$i"))
        VariableScopeKind.CHARACTER -> ScopeKey.of(kind, characterId = CharacterId("c$i"))
        VariableScopeKind.CHAT -> ScopeKey.of(kind, chatId = ChatId("ch$i"))
        VariableScopeKind.MESSAGE -> ScopeKey.of(kind, chatId = ChatId("ch$i"), messageId = MessageId("m$i"), swipeId = "s$i")
        VariableScopeKind.SCRIPT -> ScopeKey.of(kind, scriptId = "s$i")
        VariableScopeKind.EXTENSION -> ScopeKey.of(kind, extensionId = "e$i")
    }

    @Test fun namespaceWritesRetainNeighborNamespacesAndUnknownFields() = run {
        val store = ExtensionDocumentStoreImpl()
        val raw = RawJsonDocument.fromJsonString("{\"unknown\":{\"keep\":true},\"a\":{\"x\":1},\"b\":{\"opaque\":[1,2]}}")
        assertInstanceOf(DomainResult.Ok::class.java, store.writeRaw("ext", 1, raw))
        store.writeNamespace("ext", "a", 1, 1, RawJsonDocument.fromJsonString("{\"x\":2}"))
        val result = store.readRaw("ext", 1) as DomainResult.Ok
        assertEquals("{\"x\":2}", result.value.root.jsonObject["a"].toString())
        assertEquals("{\"opaque\":[1,2]}", result.value.root.jsonObject["b"].toString())
        assertEquals("true", result.value.root.jsonObject["unknown"]!!.jsonObject["keep"].toString())
    }

    @Test fun sevenScopesRevisionConflictEpochAndSerialization() = run {
        val repo = ScopedVariableRepositoryImpl()
        VariableScopeKind.entries.forEachIndexed { i, kind ->
            val k = key(kind, i)
            val write = repo.write(k, 3, 0, RawJsonDocument.fromJsonString("{\"v\":$i}")) as DomainResult.Ok
            assertInstanceOf(VariableCommitResult.Committed::class.java, write.value)
            assertEquals(1, (repo.read(k, 3) as DomainResult.Ok).value.revision)
            assertInstanceOf(VariableCommitResult.Conflict::class.java, (repo.write(k, 3, 0, RawJsonDocument.empty()) as DomainResult.Ok).value)
            assertInstanceOf(DomainResult.Err::class.java, repo.read(k, 2))
        }
        val k = key(VariableScopeKind.SCRIPT, 20)
        repo.write(k, 8, 0, RawJsonDocument.empty())
        val results = coroutineScope { (1..30).map { async { repo.write(k, 8, 1, RawJsonDocument.fromJsonString("{\"n\":$it}")) } }.awaitAll() }
        assertEquals(1, results.count { it is DomainResult.Ok && it.value is VariableCommitResult.Committed })
        assertEquals(29, results.count { it is DomainResult.Ok && it.value is VariableCommitResult.Conflict })
        assertEquals(9, repo.bumpScopeEpoch(k))
        assertInstanceOf(DomainResult.Err::class.java, repo.write(k, 8, 1, RawJsonDocument.empty()))
    }

    @Test fun approvalLifecycleAndEpochRevocationKeepPersistedGrant() = run {
        val store = ExtensionApprovalStoreImpl()
        fun pending(id: String, epoch: Long) = ExtensionApprovalRequest.createPending(id, "f", "cap.$id", "test", 1, epoch)
        val p = (store.create(pending("p", 5)) as DomainResult.Ok).value
        val t = (store.create(pending("t", 5)) as DomainResult.Ok).value
        val d = (store.create(pending("d", 6)) as DomainResult.Ok).value
        val stale = store.resolve("p", true, false, 0, 2)
        assertInstanceOf(DomainResult.Err::class.java, stale)
        store.resolve("p", true, true, p.revision, 2)
        store.resolve("t", true, false, t.revision, 2)
        store.resolve("d", false, false, d.revision, 2)
        store.create(pending("pending", 5))
        assertEquals(2, (store.revokeEpoch(5, 10) as DomainResult.Ok).value)
        assertEquals(ExtensionApprovalStatus.APPROVED, ((store.get("p") as DomainResult.Ok).value)!!.status)
        assertEquals(ExtensionApprovalStatus.EXPIRED, ((store.get("t") as DomainResult.Ok).value)!!.status)
        assertEquals(ExtensionApprovalStatus.DENIED, ((store.get("d") as DomainResult.Ok).value)!!.status)
        val durable = (store.get("p") as DomainResult.Ok).value!!
        assertEquals(ExtensionApprovalStatus.EXPIRED, (store.revokePersistedGrant("p", durable.revision, 11) as DomainResult.Ok).value.status)
    }

    @Test fun detectorUsesStructuredNamespacesAndAllCommunityCards() {
        val detector = CapabilityManifestDetector()
        val falsePositive = detector.detect(RawJsonDocument.fromJsonString("{\"description\":\"world mvu <div>\"}"))
        assertEquals(CapabilityLevel.L0, falsePositive.level)
        val nested = detector.detect(RawJsonDocument.fromJsonString("{\"data\":{\"extensions\":{\"th_scripts\":[\"x\",{}],\"world\":{}}},\"description\":\"<script>\"}"))
        assertEquals("array_mixed", nested.detectedFormats["th_scripts"])
        assertTrue("world" in nested.unsupportedCapabilities)
        listOf("mvu_sample_card.json", "tavern_helper_script_card.json", "th_probe_card.json", "world_simulator_render_card.json", "xiaobaix_chicago_world.json").forEach { name ->
            val raw = checkNotNull(javaClass.getResourceAsStream("/test_cards/$name")).bufferedReader().use { RawJsonDocument.fromJsonString(it.readText()) }
            val manifest = detector.detect(raw)
            assertTrue(manifest.capabilities.isNotEmpty(), "$name should have detected markers")
            assertTrue(manifest.level != CapabilityLevel.L0, name)
        }
    }

    private fun registeredBridge(policy: BridgeSecurityPolicy = BridgeSecurityPolicy.of(), handler: suspend (BridgeAuthContext, BridgeRequestEnvelope) -> DomainResult<RawJsonDocument> = { _, _ -> DomainResult.Ok(RawJsonDocument.empty()) }): Pair<WebViewBridgeImpl, BridgeAuthContext> {
        val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl(), { policy }, handler = handler, grantedCapabilities = { setOf("read") })
        val spec = FrameRegistration.of("f", FrameKind.MESSAGE_FRAME, "null", 7, requestedCapabilities = setOf("read"), runtimeId = "r", authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY)
        val handle = runBlocking { (bridge.registerFrame(spec) as DomainResult.Ok).value }
        bridge.bindWindowProxy("f", "proxy")
        val auth = BridgeAuthContext.of("proxy", "r", "f", handle.frameToken, "null", handle.tokenGeneration)
        return bridge to auth
    }
    private fun message(extra: String = "") = "{\"requestId\":\"q\",\"frameId\":\"f\",\"method\":\"read\",\"capability\":\"read\",\"scopeEpoch\":7,\"baseRevision\":0$extra}"

    @Test fun bridgeProtocolChecksPrecedeAuthAndAuthRotationAndOpaqueLifecycle() = run {
        val (bridge, auth) = registeredBridge(BridgeSecurityPolicy.of(maxMessageBytes = 220, maxJsonDepth = 3, maxIdentifierLength = 32))
        assertEquals(BridgeResponseStatus.PROTOCOL_ERROR, bridge.handleAuthenticatedMessage(auth, ByteArray(221)).status)
        assertEquals(BridgeResponseStatus.PROTOCOL_ERROR, bridge.handleAuthenticatedMessage(auth.copyFor(windowProxyId = "wrong"), "{\"a\":{\"b\":{\"c\":{}}}}".toByteArray()).status)
        assertEquals(BridgeResponseStatus.PROTOCOL_ERROR, bridge.handleAuthenticatedMessage(auth, "{\"identifier-that-is-far-too-long-for-policy\":1}".toByteArray()).status)
        assertEquals(BridgeResponseStatus.DENIED, bridge.handleAuthenticatedMessage(auth.copyFor(windowProxyId = "wrong"), message().toByteArray()).status)
        assertEquals(BridgeResponseStatus.OK, bridge.handleAuthenticatedMessage(auth, message().toByteArray()).status)
        val rotated = (bridge.rotateFrameToken("f") as DomainResult.Ok).value
        assertEquals(BridgeResponseStatus.EXPIRED_EPOCH, bridge.handleAuthenticatedMessage(auth, message().toByteArray()).status)
        val fresh = BridgeAuthContext.of("proxy", "r", "f", rotated.frameToken, "null", rotated.tokenGeneration)
        assertEquals(BridgeResponseStatus.OK, bridge.handleAuthenticatedMessage(fresh, message().toByteArray()).status)
        bridge.revokeEpoch(7)
        assertEquals(BridgeResponseStatus.DENIED, bridge.handleAuthenticatedMessage(fresh, message().toByteArray()).status)
    }

    @Test fun forgedCapabilityNeedsApprovalAndTimeoutCancelsHandler() = run {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val store = ExtensionApprovalStoreImpl()
        val bridge = WebViewBridgeImpl(store, { BridgeSecurityPolicy.of(requestTimeoutMs = 40) }, grantedCapabilities = { setOf("read") }, handler = { _, _ ->
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        })
        val spec = FrameRegistration.of("f", FrameKind.HOST, "https://host.test", 3, runtimeId = "r")
        val h = (bridge.registerFrame(spec) as DomainResult.Ok).value; bridge.bindWindowProxy("f", "p")
        val auth = BridgeAuthContext.of("p", "r", "f", h.frameToken, "https://host.test")
        val forged = message().replace("\"read\"", "\"admin\"").replace("\"scopeEpoch\":7", "\"scopeEpoch\":3")
        assertEquals(BridgeResponseStatus.APPROVAL_REQUIRED, bridge.handleAuthenticatedMessage(auth, forged.toByteArray()).status)
        val regular = forged.replace("\"admin\"", "\"read\"")
        assertEquals(BridgeResponseStatus.TIMEOUT, bridge.handleAuthenticatedMessage(auth, regular.toByteArray()).status)
        started.await(); cancelled.await()
    }

    @Test fun epochRevocationCancelsInflightAndCallerCancellationPropagates() = run {
        suspend fun scenario(callerCancels: Boolean): Pair<BridgeResponseStatus?, Boolean> {
            val started = CompletableDeferred<Unit>(); val cancelled = CompletableDeferred<Unit>()
            val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl(), { BridgeSecurityPolicy.of(requestTimeoutMs = 5000) }, grantedCapabilities = { setOf("read") }, handler = { _, _ -> started.complete(Unit); try { awaitCancellation() } finally { cancelled.complete(Unit) } })
            val spec = FrameRegistration.of("f", FrameKind.HOST, "https://host.test", if (callerCancels) 4 else 5, runtimeId = "r")
            val h = (bridge.registerFrame(spec) as DomainResult.Ok).value; bridge.bindWindowProxy("f", "p")
            val auth = BridgeAuthContext.of("p", "r", "f", h.frameToken, "https://host.test")
            val bytes = message().replace("\"scopeEpoch\":7", "\"scopeEpoch\":${spec.scopeEpoch}").toByteArray()
            val job = async { bridge.handleAuthenticatedMessage(auth, bytes) }
            started.await()
            if (callerCancels) { job.cancel(); val cancelledException = try { job.await(); null } catch (e: CancellationException) { e }; assertNotNull(cancelledException) }
            else bridge.revokeEpoch(spec.scopeEpoch)
            cancelled.await()
            return if (callerCancels) null to true else job.await().status to true
        }
        assertEquals(BridgeResponseStatus.EXPIRED_EPOCH, scenario(false).first)
        assertTrue(scenario(true).second)
    }

    private fun BridgeAuthContext.copyFor(windowProxyId: String = this.windowProxyId) = BridgeAuthContext.of(windowProxyId, runtimeId, frameId, frameToken, sourceOrigin, tokenGeneration, authMode)
}
