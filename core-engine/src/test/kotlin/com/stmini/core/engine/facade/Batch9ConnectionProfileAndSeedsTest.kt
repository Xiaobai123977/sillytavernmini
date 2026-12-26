package com.stmini.core.engine.facade

import com.stmini.core.engine.preset.ModernDefaultPresetCatalog
import com.stmini.core.engine.prompt.OpenAiPresetParser
import com.stmini.core.model.ConnectionProfile
import com.stmini.core.model.ConnectionProfileCodec
import com.stmini.core.model.ConnectionProfilesState
import com.stmini.core.model.ConnectionProfileStorePort
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.PresetId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch9ConnectionProfileAndSeedsTest {

    // ---------- ModernDefaultPresetCatalog ----------

    @Test
    fun allFourModernDefaultSeedsParseCleanlyWithValidPromptsAndOrder() {
        assertEquals(4, ModernDefaultPresetCatalog.seeds.size)
        val keys = ModernDefaultPresetCatalog.seeds.map { it.key }
        assertEquals(
            listOf("modern_rp_balanced", "claude_literary_narrative", "reasoning_deepseek_gemini", "clean_assistant_minimal"),
            keys,
        )
        val failures = ModernDefaultPresetCatalog.verifyAllSeedsParse()
        assertTrue(failures.isEmpty(), "Parse failures: $failures")
        for (seed in ModernDefaultPresetCatalog.seeds) {
            val parsed = OpenAiPresetParser.parse(seed.rawJson)
            assertTrue(parsed.prompts.isNotEmpty(), "${seed.key} prompts empty")
            assertTrue(parsed.promptOrder.isNotEmpty(), "${seed.key} promptOrder empty")
            val identifiers = parsed.prompts.map { it.identifier }.toSet()
            assertTrue("main" in identifiers, "${seed.key} missing main prompt")
            assertTrue("chatHistory" in identifiers, "${seed.key} missing chatHistory marker")
            val orderIds = parsed.promptOrder.map { it.identifier }.toSet()
            assertTrue(orderIds.containsAll(listOf("main", "worldInfoBefore", "charDescription", "scenario", "chatHistory")), "${seed.key} order incomplete")
            // Each order entry references an existing prompt
            parsed.promptOrder.forEach { entry -> assertTrue(entry.identifier in identifiers, "${seed.key} dangling order entry ${entry.identifier}") }
        }
    }

    @Test
    fun seedMissingPresetsIsIdempotentAndNeverOverwritesExistingNames() = runBlocking {
        val importedNames = mutableListOf<String>()
        var importCalls = 0
        val imported = ModernDefaultPresetCatalog.seedMissingPresets(emptySet()) { name, rawJson ->
            importCalls++
            assertNotNull(rawJson)
            importedNames += name
            DomainResult.Ok(PresetId("preset-$importCalls"))
        }
        assertEquals(4, imported.size)
        assertEquals(4, importCalls)

        // Second run with all names existing must import nothing and never call importPreset
        val second = ModernDefaultPresetCatalog.seedMissingPresets(importedNames.toSet()) { _, _ ->
            org.junit.jupiter.api.Assertions.fail("importPreset must not be called when all names exist")
        }
        assertTrue(second.isEmpty())

        // Partial overlap: only missing ones imported
        val third = ModernDefaultPresetCatalog.seedMissingPresets(setOf(importedNames.first())) { name, _ ->
            DomainResult.Ok(PresetId("preset-" + name.hashCode().toString().replace("-", "")))
        }
        assertEquals(3, third.size)
        assertTrue(third.none { it.value == importedNames.first() })

        // Failed imports don't crash and don't silently count
        val fourth = ModernDefaultPresetCatalog.seedMissingPresets(emptySet()) { _, _ ->
            DomainResult.Err(DomainError.Validation("import_failed", "boom"))
        }
        assertTrue(fourth.isEmpty())
    }

    // ---------- ConnectionProfileCodec ----------

    @Test
    fun codecRoundTripPreservesAllFields() {
        val state = ConnectionProfilesState(
            activeProfileId = "p2",
            profiles = listOf(
                ConnectionProfile(
                    id = "p1", name = "夜色长写", description = "深度叙事",
                    providerId = "provider-a", poolEntryId = "pool-1", modelId = "claude-sonnet-4",
                    presetId = "preset-9", reasoningTemplateId = "Claude",
                    temperature = 0.9, maxOutputTokens = 4096, streamEnabled = false,
                    updatedAtEpochMs = 1234567890L,
                ),
                ConnectionProfile(id = "p2", name = "极速问答", updatedAtEpochMs = 42L),
            ),
        )
        val decoded = ConnectionProfileCodec.decode(ConnectionProfileCodec.encode(state))
        assertEquals(state, decoded)
    }

    @Test
    fun codecFallsBackGracefullyOnMalformedInput() {
        assertEquals(ConnectionProfilesState(), ConnectionProfileCodec.decode(null))
        assertEquals(ConnectionProfilesState(), ConnectionProfileCodec.decode(""))
        assertEquals(ConnectionProfilesState(), ConnectionProfileCodec.decode("not json at all"))
        assertEquals(ConnectionProfilesState(), ConnectionProfileCodec.decode("[]"))
        // Active id pointing at a missing profile is dropped
        val raw = """{"activeProfileId":"ghost","profiles":[{"id":"p1","name":"A"}]}"""
        val state = ConnectionProfileCodec.decode(raw)
        assertNull(state.activeProfileId)
        assertEquals(1, state.profiles.size)
        // Profiles missing id/name are dropped; unknown fields ignored
        val raw2 = """{"profiles":[{"name":"NoId"},{"id":"ok","name":"Fine","unknownField":true},{"id":"","name":"BlankId"}]}"""
        val state2 = ConnectionProfileCodec.decode(raw2)
        assertEquals(1, state2.profiles.size)
        assertEquals("Fine", state2.profiles.first().name)
    }

    // ---------- ConnectionProfileService ----------

    private class RecordingStore : ConnectionProfileStorePort {
        @Volatile var payload: String? = null
        @Volatile var writes = 0
        override suspend fun read(): String? = payload
        override suspend fun write(json: String) { payload = json; writes++ }
    }

    @Test
    fun serviceCrudPersistenceRoundtripAndNameValidation() = runBlocking {
        val store = RecordingStore()
        val service = ConnectionProfileService(store = store)
        service.restore()
        assertTrue(service.listProfiles().isEmpty())

        val created = (service.captureCurrentAsProfile(
            name = "均衡叙事",
            description = "默认配置",
            currentProviderId = "provider-a",
            currentModelId = "deepseek-chat",
            currentPresetId = "preset-1",
            currentReasoningTemplateId = "DeepSeek R1",
            currentTemp = 0.7,
            currentMaxTokens = 4096,
            currentStream = true,
        ) as DomainResult.Ok).value
        assertEquals("均衡叙事", created.name)
        assertEquals("provider-a", created.providerId)
        assertEquals(0.7, created.temperature)
        assertTrue(created.id.isNotBlank(), "id should be generated")

        // Blank name rejected
        val blank = service.saveProfile(ConnectionProfile(id = "x", name = "   "))
        assertTrue(blank is DomainResult.Err)
        assertEquals("profile_name_required", (blank as DomainResult.Err).error.code)

        // Duplicate name (case-insensitive) on a different id is a conflict
        val dup = service.saveProfile(ConnectionProfile(id = "y", name = "均衡叙事"))
        assertTrue(dup is DomainResult.Err)
        assertEquals("conflict", (dup as DomainResult.Err).error.code)

        // Same-id update renames fine
        val renamed = service.saveProfile(created.copy(name = "均衡叙事 II"))
        assertTrue(renamed is DomainResult.Ok)

        // Persistence roundtrip: writes hit the store; a fresh service restores the same state
        assertTrue(store.writes >= 2)
        val restored = ConnectionProfileService(store = store)
        restored.restore()
        assertEquals(service.listProfiles().map { it.id }, restored.listProfiles().map { it.id })
    }

    @Test
    fun findByIdOrNameExactCaseInsensitiveAndUniquePrefix() = runBlocking {
        val service = ConnectionProfileService()
        service.restore()
        service.saveProfile(ConnectionProfile(id = "aaa", name = "Alpha"))
        service.saveProfile(ConnectionProfile(id = "bbb", name = "Beta"))
        service.saveProfile(ConnectionProfile(id = "ccc", name = "BetaTwo"))

        assertEquals("aaa", service.findByIdOrName("aaa")?.id)
        assertEquals("aaa", service.findByIdOrName("ALPHA")?.id)
        assertEquals("bbb", service.findByIdOrName("beta")?.id)
        // Exact name match wins over prefix ambiguity ("beta" prefix matches Beta and BetaTwo)
        assertEquals("bbb", service.findByIdOrName("Beta")?.id)
        // Unique prefix resolves
        assertEquals("aaa", service.findByIdOrName("alp")?.id)
        // Ambiguous prefix returns null
        assertNull(service.findByIdOrName("bet"))
        assertNull(service.findByIdOrName("missing"))
        assertNull(service.findByIdOrName("  "))
    }

    @Test
    fun applyProfileRunsCallbackAndTracksActiveDeleteClearsActive() = runBlocking {
        val store = RecordingStore()
        val service = ConnectionProfileService(store = store)
        service.restore()
        val p1 = (service.saveProfile(ConnectionProfile(id = "p1", name = "A")) as DomainResult.Ok).value
        val p2 = (service.saveProfile(ConnectionProfile(id = "p2", name = "B")) as DomainResult.Ok).value

        var appliedProfile: ConnectionProfile? = null
        val applied = service.applyProfile("A") { profile ->
            appliedProfile = profile
            DomainResult.Ok(Unit)
        }
        assertTrue(applied is DomainResult.Ok)
        assertEquals("p1", appliedProfile?.id)
        assertEquals("p1", service.activeProfile()?.id)

        // Apply by prefix
        service.applyProfile("B") { DomainResult.Ok(Unit) }
        assertEquals("p2", service.activeProfile()?.id)

        // Failed callback leaves active unchanged
        val failed = service.applyProfile("A") { DomainResult.Err(DomainError.Validation("apply_failed", "nope")) }
        assertTrue(failed is DomainResult.Err)
        assertEquals("p2", service.activeProfile()?.id)

        // Applying a missing profile is a NotFound
        val missing = service.applyProfile("ghost") { DomainResult.Ok(Unit) }
        assertTrue(missing is DomainResult.Err)

        // Deleting the active profile clears activeProfileId
        val deleted = service.deleteProfile("B")
        assertTrue(deleted is DomainResult.Ok)
        assertNull(service.activeProfile())
        assertNull(service.findByIdOrName("B"))

        // Deleting a missing profile is NotFound
        val again = service.deleteProfile("B")
        assertTrue(again is DomainResult.Err)

        // clearActiveProfile without deleting
        service.applyProfile("p1") { DomainResult.Ok(Unit) }
        assertEquals("p1", service.activeProfile()?.id)
        service.clearActiveProfile()
        assertNull(service.activeProfile())
        assertNotNull(service.findByIdOrName("p1"))

        // State persisted with active cleared
        val persisted = ConnectionProfileCodec.decode(store.payload)
        assertNull(persisted.activeProfileId)
        assertEquals(setOf("p1"), persisted.profiles.map { it.id }.toSet())
    }
}