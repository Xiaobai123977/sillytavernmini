package com.stmini.core.engine.facade

import com.stmini.core.model.CaptionConfig
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ImageCaptionClient
import com.stmini.core.model.MessageTranslateClient
import com.stmini.core.model.MessageTranslationEntry
import com.stmini.core.model.TranslateCaptionCodec
import com.stmini.core.model.TranslateCaptionSettings
import com.stmini.core.model.TranslateStateStore
import com.stmini.core.model.TranslationConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 非破坏性消息翻译 + 多模态图片反推服务。
 *
 * 绝不改写 ChatMessage.text 或 swipes：译文按 (chatId, messageId, swipeIndex, targetLanguage)
 * 键控存入独立缓存，并记录原文 sourceHash——原文被编辑后旧译文自动失效重译。
 * 展示开关也按 messageId 独立保存，切换“看原文/看译文”不会污染历史或 LLM 提示词。
 */
class TranslateAndCaptionService(
    private val translateClient: MessageTranslateClient,
    private val captionClient: ImageCaptionClient,
    private val stateStore: TranslateStateStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private val cache = LinkedHashMap<String, MessageTranslationEntry>()
    private val showingTranslation = HashSet<String>()
    private val editedMessageIds = HashSet<String>()

    @Volatile private var settings: TranslateCaptionSettings = TranslateCaptionSettings()

    val translationConfig: TranslationConfig get() = settings.translation
    val captionConfig: CaptionConfig get() = settings.caption

    /** 启动时恢复设置与翻译缓存（可选），并自动清理超限缓存。 */
    suspend fun restore() {
        mutex.withLock {
            settings = TranslateCaptionCodec.decodeSettings(stateStore.read())
        }
    }

    suspend fun saveTranslationConfig(config: TranslationConfig): DomainResult<TranslationConfig> = persist(
        settings.copy(translation = config)
    ).let { DomainResult.Ok(config) }

    suspend fun saveCaptionConfig(config: CaptionConfig): DomainResult<CaptionConfig> = persist(
        settings.copy(caption = config)
    ).let { DomainResult.Ok(config) }

    private suspend fun persist(next: TranslateCaptionSettings) {
        mutex.withLock {
            settings = next
            stateStore.write(TranslateCaptionCodec.encodeSettings(next))
        }
    }

    // ---------- 翻译 ----------

    private fun cacheKey(chatId: String, messageId: String, swipeIndex: Int, language: String) =
        "$chatId|$messageId|$swipeIndex|$language"

    /**
     * 翻译一条消息（非破坏性）：命中缓存且 sourceHash 一致时直接返回缓存；
     * forceRefresh=true 或原文已编辑时重新翻译。
     */
    suspend fun translateMessage(
        chatId: String,
        messageId: String,
        swipeIndex: Int,
        originalText: String,
        targetLanguageOverride: String? = null,
        forceRefresh: Boolean = false,
    ): DomainResult<MessageTranslationEntry> {
        if (originalText.isBlank()) {
            return DomainResult.Err(DomainError.Validation("translate_empty_text", "消息内容为空，无需翻译"))
        }
        if (originalText.length > TranslateCaptionCodec.MAX_TRANSLATE_INPUT_CHARS) {
            return DomainResult.Err(DomainError.Validation("translate_too_long", "消息超过翻译长度上限"))
        }
        val config = translationConfig
        if (!config.enabled) {
            return DomainResult.Err(DomainError.Validation("translate_disabled", "翻译功能未启用"))
        }
        val language = targetLanguageOverride?.trim()?.takeIf { it.isNotEmpty() } ?: config.normalizedTargetLanguage
        val hash = TranslateCaptionCodec.sourceHash(originalText)
        val key = cacheKey(chatId, messageId, swipeIndex, language)
        mutex.withLock {
            val cached = cache[key]
            if (!forceRefresh && cached != null && cached.sourceHash == hash) {
                return DomainResult.Ok(cached)
            }
        }
        when (val result = translateClient.translate(originalText, language, config)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> {
                val entry = MessageTranslationEntry(
                    chatId = chatId,
                    messageId = messageId,
                    swipeIndex = swipeIndex,
                    targetLanguage = language,
                    sourceHash = hash,
                    translatedText = result.value,
                    provider = config.provider,
                    updatedAtEpochMs = clock(),
                )
                mutex.withLock {
                    cache[key] = entry
                    editedMessageIds.remove(key)
                    trimCacheLocked()
                }
                return DomainResult.Ok(entry)
            }
        }
    }

    /** 自动翻译：配置开启且对应方向（swipeIndex<0 表示用户消息）时执行，否则静默跳过。 */
    suspend fun autoTranslateIfEnabled(
        chatId: String,
        messageId: String,
        swipeIndex: Int,
        originalText: String,
    ): DomainResult<MessageTranslationEntry?> {
        val config = translationConfig
        if (!config.enabled) return DomainResult.Ok(null)
        val incoming = swipeIndex >= 0
        if (incoming && !config.autoTranslateIncoming) return DomainResult.Ok(null)
        if (!incoming && !config.autoTranslateOutgoing) return DomainResult.Ok(null)
        return when (val r = translateMessage(chatId, messageId, swipeIndex, originalText)) {
            is DomainResult.Ok -> DomainResult.Ok(r.value)
            is DomainResult.Err -> DomainResult.Ok(null)
        }
    }

    /** 查询已有缓存（不做网络请求）；原文已编辑的条目返回 null。 */
    suspend fun cachedEntry(
        chatId: String,
        messageId: String,
        swipeIndex: Int,
        originalText: String,
        targetLanguageOverride: String? = null,
    ): MessageTranslationEntry? {
        val config = translationConfig
        val language = targetLanguageOverride?.trim()?.takeIf { it.isNotEmpty() } ?: config.normalizedTargetLanguage
        val hash = TranslateCaptionCodec.sourceHash(originalText)
        val key = cacheKey(chatId, messageId, swipeIndex, language)
        return mutex.withLock {
            val entry = cache[key] ?: return@withLock null
            if (entry.sourceHash != hash) {
                editedMessageIds.add(key)
                return@withLock null
            }
            entry
        }
    }

    suspend fun isEditedSinceTranslation(chatId: String, messageId: String, swipeIndex: Int, originalText: String): Boolean {
        val config = translationConfig
        val key = cacheKey(chatId, messageId, swipeIndex, config.normalizedTargetLanguage)
        return mutex.withLock {
            if (editedMessageIds.contains(key)) return@withLock true
            val entry = cache[key] ?: return@withLock false
            entry.sourceHash != TranslateCaptionCodec.sourceHash(originalText)
        }
    }

    // ---------- 每条消息展示开关 ----------

    suspend fun isShowingTranslation(chatId: String, messageId: String): Boolean = mutex.withLock {
        showingTranslation.contains("$chatId|$messageId")
    }
    suspend fun toggleShowTranslation(chatId: String, messageId: String): Boolean = mutex.withLock {
        val key = "$chatId|$messageId"
        if (showingTranslation.add(key)) true else { showingTranslation.remove(key); false }
    }

    suspend fun setShowTranslation(chatId: String, messageId: String, show: Boolean) {
        mutex.withLock {
            val key = "$chatId|$messageId"
            if (show) showingTranslation.add(key) else showingTranslation.remove(key)
        }
    }

    // ---------- 缓存清理 ----------

    /** 清空指定会话的全部翻译缓存与展示开关（删除/清空聊天时调用）。 */
    suspend fun clearChatTranslations(chatId: String) {
        mutex.withLock {
            val prefix = "$chatId|"
            cache.keys.removeAll { it.startsWith(prefix) }
            showingTranslation.removeAll { it.startsWith(prefix) }
            editedMessageIds.removeAll { it.startsWith(prefix) }
        }
    }

    private fun trimCacheLocked() {
        while (cache.size > MAX_CACHE_ENTRIES) {
            val eldest = cache.entries.iterator()
            cache.remove(eldest.next().key)
        }
    }

    // ---------- 图片反推 ----------

    /**
     * 需要时反推图片：模型已支持视觉或反推关闭时返回 null；
     * 否则调用视觉客户端并按 injectTemplate 格式化为 [图片内容描述: ...]。
     */
    suspend fun captionImageIfNeeded(
        imageBytes: ByteArray,
        mimeType: String,
        targetModelSupportsVision: Boolean,
    ): DomainResult<String?> {
        val config = captionConfig
        if (targetModelSupportsVision) return DomainResult.Ok(null)
        if (!config.enabled) return DomainResult.Ok(null)
        if (!config.autoCaptionWhenModelLacksVision) return DomainResult.Ok(null)
        if (imageBytes.isEmpty()) return DomainResult.Ok(null)
        return when (val r = captionClient.captionImage(imageBytes, mimeType, config)) {
            is DomainResult.Err -> r
            is DomainResult.Ok -> {
                val caption = r.value.caption.trim()
                if (caption.isEmpty()) {
                    DomainResult.Err(DomainError.Validation("caption_empty", "图片反推结果为空"))
                } else {
                    DomainResult.Ok(config.normalizedInjectTemplate.replace("{{caption}}", caption))
                }
            }
        }
    }

    // ---------- JSON 序列化辅助（备份/恢复用） ----------

    suspend fun encodeCache(): String = TranslateCaptionCodec.encodeEntries(
        mutex.withLock { cache.values.toList() },
    )

    /** 用 JSON 列表整体替换缓存（恢复备份时用），返回装载条数。 */
    suspend fun loadCache(entries: List<MessageTranslationEntry>): Int {
        mutex.withLock {
            cache.clear()
            entries.forEach { entry ->
                cache[cacheKey(entry.chatId, entry.messageId, entry.swipeIndex, entry.targetLanguage)] = entry
            }
            trimCacheLocked()
        }
        return entries.size
    }

    companion object {
        const val MAX_CACHE_ENTRIES = 500
    }
}
