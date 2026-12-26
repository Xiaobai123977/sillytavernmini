package com.stmini.core.engine.macro

/**
 * Evaluates a parsed [MacroDocument] AST/CST, handling scoped macro pairing,
 * nested macros, delayed argument resolution, variable shorthand operators (with lazy fallback),
 * and recursion depth limits (`MAX_NESTING = 64`).
 */
internal class MacroWalker(
    private val registry: MacroRegistry,
    private val resolveMacro: (MacroCallInvocation, depth: Int) -> String,
    private val trimContent: (content: String, trimIndent: Boolean) -> String,
    private val maxNesting: Int = MacroEngine.MAX_NESTING,
) {
    internal data class MacroCallInvocation(
        val name: String,
        val args: List<String>,
        val flags: MacroFlags,
        val isScoped: Boolean,
        val rawInner: String,
        val rawWithBraces: String,
        val rawArgs: List<String>,
        val range: IntRange,
        val globalOffset: Int,
        val env: MacroEnv,
        val resolveSubText: (text: String, offsetDelta: Int) -> String,
    )

    fun evaluateDocument(
        text: String,
        doc: MacroDocument,
        contextOffset: Int,
        env: MacroEnv,
        depth: Int,
    ): String {
        if (depth > maxNesting) return text
        val items = processScopedMacros(doc.items, text, env)
        if (items.isEmpty()) return text

        val out = StringBuilder(text.length)
        var cursor = 0

        for (item in items) {
            if (item.startOffset > cursor) {
                out.append(text, cursor, item.startOffset)
            }
            when (item) {
                is PlaintextNode -> {
                    out.append(item.unescapedText ?: text.substring(item.startOffset, item.endOffset + 1))
                    cursor = item.endOffset + 1
                }
                is VariableExprNode -> {
                    out.append(evaluateVariableExpr(item, text, contextOffset, env, depth))
                    cursor = item.endOffset + 1
                }
                is MacroCallNode -> {
                    if (item.keepRaw) {
                        out.append(text, item.startOffset, item.endOffset + 1)
                        cursor = item.endOffset + 1
                    } else {
                        out.append(evaluateMacroNode(item, text, contextOffset, env, depth))
                        cursor = if (item.scopedContent != null && item.scopedContent.closingEndOffset > item.endOffset) {
                            item.scopedContent.closingEndOffset + 1
                        } else {
                            item.endOffset + 1
                        }
                    }
                }
                is MacroArgumentNode -> {
                    out.append(text, item.startOffset, item.endOffset + 1)
                    cursor = item.endOffset + 1
                }
            }
        }

        if (cursor < text.length) {
            out.append(text, cursor, text.length)
        }
        return out.toString()
    }

    fun evaluateRawContent(
        rawContent: String,
        newContextOffset: Int,
        env: MacroEnv,
        depth: Int,
    ): String {
        if (rawContent.isEmpty() || depth > maxNesting) return rawContent
        val doc = MacroParser.parseDocument(rawContent)
        return evaluateDocument(rawContent, doc, newContextOffset, env, depth)
    }

    private fun evaluateMacroNode(
        node: MacroCallNode,
        text: String,
        contextOffset: Int,
        env: MacroEnv,
        depth: Int,
    ): String {
        val macroDef = resolveMacroDefinition(node.name, env)
        val delayArgResolution = macroDef?.delayArgResolution == true

        val args = mutableListOf<String>()
        val rawArgs = mutableListOf<String>()
        val evaluatedArgRanges = mutableListOf<Pair<IntRange, String>>()

        for (argNode in node.arguments) {
            if (argNode.isEmpty) {
                rawArgs += ""
                args += ""
                continue
            }
            val rawArgText = text.substring(argNode.startOffset, argNode.endOffset + 1)
            rawArgs += rawArgText
            val argValue = if (delayArgResolution) {
                unescapeArgSeparatorsOnly(argNode, text)
            } else {
                evaluateArgumentNode(argNode, text, contextOffset, env, depth + 1)
            }
            args += argValue
            evaluatedArgRanges += (argNode.startOffset..argNode.endOffset) to argValue
        }

        val scoped = node.scopedContent
        if (scoped != null) {
            if (scoped.startOffset > scoped.endOffset) {
                rawArgs += ""
                args += ""
            } else {
                val rawScoped = text.substring(scoped.startOffset, scoped.endOffset + 1)
                rawArgs += rawScoped
                val scopedValue = if (delayArgResolution) {
                    rawScoped
                } else {
                    val evaluated = evaluateRawContent(rawScoped, contextOffset + scoped.startOffset, env, depth + 1)
                    if (node.flags.preserveWhitespace) evaluated else trimContent(evaluated, true)
                }
                args += scopedValue
            }
        }

        // Rebuild rawInner (between opening {{ and }}) with evaluated arguments
        val rawInner = buildString {
            if (node.innerStartOffset <= node.innerEndOffset) {
                var cursor = node.innerStartOffset
                for ((argRange, argVal) in evaluatedArgRanges.sortedBy { it.first.first }) {
                    if (argRange.first > cursor && argRange.first <= node.innerEndOffset + 1) {
                        append(text, cursor, argRange.first)
                    }
                    if (argRange.last <= node.innerEndOffset) {
                        append(argVal)
                        cursor = argRange.last + 1
                    }
                }
                if (cursor <= node.innerEndOffset) {
                    append(text, cursor, node.innerEndOffset + 1)
                }
            }
        }

        val globalOffset = contextOffset + node.startOffset
        val baseResolveOffset = scoped?.let { contextOffset + it.startOffset } ?: globalOffset
        val invocation = MacroCallInvocation(
            name = node.name,
            args = args,
            flags = node.flags,
            isScoped = scoped != null,
            rawInner = rawInner,
            rawWithBraces = text.substring(node.startOffset, node.endOffset + 1),
            rawArgs = rawArgs,
            range = node.startOffset..node.endOffset,
            globalOffset = globalOffset,
            env = env,
            resolveSubText = { subText, offsetDelta ->
                evaluateRawContent(subText, baseResolveOffset + offsetDelta, env, depth + 1)
            },
        )

        return resolveMacro(invocation, depth + 1)
    }

    private fun evaluateArgumentNode(
        argNode: MacroArgumentNode,
        text: String,
        contextOffset: Int,
        env: MacroEnv,
        depth: Int,
    ): String {
        if (argNode.isEmpty) return ""
        if (!argNode.hasNestedMacros) {
            return renderPlainParts(argNode.parts, text)
        }
        // Re-parse the argument slice so scoped macros nested inside arguments (e.g. {{setvar::x::{{reverse}}hi{{/reverse}}}}) work.
        val unescapedArg = unescapeTopLevelDoubleColonsInSlice(argNode, text)
        return evaluateRawContent(unescapedArg, contextOffset + argNode.startOffset, env, depth)
    }

    private fun renderPlainParts(parts: List<MacroNode>, text: String): String {
        val out = StringBuilder()
        for (part in parts) {
            if (part is PlaintextNode && part.unescapedText != null) {
                out.append(part.unescapedText)
            } else {
                out.append(text, part.startOffset, part.endOffset + 1)
            }
        }
        return out.toString()
    }

    private fun unescapeArgSeparatorsOnly(argNode: MacroArgumentNode, text: String): String {
        val out = StringBuilder()
        for (part in argNode.parts) {
            if (part is PlaintextNode && part.unescapedText == "::") {
                out.append("::")
            } else {
                out.append(text, part.startOffset, part.endOffset + 1)
            }
        }
        return out.toString()
    }

    private fun unescapeTopLevelDoubleColonsInSlice(argNode: MacroArgumentNode, text: String): String {
        var hasEscapedSeparator = false
        for (part in argNode.parts) {
            if (part is PlaintextNode && part.unescapedText == "::") {
                hasEscapedSeparator = true
                break
            }
        }
        if (!hasEscapedSeparator) return text.substring(argNode.startOffset, argNode.endOffset + 1)
        return unescapeArgSeparatorsOnly(argNode, text)
    }

    private fun evaluateVariableExpr(
        node: VariableExprNode,
        text: String,
        contextOffset: Int,
        env: MacroEnv,
        depth: Int,
    ): String {
        val store = if (node.isGlobal) env.globalVariables else env.localVariables
        val varName = node.varName

        var cachedValue: String? = null
        var valueResolved = false
        fun lazyValue(): String {
            if (!valueResolved) {
                cachedValue = evaluateVariableValue(node, text, contextOffset, env, depth + 1)
                valueResolved = true
            }
            return cachedValue.orEmpty()
        }

        fun isFalsy(value: String): Boolean = value.isEmpty() || MacroRegistry.isFalseBoolean(value)

        return when (node.operator) {
            null -> MacroVariables.get(store, varName)
            "++" -> MacroVariables.increment(store, varName)
            "--" -> MacroVariables.decrement(store, varName)
            "=" -> {
                MacroVariables.set(store, varName, lazyValue())
                ""
            }
            "+=" -> {
                MacroVariables.add(store, varName, lazyValue())
                ""
            }
            "-=" -> {
                MacroVariables.subtract(store, varName, lazyValue())
                ""
            }
            "||" -> {
                val current = MacroVariables.get(store, varName)
                if (isFalsy(current)) lazyValue() else current
            }
            "??" -> {
                if (MacroVariables.has(store, varName)) MacroVariables.get(store, varName) else lazyValue()
            }
            "||=" -> {
                val current = MacroVariables.get(store, varName)
                if (isFalsy(current)) {
                    val v = lazyValue()
                    MacroVariables.set(store, varName, v)
                    v
                } else {
                    current
                }
            }
            "??=" -> {
                if (!MacroVariables.has(store, varName)) {
                    val v = lazyValue()
                    MacroVariables.set(store, varName, v)
                    v
                } else {
                    MacroVariables.get(store, varName)
                }
            }
            "==" -> (MacroVariables.get(store, varName) == lazyValue()).toString()
            "!=" -> (MacroVariables.get(store, varName) != lazyValue()).toString()
            ">" -> compareNumbers(MacroVariables.get(store, varName), lazyValue()) { a, b -> a > b }
            ">=" -> compareNumbers(MacroVariables.get(store, varName), lazyValue()) { a, b -> a >= b }
            "<" -> compareNumbers(MacroVariables.get(store, varName), lazyValue()) { a, b -> a < b }
            "<=" -> compareNumbers(MacroVariables.get(store, varName), lazyValue()) { a, b -> a <= b }
            else -> ""
        }
    }

    private fun evaluateVariableValue(
        node: VariableExprNode,
        text: String,
        contextOffset: Int,
        env: MacroEnv,
        depth: Int,
    ): String {
        if (node.valueParts.isEmpty() || node.valueStartOffset < 0 || node.valueEndOffset < node.valueStartOffset) {
            return ""
        }
        if (!node.hasNestedMacros) {
            return renderPlainParts(node.valueParts, text).trim()
        }
        val rawValue = text.substring(node.valueStartOffset, node.valueEndOffset + 1)
        return evaluateRawContent(rawValue, contextOffset + node.valueStartOffset, env, depth).trim()
    }

    private fun compareNumbers(left: String, right: String, cmp: (Double, Double) -> Boolean): String {
        val a = left.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: return "false"
        val b = right.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: return "false"
        return cmp(a, b).toString()
    }

    // =========================================================================
    // Scoped Macro Pairing (opening tag + content + closing tag)
    // =========================================================================

    private data class MacroItemInfo(
        val itemIndex: Int,
        val node: MacroCallNode,
        val name: String,
        val isClosing: Boolean,
        var matched: Boolean = false,
    )

    private fun processScopedMacros(items: List<MacroNode>, text: String, env: MacroEnv): List<MacroNode> {
        val mutableItems = items.toMutableList()
        val macroInfos = mutableListOf<MacroItemInfo>()

        for (i in mutableItems.indices) {
            val node = mutableItems[i]
            if (node is MacroCallNode) {
                macroInfos += MacroItemInfo(
                    itemIndex = i,
                    node = node,
                    name = node.name,
                    isClosing = node.isClosingTag(text),
                )
            }
        }
        if (macroInfos.isEmpty()) return mutableItems

        val pairs = mutableListOf<Pair<Int, Int>>() // (openItemIdx, closeItemIdx)
        val insideScope = mutableSetOf<Int>()

        for (i in macroInfos.indices) {
            val openInfo = macroInfos[i]
            if (openInfo.isClosing || openInfo.matched || openInfo.itemIndex in insideScope) continue

            val closingInfoIdx = findMatchingClosingMacro(macroInfos, i, env)
            if (closingInfoIdx == -1) continue

            val closeInfo = macroInfos[closingInfoIdx]
            if (!canAcceptScopedContent(openInfo.node, env)) {
                mutableItems[openInfo.itemIndex] = openInfo.node.copy(keepRaw = true)
                mutableItems[closeInfo.itemIndex] = closeInfo.node.copy(keepRaw = true)
                openInfo.matched = true
                closeInfo.matched = true
                continue
            }

            openInfo.matched = true
            closeInfo.matched = true
            pairs += openInfo.itemIndex to closeInfo.itemIndex
            for (k in (openInfo.itemIndex + 1) until closeInfo.itemIndex) {
                insideScope += k
            }
        }

        // Unmatched closing tags stay raw
        for (info in macroInfos) {
            if (info.isClosing && !info.matched) {
                mutableItems[info.itemIndex] = info.node.copy(keepRaw = true)
            }
        }

        if (pairs.isEmpty()) return mutableItems

        val indicesToRemove = mutableSetOf<Int>()
        for ((openIdx, closeIdx) in pairs) {
            val openNode = mutableItems[openIdx] as MacroCallNode
            val closeNode = mutableItems[closeIdx] as MacroCallNode
            mutableItems[openIdx] = openNode.copy(
                scopedContent = ScopedContentRange(
                    startOffset = openNode.endOffset + 1,
                    endOffset = closeNode.startOffset - 1,
                    closingEndOffset = closeNode.endOffset,
                ),
            )
            for (k in (openIdx + 1)..closeIdx) {
                indicesToRemove += k
            }
        }

        return mutableItems.filterIndexed { idx, _ -> idx !in indicesToRemove }
    }

    private fun findMatchingClosingMacro(
        macroInfos: List<MacroItemInfo>,
        openingIdx: Int,
        env: MacroEnv,
    ): Int {
        val targetName = macroInfos[openingIdx].name
        var depth = 1
        for (i in (openingIdx + 1) until macroInfos.size) {
            val info = macroInfos[i]
            if (!info.name.equals(targetName, ignoreCase = true)) continue
            if (info.matched) continue
            if (info.isClosing) {
                depth--
                if (depth == 0) return i
            } else if (canAcceptScopedContent(info.node, env)) {
                depth++
            }
        }
        return -1
    }

    private fun canAcceptScopedContent(node: MacroCallNode, env: MacroEnv): Boolean {
        val def = resolveMacroDefinition(node.name, env) ?: return false
        if (def.list != null) return false
        val newArgCount = node.arguments.size + 1
        return newArgCount in def.minArgs..def.maxArgs
    }

    private fun resolveMacroDefinition(name: String, env: MacroEnv): MacroDefinition? {
        val dynamic = env.dynamicMacros[name.lowercase()]
        if (dynamic != null) {
            return when (dynamic) {
                is MacroDynamicValue.Definition -> dynamic.definition
                is MacroDynamicValue.Text -> MacroDefinition(name = name, handler = { dynamic.value })
                is MacroDynamicValue.Handler -> MacroDefinition(name = name, handler = dynamic.handler)
            }
        }
        return registry.getPrimaryMacro(name)
    }
}
