package com.stmini.core.engine.reasoning

import com.stmini.core.model.ReasoningTemplateConfig
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReasoningTemplateMultiTest {
    private val deepseek = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.DEEPSEEK_R1)
    private val claude = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.CLAUDE)
    private val gemini = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.GEMINI_THOUGHT)
    private val bracketed = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.BRACKETED)

    @Test fun catalogProvidesAllBuiltInTemplatesAndResolvesByName() {
        assertEquals(RegexTemplateNames(), ReasoningTemplateCatalog.builtInTemplates.map { it.name })
        assertEquals(deepseek, ReasoningTemplate())
        assertTrue(deepseek.prefix.isNotEmpty())
        assertTrue(deepseek.suffix.isNotEmpty())
        assertEquals("<thinking>", claude.prefix)
        assertEquals("</thinking>", claude.suffix)
        assertEquals("<thought>", gemini.prefix)
        assertEquals("[think]", bracketed.prefix)
        assertEquals("[/think]", bracketed.suffix)
        assertTrue(ReasoningTemplateCatalog.templateNames().containsAll(listOf("DeepSeek R1", "Claude", "Gemini / Thought", "Bracketed", "Custom")))
        assertEquals(ReasoningTemplate(), ReasoningTemplateCatalog.resolveByName("Unknown"))
    }

    @Test fun parseAutoFallsBackAcrossBuiltInsWhenSelectedTemplateMisses() {
        val text = deepseek.prefix + "step by step" + deepseek.suffix + "\nFinal answer"
        val parsed = ReasoningParser.parseAuto(text, claude, autoParse = true)
        assertTrue(parsed.matched)
        assertEquals("step by step", parsed.reasoning)
        assertEquals("Final answer", parsed.content)

        val disabled = ReasoningParser.parseAuto(text, claude, autoParse = false)
        assertFalse(disabled.matched)
        assertEquals(text, disabled.content)

        val geminiText = gemini.prefix + "gemini thought" + gemini.suffix + "Gemini body"
        val geminiParsed = ReasoningParser.parseAuto(geminiText, claude, autoParse = true)
        assertTrue(geminiParsed.matched)
        assertEquals("gemini thought", geminiParsed.reasoning)
        assertEquals("Gemini body", geminiParsed.content)

        val bracketedText = bracketed.prefix + "bracket" + bracketed.suffix + "Bracket body"
        assertTrue(ReasoningParser.parseAuto(bracketedText, claude).matched)
        assertEquals("bracket", ReasoningParser.parseAuto(bracketedText, claude).reasoning)

        val claudeText = claude.prefix + "selected" + claude.suffix + "Claude body"
        val selectedParsed = ReasoningParser.parseAuto(claudeText, claude)
        assertEquals("selected", selectedParsed.reasoning)
        assertEquals("Claude body", selectedParsed.content)
    }

    @Test fun customTemplatesCanBeResolvedAndAutoDetected() {
        val hash = ReasoningTemplateConfig("Hash", "###", "###", "|")
        val custom = ReasoningTemplateCatalog.fromConfig(hash)
        assertEquals(custom, ReasoningTemplateCatalog.resolveByName("Hash", listOf(hash)))
        assertTrue(ReasoningTemplateCatalog.templateNames(listOf(hash)).contains("Hash"))
        assertTrue(ReasoningTemplateCatalog.presets(listOf(hash)).any { !it.builtIn && it.name == "Hash" })

        val text = "###secret reasoning###Visible"
        val parsed = ReasoningParser.parseAuto(text, claude, listOf(hash), autoParse = true)
        assertTrue(parsed.matched)
        assertEquals("secret reasoning", parsed.reasoning)
        assertEquals("Visible", parsed.content)

        val customSelected = ReasoningParser.parseAuto(text, custom, listOf(hash), autoParse = false)
        assertTrue(customSelected.matched)

        val customFallback = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.CUSTOM, listOf(hash))
        assertEquals(custom, customFallback) // first custom template fallback
        val explicit = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.CUSTOM, emptyList(), custom)
        assertEquals(custom, explicit)

        val formatted = ReasoningParser.format("why", "ok", custom)
        assertEquals("###why###|ok", formatted)
    }

    @Test fun streamingAutoDetectsOpenBlocksAcrossBuiltIns() {
        val openClaude = claude.prefix + "still reasoning"
        val streaming = ReasoningParser.parseStreamingAuto(openClaude, deepseek, autoParse = true)
        assertTrue(streaming.matched)
        assertTrue(streaming.isOpen)
        assertEquals("still reasoning", streaming.reasoning)
        assertEquals("", streaming.content)

        val complete = ReasoningParser.parseStreamingAuto(claude.prefix + "done" + claude.suffix + "Body", deepseek)
        assertTrue(complete.matched)
        assertFalse(complete.isOpen)
        assertEquals("done", complete.reasoning)
        assertEquals("Body", complete.content)

        val noAuto = ReasoningParser.parseStreamingAuto(openClaude, deepseek, autoParse = false)
        assertFalse(noAuto.matched)
    }

    @Test fun stripForPromptAutoHonorsTemplateAutoParseAndSwitches() {
        val claudeText = claude.prefix + "hidden" + claude.suffix + "Answer"
        assertEquals("Answer", ReasoningParser.stripForPromptAuto(claudeText, deepseek, autoParse = true, stripReasoning = true))
        assertEquals(claudeText, ReasoningParser.stripForPromptAuto(claudeText, deepseek, autoParse = true, stripReasoning = false))
        assertEquals(claudeText, ReasoningParser.stripForPromptAuto(claudeText, deepseek, autoParse = true, stripReasoning = true, addToPrompts = true))
        assertEquals(claudeText, ReasoningParser.stripForPromptAuto(claudeText, deepseek, autoParse = false, stripReasoning = true))

        val custom = ReasoningTemplateConfig("Paren", "(((", ")))")
        val customText = "(((thought)))Visible"
        assertEquals("Visible", ReasoningParser.stripForPromptAuto(customText, claude, listOf(custom), autoParse = true))

        assertEquals("plain text", ReasoningParser.stripForPromptAuto("plain text", deepseek))

        // Existing single-template APIs stay backward compatible.
        assertEquals("Answer", ReasoningParser.stripForPrompt(claudeText, claude))
        assertEquals("Answer", ReasoningParser.stripForPrompt(claudeText, claude, addToPrompts = false))
    }

    private fun RegexTemplateNames(): List<String> = listOf(
        ReasoningTemplateCatalog.DEEPSEEK_R1,
        ReasoningTemplateCatalog.CLAUDE,
        ReasoningTemplateCatalog.GEMINI_THOUGHT,
        ReasoningTemplateCatalog.BRACKETED,
        ReasoningTemplateCatalog.CUSTOM,
    )

    private companion object {
        const val CHAR_LT = '<'
        const val CHAR_GT = '>'
    }
}
