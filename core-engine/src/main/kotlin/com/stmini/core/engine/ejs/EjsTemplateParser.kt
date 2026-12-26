package com.stmini.core.engine.ejs

/**
 * Configuration options for compiling and evaluating EJS templates.
 */
data class EjsOptions(
    val openDelimiter: String = "<",
    val closeDelimiter: String = ">",
    val delimiter: String = "%",
    /**
     * ST-Prompt-Template intentionally leaves `<%= ... %>` unescaped by default so XML prompt tags
     * like `<status>...</status>` are not mangled into `&lt;status&gt;`. Set to `true` for standard
     * HTML-escaping EJS semantics, or provide a custom [escaper].
     */
    val escapeHtml: Boolean = false,
    val escaper: ((String) -> String)? = null,
    val rmWhitespace: Boolean = false,
    val outputFunctionName: String = "print",
    val filename: String = "ejs",
    val maxSteps: Int = 100_000,
    val maxCallDepth: Int = 64,
    val maxOutputLength: Int = 1_000_000,
) {
    fun resolveEscaper(): (String) -> String =
        escaper ?: if (escapeHtml) EjsValues::escapeHtml else { s -> s }
}

/**
 * Compiled representation of an EJS template ready for repeated execution.
 */
data class EjsCompiledTemplate(
    val template: String,
    val generatedJs: String,
    val program: EjsProgram,
    val jsLineToTemplateLine: IntArray,
    val options: EjsOptions,
) {
    fun mapTemplateLine(jsLine: Int?): Int? {
        if (jsLine == null || jsLine < 1) return jsLine
        if (jsLineToTemplateLine.isEmpty()) return jsLine
        val idx = (jsLine - 1).coerceIn(0, jsLineToTemplateLine.lastIndex)
        return jsLineToTemplateLine[idx]
    }
}

/**
 * Parses EJS templates into a combined JS AST with source line mapping and full tag/whitespace support:
 * `<% ... %>`, `<%= ... %>`, `<%- ... %>`, `<%# ... %>`, `<%_ ... _%>`, `<% ... -%>`, `<%%`, `%%>`.
 */
object EjsTemplateParser {
    private enum class TagMode { EVAL, ESCAPED, RAW, COMMENT, LITERAL }

    private val LEADING_NEWLINE_REGEX = Regex("""^(?:\r\n|\r|\n)""")
    private val MULTIPLE_NEWLINES_REGEX = Regex("""[\r\n]+""")
    private val LINE_EDGE_WHITESPACE_REGEX = Regex("""(?m)^[ \t]+|[ \t]+$""")
    private val TRAILING_SEMI_REGEX = Regex(""";\s*$""")

    fun hasTemplateTags(content: String, options: EjsOptions = EjsOptions()): Boolean =
        content.contains(options.openDelimiter + options.delimiter)

    fun parse(template: String, options: EjsOptions = EjsOptions()): EjsCompiledTemplate {
        val compiled = compileToJs(template, options)
        return try {
            val tokens = EjsScriptLexer(compiled.generatedJs).tokenize()
            val program = EjsScriptParser(tokens).parseProgram()
            EjsCompiledTemplate(
                template = template,
                generatedJs = compiled.generatedJs,
                program = program,
                jsLineToTemplateLine = compiled.lineMap,
                options = options,
            )
        } catch (e: EjsSyntaxException) {
            val tplLine = compiled.mapLine(e.line)
            val snippet = tplLine?.let { EjsValues.formatSnippet(template, it, e.column ?: 1) }
            throw EjsSyntaxException(
                message = "${options.filename}: ${e.rawMessage}",
                line = tplLine,
                column = e.column,
                snippet = snippet,
                cause = e,
            )
        }
    }

    internal data class GeneratedScript(
        val generatedJs: String,
        val lineMap: IntArray,
    ) {
        fun mapLine(jsLine: Int?): Int? {
            if (jsLine == null || jsLine < 1 || lineMap.isEmpty()) return jsLine
            return lineMap[(jsLine - 1).coerceIn(0, lineMap.lastIndex)]
        }
    }

    internal fun compileToJs(template: String, options: EjsOptions = EjsOptions()): GeneratedScript {
        val o = options.openDelimiter
        val d = options.delimiter
        val c = options.closeDelimiter
        require(o.isNotEmpty() && d.isNotEmpty() && c.isNotEmpty()) {
            "EJS delimiters must not be empty"
        }

        var working = template
        if (options.rmWhitespace) {
            working = MULTIPLE_NEWLINES_REGEX.replace(working, "\n")
            working = LINE_EDGE_WHITESPACE_REGEX.replace(working, "")
        }

        val slurpOpen = Regex("""[ \t]*""" + Regex.escape(o + d + "_"))
        val slurpClose = Regex(Regex.escape("_" + d + c) + """[ \t]*""")
        working = slurpOpen.replace(working) { o + d + "_" }
        working = slurpClose.replace(working) { "_" + d + c }

        val rawTokens = tokenizeTemplateText(working, o, d, c)
        val processed = groupNestedTags(rawTokens, o, d, c, template)

        val jsBuilder = StringBuilder(working.length + 128)
        val lineMap = mutableListOf<Int>()
        var currentTemplateLine = 1
        var mode: TagMode? = null
        var truncate = false

        fun emitJs(code: String, startTplLine: Int) {
            if (code.isEmpty()) return
            val parts = code.split('\n')
            for (idx in parts.indices) {
                jsBuilder.append(parts[idx])
                if (idx < parts.lastIndex) {
                    jsBuilder.append('\n')
                    lineMap += (startTplLine + idx)
                }
            }
        }

        fun emitJsLine(code: String, tplLine: Int) {
            jsBuilder.append(code).append('\n')
            lineMap += tplLine
        }

        fun addOutput(rawText: String, tplLine: Int) {
            var text = rawText
            if (truncate) {
                text = LEADING_NEWLINE_REGEX.replaceFirst(text, "")
                truncate = false
            }
            if (text.isEmpty()) return
            emitJsLine("__append(${quoteJsString(text)});", tplLine)
        }

        val openEval = o + d
        val openSlurp = o + d + "_"
        val openEscaped = o + d + "="
        val openRaw = o + d + "-"
        val openComment = o + d + "#"
        val openLiteral = o + d + d
        val closeLiteral = d + d + c
        val closePlain = d + c
        val closeDash = "-" + d + c
        val closeSlurp = "_" + d + c

        for (token in processed) {
            val tokenLine = currentTemplateLine
            val newlines = countNewlines(token)

            when (token) {
                openEval, openSlurp -> mode = TagMode.EVAL
                openEscaped -> mode = TagMode.ESCAPED
                openRaw -> mode = TagMode.RAW
                openComment -> mode = TagMode.COMMENT
                openLiteral -> {
                    mode = TagMode.LITERAL
                    addOutput(openEval, tokenLine)
                }
                closeLiteral -> {
                    mode = TagMode.LITERAL
                    addOutput(closePlain, tokenLine)
                }
                closePlain, closeDash, closeSlurp -> {
                    if (mode == TagMode.LITERAL) {
                        addOutput(token, tokenLine)
                    }
                    mode = null
                    truncate = token == closeDash || token == closeSlurp
                }
                else -> {
                    when (mode) {
                        null -> addOutput(token, tokenLine)
                        TagMode.LITERAL -> addOutput(token, tokenLine)
                        TagMode.COMMENT -> Unit
                        TagMode.EVAL -> {
                            var code = token
                            if (code.lastIndexOf("//") > code.lastIndexOf('\n')) {
                                code += "\n"
                            }
                            emitJs(code, tokenLine)
                            jsBuilder.append('\n')
                            lineMap += (tokenLine + newlines)
                        }
                        TagMode.ESCAPED -> {
                            var expr = TRAILING_SEMI_REGEX.replaceFirst(token.trim(), "")
                            if (expr.lastIndexOf("//") > expr.lastIndexOf('\n')) {
                                expr += "\n"
                            }
                            if (expr.isNotBlank()) {
                                jsBuilder.append("__append(__escape(")
                                emitJs(expr, tokenLine)
                                jsBuilder.append("));\n")
                                lineMap += (tokenLine + newlines)
                            }
                        }
                        TagMode.RAW -> {
                            var expr = TRAILING_SEMI_REGEX.replaceFirst(token.trim(), "")
                            if (expr.lastIndexOf("//") > expr.lastIndexOf('\n')) {
                                expr += "\n"
                            }
                            if (expr.isNotBlank()) {
                                jsBuilder.append("__append(")
                                emitJs(expr, tokenLine)
                                jsBuilder.append(");\n")
                                lineMap += (tokenLine + newlines)
                            }
                        }
                    }
                }
            }
            currentTemplateLine += newlines
        }

        return GeneratedScript(jsBuilder.toString(), lineMap.toIntArray())
    }

    private fun tokenizeTemplateText(text: String, o: String, d: String, c: String): List<String> {
        val pattern = Regex(
            listOf(
                Regex.escape(o + d + d),
                Regex.escape(d + d + c),
                Regex.escape(o + d + "_"),
                Regex.escape(o + d + "="),
                Regex.escape(o + d + "-"),
                Regex.escape(o + d + "#"),
                Regex.escape(o + d),
                Regex.escape("-" + d + c),
                Regex.escape("_" + d + c),
                Regex.escape(d + c),
            ).joinToString("|"),
        )
        val result = mutableListOf<String>()
        var cursor = 0
        for (match in pattern.findAll(text)) {
            if (match.range.first > cursor) {
                result += text.substring(cursor, match.range.first)
            }
            result += match.value
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            result += text.substring(cursor)
        }
        return result
    }

    private fun groupNestedTags(
        allTokens: List<String>,
        o: String,
        d: String,
        c: String,
        originalTemplate: String,
    ): List<String> {
        val openPrefix = o + d
        val openLiteral = o + d + d
        val closeSuffix = d + c
        val closeLiteral = d + d + c

        val processed = mutableListOf<String>()
        var i = 0
        var lineCounter = 1
        while (i < allTokens.size) {
            val token = allTokens[i]
            if (token.startsWith(openPrefix) && token != openLiteral) {
                val startLine = lineCounter
                var nestingLevel = 1
                val contentBuffer = StringBuilder()
                var j = i + 1
                var matched = false
                while (j < allTokens.size) {
                    val inner = allTokens[j]
                    if (inner.startsWith(openPrefix) && inner != openLiteral) {
                        nestingLevel++
                    } else if (inner.endsWith(closeSuffix) && inner != closeLiteral) {
                        nestingLevel--
                        if (nestingLevel == 0) {
                            processed += token
                            processed += contentBuffer.toString()
                            processed += inner
                            lineCounter += countNewlines(token) + countNewlines(contentBuffer.toString()) + countNewlines(inner)
                            i = j
                            matched = true
                            break
                        }
                    }
                    contentBuffer.append(inner)
                    j++
                }
                if (!matched) {
                    val snippet = EjsValues.formatSnippet(originalTemplate, startLine, 1)
                    throw EjsSyntaxException(
                        message = "Could not find matching close tag for \"$token\"",
                        line = startLine,
                        column = 1,
                        snippet = snippet,
                    )
                }
            } else {
                processed += token
                lineCounter += countNewlines(token)
            }
            i++
        }
        return processed
    }

    private fun countNewlines(s: String): Int {
        var count = 0
        for (ch in s) if (ch == '\n') count++
        return count
    }

    private fun quoteJsString(text: String): String {
        val out = StringBuilder(text.length + 2)
        out.append('"')
        for (ch in text) {
            when (ch) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> out.append(ch)
            }
        }
        out.append('"')
        return out.toString()
    }
}
