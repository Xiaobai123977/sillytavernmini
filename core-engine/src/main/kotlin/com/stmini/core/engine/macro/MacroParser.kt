package com.stmini.core.engine.macro

/**
 * How arguments were introduced after a macro identifier.
 */
enum class ArgSeparatorKind {
    NONE,
    DOUBLE_COLON,
    COLON,
    EQUALS,
    WHITESPACE,
}

data class ScopedContentRange(
    val startOffset: Int,
    val endOffset: Int,
    val closingEndOffset: Int,
)

/**
 * Concrete syntax / AST nodes produced by [MacroParser].
 */
sealed interface MacroNode {
    val startOffset: Int
    val endOffset: Int
}

data class PlaintextNode(
    override val startOffset: Int,
    override val endOffset: Int,
    val unescapedText: String? = null,
    val isWhitespace: Boolean = false,
) : MacroNode

data class MacroArgumentNode(
    override val startOffset: Int,
    override val endOffset: Int,
    val parts: List<MacroNode>,
    val hasNestedMacros: Boolean,
    val isEmpty: Boolean = false,
) : MacroNode

data class MacroCallNode(
    override val startOffset: Int,
    override val endOffset: Int,
    val innerStartOffset: Int,
    val innerEndOffset: Int,
    val flags: MacroFlags,
    val name: String,
    val separatorKind: ArgSeparatorKind,
    val arguments: List<MacroArgumentNode>,
    val isComplete: Boolean = true,
    val scopedContent: ScopedContentRange? = null,
    val keepRaw: Boolean = false,
) : MacroNode {
    /**
     * Checks whether this macro node is a closing block tag (`{{/name}}` or `{{///}}` for comments).
     */
    fun isClosingTag(source: String): Boolean {
        if (flags.closingBlock) return true
        if (name == "//" && arguments.isNotEmpty()) {
            val firstArg = arguments.first()
            if (!firstArg.isEmpty && firstArg.startOffset in source.indices) {
                val raw = source.substring(firstArg.startOffset, (firstArg.endOffset + 1).coerceAtMost(source.length))
                if (raw.isNotEmpty() && raw.all { it == '/' }) return true
            }
        }
        return false
    }
}

data class VariableExprNode(
    override val startOffset: Int,
    override val endOffset: Int,
    val flags: MacroFlags,
    val isGlobal: Boolean,
    val varName: String,
    val operator: String?,
    val valueParts: List<MacroNode>,
    val valueStartOffset: Int,
    val valueEndOffset: Int,
    val hasNestedMacros: Boolean,
    val isComplete: Boolean = true,
) : MacroNode

data class MacroDocument(
    val items: List<MacroNode>,
    val errors: List<String> = emptyList(),
)

/**
 * Recursive-descent parser converting [MacroLexer] tokens into a [MacroDocument] AST/CST.
 * Recovers gracefully from incomplete/invalid macro syntax by flattening incomplete outer macros
 * into plaintext while preserving any complete nested macros inside them.
 */
object MacroParser {
    fun parseDocument(input: String): MacroDocument {
        if (input.isEmpty()) return MacroDocument(emptyList())
        val lexed = MacroLexer.tokenize(input)
        val parser = TokenParser(lexed.tokens)
        val items = parser.parseDocumentItems()
        return MacroDocument(items, lexed.errors + parser.errors)
    }

    private class TokenParser(private val tokens: List<MacroToken>) {
        var pos: Int = 0
        val errors: MutableList<String> = mutableListOf()

        fun parseDocumentItems(): List<MacroNode> {
            val items = mutableListOf<MacroNode>()
            while (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok.type == MacroTokenType.MACRO_START) {
                    parseMacroOrFlatten(items)
                } else {
                    items += tokenToPlaintext(tok)
                    pos++
                }
            }
            return items
        }

        private fun parseMacroOrFlatten(out: MutableList<MacroNode>) {
            val startPos = pos
            val startTok = tokens[pos]
            val parsed = tryParseMacro()
            if (parsed != null) {
                out += parsed
                return
            }

            // Recovery: failed to form a complete valid macro starting at startTok.
            // Treat startTok as plaintext and advance past it so subsequent complete macros still parse.
            pos = startPos + 1
            out += PlaintextNode(startTok.startOffset, startTok.endOffset)
        }

        private fun tryParseMacro(): MacroNode? {
            val savedPos = pos
            val startTok = tokens[pos]
            if (startTok.type != MacroTokenType.MACRO_START) return null
            pos++

            // Optional flags before identifier or variable expression
            val flagSymbols = mutableListOf<String>()
            while (pos < tokens.size && tokens[pos].type == MacroTokenType.MACRO_FLAG) {
                flagSymbols += tokens[pos].image
                pos++
            }
            val flags = MacroFlags.parse(flagSymbols)

            if (pos >= tokens.size) {
                pos = savedPos
                return null
            }

            // Branch 1: variable shorthand expression (.var or $var)
            val next = tokens[pos]
            if (next.type == MacroTokenType.VAR_LOCAL_PREFIX || next.type == MacroTokenType.VAR_GLOBAL_PREFIX) {
                val expr = tryParseVariableExpr(startTok, flags)
                if (expr != null) return expr
                pos = savedPos
                return null
            }

            // Branch 2: regular macro (// or identifier)
            if (next.type == MacroTokenType.DOUBLE_SLASH || next.type == MacroTokenType.MACRO_IDENTIFIER) {
                val call = tryParseMacroBody(startTok, flags)
                if (call != null) return call
                pos = savedPos
                return null
            }

            pos = savedPos
            return null
        }

        private fun tryParseVariableExpr(startTok: MacroToken, flags: MacroFlags): VariableExprNode? {
            val prefixTok = tokens[pos++]
            val isGlobal = prefixTok.type == MacroTokenType.VAR_GLOBAL_PREFIX

            if (pos >= tokens.size || tokens[pos].type != MacroTokenType.VAR_IDENTIFIER) {
                return null
            }
            val idTok = tokens[pos++]

            var operator: String? = null
            val valueParts = mutableListOf<MacroNode>()
            var hasNestedMacros = false

            if (pos < tokens.size && tokens[pos].type == MacroTokenType.VAR_OPERATOR) {
                operator = tokens[pos++].image
                if (operator != "++" && operator != "--") {
                    while (pos < tokens.size && tokens[pos].type != MacroTokenType.MACRO_END) {
                        val tok = tokens[pos]
                        if (tok.type == MacroTokenType.MACRO_START) {
                            val nested = tryParseMacro()
                            if (nested != null) {
                                valueParts += nested
                                hasNestedMacros = true
                            } else {
                                valueParts += PlaintextNode(tok.startOffset, tok.endOffset)
                                pos++
                            }
                        } else {
                            valueParts += tokenToPlaintext(tok)
                            pos++
                        }
                    }
                }
            }

            if (pos >= tokens.size || tokens[pos].type != MacroTokenType.MACRO_END) {
                errors += "Unterminated or malformed variable shorthand macro starting at offset ${startTok.startOffset}"
                return null
            }
            val endTok = tokens[pos++]

            val trimmedParts = trimWhitespaceParts(valueParts)
            val valStart = trimmedParts.firstOrNull()?.startOffset ?: -1
            val valEnd = trimmedParts.lastOrNull()?.endOffset ?: -1

            return VariableExprNode(
                startOffset = startTok.startOffset,
                endOffset = endTok.endOffset,
                flags = flags,
                isGlobal = isGlobal,
                varName = idTok.image,
                operator = operator,
                valueParts = trimmedParts,
                valueStartOffset = valStart,
                valueEndOffset = valEnd,
                hasNestedMacros = hasNestedMacros,
                isComplete = true,
            )
        }

        private fun tryParseMacroBody(startTok: MacroToken, flags: MacroFlags): MacroCallNode? {
            val idTok = tokens[pos++]
            val isComment = idTok.type == MacroTokenType.DOUBLE_SLASH
            val name = idTok.image

            val separatorKind: ArgSeparatorKind
            val arguments = mutableListOf<MacroArgumentNode>()

            if (pos < tokens.size && tokens[pos].type == MacroTokenType.MACRO_END) {
                separatorKind = ArgSeparatorKind.NONE
            } else if (isComment) {
                separatorKind = ArgSeparatorKind.WHITESPACE
                val arg = parseSingleArgumentUntilEnd(allowDoubleColon = true)
                if (arg != null && !arg.isEmpty) {
                    arguments += arg
                }
            } else if (pos < tokens.size) {
                when (tokens[pos].type) {
                    MacroTokenType.ARG_DOUBLE_COLON -> {
                        separatorKind = ArgSeparatorKind.DOUBLE_COLON
                        pos++ // consume leading ::
                        arguments += parseDoubleColonArguments()
                    }
                    MacroTokenType.ARG_COLON -> {
                        separatorKind = ArgSeparatorKind.COLON
                        pos++ // consume :
                        val arg = parseSingleArgumentUntilEnd(allowDoubleColon = true)
                        if (arg != null) arguments += arg
                    }
                    MacroTokenType.ARG_EQUALS -> {
                        separatorKind = ArgSeparatorKind.EQUALS
                        pos++ // consume =
                        val arg = parseSingleArgumentUntilEnd(allowDoubleColon = true)
                        if (arg != null) arguments += arg
                    }
                    MacroTokenType.ARG_WHITESPACE_SEP -> {
                        separatorKind = ArgSeparatorKind.WHITESPACE
                        pos++ // consume leading whitespace separator
                        val arg = parseSingleArgumentUntilEnd(allowDoubleColon = true)
                        if (arg != null && !arg.isEmpty) arguments += arg
                    }
                    else -> {
                        // Unexpected token directly after identifier without separator
                        return null
                    }
                }
            } else {
                errors += "Unterminated macro \"$name\" starting at offset ${startTok.startOffset}"
                return null
            }

            if (pos >= tokens.size || tokens[pos].type != MacroTokenType.MACRO_END) {
                errors += "Unterminated macro \"$name\" starting at offset ${startTok.startOffset}"
                return null
            }
            val endTok = tokens[pos++]

            return MacroCallNode(
                startOffset = startTok.startOffset,
                endOffset = endTok.endOffset,
                innerStartOffset = startTok.endOffset + 1,
                innerEndOffset = endTok.startOffset - 1,
                flags = flags,
                name = name,
                separatorKind = separatorKind,
                arguments = arguments,
                isComplete = true,
            )
        }

        private fun parseDoubleColonArguments(): List<MacroArgumentNode> {
            val args = mutableListOf<MacroArgumentNode>()
            while (true) {
                val arg = parseSingleArgumentUntilEnd(allowDoubleColon = false)
                args += arg ?: emptyArgumentAt(pos)
                if (pos < tokens.size && tokens[pos].type == MacroTokenType.ARG_DOUBLE_COLON) {
                    pos++
                } else {
                    break
                }
            }
            return args
        }

        private fun parseSingleArgumentUntilEnd(allowDoubleColon: Boolean): MacroArgumentNode? {
            val rawParts = mutableListOf<MacroNode>()
            var hasNested = false
            val startIndex = pos

            while (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok.type == MacroTokenType.MACRO_END) break
                if (!allowDoubleColon && tok.type == MacroTokenType.ARG_DOUBLE_COLON) break

                if (tok.type == MacroTokenType.MACRO_START) {
                    val nested = tryParseMacro()
                    if (nested != null) {
                        rawParts += nested
                        hasNested = true
                    } else {
                        rawParts += PlaintextNode(tok.startOffset, tok.endOffset)
                        pos++
                    }
                } else {
                    rawParts += tokenToPlaintext(tok)
                    pos++
                }
            }

            val trimmed = trimWhitespaceParts(rawParts)
            if (trimmed.isEmpty()) {
                val anchor = if (startIndex < tokens.size) tokens[startIndex].startOffset else -1
                return MacroArgumentNode(anchor, anchor - 1, emptyList(), hasNestedMacros = false, isEmpty = true)
            }
            return MacroArgumentNode(
                startOffset = trimmed.first().startOffset,
                endOffset = trimmed.last().endOffset,
                parts = trimmed,
                hasNestedMacros = hasNested,
                isEmpty = false,
            )
        }

        private fun emptyArgumentAt(tokenIndex: Int): MacroArgumentNode {
            val anchor = if (tokenIndex < tokens.size) tokens[tokenIndex].startOffset else -1
            return MacroArgumentNode(anchor, anchor - 1, emptyList(), hasNestedMacros = false, isEmpty = true)
        }

        private fun tokenToPlaintext(tok: MacroToken): PlaintextNode = when (tok.type) {
            MacroTokenType.ESCAPED_OPEN_DOUBLE_BRACE -> PlaintextNode(tok.startOffset, tok.endOffset, "{{")
            MacroTokenType.ESCAPED_CLOSE_DOUBLE_BRACE -> PlaintextNode(tok.startOffset, tok.endOffset, "}}")
            MacroTokenType.ESCAPED_BRACE -> PlaintextNode(tok.startOffset, tok.endOffset, tok.image.substring(1))
            MacroTokenType.ESCAPED_DOUBLE_COLON -> PlaintextNode(tok.startOffset, tok.endOffset, "::")
            MacroTokenType.WHITESPACE -> PlaintextNode(tok.startOffset, tok.endOffset, null, isWhitespace = true)
            else -> PlaintextNode(tok.startOffset, tok.endOffset, null)
        }

        private fun trimWhitespaceParts(parts: List<MacroNode>): List<MacroNode> {
            if (parts.isEmpty()) return parts
            var left = 0
            var right = parts.lastIndex
            while (left <= right && isPureWhitespacePlaintext(parts[left])) left++
            while (right >= left && isPureWhitespacePlaintext(parts[right])) right--
            if (left > right) return emptyList()
            return parts.subList(left, right + 1)
        }

        private fun isPureWhitespacePlaintext(node: MacroNode): Boolean =
            node is PlaintextNode && node.isWhitespace
    }
}
