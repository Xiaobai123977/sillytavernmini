package com.stmini.core.engine.reasoning

/** A reasoning delimiters pair equivalent to the active SillyTavern formatting template. */
data class ReasoningTemplate(val prefix: String = "<think>", val suffix: String = "</think>", val separator: String = "")
data class ParsedReasoning(val reasoning: String, val content: String, val matched: Boolean)
data class StreamingReasoning(val reasoning: String, val content: String, val isOpen: Boolean, val matched: Boolean)

object ReasoningParser {
    /** Removes the first complete block. In strict mode the block must begin after whitespace. */
    fun parse(text: String, template: ReasoningTemplate = ReasoningTemplate(), strict: Boolean = true): ParsedReasoning {
        val start = if (strict) text.indexOf(template.prefix).takeIf { it >= 0 && text.substring(0, it).isBlank() } ?: -1 else text.indexOf(template.prefix)
        if (template.prefix.isEmpty() || template.suffix.isEmpty() || start < 0) return ParsedReasoning("", text, false)
        val bodyStart = start + template.prefix.length
        val end = text.indexOf(template.suffix, bodyStart)
        if (end < 0) return ParsedReasoning("", text, false)
        val reasoning = text.substring(bodyStart, end).trim()
        val content = (text.substring(0, start) + text.substring(end + template.suffix.length)).trim()
        return ParsedReasoning(reasoning, content, true)
    }

    /** Supports streaming open blocks by returning all text after the prefix as reasoning until the suffix arrives. */
    fun parseStreaming(text: String, template: ReasoningTemplate = ReasoningTemplate(), strict: Boolean = true): StreamingReasoning {
        val complete = parse(text, template, strict)
        if (complete.matched) return StreamingReasoning(complete.reasoning, complete.content, false, true)
        if (template.prefix.isEmpty() || template.suffix.isEmpty()) return StreamingReasoning("", text, false, false)
        val start = if (strict) text.indexOf(template.prefix).takeIf { it >= 0 && text.substring(0, it).isBlank() } ?: -1 else text.indexOf(template.prefix)
        if (start < 0) return StreamingReasoning("", text, false, false)
        val bodyStart = start + template.prefix.length
        val suffixStart = text.indexOf(template.suffix, bodyStart)
        if (suffixStart >= 0) return StreamingReasoning(text.substring(bodyStart, suffixStart).trim(), (text.substring(0, start) + text.substring(suffixStart + template.suffix.length)).trim(), false, true)
        return StreamingReasoning(text.substring(bodyStart).trim(), "", true, true)
    }

    fun stripForPrompt(text: String, template: ReasoningTemplate = ReasoningTemplate(), addToPrompts: Boolean = false): String =
        if (addToPrompts) text else parse(text, template, strict = false).let { if (it.matched) it.content else text }

    fun format(reasoning: String, content: String, template: ReasoningTemplate = ReasoningTemplate()): String =
        if (reasoning.isEmpty() || template.prefix.isEmpty() || template.suffix.isEmpty()) content
        else template.prefix + reasoning + template.suffix + template.separator + content
}
