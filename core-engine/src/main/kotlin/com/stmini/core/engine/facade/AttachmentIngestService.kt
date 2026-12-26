package com.stmini.core.engine.facade

import com.stmini.core.model.AttachmentKind
import com.stmini.core.model.BoundedByteSource
import com.stmini.core.model.CaptionConfig
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.DocumentExtractorPort
import com.stmini.core.model.ImageCaptionClient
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
        maxDocumentChars: Int = 128_000,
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
                    ?: return DomainResult.Err(DomainError.Validation("pdf_too_large", "PDF exceeds the 64 MiB attachment limit"))
                if (bytes.isEmpty()) {
                    return DomainResult.Err(DomainError.Validation("invalid_pdf", "The selected PDF file is empty"))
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

    /**
     * 纯 JVM 辅助：把图片附件反推为简洁的 [图片内容描述: ...] 回退文本块，供发送给不支持视觉的模型时使用。
     * 不修改任何附件本身，仅生成新的 fallback 文本；反推失败或跳过的附件保留原 fallbackText。
     */
    suspend fun buildCaptionFallbackText(
        attachments: List<PendingUserAttachment>,
        modelSupportsVision: Boolean,
        captioner: ImageCaptionClient,
        captionConfig: CaptionConfig,
    ): List<String> {
        if (attachments.isEmpty()) return emptyList()
        if (modelSupportsVision || !captionConfig.enabled || !captionConfig.autoCaptionWhenModelLacksVision) {
            return attachments.map { it.fallbackText }
        }
        return attachments.map { attachment ->
            val bytes = attachment.copyBytes()
            if (attachment.kind != AttachmentKind.IMAGE || bytes == null || bytes.isEmpty()) {
                attachment.fallbackText
            } else {
                when (val result = captioner.captionImage(bytes, attachment.mimeType, captionConfig)) {
                    is DomainResult.Err -> attachment.fallbackText
                    is DomainResult.Ok -> {
                        val caption = result.value.caption.trim()
                        if (caption.isEmpty()) attachment.fallbackText
                        else captionConfig.normalizedInjectTemplate.replace("{{caption}}", caption)
                    }
                }
            }
        }
    }

    companion object {
        const val MAX_PDF_BYTES = 64L * 1024L * 1024L
        private const val PDF_HEADER_SCAN_BYTES = 1024
        private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")
    }
}
