package com.stmini.core.engine.ejs

/**
 * Options for registering a temporary regex via `activateRegex(pattern, replace, opts)`.
 */
data class EjsTempRegexOptions(
    val uuid: String? = null,
    val basic: Boolean? = null,
    val message: Boolean? = null,
    val generate: Boolean? = null,
    val order: Int = 100,
    val sticky: Int = 0,
    val user: Boolean = true,
    val assistant: Boolean = true,
    val system: Boolean = true,
    val worldinfo: Boolean? = null,
    val reasoning: Boolean? = null,
    val minDepth: Int? = null,
    val maxDepth: Int? = null,
    val before: Boolean? = null,
    val after: Boolean = false,
    val html: Boolean = false,
)

/**
 * Filter used by `deactivateRegex` and `applyRegex`.
 */
data class EjsTempRegexQuery(
    val uuid: String? = null,
    val basic: Boolean = false,
    val message: Boolean = false,
    val generate: Boolean = false,
    val user: Boolean = false,
    val assistant: Boolean = false,
    val system: Boolean = false,
    val reasoning: Boolean = false,
    val worldinfo: Boolean = false,
    val before: Boolean = false,
    val after: Boolean = false,
    val html: Boolean = false,
    val depth: Int? = null,
    val role: String? = null,
)

/**
 * Snapshot of a registered temporary regex rule.
 */
data class EjsTempRegexEntry(
    val uuid: String,
    val search: EjsValue,
    val replace: EjsValue,
    val user: Boolean = true,
    val assistant: Boolean = true,
    val system: Boolean = true,
    val worldinfo: Boolean = false,
    val reasoning: Boolean = false,
    val minDepth: Int? = null,
    val maxDepth: Int? = null,
    val before: Boolean = true,
    val after: Boolean = false,
    val html: Boolean = false,
    val order: Int = 100,
    val sticky: Int = 0,
)

/**
 * Manages temporary regexes registered from EJS scripts (`activateRegex` / `deactivateRegex` / `applyRegex`).
 */
class EjsTempRegexManager {
    private val basicRegex = LinkedHashMap<String, EjsTempRegexEntry>()
    private val generateRegex = LinkedHashMap<String, EjsTempRegexEntry>()
    private val messageRegex = LinkedHashMap<String, EjsTempRegexEntry>()

    fun activateRegex(
        pattern: EjsValue,
        replace: EjsValue,
        opts: EjsTempRegexOptions = EjsTempRegexOptions(),
    ): String {
        val uuid = opts.uuid?.takeIf { it.isNotEmpty() }
            ?: EjsValues.djb2HashHex("${EjsValues.toJsString(pattern)}@${EjsValues.toJsString(replace)}")

        val useBasic = opts.basic == true || (opts.basic == null && opts.message == null && opts.generate == null)
        if (useBasic) {
            if (replace !is EjsValue.Str) {
                throw EjsRuntimeException("Basic mode regexes must have a string replace value.")
            }
            basicRegex[uuid] = EjsTempRegexEntry(
                uuid = uuid,
                search = pattern,
                replace = replace,
                user = opts.user,
                assistant = opts.assistant,
                system = opts.system,
                worldinfo = opts.worldinfo ?: false,
                reasoning = opts.reasoning ?: true,
                minDepth = opts.minDepth,
                maxDepth = opts.maxDepth ?: opts.minDepth,
                order = opts.order,
                sticky = opts.sticky,
            )
        }

        if (opts.generate == true) {
            generateRegex[uuid] = EjsTempRegexEntry(
                uuid = uuid,
                search = pattern,
                replace = replace,
                user = opts.user,
                assistant = opts.assistant,
                system = opts.system,
                worldinfo = opts.worldinfo ?: false,
                order = opts.order,
                sticky = opts.sticky,
            )
        }

        if (opts.message == true) {
            val defaultBefore = opts.before ?: (!opts.after && !opts.html)
            messageRegex[uuid] = EjsTempRegexEntry(
                uuid = uuid,
                search = pattern,
                replace = replace,
                user = opts.user,
                assistant = opts.assistant,
                system = opts.system,
                reasoning = opts.reasoning ?: false,
                worldinfo = opts.worldinfo ?: false,
                order = opts.order,
                minDepth = opts.minDepth,
                maxDepth = opts.maxDepth ?: opts.minDepth,
                before = defaultBefore,
                after = opts.after,
                html = opts.html,
                sticky = opts.sticky,
            )
        }

        return uuid
    }

    fun deactivateRegex(selector: EjsTempRegexQuery = EjsTempRegexQuery(), count: Int = 1) {
        if (!selector.uuid.isNullOrEmpty()) {
            val uuid = selector.uuid
            basicRegex.remove(uuid)
            tickOne(generateRegex, uuid, count)
            tickOne(messageRegex, uuid, count)
            return
        }
        if (selector.basic) basicRegex.clear()
        if (selector.generate) tickAll(generateRegex, count)
        if (selector.message) tickAll(messageRegex, count)
    }

    fun applyRegex(
        content: String,
        query: EjsTempRegexQuery = EjsTempRegexQuery(),
        invokeReplacer: ((EjsValue.Func, List<EjsValue>) -> EjsValue)? = null,
    ): String {
        var result = content
        if (!query.uuid.isNullOrEmpty()) {
            basicRegex[query.uuid]?.let { result = applySingle(result, it, invokeReplacer) }
            messageRegex[query.uuid]?.let { result = applySingle(result, it, invokeReplacer) }
            generateRegex[query.uuid]?.let { result = applySingle(result, it, invokeReplacer) }
            return result
        }

        if (query.basic) {
            for (entry in basicRegex.values.sortedBy { it.order }) {
                if (query.role == "user" && !entry.user) continue
                if (query.role == "assistant" && !entry.assistant) continue
                if (query.role == "system" && !entry.system) continue
                if (query.worldinfo && !entry.worldinfo) continue
                result = applySingle(result, entry, invokeReplacer)
            }
        }

        if (query.message) {
            for (entry in messageRegex.values.sortedBy { it.order }) {
                if (query.assistant && !entry.assistant) continue
                if (query.user && !entry.user) continue
                if (query.system && !entry.system) continue
                if (query.reasoning && !entry.reasoning) continue
                if (query.worldinfo && !entry.worldinfo) continue
                if (query.before && !entry.before) continue
                if (query.after && !entry.after) continue
                if (query.html && !entry.html) continue
                if (query.depth != null) {
                    if (entry.minDepth != null && entry.minDepth >= -1 && query.depth < entry.minDepth) continue
                    if (entry.maxDepth != null && entry.maxDepth >= 0 && query.depth > entry.maxDepth) continue
                }
                result = applySingle(result, entry, invokeReplacer)
            }
        }

        if (query.generate) {
            for (entry in generateRegex.values.sortedBy { it.order }) {
                if (query.role == "user" && !entry.user) continue
                if (query.role == "assistant" && !entry.assistant) continue
                if (query.role == "system" && !entry.system) continue
                if (query.worldinfo && !entry.worldinfo) continue
                result = applySingle(result, entry, invokeReplacer)
            }
        }

        return result
    }

    fun getBasicEntries(): List<EjsTempRegexEntry> = basicRegex.values.toList()
    fun getGenerateEntries(): List<EjsTempRegexEntry> = generateRegex.values.toList()
    fun getMessageEntries(): List<EjsTempRegexEntry> = messageRegex.values.toList()

    fun clear() {
        basicRegex.clear()
        generateRegex.clear()
        messageRegex.clear()
    }

    private fun tickOne(map: MutableMap<String, EjsTempRegexEntry>, uuid: String, count: Int) {
        val entry = map[uuid] ?: return
        val next = entry.sticky - count
        if (next <= 0) map.remove(uuid) else map[uuid] = entry.copy(sticky = next)
    }

    private fun tickAll(map: MutableMap<String, EjsTempRegexEntry>, count: Int) {
        val toRemove = mutableListOf<String>()
        for ((uuid, entry) in map) {
            val next = entry.sticky - count
            if (next <= 0) toRemove += uuid else map[uuid] = entry.copy(sticky = next)
        }
        for (uuid in toRemove) map.remove(uuid)
    }

    private fun applySingle(
        input: String,
        entry: EjsTempRegexEntry,
        invokeReplacer: ((EjsValue.Func, List<EjsValue>) -> EjsValue)?,
    ): String {
        val search = entry.search
        val replace = entry.replace
        return when (search) {
            is EjsValue.RegexVal -> {
                if (replace is EjsValue.Func && invokeReplacer != null) {
                    val transform: (MatchResult) -> CharSequence = { mr ->
                        val args = mutableListOf<EjsValue>()
                        for (g in mr.groupValues) args += EjsValue.Str(g)
                        args += EjsValue.Num(mr.range.first.toDouble())
                        args += EjsValue.Str(input)
                        EjsValues.toJsString(invokeReplacer(replace, args))
                    }
                    if (search.isGlobal) {
                        search.compiled.replace(input, transform)
                    } else {
                        val first = search.compiled.find(input) ?: return input
                        input.replaceRange(first.range, transform(first))
                    }
                } else {
                    val replStr = EjsValues.toJsString(replace)
                    if (search.isGlobal) {
                        search.compiled.replace(input) { mr -> expandJsReplacement(replStr, mr, input) }
                    } else {
                        val first = search.compiled.find(input) ?: return input
                        input.replaceRange(first.range, expandJsReplacement(replStr, first, input))
                    }
                }
            }
            else -> {
                val needle = EjsValues.toJsString(search)
                val idx = input.indexOf(needle)
                if (idx == -1) return input
                val repl = if (replace is EjsValue.Func && invokeReplacer != null) {
                    EjsValues.toJsString(
                        invokeReplacer(
                            replace,
                            listOf(EjsValue.Str(needle), EjsValue.Num(idx.toDouble()), EjsValue.Str(input)),
                        ),
                    )
                } else {
                    EjsValues.toJsString(replace)
                }
                input.replaceRange(idx, idx + needle.length, repl)
            }
        }
    }

    companion object {
        internal fun expandJsReplacement(template: String, match: MatchResult, fullInput: String): String {
            if ('$' !in template) return template
            val out = StringBuilder(template.length + 16)
            var i = 0
            while (i < template.length) {
                val ch = template[i]
                if (ch == '$' && i + 1 < template.length) {
                    when (val next = template[i + 1]) {
                        '$' -> { out.append('$'); i += 2; continue }
                        '&' -> { out.append(match.value); i += 2; continue }
                        '`' -> { out.append(fullInput, 0, match.range.first); i += 2; continue }
                        '\'' -> { out.append(fullInput, match.range.last + 1, fullInput.length); i += 2; continue }
                        in '0'..'9' -> {
                            var end = i + 2
                            if (end < template.length && template[end] in '0'..'9') {
                                val twoDigit = template.substring(i + 1, end + 1).toInt()
                                if (twoDigit > 0 && twoDigit < match.groupValues.size) {
                                    out.append(match.groupValues[twoDigit])
                                    i = end + 1
                                    continue
                                }
                            }
                            val oneDigit = next - '0'
                            if (oneDigit > 0 && oneDigit < match.groupValues.size) {
                                out.append(match.groupValues[oneDigit])
                                i += 2
                                continue
                            }
                        }
                    }
                }
                out.append(ch)
                i++
            }
            return out.toString()
        }
    }
}
