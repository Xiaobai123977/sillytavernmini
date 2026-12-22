package com.stmini.app

import com.stmini.app.webview.BlobUrlRegistry
import com.stmini.app.webview.HeightReportTracker
import com.stmini.app.webview.WebViewBootstrapBuilder
import com.stmini.app.webview.WebViewOriginPolicy
import com.stmini.app.webview.WebViewRequestInterceptor
import com.stmini.app.webview.WebViewWindowPolicy
import com.stmini.core.model.BridgeSecurityPolicy
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WebViewSandboxPolicyTest {
    @Test
    fun `request gate rejects local unsafe schemes and mixed content`() {
        val interceptor = WebViewRequestInterceptor()
        listOf("file:///etc/passwd", "content://provider/item", "javascript:alert(1)", "http://example.com/image.png")
            .forEach { assertFalse(interceptor.intercept(it).allowed, it) }
        assertFalse(interceptor.intercept("https://outside.example/path").allowed)
        val allowlisted = WebViewRequestInterceptor(BridgeSecurityPolicy.of(allowExternalHttps = true, allowedExternalHttpsHosts = setOf("cdn.example")))
        assertTrue(allowlisted.intercept("https://cdn.example/a.js").allowed)
        assertFalse(allowlisted.intercept("https://other.example/a.js").allowed)
    }

    @Test
    fun `virtual origins are isolated and carry strict CSP`() {
        val interceptor = WebViewRequestInterceptor()
        val host = interceptor.intercept("https://host.stmini.local/index.html")
        val vendor = interceptor.intercept("https://vendor.stmini.local/index.js")
        assertTrue(host.allowed)
        assertTrue(vendor.allowed)
        val hostCsp = interceptor.cspFor("https://host.stmini.local/index.html")!!
        val vendorCsp = interceptor.cspFor("https://vendor.stmini.local/index.js")!!
        assertTrue(hostCsp.contains("default-src 'none'"))
        assertTrue(hostCsp.contains("script-src 'self' https://vendor.stmini.local"))
        assertFalse(hostCsp.substringAfter("script-src ").substringBefore(';').contains("'unsafe-inline'"))
        assertTrue(vendorCsp.contains("default-src 'none'"))
        assertFalse(vendorCsp.contains("https://host.stmini.local"))
        val origins = WebViewOriginPolicy()
        assertTrue(origins.hostOrigin != origins.vendorOrigin)
    }

    @Test
    fun `bootstrap verifies source and uses isolated message channels and overlays`() {
        val js = WebViewBootstrapBuilder.build()
        assertTrue(js.contains("event.source !== registered.contentWindow"))
        assertTrue(js.contains("new MessageChannel()"))
        assertTrue(js.contains("SyncReadModel"))
        assertTrue(js.contains("readWriteRead"))
        assertTrue(js.contains("commit_failed"))
        assertTrue(js.contains("seenEventIds"))
        assertTrue(js.contains("contentRevision"))
        assertFalse(js.contains("postMessage('*'"))
        assertFalse(js.contains("postMessage(\"*\""))
        assertFalse(js.contains("addJavascriptInterface"))
    }

    @Test
    fun `window retains six active floors and downgrades oldest`() {
        val window = WebViewWindowPolicy()
        val downgraded = (1..7).flatMap { window.put("floor-$it", "<p>$it</p>", "summary-$it") }
        assertEquals(6, window.activeIds().size)
        assertEquals("floor-1", downgraded.single().id)
        assertFalse(window.floors().first().active)
        assertEquals("summary-1", window.floors().first().summary)
    }

    @Test
    fun `height reports reject stale sequence clamp and apply hysteresis`() {
        val tracker = HeightReportTracker(minHeightPx = 100, maxHeightPx = 500, hysteresisPx = 2)
        assertEquals(100, tracker.accept(HeightReportTracker.Report("f", 1, 1, 0))!!.height)
        assertNull(tracker.accept(HeightReportTracker.Report("f", 400, 1, 0)))
        assertNull(tracker.accept(HeightReportTracker.Report("f", 101, 2, 0)))
        assertEquals(103, tracker.accept(HeightReportTracker.Report("f", 103, 3, 1))!!.height)
        assertEquals(500, tracker.accept(HeightReportTracker.Report("f", 900, 4, 2))!!.height)
    }

    @Test
    fun `blob registry enforces entry and byte budgets with revoke candidates`() {
        val registry = BlobUrlRegistry(maxEntries = 32, maxTotalBytes = 16L * 1024 * 1024)
        repeat(32) { assertTrue(registry.register("blob:test-$it", 1).accepted) }
        val entryEviction = registry.register("blob:test-32", 1)
        assertEquals(listOf("blob:test-0"), entryEviction.evictedUrls)
        val sizeRegistry = BlobUrlRegistry(maxEntries = 32, maxTotalBytes = 16L * 1024 * 1024)
        sizeRegistry.register("blob:large", 15L * 1024 * 1024)
        val sizeEviction = sizeRegistry.register("blob:small", 2L * 1024 * 1024)
        assertEquals(listOf("blob:large"), sizeEviction.evictedUrls)
        assertEquals(2L * 1024 * 1024, sizeRegistry.totalBytes())
        assertFalse(sizeRegistry.register("blob:oversize", 17L * 1024 * 1024).accepted)
    }
}
