package com.stmini.core.engine.macro

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MacroEngineTest {
    @Test fun nestedEscapedAndVariables() {
        val result = MacroEngine().evaluate("{{setvar::n::4}}{{addvar::n::3}}{{getvar::n}}/{{reverse::a{{char}}}}/\\{{user}}", MacroContext(char = "B"))
        assertEquals("7/Ba/{{user}}", result.text)
        assertEquals("7", result.localVariables["n"])
    }

    @Test fun builtinsClockChatAndRollAreDeterministic() {
        val context = MacroContext(char = "A", user = "U", messages = listOf(MacroMessage("hey", true)), clock = Clock.fixed(Instant.parse("2024-02-05T13:04:00Z"), ZoneOffset.UTC), random = Random(8))
        val result = MacroEngine().evaluate("{{char}}/{{user}}/{{lastMessage}}/{{lastUserMessage}}/{{lastMessageId}}/{{isodate}}/{{weekday}}/{{newline}}x/{{roll:2d1+2}}/{{pick::red::blue}}", context)
        assertTrue(result.text.startsWith("A/U/hey/hey/0/2024-02-05/Monday/\nx/4/"), result.text)
    }

    @Test fun pickIsStableByChatContentAndMacroOffset() {
        val engine = MacroEngine()
        val context = MacroContext(chatSeed = "chat-a", macroOffset = 0, random = Random(99))
        val first = engine.evaluate("{{pick::red::blue::green}}", context).text
        repeat(5) { assertEquals(first, engine.evaluate("{{pick::red::blue::green}}", context.copy(random = Random(it))).text) }

        val choices = (0..32).map { offset ->
            engine.evaluate("{{pick::red::blue::green}}", context.copy(macroOffset = offset)).text
        }.toSet()
        assertTrue(choices.size > 1, "different macro offsets should have independent stable choices")
        val chatChoices = (0..32).map { seed ->
            engine.evaluate("{{pick::red::blue::green}}", context.copy(chatSeed = "chat-$seed")).text
        }.toSet()
        assertTrue(chatChoices.size > 1, "different chat seeds should have independent stable choices")
        val contentChoices = listOf("x{{pick::red::blue::green}}", "y{{pick::red::blue::green}}")
            .map { engine.evaluate(it, context).text.last().toString() }.toSet()
        assertTrue(contentChoices.size > 1, "raw source content should affect the stable choice")
    }

    @Test fun pickAndRandomSupportLegacyCommaListsAndEscapedCommas() {
        val engine = MacroEngine()
        val context = MacroContext(chatSeed = "legacy", macroOffset = 4)
        val picked = engine.evaluate("{{pick::a,b\\,c,d}}", context).text
        assertTrue(picked in setOf("a", "b,c", "d"))

        val observed = (0..32).map { seed ->
            engine.evaluate("{{pick::a,b\\,c,d}}", context.copy(chatSeed = "legacy-$seed")).text
        }.toSet()
        assertTrue("b,c" in observed, "escaped comma must stay inside one list item")

        val random = engine.evaluate("{{random::a,b\\,c,d}}", context.copy(random = Random(1))).text
        assertTrue(random in setOf("a", "b,c", "d"))
    }

    @Test fun emptyMissingVariablesAndComments() {
        val result = MacroEngine().evaluate("x{{getvar::missing}}{{// ignored}}y")
        assertEquals("xy", result.text)
    }
}
