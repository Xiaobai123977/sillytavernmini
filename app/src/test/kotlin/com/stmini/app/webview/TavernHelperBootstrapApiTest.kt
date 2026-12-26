package com.stmini.app.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class TavernHelperBootstrapApiTest {
    @Test
    fun `card bootstrap exposes full TavernHelper runtime data and generation API surface`() {
        val html = WebViewBootstrapBuilder.cardHtml(
            frameId = "runtime:card:f1",
            documentId = "doc-tavern-api",
            html = "<div id=\"card\">api</div>",
        )
        val required = listOf(
            "window.TavernHelper = { ...api }",
            "window.tavernHelper = window.TavernHelper",
            "injectPrompts", "uninjectPrompts",
            "registerMacroLike", "unregisterMacroLike", "substitudeMacros", "replaceMacroLike",
            "waitGlobalInitialized", "initializeGlobal",
            "getTavernHelperVersion", "getTavernVersion", "getLastGenerationId",
            "playAudio", "pauseAudio", "stopAudio", "getAudioList", "setAudioSettings",
            "importRawCharacter", "importRawWorldbook", "importRawPreset", "importRawTavernRegex",
            "getCharacter", "getCharacterNames", "replaceCharacter", "createCharacter", "deleteCharacter",
            "getRawCharacter", "updateRawCharacter",
            "getPreset", "getPresetNames", "replacePreset", "createPreset", "deletePreset",
            "getLoadedPresetName", "loadPreset", "getPresetPrompts", "setPresetPrompts",
            "getPersona", "getPersonaNames", "setPersona",
            "getTavernRegexes", "replaceTavernRegexes", "updateTavernRegexesWith", "formatAsTavernRegexedString",
            "formatAsDisplayedMessage", "retrieveDisplayedMessage", "refreshOneMessage",
            "getWorldbookNames", "getCharWorldbookNames", "rebindCharWorldbooks",
            "getChatWorldbookName", "rebindChatWorldbook", "getGlobalWorldbookNames", "rebindGlobalWorldbooks",
            "getLorebookEntries", "createLorebookEntries", "setLorebookEntries", "deleteLorebookEntries", "replaceWorldbook",
            "generate", "generateRaw", "stopGenerationById", "stopAllGeneration",
            "eventOn", "eventOnce", "eventEmit", "eventRemoveListener", "eventClearAll",
            "window.SillyTavern = {getContext:getSillyTavernContext",
            "const topLevel = [",
            "tavern.runtime.injectPrompts",
            "tavern.runtime.registerMacroLike",
            "tavern.runtime.playAudio",
            "const dataRequest = (method, params) => request('tavern.data.' + method",
            "tavern.worldbook.rebindCharWorldbooks",
            "tavern.worldbook.getLorebookEntries",
            "tavern.generateRaw",
        )
        for (marker in required) {
            assertTrue(html.contains(marker), "card bootstrap missing marker: " + marker)
        }
    }

    @Test
    fun `generated card and host bootstrap javascript passes node syntax check`() {
        assertTrue(nodeAvailable(), "node executable is unavailable")
        val dir = Files.createTempDirectory("stmini-tavern-js-check").toFile()
        try {
            checkSyntax(dir, "host-bootstrap.js", WebViewBootstrapBuilder.build())
            val html = WebViewBootstrapBuilder.cardHtml(
                frameId = "runtime:card:f-node",
                documentId = "doc-node",
                html = "<div class=\"card\">node</div>",
                scripts = listOf("window.__TAVERN_API_SCRIPT__ = true;"),
            )
            val scripts = extractInlineScripts(html)
            assertTrue(scripts.isNotEmpty(), "cardHtml must contain inline bootstrap scripts")
            scripts.forEachIndexed { index, script ->
                checkSyntax(dir, "card-script-" + index + ".js", script)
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

    private fun checkSyntax(dir: File, name: String, source: String) {
        val file = File(dir, name)
        file.writeText(source)
        val process = ProcessBuilder("node", "--check", file.absolutePath).redirectErrorStream(true).start()
        val finished = process.waitFor(15, TimeUnit.SECONDS)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!finished) {
            process.destroyForcibly()
            throw AssertionError("node --check timed out for " + name)
        }
        assertEquals(0, process.exitValue(), "node --check failed for " + name + ":\n" + output)
    }

    private fun extractInlineScripts(html: String): List<String> {
        val scripts = mutableListOf<String>()
        var index = 0
        while (index < html.length) {
            val start = html.indexOf("<script", index)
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
            index = closeStart + "</script>".length
        }
        return scripts
    }
}
