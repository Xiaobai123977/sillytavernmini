package com.stmini.core.engine.tokenizer

/**
 * Semantic category of a prompt segment in an itemized token breakdown.
 *
 * Covers SillyTavern's Chat Completion prompt sections plus STmini's Memory and Injection layers.
 */
enum class PromptTokenCategory(val displayName: String) {
    SYSTEM_PROMPT("System Prompt"),
    PERSONA("User Persona"),
    CHARACTER_DESCRIPTION("Character Description"),
    CHARACTER_PERSONALITY("Character Personality"),
    CHARACTER_SCENARIO("Character Scenario"),
    WORLD_INFO("World Info"),
    AUTHORS_NOTE("Author's Note"),
    EXAMPLES("Dialogue Examples"),
    CHAT_HISTORY("Chat History"),
    POST_HISTORY("Post-History"),
    INJECT("Injections"),
    MEMORY("Memory"),
    OTHER("Other");

    companion object {
        /** Maps standard SillyTavern OpenAI preset prompt identifiers to a [PromptTokenCategory]. */
        fun fromPromptIdentifier(identifier: String): PromptTokenCategory = when (identifier.trim()) {
            "main", "nsfw", "enhanceDefinitions", "newChat", "newMainChat", "newGroupChat", "groupNudge" -> SYSTEM_PROMPT
            "personaDescription", "persona" -> PERSONA
            "charDescription" -> CHARACTER_DESCRIPTION
            "charPersonality" -> CHARACTER_PERSONALITY
            "scenario" -> CHARACTER_SCENARIO
            "worldInfoBefore", "worldInfoAfter", "worldInfoDepth" -> WORLD_INFO
            "authorsNote" -> AUTHORS_NOTE
            "dialogueExamples" -> EXAMPLES
            "chatHistory" -> CHAT_HISTORY
            "jailbreak", "postHistoryInstructions" -> POST_HISTORY
            "memory", "summary" -> MEMORY
            else -> when {
                identifier.startsWith("worldInfo") -> WORLD_INFO
                identifier.startsWith("inject") -> INJECT
                else -> OTHER
            }
        }
    }
}

/**
 * Input descriptor for a single prompt section to be tokenized and included in an [ItemizedPromptBreakdown].
 */
data class PromptSectionInput(
    val id: String,
    val name: String,
    val category: PromptTokenCategory,
    val role: String = "system",
    val content: String,
    val sourceType: String = category.name.lowercase(),
    val nameField: String? = null,
    val imageCount: Int = 0,
)

/**
 * Token count record for one assembled prompt segment.
 */
data class PromptTokenItem(
    val id: String,
    val name: String,
    val category: PromptTokenCategory,
    val role: String,
    val tokenCount: Int,
    val charCount: Int,
    val sourceType: String,
)

/**
 * Reusable prompt token budget calculator for PromptManager history trimming and World Info budgets.
 */
data class PromptTokenBudget(
    val contextLimit: Int,
    val maxResponseTokens: Int = 0,
    val reservedOverheadTokens: Int = 0,
) {
    /** Maximum tokens available for prompt content after reserving response and overhead tokens. */
    val usablePromptBudget: Int
        get() = (contextLimit - maxResponseTokens - reservedOverheadTokens).coerceAtLeast(0)

    /** Non-negative remaining tokens for [usedTokens]. */
    fun remainingFor(usedTokens: Int): Int = (usablePromptBudget - usedTokens).coerceAtLeast(0)

    /** Tokens exceeding [usablePromptBudget] (0 when within budget). */
    fun overflowFor(usedTokens: Int): Int = (usedTokens - usablePromptBudget).coerceAtLeast(0)

    fun isOverBudget(usedTokens: Int): Boolean = usedTokens > usablePromptBudget
}

/**
 * Immutable itemized token breakdown for a single assembled prompt, modeled on SillyTavern's
 * Itemized Prompts inspector.
 */
data class ItemizedPromptBreakdown(
    val modelId: String,
    val tokenizerFamily: TokenizerFamily,
    val usedExactBpe: Boolean,
    val items: List<PromptTokenItem>,
    val categoryTotals: Map<PromptTokenCategory, Int>,
    val framingTokens: Int = 0,
    val totalTokens: Int,
    val contextLimit: Int,
    val maxResponseTokens: Int,
    val remainingTokens: Int,
    val overflowTokens: Int = 0,
    val trimmedHistoryMessages: Int = 0,
) {
    /** Tokens available for the prompt (`max(0, contextLimit - maxResponseTokens)`). */
    val availableBudget: Int
        get() = (contextLimit - maxResponseTokens).coerceAtLeast(0)

    /** True when [totalTokens] exceeds [availableBudget]. */
    val isOverBudget: Boolean
        get() = totalTokens > availableBudget

    /** Sum of character counts across all recorded items. */
    val totalChars: Int
        get() = items.sumOf { it.charCount }

    /** Utilization ratio (`totalTokens / availableBudget`), or `0.0` when empty. */
    val usageRatio: Double
        get() = when {
            availableBudget > 0 -> totalTokens.toDouble() / availableBudget.toDouble()
            totalTokens > 0 -> 1.0
            else -> 0.0
        }

    /** Returns the percentage (`0.0..100.0`) of [totalTokens] contributed by [category]. */
    fun categoryPercentage(category: PromptTokenCategory): Double {
        if (totalTokens <= 0) return 0.0
        val count = categoryTotals[category] ?: 0
        return (count.toDouble() / totalTokens.toDouble()) * 100.0
    }

    /** Formats a concise human-readable summary suitable for prompt inspectors and `/tokens`. */
    fun formatSummary(): String = buildString {
        val mode = if (usedExactBpe) "Exact BPE" else "Subword"
        append("Model: ")
        append(modelId.ifBlank { "(default)" })
        append(" | Tokenizer: ")
        append(tokenizerFamily.displayName)
        append(" [")
        append(mode)
        appendLine("]")

        append("Total: ")
        append(totalTokens)
        append(" / ")
        append(availableBudget)
        append(" tokens (context=")
        append(contextLimit)
        append(", maxResponse=")
        append(maxResponseTokens)
        if (isOverBudget) {
            append(", overflow=")
            append(overflowTokens)
        } else {
            append(", remaining=")
            append(remainingTokens)
        }
        append(')')
        if (trimmedHistoryMessages > 0) {
            append(" | Trimmed history: ")
            append(trimmedHistoryMessages)
        }
        appendLine()

        for (category in PromptTokenCategory.entries) {
            val count = categoryTotals[category] ?: 0
            if (count > 0) {
                val pct = formatOneDecimal(categoryPercentage(category))
                append("  - ")
                append(category.displayName)
                append(": ")
                append(count)
                append(" (")
                append(pct)
                appendLine("%)")
            }
        }
        if (framingTokens > 0) {
            val pct = formatOneDecimal((framingTokens.toDouble() / maxOf(1, totalTokens).toDouble()) * 100.0)
            append("  - Message Framing: ")
            append(framingTokens)
            append(" (")
            append(pct)
            appendLine("%)")
        }
    }.trimEnd()

    companion object {
        /** Constructs a consistent [ItemizedPromptBreakdown] from [items] and budget parameters. */
        fun fromItems(
            modelId: String,
            tokenizerFamily: TokenizerFamily,
            usedExactBpe: Boolean,
            items: List<PromptTokenItem>,
            contextLimit: Int,
            maxResponseTokens: Int = 0,
            framingTokens: Int = 0,
            trimmedHistoryMessages: Int = 0,
        ): ItemizedPromptBreakdown {
            val safeItems = items.toList()
            val totals = LinkedHashMap<PromptTokenCategory, Int>()
            for (item in safeItems) {
                totals[item.category] = (totals[item.category] ?: 0) + item.tokenCount
            }
            val safeFraming = framingTokens.coerceAtLeast(0)
            val total = safeItems.sumOf { it.tokenCount } + safeFraming
            val budget = PromptTokenBudget(
                contextLimit = contextLimit.coerceAtLeast(0),
                maxResponseTokens = maxResponseTokens.coerceAtLeast(0),
            )
            return ItemizedPromptBreakdown(
                modelId = modelId,
                tokenizerFamily = tokenizerFamily,
                usedExactBpe = usedExactBpe,
                items = safeItems,
                categoryTotals = totals.toMap(),
                framingTokens = safeFraming,
                totalTokens = total,
                contextLimit = budget.contextLimit,
                maxResponseTokens = budget.maxResponseTokens,
                remainingTokens = budget.remainingFor(total),
                overflowTokens = budget.overflowFor(total),
                trimmedHistoryMessages = trimmedHistoryMessages.coerceAtLeast(0),
            )
        }

        private fun formatOneDecimal(value: Double): String {
            val tenths = kotlin.math.round(value * 10.0).toLong()
            val whole = tenths / 10
            val frac = kotlin.math.abs(tenths % 10)
            return "$whole.$frac"
        }
    }
}
