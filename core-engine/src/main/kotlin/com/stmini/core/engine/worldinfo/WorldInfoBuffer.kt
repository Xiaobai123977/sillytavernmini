package com.stmini.core.engine.worldinfo

import com.stmini.core.engine.regex.JsRegexTranslator

/** Holds scan text and applies the same literal/`/pattern/flags` key rules as SillyTavern. */
class WorldInfoBuffer(private val text: String) {
    fun matches(key: String, entry: WorldInfoEntry, globalCaseSensitive: Boolean = false, globalWholeWords: Boolean = false): Boolean {
        val trimmedKey = key.trim()
        if (trimmedKey.isEmpty()) return false
        if (entry.useRegex) {
            val regex = parseRegex(trimmedKey)
            if (regex != null) return runCatching { regex.first.containsMatchIn(text) }.getOrDefault(false)
        }
        val sensitive = entry.caseSensitive ?: globalCaseSensitive
        val haystack = if (sensitive) text else text.lowercase()
        val needle = if (sensitive) trimmedKey else trimmedKey.lowercase()
        if (needle.isEmpty()) return false
        val whole = entry.matchWholeWords ?: globalWholeWords
        if (!whole) return haystack.contains(needle)
        if (needle.any(Char::isWhitespace)) return haystack.contains(needle)
        // Upstream JS \W boundaries treat CJK and other non-ASCII characters as boundaries.
        val escaped = Regex.escape(needle)
        return Regex("(?:^|[^A-Za-z0-9_])(?:$escaped)(?:$|[^A-Za-z0-9_])").containsMatchIn(haystack)
    }

    private fun parseRegex(key: String): Pair<Regex, Set<Char>>? {
        if (key.length < 3 || key.first() != '/') return null
        val close = key.indexOfLast { it == '/' }
        if (close <= 1) return null
        val flags = key.substring(close + 1)
        if (flags.any { it !in "gimsuyd" }) return null
        val options = mutableSetOf<RegexOption>()
        if ('i' in flags) options += RegexOption.IGNORE_CASE
        if ('m' in flags) options += RegexOption.MULTILINE
        if ('s' in flags) options += RegexOption.DOT_MATCHES_ALL
        return runCatching { Regex(JsRegexTranslator.toAndroidIcuPattern(key.substring(1, close)), options) to flags.toSet() }.getOrNull()
    }

    fun matchingKeys(keys: List<String>, entry: WorldInfoEntry, globalCaseSensitive: Boolean = false, globalWholeWords: Boolean = false): List<String> =
        keys.filter { matches(it, entry, globalCaseSensitive, globalWholeWords) }

    fun matchingKeyCount(keys: List<String>, entry: WorldInfoEntry, globalCaseSensitive: Boolean = false, globalWholeWords: Boolean = false): Int =
        matchingKeys(keys, entry, globalCaseSensitive, globalWholeWords).size
}
