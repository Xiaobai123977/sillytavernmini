package com.stmini.core.engine.regex

import com.stmini.core.model.ChatGenPreferences
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ReasoningTemplateConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RegexScopeTest {
    @Test fun parsesPresetRegexScriptsFromExtensions() {
        val doc = RawJsonDocument.fromJsonString(
            """{"name":"My Preset","extensions":{"regex_scripts":[{"scriptName":"preset-rule","findRegex":"/foo/g","replaceString":"bar","placement":[2],"markdownOnly":true,"runOnEdit":true,"minDepth":1,"maxDepth":5}]}}""",
        )
        val scripts = RegexScriptParser.parsePreset(doc)
        assertEquals(1, scripts.size)
        val script = scripts.single()
        assertEquals("preset-rule", script.scriptName)
        assertEquals("/foo/g", script.findRegex)
        assertEquals("bar", script.replaceString)
        assertEquals(setOf(2), script.placement)
        assertTrue(script.markdownOnly)
        assertTrue(script.runOnEdit)
        assertEquals(1, script.minDepth)
        assertEquals(5, script.maxDepth)
        assertEquals(RegexScriptScope.PRESET, script.scope)
    }

    @Test fun parsesLegacyDataExtensionsAndScopedCardScopes() {
        val presetDoc = RawJsonDocument.fromJsonString(
            """{"data":{"extensions":{"regex_scripts":[{"findRegex":"/a/i","replaceString":"b"}]}}}""",
        )
        assertEquals(RegexScriptScope.PRESET, RegexScriptParser.parsePreset(presetDoc).single().scope)

        val cardDoc = RawJsonDocument.fromJsonString(
            """{"data":{"extensions":{"regex_scripts":[{"findRegex":"/c/g","replaceString":"d","placement":2}]}}}""",
        )
        assertEquals(RegexScriptScope.SCOPED_CHARACTER, RegexScriptParser.parseCard(cardDoc).single().scope)

        val globalDoc = RawJsonDocument.fromJsonString("""{"regex":[{"findRegex":"/e/","replaceString":"f"}]}""")
        assertEquals(RegexScriptScope.GLOBAL, RegexScriptParser.parseGlobal(globalDoc).single().scope)

        assertTrue(RegexScriptParser.parsePreset(RawJsonDocument.fromJsonString("{}")).isEmpty())
    }

    @Test fun mergesGlobalPresetCharacterInSillyTavernOrder() {
        val global = listOf(RegexScript(scriptName = "g", findRegex = "/a/g", replaceString = "b", placement = setOf(2)))
        val preset = listOf(RegexScript(scriptName = "p", findRegex = "/b/g", replaceString = "c", placement = setOf(2), scope = RegexScriptScope.PRESET))
        val character = listOf(RegexScript(scriptName = "c", findRegex = "/c/g", replaceString = "d", placement = setOf(2), scope = RegexScriptScope.SCOPED_CHARACTER))
        val options = RegexApplyOptions(RegexPlacement.AI_OUTPUT)

        assertEquals(listOf("g", "p", "c"), RegexEngine.collectScopedScripts(global, preset, character).map { it.scriptName })
        assertEquals("d", RegexEngine.applyScoped(global, preset, character, "a", options))

        // Disabling the preset layer skips /b/ -> /c/, so the character layer no longer matches.
        assertEquals("b", RegexEngine.applyScoped(global, preset, character, "a", options, ScopedRegexSwitches(enablePreset = false)))
        // Disabling character layer stops at c.
        assertEquals("c", RegexEngine.applyScoped(global, preset, character, "a", options, ScopedRegexSwitches(enableCharacter = false)))
        // Disabling global layer starts from preset -> character (input must already be in preset's "b" domain).
        assertEquals("d", RegexEngine.applyScoped(global, preset, character, "b", options, ScopedRegexSwitches(enableGlobal = false)))
        // All layers off leaves input untouched.
        assertEquals("a", RegexEngine.applyScoped(global, preset, character, "a", options, ScopedRegexSwitches(false, false, false)))
    }

    @Test fun appliesPresetDocumentOverloadWithModeAndDepthFilters() {
        val presetDoc = RawJsonDocument.fromJsonString(
            """{"extensions":{"regex_scripts":[{"scriptName":"p","findRegex":"/x/g","replaceString":"y","placement":[2],"markdownOnly":true,"minDepth":2}]}}""",
        )
        val global = listOf(RegexScript(findRegex = "/x/g", replaceString = "g", placement = setOf(2)))
        val character = listOf(RegexScript(findRegex = "/y/g", replaceString = "z", placement = setOf(2), scope = RegexScriptScope.SCOPED_CHARACTER))

        // In markdown mode only markdownOnly scripts run, so the preset script turns x -> y.
        assertEquals("y", RegexEngine.applyScoped(global, presetDoc, character, "x", RegexApplyOptions(RegexPlacement.AI_OUTPUT, isMarkdown = true, depth = 2)))
        // Depth 5 still satisfies preset minDepth=2, so preset markdown transform applies.
        assertEquals("y", RegexEngine.applyScoped(global, presetDoc, character, "x", RegexApplyOptions(RegexPlacement.AI_OUTPUT, isMarkdown = true, depth = 5)))
        // In prompt mode neither plain-only nor markdownOnly scripts run.
        assertEquals("x", RegexEngine.applyScoped(global, presetDoc, character, "x", RegexApplyOptions(RegexPlacement.AI_OUTPUT, isPrompt = true, depth = 2)))
        // Depth 1 skips preset minDepth=2, leaving x untouched.
        assertEquals("x", RegexEngine.applyScoped(global, presetDoc, character, "x", RegexApplyOptions(RegexPlacement.AI_OUTPUT, isMarkdown = true, depth = 1)))
        assertEquals(3, RegexEngine.collectScopedScripts(global, presetDoc, character).size)
    }

    @Test fun preferencesDefaultsAndSerializableModelsRoundTrip() {
        val defaults = ChatGenPreferences()
        assertTrue(defaults.streamRegexEnabled)
        assertTrue(defaults.streamRegexRules.isEmpty())
        assertEquals("DeepSeek R1", defaults.reasoningTemplateName)
        assertTrue(defaults.autoParseReasoning)
        assertTrue(defaults.showReasoning)
        assertFalse(defaults.hideReasoning)
        assertFalse(defaults.stripReasoningFromPrompt)
        assertTrue(defaults.customReasoningTemplates.isEmpty())

        val rules = listOf(
            StreamRegexRule(
                id = "r1",
                name = "stop",
                pattern = "/STOP/",
                replacement = "[stopped]",
                automationId = "STOP",
                triggerOncePerMessage = true,
                applyDisplayReplacement = true,
                minMatchLength = 3,
            ),
        )
        val encoded = Json.encodeToString(rules)
        val decoded = Json.decodeFromString<List<StreamRegexRule>>(encoded)
        assertEquals(rules, decoded)

        val configs = listOf(ReasoningTemplateConfig("Mine", "(((", ")))", "\n"))
        val configJson = Json.encodeToString(configs)
        assertEquals(configs, Json.decodeFromString<List<ReasoningTemplateConfig>>(configJson))
    }
}
