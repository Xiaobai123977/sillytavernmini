package com.stmini.core.engine.tokenizer

import com.stmini.core.model.ProviderKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TokenizerModelMapperTest {

    @Test
    fun `routes modern OpenAI o200k and cl100k model families accurately`() {
        val o200kModels = listOf(
            "gpt-4o",
            "gpt-4o-mini",
            "chatgpt-4o-latest",
            "openai/gpt-4o-2024-11-20",
            "gpt-4.1",
            "gpt-4.1-mini",
            "gpt-4.5-preview",
            "gpt-5",
            "openai/gpt-5-mini",
            "o1",
            "o1-preview",
            "o1-mini",
            "openai/o3",
            "o3-mini",
            "openai/o4-mini:high",
            "gpt-oss-120b",
        )
        for (model in o200kModels) {
            assertEquals(TokenizerFamily.O200K_BASE, TokenizerModelMapper.resolve(model), "Expected O200K_BASE for $model")
        }

        val cl100kModels = listOf(
            "gpt-4",
            "gpt-4-turbo",
            "gpt-4-0613",
            "openai/gpt-4-32k",
            "gpt-3.5-turbo",
            "gpt-3.5-turbo-0301",
            "azure/gpt-35-turbo",
            "text-embedding-3-small",
            "text-embedding-3-large",
        )
        for (model in cl100kModels) {
            assertEquals(TokenizerFamily.CL100K_BASE, TokenizerModelMapper.resolve(model), "Expected CL100K_BASE for $model")
        }
    }

    @Test
    fun `routes Claude Gemini Llama3 Qwen DeepSeek and Mistral with OpenRouter prefixes and tags`() {
        val cases = mapOf(
            "claude-3-5-sonnet-20241022" to TokenizerFamily.CLAUDE,
            "claude-3-7-sonnet-latest" to TokenizerFamily.CLAUDE,
            "anthropic/claude-sonnet-4" to TokenizerFamily.CLAUDE,
            "anthropic/claude-opus-4:thinking" to TokenizerFamily.CLAUDE,
            "claude-haiku-4-5" to TokenizerFamily.CLAUDE,
            "gemini-1.5-pro" to TokenizerFamily.GEMINI,
            "gemini-2.0-flash" to TokenizerFamily.GEMINI,
            "google/gemini-2.5-pro-preview" to TokenizerFamily.GEMINI,
            "google/gemini-3-pro" to TokenizerFamily.GEMINI,
            "gemma-3-27b-it" to TokenizerFamily.GEMINI,
            "meta-llama/llama-3-70b-instruct" to TokenizerFamily.LLAMA3,
            "meta-llama/llama-3.1-405b-instruct" to TokenizerFamily.LLAMA3,
            "meta-llama/llama-3.2-11b-vision-instruct" to TokenizerFamily.LLAMA3,
            "meta-llama/llama-3.3-70b-instruct:free" to TokenizerFamily.LLAMA3,
            "meta-llama/llama-4-maverick" to TokenizerFamily.LLAMA3,
            "qwen2-72b-instruct" to TokenizerFamily.QWEN,
            "qwen/qwen-2.5-72b-instruct" to TokenizerFamily.QWEN,
            "qwen/qwen3-235b-a22b" to TokenizerFamily.QWEN,
            "qwen/qwq-32b:free" to TokenizerFamily.QWEN,
            "deepseek-chat" to TokenizerFamily.DEEPSEEK,
            "deepseek-reasoner" to TokenizerFamily.DEEPSEEK,
            "deepseek/deepseek-v3" to TokenizerFamily.DEEPSEEK,
            "deepseek/deepseek-r1:free" to TokenizerFamily.DEEPSEEK,
            "mistral-large-latest" to TokenizerFamily.MISTRAL,
            "mistralai/mixtral-8x22b-instruct" to TokenizerFamily.MISTRAL,
            "codestral-latest" to TokenizerFamily.MISTRAL,
            "mistralai/pixtral-large-2411" to TokenizerFamily.MISTRAL,
            "mistralai/mistral-nemo" to TokenizerFamily.MISTRAL,
        )

        for ((model, expected) in cases) {
            assertEquals(expected, TokenizerModelMapper.resolve(model), "Failed mapping for $model")
        }
    }

    @Test
    fun `respects explicit override, provider hints, and avoids false substring matches`() {
        // Explicit override always wins
        assertEquals(
            TokenizerFamily.QWEN,
            TokenizerModelMapper.resolve("openai/gpt-4o", ProviderKind.ANTHROPIC, TokenizerFamily.QWEN),
        )

        // Provider hint fallback when model is blank or unknown
        assertEquals(TokenizerFamily.CLAUDE, TokenizerModelMapper.resolve("", ProviderKind.ANTHROPIC))
        assertEquals(TokenizerFamily.CLAUDE, TokenizerModelMapper.resolve("custom-proxy-model", ProviderKind.ANTHROPIC))
        assertEquals(TokenizerFamily.GEMINI, TokenizerModelMapper.resolve(null, ProviderKind.GEMINI))
        assertEquals(TokenizerFamily.ESTIMATE, TokenizerModelMapper.resolve("custom-local-model", ProviderKind.OPENAI_COMPATIBLE))
        assertEquals(TokenizerFamily.ESTIMATE, TokenizerModelMapper.resolve(null, null))

        // Avoid false-positive o1/o3/o4 matches inside unrelated words
        assertEquals(TokenizerFamily.ESTIMATE, TokenizerModelMapper.resolve("my-pro1-finetune"))
        assertEquals(TokenizerFamily.ESTIMATE, TokenizerModelMapper.resolve("hero3-chat"))
        assertEquals(TokenizerFamily.ESTIMATE, TokenizerModelMapper.resolve("macro4-instruct"))

        // Vendor prefix fallback for novel models
        assertEquals(TokenizerFamily.O200K_BASE, TokenizerModelMapper.resolve("openai/future-next-model"))
        assertEquals(TokenizerFamily.DEEPSEEK, TokenizerModelMapper.resolve("deepseek/v4-preview"))
    }

    @Test
    fun `parses TokenizerFamily canonical ids and aliases`() {
        assertEquals(TokenizerFamily.O200K_BASE, TokenizerFamily.fromId("o200k_base"))
        assertEquals(TokenizerFamily.CL100K_BASE, TokenizerFamily.fromId("CL100K"))
        assertEquals(TokenizerFamily.QWEN, TokenizerFamily.fromId("qwen2"))
        assertEquals(TokenizerFamily.GEMINI, TokenizerFamily.fromId("gemma"))
        assertEquals(TokenizerFamily.ESTIMATE, TokenizerFamily.fromId("guesstimate"))
        assertNull(TokenizerFamily.fromId("nonexistent-tokenizer"))
        assertNull(TokenizerFamily.fromId("   "))
    }
}
