package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class TriggerSlashApprovalTest {
    @Test fun `trigger slash denies nested forbidden before approval and maps safe tiers to capabilities`() = runBlocking {
        val approvals = ExtensionApprovalStoreImpl()
        val executions = AtomicInteger()
        val slash = object : SlashCommandPort {
            override fun classify(script: String): DomainResult<SlashClassification> = when {
                "deletechat" in script -> DomainResult.Ok(SlashClassification(SlashPermissionTier.FORBIDDEN, null, "deletechat"))
                "setvar" in script -> DomainResult.Ok(SlashClassification(SlashPermissionTier.WRITE_CHAT, "stscript.write_chat"))
                else -> DomainResult.Ok(SlashClassification(SlashPermissionTier.READ, "stscript.read"))
            }
            override suspend fun execute(script: String, chatId: ChatId?, messageId: MessageId?, swipeIndex: Int?, extensionId: String?, scopeEpoch: Long): DomainResult<String> {
                executions.incrementAndGet()
                return DomainResult.Ok("ok")
            }
        }
        val bridge = WebViewBridgeImpl(approvals, slashCommandPort = slash)
        val spec = FrameRegistration.of("slash-frame", FrameKind.MESSAGE_FRAME, "null", 44,
            chatId = ChatId("chat"), messageId = MessageId("msg"), swipeIndex = 1, extensionId = "ext",
            runtimeId = "runtime", authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY)
        val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
        bridge.bindWindowProxy(spec.frameId, "proxy")
        val auth = BridgeAuthContext.of("proxy", "runtime", spec.frameId, handle.frameToken, "null", handle.tokenGeneration)
        fun raw(script: String) = """{"requestId":"q","frameId":"slash-frame","scopeEpoch":44,"method":"tavern.triggerSlash","params":{"script":${kotlinx.serialization.json.JsonPrimitive(script)}}}""".toByteArray()

        val forbidden = bridge.handleAuthenticatedMessage(auth, raw("/if true {: /deletechat :}"))
        assertEquals(BridgeResponseStatus.DENIED, forbidden.status)
        assertEquals("stscript_command_forbidden", forbidden.errorCode)
        assertTrue((approvals.listPending() as DomainResult.Ok).value.isEmpty())
        assertEquals(0, executions.get())

        val read = bridge.handleAuthenticatedMessage(auth, raw("/echo hello"))
        assertEquals(BridgeResponseStatus.APPROVAL_REQUIRED, read.status)
        assertEquals("stscript.read", (approvals.listPending() as DomainResult.Ok).value.single().capability)
        val write = bridge.handleAuthenticatedMessage(auth, raw("/setvar hp 42"))
        assertEquals(BridgeResponseStatus.APPROVAL_REQUIRED, write.status)
        assertEquals("stscript.write_chat", (approvals.listPending() as DomainResult.Ok).value.last().capability)
    }
}
