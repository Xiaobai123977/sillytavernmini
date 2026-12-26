package com.stmini.core.engine.macro

/**
 * Macro execution flags placed between `{{` and the macro identifier.
 * Mirrors SillyTavern Macro 2.0 `MacroFlags.js`.
 */
enum class MacroFlagType(
    val symbol: Char,
    val displayName: String,
    val implemented: Boolean,
    val affectsParser: Boolean = false,
) {
    /** Immediate resolve flag (`!`). */
    IMMEDIATE('!', "Immediate", implemented = false),

    /** Delayed resolve flag (`?`). */
    DELAYED('?', "Delayed", implemented = false),

    /** Re-evaluate flag (`~`). */
    REEVALUATE('~', "Re-evaluate", implemented = false),

    /** Filter/pipe flag (`>`). */
    FILTER('>', "Filter", implemented = false, affectsParser = true),

    /** Closing block flag (`/`) for scoped macros (e.g. `{{/if}}`, `{{/setvar}}`). */
    CLOSING_BLOCK('/', "Closing Block", implemented = true),

    /** Preserve whitespace flag (`#`) preventing auto-trim on scoped content. */
    PRESERVE_WHITESPACE('#', "Preserve Whitespace", implemented = true),
    ;

    companion object {
        private val bySymbol: Map<Char, MacroFlagType> = entries.associateBy { it.symbol }

        fun fromChar(ch: Char): MacroFlagType? = bySymbol[ch]

        fun isValidFlag(ch: Char): Boolean = ch in bySymbol
    }
}

/**
 * Parsed execution flags for a single macro invocation.
 */
data class MacroFlags(
    val immediate: Boolean = false,
    val delayed: Boolean = false,
    val reevaluate: Boolean = false,
    val filter: Boolean = false,
    val closingBlock: Boolean = false,
    val preserveWhitespace: Boolean = false,
    val raw: List<String> = emptyList(),
) {
    fun hasAnyFlag(): Boolean = raw.isNotEmpty()

    companion object {
        val EMPTY: MacroFlags = MacroFlags()

        fun parse(flagSymbols: List<String>): MacroFlags {
            if (flagSymbols.isEmpty()) return EMPTY
            var immediate = false
            var delayed = false
            var reevaluate = false
            var filter = false
            var closingBlock = false
            var preserveWhitespace = false
            for (symbol in flagSymbols) {
                when (symbol.singleOrNull()) {
                    MacroFlagType.IMMEDIATE.symbol -> immediate = true
                    MacroFlagType.DELAYED.symbol -> delayed = true
                    MacroFlagType.REEVALUATE.symbol -> reevaluate = true
                    MacroFlagType.FILTER.symbol -> filter = true
                    MacroFlagType.CLOSING_BLOCK.symbol -> closingBlock = true
                    MacroFlagType.PRESERVE_WHITESPACE.symbol -> preserveWhitespace = true
                }
            }
            return MacroFlags(
                immediate = immediate,
                delayed = delayed,
                reevaluate = reevaluate,
                filter = filter,
                closingBlock = closingBlock,
                preserveWhitespace = preserveWhitespace,
                raw = flagSymbols.toList(),
            )
        }
    }
}
