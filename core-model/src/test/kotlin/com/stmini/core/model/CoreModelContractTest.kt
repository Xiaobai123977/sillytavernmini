package com.stmini.core.model

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CoreModelContractTest {
    @Test fun identifiersRejectUnsafeValues() {
        listOf(" ", "x".repeat(129), "a/b", "a\\b", "a..b").forEach { assertThrows(IllegalArgumentException::class.java) { CharacterId(it) } }
    }

    @Test fun canonicalJsonUsesNumericEqualityAndStrictTypes() {
        fun doc(s: String) = RawJsonDocument.fromJsonString(s)
        assertTrue(doc("{\"x\":1,\"y\":-0.0}").canonicalEquals(doc("{\"y\":0,\"x\":1.0}")))
        assertFalse(doc("[1,2]").canonicalEquals(doc("[2,1]")))
        assertFalse(doc("{\"v\":\"1\"}").canonicalEquals(doc("{\"v\":1}")))
        assertFalse(doc("{\"v\":null}").canonicalEquals(doc("{\"v\":\"null\"}")))
        assertFalse(doc("{\"v\":true}").canonicalEquals(doc("{\"v\":\"true\"}")))
    }

    @Test fun rawDocumentPatchesMissingObjectsAndRejectsEmptyPath() {
        val original = RawJsonDocument.empty()
        val changed = (original.patchAt(listOf("a", "b"), PatchValue.Set.of(JsonPrimitive(1))) as DomainResult.Ok).value
        assertEquals("1", changed.root.jsonObject["a"]!!.jsonObject["b"]!!.jsonPrimitive.content)
        assertTrue(original.patchAt(emptyList(), PatchValue.Remove) is DomainResult.Err)
    }

    @Test fun frozenCollectionsAndBytesAreDefensive() = runBlocking {
        val tags = mutableListOf("one")
        val summary = CharacterSummary.of(CharacterId("c"), "name", "", tags, CardContainerFormat.JSON, CardSpecVersion.V3, false, false, 0, 0)
        tags += "two"
        assertEquals(listOf("one"), summary.tags)
        assertThrows(UnsupportedOperationException::class.java) { (summary.tags as MutableList).add("three") }
        val bytes = byteArrayOf(1)
        val source = ByteArraySource(bytes)
        bytes[0] = 2
        assertEquals(1, source.readAll()[0].toInt())
    }

    @Test fun providerUrlAndWireModeAreValidated() {
        val config = AiProviderConfig.of(ProviderId("p"), "P", ProviderKind.OPENAI_COMPATIBLE, "HTTPS://EXAMPLE.COM/", secretRef="s", hasApiKey=false, enabled=true, updatedAtEpochMs=0)
        assertEquals("https://example.com", config.baseUrl)
        assertThrows(IllegalArgumentException::class.java) { AiProviderConfig.of(ProviderId("p"), "P", ProviderKind.GEMINI, "https://example.com", OpenAiWireMode.RESPONSES, secretRef="s", hasApiKey=false, enabled=true, updatedAtEpochMs=0) }
        listOf("file://host/path", "https://u:p@example.com", "https://example.com?q=x", "https://example.com/#f").forEach { url ->
            assertThrows(IllegalArgumentException::class.java) { AiProviderConfig.of(ProviderId("p"), "P", ProviderKind.OPENAI_COMPATIBLE, url, secretRef="s", hasApiKey=false, enabled=true, updatedAtEpochMs=0) }
        }
    }

    @Test fun secretBearingModelsRedactToString() {
        val secret = SecretMaterial.of("super-secret")
        val target = ResolvedExecutionTarget.of(PoolEntryId("pool"), ProviderId("provider"), ProviderKind.OPENAI_COMPATIBLE, "https://example.com", OpenAiWireMode.CHAT_COMPLETIONS, "model", emptyMap(), emptySet(), secret, SamplingConfig.of())
        val plan = GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig())
        assertFalse(secret.toString().contains("super-secret"))
        assertFalse(target.toString().contains("super-secret"))
        assertFalse(plan.toString().contains("super-secret"))
    }

    @Test fun originsAreNormalizedAndWildcardsRejected() {
        assertEquals("https://example.com", FrameRegistration.of("f", FrameKind.HOST, "HTTPS://EXAMPLE.COM:443", 1).expectedOrigin)
        assertEquals("null", FrameRegistration.of("f", FrameKind.HOST, "null", 1).expectedOrigin)
        assertThrows(IllegalArgumentException::class.java) { FrameRegistration.of("f", FrameKind.HOST, "*", 1) }
    }

    @Test fun fieldPatchRejectsPrefixConflictsAndCollectsStalePaths() {
        val opA = FieldPatchOp.of(listOf("a"), PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(1)))
        val opChild = FieldPatchOp.of(listOf("a", "b"), PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(2)))
        assertThrows(IllegalArgumentException::class.java) { FieldPatch.of(0, listOf(opA, opChild)) }
        val opB = FieldPatchOp.of(listOf("b"), PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(2)))
        val patch = FieldPatch.of(0, listOf(opA, opB))
        val current = RawJsonDocument.fromJsonObject(buildJsonObject { put("a", 0); put("b", 0) })
        val result = patch.applyTo(RevisionedDocument(1, current))
        assertTrue(result is DomainResult.Err)
        assertEquals(setOf("a", "b"), ((result as DomainResult.Err).error as DomainError.Conflict).fields)
    }
}
