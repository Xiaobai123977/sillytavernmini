package com.stmini.core.storage.media

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException

class JvmImageSanitizer(private val transcoder: ImagePlatformTranscoder) : ImageSanitizerPort {
    companion object { const val MAX_OUTPUT_BYTES = 5 * 1024 * 1024; const val MAX_SOURCE_BYTES = 64 * 1024 * 1024; const val MAX_EDGE = 1568; const val MAX_PIXELS = 100_000_000L }
    override suspend fun sanitize(source: BoundedByteSource, fileName: String): DomainResult<SafeImageAttachment> {
        try {
            val bytes = source.readUpTo(MAX_SOURCE_BYTES.toLong()) ?: return invalid("image_source_too_large", "Image exceeds the source size limit")
            if (bytes.isEmpty()) return invalid("image_unsupported_or_too_large", "Image is empty")
            val mime = MediaHeaderProbe.magicMime(bytes)
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val expected = when (ext) { "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"; else -> null }
            val dimensions = MediaHeaderProbe.imageDimensions(bytes)
            if (mime != null && mime == expected && dimensions != null && dimensions.width <= MAX_EDGE && dimensions.height <= MAX_EDGE && bytes.size <= MAX_OUTPUT_BYTES && transcoder.isValidFirstFrame(bytes)) {
                return DomainResult.Ok(SafeImageAttachment(bytes, mime, dimensions.width, dimensions.height, false))
            }
            val converted = transcoder.decodeAndEncodeJpeg(bytes, MAX_EDGE, MAX_OUTPUT_BYTES, listOf(90, 75, 55))
            if (converted == null || converted.sizeBytes > MAX_OUTPUT_BYTES || converted.width !in 1..MAX_EDGE || converted.height !in 1..MAX_EDGE) return invalid("image_unsupported_or_too_large", "Image could not be safely converted")
            return DomainResult.Ok(converted)
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { return invalid("image_unsupported_or_too_large", "Image could not be safely converted") }
    }
    private fun invalid(code: String, message: String): DomainResult.Err = DomainResult.Err(DomainError.Validation(code, message))
}
