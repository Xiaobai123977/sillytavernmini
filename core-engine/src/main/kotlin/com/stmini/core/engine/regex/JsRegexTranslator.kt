package com.stmini.core.engine.regex

/**
 * Translates JavaScript-style regular expression patterns into patterns accepted by
 * Android ART's ICU4C regex engine.
 *
 * ICU4C rejects unescaped `}`, `]`, and non-quantifier `{` outside character classes,
 * whereas OpenJDK's `java.util.regex.Pattern` accepts them leniently.
 */
object JsRegexTranslator {
    private const val BRACE_ESCAPE_PREFIXES = "pPuxN"

    fun toAndroidIcuPattern(pattern: String): String {
        if (pattern.indexOfAny(charArrayOf('{', '}', ']')) == -1) return pattern
        val out = StringBuilder(pattern.length + 8)
        var inCharClass = false
        var i = 0
        val len = pattern.length
        while (i < len) {
            val ch = pattern[i]
            if (ch == '\\' && i + 1 < len) {
                val next = pattern[i + 1]
                out.append(ch).append(next)
                if (next in BRACE_ESCAPE_PREFIXES && i + 2 < len && pattern[i + 2] == '{') {
                    val close = pattern.indexOf('}', i + 3)
                    if (close != -1) {
                        out.append(pattern, i + 2, close + 1)
                        i = close + 1
                        continue
                    }
                }
                i += 2
                continue
            }
            if (inCharClass) {
                out.append(ch)
                if (ch == ']') inCharClass = false
                i++
                continue
            }
            when (ch) {
                '[' -> {
                    inCharClass = true
                    out.append(ch)
                    i++
                }
                ']' -> {
                    out.append("\\]")
                    i++
                }
                '}' -> {
                    out.append("\\}")
                    i++
                }
                '{' -> {
                    val end = quantifierEndIndex(pattern, i)
                    if (end != -1) {
                        out.append(pattern, i, end + 1)
                        i = end + 1
                    } else {
                        out.append("\\{")
                        i++
                    }
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }

    /** Returns the closing `}` index if [pattern] starts a `{n}`, `{n,}`, or `{n,m}` quantifier at [start], else -1. */
    fun quantifierEndIndex(pattern: String, start: Int): Int {
        val len = pattern.length
        var i = start + 1
        val minStart = i
        while (i < len && pattern[i] in '0'..'9') i++
        if (i == minStart || i >= len) return -1
        if (pattern[i] == '}') return i
        if (pattern[i] != ',') return -1
        i++
        while (i < len && pattern[i] in '0'..'9') i++
        return if (i < len && pattern[i] == '}') i else -1
    }
}
