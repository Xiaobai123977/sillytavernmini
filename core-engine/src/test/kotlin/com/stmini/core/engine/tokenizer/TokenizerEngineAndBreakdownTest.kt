package com.stmini.core.engine.tokenizer

import com.stmini.core.model.AttachmentKind
import com.stmini.core.model.ImageDimensions
import com.stmini.core.model.LlmAttachmentPart
import com.stmini.core.model.LlmMessage
import com.stmini.core.model.ProviderKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TokenizerEngineAndBreakdownTest {

    @Test
    fun `computes chat message framing overhead, name tokens, legacy 0301 quirk, and image estimates`() {
        val engine = TokenizerEngine()

        // Empty list -> 0
        assertEquals(0, engine.countMessages(emptyList(), modelId = "gpt-4o"))

        // Single OpenAI o200k message: 3 (msg) + 1 ("user") + 1 ("hello") + 3 (priming) = 8
        val baseMsg = listOf(LlmMessage(role = "user", content = "hello"))
        assertEquals(8, engine.countMessages(baseMsg, modelId = "gpt-4o"))
        assertEquals(5, engine.countMessages(baseMsg, modelId = "gpt-4o", includeReplyPriming = false))

        // With name="Alice": +1 ("Alice") +1 (tokensPerName) = 10
        val namedMsg = listOf(LlmMessage(role = "user", content = "hello", name = "Alice"))
        assertEquals(10, engine.countMessages(namedMsg, modelId = "gpt-4o"))

        // Legacy gpt-3.5-turbo-0301: 4 (msg) + 1 ("user") + 1 ("hello") + 1 ("Alice") - 1 (tokensPerName) + 3 (priming) = 9
        assertEquals(9, engine.countMessages(namedMsg, modelId = "gpt-3.5-turbo-0301"))

        // Image attachments add provider-calibrated image token overhead
        val imgAttachment = LlmAttachmentPart.ofReference(
            attachmentId = "img-1",
            kind = AttachmentKind.IMAGE,
            mimeType = "image/png",
            fileName = "portrait.png",
            sizeBytes = 12345L,
            fallbackText = "",
        )
        val withImage = listOf(LlmMessage(role = "user", content = "hello", attachments = listOf(imgAttachment)))
        assertEquals(8 + 85, engine.countMessages(withImage, modelId = "gpt-4o"))
        assertEquals(7 + 258, engine.countMessages(withImage, modelId = "google/gemini-2.5-pro"))

        // High-detail image dimensions for OpenAI (1024x1024 -> scaled to 768x768 -> 2x2 tiles = 85 + 4*170 = 765)
        val dimensioned = listOf(
            ChatMessageTokenInput(
                role = "user",
                content = "hello",
                imageCount = 1,
                imageDimensions = listOf(ImageDimensions(1024, 1024)),
            ),
        )
        assertEquals(8 + 765, engine.countChatMessages(dimensioned, modelId = "gpt-4o"))
    }

    @Test
    fun `switches seamlessly to exact BPE table, invalidates cache, and trims exact tokens`() {
        val engine = TokenizerEngine()

        // Prime cache with default SubwordTokenizer
        val subwordCount = engine.countTokens("aaab", modelId = "gpt-4o")
        assertTrue(subwordCount >= 1)
        assertFalse(engine.hasExactBpeTable(TokenizerFamily.O200K_BASE))
        assertNull(engine.encodeTokens("aaab", TokenizerFamily.O200K_BASE))

        // Register a tiny exact .tiktoken vocabulary where "a"=0, "b"=1, "aa"=2, "ab"=3
        // So "aaab" encodes to ["aa", "ab"] = [2, 3] (2 exact tokens)
        val table = """
            YQ== 0
            Yg== 1
            YWE= 2
            YWI= 3
        """.trimIndent()
        engine.registerBpeTableFromTiktoken(TokenizerFamily.O200K_BASE, table)

        assertTrue(engine.hasExactBpeTable(TokenizerFamily.O200K_BASE))
        assertEquals(2, engine.countTokens("aaab", modelId = "gpt-4o"))
        val encoded = engine.encodeTokens("aaab", TokenizerFamily.O200K_BASE)
        assertNotNull(encoded)
        assertEquals("aaab", engine.decodeTokens(encoded!!, TokenizerFamily.O200K_BASE))

        // Bidirectional exact BPE trimming
        assertEquals("aa", engine.trimTextToTokens("aaab", maxTokens = 1, modelId = "gpt-4o", fromStart = false))
        assertEquals("ab", engine.trimTextToTokens("aaab", maxTokens = 1, modelId = "gpt-4o", fromStart = true))

        // ESTIMATE family rejects BPE table registration
        assertThrows(IllegalArgumentException::class.java) {
            engine.registerBpeTableFromTiktoken(TokenizerFamily.ESTIMATE, table)
        }

        // Unregistering reverts to SubwordTokenizer and invalidates cache
        engine.unregisterBpeTable(TokenizerFamily.O200K_BASE)
        assertFalse(engine.hasExactBpeTable(TokenizerFamily.O200K_BASE))
        assertEquals(subwordCount, engine.countTokens("aaab", modelId = "gpt-4o"))
    }

    @Test
    fun `provides TokenCounter adapters for PromptManager and WorldInfoEngine`() {
        val engine = TokenizerEngine()

        val textCounter = engine.asTokenCounter("deepseek/deepseek-r1")
        val promptCounter = engine.asPromptTokenCounter("deepseek/deepseek-r1")
        val wiCounter = engine.asWorldInfoTokenCounter("deepseek/deepseek-r1")

        val sample = "世界书条目的精准预算计算测试 12345"
        val direct = engine.countTokens(sample, modelId = "deepseek/deepseek-r1")
        assertEquals(direct, textCounter.count(sample))
        assertEquals(direct, promptCounter.count(sample))
        assertEquals(direct, wiCounter.count(sample))

        // Second+ calls hit cache
        assertTrue(engine.cacheStats().hits >= 3L)
    }

    @Test
    fun `builds ItemizedPromptBreakdown with category totals, budget accounting, and readable summary`() {
        val engine = TokenizerEngine()

        val sections = listOf(
            PromptSectionInput("main", "Main Prompt", PromptTokenCategory.SYSTEM_PROMPT, "system", "You are a helpful roleplay partner."),
            PromptSectionInput("persona", "Persona", PromptTokenCategory.PERSONA, "system", "User is a traveler."),
            PromptSectionInput("charDesc", "Description", PromptTokenCategory.CHARACTER_DESCRIPTION, "system", "Alice has silver hair."),
            PromptSectionInput("charPers", "Personality", PromptTokenCategory.CHARACTER_PERSONALITY, "system", "Curious and calm."),
            PromptSectionInput("scenario", "Scenario", PromptTokenCategory.CHARACTER_SCENARIO, "system", "A rainy evening at the tavern."),
            PromptSectionInput("wi-1", "Lore: Tavern", PromptTokenCategory.WORLD_INFO, "system", "The Lantern Tavern sits at the harbor."),
            PromptSectionInput("wi-2", "Lore: Magic", PromptTokenCategory.WORLD_INFO, "system", "Runes glow faintly in the mist."),
            PromptSectionInput("an", "Author's Note", PromptTokenCategory.AUTHORS_NOTE, "system", "Keep the tone atmospheric."),
            PromptSectionInput("ex", "Examples", PromptTokenCategory.EXAMPLES, "system", "Alice: Welcome in."),
            PromptSectionInput("msg-1", "Turn 1", PromptTokenCategory.CHAT_HISTORY, "user", "Hello Alice!"),
            PromptSectionInput("msg-2", "Turn 2", PromptTokenCategory.CHAT_HISTORY, "assistant", "Good evening, traveler."),
            PromptSectionInput("post", "Post-History", PromptTokenCategory.POST_HISTORY, "system", "Stay in character."),
            PromptSectionInput("inj", "Slash Inject", PromptTokenCategory.INJECT, "system", "Mention the rain."),
            PromptSectionInput("mem", "Recall", PromptTokenCategory.MEMORY, "system", "Met yesterday at the docks."),
            PromptSectionInput("misc", "Misc", PromptTokenCategory.OTHER, "system", "Extra tag."),
        )

        val breakdown = engine.buildBreakdown(
            sections = sections,
            modelId = "anthropic/claude-sonnet-4",
            contextLimit = 4096,
            maxResponseTokens = 512,
            providerHint = ProviderKind.ANTHROPIC,
            includeChatFraming = true,
            trimmedHistoryMessages = 2,
        )

        assertEquals("anthropic/claude-sonnet-4", breakdown.modelId)
        assertEquals(TokenizerFamily.CLAUDE, breakdown.tokenizerFamily)
        assertFalse(breakdown.usedExactBpe)
        assertEquals(sections.size, breakdown.items.size)
        assertEquals(PromptTokenCategory.entries.size, breakdown.categoryTotals.size)
        assertEquals(breakdown.items.sumOf { it.tokenCount } + breakdown.framingTokens, breakdown.totalTokens)
        assertEquals(4096 - 512, breakdown.availableBudget)
        assertEquals(breakdown.availableBudget - breakdown.totalTokens, breakdown.remainingTokens)
        assertEquals(0, breakdown.overflowTokens)
        assertFalse(breakdown.isOverBudget)
        assertEquals(2, breakdown.trimmedHistoryMessages)
        assertTrue(breakdown.framingTokens > 0)
        assertTrue(breakdown.categoryPercentage(PromptTokenCategory.WORLD_INFO) > 0.0)

        // World Info aggregated across wi-1 and wi-2
        val wiSum = breakdown.items.filter { it.category == PromptTokenCategory.WORLD_INFO }.sumOf { it.tokenCount }
        assertEquals(wiSum, breakdown.categoryTotals[PromptTokenCategory.WORLD_INFO])

        val summary = breakdown.formatSummary()
        assertTrue(summary.contains("anthropic/claude-sonnet-4"))
        assertTrue(summary.contains("Anthropic Claude"))
        assertTrue(summary.contains("World Info"))
        assertTrue(summary.contains("Trimmed history: 2"))

        // Over-budget scenario reports zero remaining and positive overflow
        val tight = engine.buildBreakdown(
            sections = sections,
            modelId = "gpt-4o",
            contextLimit = 30,
            maxResponseTokens = 10,
            includeChatFraming = false,
        )
        assertTrue(tight.isOverBudget)
        assertEquals(0, tight.remainingTokens)
        assertEquals(tight.totalTokens - 20, tight.overflowTokens)
        assertTrue(tight.formatSummary().contains("overflow="))

        // Identifier mapping helper sanity check
        assertEquals(PromptTokenCategory.SYSTEM_PROMPT, PromptTokenCategory.fromPromptIdentifier("main"))
        assertEquals(PromptTokenCategory.WORLD_INFO, PromptTokenCategory.fromPromptIdentifier("worldInfoBefore"))
        assertEquals(PromptTokenCategory.WORLD_INFO, PromptTokenCategory.fromPromptIdentifier("worldInfoDepth:0"))
        assertEquals(PromptTokenCategory.POST_HISTORY, PromptTokenCategory.fromPromptIdentifier("jailbreak"))
        assertEquals(PromptTokenCategory.INJECT, PromptTokenCategory.fromPromptIdentifier("inject:ephemeral"))
        assertEquals(PromptTokenCategory.OTHER, PromptTokenCategory.fromPromptIdentifier("custom_block"))
    }
}
