package com.stmini.core.engine.tokenizer

import com.stmini.core.model.ProviderKind

/**
 * Routes a model identifier (with or without vendor prefixes such as `openai/`, `anthropic/`,
 * `google/`, `deepseek/`, `meta-llama/`, `qwen/`, `mistralai/` or OpenRouter `:free`/`:thinking`
 * suffixes) and optional [ProviderKind] hint to the appropriate [TokenizerFamily].
 */
object TokenizerModelMapper {

    /**
     * Resolves the best [TokenizerFamily] for [modelId].
     *
     * Priority:
     * 1. [overrideFamily] if explicitly supplied.
     * 2. Explicit family id matches (e.g. `"o200k_base"`, `"cl100k_base"`).
     * 3. Model-name pattern matching (specific models before generic prefixes).
     * 4. Vendor prefix in `vendor/model` identifiers (e.g. `openai/...`, `anthropic/...`).
     * 5. [providerHint] fallback (`ANTHROPIC` -> [TokenizerFamily.CLAUDE], `GEMINI` -> [TokenizerFamily.GEMINI]).
     * 6. [TokenizerFamily.ESTIMATE] generic fallback.
     */
    fun resolve(
        modelId: String?,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
    ): TokenizerFamily {
        if (overrideFamily != null) return overrideFamily

        val trimmed = modelId?.trim()?.lowercase().orEmpty()
        if (trimmed.isEmpty()) {
            return fallbackForProvider(providerHint)
        }

        // Direct family id override passed as model string
        TokenizerFamily.fromId(trimmed)?.let { return it }

        val slashIndex = trimmed.lastIndexOf('/')
        val vendor = if (slashIndex > 0) trimmed.substring(0, slashIndex) else ""
        val afterSlash = if (slashIndex >= 0 && slashIndex + 1 < trimmed.length) {
            trimmed.substring(slashIndex + 1)
        } else {
            trimmed
        }
        val baseModel = stripModelVariantSuffix(afterSlash)

        // 1. OpenAI O200K_BASE (GPT-4o / GPT-4.1 / GPT-4.5 / GPT-5 / o1 / o3 / o4 / gpt-oss)
        if (isO200kModel(baseModel)) {
            return TokenizerFamily.O200K_BASE
        }

        // 2. OpenAI CL100K_BASE (GPT-4 / GPT-3.5 / text-embedding-3 / ada-002)
        if (isCl100kModel(baseModel)) {
            return TokenizerFamily.CL100K_BASE
        }

        // 3. Anthropic Claude (Claude 3 / 3.5 / 3.7 / 4 / Sonnet / Opus / Haiku)
        if (isClaudeModel(baseModel, vendor)) {
            return TokenizerFamily.CLAUDE
        }

        // 4. Google Gemini / Gemma / LearnLM
        if (isGeminiModel(baseModel, vendor)) {
            return TokenizerFamily.GEMINI
        }

        // 5. DeepSeek (V2 / V3 / R1 / Chat / Reasoner)
        if (isDeepSeekModel(baseModel, vendor)) {
            return TokenizerFamily.DEEPSEEK
        }

        // 6. Qwen (Qwen 2 / 2.5 / 3 / QwQ / QvQ / Tongyi)
        if (isQwenModel(baseModel, vendor)) {
            return TokenizerFamily.QWEN
        }

        // 7. Meta Llama 3 / 3.1 / 3.2 / 3.3 / 4
        if (isLlama3Model(baseModel, vendor)) {
            return TokenizerFamily.LLAMA3
        }

        // 8. Mistral / Mixtral / Codestral / Pixtral / Nemo
        if (isMistralModel(baseModel, vendor)) {
            return TokenizerFamily.MISTRAL
        }

        // 9. Vendor prefix fallback when model name is novel
        vendorFallback(vendor)?.let { return it }

        // 10. Provider kind hint fallback
        return fallbackForProvider(providerHint)
    }

    private fun stripModelVariantSuffix(model: String): String {
        val colon = model.indexOf(':')
        return if (colon > 0) model.substring(0, colon) else model
    }

    private fun isO200kModel(model: String): Boolean {
        if (model.contains("o200k") ||
            model.contains("gpt-4o") ||
            model.contains("chatgpt-4o") ||
            model.contains("gpt-4.1") ||
            model.contains("gpt-4.5") ||
            model.contains("gpt-5") ||
            model.contains("gpt-6") ||
            model.contains("gpt-oss")
        ) {
            return true
        }
        return hasDelimitedToken(model, "o1") ||
            hasDelimitedToken(model, "o3") ||
            hasDelimitedToken(model, "o4")
    }

    private fun isCl100kModel(model: String): Boolean {
        return model.contains("cl100k") ||
            model.contains("gpt-4") ||
            model.contains("gpt-3.5") ||
            model.contains("gpt-35") ||
            model.contains("text-embedding-3") ||
            model.contains("text-embedding-ada-002")
    }

    private fun isClaudeModel(model: String, vendor: String): Boolean {
        if (model.contains("claude")) return true
        if (vendor == "anthropic" || vendor.endsWith("/anthropic")) return true
        return hasDelimitedToken(model, "sonnet") ||
            hasDelimitedToken(model, "opus") ||
            hasDelimitedToken(model, "haiku")
    }

    private fun isGeminiModel(model: String, vendor: String): Boolean {
        return model.contains("gemini") ||
            model.contains("gemma") ||
            model.contains("learnlm") ||
            vendor == "google" ||
            vendor.endsWith("/google")
    }

    private fun isDeepSeekModel(model: String, vendor: String): Boolean {
        if (model.contains("deepseek") ||
            model.contains("mai-ds") ||
            model.contains("sonar-reasoning") ||
            model.contains("r1-1776")
        ) {
            return true
        }
        return vendor == "deepseek" || vendor.endsWith("/deepseek")
    }

    private fun isQwenModel(model: String, vendor: String): Boolean {
        if (model.contains("qwen") ||
            model.contains("qwq") ||
            model.contains("qvq") ||
            model.contains("tongyi")
        ) {
            return true
        }
        return vendor == "qwen" || vendor.endsWith("/qwen")
    }

    private fun isLlama3Model(model: String, vendor: String): Boolean {
        if (model.contains("llama-3") ||
            model.contains("llama3") ||
            model.contains("llama_3") ||
            model.contains("llama-4") ||
            model.contains("llama4") ||
            model.contains("llama_4") ||
            model.startsWith("l3-") ||
            model.startsWith("l3.") ||
            model.contains("hermes-3") ||
            model.contains("hermes-4")
        ) {
            return true
        }
        if ((vendor == "meta-llama" || vendor.endsWith("/meta-llama")) && !model.contains("llama-2") && !model.contains("llama2")) {
            return true
        }
        return false
    }

    private fun isMistralModel(model: String, vendor: String): Boolean {
        return model.contains("mistral") ||
            model.contains("mixtral") ||
            model.contains("codestral") ||
            model.contains("pixtral") ||
            model.contains("ministral") ||
            model.contains("devstral") ||
            model.contains("magistral") ||
            hasDelimitedToken(model, "nemo") ||
            vendor == "mistralai" ||
            vendor.endsWith("/mistralai")
    }

    private fun vendorFallback(vendor: String): TokenizerFamily? {
        if (vendor.isEmpty()) return null
        val tail = vendor.substringAfterLast('/')
        return when (tail) {
            "openai" -> TokenizerFamily.O200K_BASE
            "anthropic" -> TokenizerFamily.CLAUDE
            "google" -> TokenizerFamily.GEMINI
            "deepseek" -> TokenizerFamily.DEEPSEEK
            "qwen" -> TokenizerFamily.QWEN
            "meta-llama" -> TokenizerFamily.LLAMA3
            "mistralai", "mistral" -> TokenizerFamily.MISTRAL
            else -> null
        }
    }

    private fun fallbackForProvider(providerHint: ProviderKind?): TokenizerFamily = when (providerHint) {
        ProviderKind.ANTHROPIC -> TokenizerFamily.CLAUDE
        ProviderKind.GEMINI -> TokenizerFamily.GEMINI
        ProviderKind.OPENAI_COMPATIBLE, null -> TokenizerFamily.ESTIMATE
    }

    /**
     * Checks whether [token] appears in [text] bounded by start/end or model-name delimiters
     * (`-`, `_`, `.`, `/`, `:`), preventing false positives like `"pro1"` matching `"o1"`.
     */
    private fun hasDelimitedToken(text: String, token: String): Boolean {
        var idx = text.indexOf(token)
        while (idx >= 0) {
            val leftOk = idx == 0 || isModelDelimiter(text[idx - 1])
            val rightIdx = idx + token.length
            val rightOk = rightIdx == text.length || isModelDelimiter(text[rightIdx])
            if (leftOk && rightOk) return true
            idx = text.indexOf(token, idx + 1)
        }
        return false
    }

    private fun isModelDelimiter(ch: Char): Boolean =
        ch == '-' || ch == '_' || ch == '.' || ch == '/' || ch == ':' || ch == ' '
}
