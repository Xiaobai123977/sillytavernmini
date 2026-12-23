package com.stmini.core.model

enum class AttachmentKind { IMAGE, PDF, DOCUMENT_TEXT }
data class ImageDimensions(val width: Int, val height: Int)

class SafeImageAttachment(bytes: ByteArray, val mimeType: String, val width: Int, val height: Int, val converted: Boolean) {
    private val content = bytes.copyOf()
    val sizeBytes: Long get() = content.size.toLong()
    fun copyBytes(): ByteArray = content.copyOf()
    override fun equals(other: Any?) = other is SafeImageAttachment && mimeType == other.mimeType && width == other.width && height == other.height && converted == other.converted && content.contentEquals(other.content)
    override fun hashCode() = 31 * (31 * (31 * (31 * content.contentHashCode() + mimeType.hashCode()) + width) + height) + converted.hashCode()
    override fun toString() = "SafeImageAttachment(sizeBytes=$sizeBytes, mimeType=$mimeType, width=$width, height=$height, converted=$converted)"
}

data class ExtractedDocumentSample(val text: String, val usedChars: Int, val omittedChars: Int, val sourceFormat: String) {
    override fun toString() = "ExtractedDocumentSample(usedChars=$usedChars, omittedChars=$omittedChars, sourceFormat=$sourceFormat)"
}
data class ChatAttachmentRef(val attachmentId: String, val kind: AttachmentKind, val mimeType: String, val fileName: String, val sizeBytes: Long, val fallbackText: String, val width: Int? = null, val height: Int? = null) {
    override fun toString() = "ChatAttachmentRef(attachmentId=$attachmentId, kind=$kind, mimeType=$mimeType, fileName=$fileName, sizeBytes=$sizeBytes, hasFallbackText=${fallbackText.isNotEmpty()}, width=$width, height=$height)"
}

class PendingUserAttachment private constructor(
    val kind: AttachmentKind,
    val mimeType: String,
    val fileName: String,
    bytes: ByteArray?,
    val extractedText: String?,
    val fallbackText: String,
    val width: Int?,
    val height: Int?,
) {
    private val content = bytes?.copyOf()
    val sizeBytes: Long get() = content?.size?.toLong() ?: 0L
    fun copyBytes(): ByteArray? = content?.copyOf()
    override fun equals(other: Any?) = other is PendingUserAttachment && kind == other.kind && mimeType == other.mimeType && fileName == other.fileName && extractedText == other.extractedText && fallbackText == other.fallbackText && width == other.width && height == other.height && ((content == null && other.content == null) || (content != null && other.content != null && content.contentEquals(other.content)))
    override fun hashCode() = 31 * (31 * (31 * (31 * (31 * (31 * kind.hashCode() + mimeType.hashCode()) + fileName.hashCode()) + (content?.contentHashCode() ?: 0)) + (extractedText?.hashCode() ?: 0)) + fallbackText.hashCode()) + (width ?: 0) + (height ?: 0)
    override fun toString() = "PendingUserAttachment(kind=$kind, mimeType=$mimeType, fileName=$fileName, sizeBytes=$sizeBytes, hasExtractedText=${extractedText != null}, fallbackLength=${fallbackText.length})"
    companion object {
        fun of(
            kind: AttachmentKind,
            mimeType: String,
            fileName: String,
            bytes: ByteArray? = null,
            extractedText: String? = null,
            width: Int? = null,
            height: Int? = null,
            fallbackText: String = extractedText.orEmpty(),
        ) = PendingUserAttachment(kind, mimeType, fileName, bytes, extractedText, fallbackText, width, height)
    }
}

class LlmAttachmentPart private constructor(val attachmentId: String?, val kind: AttachmentKind, val mimeType: String, val fileName: String, val sizeBytes: Long, val base64Data: String?, val fallbackText: String) {
    override fun equals(other: Any?) = other is LlmAttachmentPart && attachmentId == other.attachmentId && kind == other.kind && mimeType == other.mimeType && fileName == other.fileName && sizeBytes == other.sizeBytes && base64Data == other.base64Data && fallbackText == other.fallbackText
    override fun hashCode() = listOf(attachmentId, kind, mimeType, fileName, sizeBytes, base64Data, fallbackText).hashCode()
    override fun toString() = "LlmAttachmentPart(attachmentId=$attachmentId, kind=$kind, mimeType=$mimeType, fileName=$fileName, sizeBytes=$sizeBytes, hasInlineData=${base64Data != null})"
    companion object {
        fun ofReference(attachmentId: String, kind: AttachmentKind, mimeType: String, fileName: String, sizeBytes: Long, fallbackText: String) = LlmAttachmentPart(attachmentId, kind, mimeType, fileName, sizeBytes, null, fallbackText)
        fun ofInline(kind: AttachmentKind, mimeType: String, fileName: String, base64Data: String, fallbackText: String, attachmentId: String? = null) = LlmAttachmentPart(attachmentId, kind, mimeType, fileName, 0L, base64Data, fallbackText)
    }
}

data class ModelCapabilities(val visionOverride: Boolean? = null, val pdfOverride: Boolean? = null)
data class ResolvedModelCapabilities(val vision: Boolean = false, val pdf: Boolean = false)
