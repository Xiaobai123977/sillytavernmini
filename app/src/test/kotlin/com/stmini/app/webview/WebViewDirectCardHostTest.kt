package com.stmini.app.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewDirectCardHostTest {
    @Test fun `card bootstrap uses a plain iframe and the shared local origin`() {
        val script = WebViewBootstrapBuilder.build()
        assertFalse(script.contains("setAttribute('sandbox'"))
        assertFalse(script.contains("event.origin !== 'null'"))
        assertFalse(script.contains("tokenGeneration"))
        assertNotNull(WebViewRequestInterceptor().intercept("$HOST_ORIGIN/index.html", mainFrame = true).resource)
    }

    @Test fun `external card resources are left for Chromium networking`() {
        val interceptor = WebViewRequestInterceptor()
        assertTrue(interceptor.intercept("https://cdn.example.test/library.js").resource == null)
        val card = WebViewRequestInterceptor(cardResource = { path ->
            WebViewRequestInterceptor.VirtualWebResource(path.toByteArray(), "text/html")
        })
        assertNotNull(card.intercept("$HOST_ORIGIN/card/installed-card").resource)
    }

    @Test fun `floor window retires the oldest live card and height is rate limited and clamped`() {
        val floors = FloorWindowPolicy()
        repeat(6) { floors.put("floor-$it", "summary-$it") }
        assertEquals(6, floors.floors().count { it.active })
        assertEquals(true, floors.floors().first { it.id == "floor-0" }.active)

        var time = 100L
        val tracker = HeightReportTracker(nowMs = { time })
        val key = HeightReportTracker.Key("card", 7)
        val initial = tracker.accept(HeightReportTracker.Report(key, 9000, 1, 1))
        assertEquals(8192, initial?.height)
        assertEquals(null, tracker.accept(HeightReportTracker.Report(key, 300, 2, 2)))
        time += 65
        assertEquals(300, tracker.flush(key)?.height)
    }

    @Test fun `bootstrap exposes TavernHelper shims and syncs iframe height`() {
        val script = WebViewBootstrapBuilder.build()
        assertTrue(script.contains("entry.frame.style.height"))
        assertTrue(script.contains("window.TavernHelper = {"))
        assertTrue(script.contains("triggerSlash"))
        assertTrue(script.contains("window.triggerSlash = triggerSlash"))
        assertTrue(script.contains("window.getVariables = getVariables"))
        assertTrue(script.contains("window.insertOrAssignVariables = insertOrAssignVariables"))
        assertTrue(script.contains("window.replaceVariables = replaceVariables"))
        assertTrue(script.contains("tavern.triggerSlash"))
        assertTrue(script.contains("tavern.worldbook.getCharWorldbookNames"))
    }
}
