package com.stmini.core.engine.tokenizer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SubwordTokenizerTest {

    @Test
    fun `handles empty string and English contractions, digits, and CamelCase accurately`() {
        for (family in TokenizerFamily.entries) {
            assertEquals(0, SubwordTokenizer.countTokens("", family))
        }

        // English contractions split cleanly like tiktoken
        assertEquals(2, SubwordTokenizer.countTokens("don't", TokenizerFamily.O200K_BASE))
        assertEquals(2, SubwordTokenizer.countTokens("they're", TokenizerFamily.O200K_BASE))
        assertEquals(2, SubwordTokenizer.countTokens("I've", TokenizerFamily.CL100K_BASE))
        assertEquals(2, SubwordTokenizer.countTokens("we'll", TokenizerFamily.CLAUDE))

        // Digits: 3-digit chunking for O200K/CL100K/LLAMA3/CLAUDE vs 1-digit for QWEN/DEEPSEEK/GEMINI/MISTRAL
        assertEquals(2, SubwordTokenizer.countTokens("123456", TokenizerFamily.O200K_BASE))
        assertEquals(2, SubwordTokenizer.countTokens("123456", TokenizerFamily.CL100K_BASE))
        assertEquals(2, SubwordTokenizer.countTokens("123456", TokenizerFamily.LLAMA3))
        assertEquals(6, SubwordTokenizer.countTokens("123456", TokenizerFamily.QWEN))
        assertEquals(6, SubwordTokenizer.countTokens("123456", TokenizerFamily.DEEPSEEK))
        assertEquals(6, SubwordTokenizer.countTokens("123456", TokenizerFamily.GEMINI))
        assertEquals(6, SubwordTokenizer.countTokens("123456", TokenizerFamily.MISTRAL))

        // CamelCase code identifiers produce more tokens than a simple short lowercase word
        val simpleWord = SubwordTokenizer.countTokens("hello", TokenizerFamily.O200K_BASE)
        val camelIdent = SubwordTokenizer.countTokens("getUserProfileName", TokenizerFamily.O200K_BASE)
        assertEquals(1, simpleWord)
        assertTrue(camelIdent >= 4, "Expected CamelCase identifier to split into >= 4 tokens, got $camelIdent")
    }

    @Test
    fun `calibrates Chinese CJK compression ratios across model families realistically`() {
        val chineseParagraph = "人工智能大语言模型在中文角色扮演与世界书检索中需要精准的词元预算控制，以避免上下文意外截断。"

        val qwen = SubwordTokenizer.countTokens(chineseParagraph, TokenizerFamily.QWEN)
        val deepseek = SubwordTokenizer.countTokens(chineseParagraph, TokenizerFamily.DEEPSEEK)
        val gemini = SubwordTokenizer.countTokens(chineseParagraph, TokenizerFamily.GEMINI)
        val o200k = SubwordTokenizer.countTokens(chineseParagraph, TokenizerFamily.O200K_BASE)
        val claude = SubwordTokenizer.countTokens(chineseParagraph, TokenizerFamily.CLAUDE)
        val llama3 = SubwordTokenizer.countTokens(chineseParagraph, TokenizerFamily.LLAMA3)
        val mistral = SubwordTokenizer.countTokens(chineseParagraph, TokenizerFamily.MISTRAL)
        val cl100k = SubwordTokenizer.countTokens(chineseParagraph, TokenizerFamily.CL100K_BASE)

        assertTrue(qwen <= deepseek, "Expected Qwen ($qwen) <= DeepSeek ($deepseek)")
        assertTrue(deepseek < gemini, "Expected DeepSeek ($deepseek) < Gemini ($gemini)")
        assertTrue(gemini <= o200k, "Expected Gemini ($gemini) <= o200k ($o200k)")
        assertTrue(o200k < claude, "Expected o200k ($o200k) < Claude ($claude)")
        assertTrue(claude < llama3, "Expected Claude ($claude) < Llama3 ($llama3)")
        assertTrue(llama3 <= mistral, "Expected Llama3 ($llama3) <= Mistral ($mistral)")
        assertTrue(mistral < cl100k, "Expected Mistral ($mistral) < cl100k ($cl100k)")
    }

    @Test
    fun `estimates multilingual scripts, JSON code, Emoji, and ESTIMATE fallback consistently`() {
        val samples = listOf(
            "Hello, world! This is a standard English sentence with numbers 2026 and contractions like it's.",
            "こんにちは世界！カタカナとひらがなと漢字の混在テスト。",
            "안녕하세요, 한국어 토큰 계산 테스트입니다.",
            "Привет мир! Проверка кириллицы.",
            "مرحبا بالعالم في اختبار الرموز.",
            """{"role": "assistant", "name": "Alice", "items": [1, 2, 3], "active": true}""",
            "Emoji test 😀🔥🚀👨‍👩‍👧‍👦🎉",
        )

        for (sample in samples) {
            for (family in TokenizerFamily.entries) {
                val count = SubwordTokenizer.countTokens(sample, family)
                assertTrue(count >= 1, "Expected >= 1 token for '$sample' under $family")
            }
        }

        // ESTIMATE matches SillyTavern guesstimate: ceil(utf8Bytes / 3.35)
        assertEquals(2, SubwordTokenizer.countTokens("hello", TokenizerFamily.ESTIMATE))
        assertEquals(2, SubwordTokenizer.countTokens("你好", TokenizerFamily.ESTIMATE))
        assertEquals(SubwordTokenizer.guesstimate("Hello 你好 🚀"), SubwordTokenizer.countTokens("Hello 你好 🚀", TokenizerFamily.ESTIMATE))
    }

    @Test
    fun `preserves monotonic growth as text segments are appended`() {
        val chunks = listOf(
            "System: ",
            "You are Alice, ",
            "an observant narrator. ",
            "你好，欢迎来到酒馆！",
            "現在の時刻は 12:34:56 です。",
            """ {"hp": 100, "mp": 50} """,
            "🚀✨ ",
            "Let's begin the adventure.",
        )

        for (family in TokenizerFamily.entries) {
            var acc = ""
            var prev = 0
            for (chunk in chunks) {
                acc += chunk
                val current = SubwordTokenizer.countTokens(acc, family)
                assertTrue(
                    current >= prev,
                    "Non-monotonic token count for $family: $current < $prev after appending '$chunk'",
                )
                prev = current
            }
        }
    }

    @Test
    fun `trims text bidirectionally within token limit without splitting UTF-16 surrogate pairs`() {
        val text = "Alpha beta gamma delta epsilon zeta eta theta iota kappa"
        val fullCount = SubwordTokenizer.countTokens(text, TokenizerFamily.O200K_BASE)
        assertTrue(fullCount > 5)

        // fromStart = false keeps prefix
        val keptPrefix = SubwordTokenizer.trimToTokens(text, maxTokens = 4, family = TokenizerFamily.O200K_BASE, fromStart = false)
        assertTrue(keptPrefix.startsWith("Alpha"))
        assertTrue(SubwordTokenizer.countTokens(keptPrefix, TokenizerFamily.O200K_BASE) <= 4)
        assertTrue(keptPrefix.length < text.length)

        // fromStart = true keeps suffix
        val keptSuffix = SubwordTokenizer.trimToTokens(text, maxTokens = 4, family = TokenizerFamily.O200K_BASE, fromStart = true)
        assertTrue(keptSuffix.endsWith("kappa"))
        assertTrue(SubwordTokenizer.countTokens(keptSuffix, TokenizerFamily.O200K_BASE) <= 4)
        assertTrue(keptSuffix.length < text.length)

        // Limit >= fullCount returns unchanged text; limit <= 0 returns empty
        assertEquals(text, SubwordTokenizer.trimToTokens(text, maxTokens = fullCount + 10, family = TokenizerFamily.O200K_BASE))
        assertEquals("", SubwordTokenizer.trimToTokens(text, maxTokens = 0, family = TokenizerFamily.O200K_BASE))
        assertEquals("", SubwordTokenizer.trimToTokens(text, maxTokens = -3, family = TokenizerFamily.O200K_BASE))

        // Emoji surrogate-pair safety in both directions
        val emojiText = "😀😁😂🤣😃😄😅😆"
        for (limit in 1..12) {
            val prefix = SubwordTokenizer.trimToTokens(emojiText, limit, TokenizerFamily.O200K_BASE, fromStart = false)
            val suffix = SubwordTokenizer.trimToTokens(emojiText, limit, TokenizerFamily.O200K_BASE, fromStart = true)
            assertValidUtf16(prefix)
            assertValidUtf16(suffix)
            assertTrue(SubwordTokenizer.countTokens(prefix, TokenizerFamily.O200K_BASE) <= limit)
            assertTrue(SubwordTokenizer.countTokens(suffix, TokenizerFamily.O200K_BASE) <= limit)
        }
    }

    private fun assertValidUtf16(s: String) {
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue(i + 1 < s.length && Character.isLowSurrogate(s[i + 1]), "Orphan high surrogate at $i in '$s'")
                i += 2
            } else {
                assertFalse(Character.isLowSurrogate(ch), "Orphan low surrogate at $i in '$s'")
                i++
            }
        }
    }
}
