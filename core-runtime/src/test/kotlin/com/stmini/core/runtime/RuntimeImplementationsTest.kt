package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RuntimeImplementationsTest {
    private fun <T> run(block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(10_000) { block() } }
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
        val expected = mapOf(
            "mvu_sample_card.json" to (setOf("external_urls", "mvu", "regex_scripts", "tavern_helper") to CapabilityLevel.L3),
            "tavern_helper_script_card.json" to (setOf("tavern_helper") to CapabilityLevel.L2),
            "th_probe_card.json" to (setOf("th_scripts") to CapabilityLevel.L2),
            "world_simulator_render_card.json" to (setOf("html_script") to CapabilityLevel.L2),
            "xiaobaix_chicago_world.json" to (setOf("LittleWhiteBox", "varevent") to CapabilityLevel.L3),
            "legacy_quirky_v1_v2_card.json" to (emptySet<String>() to CapabilityLevel.L0),
            "mvu_nested_status_card.json" to (setOf("mvu") to CapabilityLevel.L3),
            "th_full_bridge_card.json" to (setOf("tavern_helper", "html_script") to CapabilityLevel.L2),
            "xbx_l3_external_card.json" to (setOf("LittleWhiteBox", "varevent", "html_script", "external_https_resources", "external_urls") to CapabilityLevel.L3),
            "charx_multi_asset_card.json" to (setOf("world") to CapabilityLevel.L3),
            "byaf_native_card.json" to (emptySet<String>() to CapabilityLevel.L0),
        )
        expected.forEach { (name, result) ->
            val raw = checkNotNull(javaClass.getResourceAsStream("/test_cards/$name")).bufferedReader().use { RawJsonDocument.fromJsonString(it.readText()) }
            val manifest = detector.detect(raw)
            assertEquals(result.first, manifest.capabilities, name)
            assertEquals(result.second, manifest.level, name)
        }
        val littleWhiteBox = detector.detect(RawJsonDocument.fromJsonString("""{"data":{"extensions":{"LittleWhiteBox":{"enabled":true}}}}"""))
        assertEquals(setOf("LittleWhiteBox"), littleWhiteBox.capabilities)
        assertEquals(CapabilityLevel.L3, littleWhiteBox.level)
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

    @Test fun approvalCreateRacingEpochRevocationNeverLeavesPending() = run {
        withTimeout(10_000) {
            val store = ExtensionApprovalStoreImpl()
            repeat(100) { iteration ->
                val epoch = 1000L + iteration
                val gate = CompletableDeferred<Unit>()
                val create = async {
                    gate.await()
                    store.create(ExtensionApprovalRequest.createPending("race-$iteration", "frame-$iteration", "cap", "race", 1, epoch))
                }
                val revoke = async { gate.await(); store.revokeEpoch(epoch, 2) }
                gate.complete(Unit)
                val created = create.await()
                revoke.await()
                val result = created as? DomainResult.Ok
                if (result != null) assertEquals(ExtensionApprovalStatus.EXPIRED, (store.get(result.value.requestId) as DomainResult.Ok).value!!.status)
                assertTrue((store.listPending() as DomainResult.Ok).value.none { it.scopeEpoch == epoch })
            }
        }
    }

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

    @Test fun registerRejectsPermanentlyRevokedEpochAndFacadeTracksFrameCountImmediately() = run {
        val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl())
        val facade = ExtensionFacadeImpl(bridge, ExtensionApprovalStoreImpl())
        val spec = FrameRegistration.of("counted", FrameKind.HOST, "https://host.test", 17, runtimeId = "r")
        assertEquals(0, facade.runtimeState.value.activeFrameCount)
        assertInstanceOf(DomainResult.Ok::class.java, bridge.registerFrame(spec))
        assertEquals(1, facade.runtimeState.value.activeFrameCount)
        bridge.unregisterFrame("counted")
        assertEquals(0, facade.runtimeState.value.activeFrameCount)
        bridge.registerFrame(spec)
        assertEquals(1, facade.runtimeState.value.activeFrameCount)
        bridge.revokeEpoch(17)
        assertEquals(0, facade.runtimeState.value.activeFrameCount)
        val rejected = bridge.registerFrame(FrameRegistration.of("again", FrameKind.HOST, "https://host.test", 17, runtimeId = "r"))
        assertInstanceOf(DomainResult.Err::class.java, rejected)
        assertEquals(0, facade.runtimeState.value.activeFrameCount)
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

    @Test fun unregisterDuringApprovalCreationDoesNotLeavePendingApproval() = run {
        withTimeout(10_000) {
            val backing = ExtensionApprovalStoreImpl()
            val createEntered = CompletableDeferred<Unit>()
            val finishCreate = CompletableDeferred<Unit>()
            val store = object : ExtensionApprovalStore by backing {
                override suspend fun create(request: ExtensionApprovalRequest): DomainResult<ExtensionApprovalRequest> {
                    createEntered.complete(Unit)
                    finishCreate.await()
                    return backing.create(request)
                }
            }
            val bridge = WebViewBridgeImpl(store)
            val spec = FrameRegistration.of("approval-unregister-race", FrameKind.HOST, "https://host.test", 83, runtimeId = "r")
            val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
            bridge.bindWindowProxy(spec.frameId, "proxy")
            val auth = BridgeAuthContext.of("proxy", "r", spec.frameId, handle.frameToken, "https://host.test")
            val bytes = message().replace("\"frameId\":\"f\"", "\"frameId\":\"${spec.frameId}\"")
                .replace("\"capability\":\"read\"", "\"capability\":\"admin\"")
                .replace("\"scopeEpoch\":7", "\"scopeEpoch\":83").toByteArray()
            val response = async { bridge.handleAuthenticatedMessage(auth, bytes) }
            createEntered.await()
            assertInstanceOf(DomainResult.Ok::class.java, bridge.unregisterFrame(spec.frameId))
            finishCreate.complete(Unit)
            assertEquals(BridgeResponseStatus.DENIED, response.await().status)
            assertTrue((store.listPending() as DomainResult.Ok).value.isEmpty())
        }
    }

    @Test fun tokenRotationDuringApprovalCreationExpiresAndCleansPendingApproval() = run {
        withTimeout(10_000) {
            val backing = ExtensionApprovalStoreImpl()
            val createEntered = CompletableDeferred<Unit>()
            val finishCreate = CompletableDeferred<Unit>()
            val store = object : ExtensionApprovalStore by backing {
                override suspend fun create(request: ExtensionApprovalRequest): DomainResult<ExtensionApprovalRequest> {
                    createEntered.complete(Unit)
                    finishCreate.await()
                    return backing.create(request)
                }
            }
            val bridge = WebViewBridgeImpl(store)
            val spec = FrameRegistration.of("approval-rotate-race", FrameKind.HOST, "https://host.test", 84, runtimeId = "r")
            val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
            bridge.bindWindowProxy(spec.frameId, "proxy")
            val auth = BridgeAuthContext.of("proxy", "r", spec.frameId, handle.frameToken, "https://host.test")
            val bytes = message().replace("\"frameId\":\"f\"", "\"frameId\":\"${spec.frameId}\"")
                .replace("\"capability\":\"read\"", "\"capability\":\"admin\"")
                .replace("\"scopeEpoch\":7", "\"scopeEpoch\":84").toByteArray()
            val response = async { bridge.handleAuthenticatedMessage(auth, bytes) }
            createEntered.await()
            assertInstanceOf(DomainResult.Ok::class.java, bridge.rotateFrameToken(spec.frameId))
            finishCreate.complete(Unit)
            assertEquals(BridgeResponseStatus.EXPIRED_EPOCH, response.await().status)
            assertTrue((store.listPending() as DomainResult.Ok).value.isEmpty())
        }
    }

    @Test fun unregisterFrameCancelsInflightDispatch() = run {

        withTimeout(10_000) {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl(), handler = { _, _ ->
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }, grantedCapabilities = { setOf("read") })
            val spec = FrameRegistration.of("unregister-race", FrameKind.HOST, "https://host.test", 81, runtimeId = "r")
            val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
            bridge.bindWindowProxy(spec.frameId, "proxy")
            val auth = BridgeAuthContext.of("proxy", "r", spec.frameId, handle.frameToken, "https://host.test")
            val bytes = message().replace("\"frameId\":\"f\"", "\"frameId\":\"${spec.frameId}\"").replace("\"scopeEpoch\":7", "\"scopeEpoch\":81").toByteArray()
            val dispatch = async { bridge.handleAuthenticatedMessage(auth, bytes) }
            entered.await()
            assertInstanceOf(DomainResult.Ok::class.java, bridge.unregisterFrame(spec.frameId))
            assertEquals(BridgeResponseStatus.DENIED, dispatch.await().status)
            cancelled.await()
        }
    }

    @Test fun tokenRotationCancelsInflightDispatch() = run {
        withTimeout(10_000) {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl(), grantedCapabilities = { setOf("read") }, handler = { _, _ ->
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            })
            val handle = (bridge.registerFrame(FrameRegistration.of("f", FrameKind.HOST, "https://host.test", 7)) as DomainResult.Ok).value
            assertTrue(bridge.bindWindowProxy("f", "proxy"))
            val auth = BridgeAuthContext.of("proxy", "default", "f", handle.frameToken, "https://host.test")
            val request = async { bridge.handleAuthenticatedMessage(auth, message().toByteArray()) }
            entered.await()
            assertInstanceOf(DomainResult.Ok::class.java, bridge.rotateFrameToken("f"))
            assertEquals(BridgeResponseStatus.EXPIRED_EPOCH, request.await().status)
            cancelled.await()
        }
    }

    @Test fun tokenRotationBeforeDispatchAdmissionRejectsStaleAuth() = run {
        withTimeout(10_000) {
            val entered = CompletableDeferred<Unit>()
            val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl(), handler = { _, _ ->
                entered.complete(Unit)
                DomainResult.Ok(RawJsonDocument.empty())
            }, grantedCapabilities = { setOf("read") })
            val spec = FrameRegistration.of("rotate-race", FrameKind.HOST, "https://host.test", 82, runtimeId = "r")
            val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
            bridge.bindWindowProxy(spec.frameId, "proxy")
            val auth = BridgeAuthContext.of("proxy", "r", spec.frameId, handle.frameToken, "https://host.test")
            val rotated = (bridge.rotateFrameToken(spec.frameId) as DomainResult.Ok).value
            val bytes = message().replace("\"frameId\":\"f\"", "\"frameId\":\"${spec.frameId}\"").replace("\"scopeEpoch\":7", "\"scopeEpoch\":82").toByteArray()
            assertEquals(BridgeResponseStatus.EXPIRED_EPOCH, bridge.handleAuthenticatedMessage(auth, bytes).status)
            assertFalse(entered.isCompleted)
            val fresh = BridgeAuthContext.of("proxy", "r", spec.frameId, rotated.frameToken, "https://host.test", rotated.tokenGeneration)
            assertEquals(BridgeResponseStatus.OK, bridge.handleAuthenticatedMessage(fresh, bytes).status)
            entered.await()
        }
    }

    @Test fun revokeEpochCancelsDispatchEvenWhenHandlerStartsConcurrently() = run {
        withTimeout(10_000) { repeat(100) { epoch ->
            val entered = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl(), handler = { _, _ ->
                entered.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }, grantedCapabilities = { setOf("read") })
            val spec = FrameRegistration.of("race-$epoch", FrameKind.HOST, "https://host.test", epoch.toLong(), runtimeId = "r")
            val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
            bridge.bindWindowProxy(spec.frameId, "proxy")
            val auth = BridgeAuthContext.of("proxy", "r", spec.frameId, handle.frameToken, "https://host.test")
            val bytes = message().replace("\"frameId\":\"f\"", "\"frameId\":\"${spec.frameId}\"").replace("\"scopeEpoch\":7", "\"scopeEpoch\":${spec.scopeEpoch}").toByteArray()
            val dispatch = async { bridge.handleAuthenticatedMessage(auth, bytes) }
            bridge.revokeEpoch(spec.scopeEpoch)
            val response = dispatch.await()
            assertTrue(response.status == BridgeResponseStatus.EXPIRED_EPOCH || response.status == BridgeResponseStatus.DENIED)
            if (entered.isCompleted) stopped.await()
        }
        }
    }

    @Test fun oneTimeApprovalIsConsumedAndPersistedGrantIsLiveRevocable() = run {
        val store = ExtensionApprovalStoreImpl()
        val bridge = WebViewBridgeImpl(store, grantedCapabilities = { emptySet() }, handler = { _, _ -> DomainResult.Ok(RawJsonDocument.fromJsonString("{\"ok\":true}")) })
        val spec = FrameRegistration.of("approval-frame", FrameKind.HOST, "https://host.test", 91, runtimeId = "runtime")
        val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
        bridge.bindWindowProxy(spec.frameId, "proxy")
        val auth = BridgeAuthContext.of("proxy", "runtime", spec.frameId, handle.frameToken, "https://host.test")
        fun request(method: String) = "{\"requestId\":\"$method\",\"frameId\":\"approval-frame\",\"scopeEpoch\":91,\"baseRevision\":0,\"method\":\"$method\",\"params\":{}}".toByteArray()
        assertEquals(BridgeResponseStatus.APPROVAL_REQUIRED, bridge.handleAuthenticatedMessage(auth, request("one.time")).status)
        val pending = (store.listPending() as DomainResult.Ok).value.single()
        store.resolve(pending.requestId, true, false, pending.revision, 2)
        assertEquals(BridgeResponseStatus.OK, bridge.handleAuthenticatedMessage(auth, request("one.time")).status)
        assertEquals(BridgeResponseStatus.APPROVAL_REQUIRED, bridge.handleAuthenticatedMessage(auth, request("one.time")).status)

        assertEquals(BridgeResponseStatus.APPROVAL_REQUIRED, bridge.handleAuthenticatedMessage(auth, request("durable")).status)
        val durable = (store.listPending() as DomainResult.Ok).value.single { it.capability == "durable" }
        store.resolve(durable.requestId, true, true, durable.revision, 3)
        assertEquals(BridgeResponseStatus.OK, bridge.handleAuthenticatedMessage(auth, request("durable")).status)
        val approved = (store.listPersisted() as DomainResult.Ok).value.single { it.capability == "durable" }
        store.revokePersistedGrant(approved.requestId, approved.revision, 4)
        assertEquals(BridgeResponseStatus.APPROVAL_REQUIRED, bridge.handleAuthenticatedMessage(auth, request("durable")).status)
    }

    @Test fun permanentlyExcludedMethodNeverCreatesApproval() = run {
        val store = ExtensionApprovalStoreImpl()
        val bridge = WebViewBridgeImpl(store, grantedCapabilities = { emptySet() })
        val spec = FrameRegistration.of("excluded-frame", FrameKind.HOST, "https://host.test", 92, runtimeId = "runtime")
        val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
        bridge.bindWindowProxy(spec.frameId, "proxy")
        val auth = BridgeAuthContext.of("proxy", "runtime", spec.frameId, handle.frameToken, "https://host.test")
        val raw = "{\"requestId\":\"excluded\",\"frameId\":\"excluded-frame\",\"scopeEpoch\":92,\"method\":\"xiaobai.ebook.get\",\"params\":{}}"
        assertEquals(BridgeResponseStatus.DENIED, bridge.handleAuthenticatedMessage(auth, raw.toByteArray()).status)
        assertTrue((store.listPending() as DomainResult.Ok).value.isEmpty())
    }

    @Test fun globalScopeIdentityIsStableAcrossHostsAndRevocationOnlyExpiresOldHost() = run {
        val repo = ScopedVariableRepositoryImpl()
        val global = ScopeKey.of(VariableScopeKind.GLOBAL)
        val legacyGlobal = ScopeKey.of(VariableScopeKind.GLOBAL, scopeId = "anything")
        assertEquals(global, legacyGlobal)
        repo.write(global, 1, 0, RawJsonDocument.fromJsonString("{\"value\":1}"))
        val hostB = repo.read(legacyGlobal, 2) as DomainResult.Ok
        assertEquals("1", hostB.value.data.root.jsonObject["value"].toString())
        repo.revokeEpoch(1)
        assertTrue(repo.read(global, 1) is DomainResult.Err)
        val expiredWrite = repo.write(global, 1, 1, RawJsonDocument.empty()) as DomainResult.Ok
        assertTrue(expiredWrite.value is VariableCommitResult.ExpiredEpoch)
        val hostBWrite = repo.write(global, 2, 1, RawJsonDocument.fromJsonString("{\"value\":2}")) as DomainResult.Ok
        assertTrue(hostBWrite.value is VariableCommitResult.Committed)
    }

    private fun BridgeAuthContext.copyFor(windowProxyId: String = this.windowProxyId) = BridgeAuthContext.of(windowProxyId, runtimeId, frameId, frameToken, sourceOrigin, tokenGeneration, authMode)

}
