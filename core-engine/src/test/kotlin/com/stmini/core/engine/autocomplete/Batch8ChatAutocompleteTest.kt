package com.stmini.core.engine.autocomplete

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch8ChatAutocompleteTest {
    private val engine = ChatAutocompleteEngine()
    private val commands = listOf("echo", "send", "setvar", "getvar", "swipe", "regenerate")

    @Test fun `slash at start of input suggests commands and applies exact replacement`() {
        val input = "/ec"
        val results = engine.suggest(input, input.length, commands, emptyList())
        assertTrue(results.isNotEmpty())
        assertEquals(ChatAutocompleteKind.SLASH, results.first().kind)
        assertEquals("/echo", results.first().label)
        val (next, cursor) = engine.apply(input, results.first())
        assertEquals("/echo ", next)
        assertEquals("/echo ".length, cursor)
    }

    @Test fun `slash after pipe works and multiple pipes pick LAST slash`() {
        val input = "/echo hi|/sw|/reg"
        val results = engine.suggest(input, input.length, commands, emptyList())
        assertTrue(results.isNotEmpty())
        assertEquals("/regenerate", results.first().label)
        assertEquals(input.length - 4, results.first().replaceStart)
        val (next, cursor) = engine.apply(input, results.first())
        assertEquals("/echo hi|/sw|/regenerate ", next)
        assertEquals(next.length, cursor)
    }

    @Test fun `pipe between slash and cursor terminates earlier slash`() {
        val input = "/echo|"
        val results = engine.suggest(input, input.length, commands, emptyList())
        assertTrue(results.isEmpty())
        val second = engine.suggest("/echo|/sw", 9, commands, emptyList())
        assertEquals("/swipe", second.firstOrNull()?.label)
    }

    @Test fun `whitespace after slash terminates token and quoted slash is ignored`() {
        assertTrue(engine.suggest("/echo hello", 11, commands, emptyList()).isEmpty())
        assertTrue(engine.suggest("\"/echo\"", 8, commands, emptyList()).isEmpty())
        assertTrue(engine.suggest("say \"hi /ec\"", 11, commands, emptyList()).isEmpty())
        assertTrue(engine.suggest("/echo |/sw extra", 15, commands, emptyList()).isEmpty())
    }

    @Test fun `apply replaces only token range and preserves surrounding text`() {
        val input = "前缀|/ec 后缀文字"
        val results = engine.suggest(input, 6, commands, emptyList())
        assertEquals(1, results.size)
        val (next, cursor) = engine.apply(input, results.first())
        assertEquals("前缀|/echo  后缀文字", next)
        assertEquals("前缀|".length + "/echo ".length, cursor)
    }

    @Test fun `macro token suggests variables and macros ranked and ignores closed macro`() {
        val macros = listOf("char", "user", "random", "getvar", "lastmessage")
        val vars = listOf("hp", "mana", "charisma")
        val closed = engine.suggest("{{char}}", "{{char}}".length, commands, macros, vars)
        assertTrue(closed.isEmpty(), "closed }} before cursor should not suggest: $closed")

        val hpInput = "{{h"
        val hpResults = engine.suggest(hpInput, hpInput.length, commands, macros, vars)
        assertTrue(hpResults.any { it.kind == ChatAutocompleteKind.VARIABLE && it.label == "hp" }, "expected hp variable in $hpResults")

        val charInput = "你好 {{ch"
        val charResults = engine.suggest(charInput, charInput.length, commands, macros, vars)
        assertTrue(charResults.any { it.label == "{{char}}" })
        val (replaced, cursor) = engine.apply(charInput, charResults.first { it.label == "{{char}}" })
        assertEquals("你好 {{char}}", replaced)
        assertEquals(replaced.length, cursor)

        // Parameterized macro puts cursor between :: and }} so user can type arg
        val gv = engine.suggest("{{getv", 6, commands, macros, vars).first { it.label.contains("getvar") }
        val (gvText, gvCursor) = engine.apply("{{get", gv)
        assertEquals("{{getvar::}}", gvText)
        assertEquals("{{getvar::".length, gvCursor)
    }

    @Test fun `suggestions are bounded to 12 and description map is used`() {
        val manyCommands = (1..50).map { "cmd$it" }
        val results = engine.suggest("/cmd", 4, manyCommands, emptyList(), commandDescriptions = mapOf("cmd1" to "执行一号命令"))
        assertEquals(12, results.size)
        assertEquals("执行一号命令", results.first { it.label == "/cmd1" }.description)
    }

    @Test fun `quick reply prefix returns quick reply kind`() {
        val results = engine.suggest("{{qr:早", 6, commands, listOf("char"), emptyList(), listOf("早安", "晚安"))
        assertEquals(1, results.size)
        assertEquals(ChatAutocompleteKind.QUICK_REPLY, results.first().kind)
        assertEquals("早安", results.first().insertText)
    }
}
