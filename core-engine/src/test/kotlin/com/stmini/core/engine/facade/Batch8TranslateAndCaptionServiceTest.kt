package com.stmini.core.engine.facade

import com.stmini.core.model.CaptionConfig
import com.stmini.core.model.CaptionResult
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ImageCaptionClient
import com.stmini.core.model.InMemoryTranslateStateStore
import com.stmini.core.model.MessageTranslateClient
import com.stmini.core.model.MessageTranslationEntry
import com.stmini.core.model.TranslateCaptionCodec
import com.stmini.core.model.TranslateCaptionSettings
import com.stmini.core.model.TranslateProviderKind
import com.stmini.core.model.TranslationConfig
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch8TranslateAndCaptionServiceTest {

    private class FakeTranslateClient(var result: DomainResult<String> = DomainResult.Ok("默认译文")) : MessageTranslateClient {
        val calls = mutableListOf<Pair<String, String>>()
        override suspend fun translate(text: String, targetLanguage: String, config: TranslationConfig, apiKey: String?): DomainResult<String> {
            calls += text to targetLanguage
            return result
        }
    }

    private class FakeCaptionClient(var result: DomainResult<CaptionResult> = DomainResult.Ok(CaptionResult("一只猫坐在窗台上", "vision-x", 50L))) : ImageCaptionClient {
        val calls = mutableListOf<Triple<Int, String, String>>()
        override suspend fun captionImage(imageBytes: ByteArray, mimeType: String, config: CaptionConfig, apiKey: String?): DomainResult<CaptionResult> {
            calls += Triple(imageBytes.size, mimeType, config.promptTemplate)
            return result
        }
    }

    private fun service(
        translate: FakeTranslateClient = FakeTranslateClient(),
        caption: FakeCaptionClient = FakeCaptionClient(),
        settings: TranslateCaptionSettings = TranslateCaptionSettings(),
    ): TranslateAndCaptionService {
        val store = InMemoryTranslateStateStore()
        val svc = TranslateAndCaptionService(translate, caption, store)
        // 预置设置
        runBlocking { svc.saveTranslationConfig(settings.translation); svc.saveCaptionConfig(settings.caption) }
        return svc
    }

    // ---------- 非破坏性翻译缓存 ----------

    @Test fun `translate message caches by chat message swipe language and returns cached entry`() = runBlocking {
        val translate = FakeTranslateClient(DomainResult.Ok("第一次译文"))
        val svc = service(translate = translate, settings = TranslateCaptionSettings(translation = TranslationConfig(enabled = true)))
        val first = svc.translateMessage("chat1", "msg1", 0, "hello")
        assertTrue(first is DomainResult.Ok)
        val entry1 = (first as DomainResult.Ok).value
        assertEquals("chat1", entry1.chatId)
        assertEquals("msg1", entry1.messageId)
        assertEquals(0, entry1.swipeIndex)
        assertEquals("zh-CN", entry1.targetLanguage)
        assertEquals("第一次译文", entry1.translatedText)

        // 网络客户端切换为不同结果，缓存命中后不再调用
        translate.result = DomainResult.Ok("第二次译文")
        val second = svc.translateMessage("chat1", "msg1", 0, "hello")
        assertEquals(entry1, (second as DomainResult.Ok).value)
        assertEquals(1, translate.calls.size)

        // 不同 swipeIndex / 语言 / 消息 / 会话 => 独立缓存键
        val otherSwipe = svc.translateMessage("chat1", "msg1", 1, "hello") as DomainResult.Ok
        assertEquals("第二次译文", otherSwipe.value.translatedText)
        val otherLang = svc.translateMessage("chat1", "msg1", 0, "hello", targetLanguageOverride = "ja") as DomainResult.Ok
        assertEquals("ja", otherLang.value.targetLanguage)
        val otherChat = svc.translateMessage("chat2", "msg1", 0, "hello") as DomainResult.Ok
        assertEquals("chat2", otherChat.value.chatId)
        assertEquals(4, translate.calls.size)
    }

    @Test fun `editing original text invalidates cached translation by source hash`() = runBlocking {
        val translate = FakeTranslateClient(DomainResult.Ok("旧译文"))
        val svc = service(translate = translate)
        val first = svc.translateMessage("chat1", "msg1", 0, "原始文本") as DomainResult.Ok
        assertEquals("旧译文", first.value.translatedText)
        // 相同文本再次查询缓存命中
        val cached = svc.cachedEntry("chat1", "msg1", 0, "原始文本")
        assertNotNull(cached)
        // 编辑后 sourceHash 变化 => 缓存失效
        val afterEdit = svc.cachedEntry("chat1", "msg1", 0, "编辑后的文本")
        assertNull(afterEdit)
        assertTrue(svc.isEditedSinceTranslation("chat1", "msg1", 0, "编辑后的文本"))
        // 重新翻译拿到新译文
        translate.result = DomainResult.Ok("新译文")
        val retranslated = svc.translateMessage("chat1", "msg1", 0, "编辑后的文本") as DomainResult.Ok
        assertEquals("新译文", retranslated.value.translatedText)
        assertFalse(svc.isEditedSinceTranslation("chat1", "msg1", 0, "编辑后的文本"))
    }

    @Test fun `force refresh bypasses cache and retranslates`() = runBlocking {
        val translate = FakeTranslateClient(DomainResult.Ok("v1"))
        val svc = service(translate = translate)
        svc.translateMessage("chat1", "msg1", 0, "hello")
        translate.result = DomainResult.Ok("v2")
        val refreshed = svc.translateMessage("chat1", "msg1", 0, "hello", forceRefresh = true) as DomainResult.Ok
        assertEquals("v2", refreshed.value.translatedText)
        assertEquals(2, translate.calls.size)
    }

    @Test fun `auto translate respects direction switches and failure swallows to null`() = runBlocking {
        val translate = FakeTranslateClient(DomainResult.Ok("译文"))
        val svc = service(translate = translate, settings = TranslateCaptionSettings(
            translation = TranslationConfig(enabled = true, autoTranslateIncoming = true, autoTranslateOutgoing = false)
        ))
        val incoming = svc.autoTranslateIfEnabled("c", "m1", 0, "ai reply")
        assertTrue(incoming is DomainResult.Ok && incoming.value != null)
        val outgoing = svc.autoTranslateIfEnabled("c", "m2", -1, "my msg")
        assertTrue(outgoing is DomainResult.Ok && outgoing.value == null)
        assertEquals(1, translate.calls.size)

        val failing = FakeTranslateClient(DomainResult.Err(com.stmini.core.model.DomainError.Validation("x", "fail")))
        val svc2 = service(translate = failing, settings = TranslateCaptionSettings(
            translation = TranslationConfig(enabled = true, autoTranslateIncoming = true)
        ))
        val failed = svc2.autoTranslateIfEnabled("c", "m3", 0, "text")
        assertTrue(failed is DomainResult.Ok && failed.value == null)
    }

    @Test fun `clear chat translations removes only that chat cache and toggles`() = runBlocking {
        val svc = service()
        svc.translateMessage("chat1", "msg1", 0, "hello")
        svc.translateMessage("chat2", "msg1", 0, "hello")
        svc.setShowTranslation("chat1", "msg1", true)
        svc.setShowTranslation("chat2", "msg1", true)
        assertTrue(svc.isShowingTranslation("chat1", "msg1"))

        svc.clearChatTranslations("chat1")
        assertFalse(svc.isShowingTranslation("chat1", "msg1"))
        assertTrue(svc.isShowingTranslation("chat2", "msg1"))
        assertNull(svc.cachedEntry("chat1", "msg1", 0, "hello"))
        assertNotNull(svc.cachedEntry("chat2", "msg1", 0, "hello"))
    }

    @Test fun `toggle show translation flips per message`() = runBlocking {
        val svc = service()
        assertFalse(svc.isShowingTranslation("c", "m"))
        assertTrue(svc.toggleShowTranslation("c", "m"))
        assertTrue(svc.isShowingTranslation("c", "m"))
        assertFalse(svc.toggleShowTranslation("c", "m"))
        assertFalse(svc.isShowingTranslation("c", "m"))
        svc.setShowTranslation("c", "m", true)
        assertTrue(svc.isShowingTranslation("c", "m"))
        svc.setShowTranslation("c", "m", false)
        assertFalse(svc.isShowingTranslation("c", "m"))
    }

    @Test fun `cache bounded at five hundred entries`() = runBlocking {
        val svc = service()
        for (i in 0 until 520) {
            svc.translateMessage("chat", "msg$i", 0, "text$i")
        }
        val encoded = svc.encodeCache()
        val entries = TranslateCaptionCodec.decodeEntries(encoded)
        assertEquals(TranslateAndCaptionService.MAX_CACHE_ENTRIES, entries.size)
        // 最早写入的条目被逐出
        assertTrue(entries.none { it.messageId == "msg0" })
        assertTrue(entries.any { it.messageId == "msg519" })
    }

    // ---------- 图片反推 ----------

    @Test fun `caption skipped when model supports vision or disabled`() = runBlocking {
        val caption = FakeCaptionClient()
        val svc = service(caption = caption, settings = TranslateCaptionSettings(caption = CaptionConfig(enabled = true)))
        val vision = svc.captionImageIfNeeded(byteArrayOf(1), "image/png", targetModelSupportsVision = true)
        assertTrue(vision is DomainResult.Ok && vision.value == null)
        assertEquals(0, caption.calls.size)

        val svc2 = service(caption = caption, settings = TranslateCaptionSettings(caption = CaptionConfig(enabled = false)))
        val disabled = svc2.captionImageIfNeeded(byteArrayOf(1), "image/png", targetModelSupportsVision = false)
        assertTrue(disabled is DomainResult.Ok && disabled.value == null)

        val svc3 = service(caption = caption, settings = TranslateCaptionSettings(
            caption = CaptionConfig(enabled = true, autoCaptionWhenModelLacksVision = false)
        ))
        val noAuto = svc3.captionImageIfNeeded(byteArrayOf(1), "image/png", targetModelSupportsVision = false)
        assertTrue(noAuto is DomainResult.Ok && noAuto.value == null)
        assertEquals(0, caption.calls.size)
    }

    @Test fun `caption formats inject template when model lacks vision`() = runBlocking {
        val svc = service(settings = TranslateCaptionSettings(caption = CaptionConfig(enabled = true)))
        val result = svc.captionImageIfNeeded(byteArrayOf(1, 2, 3), "image/png", targetModelSupportsVision = false)
        assertTrue(result is DomainResult.Ok, "$result")
        assertEquals("[图片内容描述: 一只猫坐在窗台上]", (result as DomainResult.Ok).value)
        // 自定义模板
        val svc2 = service(settings = TranslateCaptionSettings(caption = CaptionConfig(enabled = true, injectTemplate = "<<{{caption}}>>")))
        val custom = svc2.captionImageIfNeeded(byteArrayOf(1), "image/png", false)
        assertEquals("<<一只猫坐在窗台上>>", (custom as DomainResult.Ok).value)
    }

    @Test fun `caption failure propagates and empty result errors`() = runBlocking {
        val failing = FakeCaptionClient(DomainResult.Err(com.stmini.core.model.DomainError.Validation("vision_fail", "视觉服务不可用")))
        val svc = service(caption = failing, settings = TranslateCaptionSettings(caption = CaptionConfig(enabled = true)))
        val err = svc.captionImageIfNeeded(byteArrayOf(1), "image/png", false)
        assertTrue(err is DomainResult.Err)
        assertEquals("vision_fail", (err as DomainResult.Err).error.code)

        val empty = FakeCaptionClient(DomainResult.Ok(CaptionResult("  ", "m", 1L)))
        val svc2 = service(caption = empty, settings = TranslateCaptionSettings(caption = CaptionConfig(enabled = true)))
        val emptyResult = svc2.captionImageIfNeeded(byteArrayOf(1), "image/png", false)
        assertTrue(emptyResult is DomainResult.Err)
    }

    // ---------- AttachmentIngestService.buildCaptionFallbackText ----------

    @Test fun `build caption fallback text injects captions only for images to non vision models`() = runBlocking {
        val caption = FakeCaptionClient(DomainResult.Ok(CaptionResult("湖上小船", "v", 10L)))
        val ingest = AttachmentIngestService(
            object : com.stmini.core.model.ImageSanitizerPort {
                override suspend fun sanitize(source: com.stmini.core.model.BoundedByteSource, fileName: String) =
                    DomainResult.Ok(com.stmini.core.model.SafeImageAttachment(byteArrayOf(1), "image/png", 10, 10, false))
            },
            object : com.stmini.core.model.DocumentExtractorPort {
                override suspend fun extract(source: com.stmini.core.model.BoundedByteSource, fileName: String, maxChars: Int) =
                    DomainResult.Ok(com.stmini.core.model.ExtractedDocumentSample("文档内容", 4, 0, "txt"))
            },
        )
        val image = com.stmini.core.model.PendingUserAttachment.of(
            com.stmini.core.model.AttachmentKind.IMAGE, "image/png", "a.png", byteArrayOf(1, 2, 3), fallbackText = "Image attachment: a.png"
        )
        val doc = com.stmini.core.model.PendingUserAttachment.of(
            com.stmini.core.model.AttachmentKind.DOCUMENT_TEXT, "text/plain", "a.txt", extractedText = "文档内容"
        )
        val config = CaptionConfig(enabled = true)

        // 模型支持视觉 => 原样 fallback
        val passthrough = ingest.buildCaptionFallbackText(listOf(image, doc), modelSupportsVision = true, captioner = caption, captionConfig = config)
        assertEquals(listOf("Image attachment: a.png", "文档内容"), passthrough)
        assertEquals(0, caption.calls.size)

        // 不支持视觉 => 图片被反推替换，文档保持原样
        val injected = ingest.buildCaptionFallbackText(listOf(image, doc), modelSupportsVision = false, captioner = caption, captionConfig = config)
        assertEquals(listOf("[图片内容描述: 湖上小船]", "文档内容"), injected)
        assertEquals(1, caption.calls.size)
    }

    // ---------- 配置 JSON roundtrip ----------

    @Test fun `config persistence roundtrips through state store`() = runBlocking {
        val store = InMemoryTranslateStateStore()
        val svc = TranslateAndCaptionService(FakeTranslateClient(), FakeCaptionClient(), store)
        svc.saveTranslationConfig(TranslationConfig(enabled = true, targetLanguage = "ja", provider = TranslateProviderKind.OPENAI_COMPATIBLE, customBaseUrl = "http://x/v1", customModel = "m1"))
        svc.saveCaptionConfig(CaptionConfig(enabled = true, maxTokens = 256, customModel = "vision"))

        val svc2 = TranslateAndCaptionService(FakeTranslateClient(), FakeCaptionClient(), store)
        svc2.restore()
        assertEquals("ja", svc2.translationConfig.targetLanguage)
        assertEquals(TranslateProviderKind.OPENAI_COMPATIBLE, svc2.translationConfig.provider)
        assertEquals("http://x/v1", svc2.translationConfig.customBaseUrl)
        assertTrue(svc2.captionConfig.enabled)
        assertEquals(256, svc2.captionConfig.maxTokens)
        assertEquals("vision", svc2.captionConfig.customModel)
    }

    @Test fun `translate rejects blank oversized and disabled`() = runBlocking {
        val svc = service(settings = TranslateCaptionSettings(translation = TranslationConfig(enabled = true)))
        val blank = svc.translateMessage("c", "m", 0, "   ")
        assertTrue(blank is DomainResult.Err)
        val oversized = svc.translateMessage("c", "m", 0, "x".repeat(TranslateCaptionCodec.MAX_TRANSLATE_INPUT_CHARS + 1))
        assertTrue(oversized is DomainResult.Err)
        val disabled = service(settings = TranslateCaptionSettings(translation = TranslationConfig(enabled = false)))
        val err = disabled.translateMessage("c", "m", 0, "hello")
        assertTrue(err is DomainResult.Err)
        assertEquals("translate_disabled", (err as DomainResult.Err).error.code)
    }

    @Test fun `cache encode decode roundtrip restores entries`() = runBlocking {
        val svc = service()
        svc.translateMessage("chat1", "msg1", 0, "hello")
        val json = svc.encodeCache()
        val entries = TranslateCaptionCodec.decodeEntries(json)
        assertEquals(1, entries.size)
        val svc2 = service()
        val loaded = svc2.loadCache(entries)
        assertEquals(1, loaded)
        assertNotNull(svc2.cachedEntry("chat1", "msg1", 0, "hello"))
    }
}
