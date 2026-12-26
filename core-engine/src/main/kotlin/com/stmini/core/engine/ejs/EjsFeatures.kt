package com.stmini.core.engine.ejs

import com.stmini.core.engine.regex.JsRegexTranslator
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import kotlin.random.Random

/**
 * Simple prompt message representation used by the `@INJECT` feature pipeline.
 */
data class EjsPromptMessage(
    val role: String,
    val content: String,
    val identifier: String = "",
)

/**
 * Result of running [EjsFeatures.handleInitialVariables].
 */
data class EjsInitialVariablesResult(
    val mergedVariables: EjsValue.Obj,
    val processedEntryUids: List<String>,
    val errors: List<String> = emptyList(),
)

/**
 * Result of running [EjsFeatures.handleInjectPrompt].
 */
data class EjsInjectPromptResult(
    val messages: List<EjsPromptMessage>,
    val injectedCount: Int,
    val outlets: Map<String, List<String>>,
    val warnings: List<String> = emptyList(),
)

/**
 * Parsed ST-Prompt-Template decorators extracted from a [WorldInfoEntry].
 */
data class EjsParsedEntryDecorators(
    val decorators: List<String>,
    val arguments: Map<String, String>,
    val cleanContent: String,
) {
    fun has(name: String): Boolean = name.lowercase() in decorators
    fun argument(name: String): String? = arguments[name.lowercase()]

    fun isSpecialEntry(entry: WorldInfoEntry): Boolean {
        if (has("@@initial_variables") ||
            entry.comment.contains("[InitialVariables]") ||
            entry.comment.contains("@INJECT") ||
            has("@@inject")
        ) return true
        if (has("@@only_preload")) return true
        if (entry.comment.contains("[GENERATE:") ||
            entry.comment.contains("[RENDER:") ||
            has("@@generate_after") ||
            has("@@generate_before") ||
            has("@@render_after") ||
            has("@@render_before")
        ) return true
        return false
    }

    fun isEnabled(entry: WorldInfoEntry, invertEnabled: Boolean = false): Boolean {
        if (has("@@always_enabled")) return true
        if (invertEnabled && isSpecialEntry(entry)) return entry.disabled
        return !entry.disabled
    }
}

/**
 * Core ST-Prompt-Template feature pipelines:
 * 1. `@@initial_variables` / `[InitialVariables]` initial variable loading (JSON + YAML).
 * 2. `@INJECT` / `@@inject` World Info entry prompt injection (`pos`, `target`, `regex`, `outlet`).
 */
object EjsFeatures {
    private val ROLE_ATTR_REGEX = Regex("""role=(\w+)""")
    private val POS_ATTR_REGEX = Regex("""pos=(-?\d+)""")
    private val TARGET_ATTR_REGEX = Regex("""target=(\w+)""")
    private val INDEX_ATTR_REGEX = Regex("""index=(-?\d+)""")
    private val AT_ATTR_REGEX = Regex("""at=(before|after)""")
    private val REGEX_ATTR_REGEX = Regex("""regex=(?:"([^"]*)"|'([^']*)'|(\S+))""")
    private val OUTLET_ATTR_REGEX = Regex("""outlet=([^\s]+)""")

    private val KNOWN_EJS_DECORATORS = setOf(
        "@@activate",
        "@@dont_activate",
        "@@message_formatting",
        "@@generate_before",
        "@@generate_after",
        "@@render_before",
        "@@render_after",
        "@@dont_preload",
        "@@initial_variables",
        "@@always_enabled",
        "@@only_preload",
        "@@preload",
        "@@iframe",
        "@@preprocessing",
        "@@if",
        "@@private",
        "@@inject",
    )

    /**
     * Extracts ST-Prompt-Template decorators from both [WorldInfoEntry.decorators] (including
     * `unknownDecorators` preserved by `WorldInfoDecoratorParser`) and any raw leading `@@` lines
     * still present on [WorldInfoEntry.content].
     */
    fun parseDecorators(entry: WorldInfoEntry): EjsParsedEntryDecorators {
        val names = LinkedHashSet<String>()
        val args = LinkedHashMap<String, String>()

        fun recordLine(rawLine: String) {
            val trimmed = rawLine.trim()
            if (!trimmed.startsWith("@@")) return
            val spaceIdx = trimmed.indexOfFirst { it == ' ' || it == '\t' }
            val name = (if (spaceIdx == -1) trimmed else trimmed.substring(0, spaceIdx)).lowercase()
            val arg = if (spaceIdx == -1) "" else trimmed.substring(spaceIdx + 1).trim()
            names += name
            if (arg.isNotEmpty() && name !in args) {
                args[name] = arg
            }
        }

        // Collect already-parsed decorators from core-engine's WorldInfoDecoratorParser
        for (line in entry.decorators.appliedDecorators) recordLine(line)
        for (line in entry.decorators.unknownDecorators) recordLine(line)

        // Also scan any raw leading `@@` lines in content (for entries built directly without WorldInfoParser)
        var cleanContent = entry.content
        if (cleanContent.trimStart().startsWith("@@")) {
            val lines = cleanContent.split('\n')
            var i = 0
            while (i < lines.size && lines[i].trimEnd('\r').isBlank()) i++
            var fallbacked = false
            while (i < lines.size) {
                val line = lines[i].trimEnd('\r')
                if (!line.startsWith("@@")) break
                val isEscaped = line.startsWith("@@@")
                if (isEscaped && !fallbacked) {
                    i++
                    continue
                }
                val candidate = if (isEscaped) line.substring(1) else line
                val spaceIdx = candidate.indexOfFirst { it == ' ' || it == '\t' }
                val base = (if (spaceIdx == -1) candidate else candidate.substring(0, spaceIdx)).lowercase()
                if (base in KNOWN_EJS_DECORATORS) {
                    recordLine(candidate)
                    fallbacked = false
                } else {
                    fallbacked = true
                }
                i++
            }
            while (i < lines.size && lines[i].trimEnd('\r').isEmpty()) i++
            cleanContent = if (i >= lines.size) "" else lines.subList(i, lines.size).joinToString("\n")
        }

        return EjsParsedEntryDecorators(
            decorators = names.toList(),
            arguments = args,
            cleanContent = cleanContent,
        )
    }

    /**
     * Implements ST-Prompt-Template's `handleInitialVariables`:
     * finds enabled World Info entries marked with `@@initial_variables` or `[InitialVariables]`,
     * evaluates macros + regex + EJS templates in order, parses JSON or YAML, and merges into
     * `context.variables.initial`.
     */
    fun handleInitialVariables(
        context: EjsEvaluationContext,
        entries: List<WorldInfoEntry>? = null,
        engine: EjsTemplateEngine = EjsTemplateEngine(),
        options: EjsOptions = EjsOptions(),
        invertEnabled: Boolean = false,
    ): EjsInitialVariablesResult {
        val sourceEntries = entries ?: context.worldInfo.getEnabledWorldInfoEntries()
        val merged = EjsValue.Obj()
        val processedUids = mutableListOf<String>()
        val errors = mutableListOf<String>()

        val candidates = sourceEntries.filter { entry ->
            val dec = parseDecorators(entry)
            dec.isEnabled(entry, invertEnabled) &&
                (dec.has("@@initial_variables") || entry.comment.startsWith("[InitialVariables]"))
        }

        for (entry in candidates) {
            val dec = parseDecorators(entry)
            if (!checkIfCondition(dec, entry, context, engine, options)) continue

            val macroExpanded = context.macroExpander.expand(dec.cleanContent)
            val hostRegexed = context.regexRunner.apply(
                macroExpanded,
                EjsRegexPlacement.WORLD_INFO,
                depth = null,
                isPrompt = true,
            )
            val tempRegexed = context.tempRegex.applyRegex(
                hostRegexed,
                EjsTempRegexQuery(generate = true, worldinfo = true),
            )
            val evaluated = try {
                val entryCtx = context.copy(
                    extraGlobals = context.extraGlobals + ("world_info" to EjsTemplateEngine.worldInfoEntryToEjs(entry)),
                )
                engine.evalTemplate(tempRegexed, entryCtx, options.copy(filename = "initvar/${entry.source}/${entry.comment}"))
            } catch (e: Exception) {
                errors += "Failed to evaluate initial variables '${entry.comment}' (${entry.uid}): ${e.message}"
                continue
            }

            val parsed = parseJsonOrYaml(evaluated)
            if (parsed == null) {
                errors += "Failed to parse JSON/YAML for initial variables '${entry.comment}' (${entry.uid})"
                continue
            }
            if (parsed !is EjsValue.Obj) {
                errors += "Initial variables '${entry.comment}' (${entry.uid}) must evaluate to an object"
                continue
            }

            EjsStdLib.mergeValues(merged, parsed, replaceArrays = true)
            processedUids += entry.uid
        }

        context.variables.resetInitialVariables(merged)
        return EjsInitialVariablesResult(
            mergedVariables = EjsValues.deepClone(merged) as EjsValue.Obj,
            processedEntryUids = processedUids,
            errors = errors,
        )
    }

    private enum class InjectMode { POS, TARGET, REGEX, OUTLET }

    private data class InjectInstruction(
        val mode: InjectMode,
        val role: String,
        val content: String,
        val order: Int,
        val comment: String,
        val pos: Int = 1,
        val target: String = "system",
        val targetIndex: Int = 1,
        val at: String = "before",
        val regex: String = "",
        val outletName: String = "",
    )

    /**
     * Implements ST-Prompt-Template's `handleInjectPrompt`:
     * discovers enabled `@INJECT` / `@@inject` World Info entries, filters by `@@if` and probability,
     * evaluates macros + regex + EJS templates, applies `pos` / `target` / `regex` / `outlet` injections,
     * and resolves any `{{outletPromptsInjected:...}}` placeholders across the resulting message list.
     */
    fun handleInjectPrompt(
        messages: List<EjsPromptMessage>,
        context: EjsEvaluationContext,
        entries: List<WorldInfoEntry>? = null,
        engine: EjsTemplateEngine = EjsTemplateEngine(),
        options: EjsOptions = EjsOptions(),
        invertEnabled: Boolean = false,
        randomPercentProvider: () -> Int = { Random.nextInt(1, 101) },
    ): EjsInjectPromptResult {
        val sourceEntries = entries ?: context.worldInfo.getEnabledWorldInfoEntries()
        val warnings = mutableListOf<String>()
        val outlets = LinkedHashMap<String, MutableList<String>>()

        val injectEntries = sourceEntries.filter { entry ->
            val dec = parseDecorators(entry)
            dec.isEnabled(entry, invertEnabled) &&
                (entry.comment.startsWith("@INJECT") || dec.has("@@inject"))
        }

        if (injectEntries.isEmpty()) {
            val resolved = applyOutletsToMessages(messages, context.injectionSession)
            return EjsInjectPromptResult(resolved, injectedCount = 0, outlets = emptyMap(), warnings = warnings)
        }

        val instructions = mutableListOf<InjectInstruction>()

        for (entry in injectEntries) {
            val dec = parseDecorators(entry)
            if (!checkIfCondition(dec, entry, context, engine, options)) continue

            if (entry.useProbability) {
                val roll = randomPercentProvider()
                if (roll > entry.probability) continue
            }

            val directiveText = buildString {
                append(entry.comment)
                dec.argument("@@inject")?.let {
                    if (isNotEmpty()) append(' ')
                    append(it)
                }
            }

            val roleRaw = ROLE_ATTR_REGEX.find(directiveText)?.groupValues?.get(1)?.lowercase()
                ?: entry.role.lowercase()
            val role = if (roleRaw in setOf("user", "assistant", "system")) roleRaw else "system"

            val macroExpanded = context.macroExpander.expand(dec.cleanContent)
            val hostRegexed = context.regexRunner.apply(
                macroExpanded,
                EjsRegexPlacement.WORLD_INFO,
                depth = entry.depth,
                isPrompt = true,
            )
            val tempRegexed = context.tempRegex.applyRegex(
                hostRegexed,
                EjsTempRegexQuery(generate = true, role = role, worldinfo = true),
            )

            val content = try {
                val entryCtx = context.copy(
                    extraGlobals = context.extraGlobals + ("world_info" to EjsTemplateEngine.worldInfoEntryToEjs(entry)),
                )
                engine.evalTemplate(tempRegexed, entryCtx, options.copy(filename = "inject/${entry.source}/${entry.comment}"))
            } catch (e: Exception) {
                warnings += "Failed to evaluate @INJECT '${entry.comment}': ${e.message}"
                continue
            }

            if (content.isBlank()) {
                warnings += "Empty @INJECT content for '${entry.comment}'"
                continue
            }

            val outletMatch = OUTLET_ATTR_REGEX.find(directiveText)
            if (outletMatch != null || entry.outletName.isNotBlank()) {
                val outletKey = outletMatch?.groupValues?.get(1) ?: entry.outletName
                instructions += InjectInstruction(
                    mode = InjectMode.OUTLET,
                    role = role,
                    content = content,
                    order = entry.order,
                    comment = entry.comment,
                    outletName = outletKey,
                )
                continue
            }

            val posMatch = POS_ATTR_REGEX.find(directiveText)
            if (posMatch != null) {
                instructions += InjectInstruction(
                    mode = InjectMode.POS,
                    role = role,
                    content = content,
                    order = entry.order,
                    comment = entry.comment,
                    pos = posMatch.groupValues[1].toInt(),
                )
                continue
            }

            val targetMatch = TARGET_ATTR_REGEX.find(directiveText)
            if (targetMatch != null) {
                val target = targetMatch.groupValues[1].lowercase()
                val idx = INDEX_ATTR_REGEX.find(directiveText)?.groupValues?.get(1)?.toInt() ?: 1
                val at = AT_ATTR_REGEX.find(directiveText)?.groupValues?.get(1)?.lowercase() ?: "before"
                instructions += InjectInstruction(
                    mode = InjectMode.TARGET,
                    role = role,
                    content = content,
                    order = entry.order,
                    comment = entry.comment,
                    target = target,
                    targetIndex = idx,
                    at = at,
                )
                continue
            }

            val regexMatch = REGEX_ATTR_REGEX.find(directiveText)
            if (regexMatch != null) {
                val pattern = regexMatch.groupValues[1].ifEmpty {
                    regexMatch.groupValues[2].ifEmpty { regexMatch.groupValues[3] }
                }
                if (pattern.isNotEmpty()) {
                    val at = AT_ATTR_REGEX.find(directiveText)?.groupValues?.get(1)?.lowercase() ?: "before"
                    instructions += InjectInstruction(
                        mode = InjectMode.REGEX,
                        role = role,
                        content = content,
                        order = entry.order,
                        comment = entry.comment,
                        regex = pattern,
                        at = at,
                    )
                    continue
                }
            }

            warnings += "Invalid @INJECT format: '${entry.comment}'"
        }

        // Register outlet instructions into the injection session and outlet map
        val outletInstructions = instructions.filter { it.mode == InjectMode.OUTLET }.sortedBy { it.order }
        for (inst in outletInstructions) {
            context.injectionSession.injectPrompt(
                key = inst.outletName,
                prompt = inst.content,
                order = inst.order,
            )
            outlets.getOrPut(inst.outletName) { mutableListOf() }.add(inst.content)
        }

        val posInstructions = instructions.filter { it.mode == InjectMode.POS }
        val targetInstructions = instructions.filter { it.mode == InjectMode.TARGET }
        val regexInstructions = instructions.filter { it.mode == InjectMode.REGEX }

        val result = messages.toMutableList()
        var injectedCount = outletInstructions.size

        // Track 1-based original & role-specific indices before modifying list
        data class IndexedMsg(val msg: EjsPromptMessage, val originalIndex: Int, val roleSpecificIndex: Int)
        var userIdx = 0
        var assistantIdx = 0
        var systemIdx = 0
        val indexed = result.mapIndexed { i, msg ->
            val roleIdx = when (msg.role) {
                "user" -> ++userIdx
                "assistant" -> ++assistantIdx
                "system" -> ++systemIdx
                else -> 0
            }
            IndexedMsg(msg, originalIndex = i + 1, roleSpecificIndex = roleIdx)
        }

        data class QueuedInsert(val instruction: InjectInstruction, val finalPos: Int)
        val posQueue = mutableListOf<QueuedInsert>()

        for (inst in targetInstructions) {
            var occurrence = inst.targetIndex
            if (occurrence < 0) {
                val totalCount = indexed.count { it.msg.role == inst.target }
                occurrence = totalCount + occurrence + 1
            }
            val matched = indexed.firstOrNull { it.msg.role == inst.target && it.roleSpecificIndex == occurrence }
            if (matched != null) {
                // Convert 1-based position into 0-based insertion index:
                // before 1st (origIndex=1) -> index 0; after 1st (origIndex=1) -> index 1.
                // Match upstream inject-prompt.ts target offset semantics:
                val finalPos = if (inst.at == "before") (matched.originalIndex - 1) else matched.originalIndex
                posQueue += QueuedInsert(inst, finalPos.coerceIn(0, result.size))
            } else {
                warnings += "Target not found: ${inst.target}[$occurrence]"
            }
        }

        for (inst in posInstructions) {
            if (inst.pos == 0) {
                posQueue += QueuedInsert(inst, 0)
            } else {
                var oneBased = inst.pos
                if (oneBased < 0) {
                    oneBased = (result.size + oneBased + 1).coerceAtLeast(1)
                }
                val zeroBased = (oneBased - 1).coerceIn(0, result.size)
                posQueue += QueuedInsert(inst, zeroBased)
            }
        }

        // Sort back-to-front by finalPos desc, then order desc (so smaller order ends up earlier), then pos before target
        posQueue.sortWith { a, b ->
            if (a.finalPos != b.finalPos) return@sortWith b.finalPos.compareTo(a.finalPos)
            if (a.instruction.order != b.instruction.order) return@sortWith b.instruction.order.compareTo(a.instruction.order)
            val aIsPos = a.instruction.mode == InjectMode.POS
            val bIsPos = b.instruction.mode == InjectMode.POS
            when {
                aIsPos && !bIsPos -> -1
                !aIsPos && bIsPos -> 1
                else -> 0
            }
        }

        for (item in posQueue) {
            val insertAt = item.finalPos.coerceIn(0, result.size)
            result.add(insertAt, EjsPromptMessage(role = item.instruction.role, content = item.instruction.content))
            injectedCount++
        }

        // Regex-based insertions evaluated against post-pos/target message list
        val regexQueue = mutableListOf<QueuedInsert>()
        for (inst in regexInstructions) {
            val compiled = try {
                Regex(JsRegexTranslator.toAndroidIcuPattern(inst.regex))
            } catch (e: Exception) {
                warnings += "Invalid regex '${inst.regex}' in @INJECT: ${e.message}"
                continue
            }
            val matchIndex = result.indexOfFirst { compiled.containsMatchIn(it.content) }
            if (matchIndex != -1) {
                val finalPos = if (inst.at == "before") matchIndex else matchIndex + 1
                regexQueue += QueuedInsert(inst, finalPos)
            } else {
                warnings += "Regex match not found for '${inst.regex}'"
            }
        }

        regexQueue.sortWith { a, b ->
            if (a.finalPos != b.finalPos) return@sortWith b.finalPos.compareTo(a.finalPos)
            b.instruction.order.compareTo(a.instruction.order)
        }

        for (item in regexQueue) {
            val insertAt = item.finalPos.coerceIn(0, result.size)
            result.add(insertAt, EjsPromptMessage(role = item.instruction.role, content = item.instruction.content))
            injectedCount++
        }

        val finalMessages = applyOutletsToMessages(result, context.injectionSession)
        return EjsInjectPromptResult(
            messages = finalMessages,
            injectedCount = injectedCount,
            outlets = outlets.mapValues { it.value.toList() },
            warnings = warnings,
        )
    }

    private fun applyOutletsToMessages(
        messages: List<EjsPromptMessage>,
        session: EjsInjectionSession,
    ): List<EjsPromptMessage> = messages.map { msg ->
        val updated = session.applyOutletPromptsInjected(msg.content)
        if (updated === msg.content) msg else msg.copy(content = updated)
    }

    private fun checkIfCondition(
        dec: EjsParsedEntryDecorators,
        entry: WorldInfoEntry,
        context: EjsEvaluationContext,
        engine: EjsTemplateEngine,
        options: EjsOptions,
    ): Boolean {
        val condExpr = dec.argument("@@if") ?: return true
        return try {
            val result = engine.evalTemplate(
                "<%- !!($condExpr) %>",
                context,
                options.copy(filename = "condition/${entry.comment}"),
            )
            result.trim() != "false"
        } catch (_: Exception) {
            false
        }
    }

    private fun parseJsonOrYaml(raw: String): EjsValue? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return EjsValue.Obj()
        runCatching { return EjsJsonPatch.parseJsonLenient(trimmed) }
        return runCatching { EjsJsonPatch.parseYamlLite(trimmed) }.getOrNull()
    }
}
