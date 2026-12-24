package com.stmini.core.model

/** Pure Kotlin preferences for chat generation, prompt assembly, world info scanning, and UX behavior. */
data class ChatGenPreferences(
    val streamEnabled: Boolean = true,
    val maxContextTokens: Int = 8192,
    val defaultMaxResponseTokens: Int? = null,
    val defaultTemperature: Double? = null,
    val defaultTopP: Double? = null,
    val defaultTopK: Int? = null,
    val defaultPresencePenalty: Double? = null,
    val defaultFrequencyPenalty: Double? = null,
    val worldInfoScanDepth: Int = 4,
    val worldInfoTokenBudget: Int = 2048,
    val worldInfoRecursive: Boolean = true,
    val worldInfoCaseSensitive: Boolean = false,
    val worldInfoMatchWholeWords: Boolean = false,
    val worldInfoMaxRecursionSteps: Int = 4,
    val collapseThinkingByDefault: Boolean = true,
    val autoScrollOnSend: Boolean = true,
    val enterToSend: Boolean = false,
    val defaultGroupStrategy: GroupActivationStrategy = GroupActivationStrategy.NATURAL,
)
