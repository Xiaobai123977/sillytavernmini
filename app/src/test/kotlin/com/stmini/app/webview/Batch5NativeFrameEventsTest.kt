package com.stmini.app.webview

import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.ChatId
import com.stmini.core.model.DomainResult
import com.stmini.core.model.FrameKind
import com.stmini.core.model.TavernContextMessage
import com.stmini.core.model.TavernContextSnapshot
import com.stmini.core.model.TavernEvent
import com.stmini.core.model.TavernEventType
import com.stmini.core.runtime.ExtensionApprovalStoreImpl
import com.stmini.core.runtime.WebViewBridgeImpl
import com.stmini.core.runtime.xiaobaix.XiaobaiContextBridge
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch5NativeFrameEventsTest {
    private class Harness(maxPending: Int = 8) {
        val bridge = WebViewBridgeImpl(ExtensionApprovalStoreImpl())
        val delivered = mutableListOf<Pair<String, XiaobaiContextBridge.ContextEvent>>()
        val context = XiaobaiContextBridge(maxPendingPerFrame = maxPending) { frameId, event -> delivered += frameId to event }
        val session = NativeFrameSession(
            bridge, 77L, BlobUrlRegistry(revokeObjectUrl = {}), HeightReportTracker(), { _, _ -> }, context,
        )
    }

    @Test
    fun `native frames receive only same-chat events after ready and expose isolated snapshots`() = runBlocking {
        withTimeout(10_000) {
            val harness = Harness()
            val session = harness.session
            session.contextEventSink = { frameId, event -> harness.delivered += frameId to event }
            val host = session.register("host", FrameKind.HOST, emptySet())
            val chatA = ChatId("chat-a")
            val chatB = ChatId("chat-b")
            val frameA = session.register("card-a", FrameKind.MESSAGE_FRAME, setOf("xiaobai.context.get"), chatId = chatA)
            val frameB = session.register("card-b", FrameKind.MESSAGE_FRAME, setOf("xiaobai.context.get"), chatId = chatB)
            assertTrue(session.activate(host, HOST_ORIGIN))
            assertTrue(session.activate(frameA, HOST_ORIGIN))
            assertTrue(session.activate(frameB, HOST_ORIGIN))

            assertEquals(1, session.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_SENT, chatA, mapOf("messageId" to "m1"))))
            assertEquals(1, session.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_RECEIVED, chatB, mapOf("messageId" to "m2"))))
            assertEquals(1, session.dispatchEvent(TavernEvent.of(TavernEventType.CHAT_CHANGED, null, mapOf("reason" to "test"))))
            assertEquals(0, session.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_SENT, ChatId("chat-unknown"))))
            assertEquals(1, harness.context.pendingCount("card-a", 77))
            assertEquals(1, harness.context.pendingCount("card-b", 77))
            assertEquals(1, harness.context.pendingCount("host", 77))
            assertTrue(harness.delivered.isEmpty())

            assertEquals(1, session.markReady(frameA))
            assertEquals(listOf("card-a" to TavernEventType.MESSAGE_SENT), harness.delivered.map { it.first to it.second.name })
            assertEquals(1, session.markReady(frameB))
            assertEquals("card-b", harness.delivered.last().first)
            assertEquals(TavernEventType.MESSAGE_RECEIVED, harness.delivered.last().second.name)
            assertEquals(1, session.markReady(host))
            assertEquals("host", harness.delivered.last().first)
            assertEquals(TavernEventType.CHAT_CHANGED, harness.delivered.last().second.name)

            val snapA = TavernContextSnapshot.of(
                chatId = "chat-a", characterId = "char-a", name1 = "You", name2 = "Ada", model = "model-a",
                chat = listOf(TavernContextMessage("Ada", false, false, "hi", swipeId = 0)),
            )
            val snapB = TavernContextSnapshot.of(chatId = "chat-b", characterId = "char-b", name1 = "You", name2 = "Bob", model = "model-b")
            session.updateContext(snapA)
            session.updateContext(snapB)
            assertEquals("chat-a", session.contextSnapshot(frameA)?.chatId)
            assertEquals("chat-b", session.contextSnapshot(frameB)?.chatId)
            assertNull(session.contextSnapshot(frameA, requestedChatId = "chat-b"))
            assertNull(session.contextSnapshot(frameB, requestedChatId = "chat-a"))
            assertEquals("Ada", session.contextJson(frameA)?.get("name2")?.jsonPrimitive?.content)
            assertEquals("model-b", session.contextJson(frameB)?.get("model")?.jsonPrimitive?.content)

            // Inactive/unactivated frames cannot observe context snapshots.
            val inactive = session.register("card-c", FrameKind.MESSAGE_FRAME, emptySet(), chatId = chatA)
            assertNull(session.contextSnapshot(inactive))
            assertNull(session.contextSnapshot(inactive, requestedChatId = "chat-a"))

            // NativeFrameSession stays on the normal authenticated bridge path.
            val hostAuth = session.verifiedAuth(frameA, HOST_ORIGIN, kotlinx.serialization.json.JsonObject(frameA.binding() + ("sourceOrigin" to kotlinx.serialization.json.JsonPrimitive(HOST_ORIGIN))))
            assertTrue(hostAuth != null)
            val response = session.request(frameA, hostAuth, null)
            assertEquals(BridgeResponseStatus.PROTOCOL_ERROR, response.status)
        }
    }

    @Test
    fun `bounded pre-ready queue drops oldest and keeps only same chat events`() = runBlocking {
        withTimeout(10_000) {
            val harness = Harness(maxPending = 3)
            val session = harness.session
            session.contextEventSink = { frameId, event -> harness.delivered += frameId to event }
            val chat = ChatId("chat-q")
            val frame = session.register("card-q", FrameKind.MESSAGE_FRAME, emptySet(), chatId = chat)
            assertTrue(session.activate(frame, HOST_ORIGIN))
            for (index in 0 until 6) {
                assertEquals(1, session.dispatchEvent(TavernEvent.of(TavernEventType.VARIABLE_UPDATED, chat, mapOf("index" to index.toString()))))
            }
            // Event for another chat must not consume this frame's queue or leak into it.
            assertEquals(0, session.dispatchEvent(TavernEvent.of(TavernEventType.MESSAGE_UPDATED, ChatId("other"), mapOf("messageId" to "x"))))
            assertEquals(3, harness.context.pendingCount("card-q", 77))
            assertEquals(3, session.markReady(frame))
            assertEquals(3, harness.delivered.size)
            assertEquals(listOf("3", "4", "5"), harness.delivered.map { it.second.payload["index"] })
            assertTrue(harness.delivered.all { it.first == "card-q" })
        }
    }
}
