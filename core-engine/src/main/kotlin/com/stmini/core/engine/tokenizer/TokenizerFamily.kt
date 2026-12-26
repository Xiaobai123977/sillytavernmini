package com.stmini.core.engine.tokenizer

/**
 * Supported modern LLM tokenizer families for STmini Android.
 *
 * Each family carries its canonical identifier, display label, and chat-message framing
 * overhead defaults so [TokenizerEngine] can compute consistent prompt and message budgets
 * without embedding multi-megabyte vocabulary binaries in the APK.
 */
enum class TokenizerFamily(
    val id: String,
    val displayName: String,
    val supportsBpeTable: Boolean = true,
) {
    /** OpenAI GPT-4o, GPT-4.1, GPT-4.5, GPT-5, o1, o3, o4, gpt-oss (200k vocab). */
    O200K_BASE("o200k_base", "OpenAI (o200k_base)"),

    /** OpenAI GPT-4, GPT-3.5-turbo, text-embedding-3 (100k vocab). */
    CL100K_BASE("cl100k_base", "OpenAI (cl100k_base)"),

    /** Anthropic Claude 3 / 3.5 / 3.7 / 4 (Sonnet, Opus, Haiku). */
    CLAUDE("claude", "Anthropic Claude"),

    /** Google Gemini 1.5 / 2.0 / 2.5 / 3, Gemma, LearnLM (256k SentencePiece). */
    GEMINI("gemini", "Google Gemini"),

    /** Meta Llama 3 / 3.1 / 3.2 / 3.3 / 4 (128k BPE). */
    LLAMA3("llama3", "Meta Llama 3"),

    /** Alibaba Qwen 2 / 2.5 / 3 / QwQ (152k BPE, high CJK compression). */
    QWEN("qwen", "Qwen"),

    /** DeepSeek V2 / V3 / R1 / Chat / Reasoner (128k BPE, high CJK compression). */
    DEEPSEEK("deepseek", "DeepSeek"),

    /** Mistral / Mixtral / Codestral / Pixtral / Nemo. */
    MISTRAL("mistral", "Mistral"),

    /** Generic UTF-8 byte-ratio fallback matching SillyTavern `guesstimate` (3.35 bytes/token). */
    ESTIMATE("estimate", "Estimate (UTF-8)", supportsBpeTable = false);

    /** Returns default chat-message framing token overhead for this tokenizer family. */
    fun defaultFramingOverhead(): ChatFramingOverhead = when (this) {
        O200K_BASE -> ChatFramingOverhead(
            tokensPerMessage = 3,
            tokensPerName = 1,
            replyPrimingTokens = 3,
            defaultImageTokens = 85,
        )
        CL100K_BASE -> ChatFramingOverhead(
            tokensPerMessage = 3,
            tokensPerName = 1,
            replyPrimingTokens = 3,
            defaultImageTokens = 85,
        )
        CLAUDE -> ChatFramingOverhead(
            tokensPerMessage = 4,
            tokensPerName = 1,
            replyPrimingTokens = 3,
            defaultImageTokens = 256,
        )
        GEMINI -> ChatFramingOverhead(
            tokensPerMessage = 3,
            tokensPerName = 1,
            replyPrimingTokens = 2,
            defaultImageTokens = 258,
        )
        LLAMA3 -> ChatFramingOverhead(
            tokensPerMessage = 4,
            tokensPerName = 1,
            replyPrimingTokens = 3,
            defaultImageTokens = 256,
        )
        QWEN -> ChatFramingOverhead(
            tokensPerMessage = 3,
            tokensPerName = 1,
            replyPrimingTokens = 3,
            defaultImageTokens = 256,
        )
        DEEPSEEK -> ChatFramingOverhead(
            tokensPerMessage = 3,
            tokensPerName = 1,
            replyPrimingTokens = 3,
            defaultImageTokens = 256,
        )
        MISTRAL -> ChatFramingOverhead(
            tokensPerMessage = 3,
            tokensPerName = 1,
            replyPrimingTokens = 3,
            defaultImageTokens = 256,
        )
        ESTIMATE -> ChatFramingOverhead(
            tokensPerMessage = 3,
            tokensPerName = 1,
            replyPrimingTokens = 3,
            defaultImageTokens = 256,
        )
    }

    companion object {
        /** Resolves a [TokenizerFamily] from a canonical id or common short alias. */
        fun fromId(raw: String?): TokenizerFamily? {
            val normalized = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return when (normalized) {
                "o200k_base", "o200k" -> O200K_BASE
                "cl100k_base", "cl100k" -> CL100K_BASE
                "claude", "anthropic" -> CLAUDE
                "gemini", "gemma", "google" -> GEMINI
                "llama3", "llama-3", "llama_3", "llama4", "llama-4" -> LLAMA3
                "qwen", "qwen2", "qwen2.5", "qwen3", "qwq" -> QWEN
                "deepseek", "deepseek-v3", "deepseek-r1" -> DEEPSEEK
                "mistral", "mixtral", "nemo", "tekken" -> MISTRAL
                "estimate", "guesstimate", "none", "fallback" -> ESTIMATE
                else -> entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) }
            }
        }
    }
}

/**
 * Per-message framing overhead used when counting chat-completion message arrays.
 *
 * Mirrors OpenAI ChatML framing (`3` per message, `1` per optional `name`, `3` reply priming),
 * legacy `gpt-3.5-turbo-0301` (`4` per message, `-1` per `name`, `3` reply priming), and
 * provider-specific image tile estimates.
 */
data class ChatFramingOverhead(
    val tokensPerMessage: Int,
    val tokensPerName: Int,
    val replyPrimingTokens: Int,
    val defaultImageTokens: Int,
) {
    companion object {
        fun forModel(family: TokenizerFamily, modelId: String? = null): ChatFramingOverhead {
            val normalized = modelId?.trim()?.lowercase().orEmpty()
            if (family == TokenizerFamily.CL100K_BASE && normalized.contains("gpt-3.5-turbo-0301")) {
                return ChatFramingOverhead(
                    tokensPerMessage = 4,
                    tokensPerName = -1,
                    replyPrimingTokens = 3,
                    defaultImageTokens = 85,
                )
            }
            return family.defaultFramingOverhead()
        }
    }
}
