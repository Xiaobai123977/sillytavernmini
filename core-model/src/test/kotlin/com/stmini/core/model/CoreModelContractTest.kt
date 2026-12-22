package com.stmini.core.model

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CoreModelContractTest {
    @Test fun identifiersRejectEveryUnsafeForm() {
        listOf("", " \t", "x".repeat(129), "a/b", "a\\b", "a..b").forEach {
            assertThrows(IllegalArgumentException::class.java) { CharacterId(it) }
        }
        assertEquals("valid", CharacterId("valid").value)
    }

    @Test fun rawJsonCanonicalEqualityAndPatchSemantics() {
        fun doc(raw: String) = RawJsonDocument.fromJsonString(raw)
        assertTrue(doc("{\"a\":1,\"b\":2}").canonicalEquals(doc("{\"b\":2.0,\"a\":1.0}")))
        assertFalse(doc("[1,2]").canonicalEquals(doc("[2,1]")))
        assertTrue(doc("{\"n\":1}").canonicalEquals(doc("{\"n\":1.0}")))
        assertTrue(doc("{\"n\":-0.0}").canonicalEquals(doc("{\"n\":0}")))
        assertFalse(doc("{\"v\":\"1\"}").canonicalEquals(doc("{\"v\":1}")))
        assertFalse(doc("{\"v\":null}").canonicalEquals(doc("{\"v\":\"null\"}")))
        assertFalse(doc("{\"v\":true}").canonicalEquals(doc("{\"v\":\"true\"}")))

        val source = buildJsonObject { put("nested", buildJsonObject { put("x", 1) }) }
        val frozen = RawJsonDocument.fromJsonObject(source)
        assertEquals("1", frozen.root.jsonObject["nested"]!!.jsonObject["x"]!!.jsonPrimitive.content)

        val updated = (frozen.patchAt(listOf("created", "child"), PatchValue.Set.of(JsonPrimitive(7))) as DomainResult.Ok).value
        assertEquals("7", updated.root.jsonObject["created"]!!.jsonObject["child"]!!.jsonPrimitive.content)
        val removed = (updated.patchAt(listOf("created", "child"), PatchValue.Remove) as DomainResult.Ok).value
        assertFalse(removed.root.jsonObject["created"]!!.jsonObject.containsKey("child"))
        assertTrue(frozen.patchAt(emptyList(), PatchValue.Remove) is DomainResult.Err)
        assertTrue(frozen.patchAt(listOf("nested", "x", "z"), PatchValue.Set.of(JsonPrimitive(2))) is DomainResult.Err)
        assertTrue(frozen.patchAt(listOf("absent", "x"), PatchValue.Remove) is DomainResult.Err)
    }

    @Test fun inputCollectionsAreCopiedAndReturnedCollectionsAreUnmodifiable() = runBlocking {
        val tags = mutableListOf("first")
        val summary = CharacterSummary.of(CharacterId("c"), "name", "", tags, CardContainerFormat.JSON, CardSpecVersion.V3, false, false, 0, 0)
        tags += "later"
        assertEquals(listOf("first"), summary.tags)
        assertThrows(UnsupportedOperationException::class.java) { (summary.tags as MutableList).add("third") }

        val global = mutableListOf(WorldbookId("w1"))
        val bindings = linkedMapOf(CharacterId("c") to mutableListOf(WorldbookId("w2")))
        val state = ActiveWorldbookState.of(global, bindings, emptyMap(), 1)
        global += WorldbookId("w3")
        bindings[CharacterId("c")]!!.add(WorldbookId("w4"))
        assertEquals(1, state.globalEnabledIds.size)
        assertEquals(listOf(WorldbookId("w2")), state.characterBindings.getValue(CharacterId("c")))
        assertThrows(UnsupportedOperationException::class.java) { (state.characterBindings as MutableMap<CharacterId, List<WorldbookId>>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (state.characterBindings.getValue(CharacterId("c")) as MutableList).clear() }

        val bytes = byteArrayOf(1, 2)
        val source = ByteArraySource.of(bytes)
        bytes[0] = 9
        val result = source.readAll()
        assertArrayEquals(byteArrayOf(1, 2), result)
        result[1] = 8
        assertArrayEquals(byteArrayOf(1, 2), source.readAll())
        assertEquals(ByteArraySource.of(byteArrayOf(1, 2)), source)
        assertEquals(ByteArraySource.of(byteArrayOf(1, 2)).hashCode(), source.hashCode())
        val sink = InMemoryByteSink.create()
        val sent = byteArrayOf(3)
        sink.write(sent)
        sent[0] = 4
        assertArrayEquals(byteArrayOf(3), sink.snapshot())
    }

    @Test fun fieldPatchChecksRevisionsParentsTypesAndAllConflicts() {
        fun set(path: List<String>, expected: PatchExpected, value: Int = 9) =
            FieldPatchOp.of(path, expected, PatchValue.Set.of(JsonPrimitive(value)))
        val empty = RawJsonDocument.empty()
        val future = FieldPatch.of(2, listOf(set(listOf("x"), PatchExpected.Absent(false))) )
        assertTrue(future.applyTo(RevisionedDocument(1, empty)) is DomainResult.Err)

        val parentRequired = FieldPatch.of(0, listOf(set(listOf("missing", "x"), PatchExpected.Absent(true))))
        assertTrue(parentRequired.applyTo(RevisionedDocument(0, empty)) is DomainResult.Err)
        val parentOptional = FieldPatch.of(0, listOf(set(listOf("missing", "x"), PatchExpected.Absent(false))))
        assertTrue(parentOptional.applyTo(RevisionedDocument(0, empty)) is DomainResult.Ok)

        val nonObject = RawJsonDocument.fromJsonString("{\"parent\":1}")
        val invalidAncestor = FieldPatch.of(0, listOf(set(listOf("parent", "child"), PatchExpected.Absent(false))))
        assertTrue(invalidAncestor.applyTo(RevisionedDocument(0, nonObject)) is DomainResult.Err)
        val duplicate = set(listOf("x"), PatchExpected.Absent(false))
        assertThrows(IllegalArgumentException::class.java) { FieldPatch.of(0, listOf(duplicate, duplicate)) }
        assertThrows(IllegalArgumentException::class.java) {
            FieldPatch.of(0, listOf(duplicate, set(listOf("x", "child"), PatchExpected.Absent(false))))
        }

        val actual = RawJsonDocument.fromJsonString("{\"a\":0,\"b\":0,\"parent\":1}")
        val multi = FieldPatch.of(0, listOf(
            set(listOf("a"), PatchExpected.Absent(false)),
            set(listOf("b"), PatchExpected.Absent(false)),
            set(listOf("parent", "child"), PatchExpected.Absent(false)),
        ))
        val error = (multi.applyTo(RevisionedDocument(1, actual)) as DomainResult.Err).error as DomainError.Conflict
        assertEquals(setOf("a", "b", "parent.child"), error.fields)
        assertThrows(UnsupportedOperationException::class.java) { (error.fields as MutableSet).clear() }
    }

    @Test fun providerConfigurationNormalizesAndRejectsInvalidUrlsAndModes() {
        val config = AiProviderConfig.of(ProviderId("p"), "P", ProviderKind.OPENAI_COMPATIBLE, "HTTPS://EXAMPLE.COM/", secretRef="s", hasApiKey=false, enabled=true, updatedAtEpochMs=0)
        assertEquals("https://example.com", config.baseUrl)
        val badUrls = listOf("file://example.com/path", "ftp://example.com", "https://u:p@example.com", "https://example.com?q=x", "https://example.com/#fragment")
        badUrls.forEach { url -> assertThrows(IllegalArgumentException::class.java) {
            AiProviderConfig.of(ProviderId("p"), "P", ProviderKind.OPENAI_COMPATIBLE, url, secretRef="s", hasApiKey=false, enabled=true, updatedAtEpochMs=0)
        } }
        listOf(ProviderKind.ANTHROPIC, ProviderKind.GEMINI).forEach { kind -> assertThrows(IllegalArgumentException::class.java) {
            AiProviderConfig.of(ProviderId("p"), "P", kind, "https://example.com", OpenAiWireMode.RESPONSES, secretRef="s", hasApiKey=false, enabled=true, updatedAtEpochMs=0)
        } }
        val headers = linkedMapOf("X-Test" to "v")
        val sensitive = linkedSetOf("X-Secret")
        val frozen = AiProviderConfig.of(ProviderId("p"), "P", ProviderKind.OPENAI_COMPATIBLE, "https://example.com", defaultHeaders=headers, additionalSensitiveHeaderNames=sensitive, secretRef="s", hasApiKey=false, enabled=true, updatedAtEpochMs=0)
        headers["later"] = "v"
        sensitive += "later"
        assertFalse(frozen.defaultHeaders.containsKey("later"))
        assertFalse(frozen.additionalSensitiveHeaderNames.contains("later"))
    }

    @Test fun secretBearingModelsAlwaysRedactSecrets() {
        val secret = SecretMaterial.of("super-secret")
        val target = ResolvedExecutionTarget.of(PoolEntryId("pool"), ProviderId("provider"), ProviderKind.OPENAI_COMPATIBLE, "https://example.com", OpenAiWireMode.CHAT_COMPLETIONS, "model", emptyMap(), emptySet(), secret, SamplingConfig.of())
        val plan = GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig())
        listOf(secret.toString(), target.toString(), plan.toString()).forEach { assertFalse(it.contains("super-secret")) }
        assertEquals("[REDACTED]", secret.toString())
    }

    @Test fun bridgeOriginNormalizationFollowsRfc6454Rules() {
        assertEquals("https://example.com", FrameRegistration.of("f", FrameKind.HOST, "HTTPS://EXAMPLE.COM:443", 1).expectedOrigin)
        assertEquals("http://example.com", FrameRegistration.of("f", FrameKind.HOST, "HTTP://Example.Com:80", 1).expectedOrigin)
        assertEquals("https://example.com:8443", FrameRegistration.of("f", FrameKind.HOST, "https://EXAMPLE.com:8443", 1).expectedOrigin)
        assertThrows(IllegalArgumentException::class.java) { FrameRegistration.of("f", FrameKind.HOST, "null", 1) }
        assertEquals("null", FrameRegistration.of("f", FrameKind.HOST, "null", 1, authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY).expectedOrigin)
        assertThrows(IllegalArgumentException::class.java) { FrameRegistration.of("f", FrameKind.HOST, "*", 1) }

        val capabilities = linkedSetOf("read")
        val registration = FrameRegistration.of("f", FrameKind.HOST, "https://example.com", 1, requestedCapabilities=capabilities)
        capabilities += "write"
        assertEquals(setOf("read"), registration.requestedCapabilities)
        assertThrows(UnsupportedOperationException::class.java) { (registration.requestedCapabilities as MutableSet).clear() }
    }

    @Test fun listAndOptionalFactoriesFreezeTheirInputs() {
        val values = mutableListOf("a")
        val explicit = OptionalField.Explicit.ofList(values)
        values += "b"
        assertEquals(listOf("a"), explicit.value)
        assertThrows(UnsupportedOperationException::class.java) { (explicit.value as MutableList).clear() }
        val pageItems = mutableListOf("one")
        val page = PageResult.of(pageItems, null, 1)
        pageItems += "two"
        assertEquals(listOf("one"), page.items)
    }
}
