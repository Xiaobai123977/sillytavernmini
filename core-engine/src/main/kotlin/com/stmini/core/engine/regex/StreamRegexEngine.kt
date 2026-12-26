package com.stmini.core.engine.regex

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import java.util.UUID
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Canonical serializable rule lives in core-model; re-exported here for engine-package callers. */
typealias StreamRegexRule = com.stmini.core.model.StreamRegexRule

/** Structured trigger emitted once a stream-regex rule matches streamed text. */
data class StreamRegexTriggerEvent(
    val ruleId: String,
    val ruleName: String,
    val automationId: String,
    val matchedText: String,
    val captures: List<String> = emptyList(),
)

/** Result of feeding a streaming delta or snapshot into [StreamRegexSession]. */
data class StreamRegexUpdateResult(
    val displayText: String,
    val triggers: List<StreamRegexTriggerEvent> = emptyList(),
    val rawText: String = "",
    val matchedRuleIds: List<String> = emptyList(),
)

/**
 * Stateful, pure-Kotlin incremental regex session for a single streamed assistant reply.
 *
 * [accept] appends an incremental delta; [update] replaces the accumulated snapshot (for hosts
 * that already keep the full draft). On every update:
 *  1. enabled rules with [StreamRegexRule.applyDisplayReplacement] rewrite the display text while
 *     leaving a trailing unclosed `<...` fragment untouched so partial tags are never corrupted;
 *  2. enabled rules with an [StreamRegexRule.automationId] emit [StreamRegexTriggerEvent]s. Rules
 *     with [StreamRegexRule.triggerOncePerMessage] fire at most once per message; others fire once
 *     per newly observed match.
 *
 * Regex compilation reuses [RegexEngine.compile]/[RegexEngine.run], so JS-style `/pattern/flags`
 * literals are translated by [JsRegexTranslator] for Android ICU4C compatibility.
 */
class StreamRegexSession(
    rules: List<StreamRegexRule>,
    enabled: Boolean = true,
) {
    private var currentRules: List<StreamRegexRule> = rules.toList()
    var enabled: Boolean = enabled

    private val buffer = StringBuilder()
    private val triggerOnceFired = mutableSetOf<String>()
    private val emittedMatchCounts = mutableMapOf<String, Int>()
    private val events = mutableListOf<StreamRegexTriggerEvent>()

    var displayText: String = ""
        private set
    val rawText: String
        get() = buffer.toString()
    val triggers: List<StreamRegexTriggerEvent>
        get() = events.toList()
    val triggeredEvents: List<StreamRegexTriggerEvent>
        get() = triggers
    val matchedRuleIds: List<String>
        get() = events.map { it.ruleId }.distinct()

    /** Appends an incremental delta and recomputes display text and trigger events. */
    fun accept(delta: String): StreamRegexUpdateResult {
        if (delta.isNotEmpty()) buffer.append(delta)
        return process()
    }

    fun onDelta(delta: String): StreamRegexUpdateResult = accept(delta)

    fun onToken(delta: String): StreamRegexUpdateResult = accept(delta)

    fun append(delta: String): StreamRegexUpdateResult = accept(delta)

    fun feed(delta: String): StreamRegexUpdateResult = accept(delta)

    fun onChunk(delta: String): StreamRegexUpdateResult = accept(delta)

    fun acceptDelta(delta: String): StreamRegexUpdateResult = accept(delta)

    fun process(delta: String): StreamRegexUpdateResult = accept(delta)

    /** Replaces the accumulated text with a cumulative snapshot of the message so far. */
    fun update(fullText: String): StreamRegexUpdateResult {
        buffer.setLength(0)
        buffer.append(fullText)
        return process()
    }

    fun snapshot(fullText: String): StreamRegexUpdateResult = update(fullText)

    fun finish(finalDelta: String = ""): StreamRegexUpdateResult =
        if (finalDelta.isNotEmpty()) accept(finalDelta) else process()

    fun replaceRules(rules: List<StreamRegexRule>) {
        currentRules = rules.toList()
        triggerOnceFired.clear()
        emittedMatchCounts.clear()
    }

    fun reset() {
        buffer.setLength(0)
        displayText = ""
        triggerOnceFired.clear()
        emittedMatchCounts.clear()
        events.clear()
    }

    private fun process(): StreamRegexUpdateResult {
        val raw = buffer.toString()
        displayText = if (!enabled) raw else renderDisplay(raw)
        val newEvents = mutableListOf<StreamRegexTriggerEvent>()
        if (enabled) {
            for (rule in currentRules) {
                if (!rule.enabled) continue
                val automationId = rule.automationId?.takeIf { it.isNotBlank() } ?: continue
                if (rule.pattern.isBlank()) continue
                val regex = RegexEngine.compile(rule.pattern) ?: continue
                val minLength = rule.minMatchLength.coerceAtLeast(0)
                val matches = regex.findAll(raw).filter { it.value.length >= minLength }.toList()
                if (matches.isEmpty()) continue
                if (rule.triggerOncePerMessage) {
                    if (rule.id in triggerOnceFired) continue
                    val match = matches.first()
                    triggerOnceFired += rule.id
                    val event = rule.toEvent(automationId, match)
                    events += event
                    newEvents += event
                } else {
                    val emitted = emittedMatchCounts[rule.id] ?: 0
                    if (matches.size <= emitted) continue
                    matches.drop(emitted).forEach { match ->
                        val event = rule.toEvent(automationId, match)
                        events += event
                        newEvents += event
                    }
                    emittedMatchCounts[rule.id] = matches.size
                }
            }
        }
        return StreamRegexUpdateResult(
            displayText = displayText,
            triggers = newEvents,
            rawText = raw,
            matchedRuleIds = newEvents.map { it.ruleId }.distinct(),
        )
    }

    private fun renderDisplay(raw: String): String {
        if (raw.isEmpty()) return raw
        val (stable, trailingPartial) = splitTrailingUnclosedTag(raw)
        var result = stable
        for (rule in currentRules) {
            if (!rule.enabled || !rule.applyDisplayReplacement) continue
            if (rule.pattern.isBlank()) continue
            result = RegexEngine.run(RegexScript(findRegex = rule.pattern, replaceString = rule.replacement), result)
        }
        return result + trailingPartial
    }

    private fun splitTrailingUnclosedTag(text: String): Pair<String, String> {
        val lastLt = text.lastIndexOf('<')
        if (lastLt < 0) return text to ""
        return if (text.indexOf('>', lastLt) == -1) text.substring(0, lastLt) to text.substring(lastLt) else text to ""
    }

    private fun StreamRegexRule.toEvent(automationId: String, match: MatchResult): StreamRegexTriggerEvent =
        StreamRegexTriggerEvent(
            ruleId = id,
            ruleName = name,
            automationId = automationId,
            matchedText = match.value,
            captures = match.groupValues.drop(1),
        )
}

/**
 * Pure-logic rule management backing the `/streamregex-add`, `/streamregex-update`,
 * `/streamregex-delete` and `/streamregex-list` slash commands.
 */
object StreamRegexRuleManager {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun add(rules: List<StreamRegexRule>, rule: StreamRegexRule): DomainResult<List<StreamRegexRule>> {
        if (rule.id.isBlank()) {
            return DomainResult.Err(DomainError.Validation("stream_regex_empty_id", "Stream regex id must not be blank"))
        }
        if (rules.any { it.id == rule.id }) {
            return DomainResult.Err(DomainError.Validation("stream_regex_duplicate_id", "A stream regex with ID '${rule.id}' already exists"))
        }
        validatePattern(rule.pattern)?.let { return DomainResult.Err(it) }
        if (rule.minMatchLength < 0) {
            return DomainResult.Err(DomainError.Validation("stream_regex_invalid_min_length", "minMatchLength must be >= 0"))
        }
        return DomainResult.Ok(rules + rule.copy(automationId = rule.automationId?.takeIf { it.isNotBlank() }))
    }

    fun add(
        rules: List<StreamRegexRule>,
        regex: String,
        automationId: String? = null,
        id: String? = null,
        name: String = "",
        replacement: String = "",
        enabled: Boolean = true,
        triggerOncePerMessage: Boolean = true,
        applyDisplayReplacement: Boolean = false,
        minMatchLength: Int = 1,
    ): DomainResult<List<StreamRegexRule>> {
        val resolvedId = id?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        return add(
            rules,
            StreamRegexRule(
                id = resolvedId,
                name = name,
                pattern = regex,
                replacement = replacement,
                enabled = enabled,
                automationId = automationId?.takeIf { it.isNotBlank() },
                triggerOncePerMessage = triggerOncePerMessage,
                applyDisplayReplacement = applyDisplayReplacement,
                minMatchLength = minMatchLength,
            ),
        )
    }

    fun update(
        rules: List<StreamRegexRule>,
        id: String,
        regex: String? = null,
        automationId: String? = null,
        name: String? = null,
        replacement: String? = null,
        enabled: Boolean? = null,
        triggerOncePerMessage: Boolean? = null,
        applyDisplayReplacement: Boolean? = null,
        minMatchLength: Int? = null,
    ): DomainResult<List<StreamRegexRule>> {
        val index = rules.indexOfFirst { it.id == id }
        if (index < 0) {
            return DomainResult.Err(DomainError.NotFound("stream_regex", id, "Stream regex not found: $id"))
        }
        if (regex != null) validatePattern(regex)?.let { return DomainResult.Err(it) }
        if (minMatchLength != null && minMatchLength < 0) {
            return DomainResult.Err(DomainError.Validation("stream_regex_invalid_min_length", "minMatchLength must be >= 0"))
        }
        val current = rules[index]
        val updated = current.copy(
            name = name ?: current.name,
            pattern = regex ?: current.pattern,
            replacement = replacement ?: current.replacement,
            enabled = enabled ?: current.enabled,
            automationId = if (automationId != null) automationId.takeIf { it.isNotBlank() } else current.automationId,
            triggerOncePerMessage = triggerOncePerMessage ?: current.triggerOncePerMessage,
            applyDisplayReplacement = applyDisplayReplacement ?: current.applyDisplayReplacement,
            minMatchLength = minMatchLength ?: current.minMatchLength,
        )
        return DomainResult.Ok(rules.toMutableList().also { it[index] = updated })
    }

    fun delete(rules: List<StreamRegexRule>, id: String): DomainResult<List<StreamRegexRule>> {
        if (rules.none { it.id == id }) {
            return DomainResult.Err(DomainError.NotFound("stream_regex", id, "Stream regex not found: $id"))
        }
        return DomainResult.Ok(rules.filterNot { it.id == id })
    }

    fun list(rules: List<StreamRegexRule>): List<StreamRegexRule> = rules.toList()

    fun listJson(rules: List<StreamRegexRule>): String = json.encodeToString(rules)

    /** Command-shaped aliases mirroring /streamregex-add, /streamregex-update, /streamregex-delete, /streamregex-list. */
    fun addCommand(
        rules: List<StreamRegexRule>,
        regex: String,
        automationId: String? = null,
        id: String? = null,
        name: String = "",
        replacement: String = "",
    ): DomainResult<List<StreamRegexRule>> = add(rules, regex, automationId, id, name, replacement)

    fun updateCommand(
        rules: List<StreamRegexRule>,
        id: String,
        regex: String? = null,
        automationId: String? = null,
        name: String? = null,
        replacement: String? = null,
        enabled: Boolean? = null,
    ): DomainResult<List<StreamRegexRule>> = update(rules, id, regex, automationId, name, replacement, enabled)

    fun deleteCommand(rules: List<StreamRegexRule>, id: String): DomainResult<List<StreamRegexRule>> = delete(rules, id)

    fun listCommand(rules: List<StreamRegexRule>): String = listJson(rules)

    fun decodeRules(raw: String): List<StreamRegexRule> =
        runCatching { json.decodeFromString<List<StreamRegexRule>>(raw) }.getOrDefault(emptyList())

    private fun validatePattern(pattern: String): DomainError? = when {
        pattern.isBlank() -> DomainError.Validation("stream_regex_empty_pattern", "Stream regex pattern must not be empty")
        RegexEngine.compile(pattern) == null ->
            DomainError.Validation("stream_regex_invalid_pattern", "Invalid stream regex pattern: $pattern")
        else -> null
    }
}
