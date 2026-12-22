package com.stmini.app

import android.webkit.WebSettings
import com.stmini.app.webview.*
import com.stmini.core.model.BridgeSecurityPolicy
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.UnknownHostException

class WebViewSandboxPolicyTest {
    private val external = BridgeSecurityPolicy.of(allowExternalHttps = true, allowedExternalHttpsHosts = setOf("cdn.example", "redirect.example"))
    private val publicV4 = InetAddress.getByName("93.184.216.34")
    private val publicV6 = InetAddress.getByName("2606:4700::1111")

    @Test
    fun `WebSettings explicitly disable local access mixed content and windows`() {
        val settings = WebViewSettingsPolicy()
        assertFalse(settings.allowFileAccess)
        assertFalse(settings.allowContentAccess)
        assertFalse(settings.allowFileAccessFromFileURLs)
        assertFalse(settings.allowUniversalAccessFromFileURLs)
        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, settings.mixedContentMode)
        assertFalse(settings.javaScriptCanOpenWindowsAutomatically)
        assertFalse(settings.supportMultipleWindows)
        assertTrue(settings.blockNetworkLoads)
    }

    @Test
    fun `only the standard shell origin can navigate the main frame`() {
        listOf(HOST_PAGE, "https://host.stmini.local:443/index.html").forEach { url ->
            assertTrue(WebViewNavigationPolicy.allowsMainFrame(url))
            assertFalse(WebViewNavigationPolicy.shouldBlockNavigation(url, true) { false })
        }
        val blocked = listOf("$VENDOR_ORIGIN/index.js", "$CARD_ORIGIN/card/a", "https://cdn.example/path",
            "https://host.stmini.local:8443", "https://user:pass@host.stmini.local", "https://host.stmini.local:",
            "http://host.stmini.local", "content://provider/item", "about:blank", "javascript:void(0)")
        blocked.forEach { assertTrue(WebViewNavigationPolicy.shouldBlockNavigation(it, true) { true }, it) }
        val interceptor = WebViewRequestInterceptor(WebViewOriginPolicy(external), WebViewDnsResolver { listOf(publicV4) })
        assertFalse(interceptor.intercept("https://cdn.example/media", mainFrame = true).allowed)
        assertTrue(interceptor.intercept("https://cdn.example/media").allowed)
        assertTrue(interceptor.intercept("$VENDOR_ORIGIN/index.js").allowed)
        assertTrue(WebViewNavigationPolicy.shouldBlockNavigation("$VENDOR_ORIGIN/index.js", false) { true })
        assertFalse(WebViewNavigationPolicy.shouldBlockNavigation("$CARD_ORIGIN/card/a", false) { it == "/card/a" })
        assertTrue(WebViewNavigationPolicy.shouldBlockNavigation("$CARD_ORIGIN/card/a", false) { false })
        assertFalse(WebViewNavigationPolicy.allowsPopup())
    }

    @Test
    fun `only a complete allowlisted origin reaches DNS and every address must be public`() {
        val resolved = mutableListOf<String>()
        var addresses = listOf(publicV4, publicV6)
        val gate = WebViewRequestInterceptor(WebViewOriginPolicy(external, mapOf("cdn.example" to setOf(443, 8443))),
            WebViewDnsResolver { resolved += it; addresses })
        val blocked = listOf("https://host.stmini.local:8443/index.html", "https://vendor.stmini.local:8443/index.js",
            "https://cdn.example:444/a", "https://u:p@cdn.example/a", "https://cdn.example./a", "http://cdn.example/a",
            "https://127.0.0.1/a", "https://[::1]/a", "https://0x7f.1/a", "https://2130706433/a",
            "https://unknown.example/a", "https://cdn.example:65536/a")
        blocked.forEach { assertFalse(gate.intercept(it).allowed, it) }
        assertTrue(resolved.isEmpty())
        assertEquals(addresses, gate.intercept("https://cdn.example:8443/a").network?.addresses)
        assertFalse(WebViewRequestInterceptor(WebViewOriginPolicy(external), WebViewDnsResolver { listOf(publicV4) })
            .intercept("https://cdn.example:8443/a").allowed)
        listOf("0.0.0.0", "127.1.2.3", "10.0.0.1", "169.254.169.254", "192.168.3.1", "172.16.0.1", "100.64.0.1",
            "224.0.0.1", "240.0.0.1", "198.18.0.1", "192.0.2.1", "::", "::1", "fc00::3", "fe80::3", "ff02::1",
            "::ffff:127.0.0.1", "2001:db8::1", "2002::1").forEach { unsafe ->
            addresses = listOf(publicV4, InetAddress.getByName(unsafe))
            assertEquals("dns_address_denied", gate.intercept("https://cdn.example/a").reason, unsafe)
        }
        addresses = emptyList()
        assertFalse(gate.intercept("https://cdn.example/a").allowed)
        val noDns = WebViewRequestInterceptor(WebViewOriginPolicy(external), WebViewDnsResolver { throw UnknownHostException(it) })
        assertEquals("dns_failed", noDns.intercept("https://cdn.example/a").reason)
    }

    @Test
    fun `redirects repeat origin validation and fresh DNS before returning pinned addresses`() {
        var latest = publicV4
        val gate = WebViewRequestInterceptor(WebViewOriginPolicy(external), WebViewDnsResolver { listOf(latest) })
        val first = gate.intercept("https://cdn.example/a/start").network!!
        assertEquals(listOf(publicV4), first.addresses)
        latest = publicV6
        assertEquals("https://cdn.example/b", gate.redirect(first, "../b")?.uri.toString())
        assertEquals(listOf(publicV6), gate.redirect(first, "/b")?.addresses)
        listOf("//redirect.example/a", "https://cdn.example:8443/a", "https://user@cdn.example/a",
            "https://host.stmini.local/index.html", "http://cdn.example/a").forEach { assertNull(gate.redirect(first, it), it) }
        latest = InetAddress.getByName("100.127.0.1")
        assertNull(gate.redirect(first, "/b"))
    }

    @Test
    fun `the shell runs only trusted scripts and cards carry a second sandbox boundary`() {
        val gate = WebViewRequestInterceptor(WebViewOriginPolicy(external))
        val host = gate.intercept(HOST_PAGE).resource!!
        assertTrue(host.csp.contains("frame-src $CARD_ORIGIN"))
        assertTrue(host.csp.contains("script-src 'self' $VENDOR_ORIGIN"))
        assertFalse(host.csp.substringAfter("script-src ").substringBefore(';').contains("'unsafe-inline'"))
        assertTrue(host.body.decodeToString().contains("defer src=\"/bootstrap.js\""))
        val card = gate.cardDocument("<p>card</p>")
        assertTrue(card.csp.contains("sandbox allow-scripts"))
        assertTrue(card.csp.contains("frame-ancestors $HOST_ORIGIN"))
        assertTrue(card.csp.contains("connect-src 'none'"))
        assertTrue(card.csp.contains("https://cdn.example"))
        assertFalse(gate.intercept("$CARD_ORIGIN/card/missing").allowed)
    }

    @Test
    fun `retired floors are bounded and can be removed independently`() {
        val policy = FloorWindowPolicy(maxActiveFrames = 2, maxTotalFloors = 3)
        policy.put("a", "summary a")
        policy.put("b")
        assertEquals(listOf(FloorWindowPolicy.Floor("a", "summary a", false)), policy.put("c").retired)
        assertEquals(listOf("a"), policy.put("d").evicted)
        repeat(1_000) { policy.put("floor-$it") }
        assertEquals(3, policy.floors().size)
        assertEquals(listOf("floor-998", "floor-999"), policy.floors().filter { it.active }.map { it.id })
        policy.remove("floor-999")
        assertEquals(2, policy.floors().size)
        policy.clear()
        assertTrue(policy.floors().isEmpty())
    }

    @Test
    fun `height uses generation and epoch with monotonic revision and debounce`() {
        var now = 0L
        val tracker = HeightReportTracker(100, 500, 2, 50) { now }
        val key = HeightReportTracker.Key("f", 1, 2)
        fun report(height: Int, sequence: Long, revision: Long, identity: HeightReportTracker.Key = key) =
            tracker.accept(HeightReportTracker.Report(identity, height, sequence, revision))?.height
        assertEquals(100, report(1, 1, 0))
        assertNull(report(200, 2, 1))
        now += 50
        assertNull(report(200, 3, 0))
        assertNull(report(200, 2, 1))
        assertNull(report(101, 3, 1))
        assertEquals(500, report(900, 1, 2))
        assertEquals(110, report(110, 1, 0, key.copy(tokenGeneration = 2)))
        assertEquals(110, report(110, 1, 0, key.copy(scopeEpoch = 3)))
        tracker.revokeEpoch(2)
        assertNull(report(110, 1, 0, key.copy(scopeEpoch = 3)))
        assertEquals(100, report(1, 1, 0))
        tracker.removeFrame("f")
        assertEquals(110, report(110, 1, 0, key.copy(scopeEpoch = 3)))
    }

    @Test
    fun `blob limits and ownership revoke actual URLs via the callback`() {
        val revoked = mutableListOf<String>()
        val registry = BlobUrlRegistry(2, 10, revoked::add)
        fun entry(n: Int, owner: String = "f", epoch: Long = 1, bytes: Long = 4) =
            BlobUrlRegistry.Entry("blob:$HOST_ORIGIN/00000000-0000-4000-8000-${n.toString().padStart(12, '0')}", owner, epoch, bytes, 123)
        val a = entry(1)
        val b = entry(2, "g")
        val c = entry(3, "g", 2, 7)
        val d = entry(4, "h", 3, 2)
        assertTrue(registry.register(a))
        assertTrue(registry.register(b))
        assertTrue(registry.register(c))
        assertEquals(listOf(a.url, b.url), revoked)
        assertTrue(registry.register(d))
        registry.removeFrame("g")
        registry.revokeEpoch(3)
        assertEquals(listOf(a.url, b.url, c.url, d.url), revoked)
        assertTrue(registry.register(a))
        registry.clearAll()
        assertTrue(registry.entries().isEmpty())
        val tooLarge = entry(5, bytes = 11)
        assertFalse(registry.register(tooLarge))
        assertEquals(listOf(a.url, tooLarge.url), revoked.takeLast(2))
        assertThrows(IllegalArgumentException::class.java) { registry.register(a.copy(url = a.url.replace(HOST_ORIGIN, "$HOST_ORIGIN:8443"))) }
        assertThrows(IllegalArgumentException::class.java) { registry.register(a.copy(url = a.url.replace(HOST_ORIGIN, "null"))) }
    }
}
