package com.stmini.app.feature.chat

import com.stmini.core.engine.reasoning.ReasoningTemplate
import com.stmini.core.engine.reasoning.ReasoningTemplateCatalog
import com.stmini.core.model.ChatGenPreferences
import com.stmini.core.model.ChatMessage
import com.stmini.core.model.MessageId
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ReasoningTemplateConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatReasoningExtractionTest {
    private val claude = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.CLAUDE)
    private val gemini = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.GEMINI_THOUGHT)
    private val bracketed = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.BRACKETED)
    private val deepseek = ReasoningTemplate()

    private fun message(text: String): ChatMessage = ChatMessage.of(
        id = MessageId("m1"),
        role = "assistant",
        speakerName = "Aria",
        speakerCharacterId = null,
        text = text,
        swipes = listOf(text),
        activeSwipeIndex = 0,
        isSystem = false,
        createdAtEpochMs = 1L,
        extra = RawJsonDocument.empty(),
    )

    @Test fun extractsDefaultTemplateAndAutoDetectsModernTemplates() {
        val defaultText = deepseek.prefix + " default plan " + deepseek.suffix + "\nDefault body"
        val defaultParsed = extractThinkingAndBody(message(defaultText))
        assertEquals("default plan", defaultParsed.thinking)
        assertEquals("Default body", defaultParsed.body)

        val claudeText = claude.prefix + "claude plan" + claude.suffix + "Claude body"
        val claudeParsed = extractThinkingAndBody(message(claudeText))
        assertEquals("claude plan", claudeParsed.thinking)
        assertEquals("Claude body", claudeParsed.body)

        val geminiText = gemini.prefix + "gemini plan" + gemini.suffix + "Gemini body"
        assertEquals("gemini plan", extractThinkingAndBody(message(geminiText)).thinking)
        assertEquals("Gemini body", extractThinkingAndBody(message(geminiText)).body)

        val bracketedText = bracketed.prefix + "bracket plan" + bracketed.suffix + "Bracket body"
        assertEquals("bracket plan", extractThinkingAndBody(message(bracketedText)).thinking)
    }

    @Test fun extractsMultipleBlocksAndUnclosedStreamingBlock() {
        val multi = deepseek.prefix + "one" + deepseek.suffix + "\n" + claude.prefix + "two" + claude.suffix + "Final"
        val parsed = extractThinkingAndBody(message(multi))
        assertTrue(parsed.thinking.contains("one"))
        assertTrue(parsed.thinking.contains("two"))
        assertEquals("Final", parsed.body)

        val streaming = claude.prefix + "still thinking"
        val open = extractThinkingAndBody(message(streaming))
        assertEquals("still thinking", open.thinking)
        assertEquals("", open.body)
    }

    @Test fun hidesReasoningThroughSwitchesAndRespectsAutoParseOff() {
        val claudeText = claude.prefix + "hidden" + claude.suffix + "Visible"
        val hidden = extractThinkingAndBody(message(claudeText), ReasoningDisplayOptions(hideReasoning = true))
        assertEquals("", hidden.thinking)
        assertEquals("Visible", hidden.body)

        val showOff = extractThinkingAndBody(message(claudeText), ReasoningDisplayOptions(showReasoning = false))
        assertEquals("", showOff.thinking)
        assertEquals("Visible", showOff.body)

        val noAuto = extractThinkingAndBody(
            message(claudeText),
            ReasoningDisplayOptions(templateName = ReasoningTemplateCatalog.DEEPSEEK_R1, autoParseReasoning = false),
        )
        assertEquals("", noAuto.thinking)
        assertEquals(claudeText, noAuto.body)

        val prefs = ChatGenPreferences(
            reasoningTemplateName = ReasoningTemplateCatalog.CLAUDE,
            autoParseReasoning = true,
            showReasoning = true,
            hideReasoning = true,
            stripReasoningFromPrompt = true,
        )
        val fromPrefs = ReasoningDisplayOptions.fromPreferences(prefs)
        assertTrue(fromPrefs.hideReasoning)
        assertTrue(fromPrefs.autoParseReasoning)
        assertEquals(ReasoningTemplateCatalog.CLAUDE, fromPrefs.templateName)
        assertFalse(fromPrefs.shouldDisplayReasoning)
        assertEquals("", extractThinkingAndBody(message(claudeText), fromPrefs).thinking)

        // Selected template receives precedence over fallback.
        val custom = ReasoningTemplateConfig("Hash", "###", "###")
        val customOptions = ReasoningDisplayOptions(
            templateName = "Hash",
            customTemplates = listOf(custom),
            autoParseReasoning = false,
        )
        val customParsed = extractThinkingAndBody(message("###private###Public"), customOptions)
        assertEquals("private", customParsed.thinking)
        assertEquals("Public", customParsed.body)
    }
}
