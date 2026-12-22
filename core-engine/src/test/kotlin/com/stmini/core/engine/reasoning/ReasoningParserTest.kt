package com.stmini.core.engine.reasoning

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReasoningParserTest {
    @Test fun parsesAndStripsDefaultAndCustomTemplates() {
        val parsed = ReasoningParser.parse("  <think>  plan it  </think>\nAnswer")
        assertEquals("plan it", parsed.reasoning)
        assertEquals("Answer", parsed.content)
        val custom = ReasoningParser.parse("x[hidden]why[/hidden]y", ReasoningTemplate("[hidden]", "[/hidden]"), strict = false)
        assertEquals("why", custom.reasoning)
        assertEquals("xy", custom.content)
    }

    @Test fun streamingKeepsOpenBlockAndPromptStrippingHonorsSetting() {
        val partial = ReasoningParser.parseStreaming("<think>thinking")
        assertTrue(partial.isOpen)
        assertEquals("thinking", partial.reasoning)
        assertEquals("", partial.content)
        assertEquals("<think>thinking", ReasoningParser.stripForPrompt("<think>thinking", addToPrompts = true))
        assertEquals("Answer", ReasoningParser.stripForPrompt("<think>x</think>Answer"))
    }

    @Test fun strictRequiresBeginningAndMissingSuffixDoesNotStrip() {
        assertFalse(ReasoningParser.parse("prefix <think>x</think>").matched)
        assertFalse(ReasoningParser.parse("<think>x").matched)
    }
}
