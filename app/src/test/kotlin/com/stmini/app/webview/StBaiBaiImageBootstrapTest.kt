package com.stmini.app.webview

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class StBaiBaiImageBootstrapTest {
    private fun extractScripts(html: String): List<String> {
        val regex = Regex("(?is)<script>([\\s\\S]*?)</script>")
        return regex.findAll(html).map { it.groupValues[1] }.filter { it.isNotBlank() }.toList()
    }

    private fun nodeAvailable(): Boolean = runCatching {
        val p = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
        p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)

    @Test fun `STBaiBaiImage API surface is exposed in card bootstrap`() {
        val html = WebViewBootstrapBuilder.cardHtml(frameId = "f-stb", documentId = "doc-stb", html = "<div>x</div>")
        assertTrue(html.contains("globalThis.STBaiBaiImage = {"))
        assertTrue(html.contains("planFocusedExcerpt:"))
        assertTrue(html.contains("planFloor:"))
        assertTrue(html.contains("generateImage:"))
        assertTrue(html.contains("listFloorImages:"))
        assertTrue(html.contains("getAppearance:"))
    }

    @Test fun `card and host bootstrap pass node syntax check and STBaiBaiImage routes and rejects cleanly`() {
        assumeTrue(nodeAvailable(), "node not installed")
        val dir = Files.createTempDirectory("stb-ai-check").toFile()
        try {
            val hostFile = File(dir, "host.js")
            hostFile.writeText(WebViewBootstrapBuilder.build())
            val hostCheck = ProcessBuilder("node", "--check", hostFile.absolutePath).redirectErrorStream(true).start()
            val hostOut = hostCheck.inputStream.bufferedReader().readText()
            assertTrue(hostCheck.waitFor(20, TimeUnit.SECONDS) && hostCheck.exitValue() == 0, hostOut)
            val html = WebViewBootstrapBuilder.cardHtml(frameId = "f-node-stb", documentId = "doc-stb-n", html = "<div></div>")
            val scripts = extractScripts(html)
            assertTrue(scripts.isNotEmpty())
            scripts.forEachIndexed { i, script ->
                val f = File(dir, "card-$i.js")
                f.writeText(script)
                val p = ProcessBuilder("node", "--check", f.absolutePath).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                assertTrue(p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0, "script $i: $out")
            }
            val blockStart = html.indexOf("const externalBridge =")
            val blockEnd = html.indexOf("window.XiaobaiX =", blockStart)
            assertTrue(blockStart > 0 && blockEnd > blockStart)
            val snippet = html.substring(blockStart, blockEnd)
            val runner = buildList {
                add("(async () => {")
                add("  const vm = require('vm');")
                add("  const scriptText = " + snippetJson(snippet) + ";")
                add("  const runIn = (sandbox) => { sandbox.globalThis = sandbox; vm.runInNewContext(scriptText, sandbox); return sandbox.STBaiBaiImage; };")
                add("  const api = runIn({ window: { __stminiBridge: { request: (m, p) => Promise.resolve({ routed: m, p }) } }, Promise });")
                add("  if (api.version !== '1.0.0' || !api.isAvailable()) throw new Error('bad api meta');")
                add("  const r = await api.listFloorImages('c1', 'm1');")
                add("  if (r.routed !== 'baibai.image.listFloorImages' || r.p.chatId !== 'c1' || r.p.messageId !== 'm1') throw new Error('bad listFloorImages routing');")
                add("  const focused = await api.planFocusedExcerpt({ chatId: 'c1', messageId: 'm1', selectedExcerpt: 'hi' });")
                add("  if (focused.routed !== 'baibai.image.planFocusedExcerpt') throw new Error('bad focused routing');")
                add("  const offline = runIn({ window: {}, Promise });")
                add("  if (offline.isAvailable() !== false) throw new Error('expected offline isAvailable false');")
                add("  let rejected = false;")
                add("  try { await offline.planFloor({}); } catch (e) { rejected = e && e.code === 'STBAIBAI_UNAVAILABLE'; }")
                add("  if (!rejected) throw new Error('expected offline planFloor rejection');")
                add("  console.log('STB_OK');")
                add("})().catch(e => { console.error(e); process.exit(1); });")
            }.joinToString("\n")
            val runFile = File(dir, "run-stb.js")
            runFile.writeText(runner)
            val runP = ProcessBuilder("node", runFile.absolutePath).redirectErrorStream(true).start()
            val runOut = runP.inputStream.bufferedReader().readText()
            assertTrue(runP.waitFor(20, TimeUnit.SECONDS) && runP.exitValue() == 0 && runOut.contains("STB_OK"), runOut)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun snippetJson(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '\"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> sb.append(ch)
            }
        }
        return sb.append("\"").toString()
    }
}
