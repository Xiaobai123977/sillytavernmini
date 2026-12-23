package com.stmini.core.engine.facade

import com.stmini.core.model.AttachmentKind
import com.stmini.core.model.BoundedByteSource
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.DocumentExtractorPort
import com.stmini.core.model.ImageSanitizerPort
import com.stmini.core.model.PendingUserAttachment
import kotlinx.coroutines.CancellationException

class AttachmentIngestService(
    private val imageSanitizer: ImageSanitizerPort,
    private val documentExtractor: DocumentExtractorPort,
) {
    suspend fun prepareAttachment(
        source: BoundedByteSource,
        fileName: String,
        mimeHint: String? = null,
        maxDocumentChars: Int = 24_000,
    ): DomainResult<PendingUserAttachment> {
        return try {
            val normalizedMime = mimeHint?.substringBefore(';')?.trim()?.lowercase()
            val extension = fileName.substringAfterLast('.', "").lowercase()
            if (normalizedMime?.startsWith("image/") == true || extension in IMAGE_EXTENSIONS) {
                when (val result = imageSanitizer.sanitize(source, fileName)) {
                    is DomainResult.Err -> result
                    is DomainResult.Ok -> {
                        val image = result.value
                        DomainResult.Ok(PendingUserAttachment.of(AttachmentKind.IMAGE, image.mimeType, fileName, image.copyBytes(), fallbackText = "Image attachment: $fileName", width = image.width, height = image.height))
                    }
                }
            } else if (normalizedMime == "application/pdf" || extension == "pdf") {
                val bytes = source.readUpTo(MAX_PDF_BYTES)
                    ?: return DomainResult.Err(DomainError.Validation("pdf_too_large", "PDF exceeds the 20 MiB attachment limit"))
                if (bytes.isEmpty() || !bytes.copyOfRange(0, minOf(bytes.size, PDF_HEADER_SCAN_BYTES)).toString(Charsets.ISO_8859_1).contains("%PDF-")) {
                    return DomainResult.Err(DomainError.Validation("invalid_pdf", "The selected file does not contain a valid PDF signature"))
                }
                DomainResult.Ok(PendingUserAttachment.of(AttachmentKind.PDF, "application/pdf", fileName, bytes, fallbackText = "PDF attachment: $fileName"))
            } else {
                when (val result = documentExtractor.extract(source, fileName, maxDocumentChars)) {
                    is DomainResult.Err -> result
                    is DomainResult.Ok -> DomainResult.Ok(PendingUserAttachment.of(AttachmentKind.DOCUMENT_TEXT, "text/plain", fileName, extractedText = result.value.text, fallbackText = result.value.text))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Error) {
            throw failure
        } catch (failure: Exception) {
            DomainResult.Err(DomainError.Validation("attachment_prepare_failed", failure.message ?: "Could not prepare attachment"))
        }
    }

    companion object {
        const val MAX_PDF_BYTES = 20L * 1024L * 1024L
        private const val PDF_HEADER_SCAN_BYTES = 1024
        private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")
    }
}
