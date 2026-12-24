package com.stmini.core.engine.regex

import com.stmini.core.engine.macro.MacroEngine
import com.stmini.core.engine.stscript.StscriptExecutor
import com.stmini.core.engine.worldinfo.WorldInfoBuffer
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import com.stmini.core.model.DomainResult
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JsRegexTranslatorTest {
    @Test fun `escapes standalone braces and closing brackets outside character classes`() {
        assertEquals("""(?:\r?\n)*\{\{trim\}\}(?:\r?\n)*""", JsRegexTranslator.toAndroidIcuPattern("""(?:\r?\n)*\{\{trim}}(?:\r?\n)*"""))
        assertEquals("""\{\{match\}\}""", JsRegexTranslator.toAndroidIcuPattern("""\{\{match}}"""))
        assertEquals("""\{\{foo\}\}""", JsRegexTranslator.toAndroidIcuPattern("""{{foo}}"""))
        assertEquals("""\{a\}""", JsRegexTranslator.toAndroidIcuPattern("""{a}"""))
        assertEquals("""a\]b""", JsRegexTranslator.toAndroidIcuPattern("""a]b"""))
        assertEquals("""\\\{foo\}""", JsRegexTranslator.toAndroidIcuPattern("""\\{foo}"""))
    }

    @Test fun `preserves valid quantifiers character classes and brace escapes`() {
        assertEquals("""a{1,3}b{2,}c{5}""", JsRegexTranslator.toAndroidIcuPattern("""a{1,3}b{2,}c{5}"""))
        assertEquals("""[{}]+[^}]+""", JsRegexTranslator.toAndroidIcuPattern("""[{}]+[^}]+"""))
        assertEquals("""\p{L}+\P{Han}\u{1F600}\x{0041}\N{SPACE}""", JsRegexTranslator.toAndroidIcuPattern("""\p{L}+\P{Han}\u{1F600}\x{0041}\N{SPACE}"""))
        assertEquals("""\{,3\}""", JsRegexTranslator.toAndroidIcuPattern("""{,3}"""))
    }

    @Test fun `macro trim removes surrounding actual newlines`() {
        val result = MacroEngine().evaluate("hello\r\n{{trim}}\nworld")
        assertEquals("helloworld", result.text)
    }

    @Test fun `regex engine compiles community patterns with unescaped braces and brackets`() {
        val script = RegexScript(findRegex = "/{{foo}}|{a}|]/g", replaceString = "X", placement = setOf(2))
        assertEquals("X and X and X", RegexEngine.run(script, "{{foo}} and {a} and ]"))
    }

    @Test fun `world info buffer translates js regex keys before compiling`() {
        val entry = WorldInfoEntry(uid = "1", key = listOf("/{{test}}/i"), content = "hit")
        assertTrue(WorldInfoBuffer("prefix {{TEST}} suffix").matches("/{{test}}/i", entry))
        assertFalse(WorldInfoBuffer("prefix test suffix").matches("/{{test}}/i", entry))
        assertTrue(WorldInfoBuffer("aaa").matches("/a{2,3}/", entry))
    }

    @Test fun `stscript match and regex translate braces and handle invalid regex cleanly`() = runBlocking {
        val executor = StscriptExecutor()
        val ok = executor.execute("/match \"hello {{foo}}\" \"{{foo}}\"")
        assertTrue(ok is DomainResult.Ok)
        assertEquals("true", (ok as DomainResult.Ok).value.output)

        val bad = executor.execute("/regex \"hello\" \"[unclosed\"")
        assertTrue(bad is DomainResult.Err)
        assertEquals("stscript_execution", (bad as DomainResult.Err).error.code)
    }
}
