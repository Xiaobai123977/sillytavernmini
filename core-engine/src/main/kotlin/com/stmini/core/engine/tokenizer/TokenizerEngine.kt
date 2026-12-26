package com.stmini.core.engine.tokenizer

import com.stmini.core.engine.prompt.TokenCounter as PromptTokenCounter
import com.stmini.core.engine.worldinfo.TokenCounter as WorldInfoTokenCounter
import com.stmini.core.model.AttachmentKind
import com.stmini.core.model.ImageDimensions
import com.stmini.core.model.LlmMessage
import com.stmini.core.model.ProviderKind
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/** Lightweight functional interface for counting tokens in plain text. */
fun interface TextTokenCounter {
    fun count(text: String): Int
}

/**
 * Input model for counting a chat message's token footprint including optional speaker `name`
 * and image attachments.
 */
data class ChatMessageTokenInput(
    val role: String,
    val content: String,
    val name: String? = null,
    val imageCount: Int = 0,
    val imageDimensions: List<ImageDimensions> = emptyList(),
)

/**
 * Unified, thread-safe tokenizer engine for STmini Android.
 *
 * Combines:
 * - [TokenizerModelMapper] for routing model IDs & provider hints to [TokenizerFamily].
 * - Opt-in exact [BpeRankEncoder] tables (loaded at runtime from `.tiktoken` streams if desired).
 * - Zero-weight built-in [SubwordTokenizer] for high-precision offline estimation & trimming.
 * - [TokenCountCache] bounded LRU cache for fast PromptManager & WorldInfo budget loops.
 * - [ItemizedPromptBreakdown] assembly for prompt inspectors & `/tokens`.
 */
class TokenizerEngine(
    private val cache: TokenCountCache = TokenCountCache(),
) {
    private data class RegisteredTable(
        val encoder: BpeRankEncoder,
        val version: Long,
    )

    private val bpeTables = ConcurrentHashMap<TokenizerFamily, RegisteredTable>()
    private val tableVersionSeq = AtomicLong(1L)

    /** Resolves the effective [TokenizerFamily] for [modelId], [providerHint], and [overrideFamily]. */
    fun resolveFamily(
        modelId: String? = null,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
    ): TokenizerFamily = TokenizerModelMapper.resolve(modelId, providerHint, overrideFamily)

    /** Registers a pre-built [BpeRankEncoder] for [family] and invalidates stale cache entries. */
    fun registerBpeTable(family: TokenizerFamily, encoder: BpeRankEncoder) {
        require(family.supportsBpeTable) { "Tokenizer family $family does not support BPE tables" }
        val version = tableVersionSeq.incrementAndGet()
        bpeTables[family] = RegisteredTable(encoder, version)
        cache.invalidateFamily(family)
    }

    /** Parses a `.tiktoken` table string, registers it for [family], and returns the encoder. */
    fun registerBpeTableFromTiktoken(
        family: TokenizerFamily,
        tiktokenText: String,
        specialTokens: Map<String, Int> = emptyMap(),
        preTokenize: Boolean = true,
    ): BpeRankEncoder {
        val encoder = BpeRankEncoder.parseTiktoken(tiktokenText, specialTokens, preTokenize)
        registerBpeTable(family, encoder)
        return encoder
    }

    /** Removes any registered BPE table for [family], falling back to [SubwordTokenizer]. */
    fun unregisterBpeTable(family: TokenizerFamily) {
        if (bpeTables.remove(family) != null) {
            cache.invalidateFamily(family)
        }
    }

    /** Returns `true` if an exact [BpeRankEncoder] is currently registered for [family]. */
    fun hasExactBpeTable(family: TokenizerFamily): Boolean = bpeTables.containsKey(family)

    /** Counts tokens in [text] for the resolved [TokenizerFamily], using the LRU cache. */
    fun countTokens(
        text: String,
        modelId: String? = null,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
    ): Int {
        val family = resolveFamily(modelId, providerHint, overrideFamily)
        return countTokens(text, family)
    }

    /** Counts tokens in [text] directly for [family], using the LRU cache. */
    fun countTokens(text: String, family: TokenizerFamily): Int {
        if (text.isEmpty()) return 0
        val table = bpeTables[family]
        val version = table?.version ?: 0L
        return cache.getOrPut(family, text, version) {
            table?.encoder?.countTokens(text) ?: SubwordTokenizer.countTokens(text, family)
        }
    }

    /** Encodes [text] into exact BPE token IDs if a table is registered for [family], else `null`. */
    fun encodeTokens(
        text: String,
        family: TokenizerFamily,
        allowSpecialTokens: Boolean = false,
    ): IntArray? = bpeTables[family]?.encoder?.encode(text, allowSpecialTokens)

    /** Decodes exact BPE [tokens] back to text if a table is registered for [family], else `null`. */
    fun decodeTokens(tokens: IntArray, family: TokenizerFamily): String? =
        bpeTables[family]?.encoder?.decode(tokens)

    /**
     * Counts total tokens for a list of [LlmMessage]s, including per-message framing overhead,
     * optional `name` field overhead, image attachments, and optional reply priming tokens.
     */
    fun countMessages(
        messages: List<LlmMessage>,
        modelId: String? = null,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
        includeReplyPriming: Boolean = true,
    ): Int {
        if (messages.isEmpty()) return 0
        val inputs = messages.map { msg ->
            val imageCount = msg.attachments.count { it.kind == AttachmentKind.IMAGE }
            val extraFallback = msg.attachments
                .filter { it.kind != AttachmentKind.IMAGE && it.fallbackText.isNotEmpty() }
                .joinToString("\n") { it.fallbackText }
            val combinedContent = if (extraFallback.isEmpty()) {
                msg.content
            } else if (msg.content.isEmpty()) {
                extraFallback
            } else {
                "${msg.content}\n$extraFallback"
            }
            ChatMessageTokenInput(
                role = msg.role,
                content = combinedContent,
                name = msg.name,
                imageCount = imageCount,
            )
        }
        return countChatMessages(
            messages = inputs,
            modelId = modelId,
            providerHint = providerHint,
            overrideFamily = overrideFamily,
            includeReplyPriming = includeReplyPriming,
        )
    }

    /**
     * Counts total tokens for structured [ChatMessageTokenInput] messages, including per-message
     * role framing, optional `name` overhead, image token estimates, and reply priming tokens.
     */
    fun countChatMessages(
        messages: List<ChatMessageTokenInput>,
        modelId: String? = null,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
        includeReplyPriming: Boolean = true,
    ): Int {
        if (messages.isEmpty()) return 0
        val family = resolveFamily(modelId, providerHint, overrideFamily)
        val overhead = ChatFramingOverhead.forModel(family, modelId)
        var total = 0

        for (msg in messages) {
            total += overhead.tokensPerMessage
            if (msg.role.isNotEmpty()) {
                total += countTokens(msg.role, family)
            }
            if (msg.content.isNotEmpty()) {
                total += countTokens(msg.content, family)
            }
            if (!msg.name.isNullOrEmpty()) {
                total += countTokens(msg.name, family) + overhead.tokensPerName
            }
            total += estimateMessageImageTokens(family, overhead, msg.imageCount, msg.imageDimensions)
        }

        if (includeReplyPriming) {
            total += overhead.replyPrimingTokens
        }
        return total.coerceAtLeast(0)
    }

    /**
     * Trims [text] to fit within [maxTokens] for the resolved model/family.
     *
     * Uses exact BPE token slicing + decoding when a [BpeRankEncoder] is registered for the
     * resolved family; otherwise uses [SubwordTokenizer.trimToTokens].
     *
     * - [fromStart] = `false` (default): trims excess tokens from the end (keeps prefix).
     * - [fromStart] = `true`: trims excess tokens from the start (keeps suffix).
     */
    fun trimTextToTokens(
        text: String,
        maxTokens: Int,
        modelId: String? = null,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
        fromStart: Boolean = false,
    ): String {
        val family = resolveFamily(modelId, providerHint, overrideFamily)
        return trimTextToTokens(text, maxTokens, family, fromStart)
    }

    /** Family-direct overload of [trimTextToTokens]. */
    fun trimTextToTokens(
        text: String,
        maxTokens: Int,
        family: TokenizerFamily,
        fromStart: Boolean = false,
    ): String {
        if (text.isEmpty() || maxTokens <= 0) return ""
        val table = bpeTables[family]
        if (table != null) {
            val encoded = table.encoder.encode(text)
            if (encoded.size <= maxTokens) return text
            val sliced = if (!fromStart) {
                encoded.copyOfRange(0, maxTokens)
            } else {
                encoded.copyOfRange(encoded.size - maxTokens, encoded.size)
            }
            return table.encoder.decode(sliced)
        }
        return SubwordTokenizer.trimToTokens(
            text = text,
            maxTokens = maxTokens,
            family = family,
            fromStart = fromStart,
        )
    }

    /** Adapts this engine to [TextTokenCounter] bound to a specific model/provider configuration. */
    fun asTokenCounter(
        modelId: String? = null,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
    ): TextTokenCounter {
        val family = resolveFamily(modelId, providerHint, overrideFamily)
        return TextTokenCounter { text -> countTokens(text, family) }
    }

    /** Adapts this engine directly to [PromptTokenCounter] (`PromptManager`) for seamless Batch 3 wiring. */
    fun asPromptTokenCounter(
        modelId: String? = null,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
    ): PromptTokenCounter {
        val family = resolveFamily(modelId, providerHint, overrideFamily)
        return PromptTokenCounter { text -> countTokens(text, family) }
    }

    /** Adapts this engine directly to [WorldInfoTokenCounter] (`WorldInfoEngine`) for seamless Batch 3 wiring. */
    fun asWorldInfoTokenCounter(
        modelId: String? = null,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
    ): WorldInfoTokenCounter {
        val family = resolveFamily(modelId, providerHint, overrideFamily)
        return WorldInfoTokenCounter { text -> countTokens(text, family) }
    }

    /**
     * Builds an [ItemizedPromptBreakdown] by counting every supplied [PromptSectionInput] section
     * under the resolved tokenizer family and computing per-category subtotals and remaining budget.
     */
    fun buildBreakdown(
        sections: List<PromptSectionInput>,
        modelId: String = "",
        contextLimit: Int,
        maxResponseTokens: Int = 0,
        providerHint: ProviderKind? = null,
        overrideFamily: TokenizerFamily? = null,
        includeChatFraming: Boolean = true,
        trimmedHistoryMessages: Int = 0,
    ): ItemizedPromptBreakdown {
        val family = resolveFamily(modelId, providerHint, overrideFamily)
        val overhead = ChatFramingOverhead.forModel(family, modelId)
        val usedExactBpe = hasExactBpeTable(family)
        val items = ArrayList<PromptTokenItem>(sections.size)
        var framingTokens = 0

        for (section in sections) {
            var sectionTokens = countTokens(section.content, family)
            if (section.imageCount > 0) {
                sectionTokens += section.imageCount * overhead.defaultImageTokens
            }
            if (!section.nameField.isNullOrEmpty()) {
                sectionTokens += countTokens(section.nameField, family)
                if (includeChatFraming) {
                    framingTokens += overhead.tokensPerName
                }
            }
            if (includeChatFraming) {
                framingTokens += overhead.tokensPerMessage
                if (section.role.isNotEmpty()) {
                    framingTokens += countTokens(section.role, family)
                }
            }
            items.add(
                PromptTokenItem(
                    id = section.id,
                    name = section.name,
                    category = section.category,
                    role = section.role,
                    tokenCount = sectionTokens,
                    charCount = section.content.length,
                    sourceType = section.sourceType,
                ),
            )
        }

        if (includeChatFraming && sections.isNotEmpty()) {
            framingTokens += overhead.replyPrimingTokens
        }

        return ItemizedPromptBreakdown.fromItems(
            modelId = modelId,
            tokenizerFamily = family,
            usedExactBpe = usedExactBpe,
            items = items,
            contextLimit = contextLimit,
            maxResponseTokens = maxResponseTokens,
            framingTokens = framingTokens.coerceAtLeast(0),
            trimmedHistoryMessages = trimmedHistoryMessages,
        )
    }

    /** Returns LRU cache statistics for diagnostics. */
    fun cacheStats(): TokenCountCache.CacheStats = cache.stats()

    /** Clears all cached token counts. */
    fun clearCache(resetStats: Boolean = false) = cache.clear(resetStats)

    private fun estimateMessageImageTokens(
        family: TokenizerFamily,
        overhead: ChatFramingOverhead,
        imageCount: Int,
        dimensions: List<ImageDimensions>,
    ): Int {
        if (dimensions.isEmpty() && imageCount <= 0) return 0
        var total = 0
        for (dim in dimensions) {
            total += estimateSingleImageTokens(family, overhead, dim)
        }
        val remainingCount = (imageCount - dimensions.size).coerceAtLeast(0)
        total += remainingCount * overhead.defaultImageTokens
        return total
    }

    private fun estimateSingleImageTokens(
        family: TokenizerFamily,
        overhead: ChatFramingOverhead,
        dim: ImageDimensions,
    ): Int {
        val w = dim.width.coerceAtLeast(1)
        val h = dim.height.coerceAtLeast(1)
        return when (family) {
            TokenizerFamily.O200K_BASE, TokenizerFamily.CL100K_BASE -> {
                // OpenAI vision high-detail tiling: scale within 2048x2048, shortest side <= 768, 512px tiles
                var sw = w.toDouble()
                var sh = h.toDouble()
                val maxSide = maxOf(sw, sh)
                if (maxSide > 2048.0) {
                    val scale = 2048.0 / maxSide
                    sw *= scale
                    sh *= scale
                }
                val minSide = minOf(sw, sh)
                if (minSide > 768.0) {
                    val scale = 768.0 / minSide
                    sw *= scale
                    sh *= scale
                }
                val tiles = ceil(sw / 512.0).toInt() * ceil(sh / 512.0).toInt()
                85 + 170 * maxOf(1, tiles)
            }
            TokenizerFamily.CLAUDE -> {
                // Anthropic image formula: roughly (width * height) / 750, capped around 1600 tokens
                ((w.toLong() * h.toLong()) / 750L).toInt().coerceIn(85, 1600)
            }
            TokenizerFamily.GEMINI -> 258
            else -> overhead.defaultImageTokens
        }
    }
}
