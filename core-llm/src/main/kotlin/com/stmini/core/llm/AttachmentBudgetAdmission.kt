package com.stmini.core.llm

import com.stmini.core.model.*
import java.util.Base64

const val ATTACHMENT_BUDGET_BASE64_CHARS = 28 * 1024 * 1024
private const val MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024

object AttachmentBudgetAdmission {
    suspend fun admit(messages: List<LlmMessage>, capabilities: ResolvedModelCapabilities, mediaAttachmentStore: MediaAttachmentStore?): List<LlmMessage> {
        var remaining = ATTACHMENT_BUDGET_BASE64_CHARS
        return messages.map { message ->
            val admitted = message.attachments.map { attachment ->
                val allowed = when (attachment.kind) { AttachmentKind.IMAGE -> capabilities.vision; AttachmentKind.PDF -> capabilities.pdf; AttachmentKind.DOCUMENT_TEXT -> false }
                if (!allowed) return@map attachment.fallbackText
                val inline = attachment.base64Data
                if (inline != null) {
                    if (!isStrictBase64(inline)) return@map attachment.fallbackText
                    if (inline.length > remaining) return@map attachment.fallbackText
                    remaining -= inline.length
                    attachment
                } else {
                    if (attachment.sizeBytes !in 1L..MAX_ATTACHMENT_BYTES) return@map attachment.fallbackText
                    val expected = ((attachment.sizeBytes + 2L) / 3L) * 4L
                    if (expected > remaining) return@map attachment.fallbackText
                    val id = attachment.attachmentId ?: return@map attachment.fallbackText
                    val bytes = when (val result = mediaAttachmentStore?.get(id) ?: DomainResult.Ok(null)) {
                        is DomainResult.Ok -> result.value
                        is DomainResult.Err -> null
                    } ?: return@map attachment.fallbackText
                    if (bytes.size.toLong() != attachment.sizeBytes || bytes.isEmpty() || bytes.size.toLong() > MAX_ATTACHMENT_BYTES) return@map attachment.fallbackText
                    val encoded = Base64.getEncoder().encodeToString(bytes)
                    if (encoded.length > remaining) return@map attachment.fallbackText
                    remaining -= encoded.length
                    LlmAttachmentPart.ofInline(attachment.kind, attachment.mimeType, attachment.fileName, encoded, attachment.fallbackText, id)
                }
            }
            val text = (listOf(message.content) + admitted.filterIsInstance<String>()).filter { it.isNotEmpty() }.joinToString("\n")
            val parts = admitted.filterIsInstance<LlmAttachmentPart>()
            LlmMessage(message.role, text, message.name, parts)
        }
    }

    private fun isStrictBase64(value: String): Boolean = value.isNotEmpty() && BASE64_PATTERN.matches(value)

    private val BASE64_PATTERN = Regex("(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?")
}
