package com.stmini.core.llm

import com.stmini.core.model.CaptionConfig
import com.stmini.core.model.CaptionProviderKind
import com.stmini.core.model.CaptionResult
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ImageCaptionClient
import com.stmini.core.model.LlmErrorCode
import com.stmini.core.model.MessageTranslateClient
import com.stmini.core.model.TranslateCaptionCodec
import com.stmini.core.model.TranslateProviderKind
import com.stmini.core.model.TranslationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * OkHttp 翻译 + 多模态图片反推客户端。
 *
 * 翻译支持三种来源：Google 免费接口（零密钥）、自定义 OpenAI 兼容接口、以及由宿主注入的
 * 当前活跃 LLM 委托（LLM_ACTIVE）。图片反推支持自定义视觉接口与宿主注入的视觉模型池委托。
 * 纯 JVM 实现，OkHttp + kotlinx.serialization，零新增依赖。
 */
class OkHttpTranslateAndCaptionClient(
    okHttpClient: OkHttpClient = OkHttpClient.Builder().build(),
    private val googleEndpointBase: String = TranslateCaptionCodec.DEFAULT_GOOGLE_ENDPOINT_BASE,
    private val llmDelegate: (suspend (systemPrompt: String, userPrompt: String) -> DomainResult<String>)? = null,
    private val visionPoolDelegate: (suspend (imageBytes: ByteArray, mimeType: String, prompt: String, maxTokens: Int) -> DomainResult<CaptionResult>)? = null,
) : MessageTranslateClient, ImageCaptionClient {

    private val client = okHttpClient.newBuilder()
        .callTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    // ---------- 翻译 ----------

    override suspend fun translate(
        text: String,
        targetLanguage: String,
        config: TranslationConfig,
        apiKey: String?,
    ): DomainResult<String> = withContext(Dispatchers.IO) {
        if (!config.enabled) return@withContext failure("翻译功能未启用", code = LlmErrorCode.BAD_REQUEST)
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return@withContext failure("翻译内容为空", code = LlmErrorCode.BAD_REQUEST)
        if (cleaned.length > TranslateCaptionCodec.MAX_TRANSLATE_INPUT_CHARS) {
            return@withContext failure("翻译内容超过 ${TranslateCaptionCodec.MAX_TRANSLATE_INPUT_CHARS} 字符上限", code = LlmErrorCode.BAD_REQUEST)
        }
        val lang = targetLanguage.trim().ifBlank { "zh-CN" }
        try {
            when (config.provider) {
                TranslateProviderKind.GOOGLE_FREE -> translateGoogleFree(cleaned, lang)
                TranslateProviderKind.OPENAI_COMPATIBLE -> translateOpenAiCompatible(cleaned, lang, config, apiKey)
                TranslateProviderKind.LLM_ACTIVE -> {
                    val delegate = llmDelegate
                        ?: return@withContext failure("未接入当前聊天模型翻译委托", code = LlmErrorCode.UNCONFIGURED)
                    val systemPrompt = TranslateCaptionCodec.DEFAULT_TRANSLATE_SYSTEM_PROMPT
                    val userPrompt = buildString {
                        append("请将以下内容翻译为 ")
                        append(lang)
                        append("：\n\n")
                        append(cleaned)
                    }
                    when (val r = delegate(systemPrompt, userPrompt)) {
                        is DomainResult.Ok -> {
                            val out = r.value.trim()
                            if (out.isEmpty()) failure("翻译结果为空") else DomainResult.Ok(out)
                        }
                        is DomainResult.Err -> r
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        } catch (error: Exception) {
            failure(error.message ?: "翻译请求失败")
        }
    }

    /** Google 免费接口：长文本按段落切块后顺序翻译，拼接还原。 */
    private suspend fun translateGoogleFree(text: String, lang: String): DomainResult<String> {
        val chunks = chunkText(text, TranslateCaptionCodec.TRANSLATE_CHUNK_CHARS)
        val parts = ArrayList<String>(chunks.size)
        for (chunk in chunks) {
            when (val r = translateGoogleFreeChunk(chunk, lang)) {
                is DomainResult.Ok -> parts += r.value
                is DomainResult.Err -> return r
            }
        }
        return DomainResult.Ok(parts.joinToString("\n"))
    }

    private suspend fun translateGoogleFreeChunk(chunk: String, lang: String): DomainResult<String> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(chunk, "UTF-8")
        val url = "$googleEndpointBase/translate_a/single?client=gtx&sl=auto&tl=$lang&dt=t&q=$encoded"
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            val bodyText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                return@withContext failure("Google 翻译接口返回 HTTP ${response.code}: ${bodyText.take(200)}", response.code)
            }
            parseGoogleFreeResponse(bodyText)
        }
    }

    /** 解析嵌套数组 [["译文", "原文", ...], ...]，按句段顺序拼接。 */
    internal fun parseGoogleFreeResponse(body: String): DomainResult<String> {
        val root = runCatching { json.parseToJsonElement(body).jsonArray }.getOrNull()
            ?: return failure("Google 翻译响应格式不正确")
        if (root.isEmpty()) return failure("Google 翻译响应为空")
        val segments = root[0] as? JsonArray
            ?: return failure("Google 翻译响应缺少结果数组")
        val out = StringBuilder()
        for (segment in segments) {
            val arr = segment as? JsonArray ?: continue
            val piece = (arr.getOrNull(0) as? JsonPrimitive)?.content ?: continue
            out.append(piece)
        }
        val text = out.toString().trim()
        if (text.isEmpty()) return failure("未从 Google 翻译响应解析到译文")
        return DomainResult.Ok(text)
    }

    private suspend fun translateOpenAiCompatible(
        text: String,
        lang: String,
        config: TranslationConfig,
        apiKey: String?,
    ): DomainResult<String> {
        val base = config.customBaseUrl.trim().trimEnd('/')
        if (base.isEmpty()) return failure("请先在设置中填写自定义翻译接口地址", code = LlmErrorCode.UNCONFIGURED)
        val systemPrompt = config.customPrompt.trim().ifBlank { TranslateCaptionCodec.DEFAULT_TRANSLATE_SYSTEM_PROMPT }
        val userPrompt = "请将以下内容翻译为 $lang：\n\n$text"
        val model = config.customModel.trim().ifBlank { "gpt-4o-mini" }
        return chatCompletionText(base, model, systemPrompt, userPrompt, apiKey)
    }

    /** 统一 OpenAI /chat/completions 文本调用：空密钥时省略 Authorization 头（本地服务可用）。 */
    private suspend fun chatCompletionText(
        base: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        apiKey: String?,
        maxTokens: Int? = null,
    ): DomainResult<String> = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                }
            }
            put("stream", false)
            if (maxTokens != null) put("max_tokens", maxTokens)
        }.toString()
        val builder = Request.Builder()
            .url("$base/chat/completions")
            .post(payload.toRequestBody(JSON_MEDIA))
        if (!apiKey.isNullOrBlank()) builder.header("Authorization", "Bearer $apiKey")
        try {
            client.newCall(builder.build()).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext failure("翻译/反推接口返回 HTTP ${response.code}: ${bodyText.take(300)}", response.code)
                }
                extractAssistantContent(bodyText)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            failure(error.message ?: "网络请求失败")
        }
    }

    internal fun extractAssistantContent(body: String): DomainResult<String> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return failure("响应不是合法的 JSON 对象")
        val error = root["error"] as? JsonObject
        if (error != null) {
            val message = (error["message"] as? JsonPrimitive)?.content ?: "接口返回错误"
            return failure(message.take(300))
        }
        val choices = root["choices"] as? JsonArray ?: return failure("响应缺少 choices 数组")
        val first = choices.firstOrNull() as? JsonObject ?: return failure("choices 为空")
        val message = first["message"] as? JsonObject ?: return failure("响应缺少 message")
        val content = (message["content"] as? JsonPrimitive)?.content ?: return failure("响应缺少 message.content")
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return failure("响应内容为空")
        return DomainResult.Ok(trimmed)
    }

    // ---------- 图片反推 ----------

    override suspend fun captionImage(
        imageBytes: ByteArray,
        mimeType: String,
        config: CaptionConfig,
        apiKey: String?,
    ): DomainResult<CaptionResult> {
        if (imageBytes.isEmpty()) return failure("图片内容为空，无法反推", code = LlmErrorCode.BAD_REQUEST)
        if (imageBytes.size > TranslateCaptionCodec.MAX_CAPTION_BYTES) {
            return failure("图片超过 10 MiB 反推上限", code = LlmErrorCode.BAD_REQUEST)
        }
        if (!config.enabled) return failure("图片反推功能未启用", code = LlmErrorCode.BAD_REQUEST)
        val started = System.currentTimeMillis()
        val prompt = config.promptTemplate.trim().ifBlank {
            "请用简洁准确的中文描述这张图片的主要内容、人物、场景和文字信息，供后续角色扮演对话参考。"
        }
        val result = when (config.provider) {
            CaptionProviderKind.ACTIVE_VISION_POOL -> {
                val delegate = visionPoolDelegate
                    ?: return failure("未接入视觉模型池反推委托", code = LlmErrorCode.UNCONFIGURED)
                delegate(imageBytes, mimeType, prompt, config.normalizedMaxTokens)
            }
            CaptionProviderKind.OPENAI_COMPATIBLE_VISION -> {
                val base = config.customBaseUrl.trim().trimEnd('/')
                if (base.isEmpty()) return failure("请先填写自定义视觉接口地址", code = LlmErrorCode.UNCONFIGURED)
                val model = config.customModel.trim().ifBlank { "gpt-4o" }
                captionViaVisionEndpoint(base, model, imageBytes, mimeType, prompt, config.normalizedMaxTokens, apiKey)
            }
        }
        return when (result) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(
                CaptionResult(result.value.caption, result.value.model, if (result.value.elapsedMs > 0) result.value.elapsedMs else System.currentTimeMillis() - started)
            )
        }
    }

    private suspend fun captionViaVisionEndpoint(
        base: String,
        model: String,
        imageBytes: ByteArray,
        mimeType: String,
        prompt: String,
        maxTokens: Int,
        apiKey: String?,
    ): DomainResult<CaptionResult> = withContext(Dispatchers.IO) {
        val safeMime = mimeType.substringBefore(';').trim().lowercase().ifBlank { "image/png" }
        val dataUri = "data:$safeMime;base64," + java.util.Base64.getEncoder().encodeToString(imageBytes)
        val payload = buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", prompt)
                        }
                        addJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", dataUri) })
                        }
                    }
                }
            }
            put("stream", false)
            put("max_tokens", maxTokens)
        }.toString()
        val builder = Request.Builder()
            .url("$base/chat/completions")
            .post(payload.toRequestBody(JSON_MEDIA))
        if (!apiKey.isNullOrBlank()) builder.header("Authorization", "Bearer $apiKey")
        try {
            client.newCall(builder.build()).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext failure("视觉接口返回 HTTP ${response.code}: ${bodyText.take(300)}", response.code)
                }
                when (val extracted = extractAssistantContent(bodyText)) {
                    is DomainResult.Err -> extracted
                    is DomainResult.Ok -> DomainResult.Ok(CaptionResult(extracted.value, model, 0L))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            failure(error.message ?: "网络请求失败")
        }
    }

    private fun failure(message: String, status: Int? = null, code: LlmErrorCode = LlmErrorCode.PROVIDER_ERROR): DomainResult.Err =
        DomainResult.Err(DomainError.LlmFailure(code, status, false, false, message))

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** 按段落优先切块，单块不超过 maxChars；无段落边界时硬切。 */
        fun chunkText(text: String, maxChars: Int): List<String> {
            if (text.length <= maxChars) return listOf(text)
            val chunks = ArrayList<String>()
            var start = 0
            while (start < text.length) {
                var end = minOf(start + maxChars, text.length)
                if (end < text.length) {
                    // 优先在最近的段落边界断开，避免拆散句子
                    val windowStart = maxOf(start, end - 300)
                    val breakIdx = text.lastIndexOf('\n', end - 1)
                    if (breakIdx >= windowStart && breakIdx > start) end = breakIdx + 1
                }
                chunks += text.substring(start, end)
                start = end
            }
            return chunks
        }
    }
}
