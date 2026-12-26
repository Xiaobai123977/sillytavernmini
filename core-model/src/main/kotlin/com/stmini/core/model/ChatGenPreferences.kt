package com.stmini.core.model

import kotlinx.serialization.Serializable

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
    val streamRegexEnabled: Boolean = true,
    val streamRegexRules: List<StreamRegexRule> = emptyList(),
    val reasoningTemplateName: String = "DeepSeek R1",
    val customReasoningTemplates: List<ReasoningTemplateConfig> = emptyList(),
    val autoParseReasoning: Boolean = true,
    val showReasoning: Boolean = true,
    val hideReasoning: Boolean = false,
    val stripReasoningFromPrompt: Boolean = false,
    val autoRetryEnabled: Boolean = false,
    val autoRetryMaxAttempts: Int = 2,
    val autoRetryDelayMs: Long = 1500L,
    val completionSoundEnabled: Boolean = false,
    val groupAutoModeDelayMs: Long = 3000L,
    val groupAutoModeMaxTurns: Int = 20,
) {
    /** Convenience alias for the selected reasoning template name. */
    val reasoningTemplate: String get() = reasoningTemplateName
}

/**
 * Serializable streaming-regex rule shared by [ChatGenPreferences] and the pure-Kotlin
 * StreamRegex engine. Pattern follows SillyTavern `/pattern/flags` or plain regex syntax.
 */
@Serializable
data class StreamRegexRule(
    val id: String,
    val name: String = "",
    val pattern: String = "",
    val replacement: String = "",
    val enabled: Boolean = true,
    val automationId: String? = null,
    val triggerOncePerMessage: Boolean = true,
    val applyDisplayReplacement: Boolean = false,
    val minMatchLength: Int = 1,
)

/** Serializable user-defined reasoning wrapper template (prefix/suffix/separator). */
@Serializable
data class ReasoningTemplateConfig(
    val name: String,
    val prefix: String,
    val suffix: String,
    val separator: String = "",
)
