package com.stmini.core.engine.facade

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AttachmentIngestServiceTest {
    private class Images : ImageSanitizerPort {
        var calls = 0
        override suspend fun sanitize(source: BoundedByteSource, fileName: String): DomainResult<SafeImageAttachment> {
            calls++
            return DomainResult.Ok(SafeImageAttachment(byteArrayOf(1, 2, 3), "image/jpeg", 320, 200, true))
        }
    }
    private class Documents : DocumentExtractorPort {
        val names = mutableListOf<String>()
        override suspend fun extract(source: BoundedByteSource, fileName: String, maxChars: Int): DomainResult<ExtractedDocumentSample> {
            names += fileName
            return DomainResult.Ok(ExtractedDocumentSample("Extracted body", 14, 0, fileName.substringAfterLast('.')))
        }
    }

    @Test fun `image mime and all supported image extensions route through sanitizer`() = runBlocking {
        val images = Images()
        val documents = Documents()
        val service = AttachmentIngestService(images, documents)
        for (name in listOf("a.png", "a.jpg", "a.jpeg", "a.gif", "a.webp", "a.bmp", "a.heic", "a.heif")) {
            val result = service.prepareAttachment(ByteArraySource.of(byteArrayOf(9)), name) as DomainResult.Ok
            assertEquals(AttachmentKind.IMAGE, result.value.kind)
            assertEquals("image/jpeg", result.value.mimeType)
            assertEquals(320, result.value.width)
            assertEquals(200, result.value.height)
            assertArrayEquals(byteArrayOf(1, 2, 3), result.value.copyBytes())
        }
        val mimeRouted = service.prepareAttachment(ByteArraySource.of(byteArrayOf(0)), "opaque.bin", "image/png")
        assertTrue(mimeRouted is DomainResult.Ok)
        assertEquals(9, images.calls)
        assertTrue(documents.names.isEmpty())
    }

    @Test fun `pdf validates signature and enforces bounded sixty-four MiB input`() = runBlocking {
        var lastLimit = -1L
        val source = object : BoundedByteSource {
            private val data = ByteArray(16) { 0 }.also { "%PDF-1.7".toByteArray().copyInto(it) }
            override suspend fun readAll() = data.copyOf()
            override suspend fun readUpTo(maxBytes: Long): ByteArray? { lastLimit = maxBytes; return data.copyOf() }
        }
        val service = AttachmentIngestService(Images(), Documents())
        val valid = service.prepareAttachment(source, "x.pdf") as DomainResult.Ok
        assertEquals(AttachmentKind.PDF, valid.value.kind)
        assertEquals("application/pdf", valid.value.mimeType)
        assertEquals(64L * 1024L * 1024L, lastLimit)
        val empty = service.prepareAttachment(ByteArraySource.of(ByteArray(0)), "empty.pdf") as DomainResult.Err
        assertEquals("invalid_pdf", empty.error.code)
        val permissive = service.prepareAttachment(ByteArraySource.of("not pdf".toByteArray()), "relaxed.pdf") as DomainResult.Ok
        assertEquals(AttachmentKind.PDF, permissive.value.kind)
        val tooLarge = object : BoundedByteSource {
            override suspend fun readAll() = error("must use readUpTo")
            override suspend fun readUpTo(maxBytes: Long): ByteArray? { lastLimit = maxBytes; return null }
        }
        val large = service.prepareAttachment(tooLarge, "large.pdf") as DomainResult.Err
        assertEquals("pdf_too_large", large.error.code)
        assertEquals(64L * 1024L * 1024L, lastLimit)
    }

    @Test fun `office and plain text delegate extraction with requested character bound`() = runBlocking {
        val docs = Documents()
        val service = AttachmentIngestService(Images(), docs)
        for (file in listOf("book.docx", "sheet.xlsx", "slides.pptx", "book.epub", "notes.txt")) {
            val result = service.prepareAttachment(ByteArraySource.of(byteArrayOf(1)), file, maxDocumentChars = 321) as DomainResult.Ok
            assertEquals(AttachmentKind.DOCUMENT_TEXT, result.value.kind)
            assertEquals("Extracted body", result.value.extractedText)
        }
        assertEquals(listOf("book.docx", "sheet.xlsx", "slides.pptx", "book.epub", "notes.txt"), docs.names)
    }

    @Test fun `cancellation from an injected port is propagated`() = runBlocking {
        val service = AttachmentIngestService(object : ImageSanitizerPort {
            override suspend fun sanitize(source: BoundedByteSource, fileName: String): DomainResult<SafeImageAttachment> = throw kotlinx.coroutines.CancellationException("cancelled")
        }, Documents())
        var propagated = false
        try {
            service.prepareAttachment(ByteArraySource.of(byteArrayOf(1)), "cancel.png")
        } catch (_: kotlinx.coroutines.CancellationException) {
            propagated = true
        }
        assertTrue(propagated)
    }
}
