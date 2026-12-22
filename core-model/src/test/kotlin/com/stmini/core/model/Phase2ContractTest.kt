package com.stmini.core.model

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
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
        assertThrows(IllegalArgumentException::class.java) { FrameRegistration.of("f", FrameKind.MESSAGE_FRAME, "null", 4) }
        assertThrows(IllegalArgumentException::class.java) { FrameRegistration.of("f", FrameKind.MESSAGE_FRAME, "https://example.com", 4, authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY) }
        val frame = FrameRegistration.of("f", FrameKind.MESSAGE_FRAME, "null", 4, authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY, tokenGeneration = 2)
        val handle = FrameHandle.of("f", "rotated", 4, emptySet(), authMode = frame.authMode, tokenGeneration = 3)
        assertEquals("null", frame.expectedOrigin)
        assertEquals(OriginAuthMode.OPAQUE_WINDOW_PROXY, handle.authMode)
        assertTrue(handle.tokenGeneration > frame.tokenGeneration)
        assertEquals(4L, handle.rotated("next-token").tokenGeneration)
    }

    @Test fun approvalLifecycleAllowsOnlyPendingTransitionsAndHonorsRevisionAndEpochRevocation() {
        val pending = ExtensionApprovalRequest.createPending("a", "f", "storage", "Read data", 10, 4)
        assertEquals(ExtensionApprovalStatus.PENDING, pending.status)
        assertEquals(1, pending.revision)
        assertEquals(true, (pending.approve(true, 20) as DomainResult.Ok).value.persist)
        assertEquals(ExtensionApprovalStatus.DENIED, (pending.deny(20) as DomainResult.Ok).value.status)
        assertEquals(ExtensionApprovalStatus.EXPIRED, (pending.expire(20) as DomainResult.Ok).value.status)
        val approved = (pending.approve(false, 20) as DomainResult.Ok).value
        assertEquals(ExtensionApprovalStatus.APPROVED, approved.status)
        assertEquals(1, (approved.deny(30) as DomainResult.Err).error.let { 1 })
        val store = TestApprovalStore()
        runSuspend { store.create(pending) }
        val stale = runSuspend { store.resolve("a", true, false, 2, 20) } as DomainResult.Err
        assertEquals("conflict", stale.error.code)
        assertEquals(1, (runSuspend { store.revokeEpoch(4, 25) } as DomainResult.Ok).value)
        assertEquals(ExtensionApprovalStatus.EXPIRED, (runSuspend { store.get("a") } as DomainResult.Ok).value?.status)
    }

    @Test fun recallModelsMatchBASSShapeAndVectorPartialFailuresAreFrozen() {
        val triggers = mutableListOf("family", "home")
        val atom = RecallAtom.of("a", MemoryScopeKind.CHAT, "c", RecallKind.FACT, "Lives in Chicago", triggers,
            locked = true, alwaysOn = false, version = 3, createdAtEpochMs = 1, updatedAtEpochMs = 2)
        triggers += "changed"
        assertEquals(listOf("family", "home"), atom.triggers)
        assertTrue(atom.locked)
        assertEquals(3L, atom.version)
        assertThrows(UnsupportedOperationException::class.java) { (atom.triggers as MutableList<String>).clear() }
        val profile = RecallProfile.of(MemoryScopeKind.CHAT, "c", "m-8", 30, 2)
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
        val base = resolveFixtureDirectory()
        val files = listOf("mvu_sample_card.json", "tavern_helper_script_card.json", "th_probe_card.json", "world_simulator_render_card.json", "xiaobaix_chicago_world.json")
        val docs = files.associateWith { name ->
            val doc = RawJsonDocument.fromJsonString(Files.readString(base.resolve(name)))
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

    private fun resolveFixtureDirectory(): Path {
        val cwd = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        val candidates = generateSequence(cwd) { it.parent }.flatMap { parent ->
            sequenceOf(parent.resolve("docs_archive/test_cards"), parent.resolve("../docs_archive/test_cards").normalize())
        }.toList() + listOf(Path.of("D:/STmini/docs_archive/test_cards"))
        return candidates.firstOrNull { Files.isDirectory(it) && Files.exists(it.resolve("mvu_sample_card.json")) }
            ?: error("Community card fixtures not found from $cwd")
    }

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
            val stale = items.values.filter { it.scopeEpoch == scopeEpoch && it.status == ExtensionApprovalStatus.PENDING }
            stale.forEach { items[it.requestId] = (it.expire(revokedAtEpochMs) as DomainResult.Ok).value }
            publish(); return DomainResult.Ok(stale.size)
        }
        override suspend fun delete(requestId: String): DomainResult<Unit> { items.remove(requestId); publish(); return DomainResult.Ok(Unit) }
        private fun publish() { approvals.value = items.values.toList() }
    }

    private fun <T> runSuspend(block: suspend () -> T): T = kotlinx.coroutines.runBlocking { block() }
}
