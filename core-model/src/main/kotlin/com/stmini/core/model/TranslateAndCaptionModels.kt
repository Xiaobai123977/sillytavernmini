package com.stmini.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 翻译引擎类型：Google 免费接口（零密钥）/ 当前聊天 LLM / 自定义 OpenAI 兼容接口。 */
enum class TranslateProviderKind { GOOGLE_FREE, LLM_ACTIVE, OPENAI_COMPATIBLE }

/** 多模态图片反推（Caption）来源类型。 */
enum class CaptionProviderKind { OPENAI_COMPATIBLE_VISION, ACTIVE_VISION_POOL }

/** 非破坏性消息翻译配置：翻译结果与原文分离存储，绝不改写 ChatMessage.text。 */
@Serializable
data class TranslationConfig(
    val enabled: Boolean = true,
    val provider: TranslateProviderKind = TranslateProviderKind.GOOGLE_FREE,
    val targetLanguage: String = "zh-CN",
    val autoTranslateIncoming: Boolean = false,
    val autoTranslateOutgoing: Boolean = false,
    val showBothOriginalAndTranslation: Boolean = false,
    val customBaseUrl: String = "",
    val customModel: String = "",
    val customPrompt: String = "",
) {
    val normalizedTargetLanguage: String
        get() = targetLanguage.trim().ifBlank { "zh-CN" }
}

/** 单条消息的一次翻译结果缓存条目，按 (chatId, messageId, swipeIndex, targetLanguage) 键控。 */
@Serializable
data class MessageTranslationEntry(
    val chatId: String,
    val messageId: String,
    val swipeIndex: Int,
    val targetLanguage: String,
    val sourceHash: String,
    val translatedText: String,
    val provider: TranslateProviderKind,
    val updatedAtEpochMs: Long,
)

/** 多模态图片反推配置。 */
@Serializable
data class CaptionConfig(
    val enabled: Boolean = false,
    val autoCaptionWhenModelLacksVision: Boolean = true,
    val provider: CaptionProviderKind = CaptionProviderKind.ACTIVE_VISION_POOL,
    val promptTemplate: String = "请用简洁准确的中文描述这张图片的主要内容、人物、场景和文字信息，供后续角色扮演对话参考。",
    val customBaseUrl: String = "",
    val customModel: String = "",
    val maxTokens: Int = 300,
    val injectTemplate: String = "[图片内容描述: {{caption}}]",
) {
    val normalizedMaxTokens: Int get() = maxTokens.coerceIn(16, 4096)
    val normalizedInjectTemplate: String get() = injectTemplate.ifBlank { "[图片内容描述: {{caption}}]" }
}

/** 一次图片反推的结果。 */
data class CaptionResult(
    val caption: String,
    val model: String,
    val elapsedMs: Long,
)

/** 翻译与图片反推的组合设置，作为一个运行时文档持久化。 */
@Serializable
data class TranslateCaptionSettings(
    val translation: TranslationConfig = TranslationConfig(),
    val caption: CaptionConfig = CaptionConfig(),
)

/** 翻译文本 -> 视觉模型接口（OpenAI 多模态 Chat Completions）。 */
interface MessageTranslateClient {
    suspend fun translate(
        text: String,
        targetLanguage: String,
        config: TranslationConfig,
        apiKey: String? = null,
    ): DomainResult<String>
}

/** 图片反推接口（多模态视觉模型）。 */
interface ImageCaptionClient {
    suspend fun captionImage(
        imageBytes: ByteArray,
        mimeType: String,
        config: CaptionConfig,
        apiKey: String? = null,
    ): DomainResult<CaptionResult>
}

/** 翻译/反推设置的小型持久化边界：纯 JVM，实现可挂到 RuntimeStateStore 或内存。 */
interface TranslateStateStore {
    suspend fun read(): String?
    suspend fun write(json: String)
}

/** 默认内存实现（个人应用，重启即恢复默认值）。 */
class InMemoryTranslateStateStore : TranslateStateStore {
    private val lock = Any()
    private var json: String? = null
    override suspend fun read(): String? = synchronized(lock) { json }
    override suspend fun write(json: String) { synchronized(lock) { this.json = json } }
}

object TranslateCaptionCodec {
    const val SETTINGS_DOC_KEY = "stmini_translate_caption_config"
    const val MAX_TRANSLATE_INPUT_CHARS = 60_000
    const val TRANSLATE_CHUNK_CHARS = 3_000
    const val MAX_CAPTION_BYTES = 10 * 1024 * 1024
    const val DEFAULT_GOOGLE_ENDPOINT_BASE = "https://translate.googleapis.com"

    /** 保留 Markdown 格式与占位符、只输出译文的翻译系统提示词。 */
    const val DEFAULT_TRANSLATE_SYSTEM_PROMPT =
        "你是一个专业的翻译引擎。请将用户给出的内容完整翻译为目标语言，只输出译文本身，" +
            "不要解释、不要添加任何说明或前后缀。必须原样保留 Markdown 格式、换行、列表结构，" +
            "以及 {{xxx}}、<<xxx>>、[[xxx]] 等占位符与代码块内容。"

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encodeSettings(settings: TranslateCaptionSettings): String = json.encodeToString(TranslateCaptionSettings.serializer(), settings)

    fun decodeSettings(raw: String?): TranslateCaptionSettings {
        if (raw.isNullOrBlank()) return TranslateCaptionSettings()
        return runCatching { json.decodeFromString(TranslateCaptionSettings.serializer(), raw) }
            .getOrDefault(TranslateCaptionSettings())
    }

    fun encodeEntries(entries: List<MessageTranslationEntry>): String =
        json.encodeToString(kotlinx.serialization.builtins.ListSerializer(MessageTranslationEntry.serializer()), entries)

    fun decodeEntries(raw: String?): List<MessageTranslationEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(MessageTranslationEntry.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    /** 原文内容 SHA-256 摘要，用于编辑后自动失效旧翻译。 */
    fun sourceHash(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format("%02x", it) }
    }

    /** 目标语言代码 -> 展示名（未知代码原样返回）。 */
    fun languageLabel(language: String): String = when (language.trim().lowercase()) {
        "zh-cn", "zh-hans" -> "简体中文"
        "zh-tw", "zh-hant" -> "繁體中文"
        "en", "en-us" -> "English"
        "ja", "jp" -> "日本語"
        "ko", "kr" -> "한국어"
        else -> language.trim().ifEmpty { "zh-CN" }
    }
}
