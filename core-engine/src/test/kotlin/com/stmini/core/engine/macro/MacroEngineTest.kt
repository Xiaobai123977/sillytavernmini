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

    @Test fun emptyMissingVariablesAndComments() {
        val result = MacroEngine().evaluate("x{{getvar::missing}}{{// ignored}}y")
        assertEquals("xy", result.text)
    }
}
