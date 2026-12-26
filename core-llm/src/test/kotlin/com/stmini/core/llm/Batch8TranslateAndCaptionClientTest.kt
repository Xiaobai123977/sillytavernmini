package com.stmini.core.llm

import com.stmini.core.model.CaptionConfig
import com.stmini.core.model.CaptionProviderKind
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmErrorCode
import com.stmini.core.model.TranslateCaptionCodec
import com.stmini.core.model.TranslateProviderKind
import com.stmini.core.model.TranslationConfig
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch8TranslateAndCaptionClientTest {

    private fun translationConfig(baseUrl: String) = TranslationConfig(
        enabled = true,
        provider = TranslateProviderKind.OPENAI_COMPATIBLE,
        targetLanguage = "zh-CN",
        customBaseUrl = baseUrl,
        customModel = "translator-x",
    )

    private fun chatCompletionBody(content: String): String {
        val escaped = content.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return """{"choices":[{"message":{"role":"assistant","content":"$escaped"}}]}"""
    }

    // ---------- Google Free 翻译 ----------

    @Test fun `google free multi segment json parsing joins sentence pieces`() {
        val client = OkHttpTranslateAndCaptionClient()
        val body = """[[["你好","hello",null,null,10],["，世界","world",null,null,1],["！","!",null,null,1]],null,"en",...]"""
        val result = client.parseGoogleFreeResponse(body)
        assertTrue(result is DomainResult.Ok)
        assertEquals("你好，世界！", (result as DomainResult.Ok).value)
    }

    @Test fun `google free malformed and empty responses return clean errors`() {
        val client = OkHttpTranslateAndCaptionClient()
        assertTrue(client.parseGoogleFreeResponse("not json") is DomainResult.Err)
        assertTrue(client.parseGoogleFreeResponse("[]") is DomainResult.Err)
        assertTrue(client.parseGoogleFreeResponse("""[["x"]]""") is DomainResult.Err)
        val emptySegments = client.parseGoogleFreeResponse("""[[],null,"en"]""")
        assertTrue(emptySegments is DomainResult.Err)
    }

    @Test fun `google free long text chunking preserves paragraph boundaries`() {
        val text = buildString {
            repeat(20) { i ->
                append("段落".repeat(200))
                if (i < 19) append("\n")
            }
        }
        assertTrue(text.length > 3000)
        val chunks = OkHttpTranslateAndCaptionClient.chunkText(text, 3000)
        assertTrue(chunks.size >= 2)
        assertEquals(text, chunks.joinToString(""))
        // 每块都应尽量在换行处结束
        chunks.dropLast(1).forEach { assertTrue(it.endsWith("\n")) }
    }

    @Test fun `google free chunking round trip keeps short text intact`() {
        val short = "短文本无需切块"
        assertEquals(listOf(short), OkHttpTranslateAndCaptionClient.chunkText(short, 3000))
    }

    @Test fun `google free end to end request hits expected url and parses translation`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("""[[["你好","hello",null,null,10]],null,"en"]"""))
            val client = OkHttpTranslateAndCaptionClient(googleEndpointBase = server.url("/translate_a").toString().trimEnd('/'))
            val config = TranslationConfig(enabled = true, provider = TranslateProviderKind.GOOGLE_FREE)
            val result = client.translate("hello", "zh-CN", config)
            assertTrue(result is DomainResult.Ok, "$result")
            assertEquals("你好", (result as DomainResult.Ok).value)
            val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
            assertEquals("GET", request.method)
            assertEquals("zh-CN", request.requestUrl!!.queryParameter("tl"))
            assertEquals("gtx", request.requestUrl!!.queryParameter("client"))
            assertEquals("hello", request.requestUrl!!.queryParameter("q"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun `google free long text issues multiple chunk requests`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val chunkTextA = "A".repeat(3000)
            val chunkTextB = "B".repeat(2000)
            val longText = chunkTextA + "\n" + chunkTextB
            server.enqueue(MockResponse().setBody("""[[["甲","A"]]]"""))
            server.enqueue(MockResponse().setBody("""[[["乙","B"]]]"""))
            val client = OkHttpTranslateAndCaptionClient(googleEndpointBase = server.url("/translate_a").toString().trimEnd('/'))
            val config = TranslationConfig(enabled = true, provider = TranslateProviderKind.GOOGLE_FREE)
            val result = client.translate(longText, "zh-CN", config)
            assertTrue(result is DomainResult.Ok, "$result")
            assertEquals("甲\n乙", (result as DomainResult.Ok).value)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // ---------- OpenAI 兼容翻译 ----------

    @Test fun `openai compatible translation sends system user prompts and optional bearer key`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody(chatCompletionBody("译文内容")))
            val client = OkHttpTranslateAndCaptionClient()
            val result = client.translate("hello", "zh-CN", translationConfig(server.url("/v1").toString().trimEnd('/')), apiKey = "sk-test")
            assertTrue(result is DomainResult.Ok, "$result")
            assertEquals("译文内容", (result as DomainResult.Ok).value)
            val recorded = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
            assertEquals("/v1/chat/completions", recorded.path)
            assertEquals("Bearer sk-test", recorded.getHeader("Authorization"))
            val sent = recorded.body.readUtf8()
            assertTrue(sent.contains("\"role\":\"system\""))
            assertTrue(sent.contains(TranslateCaptionCodec.DEFAULT_TRANSLATE_SYSTEM_PROMPT.take(12)))
            assertTrue(sent.contains("\"translator-x\""))
        } finally {
            server.shutdown()
        }
    }

    @Test fun `openai compatible translation with empty api key omits authorization header`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody(chatCompletionBody("本地译文")))
            val client = OkHttpTranslateAndCaptionClient()
            val result = client.translate("hello", "ja", translationConfig(server.url("/v1").toString().trimEnd('/')), apiKey = null)
            assertTrue(result is DomainResult.Ok, "$result")
            val recorded = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
            assertNull(recorded.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun `openai compatible http error maps to clean domain failure`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
            val client = OkHttpTranslateAndCaptionClient()
            val result = client.translate("hello", "zh-CN", translationConfig(server.url("/v1").toString().trimEnd('/')))
            assertTrue(result is DomainResult.Err)
            val err = (result as DomainResult.Err).error
            assertTrue(err.message.contains("500"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun `input guards reject empty oversized and disabled configs`() = runBlocking {
        val client = OkHttpTranslateAndCaptionClient()
        val config = TranslationConfig(enabled = true)
        val empty = client.translate("   ", "zh-CN", config)
        assertTrue(empty is DomainResult.Err)
        assertEquals("bad_request", (empty as DomainResult.Err).error.code)
        val oversized = client.translate("x".repeat(TranslateCaptionCodec.MAX_TRANSLATE_INPUT_CHARS + 1), "zh-CN", config)
        assertTrue(oversized is DomainResult.Err)
        val disabled = client.translate("hello", "zh-CN", config.copy(enabled = false))
        assertTrue(disabled is DomainResult.Err)
        val llmMissing = client.translate("hello", "zh-CN", config.copy(provider = TranslateProviderKind.LLM_ACTIVE))
        assertTrue(llmMissing is DomainResult.Err)
    }

    @Test fun `llm active delegate receives prompts and returns translation`() = runBlocking {
        val received = mutableListOf<Pair<String, String>>()
        val client = OkHttpTranslateAndCaptionClient(
            llmDelegate = { system, user -> received += system to user; DomainResult.Ok("委托译文") }
        )
        val config = TranslationConfig(enabled = true, provider = TranslateProviderKind.LLM_ACTIVE)
        val result = client.translate("hello world", "zh-TW", config)
        assertTrue(result is DomainResult.Ok)
        assertEquals("委托译文", (result as DomainResult.Ok).value)
        assertEquals(1, received.size)
        assertTrue(received[0].first.contains("翻译"))
        assertTrue(received[0].second.contains("hello world"))
        assertTrue(received[0].second.contains("zh-TW"))
    }

    // ---------- 图片反推 ----------

    @Test fun `vision caption request carries data uri image and prompt`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody(chatCompletionBody("一只猫坐在窗台上")))
            val client = OkHttpTranslateAndCaptionClient()
            val config = CaptionConfig(
                enabled = true,
                provider = CaptionProviderKind.OPENAI_COMPATIBLE_VISION,
                customBaseUrl = server.url("/v1").toString().trimEnd('/'),
                customModel = "vision-x",
                maxTokens = 200,
            )
            val bytes = byteArrayOf(1, 2, 3, 4)
            val result = client.captionImage(bytes, "image/png", config)
            assertTrue(result is DomainResult.Ok, "$result")
            assertEquals("一只猫坐在窗台上", (result as DomainResult.Ok).value.caption)
            assertEquals("vision-x", (result as DomainResult.Ok).value.model)
            val recorded = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
            val sent = recorded.body.readUtf8()
            val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
            assertTrue(sent.contains("data:image/png;base64,$base64"))
            assertTrue(sent.contains("image_url"))
            assertTrue(sent.contains("\"max_tokens\":200"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun `caption rejects empty and oversized images`() = runBlocking {
        val client = OkHttpTranslateAndCaptionClient()
        val config = CaptionConfig(enabled = true)
        val empty = client.captionImage(ByteArray(0), "image/png", config)
        assertTrue(empty is DomainResult.Err)
        assertEquals("bad_request", (empty as DomainResult.Err).error.code)
        val oversized = client.captionImage(ByteArray(TranslateCaptionCodec.MAX_CAPTION_BYTES + 1), "image/png", config)
        assertTrue(oversized is DomainResult.Err)
        assertTrue((oversized as DomainResult.Err).error.message.contains("10 MiB"))
    }

    @Test fun `caption disabled config and missing delegates fail cleanly`() = runBlocking {
        val client = OkHttpTranslateAndCaptionClient()
        val disabled = client.captionImage(byteArrayOf(1), "image/png", CaptionConfig(enabled = false))
        assertTrue(disabled is DomainResult.Err)
        val noPool = client.captionImage(byteArrayOf(1), "image/png", CaptionConfig(enabled = true, provider = CaptionProviderKind.ACTIVE_VISION_POOL))
        assertTrue(noPool is DomainResult.Err)
        val noBase = client.captionImage(byteArrayOf(1), "image/png", CaptionConfig(enabled = true, provider = CaptionProviderKind.OPENAI_COMPATIBLE_VISION, customBaseUrl = ""))
        assertTrue(noBase is DomainResult.Err)
    }

    @Test fun `caption vision pool delegate and vision endpoint error handling`() = runBlocking {
        val client = OkHttpTranslateAndCaptionClient(
            visionPoolDelegate = { bytes, mime, prompt, maxTokens ->
                assertTrue(bytes.contentEquals(byteArrayOf(9)))
                assertEquals("image/jpeg", mime)
                assertTrue(prompt.isNotBlank())
                assertTrue(maxTokens in 16..4096)
                DomainResult.Ok(com.stmini.core.model.CaptionResult("池子反推结果", "pool-vision", 123L))
            }
        )
        val config = CaptionConfig(enabled = true, provider = CaptionProviderKind.ACTIVE_VISION_POOL)
        val result = client.captionImage(byteArrayOf(9), "image/jpeg", config)
        assertTrue(result is DomainResult.Ok)
        assertEquals("池子反推结果", (result as DomainResult.Ok).value.caption)
        assertEquals(123L, (result as DomainResult.Ok).value.elapsedMs)

        // HTTP 错误路径
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}"""))
            val errClient = OkHttpTranslateAndCaptionClient()
            val err = errClient.captionImage(
                byteArrayOf(1), "image/png",
                CaptionConfig(enabled = true, provider = CaptionProviderKind.OPENAI_COMPATIBLE_VISION, customBaseUrl = server.url("/v1").toString().trimEnd('/'))
            )
            assertTrue(err is DomainResult.Err)
        } finally {
            server.shutdown()
        }
    }

    @Test fun `assistant content extraction handles error json and empty content`() {
        val client = OkHttpTranslateAndCaptionClient()
        assertTrue(client.extractAssistantContent("""{"error":{"message":"限流"}}""") is DomainResult.Err)
        assertTrue(client.extractAssistantContent("{}") is DomainResult.Err)
        assertTrue(client.extractAssistantContent("""{"choices":[]}""") is DomainResult.Err)
        assertTrue(client.extractAssistantContent(chatCompletionBody("   ")) is DomainResult.Err)
        assertTrue(client.extractAssistantContent("broken") is DomainResult.Err)
        val ok = client.extractAssistantContent(chatCompletionBody("正常"))
        assertTrue(ok is DomainResult.Ok)
    }

    @Test fun `codec settings and entries json roundtrip`() {
        val settings = TranslateCaptionCodec.decodeSettings(null)
        assertTrue(settings.translation.enabled)
        assertEquals("zh-CN", settings.translation.targetLanguage)
        assertFalse(settings.caption.enabled)
        val custom = com.stmini.core.model.TranslateCaptionSettings(
            translation = TranslationConfig(enabled = false, targetLanguage = "ja", provider = TranslateProviderKind.LLM_ACTIVE),
            caption = CaptionConfig(enabled = true, maxTokens = 128),
        )
        val encoded = TranslateCaptionCodec.encodeSettings(custom)
        val decoded = TranslateCaptionCodec.decodeSettings(encoded)
        assertEquals(custom, decoded)
        assertTrue(TranslateCaptionCodec.decodeSettings("garbage {") == com.stmini.core.model.TranslateCaptionSettings())
        val entry = com.stmini.core.model.MessageTranslationEntry(
            "chat1", "msg1", 0, "zh-CN", "hash", "译文", TranslateProviderKind.GOOGLE_FREE, 42L,
        )
        val entriesJson = TranslateCaptionCodec.encodeEntries(listOf(entry))
        assertEquals(listOf(entry), TranslateCaptionCodec.decodeEntries(entriesJson))
        assertTrue(TranslateCaptionCodec.decodeEntries(null).isEmpty())
        assertTrue(TranslateCaptionCodec.decodeEntries("[").isEmpty())
    }

    @Test fun `source hash is stable and sensitive to edits`() {
        val h1 = TranslateCaptionCodec.sourceHash("原文 A")
        assertEquals(h1, TranslateCaptionCodec.sourceHash("原文 A"))
        assertNotEquals(h1, TranslateCaptionCodec.sourceHash("原文 B"))
        assertEquals(64, h1.length)
    }
}
