package com.stmini.core.engine.ejs

internal enum class EjsTokenType {
    // Literals & Identifiers
    NUMBER,
    STRING,
    REGEX,
    IDENT,
    NO_SUB_TEMPLATE,
    TEMPLATE_HEAD,
    TEMPLATE_MIDDLE,
    TEMPLATE_TAIL,

    // Keywords
    VAR,
    LET,
    CONST,
    FUNCTION,
    ASYNC,
    AWAIT,
    RETURN,
    IF,
    ELSE,
    FOR,
    OF,
    IN,
    WHILE,
    DO,
    SWITCH,
    CASE,
    DEFAULT,
    BREAK,
    CONTINUE,
    TRY,
    CATCH,
    FINALLY,
    THROW,
    NEW,
    TYPEOF,
    VOID,
    DELETE,
    INSTANCEOF,
    TRUE,
    FALSE,
    NULL,
    UNDEFINED,
    THIS,

    // Punctuators & Operators
    LPAREN,        // (
    RPAREN,        // )
    LBRACKET,      // [
    RBRACKET,      // ]
    LBRACE,        // {
    RBRACE,        // }
    DOT,           // .
    OPTIONAL_CHAIN,// ?.
    SPREAD,        // ...
    COMMA,         // ,
    SEMICOLON,     // ;
    COLON,         // :
    QUESTION,      // ?
    ARROW,         // =>

    PLUS,          // +
    MINUS,         // -
    STAR,          // *
    SLASH,         // /
    PERCENT,       // %
    POWER,         // **
    PLUS_PLUS,     // ++
    MINUS_MINUS,   // --

    ASSIGN,        // =
    PLUS_ASSIGN,   // +=
    MINUS_ASSIGN,  // -=
    STAR_ASSIGN,   // *=
    SLASH_ASSIGN,  // /=
    PERCENT_ASSIGN,// %=
    POWER_ASSIGN,  // **=
    AND_ASSIGN,    // &&=
    OR_ASSIGN,     // ||=
    NULLISH_ASSIGN,// ??=

    EQ,            // ==
    NEQ,           // !=
    STRICT_EQ,     // ===
    STRICT_NEQ,    // !==
    LT,            // <
    LTE,           // <=
    GT,            // >
    GTE,           // >=

    AND,           // &&
    OR,            // ||
    NULLISH,       // ??
    NOT,           // !

    BIT_AND,       // &
    BIT_OR,        // |
    BIT_XOR,       // ^
    BIT_NOT,       // ~
    SHL,           // <<
    SHR,           // >>
    USHR,          // >>>

    EOF,
}

internal data class EjsToken(
    val type: EjsTokenType,
    val lexeme: String,
    val line: Int,
    val column: Int,
    val hadNewlineBefore: Boolean = false,
    val regexFlags: String = "",
)

/**
 * Lexer for the JavaScript subset used inside EJS templates.
 */
internal class EjsScriptLexer(private val source: String) {
    private var pos = 0
    private var line = 1
    private var col = 1
    private val len = source.length
    private var lastTokenType: EjsTokenType? = null
    private val templateBraceDepths = ArrayDeque<Int>()

    fun tokenize(): List<EjsToken> {
        val tokens = mutableListOf<EjsToken>()
        while (true) {
            val hadNewline = skipWhitespaceAndComments()
            if (pos >= len) {
                tokens += EjsToken(EjsTokenType.EOF, "", line, col, hadNewline)
                break
            }
            val startLine = line
            val startCol = col
            val ch = source[pos]

            // Handle closing brace of a template literal `${ ... }`
            if (ch == '}' && templateBraceDepths.isNotEmpty() && templateBraceDepths.last() == 0) {
                templateBraceDepths.removeLast()
                advance()
                val tok = readTemplateChunk(startLine, startCol, isHead = false, hadNewline = hadNewline)
                tokens += tok
                lastTokenType = tok.type
                continue
            }

            val tok = when {
                ch == '\'' || ch == '"' -> readString(startLine, startCol, hadNewline)
                ch == '`' -> {
                    advance()
                    readTemplateChunk(startLine, startCol, isHead = true, hadNewline = hadNewline)
                }
                ch in '0'..'9' || (ch == '.' && peek(1) in '0'..'9') -> readNumber(startLine, startCol, hadNewline)
                isIdentStart(ch) -> readIdentifier(startLine, startCol, hadNewline)
                ch == '/' && canStartRegex() -> readRegex(startLine, startCol, hadNewline)
                else -> readPunctuator(startLine, startCol, hadNewline)
            }

            if (templateBraceDepths.isNotEmpty()) {
                when (tok.type) {
                    EjsTokenType.LBRACE -> templateBraceDepths[templateBraceDepths.lastIndex]++
                    EjsTokenType.RBRACE -> templateBraceDepths[templateBraceDepths.lastIndex]--
                    else -> {}
                }
            }

            tokens += tok
            lastTokenType = tok.type
        }
        return tokens
    }

    private fun skipWhitespaceAndComments(): Boolean {
        var sawNewline = false
        while (pos < len) {
            val ch = source[pos]
            when {
                ch == '\n' -> {
                    sawNewline = true
                    advance()
                }
                ch == '\r' -> {
                    sawNewline = true
                    advance()
                    if (pos < len && source[pos] == '\n') advance()
                }
                ch == ' ' || ch == '\t' || ch == '\u000C' || ch == '\u00A0' || ch == '\uFEFF' -> advance()
                ch == '/' && peek(1) == '/' -> {
                    advance(); advance()
                    while (pos < len && source[pos] != '\n' && source[pos] != '\r') advance()
                }
                ch == '/' && peek(1) == '*' -> {
                    val cLine = line
                    val cCol = col
                    advance(); advance()
                    var closed = false
                    while (pos < len) {
                        if (source[pos] == '\n' || source[pos] == '\r') sawNewline = true
                        if (source[pos] == '*' && peek(1) == '/') {
                            advance(); advance()
                            closed = true
                            break
                        }
                        advance()
                    }
                    if (!closed) {
                        throw EjsSyntaxException("Unterminated block comment", cLine, cCol)
                    }
                }
                else -> return sawNewline
            }
        }
        return sawNewline
    }

    private fun canStartRegex(): Boolean {
        return when (lastTokenType) {
            null,
            EjsTokenType.LPAREN,
            EjsTokenType.LBRACKET,
            EjsTokenType.LBRACE,
            EjsTokenType.COMMA,
            EjsTokenType.SEMICOLON,
            EjsTokenType.COLON,
            EjsTokenType.QUESTION,
            EjsTokenType.ARROW,
            EjsTokenType.ASSIGN,
            EjsTokenType.PLUS_ASSIGN,
            EjsTokenType.MINUS_ASSIGN,
            EjsTokenType.STAR_ASSIGN,
            EjsTokenType.SLASH_ASSIGN,
            EjsTokenType.PERCENT_ASSIGN,
            EjsTokenType.POWER_ASSIGN,
            EjsTokenType.AND_ASSIGN,
            EjsTokenType.OR_ASSIGN,
            EjsTokenType.NULLISH_ASSIGN,
            EjsTokenType.EQ,
            EjsTokenType.NEQ,
            EjsTokenType.STRICT_EQ,
            EjsTokenType.STRICT_NEQ,
            EjsTokenType.LT,
            EjsTokenType.LTE,
            EjsTokenType.GT,
            EjsTokenType.GTE,
            EjsTokenType.AND,
            EjsTokenType.OR,
            EjsTokenType.NULLISH,
            EjsTokenType.NOT,
            EjsTokenType.BIT_AND,
            EjsTokenType.BIT_OR,
            EjsTokenType.BIT_XOR,
            EjsTokenType.BIT_NOT,
            EjsTokenType.SHL,
            EjsTokenType.SHR,
            EjsTokenType.USHR,
            EjsTokenType.PLUS,
            EjsTokenType.MINUS,
            EjsTokenType.STAR,
            EjsTokenType.SLASH,
            EjsTokenType.PERCENT,
            EjsTokenType.POWER,
            EjsTokenType.RETURN,
            EjsTokenType.THROW,
            EjsTokenType.CASE,
            EjsTokenType.TYPEOF,
            EjsTokenType.VOID,
            EjsTokenType.DELETE,
            EjsTokenType.IN,
            EjsTokenType.OF,
            EjsTokenType.INSTANCEOF,
            EjsTokenType.AWAIT,
            EjsTokenType.NEW,
            EjsTokenType.ELSE,
            EjsTokenType.DO,
            EjsTokenType.TEMPLATE_HEAD,
            EjsTokenType.TEMPLATE_MIDDLE,
            -> true
            else -> false
        }
    }

    private fun readRegex(startLine: Int, startCol: Int, hadNewline: Boolean): EjsToken {
        advance() // opening '/'
        val pattern = StringBuilder()
        var inCharClass = false
        var closed = false
        while (pos < len) {
            val ch = source[pos]
            if (ch == '\n' || ch == '\r') {
                throw EjsSyntaxException("Unterminated regular expression literal", startLine, startCol)
            }
            if (ch == '\\') {
                pattern.append(ch)
                advance()
                if (pos < len) {
                    pattern.append(source[pos])
                    advance()
                }
                continue
            }
            if (inCharClass) {
                if (ch == ']') inCharClass = false
                pattern.append(ch)
                advance()
                continue
            }
            if (ch == '[') {
                inCharClass = true
                pattern.append(ch)
                advance()
                continue
            }
            if (ch == '/') {
                advance()
                closed = true
                break
            }
            pattern.append(ch)
            advance()
        }
        if (!closed) {
            throw EjsSyntaxException("Unterminated regular expression literal", startLine, startCol)
        }
        val flags = StringBuilder()
        while (pos < len && source[pos].isLetter()) {
            flags.append(source[pos])
            advance()
        }
        return EjsToken(
            type = EjsTokenType.REGEX,
            lexeme = pattern.toString(),
            line = startLine,
            column = startCol,
            hadNewlineBefore = hadNewline,
            regexFlags = flags.toString(),
        )
    }

    private fun readString(startLine: Int, startCol: Int, hadNewline: Boolean): EjsToken {
        val quote = source[pos]
        advance()
        val out = StringBuilder()
        while (pos < len) {
            val ch = source[pos]
            if (ch == quote) {
                advance()
                return EjsToken(EjsTokenType.STRING, out.toString(), startLine, startCol, hadNewline)
            }
            if (ch == '\n' || ch == '\r') {
                throw EjsSyntaxException("Unterminated string literal", startLine, startCol)
            }
            if (ch == '\\') {
                advance()
                readEscapeSequence(out, startLine, startCol)
            } else {
                out.append(ch)
                advance()
            }
        }
        throw EjsSyntaxException("Unterminated string literal", startLine, startCol)
    }

    private fun readTemplateChunk(
        startLine: Int,
        startCol: Int,
        isHead: Boolean,
        hadNewline: Boolean,
    ): EjsToken {
        val out = StringBuilder()
        while (pos < len) {
            val ch = source[pos]
            if (ch == '`') {
                advance()
                val type = if (isHead) EjsTokenType.NO_SUB_TEMPLATE else EjsTokenType.TEMPLATE_TAIL
                return EjsToken(type, out.toString(), startLine, startCol, hadNewline)
            }
            if (ch == '$' && peek(1) == '{') {
                advance(); advance()
                templateBraceDepths.addLast(0)
                val type = if (isHead) EjsTokenType.TEMPLATE_HEAD else EjsTokenType.TEMPLATE_MIDDLE
                return EjsToken(type, out.toString(), startLine, startCol, hadNewline)
            }
            if (ch == '\\') {
                advance()
                readEscapeSequence(out, startLine, startCol)
            } else if (ch == '\r') {
                out.append('\n')
                advance()
                if (pos < len && source[pos] == '\n') advance()
            } else {
                out.append(ch)
                advance()
            }
        }
        throw EjsSyntaxException("Unterminated template literal", startLine, startCol)
    }

    private fun readEscapeSequence(out: StringBuilder, startLine: Int, startCol: Int) {
        if (pos >= len) throw EjsSyntaxException("Unterminated escape sequence", startLine, startCol)
        when (val esc = source[pos]) {
            'n' -> { out.append('\n'); advance() }
            'r' -> { out.append('\r'); advance() }
            't' -> { out.append('\t'); advance() }
            'b' -> { out.append('\b'); advance() }
            'f' -> { out.append('\u000C'); advance() }
            'v' -> { out.append('\u000B'); advance() }
            '0' -> { out.append('\u0000'); advance() }
            '\\' -> { out.append('\\'); advance() }
            '\'' -> { out.append('\''); advance() }
            '"' -> { out.append('"'); advance() }
            '`' -> { out.append('`'); advance() }
            '$' -> { out.append('$'); advance() }
            '\n' -> advance()
            '\r' -> {
                advance()
                if (pos < len && source[pos] == '\n') advance()
            }
            'x' -> {
                advance()
                if (pos + 2 <= len) {
                    val hex = source.substring(pos, pos + 2).toIntOrNull(16)
                    if (hex != null) {
                        out.append(hex.toChar())
                        advance(); advance()
                        return
                    }
                }
                out.append('x')
            }
            'u' -> {
                advance()
                if (pos < len && source[pos] == '{') {
                    advance()
                    val hexStart = pos
                    while (pos < len && source[pos] != '}') advance()
                    val codePoint = source.substring(hexStart, pos).toIntOrNull(16)
                    if (pos < len && source[pos] == '}') advance()
                    if (codePoint != null) {
                        out.append(String(Character.toChars(codePoint)))
                        return
                    }
                } else if (pos + 4 <= len) {
                    val hex = source.substring(pos, pos + 4).toIntOrNull(16)
                    if (hex != null) {
                        out.append(hex.toChar())
                        repeat(4) { advance() }
                        return
                    }
                }
                out.append('u')
            }
            else -> {
                out.append(esc)
                advance()
            }
        }
    }

    private fun readNumber(startLine: Int, startCol: Int, hadNewline: Boolean): EjsToken {
        val sb = StringBuilder()
        if (source[pos] == '0' && pos + 1 < len) {
            val next = source[pos + 1]
            if (next == 'x' || next == 'X') {
                sb.append("0x")
                advance(); advance()
                while (pos < len && (source[pos].isHexDigit() || source[pos] == '_')) {
                    if (source[pos] != '_') sb.append(source[pos])
                    advance()
                }
                return EjsToken(EjsTokenType.NUMBER, sb.toString(), startLine, startCol, hadNewline)
            }
            if (next == 'b' || next == 'B') {
                sb.append("0b")
                advance(); advance()
                while (pos < len && (source[pos] == '0' || source[pos] == '1' || source[pos] == '_')) {
                    if (source[pos] != '_') sb.append(source[pos])
                    advance()
                }
                return EjsToken(EjsTokenType.NUMBER, sb.toString(), startLine, startCol, hadNewline)
            }
            if (next == 'o' || next == 'O') {
                sb.append("0o")
                advance(); advance()
                while (pos < len && (source[pos] in '0'..'7' || source[pos] == '_')) {
                    if (source[pos] != '_') sb.append(source[pos])
                    advance()
                }
                return EjsToken(EjsTokenType.NUMBER, sb.toString(), startLine, startCol, hadNewline)
            }
        }

        while (pos < len && (source[pos] in '0'..'9' || source[pos] == '_')) {
            if (source[pos] != '_') sb.append(source[pos])
            advance()
        }
        if (pos < len && source[pos] == '.' && peek(1) != '.') {
            sb.append('.')
            advance()
            while (pos < len && (source[pos] in '0'..'9' || source[pos] == '_')) {
                if (source[pos] != '_') sb.append(source[pos])
                advance()
            }
        }
        if (pos < len && (source[pos] == 'e' || source[pos] == 'E')) {
            sb.append('e')
            advance()
            if (pos < len && (source[pos] == '+' || source[pos] == '-')) {
                sb.append(source[pos])
                advance()
            }
            while (pos < len && (source[pos] in '0'..'9' || source[pos] == '_')) {
                if (source[pos] != '_') sb.append(source[pos])
                advance()
            }
        }
        return EjsToken(EjsTokenType.NUMBER, sb.toString(), startLine, startCol, hadNewline)
    }

    private fun readIdentifier(startLine: Int, startCol: Int, hadNewline: Boolean): EjsToken {
        val start = pos
        advance()
        while (pos < len && isIdentPart(source[pos])) advance()
        val lexeme = source.substring(start, pos)
        val type = KEYWORDS[lexeme] ?: EjsTokenType.IDENT
        return EjsToken(type, lexeme, startLine, startCol, hadNewline)
    }

    private fun readPunctuator(startLine: Int, startCol: Int, hadNewline: Boolean): EjsToken {
        fun make(type: EjsTokenType, text: String): EjsToken {
            repeat(text.length) { advance() }
            return EjsToken(type, text, startLine, startCol, hadNewline)
        }

        val ch = source[pos]
        val c1 = peek(1)
        val c2 = peek(2)

        return when (ch) {
            '(' -> make(EjsTokenType.LPAREN, "(")
            ')' -> make(EjsTokenType.RPAREN, ")")
            '[' -> make(EjsTokenType.LBRACKET, "[")
            ']' -> make(EjsTokenType.RBRACKET, "]")
            '{' -> make(EjsTokenType.LBRACE, "{")
            '}' -> make(EjsTokenType.RBRACE, "}")
            ',' -> make(EjsTokenType.COMMA, ",")
            ';' -> make(EjsTokenType.SEMICOLON, ";")
            ':' -> make(EjsTokenType.COLON, ":")
            '~' -> make(EjsTokenType.BIT_NOT, "~")
            '^' -> make(EjsTokenType.BIT_XOR, "^")
            '.' -> if (c1 == '.' && c2 == '.') make(EjsTokenType.SPREAD, "...") else make(EjsTokenType.DOT, ".")
            '?' -> when {
                c1 == '?' && c2 == '=' -> make(EjsTokenType.NULLISH_ASSIGN, "??=")
                c1 == '?' -> make(EjsTokenType.NULLISH, "??")
                c1 == '.' && peek(2) !in '0'..'9' -> make(EjsTokenType.OPTIONAL_CHAIN, "?.")
                else -> make(EjsTokenType.QUESTION, "?")
            }
            '=' -> when {
                c1 == '=' && c2 == '=' -> make(EjsTokenType.STRICT_EQ, "===")
                c1 == '=' -> make(EjsTokenType.EQ, "==")
                c1 == '>' -> make(EjsTokenType.ARROW, "=>")
                else -> make(EjsTokenType.ASSIGN, "=")
            }
            '!' -> when {
                c1 == '=' && c2 == '=' -> make(EjsTokenType.STRICT_NEQ, "!==")
                c1 == '=' -> make(EjsTokenType.NEQ, "!=")
                else -> make(EjsTokenType.NOT, "!")
            }
            '+' -> when (c1) {
                '+' -> make(EjsTokenType.PLUS_PLUS, "++")
                '=' -> make(EjsTokenType.PLUS_ASSIGN, "+=")
                else -> make(EjsTokenType.PLUS, "+")
            }
            '-' -> when (c1) {
                '-' -> make(EjsTokenType.MINUS_MINUS, "--")
                '=' -> make(EjsTokenType.MINUS_ASSIGN, "-=")
                else -> make(EjsTokenType.MINUS, "-")
            }
            '*' -> when {
                c1 == '*' && c2 == '=' -> make(EjsTokenType.POWER_ASSIGN, "**=")
                c1 == '*' -> make(EjsTokenType.POWER, "**")
                c1 == '=' -> make(EjsTokenType.STAR_ASSIGN, "*=")
                else -> make(EjsTokenType.STAR, "*")
            }
            '/' -> when (c1) {
                '=' -> make(EjsTokenType.SLASH_ASSIGN, "/=")
                else -> make(EjsTokenType.SLASH, "/")
            }
            '%' -> when (c1) {
                '=' -> make(EjsTokenType.PERCENT_ASSIGN, "%=")
                else -> make(EjsTokenType.PERCENT, "%")
            }
            '&' -> when {
                c1 == '&' && c2 == '=' -> make(EjsTokenType.AND_ASSIGN, "&&=")
                c1 == '&' -> make(EjsTokenType.AND, "&&")
                else -> make(EjsTokenType.BIT_AND, "&")
            }
            '|' -> when {
                c1 == '|' && c2 == '=' -> make(EjsTokenType.OR_ASSIGN, "||=")
                c1 == '|' -> make(EjsTokenType.OR, "||")
                else -> make(EjsTokenType.BIT_OR, "|")
            }
            '<' -> when (c1) {
                '<' -> make(EjsTokenType.SHL, "<<")
                '=' -> make(EjsTokenType.LTE, "<=")
                else -> make(EjsTokenType.LT, "<")
            }
            '>' -> when {
                c1 == '>' && c2 == '>' -> make(EjsTokenType.USHR, ">>>")
                c1 == '>' -> make(EjsTokenType.SHR, ">>")
                c1 == '=' -> make(EjsTokenType.GTE, ">=")
                else -> make(EjsTokenType.GT, ">")
            }
            else -> throw EjsSyntaxException("Unexpected character '$ch'", startLine, startCol)
        }
    }

    private fun advance() {
        if (pos < len) {
            if (source[pos] == '\n') {
                line++
                col = 1
            } else {
                col++
            }
            pos++
        }
    }

    private fun peek(offset: Int): Char = if (pos + offset < len) source[pos + offset] else '\u0000'

    private fun isIdentStart(ch: Char): Boolean = ch == '$' || ch == '_' || Character.isLetter(ch)

    private fun isIdentPart(ch: Char): Boolean = ch == '$' || ch == '_' || Character.isLetterOrDigit(ch)

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    companion object {
        private val KEYWORDS = mapOf(
            "var" to EjsTokenType.VAR,
            "let" to EjsTokenType.LET,
            "const" to EjsTokenType.CONST,
            "function" to EjsTokenType.FUNCTION,
            "async" to EjsTokenType.ASYNC,
            "await" to EjsTokenType.AWAIT,
            "return" to EjsTokenType.RETURN,
            "if" to EjsTokenType.IF,
            "else" to EjsTokenType.ELSE,
            "for" to EjsTokenType.FOR,
            "of" to EjsTokenType.OF,
            "in" to EjsTokenType.IN,
            "while" to EjsTokenType.WHILE,
            "do" to EjsTokenType.DO,
            "switch" to EjsTokenType.SWITCH,
            "case" to EjsTokenType.CASE,
            "default" to EjsTokenType.DEFAULT,
            "break" to EjsTokenType.BREAK,
            "continue" to EjsTokenType.CONTINUE,
            "try" to EjsTokenType.TRY,
            "catch" to EjsTokenType.CATCH,
            "finally" to EjsTokenType.FINALLY,
            "throw" to EjsTokenType.THROW,
            "new" to EjsTokenType.NEW,
            "typeof" to EjsTokenType.TYPEOF,
            "void" to EjsTokenType.VOID,
            "delete" to EjsTokenType.DELETE,
            "instanceof" to EjsTokenType.INSTANCEOF,
            "true" to EjsTokenType.TRUE,
            "false" to EjsTokenType.FALSE,
            "null" to EjsTokenType.NULL,
            "undefined" to EjsTokenType.UNDEFINED,
            "this" to EjsTokenType.THIS,
        )
    }
}
