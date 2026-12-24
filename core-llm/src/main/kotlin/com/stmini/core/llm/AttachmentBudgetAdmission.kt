package com.stmini.core.llm

import com.stmini.core.model.*
import java.util.Base64

const val ATTACHMENT_BUDGET_BASE64_CHARS = 28 * 1024 * 1024
private const val MAX_ATTACHMENT_BYTES = 64L * 1024 * 1024

object AttachmentBudgetAdmission {
    suspend fun admit(messages: List<LlmMessage>, capabilities: ResolvedModelCapabilities, mediaAttachmentStore: MediaAttachmentStore?): List<LlmMessage> {
        var remaining = ATTACHMENT_BUDGET_BASE64_CHARS
        return messages.map { message ->
            val admitted = message.attachments.map { attachment ->
                val inline = attachment.base64Data
                if (inline != null) {
                    if (inline.length > remaining) throw IllegalArgumentException("Attachment exceeds 28 MiB encoded budget")
                    if (inline.any { !(it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' ) }) throw IllegalArgumentException("Attachment contains invalid Base64")
                    remaining -= inline.length
                    attachment
                } else {
                    if (attachment.sizeBytes !in 1L..MAX_ATTACHMENT_BYTES) throw IllegalArgumentException("Attachment exceeds 64 MiB file budget")
                    val expected = ((attachment.sizeBytes + 2L) / 3L) * 4L
                    if (expected > remaining) throw IllegalArgumentException("Attachment exceeds 28 MiB encoded budget")
                    val id = attachment.attachmentId ?: throw IllegalArgumentException("Attachment bytes are unavailable")
                    val bytes = when (val result = mediaAttachmentStore?.get(id) ?: DomainResult.Ok(null)) {
                        is DomainResult.Ok -> result.value
                        is DomainResult.Err -> throw IllegalStateException(result.error.message)
                    } ?: throw IllegalStateException("Attachment bytes are unavailable")
                    if (bytes.size.toLong() != attachment.sizeBytes || bytes.isEmpty() || bytes.size.toLong() > MAX_ATTACHMENT_BYTES) throw IllegalArgumentException("Attachment bytes violate declared size")
                    val encoded = Base64.getEncoder().encodeToString(bytes)
                    if (encoded.length > remaining) throw IllegalArgumentException("Attachment exceeds 28 MiB encoded budget")
                    remaining -= encoded.length
                    LlmAttachmentPart.ofInline(attachment.kind, attachment.mimeType, attachment.fileName, encoded, attachment.fallbackText, id)
                }
            }
            val text = (listOf(message.content) + admitted.filterIsInstance<String>()).filter { it.isNotEmpty() }.joinToString("\n")
            val parts = admitted.filterIsInstance<LlmAttachmentPart>()
            LlmMessage(message.role, text, message.name, parts)
        }
    }

}
