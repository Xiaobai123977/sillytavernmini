package com.stmini.core.engine.macro

/**
 * Token types produced by [MacroLexer], modeled after SillyTavern Macro 2.0 `MacroLexer.js`
 * with full support for `\{{`, `\}}`, `\{`, `\}`, `\::` escapes and variable shorthand paths.
 */
enum class MacroTokenType {
    PLAINTEXT,
    ESCAPED_OPEN_DOUBLE_BRACE,
    ESCAPED_CLOSE_DOUBLE_BRACE,
    ESCAPED_BRACE,
    ESCAPED_DOUBLE_COLON,
    MACRO_START,
    MACRO_END,
    MACRO_FLAG,
    DOUBLE_SLASH,
    MACRO_IDENTIFIER,
    ARG_WHITESPACE_SEP,
    ARG_DOUBLE_COLON,
    ARG_COLON,
    ARG_EQUALS,
    ARG_TEXT,
    WHITESPACE,
    VAR_LOCAL_PREFIX,
    VAR_GLOBAL_PREFIX,
    VAR_IDENTIFIER,
    VAR_OPERATOR,
}

data class MacroToken(
    val type: MacroTokenType,
    val image: String,
    val startOffset: Int,
    val endOffset: Int,
)

data class MacroLexResult(
    val tokens: List<MacroToken>,
    val errors: List<String> = emptyList(),
)

/**
 * Modal lexer for SillyTavern Macro 2.0 templates.
 * Pure Kotlin, zero external dependencies, linear-time single pass.
 */
object MacroLexer {
    private enum class Mode {
        PLAINTEXT,
        MACRO_DEF,
        MACRO_IDENTIFIER_END,
        MACRO_ARGS,
        VAR_IDENTIFIER,
        VAR_AFTER_IDENTIFIER,
        VAR_VALUE,
    }

    /** Valid macro identifier pattern: starts with ASCII letter, followed by word chars or hyphens. */
    val MACRO_IDENTIFIER_REGEX: Regex = Regex("""^[a-zA-Z][\w-]*$""")

    /** Valid variable shorthand identifier (supports hyphenated names and multi-level `.prop` / `[idx]` paths). */
    val VAR_SHORTHAND_PATH_REGEX: Regex = Regex("""^[a-zA-Z_](?:[\w-]*[\w])?(?:\.[a-zA-Z0-9_](?:[\w-]*[\w])?|\[\d+\])*$""")

    private val VAR_OPERATORS_ORDERED: List<String> = listOf(
        "??=", "||=",
        "++", "--", "??", "||", "-=", "==", "!=", ">=", "<=", "+=",
        ">", "<", "=",
    )

    private val UNARY_VAR_OPERATORS: Set<String> = setOf("++", "--")

    fun tokenize(input: String): MacroLexResult {
        if (input.isEmpty()) return MacroLexResult(emptyList())

        val tokens = mutableListOf<MacroToken>()
        val modeStack = ArrayDeque<Mode>()
        modeStack.addLast(Mode.PLAINTEXT)

        var pos = 0
        val len = input.length

        while (pos < len) {
            when (modeStack.last()) {
                Mode.PLAINTEXT -> {
                    pos = lexPlaintext(input, pos, tokens, modeStack)
                }
                Mode.MACRO_DEF -> {
                    pos = lexMacroDef(input, pos, tokens, modeStack)
                }
                Mode.MACRO_IDENTIFIER_END -> {
                    pos = lexMacroIdentifierEnd(input, pos, tokens, modeStack)
                }
                Mode.MACRO_ARGS -> {
                    pos = lexMacroArgs(input, pos, tokens, modeStack)
                }
                Mode.VAR_IDENTIFIER -> {
                    pos = lexVarIdentifier(input, pos, tokens, modeStack)
                }
                Mode.VAR_AFTER_IDENTIFIER -> {
                    pos = lexVarAfterIdentifier(input, pos, tokens, modeStack)
                }
                Mode.VAR_VALUE -> {
                    pos = lexVarValue(input, pos, tokens, modeStack)
                }
            }
        }

        return MacroLexResult(tokens)
    }

    private fun lexPlaintext(
        input: String,
        start: Int,
        tokens: MutableList<MacroToken>,
        modes: ArrayDeque<Mode>,
    ): Int {
        val len = input.length
        if (input.startsWith("\\{{", start)) {
            tokens += MacroToken(MacroTokenType.ESCAPED_OPEN_DOUBLE_BRACE, "\\{{", start, start + 2)
            return start + 3
        }
        if (input.startsWith("\\}}", start)) {
            tokens += MacroToken(MacroTokenType.ESCAPED_CLOSE_DOUBLE_BRACE, "\\}}", start, start + 2)
            return start + 3
        }
        if (input[start] == '\\' && start + 1 < len && (input[start + 1] == '{' || input[start + 1] == '}')) {
            tokens += MacroToken(MacroTokenType.ESCAPED_BRACE, input.substring(start, start + 2), start, start + 1)
            return start + 2
        }
        // Single literal '{' immediately before '{{' (e.g. '{{{char}}}')
        if (input[start] == '{' && input.startsWith("{{", start + 1) && !input.startsWith("{{{", start + 1)) {
            tokens += MacroToken(MacroTokenType.PLAINTEXT, "{", start, start)
            return start + 1
        }
        if (input.startsWith("{{", start)) {
            tokens += MacroToken(MacroTokenType.MACRO_START, "{{", start, start + 1)
            modes.addLast(Mode.MACRO_DEF)
            return start + 2
        }

        var i = start
        while (i < len) {
            if (input.startsWith("\\{{", i) || input.startsWith("\\}}", i)) break
            if (input[i] == '\\' && i + 1 < len && (input[i + 1] == '{' || input[i + 1] == '}')) break
            if (input[i] == '{' && input.startsWith("{{", i + 1) && !input.startsWith("{{{", i + 1)) break
            if (input.startsWith("{{", i)) break
            i++
        }
        if (i == start) i++
        tokens += MacroToken(MacroTokenType.PLAINTEXT, input.substring(start, i), start, i - 1)
        return i
    }

    private fun lexMacroDef(
        input: String,
        start: Int,
        tokens: MutableList<MacroToken>,
        modes: ArrayDeque<Mode>,
    ): Int {
        val len = input.length
        if (input.startsWith("}}", start)) {
            tokens += MacroToken(MacroTokenType.MACRO_END, "}}", start, start + 1)
            popMode(modes)
            return start + 2
        }
        if (input.startsWith("//", start)) {
            tokens += MacroToken(MacroTokenType.DOUBLE_SLASH, "//", start, start + 1)
            modes.addLast(Mode.MACRO_ARGS)
            return start + 2
        }
        val ch = input[start]
        if (ch == '.') {
            tokens += MacroToken(MacroTokenType.VAR_LOCAL_PREFIX, ".", start, start)
            modes.addLast(Mode.VAR_IDENTIFIER)
            return start + 1
        }
        if (ch == '$') {
            tokens += MacroToken(MacroTokenType.VAR_GLOBAL_PREFIX, "$", start, start)
            modes.addLast(Mode.VAR_IDENTIFIER)
            return start + 1
        }
        if (MacroFlagType.isValidFlag(ch)) {
            tokens += MacroToken(MacroTokenType.MACRO_FLAG, ch.toString(), start, start)
            return start + 1
        }
        if (ch.isWhitespace()) {
            var i = start + 1
            while (i < len && input[i].isWhitespace()) i++
            return i
        }
        if (isAsciiLetter(ch)) {
            var i = start + 1
            while (i < len && isIdentifierPart(input[i])) i++
            tokens += MacroToken(MacroTokenType.MACRO_IDENTIFIER, input.substring(start, i), start, i - 1)
            modes.addLast(Mode.MACRO_IDENTIFIER_END)
            return i
        }

        // Unrecognized start inside {{ ... -> exit MACRO_DEF (ModePopper)
        popMode(modes)
        return start
    }

    private fun lexMacroIdentifierEnd(
        input: String,
        start: Int,
        tokens: MutableList<MacroToken>,
        modes: ArrayDeque<Mode>,
    ): Int {
        val len = input.length
        var i = start
        while (i < len && input[i].isWhitespace()) i++
        val consumedWhitespace = i > start

        // Directly followed by closing braces (with optional trailing whitespace)
        if (input.startsWith("}}", i)) {
            popMode(modes)
            return i
        }
        // Directly followed by explicit separator (with optional whitespace before it)
        if (input.startsWith("::", i) || (i < len && (input[i] == ':' || input[i] == '='))) {
            popMode(modes)
            modes.addLast(Mode.MACRO_ARGS)
            return i
        }
        // Whitespace followed by argument content (e.g. {{roll 1d6}}, {{if char}})
        if (consumedWhitespace && i < len) {
            tokens += MacroToken(MacroTokenType.ARG_WHITESPACE_SEP, input.substring(start, i), start, i - 1)
            popMode(modes)
            modes.addLast(Mode.MACRO_ARGS)
            return i
        }

        // Invalid character immediately after identifier (e.g. {{foo@bar}}) -> pop both identifier_end and macro_def
        popMode(modes)
        return start
    }

    private fun lexMacroArgs(
        input: String,
        start: Int,
        tokens: MutableList<MacroToken>,
        modes: ArrayDeque<Mode>,
    ): Int {
        val len = input.length
        if (input.startsWith("}}", start)) {
            popMode(modes)
            return start
        }
        if (input.startsWith("\\{{", start)) {
            tokens += MacroToken(MacroTokenType.ESCAPED_OPEN_DOUBLE_BRACE, "\\{{", start, start + 2)
            return start + 3
        }
        if (input.startsWith("\\}}", start)) {
            tokens += MacroToken(MacroTokenType.ESCAPED_CLOSE_DOUBLE_BRACE, "\\}}", start, start + 2)
            return start + 3
        }
        if (input.startsWith("\\::", start)) {
            tokens += MacroToken(MacroTokenType.ESCAPED_DOUBLE_COLON, "\\::", start, start + 2)
            return start + 3
        }
        if (input[start] == '\\' && start + 1 < len && (input[start + 1] == '{' || input[start + 1] == '}')) {
            tokens += MacroToken(MacroTokenType.ESCAPED_BRACE, input.substring(start, start + 2), start, start + 1)
            return start + 2
        }
        if (input.startsWith("{{", start)) {
            tokens += MacroToken(MacroTokenType.MACRO_START, "{{", start, start + 1)
            modes.addLast(Mode.MACRO_DEF)
            return start + 2
        }
        if (input.startsWith("::", start)) {
            tokens += MacroToken(MacroTokenType.ARG_DOUBLE_COLON, "::", start, start + 1)
            return start + 2
        }
        if (input[start] == ':') {
            tokens += MacroToken(MacroTokenType.ARG_COLON, ":", start, start)
            return start + 1
        }
        if (input[start] == '=') {
            tokens += MacroToken(MacroTokenType.ARG_EQUALS, "=", start, start)
            return start + 1
        }
        if (input[start].isWhitespace()) {
            var i = start + 1
            while (i < len && input[i].isWhitespace()) i++
            tokens += MacroToken(MacroTokenType.WHITESPACE, input.substring(start, i), start, i - 1)
            return i
        }

        var i = start
        while (i < len) {
            if (input.startsWith("}}", i) || input.startsWith("{{", i)) break
            if (input.startsWith("\\{{", i) || input.startsWith("\\}}", i) || input.startsWith("\\::", i)) break
            if (input[i] == '\\' && i + 1 < len && (input[i + 1] == '{' || input[i + 1] == '}')) break
            if (input[i] == ':' || input[i] == '=' || input[i].isWhitespace()) break
            i++
        }
        if (i == start) i++
        tokens += MacroToken(MacroTokenType.ARG_TEXT, input.substring(start, i), start, i - 1)
        return i
    }

    private fun lexVarIdentifier(
        input: String,
        start: Int,
        tokens: MutableList<MacroToken>,
        modes: ArrayDeque<Mode>,
    ): Int {
        val len = input.length
        var i = start
        while (i < len && input[i].isWhitespace()) i++
        if (i >= len) {
            popMode(modes)
            return i
        }

        val end = scanVarIdentifierPath(input, i)
        if (end > i) {
            tokens += MacroToken(MacroTokenType.VAR_IDENTIFIER, input.substring(i, end), i, end - 1)
            popMode(modes)
            modes.addLast(Mode.VAR_AFTER_IDENTIFIER)
            return end
        }

        popMode(modes)
        return start
    }

    private fun lexVarAfterIdentifier(
        input: String,
        start: Int,
        tokens: MutableList<MacroToken>,
        modes: ArrayDeque<Mode>,
    ): Int {
        val len = input.length
        var i = start
        while (i < len && input[i].isWhitespace()) i++

        if (input.startsWith("}}", i)) {
            popMode(modes)
            return i
        }

        for (op in VAR_OPERATORS_ORDERED) {
            if (input.startsWith(op, i)) {
                tokens += MacroToken(MacroTokenType.VAR_OPERATOR, op, i, i + op.length - 1)
                popMode(modes)
                if (op !in UNARY_VAR_OPERATORS) {
                    modes.addLast(Mode.VAR_VALUE)
                }
                return i + op.length
            }
        }

        // Unexpected character after variable identifier -> pop back to MACRO_DEF
        popMode(modes)
        return i
    }

    private fun lexVarValue(
        input: String,
        start: Int,
        tokens: MutableList<MacroToken>,
        modes: ArrayDeque<Mode>,
    ): Int {
        val len = input.length
        if (input.startsWith("}}", start)) {
            popMode(modes)
            return start
        }
        if (input.startsWith("\\{{", start)) {
            tokens += MacroToken(MacroTokenType.ESCAPED_OPEN_DOUBLE_BRACE, "\\{{", start, start + 2)
            return start + 3
        }
        if (input.startsWith("\\}}", start)) {
            tokens += MacroToken(MacroTokenType.ESCAPED_CLOSE_DOUBLE_BRACE, "\\}}", start, start + 2)
            return start + 3
        }
        if (input[start] == '\\' && start + 1 < len && (input[start + 1] == '{' || input[start + 1] == '}')) {
            tokens += MacroToken(MacroTokenType.ESCAPED_BRACE, input.substring(start, start + 2), start, start + 1)
            return start + 2
        }
        if (input.startsWith("{{", start)) {
            tokens += MacroToken(MacroTokenType.MACRO_START, "{{", start, start + 1)
            modes.addLast(Mode.MACRO_DEF)
            return start + 2
        }
        if (input[start].isWhitespace()) {
            var i = start + 1
            while (i < len && input[i].isWhitespace()) i++
            tokens += MacroToken(MacroTokenType.WHITESPACE, input.substring(start, i), start, i - 1)
            return i
        }

        var i = start
        while (i < len) {
            if (input.startsWith("}}", i) || input.startsWith("{{", i)) break
            if (input.startsWith("\\{{", i) || input.startsWith("\\}}", i)) break
            if (input[i] == '\\' && i + 1 < len && (input[i + 1] == '{' || input[i + 1] == '}')) break
            if (input[i].isWhitespace()) break
            i++
        }
        if (i == start) i++
        tokens += MacroToken(MacroTokenType.ARG_TEXT, input.substring(start, i), start, i - 1)
        return i
    }

    /**
     * Scans a variable shorthand identifier or multi-level path (`foo`, `my-var`, `player.stats.hp`, `party[0].name`).
     * Never consumes a trailing hyphen so `my-var--` splits cleanly into `my-var` and `--`.
     */
    private fun scanVarIdentifierPath(input: String, start: Int): Int {
        val len = input.length
        if (start >= len || !(isAsciiLetter(input[start]) || input[start] == '_')) return start

        var pos = scanHyphenSafeSegment(input, start)
        while (pos < len) {
            when (input[pos]) {
                '.' -> {
                    val segStart = pos + 1
                    if (segStart < len && isWordChar(input[segStart])) {
                        pos = scanHyphenSafeSegment(input, segStart)
                    } else {
                        break
                    }
                }
                '[' -> {
                    var j = pos + 1
                    while (j < len && input[j].isDigit()) j++
                    if (j > pos + 1 && j < len && input[j] == ']') {
                        pos = j + 1
                    } else {
                        break
                    }
                }
                else -> break
            }
        }
        return pos
    }

    private fun scanHyphenSafeSegment(input: String, start: Int): Int {
        val len = input.length
        var i = start
        var lastValidEnd = start
        while (i < len) {
            val ch = input[i]
            if (isWordChar(ch)) {
                i++
                lastValidEnd = i
            } else if (ch == '-') {
                // Only include consecutive hyphens if followed by at least one word char
                // (e.g., `my-var`, `myvar--5`), avoiding swallowing trailing `--` or `-=` operators.
                var j = i
                while (j < len && input[j] == '-') j++
                if (j < len && isWordChar(input[j])) {
                    i = j
                } else {
                    break
                }
            } else {
                break
            }
        }
        return lastValidEnd
    }

    private fun popMode(modes: ArrayDeque<Mode>) {
        if (modes.size > 1) {
            modes.removeLast()
        }
    }

    private fun isAsciiLetter(ch: Char): Boolean = (ch in 'a'..'z') || (ch in 'A'..'Z')

    private fun isWordChar(ch: Char): Boolean = isAsciiLetter(ch) || (ch in '0'..'9') || ch == '_'

    private fun isIdentifierPart(ch: Char): Boolean = isWordChar(ch) || ch == '-'
}
