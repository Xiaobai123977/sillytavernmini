package com.stmini.core.model

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ImageGenModelsBatch10Test {
    @Test fun `WEBUI defaults and FloorImageRecord anchors are backward compatible`() {
        val cfg = ImageGenConfig()
        assertEquals(ImageBackendKind.NAI, cfg.backend)
        assertEquals(WebUiConfig(), cfg.webUi)
        assertEquals("http://127.0.0.1:7860", cfg.webUi.baseUrl)
        assertTrue(cfg.includeMemorySummaryInPrompt)
        val rec = FloorImageRecord("r1", ChatId("c1"), MessageId("m1"), prompt = "1girl")
        assertNull(rec.anchorExcerpt); assertNull(rec.anchorOffset); assertFalse(rec.missingMedia)
        assertNull(rec.comicLayout)
        val item = ComicItem("panel", "cat", listOf(0, 0, 500, 500))
        assertEquals(1.0, item.weight); assertEquals("", item.prompt)
        val layout = ComicLayout("sum", listOf(item))
        assertEquals(0, layout.rows); assertEquals(0, layout.cols)
        assertTrue(ImageBackendKind.valueOf("WEBUI") == ImageBackendKind.WEBUI)
        assertEquals(2, rec.chatId.value.length)
    }
}
