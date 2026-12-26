package com.stmini.core.engine.reasoning

import com.stmini.core.model.ReasoningTemplateConfig

/** A reasoning delimiters pair equivalent to the active SillyTavern formatting template. */
data class ReasoningTemplate(val prefix: String = "\u003cthink\u003e", val suffix: String = "\u003c/think\u003e", val separator: String = "")
data class ParsedReasoning(val reasoning: String, val content: String, val matched: Boolean)
data class StreamingReasoning(val reasoning: String, val content: String, val isOpen: Boolean, val matched: Boolean)

/** Named reasoning template entry for the built-in catalog and user-defined additions. */
data class ReasoningTemplatePreset(
    val name: String,
    val template: ReasoningTemplate,
    val builtIn: Boolean = true,
)

/**
 * Catalog of modern model reasoning wrappers plus user-defined custom templates.
 * Parsing order is: explicit/selected template first, then built-ins, then custom templates.
 */
object ReasoningTemplateCatalog {
    const val DEEPSEEK_R1 = "DeepSeek R1"
    const val CLAUDE = "Claude"
    const val GEMINI_THOUGHT = "Gemini / Thought"
    const val BRACKETED = "Bracketed"
    const val CUSTOM = "Custom"
    const val DEFAULT_TEMPLATE_NAME = DEEPSEEK_R1

    val builtInTemplates: List<ReasoningTemplatePreset> = listOf(
        ReasoningTemplatePreset(DEEPSEEK_R1, ReasoningTemplate("\u003cthink\u003e", "\u003c/think\u003e")),
        ReasoningTemplatePreset(CLAUDE, ReasoningTemplate("\u003cthinking\u003e", "\u003c/thinking\u003e")),
        ReasoningTemplatePreset(GEMINI_THOUGHT, ReasoningTemplate("\u003cthought\u003e", "\u003c/thought\u003e")),
        ReasoningTemplatePreset(BRACKETED, ReasoningTemplate("[think]", "[/think]")),
        ReasoningTemplatePreset(CUSTOM, ReasoningTemplate("", "")),
    )

    fun preset(name: String, template: ReasoningTemplate, builtIn: Boolean = false): ReasoningTemplatePreset =
        ReasoningTemplatePreset(name, template, builtIn)

    fun isUsable(template: ReasoningTemplate): Boolean = template.prefix.isNotEmpty() && template.suffix.isNotEmpty()

    fun fromConfig(config: ReasoningTemplateConfig): ReasoningTemplate =
        ReasoningTemplate(config.prefix, config.suffix, config.separator)

    fun presets(customTemplates: List<ReasoningTemplateConfig> = emptyList()): List<ReasoningTemplatePreset> {
        val builtIns = builtInTemplates.filter { isUsable(it.template) }
        val custom = customTemplates.map {
            ReasoningTemplatePreset(it.name, fromConfig(it), builtIn = false)
        }
        return builtIns + custom
    }

    fun templateNames(customTemplates: List<ReasoningTemplateConfig> = emptyList()): List<String> =
        presets(customTemplates).map { it.name } + CUSTOM

    /** Resolves a selected template name against built-ins, then custom templates, then Custom fallback. */
    fun resolveByName(
        name: String,
        customTemplates: List<ReasoningTemplateConfig> = emptyList(),
        customTemplate: ReasoningTemplate? = null,
    ): ReasoningTemplate {
        val trimmed = name.trim()
        if (trimmed.equals(CUSTOM, ignoreCase = true)) {
            return customTemplate?.takeIf(::isUsable)
                ?: customTemplates.firstOrNull()?.let(::fromConfig)?.takeIf(::isUsable)
                ?: ReasoningTemplate()
        }
        customTemplates.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.let { config ->
            val template = fromConfig(config)
            if (isUsable(template)) return template
        }
        builtInTemplates.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.let { preset ->
            if (isUsable(preset.template)) return preset.template
        }
        return ReasoningTemplate()
    }

    fun resolve(
        name: String,
        customTemplates: List<ReasoningTemplateConfig> = emptyList(),
        customTemplate: ReasoningTemplate? = null,
    ): ReasoningTemplate = resolveByName(name, customTemplates, customTemplate)

    fun allTemplates(customTemplates: List<ReasoningTemplateConfig> = emptyList()): List<ReasoningTemplatePreset> =
        presets(customTemplates)

    /** Fallback templates in deterministic order, excluding the already-tried selected template. */
    fun fallbackTemplates(
        selected: ReasoningTemplate,
        customTemplates: List<ReasoningTemplateConfig> = emptyList(),
    ): List<ReasoningTemplate> {
        val candidates = LinkedHashSet<ReasoningTemplate>()
        builtInTemplates.forEach { if (isUsable(it.template)) candidates += it.template }
        customTemplates.forEach {
            val template = fromConfig(it)
            if (isUsable(template)) candidates += template
        }
        candidates.remove(selected)
        return candidates.toList()
    }
}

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

    /**
     * Multi-template parse: tries the user-selected template first; when it does not match and
     * [autoParse] is enabled, falls back through built-in presets and custom templates in order.
     */
    fun parseAuto(
        text: String,
        template: ReasoningTemplate = ReasoningTemplate(),
        customTemplates: List<ReasoningTemplateConfig> = emptyList(),
        autoParse: Boolean = true,
        strict: Boolean = true,
    ): ParsedReasoning {
        val primary = parse(text, template, strict)
        if (primary.matched || !autoParse) return primary
        for (candidate in ReasoningTemplateCatalog.fallbackTemplates(template, customTemplates)) {
            val parsed = parse(text, candidate, strict)
            if (parsed.matched) return parsed
        }
        return primary
    }

    /** Streaming counterpart of [parseAuto] supporting partially streamed open blocks. */
    fun parseStreamingAuto(
        text: String,
        template: ReasoningTemplate = ReasoningTemplate(),
        customTemplates: List<ReasoningTemplateConfig> = emptyList(),
        autoParse: Boolean = true,
        strict: Boolean = true,
    ): StreamingReasoning {
        val primary = parseStreaming(text, template, strict)
        if (primary.matched || !autoParse) return primary
        for (candidate in ReasoningTemplateCatalog.fallbackTemplates(template, customTemplates)) {
            val parsed = parseStreaming(text, candidate, strict)
            if (parsed.matched) return parsed
        }
        return primary
    }

    fun stripForPrompt(text: String, template: ReasoningTemplate = ReasoningTemplate(), addToPrompts: Boolean = false): String =
        if (addToPrompts) text else parse(text, template, strict = false).let { if (it.matched) it.content else text }

    /** Multi-template prompt stripping controlled by [stripReasoning] and [addToPrompts]. */
    fun stripForPromptAuto(
        text: String,
        template: ReasoningTemplate = ReasoningTemplate(),
        customTemplates: List<ReasoningTemplateConfig> = emptyList(),
        autoParse: Boolean = true,
        stripReasoning: Boolean = true,
        addToPrompts: Boolean = false,
    ): String {
        if (!stripReasoning || addToPrompts) return text
        val parsed = parseAuto(text, template, customTemplates, autoParse, strict = false)
        return if (parsed.matched) parsed.content else text
    }

    fun format(reasoning: String, content: String, template: ReasoningTemplate = ReasoningTemplate()): String =
        if (reasoning.isEmpty() || template.prefix.isEmpty() || template.suffix.isEmpty()) content
        else template.prefix + reasoning + template.suffix + template.separator + content
}
