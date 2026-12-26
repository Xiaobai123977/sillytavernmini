package com.stmini.core.engine.autocomplete

enum class ChatAutocompleteKind { SLASH, MACRO, VARIABLE, QUICK_REPLY }

data class ChatAutocompleteSuggestion(
    val kind: ChatAutocompleteKind,
    val label: String,
    val insertText: String,
    val description: String = "",
    val replaceStart: Int,
    val replaceEnd: Int,
    val cursorOffsetAfterInsert: Int,
)

data class ChatAutocompleteCommand(val name: String, val description: String = "")

data class ChatAutocompleteMacro(val name: String, val description: String = "")

/**
 * Pure-JVM context-aware `/` command and `{{` macro autocomplete for the chat composer.
 * Stateless, bounded (at most [MAX_SUGGESTIONS] items) and Android-ICU safe (no Regex needed).
 */
class ChatAutocompleteEngine {

    fun suggest(
        input: String,
        cursorIndex: Int = input.length,
        slashCommands: List<String> = emptyList(),
        macroNames: List<String> = emptyList(),
        variableNames: List<String> = emptyList(),
        quickReplyLabels: List<String> = emptyList(),
        commandDescriptions: Map<String, String> = emptyMap(),
    ): List<ChatAutocompleteSuggestion> = suggestInternal(
        input = input,
        cursorIndex = cursorIndex,
        slashCommands = slashCommands.map { raw ->
            val name = raw.trim().removePrefix("/")
            name to (commandDescriptions[name] ?: commandDescriptions[raw] ?: "")
        },
        macroNames = macroNames,
        variableNames = variableNames,
        quickReplyLabels = quickReplyLabels,
        commandDescriptions = commandDescriptions,
    )

    fun suggestCommands(
        input: String,
        cursorIndex: Int = input.length,
        slashCommands: List<ChatAutocompleteCommand>,
        macroNames: List<String> = emptyList(),
        variableNames: List<String> = emptyList(),
        quickReplyLabels: List<String> = emptyList(),
    ): List<ChatAutocompleteSuggestion> = suggestInternal(
        input = input,
        cursorIndex = cursorIndex,
        slashCommands = slashCommands.map { it.name.trim().removePrefix("/") to it.description },
        macroNames = macroNames,
        variableNames = variableNames,
        quickReplyLabels = quickReplyLabels,
        commandDescriptions = emptyMap(),
    )

    private fun suggestInternal(
        input: String,
        cursorIndex: Int,
        slashCommands: List<Pair<String, String>>,
        macroNames: List<String>,
        variableNames: List<String>,
        quickReplyLabels: List<String>,
        commandDescriptions: Map<String, String>,
    ): List<ChatAutocompleteSuggestion> {
        val cursor = cursorIndex.coerceIn(0, input.length)
        findMacroContext(input, cursor)?.let { (start, query) ->
            return macroSuggestions(query, start, cursor, macroNames, variableNames, quickReplyLabels)
        }
        findSlashContext(input, cursor)?.let { (start, query) ->
            val q = query.lowercase()
            val scored = ArrayList<Triple<Int, String, String>>(slashCommands.size.coerceAtMost(4096))
            for ((rawName, desc) in slashCommands) {
                val name = rawName.removePrefix("/").trim()
                if (name.isEmpty() || name.any(Char::isWhitespace)) continue
                val rank = rankOf(name, q)
                if (rank >= 0) scored += Triple(rank, name, desc.ifBlank { commandDescriptions[name].orEmpty() })
            }
            return scored
                .sortedWith(compareBy({ it.first }, { it.second.length }, { it.second.lowercase() }))
                .distinctBy { it.second.lowercase() }
                .take(MAX_SUGGESTIONS)
                .map { (_, name, desc) ->
                    val insert = "/$name "
                    ChatAutocompleteSuggestion(
                        kind = ChatAutocompleteKind.SLASH,
                        label = "/$name",
                        insertText = insert,
                        description = desc,
                        replaceStart = start,
                        replaceEnd = cursor,
                        cursorOffsetAfterInsert = insert.length,
                    )
                }
        }
        return emptyList()
    }

    /** Replaces ONLY `[replaceStart, replaceEnd)` and returns the new text with the cursor position. */
    fun apply(input: String, suggestion: ChatAutocompleteSuggestion): Pair<String, Int> {
        val start = suggestion.replaceStart.coerceIn(0, input.length)
        val end = suggestion.replaceEnd.coerceIn(start, input.length)
        val next = input.substring(0, start) + suggestion.insertText + input.substring(end)
        val nextCursor = (start + suggestion.cursorOffsetAfterInsert).coerceIn(0, next.length)
        return next to nextCursor
    }

    private fun macroSuggestions(
        query: String,
        start: Int,
        cursor: Int,
        macroNames: List<String>,
        variableNames: List<String>,
        quickReplyLabels: List<String>,
    ): List<ChatAutocompleteSuggestion> {
        val q = query.trim().lowercase()
        if (q.startsWith("qr:")) {
            val qrQuery = query.trim().substring(3).trim().lowercase()
            return quickReplyLabels.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_POOL)
                .mapNotNull { label ->
                    val r = rankOf(label, qrQuery)
                    if (r < 0) null else Triple(label, label, r)
                }
                .sortedWith(compareBy({ it.third }, { it.first.length }))
                .take(MAX_SUGGESTIONS)
                .map { (label, text, _) ->
                    ChatAutocompleteSuggestion(
                        kind = ChatAutocompleteKind.QUICK_REPLY,
                        label = label,
                        insertText = text,
                        description = "快捷回复：$label",
                        replaceStart = start,
                        replaceEnd = cursor,
                        cursorOffsetAfterInsert = text.length,
                    )
                }
                .toList()
        }
        data class Candidate(val kind: ChatAutocompleteKind, val name: String, val insert: String, val description: String, val rank: Int, val order: Int)
        val candidates = ArrayList<Candidate>()
        variableNames.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_POOL).forEachIndexed { index, name ->
            val bare = name.removePrefix("getvar::")
            val body = if (name.startsWith("$")) name else "getvar::${name.removePrefix(".")}"
            val rank = maxOf(rankOf(bare, q), rankOf(name, q))
            if (rank >= 0) {
                val insert = "{{$body}}"
                candidates += Candidate(ChatAutocompleteKind.VARIABLE, bare, insert, "读取变量 $bare", rank + 1, index)
            }
        }
        macroNames.asSequence().map { it.trim().removeSurrounding("{{", "}}") }.filter { it.isNotEmpty() && it.none(Char::isWhitespace) }.distinct().take(MAX_POOL).forEachIndexed { index, name ->
            val bare = name.removeSuffix("::")
            val rank = rankOf(bare, q)
            if (rank >= 0) {
                val takesArg = name.endsWith("::") || bare in MACRO_WITH_ARG
                val insert = if (takesArg) "{{$bare::}}" else "{{$bare}}"
                candidates += Candidate(ChatAutocompleteKind.MACRO, bare, insert, macroDescription(bare), rank, index)
            }
        }
        return candidates
            .sortedWith(compareBy({ it.rank }, { it.order }, { it.name.length }, { it.name.lowercase() }))
            .distinctBy { it.kind to it.name.lowercase() }
            .take(MAX_SUGGESTIONS)
            .map { c ->
                val cursorOffset = if (c.kind == ChatAutocompleteKind.MACRO && c.name in MACRO_WITH_ARG) c.insert.length - 2 else c.insert.length
                ChatAutocompleteSuggestion(
                    kind = c.kind,
                    label = if (c.kind == ChatAutocompleteKind.VARIABLE) c.name else "{{${c.name}}}",
                    insertText = c.insert,
                    description = c.description,
                    replaceStart = start,
                    replaceEnd = cursor,
                    cursorOffsetAfterInsert = cursorOffset,
                )
            }
    }

    /** Finds the last open `{{` before cursor with no `}}` after it and no whitespace inside the macro name. */
    private fun findMacroContext(input: String, cursor: Int): Pair<Int, String>? {
        val open = input.lastIndexOf("{{", cursor - 1)
        if (open < 0) return null
        val closeAfter = input.indexOf("}}", open + 2)
        if (closeAfter in 0 until cursor) return null
        val body = input.substring(open + 2, cursor)
        // Allow spaces only after `::` (arguments); macro name itself stops at whitespace.
        val namePart = body.substringBefore("::")
        if (namePart.any(Char::isWhitespace)) return null
        return open to body
    }

    /**
     * Finds the LAST active `/` immediately before cursor: at index 0 or right after `|`,
     * outside double quotes, with no whitespace between that `/` and cursor.
     */
    private fun findSlashContext(input: String, cursor: Int): Pair<Int, String>? {
        var inQuotes = false
        var activeStart = -1
        var i = 0
        while (i < cursor) {
            val ch = input[i]
            if (ch == '"') {
                inQuotes = !inQuotes
            } else if (!inQuotes) {
                when {
                    ch == '/' && (i == 0 || input[i - 1] == '|') -> activeStart = i
                    activeStart >= 0 && ch.isWhitespace() -> activeStart = -1
                    activeStart >= 0 && ch == '|' -> activeStart = -1
                }
            }
            i++
        }
        if (activeStart < 0) return null
        val token = input.substring(activeStart + 1, cursor)
        if (token.any(Char::isWhitespace)) return null
        return activeStart to token
    }

    private fun rankOf(candidate: String, query: String): Int {
        if (query.isEmpty()) return 2
        val c = candidate.lowercase()
        return when {
            c.startsWith(query) -> 0
            c.contains(query) -> 1
            else -> -1
        }
    }

    private fun macroDescription(name: String): String = BUILTIN_MACRO_DESCRIPTIONS[name.lowercase()].orEmpty()

    companion object {
        const val MAX_SUGGESTIONS: Int = 12
        private const val MAX_POOL: Int = 2000
        private val MACRO_WITH_ARG = setOf("getvar", "setvar", "addvar", "random", "pick", "roll", "if")
        private val BUILTIN_MACRO_DESCRIPTIONS = mapOf(
            "char" to "当前角色名称",
            "user" to "当前用户（人设）名称",
            "charifnotgroup" to "非群聊时输出角色名",
            "group" to "群聊成员名称列表",
            "groupnotmuted" to "群聊未禁言成员列表",
            "notchar" to "非当前发言角色名",
            "description" to "角色设定描述",
            "personality" to "角色性格摘要",
            "scenario" to "当前场景设定",
            "persona" to "当前人设描述",
            "wiout" to "世界书（关键词前）内容",
            "wibefore" to "角色设定前的世界书内容",
            "wiafter" to "角色设定后的世界书内容",
            "lastmessage" to "最后一条消息内容",
            "lastusermessage" to "最后一条用户消息",
            "lastcharmessage" to "最后一条角色消息",
            "lastmessageid" to "最后一条消息楼层编号",
            "currentswipe" to "当前候选回复序号",
            "lastswipeid" to "最后一个候选序号",
            "time" to "当前时间",
            "date" to "当前日期",
            "weekday" to "当前星期",
            "isotime" to "ISO 时间",
            "isodate" to "ISO 日期",
            "random" to "随机选择一个参数",
            "pick" to "可复现随机选择一个参数",
            "roll" to "掷骰子（如 1d20）",
            "getvar" to "读取变量值",
            "setvar" to "写入变量值",
            "addvar" to "累加变量值",
            "incvar" to "变量自增 1",
            "decvar" to "变量自减 1",
            "hasvar" to "判断变量是否存在",
            "if" to "条件分支宏",
            "newline" to "插入换行",
            "space" to "插入空格",
            "trim" to "去除首尾换行",
            "noop" to "空输出宏",
        )
    }
}
