package com.stmini.core.engine.regex

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Guards all `src/main` Kotlin sources against regex literals that pass lenient OpenJDK JVM
 * compilation but crash Android ART's ICU4C regex engine with `PatternSyntaxException`.
 */
class AndroidIcuRegexGuardTest {
    private val modules = listOf("core-model", "core-storage", "core-llm", "core-engine", "core-runtime", "app")

    @Test fun `all main source regex literals comply with strict ICU4C brace and bracket rules`() {
        val root = findProjectRoot()
        val violations = mutableListOf<String>()
        var scannedPatterns = 0

        for (module in modules) {
            val srcMain = root.resolve(module).resolve("src/main")
            if (!Files.exists(srcMain)) continue
            Files.walk(srcMain).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.extension == "kt" }
                    .sorted()
                    .forEach { file ->
                        val rel = root.relativize(file).toString().replace('\\', '/')
                        val source = file.readText()
                        for (literal in extractRegexLiterals(source)) {
                            scannedPatterns++
                            val error = findIcuSyntaxViolation(literal.pattern)
                            if (error != null) {
                                violations += "$rel:${literal.line}: $error in /${literal.pattern}/"
                            }
                        }
                    }
            }
        }

        assertTrue(scannedPatterns >= 40, "Expected to scan >= 40 regex literals, found $scannedPatterns")
        assertTrue(violations.isEmpty(), "Found Android ART/ICU4C incompatible regex literal(s):\n${violations.joinToString("\n")}")
    }

    @Test fun `validator detects ICU4C violations and accepts valid syntax`() {
        assertNotNull(findIcuSyntaxViolation("""(?:\r?\n)*\{\{trim}}(?:\r?\n)*"""))
        assertNotNull(findIcuSyntaxViolation("""\{character}(?!})"""))
        assertNotNull(findIcuSyntaxViolation("""\[(?:initvar|mvu_update|mvu\b)[^]]*]"""))
        assertNotNull(findIcuSyntaxViolation("""{a}"""))
        assertNotNull(findIcuSyntaxViolation("""foo]bar"""))
        assertNotNull(findIcuSyntaxViolation("""\\{foo\}"""))

        assertNull(findIcuSyntaxViolation("""(?:\r?\n)*\{\{trim\}\}(?:\r?\n)*"""))
        assertNull(findIcuSyntaxViolation("""\{character\}(?!\})"""))
        assertNull(findIcuSyntaxViolation("""\[(?:initvar|mvu_update|mvu\b)[^\]]*\]"""))
        assertNull(findIcuSyntaxViolation("""a{1,3}"""))
        assertNull(findIcuSyntaxViolation("""a{2,}"""))
        assertNull(findIcuSyntaxViolation("""a{5}"""))
        assertNull(findIcuSyntaxViolation("""[{}]"""))
        assertNull(findIcuSyntaxViolation("""[^}]+"""))
        assertNull(findIcuSyntaxViolation("""\p{L}+\P{Han}\u{1F600}\x{41}\N{SPACE}"""))
    }

    @Test fun `extractor handles normal strings raw strings and interpolations`() {
        val sample = """
            val a = Regex("\\{\\{foo\\}\\}")
            val b = Regex(${"\"\"\""}(?i)\{\{bar\}\}${"\"\"\""})
            // val ignored = Regex("{{bad}}")
            val c = Regex("^[ \\t]*`{${'$'}{n},}[ \\t]*$")
            val d = Pattern.compile("a{1,2}")
            val e = Regex(dynamicVar)
        """.trimIndent()
        val literals = extractRegexLiterals(sample)
        assertEquals(4, literals.size)
        assertEquals("""\{\{foo\}\}""", literals[0].pattern)
        assertEquals("""(?i)\{\{bar\}\}""", literals[1].pattern)
        assertEquals("^[ \\t]*`{1,}[ \\t]*\$", literals[2].pattern)
        assertEquals("a{1,2}", literals[3].pattern)
    }

    private data class RegexLiteral(val line: Int, val pattern: String)

    private fun findProjectRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { Files.exists(it.resolve("settings.gradle.kts")) && Files.isDirectory(it.resolve("core-engine")) }
            ?: error("Could not locate stmini_android project root from ${Path.of("").toAbsolutePath()}")

    private fun findIcuSyntaxViolation(pattern: String): String? {
        var inCharClass = false
        var i = 0
        val len = pattern.length
        while (i < len) {
            val ch = pattern[i]
            if (ch == '\\' && i + 1 < len) {
                val next = pattern[i + 1]
                if (next in "pPuxN" && i + 2 < len && pattern[i + 2] == '{') {
                    val close = pattern.indexOf('}', i + 3)
                    if (close == -1) return "unterminated \\$next{...} escape at index $i"
                    i = close + 1
                    continue
                }
                i += 2
                continue
            }
            if (inCharClass) {
                if (ch == ']') inCharClass = false
                i++
                continue
            }
            when (ch) {
                '[' -> inCharClass = true
                ']' -> return "unescaped ']' outside character class at index $i"
                '}' -> return "unescaped '}' outside character class at index $i"
                '{' -> {
                    val end = JsRegexTranslator.quantifierEndIndex(pattern, i)
                    if (end == -1) return "unescaped non-quantifier '{' outside character class at index $i"
                    i = end + 1
                    continue
                }
            }
            i++
        }
        return null
    }

    private fun extractRegexLiterals(source: String): List<RegexLiteral> {
        val result = mutableListOf<RegexLiteral>()
        var i = 0
        var line = 1
        val len = source.length

        while (i < len) {
            val ch = source[i]
            if (ch == '\n') {
                line++
                i++
                continue
            }
            // Skip line comments
            if (ch == '/' && i + 1 < len && source[i + 1] == '/') {
                while (i < len && source[i] != '\n') i++
                continue
            }
            // Skip block comments (nested)
            if (ch == '/' && i + 1 < len && source[i + 1] == '*') {
                var depth = 1
                i += 2
                while (i < len && depth > 0) {
                    if (source[i] == '\n') line++
                    if (source[i] == '/' && i + 1 < len && source[i + 1] == '*') {
                        depth++; i += 2
                    } else if (source[i] == '*' && i + 1 < len && source[i + 1] == '/') {
                        depth--; i += 2
                    } else {
                        i++
                    }
                }
                continue
            }
            // Skip string literals when not matching a Regex/Pattern.compile call
            if (ch == '"') {
                val (parsed, next) = readKotlinString(source, i)
                line += parsed.countNewlines
                i = next
                continue
            }
            val matchCallLen = matchRegexCall(source, i)
            if (matchCallLen > 0) {
                val callLine = line
                var j = i + matchCallLen
                while (j < len && source[j].isWhitespace()) {
                    if (source[j] == '\n') line++
                    j++
                }
                if (j < len && source[j] == '"') {
                    val (parsed, next) = readKotlinString(source, j)
                    result += RegexLiteral(callLine, parsed.text)
                    line += parsed.countNewlines
                    i = next
                    continue
                }
                i += matchCallLen
                continue
            }
            i++
        }
        return result
    }

    private fun matchRegexCall(source: String, index: Int): Int {
        if (index > 0 && (source[index - 1].isLetterOrDigit() || source[index - 1] == '_')) return 0
        for (prefix in listOf("Regex(", "Pattern.compile(")) {
            if (source.startsWith(prefix, index)) return prefix.length
        }
        return 0
    }

    private data class ParsedString(val text: String, val countNewlines: Int)

    private fun readKotlinString(source: String, start: Int): Pair<ParsedString, Int> {
        val len = source.length
        if (source.startsWith("\"\"\"", start)) {
            var i = start + 3
            var newlines = 0
            val out = StringBuilder()
            while (i < len) {
                if (source.startsWith("\"\"\"", i)) {
                    // Consume trailing extra quotes if more than 3 in a row (Kotlin raw string rule)
                    var quoteEnd = i + 3
                    while (quoteEnd < len && source[quoteEnd] == '"') {
                        out.append('"')
                        quoteEnd++
                    }
                    return ParsedString(out.toString(), newlines) to quoteEnd
                }
                val ch = source[i]
                if (ch == '$' && i + 1 < len && source[i + 1] == '{') {
                    val (end, extraNewlines) = skipInterpolation(source, i + 2)
                    newlines += extraNewlines
                    out.append('1')
                    i = end
                    continue
                }
                if (ch == '$' && i + 1 < len && (source[i + 1].isLetter() || source[i + 1] == '_')) {
                    i += 2
                    while (i < len && (source[i].isLetterOrDigit() || source[i] == '_')) i++
                    out.append('1')
                    continue
                }
                if (ch == '\n') newlines++
                out.append(ch)
                i++
            }
            return ParsedString(out.toString(), newlines) to len
        }

        var i = start + 1
        var newlines = 0
        val out = StringBuilder()
        while (i < len) {
            val ch = source[i]
            if (ch == '"') return ParsedString(out.toString(), newlines) to (i + 1)
            if (ch == '\\' && i + 1 < len) {
                when (val esc = source[i + 1]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'b' -> out.append('\b')
                    '\\' -> out.append('\\')
                    '"' -> out.append('"')
                    '\'' -> out.append('\'')
                    '$' -> out.append('$')
                    'u' -> {
                        if (i + 6 <= len) {
                            val code = source.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                out.append(code.toChar())
                                i += 6
                                continue
                            }
                        }
                        out.append("\\u")
                    }
                    else -> out.append('\\').append(esc)
                }
                i += 2
                continue
            }
            if (ch == '$' && i + 1 < len && source[i + 1] == '{') {
                val (end, extraNewlines) = skipInterpolation(source, i + 2)
                newlines += extraNewlines
                out.append('1')
                i = end
                continue
            }
            if (ch == '$' && i + 1 < len && (source[i + 1].isLetter() || source[i + 1] == '_')) {
                i += 2
                while (i < len && (source[i].isLetterOrDigit() || source[i] == '_')) i++
                out.append('1')
                continue
            }
            if (ch == '\n') newlines++
            out.append(ch)
            i++
        }
        return ParsedString(out.toString(), newlines) to len
    }

    private fun skipInterpolation(source: String, start: Int): Pair<Int, Int> {
        var i = start
        var depth = 1
        var newlines = 0
        val len = source.length
        while (i < len && depth > 0) {
            when (val ch = source[i]) {
                '{' -> { depth++; i++ }
                '}' -> { depth--; i++ }
                '\n' -> { newlines++; i++ }
                '"' -> {
                    val (nested, next) = readKotlinString(source, i)
                    newlines += nested.countNewlines
                    i = next
                }
                else -> i++
            }
        }
        return i to newlines
    }
}
