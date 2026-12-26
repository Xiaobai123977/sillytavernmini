package com.stmini.app.webview

import com.stmini.core.model.ChatId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewConsoleLogBufferTest {

    @Test
    fun `enforces 500-entry default ring buffer capacity and evicts oldest entries`() {
        val buffer = WebViewConsoleLogBuffer()
        assertEquals(500, buffer.maxEntries)

        repeat(620) { idx ->
            buffer.append(
                frameId = "runtime:card:floor-1",
                floorId = "floor-1",
                chatId = ChatId("chat-1"),
                level = ConsoleLogLevel.LOG,
                message = "msg-$idx",
                timestampMs = idx.toLong(),
            )
        }

        assertEquals(500, buffer.size)
        val snapshot = buffer.entries.value
        assertEquals(500, snapshot.size)
        assertEquals("msg-120", snapshot.first().message)
        assertEquals("msg-619", snapshot.last().message)
        assertTrue(snapshot.first().id < snapshot.last().id)
    }

    @Test
    fun `truncates oversized log messages to prevent OOM`() {
        val buffer = WebViewConsoleLogBuffer(maxEntries = 10, maxMessageLength = 128)
        val longMsg = "A".repeat(500)
        val entry = buffer.append(
            frameId = "f1",
            floorId = "floor-1",
            chatId = ChatId("chat-1"),
            level = ConsoleLogLevel.ERROR,
            message = longMsg,
            source = "card.js",
            line = 12,
            column = 4,
        )

        assertEquals(128, entry.message.length)
        assertTrue(entry.message.endsWith("…"))
        assertEquals("card.js", entry.source)
        assertEquals(12, entry.line)
        assertEquals(4, entry.column)
    }

    @Test
    fun `supports filtering and clearing by frameId and chatId independently`() {
        val buffer = WebViewConsoleLogBuffer(maxEntries = 50)
        val chatA = ChatId("chat-a")
        val chatB = ChatId("chat-b")

        buffer.append("r:card:f1", "f1", chatA, ConsoleLogLevel.INFO, "a1")
        buffer.append("r:card:f2", "f2", chatA, ConsoleLogLevel.WARN, "a2")
        buffer.append("r:card:f3", "f3", chatB, ConsoleLogLevel.ERROR, "b1")

        assertEquals(1, buffer.entriesForFrame("r:card:f1").size)
        assertEquals(2, buffer.entriesForChat(chatA).size)
        assertEquals(1, buffer.entriesForChat(chatB).size)

        assertEquals(1, buffer.clearFrame("r:card:f1"))
        assertEquals(0, buffer.entriesForFrame("r:card:f1").size)
        assertEquals(2, buffer.size)

        assertEquals(1, buffer.clearChat(chatA))
        assertEquals(0, buffer.entriesForChat(chatA).size)
        assertEquals(1, buffer.entries.value.size)
        assertEquals("b1", buffer.entries.value.single().message)

        buffer.clearAll()
        assertEquals(0, buffer.size)
        assertTrue(buffer.entries.value.isEmpty())
    }

    @Test
    fun `maps wire log level names safely`() {
        assertEquals(ConsoleLogLevel.DEBUG, ConsoleLogLevel.fromWire("debug"))
        assertEquals(ConsoleLogLevel.INFO, ConsoleLogLevel.fromWire("INFO"))
        assertEquals(ConsoleLogLevel.WARN, ConsoleLogLevel.fromWire("warn"))
        assertEquals(ConsoleLogLevel.WARN, ConsoleLogLevel.fromWire("warning"))
        assertEquals(ConsoleLogLevel.ERROR, ConsoleLogLevel.fromWire("error"))
        assertEquals(ConsoleLogLevel.LOG, ConsoleLogLevel.fromWire("log"))
        assertEquals(ConsoleLogLevel.LOG, ConsoleLogLevel.fromWire("unknown"))
        assertEquals(ConsoleLogLevel.LOG, ConsoleLogLevel.fromWire(null))
    }

    @Test
    fun `coordinator exposes console log buffer cleanup and theme token updates without attached host`() {
        val coordinator = WebViewHostCoordinator { }
        val chat = ChatId("chat-99")
        coordinator.consoleLogBuffer.append("r:card:m1", "m1", chat, ConsoleLogLevel.WARN, "warn-1")
        coordinator.consoleLogBuffer.append("r:card:m2", "m2", chat, ConsoleLogLevel.ERROR, "err-2")

        assertEquals(2, coordinator.consoleLogs.value.size)
        assertEquals(1, coordinator.clearConsoleLogsForFrame("r:card:m1"))
        assertEquals(1, coordinator.consoleLogs.value.size)
        assertEquals(1, coordinator.clearConsoleLogsForChat(chat))
        assertTrue(coordinator.consoleLogs.value.isEmpty())

        // Updating theme tokens before host attach must not fail.
        coordinator.updateThemeTokens(SmartThemeCssTokens.light(fontSizeSp = 17f))
        val req = WebViewRenderRequest(floorId = "m1", html = "<p>ok</p>")
        assertEquals(SmartThemeCssTokens.Default, req.themeTokens)
    }
}
