package com.stmini.app.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class WebViewStreamingRenderTest {

    @Test
    fun `pure html css fragments are eligible for in-place streaming updates`() {
        assertTrue(WebViewBootstrapBuilder.isPureStreamingFragment("<style>.a{color:red}</style><div class=\"a\">ok</div>"))
        assertTrue(WebViewBootstrapBuilder.isPureStreamingFragment("<div class=\"card\"><b>hi</b></div>"))
        assertTrue(WebViewBootstrapBuilder.isPureStreamingFragment("<svg><circle cx=\"1\" cy=\"1\" r=\"1\"/></svg>"))
        assertTrue(WebViewBootstrapBuilder.isPureStreamingFragment("<span style=\"color:red\">hi</span>"))

        assertFalse(WebViewBootstrapBuilder.isPureStreamingFragment("<div><script>alert(1)</script></div>"))
        assertFalse(WebViewBootstrapBuilder.isPureStreamingFragment("<div>ok</div><script src=\"x.js\"></script>"))
        assertFalse(WebViewBootstrapBuilder.isPureStreamingFragment("<!doctype html><html><body><div>x</div></body></html>"))
        assertFalse(WebViewBootstrapBuilder.isPureStreamingFragment("<html><head></head><body><div>x</div></body></html>"))
        assertFalse(WebViewBootstrapBuilder.isPureStreamingFragment("plain text without tags"))
        assertFalse(WebViewBootstrapBuilder.isPureStreamingFragment("   "))
    }

    @Test
    fun `streaming update gate throttles and dedupes content hashes`() {
        var now = 1000L
        val gate = StreamingHtmlUpdateGate(minIntervalMs = 300L, nowMs = { now })
        assertTrue(gate.shouldApply("<div>1</div>"))
        assertFalse(gate.shouldApply("<div>1</div>"), "same HTML hash must be deduped")
        assertFalse(gate.shouldApply("<div>2</div>"), "updates inside 300ms window must be throttled")
        now = 1299L
        assertFalse(gate.shouldApply("<div>2</div>"))
        now = 1300L
        assertTrue(gate.shouldApply("<div>2</div>"))
        now = 1350L
        assertFalse(gate.shouldApply("<div>3</div>"))
        now = 1600L
        assertTrue(gate.shouldApply("<div>3</div>"))
        now = 3000L
        assertFalse(gate.shouldApply("<div>3</div>"), "duplicate content must still be skipped after throttle window")
        assertTrue(gate.shouldApply("<div>3</div>", force = true))

        val primedNow = 5000L
        val primed = StreamingHtmlUpdateGate(
            initialHash = stableHtmlHash64("<div>init</div>"),
            minIntervalMs = 300L,
            nowMs = { primedNow },
        )
        assertFalse(primed.shouldApply("<div>init</div>"))
        assertTrue(primed.shouldApply("<div>next</div>"))
        primed.reset(initialHash = stableHtmlHash64("<div>reset</div>"))
        assertFalse(primed.shouldApply("<div>reset</div>"))
        assertTrue(primed.shouldApply("<div>after-reset</div>"))
    }

    @Test
    fun `bootstrap exposes stream html channel and card updates body in place`() {
        val hostScript = WebViewBootstrapBuilder.build()
        assertTrue(hostScript.contains("case 'stmini:stream-html':"))
        assertTrue(hostScript.contains("entry.channel.postMessage({kind:'stmini:stream-html', html:message.html})"))
        assertTrue(hostScript.contains("entry.frame.style.height"))

        val cardHtml = WebViewBootstrapBuilder.cardHtml(
            frameId = "runtime:card:f1",
            documentId = "doc-stream",
            html = "<div id=\"card\">stream</div>",
            themeTokens = SmartThemeCssTokens.light(fontSizeSp = 16f),
        )
        assertTrue(cardHtml.contains("stmini:stream-html"))
        assertTrue(cardHtml.contains("document.body.innerHTML = html"))
        assertTrue(cardHtml.contains("const applyStreamHtml"))
        assertTrue(cardHtml.contains("<style id=\"stmini-smart-theme\">"))
        assertTrue(cardHtml.contains("--SmartThemeFontSize: 16px;"))
        assertTrue(cardHtml.contains("<div id=\"card\">stream</div>"))
    }

    @Test
    fun `generated host and card javascript passes node syntax check`() {
        assumeTrue(nodeAvailable(), "node executable is unavailable")
        val dir = Files.createTempDirectory("stmini-webview-js-check").toFile()
        try {
            checkJsSyntax(dir, "host-bootstrap.js", WebViewBootstrapBuilder.build())
            val cardHtml = WebViewBootstrapBuilder.cardHtml(
                frameId = "runtime:card:f2",
                documentId = "doc-syntax",
                html = "<div class=\"card\">ok</div>",
                scripts = listOf("window.__CARD_TEST__ = true;"),
            )
            val scripts = extractInlineScripts(cardHtml)
            assertTrue(scripts.isNotEmpty(), "cardHtml must contain inline bootstrap scripts")
            scripts.forEachIndexed { index, script ->
                checkJsSyntax(dir, "card-script-$index.js", script)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun nodeAvailable(): Boolean = try {
        val process = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
        process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
    } catch (_: Exception) {
        false
    }

    private fun checkJsSyntax(dir: File, name: String, source: String) {
        val file = File(dir, name)
        file.writeText(source)
        val process = ProcessBuilder("node", "--check", file.absolutePath).redirectErrorStream(true).start()
        val finished = process.waitFor(15, TimeUnit.SECONDS)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!finished) {
            process.destroyForcibly()
            throw AssertionError("node --check timed out for $name")
        }
        assertEquals(0, process.exitValue(), "node --check failed for $name:\n$output")
    }

    private fun extractInlineScripts(html: String): List<String> {
        val scripts = mutableListOf<String>()
        var i = 0
        while (i < html.length) {
            val start = html.indexOf("<script", i)
            if (start < 0) break
            val openEnd = html.indexOf('>', start)
            if (openEnd < 0) break
            val openTag = html.substring(start, openEnd + 1)
            val closeStart = html.indexOf("</script>", openEnd + 1)
            if (closeStart < 0) break
            if (!openTag.contains("src=")) {
                val body = html.substring(openEnd + 1, closeStart)
                if (body.isNotBlank()) scripts += body
            }
            i = closeStart + "</script>".length
        }
        return scripts
    }
}
