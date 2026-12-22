package com.stmini.core.model

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlinx.coroutines.flow.MutableStateFlow

class Phase2ContractTest {
    @Test fun scopesAndMessageTargetsResolveRealChatMessages() {
        val key = ScopeKey.of(VariableScopeKind.MESSAGE, chatId = ChatId("chat"), messageId = MessageId("msg"), swipeId = "swipe-1")
        assertEquals(VariableScopeKind.MESSAGE, key.kind)
        val messages = listOf(message("sys", true), message("user", false), message("sys2", true), message("assistant", false))
        assertEquals(3, MessageIndexTarget.LatestNonSystem.resolveIndex(messages))
        assertEquals(3, MessageIndexTarget.NumericIndex(-1).resolveIndex(messages))
        assertEquals(0, MessageIndexTarget.NumericIndex(-4).resolveIndex(messages))
        assertNull(MessageIndexTarget.NumericIndex(-5).resolveIndex(messages))
        assertNull(MessageIndexTarget.LatestNonSystem.resolveIndex(listOf(message("system", true))))
        assertThrows(IllegalArgumentException::class.java) { ScopeKey.of(VariableScopeKind.MESSAGE) }
    }

    @Test fun chatMessagesFreezeInputsAndDeleteActiveEarlierAndTrailingSwipesCorrectly() {
        val swipes = mutableListOf("one", "two", "three")
        val data = mutableListOf(RawJsonDocument.fromJsonString("{\"v\":1}"), RawJsonDocument.fromJsonString("{\"v\":2}"), RawJsonDocument.fromJsonString("{\"v\":3}"))
        val original = ChatMessage.of(MessageId("m"), "assistant", "A", null, "two", swipes, 1, false, 0, RawJsonDocument.empty(), data, data, true)
        swipes.clear(); data.clear()
        assertEquals(3, original.swipes.size)
        assertTrue(original.isHidden)
        val earlier = assertInstanceOf(DomainResult.Ok::class.java, original.withoutSwipe(0)).value as ChatMessage
        assertEquals(listOf("two", "three"), earlier.swipes)
        assertEquals(0, earlier.activeSwipeIndex)
        assertEquals("two", earlier.text)
        assertEquals("{\"v\":2}", earlier.swipesData[0].root.toString())
        val active = (original.withoutSwipe(1) as DomainResult.Ok).value
        assertEquals(listOf("one", "three"), active.swipes)
        assertEquals(1, active.activeSwipeIndex)
        assertEquals("three", active.text)
        val trailing = (original.withoutSwipe(2) as DomainResult.Ok).value
        assertEquals(listOf("one", "two"), trailing.swipes)
        assertEquals(1, trailing.activeSwipeIndex)
        assertEquals("two", trailing.text)
        assertEquals(2, trailing.swipesData.size)
        assertThrows(UnsupportedOperationException::class.java) { (original.swipes as MutableList<String>).clear() }
        val last = ChatMessage.of(MessageId("last"), "assistant", "A", null, "only", listOf("only"), 0, false, 0, RawJsonDocument.empty())
        val rejected = last.withoutSwipe(0) as DomainResult.Err
        assertEquals("cannot_delete_last_swipe", rejected.error.code)
    }

    @Test fun bridgeAuthNormalizesOriginEnforcesOpaqueModeAndFreezesAuthData() {
        val revisions = linkedMapOf("chat:c" to 3L)
        val envelope = BridgeRequestEnvelope.of("r", "f", "write", 4, 3, RawJsonDocument.empty(), runtimeId = "rt", targetRevisions = revisions, tokenGeneration = 7)
        revisions["chat:c"] = 8
        assertEquals(3L, envelope.targetRevisions.getValue("chat:c"))
        assertEquals(7L, envelope.tokenGeneration)
        assertThrows(UnsupportedOperationException::class.java) { (envelope.targetRevisions as MutableMap).clear() }
        val auth = BridgeAuthContext.of("proxy", "rt", "f", "token", "HTTPS://EXAMPLE.COM:443", 8)
        assertEquals("https://example.com", auth.sourceOrigin)
        assertEquals(8L, auth.tokenGeneration)
        assertThrows(IllegalArgumentException::class.java) { BridgeAuthContext.of("p", "r", "f", "t", "*") }
        assertThrows(Exception::class.java) { BridgeAuthContext.of("p", "r", "f", "t", "file:///tmp") }
        assertThrows(IllegalArgumentException::class.java) { BridgeAuthContext.of("p", "r", "f", "t", "null", authMode = OriginAuthMode.STANDARD_ORIGIN) }
        assertThrows(IllegalArgumentException::class.java) { BridgeAuthContext.of("p", "r", "f", "t", "https://example.com", authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY) }
        assertThrows(IllegalArgumentException::class.java) { FrameRegistration.of("f", FrameKind.MESSAGE_FRAME, "null", 4) }
        assertThrows(IllegalArgumentException::class.java) { FrameRegistration.of("f", FrameKind.MESSAGE_FRAME, "https://example.com", 4, authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY) }
        val frame = FrameRegistration.of("f", FrameKind.MESSAGE_FRAME, "null", 4, authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY, tokenGeneration = 2)
        val handle = FrameHandle.of("f", "rotated", 4, emptySet(), authMode = frame.authMode, tokenGeneration = 3)
        assertEquals("null", frame.expectedOrigin)
        assertEquals(OriginAuthMode.OPAQUE_WINDOW_PROXY, handle.authMode)
        assertTrue(handle.tokenGeneration > frame.tokenGeneration)
        assertEquals(4L, handle.rotated("next-token").tokenGeneration)
    }

    @Test fun authenticatedBridgePortReceivesAndEnforcesEveryAuthField() {
        val port = AuthCheckingBridgePort()
        val auth = BridgeAuthContext.of("proxy-1", "runtime-1", "frame-1", "token-1", "null", 9,
            OriginAuthMode.OPAQUE_WINDOW_PROXY)
        assertEquals(BridgeResponseStatus.OK, runSuspend { port.handleAuthenticatedMessage(auth, byteArrayOf(1)) }.status)
        assertEquals("proxy-1", port.received?.windowProxyId)
        assertEquals("runtime-1", port.received?.runtimeId)
        assertEquals(9L, port.received?.tokenGeneration)
        assertEquals(OriginAuthMode.OPAQUE_WINDOW_PROXY, port.received?.authMode)
        assertEquals(BridgeResponseStatus.EXPIRED_EPOCH,
            runSuspend { port.handleAuthenticatedMessage(auth.copyForTest(tokenGeneration = 8), byteArrayOf()) }.status)
        assertEquals(BridgeResponseStatus.DENIED,
            runSuspend { port.handleAuthenticatedMessage(auth.copyForTest(windowProxyId = "other"), byteArrayOf()) }.status)
    }

    @Test fun approvalLifecycleMakesEpochRevocationAndPersistedGrantsUnambiguous() {
        val store = TestApprovalStore()
        val pending = ExtensionApprovalRequest.createPending("pending", "f", "storage", "Read", 10, 4)
        val transient = ExtensionApprovalRequest.createPending("transient", "f", "storage", "Read", 10, 4)
        val durable = ExtensionApprovalRequest.createPending("durable", "f", "storage", "Read", 10, 4)
        runSuspend { store.create(pending); store.create(transient); store.create(durable) }
        runSuspend { store.resolve("transient", true, false, 1, 20) }
        runSuspend { store.resolve("durable", true, true, 1, 21) }
        assertEquals(2, (runSuspend { store.revokeEpoch(4, 25) } as DomainResult.Ok).value)
        assertEquals(ExtensionApprovalStatus.EXPIRED, (runSuspend { store.get("pending") } as DomainResult.Ok).value?.status)
        assertEquals(ExtensionApprovalStatus.EXPIRED, (runSuspend { store.get("transient") } as DomainResult.Ok).value?.status)
        assertEquals(ExtensionApprovalStatus.APPROVED, (runSuspend { store.get("durable") } as DomainResult.Ok).value?.status)
        assertEquals(listOf("durable"), runSuspend { store.listPersisted() }.value.map { it.requestId })
        assertTrue(runSuspend { store.resolve("pending", true, false, 2, 30) } is DomainResult.Err)
        assertTrue(runSuspend { store.resolve("transient", true, false, 2, 30) } is DomainResult.Err)
        assertTrue(runSuspend { store.resolve("durable", true, false, 2, 30) } is DomainResult.Err)
        assertEquals(ExtensionApprovalStatus.EXPIRED,
            (runSuspend { store.revokePersistedGrant("durable", 2, 31) } as DomainResult.Ok).value.status)
        assertTrue(runSuspend { store.listPersisted() }.value.isEmpty())
        val denied = (ExtensionApprovalRequest.createPending("denied", "f", "storage", "x", 0).deny(1) as DomainResult.Ok).value
        val expired = (ExtensionApprovalRequest.createPending("expired", "f", "storage", "x", 0).expire(1) as DomainResult.Ok).value
        assertTrue(denied.approve(false, 2) is DomainResult.Err && denied.expire(2) is DomainResult.Err)
        assertTrue(expired.approve(false, 2) is DomainResult.Err && expired.deny(2) is DomainResult.Err)
    }

    @Test fun recallModelsMatchBASSShapeAndVectorPartialFailuresAreFrozen() {
        val triggers = mutableListOf("family", "home")
        val atom = RecallAtom.of("a", "chat:c", RecallKind.FACT, "Lives in Chicago", triggers,
            locked = true, alwaysOn = false, version = 3, createdAtEpochMs = 1, updatedAtEpochMs = 2)
        triggers += "changed"
        assertEquals(listOf("family", "home"), atom.triggers)
        assertTrue(atom.locked)
        assertEquals(3L, atom.version)
        assertThrows(UnsupportedOperationException::class.java) { (atom.triggers as MutableList<String>).clear() }
        assertEquals("chat:c", atom.scope)
        assertEquals(MemoryScopeKind.CHAT, atom.scopeKind)
        assertEquals("c", atom.scopeId)
        val profile = RecallProfile.of("chat:c", "m-8", 30, 2)
        assertEquals("chat:c", profile.scope)
        assertEquals("m-8", profile.distilledThrough)
        assertEquals(30L, profile.distilledAtEpochMs)
        val checkpoint = MemoryCheckpoint(ChatId("c"), "summary", "m-8", 30, 40, "digest")
        val cleared = checkpoint.clearHistory()
        assertNull(cleared.upToMessageId)
        assertNull(cleared.upToTimestampEpochMs)
        assertFalse(cleared.valid)
        val successes = mutableListOf("a")
        val failures = linkedMapOf("b" to "bad input")
        val result = VectorIndexBatchResult.of(successes, failures, true)
        successes.clear(); failures.clear()
        assertEquals(listOf("a"), result.succeededIds)
        assertEquals(mapOf("b" to "bad input"), result.failedItems)
        assertTrue(result.retryable)
        assertThrows(UnsupportedOperationException::class.java) { (result.failedItems as MutableMap<String, String>).clear() }
    }

    @Test fun bassRuneLimitsAndEmbeddingVectorsAreStrictlyValidated() {
        val valid = "😀".repeat(200)
        val atom = RecallAtom.of("a", "custom/stable-scope", RecallKind.FACT, valid,
            triggers = listOf("🧪".repeat(60)), createdAtEpochMs = 0, updatedAtEpochMs = 0)
        assertEquals("custom/stable-scope", atom.scope)
        assertEquals("custom/stable-scope", atom.scopeId)
        assertDoesNotThrow { RecallAtom.of("a", "global", RecallKind.FACT, "x", List(12) { "😀".repeat(60) }, createdAtEpochMs = 0, updatedAtEpochMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { RecallAtom.of("a", "global", RecallKind.FACT, "😀".repeat(201), createdAtEpochMs = 0, updatedAtEpochMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { RecallAtom.of("a", "global", RecallKind.FACT, "x", List(13) { "t" }, createdAtEpochMs = 0, updatedAtEpochMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { RecallAtom.of("a", "global", RecallKind.FACT, "x", listOf("😀".repeat(61)), createdAtEpochMs = 0, updatedAtEpochMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { RecallAtom.of("a", "global", RecallKind.FACT, "x", version = 0, createdAtEpochMs = 0, updatedAtEpochMs = 0) }
        assertDoesNotThrow { RecallProfile.of("chat:x", core = "😀".repeat(250), monologue = "😀".repeat(200)) }
        assertThrows(IllegalArgumentException::class.java) { RecallProfile.of("chat:x", core = "😀".repeat(251)) }
        assertThrows(IllegalArgumentException::class.java) { RecallProfile.of("chat:x", monologue = "😀".repeat(201)) }
        assertThrows(IllegalArgumentException::class.java) { RecallProfile.of("chat:x", version = 0) }
        assertThrows(IllegalArgumentException::class.java) { RecallProfile.of("global", monologue = "not blank") }
        assertThrows(IllegalArgumentException::class.java) { RecallProfile.of("global", distilledThrough = "m-1") }
        assertDoesNotThrow { RecallProfile.of("global", monologue = "  ") }
        assertThrows(IllegalArgumentException::class.java) { EmbeddingVector.of(floatArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { EmbeddingVector.of(floatArrayOf(Float.NaN)) }
        assertThrows(IllegalArgumentException::class.java) { EmbeddingVector.of(floatArrayOf(Float.POSITIVE_INFINITY)) }
        assertThrows(IllegalArgumentException::class.java) { EmbeddingVector.of(floatArrayOf(Float.NEGATIVE_INFINITY)) }
        val identity = EmbeddingModelIdentity("model", 1, 2)
        assertDoesNotThrow { EmbeddingVector.of(floatArrayOf(0f, 1f)).validateAgainst(identity) }
        assertThrows(IllegalArgumentException::class.java) { EmbeddingVector.of(floatArrayOf(0f)).validateAgainst(identity) }
        assertThrows(IllegalArgumentException::class.java) {
            EmbeddingBatch.of(identity, listOf(EmbeddingVector.of(floatArrayOf(0f))))
        }
        assertEquals(identity, EmbeddingBatch.of(identity, listOf(EmbeddingVector.of(floatArrayOf(0f, 1f)))).identity)
    }

    @Test fun partialVectorIndexFailureKeepsDurableCommitAndContinuesRemainingAtoms() {
        var committed = false
        val processed = mutableListOf<String>()
        val atoms = listOf("a", "b", "c").map { RecallAtom.of(it, "chat:c", RecallKind.FACT, it, createdAtEpochMs = 0, updatedAtEpochMs = 0) }
        val result = runSuspend {
            DefaultMemoryDistillationCoordinator().commitThenIndex(
                durableCommit = { committed = true; DomainResult.Ok(MemoryCheckpoint(ChatId("c"), "s", null, null, 0)) },
                indexAtoms = atoms,
                indexAtom = { current ->
                    processed += current.id
                    DomainResult.Ok(if (current.id == "b") VectorIndexBatchResult.of(emptyList(), mapOf("b" to "failed"), true)
                        else VectorIndexBatchResult.of(listOf(current.id), emptyMap(), false))
                },
            )
        }
        assertTrue(committed)
        assertEquals(listOf("a", "b", "c"), processed)
        val indexed = result as DomainResult.Ok
        assertEquals(listOf("a", "c"), indexed.value.succeededIds)
        assertEquals(mapOf("b" to "failed"), indexed.value.failedItems)
    }
    @Test fun manifestFreezesInputsAndDetectsStructuredNamespacesOnly() {
        val capabilities = linkedSetOf("world")
        val formats = linkedMapOf("th_scripts" to "array_mixed")
        val urls = mutableListOf("https://example.com")
        val manifest = CapabilityManifest.of(CapabilityLevel.L2, capabilities, emptySet(), formats, urls)
        capabilities.clear(); formats.clear(); urls.clear()
        assertEquals(setOf("world"), manifest.capabilities)
        assertEquals("array_mixed", manifest.detectedFormats["th_scripts"])
        assertEquals(listOf("https://example.com"), manifest.externalUrls)
        assertThrows(UnsupportedOperationException::class.java) { (manifest.capabilities as MutableSet<String>).clear() }
        val falsePositive = CapabilityManifest.detect(RawJsonDocument.fromJsonString("{\"description\":\"world mvu\"}"))
        assertEquals(CapabilityLevel.L0, falsePositive.level)
        val structured = CapabilityManifest.detect(RawJsonDocument.fromJsonString("{\"data\":{\"extensions\":{\"world\":{},\"mvu\":true}}}"))
        assertEquals(CapabilityLevel.L3, structured.level)
        assertEquals(setOf("world", "mvu"), structured.capabilities)
        val html = CapabilityManifest.detect(RawJsonDocument.fromJsonString("{\"description\":\"<script>run()</script>\"}"))
        assertTrue("html_script" in html.capabilities)
    }

    @Test fun chatPatchMergeUsesOverridePolicyForValuesAndRefreshMode() {
        val old = ChatMessagePatch.of(MessageId("m"), text = "old", refreshMode = ChatMessageRefreshMode.ALL)
        val incoming = ChatMessagePatch.of(MessageId("m"), text = "new", refreshMode = ChatMessageRefreshMode.NONE, overrideDuplicates = true)
        val override = old.mergeDuplicate(incoming)
        assertEquals("new", override.text)
        assertEquals(ChatMessageRefreshMode.NONE, override.refreshMode)
        val preserve = old.mergeDuplicate(ChatMessagePatch.of(MessageId("m"), text = "ignored", refreshMode = ChatMessageRefreshMode.NONE, overrideDuplicates = false))
        assertEquals("old", preserve.text)
        assertEquals(ChatMessageRefreshMode.ALL, preserve.refreshMode)
    }

    @Test fun fiveCommunityCardsLoadThroughRepoRelativeResolverAndRetainMarkers() {
        val files = listOf("mvu_sample_card.json", "tavern_helper_script_card.json", "th_probe_card.json", "world_simulator_render_card.json", "xiaobaix_chicago_world.json")
        val docs = files.associateWith { name ->
            val doc = RawJsonDocument.fromJsonString(fixture(name))
            assertTrue(doc.canonicalEquals(RawJsonDocument.fromJsonString(doc.root.toString())), name)
            doc
        }
        assertTrue(docs.getValue("mvu_sample_card.json").root.toString().contains("regex_scripts"))
        val scriptCard = docs.getValue("tavern_helper_script_card.json").root.jsonObject["data"]!!.jsonObject["extensions"]!!.jsonObject["tavern_helper"]!!.jsonObject["scripts"]!!
        assertTrue(scriptCard.toString().contains("content") && scriptCard.toString().contains("id"))
        val legacyDoc = docs.getValue("th_probe_card.json").root.jsonObject["data"]!!.jsonObject["extensions"]!!.jsonObject["th_scripts"]!!
        assertTrue(legacyDoc.toString().contains("/setvar") && legacyDoc.toString().contains("init-bag"))
        assertEquals("array_mixed", CapabilityManifest.detect(docs.getValue("th_probe_card.json")).detectedFormats["th_scripts"])
        assertTrue(docs.getValue("world_simulator_render_card.json").root.toString().contains("<script"))
        val world = docs.getValue("xiaobaix_chicago_world.json").root.jsonObject
        assertTrue(world.containsKey("entries") && world.toString().contains("varevent"))
    }

    private fun message(id: String, system: Boolean) = ChatMessage.of(MessageId(id), if (system) "system" else "user", "speaker", null,
        id, listOf(id), 0, system, 0, RawJsonDocument.empty())

    private fun fixture(name: String): String = checkNotNull(javaClass.getResourceAsStream("/test_cards/$name")) {
        "Missing classpath fixture $name"
    }.bufferedReader().use { it.readText() }


    private class AuthCheckingBridgePort : WebViewBridgePort {
        var received: BridgeAuthContext? = null
        override suspend fun registerFrame(spec: FrameRegistration): DomainResult<FrameHandle> =
            DomainResult.Ok(FrameHandle.of(spec.frameId, "token", spec.scopeEpoch, spec.requestedCapabilities,
                spec.runtimeId, spec.authMode, spec.tokenGeneration))
        override suspend fun unregisterFrame(frameId: String): DomainResult<Unit> = DomainResult.Ok(Unit)
        override suspend fun revokeEpoch(scopeEpoch: Long): DomainResult<Unit> = DomainResult.Ok(Unit)
        override suspend fun handleAuthenticatedMessage(auth: BridgeAuthContext, rawUtf8Bytes: ByteArray): BridgeResponseEnvelope {
            received = auth
            val status = when {
                auth.windowProxyId != "proxy-1" -> BridgeResponseStatus.DENIED
                auth.runtimeId != "runtime-1" -> BridgeResponseStatus.DENIED
                auth.tokenGeneration != 9L -> BridgeResponseStatus.EXPIRED_EPOCH
                auth.authMode != OriginAuthMode.OPAQUE_WINDOW_PROXY || auth.sourceOrigin != "null" -> BridgeResponseStatus.DENIED
                else -> BridgeResponseStatus.OK
            }
            return BridgeResponseEnvelope("request", status)
        }
    }

    private fun BridgeAuthContext.copyForTest(windowProxyId: String = this.windowProxyId,
                                               tokenGeneration: Long = this.tokenGeneration) =
        BridgeAuthContext.of(windowProxyId, runtimeId, frameId, frameToken, sourceOrigin, tokenGeneration, authMode)

    private class TestApprovalStore : ExtensionApprovalStore {
        private val items = linkedMapOf<String, ExtensionApprovalRequest>()
        override val approvals = MutableStateFlow<List<ExtensionApprovalRequest>>(emptyList())
        override suspend fun create(request: ExtensionApprovalRequest): DomainResult<ExtensionApprovalRequest> {
            items[request.requestId] = request; publish(); return DomainResult.Ok(request)
        }
        override suspend fun get(requestId: String): DomainResult<ExtensionApprovalRequest?> = DomainResult.Ok(items[requestId])
        override suspend fun listPending() = DomainResult.Ok(items.values.filter { it.status == ExtensionApprovalStatus.PENDING })
        override suspend fun listPersisted() = DomainResult.Ok(items.values.filter { it.persist })
        override suspend fun resolve(requestId: String, allow: Boolean, persist: Boolean, expectedRevision: Long, resolvedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> {
            val current = items[requestId] ?: return DomainResult.Err(DomainError.NotFound("approval", requestId, "missing"))
            if (current.revision != expectedRevision) return DomainResult.Err(DomainError.Conflict.of("approval", requestId, setOf("revision"), "stale"))
            val result = if (allow) current.approve(persist, resolvedAtEpochMs) else current.deny(resolvedAtEpochMs)
            if (result is DomainResult.Ok) { items[requestId] = result.value; publish() }
            return result
        }
        override suspend fun revokeEpoch(scopeEpoch: Long, revokedAtEpochMs: Long): DomainResult<Int> {
            val stale = items.values.filter { it.scopeEpoch == scopeEpoch &&
                (it.status == ExtensionApprovalStatus.PENDING || (it.status == ExtensionApprovalStatus.APPROVED && !it.persist)) }
            stale.forEach { items[it.requestId] = (it.expire(revokedAtEpochMs) as DomainResult.Ok).value }
            publish(); return DomainResult.Ok(stale.size)
        }
        override suspend fun revokePersistedGrant(requestId: String, expectedRevision: Long, revokedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> {
            val current = items[requestId] ?: return DomainResult.Err(DomainError.NotFound("approval", requestId, "missing"))
            if (current.revision != expectedRevision) return DomainResult.Err(DomainError.Conflict.of("approval", requestId, setOf("revision"), "stale"))
            val result = current.revokePersistedGrant(revokedAtEpochMs)
            if (result is DomainResult.Ok) { items[requestId] = result.value; publish() }
            return result
        }
        override suspend fun delete(requestId: String): DomainResult<Unit> { items.remove(requestId); publish(); return DomainResult.Ok(Unit) }
        private fun publish() { approvals.value = items.values.toList() }
    }

    private fun <T> runSuspend(block: suspend () -> T): T = kotlinx.coroutines.runBlocking { block() }
}
