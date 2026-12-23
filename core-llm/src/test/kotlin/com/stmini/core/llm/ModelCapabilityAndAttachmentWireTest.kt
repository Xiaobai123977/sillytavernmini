package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Base64

class ModelCapabilityAndAttachmentWireTest {
    @Test fun protocolGatesManualPdfAndAttachmentBudgetFallbacks() = runBlocking {
        val openPdf = RemoteModelInfo("docs", "Docs", pdf = true)
        assertTrue(ModelCapabilityResolver.resolve(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.CHAT_COMPLETIONS, openPdf, ModelCapabilities()).pdf)
        assertTrue(ModelCapabilityResolver.resolve(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.RESPONSES, openPdf, ModelCapabilities()).pdf)
        assertFalse(ModelCapabilityResolver.resolve(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.CHAT_COMPLETIONS, RemoteModelInfo("plain", "Plain"), ModelCapabilities()).pdf)
        assertFalse(ModelCapabilityResolver.resolve(ProviderKind.ANTHROPIC, null, openPdf, ModelCapabilities(pdfOverride = false)).pdf)
        assertTrue(ModelCapabilityResolver.resolve(ProviderKind.GEMINI, null, RemoteModelInfo("gem", "Gem"), ModelCapabilities(pdfOverride = true)).pdf)
        val admitted = AttachmentBudgetAdmission.admit(listOf(LlmMessage("user", "question", attachments = listOf(
            LlmAttachmentPart.ofInline(AttachmentKind.PDF, "application/pdf", "a.pdf", "AAAA", "pdf fallback"),
            LlmAttachmentPart.ofInline(AttachmentKind.IMAGE, "image/png", "b.png", "BBBB", "image fallback"),
        ))), ResolvedModelCapabilities(vision = true, pdf = false), null).single()
        assertEquals("question\npdf fallback", admitted.content)
        assertEquals(1, admitted.attachments.size)
        assertEquals("BBBB", admitted.attachments.single().base64Data)
        assertTrue(((20L * 1024 * 1024 + 2) / 3) * 4 <= ATTACHMENT_BUDGET_BASE64_CHARS)
    }

    @Test fun invalidInlineBase64FallsBackWithoutConsumingBudget() = runBlocking {
        val fullBudget = "A".repeat(ATTACHMENT_BUDGET_BASE64_CHARS)
        val admitted = AttachmentBudgetAdmission.admit(listOf(LlmMessage("user", "inspect", attachments = listOf(
            LlmAttachmentPart.ofInline(AttachmentKind.IMAGE, "image/png", "bad.png", "éAAA", "invalid image"),
            LlmAttachmentPart.ofInline(AttachmentKind.IMAGE, "image/png", "full.png", fullBudget, "full image"),
        ))), ResolvedModelCapabilities(vision = true), null).single()
        assertEquals("inspect\ninvalid image", admitted.content)
        assertEquals(1, admitted.attachments.size)
        assertEquals(fullBudget, admitted.attachments.single().base64Data)
    }

    @Test fun unsupportedLargePdfDoesNotLoadOrConsumeBudgetBeforeSupportedImage() = runBlocking {
        val requested = mutableListOf<String>()
        val media = object : MediaAttachmentStore {
            override suspend fun put(attachmentId: String, bytes: ByteArray) = DomainResult.Ok(Unit)
            override suspend fun get(attachmentId: String): DomainResult<ByteArray?> {
                requested += attachmentId
                return DomainResult.Ok(ByteArray(2 * 1024 * 1024) { 1 })
            }
            override suspend fun delete(attachmentId: String) = DomainResult.Ok(Unit)
        }
        val message = LlmMessage("user", "inspect", attachments = listOf(
            LlmAttachmentPart.ofReference("large-pdf", AttachmentKind.PDF, "application/pdf", "large.pdf", 20L * 1024 * 1024, "PDF omitted"),
            LlmAttachmentPart.ofReference("small-image", AttachmentKind.IMAGE, "image/png", "small.png", 2L * 1024 * 1024, "Image omitted"),
        ))
        val admitted = AttachmentBudgetAdmission.admit(listOf(message), ResolvedModelCapabilities(vision = true, pdf = false), media).single()
        assertEquals(listOf("small-image"), requested)
        assertEquals(1, admitted.attachments.size)
        assertEquals(2_796_204, admitted.attachments.single().base64Data!!.length)
        assertTrue(admitted.attachments.single().base64Data!!.length <= ATTACHMENT_BUDGET_BASE64_CHARS)
    }

    @Test fun fourWireProtocolsSendExpectedAttachmentJson() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val store = TestSecretStore()
            val p = provider("p1", server.url("/").toString(), ProviderKind.OPENAI_COMPATIBLE)
            store.values[p.secretRef] = SecretMaterial.of("secret-token")
            val repo = JvmAiConfigRepository(store, listOf(p), listOf(pool()))
            val cases = listOf(
                Triple(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.CHAT_COMPLETIONS, "file"),
                Triple(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.RESPONSES, "input_file"),
                Triple(ProviderKind.ANTHROPIC, null, "document"),
                Triple(ProviderKind.GEMINI, null, "inlineData"),
            )
            for ((kind, mode, expected) in cases) {
                server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}],"output":[],"content":[],"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""))
                val base = if (kind == ProviderKind.OPENAI_COMPATIBLE) server.url("/v1").toString() else server.url("/").toString()
                val cfg = provider("p1", base, kind)
                val target = ResolvedExecutionTarget.of(PoolEntryId("x"), cfg.id, kind, cfg.baseUrl, mode, "test", emptyMap(), emptySet(), SecretMaterial.of("secret-token"), SamplingConfig.of(), ResolvedModelCapabilities(vision = true, pdf = true))
                val client = OkHttpLlmClient(repo, store, OkHttpClient(), privateRequestFilter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false)))
                val attachment = LlmAttachmentPart.ofInline(AttachmentKind.PDF, "application/pdf", "scan.pdf", Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)), "fallback")
                val req = LlmRequest.of("s", listOf(LlmMessage("user", "read", attachments = listOf(attachment))), SamplingConfig.of(), false)
                client.stream(GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig()), req).toList()
                val request = server.takeRequest()
                val raw = request.body.readUtf8()
                assertTrue(raw.contains("\"$expected\"") || raw.contains(expected), raw)
                assertFalse(raw.contains("secret-token"))
            }
        } finally { server.shutdown() }
    }
}
