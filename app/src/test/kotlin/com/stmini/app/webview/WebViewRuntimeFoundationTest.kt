package com.stmini.app.webview

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewRuntimeFoundationTest {

    @Test
    fun `cardHtml injects SmartTheme tokens viewport meta and offline preloads before card code`() {
        val lightTokens = SmartThemeCssTokens.light(fontSizeSp = 17f)
        val html = WebViewBootstrapBuilder.cardHtml(
            frameId = "runtime:card:floor-1",
            documentId = "doc-123",
            html = "<div id=\"card-body\">Hello</div>",
            scripts = listOf("window.__CARD_RAN__ = true;"),
            initContext = buildJsonObject { put("characterName", "Alice") },
            themeTokens = lightTokens,
        )

        val metaIdx = html.indexOf("name=\"viewport\"")
        val styleIdx = html.indexOf("<style id=\"stmini-smart-theme\">")
        val yamlIdx = html.indexOf("globalObj.YAML = YAML")
        val zodIdx = html.indexOf("globalObj.z = z")
        val jqueryIdx = html.indexOf("globalObj.$ = globalObj.jQuery = $")
        val helpersIdx = html.indexOf("installRuntimeHelpers(frameId, emitConsole)")
        val cardBodyIdx = html.indexOf("<div id=\"card-body\">Hello</div>")
        val cardScriptIdx = html.indexOf("window.__CARD_RAN__ = true;")

        assertTrue(metaIdx >= 0, "Missing viewport meta tag")
        assertTrue(styleIdx > metaIdx, "SmartTheme style should follow viewport meta")
        assertTrue(yamlIdx > styleIdx, "YAML preload missing")
        assertTrue(zodIdx > yamlIdx, "Zod preload missing")
        assertTrue(jqueryIdx > zodIdx, "jQuery preload missing")
        assertTrue(helpersIdx > jqueryIdx, "Runtime helpers missing")
        assertTrue(cardBodyIdx > helpersIdx, "Card HTML must come after runtime bootstrap")
        assertTrue(cardScriptIdx > cardBodyIdx, "Card scripts must come after card HTML")

        assertTrue(html.contains("color-scheme: light;"))
        assertTrue(html.contains("--SmartThemeFontSize: 17px;"))
        assertTrue(html.contains("--SmartThemeBodyColor:"))
        assertTrue(html.contains("--TH-viewport-height"))
        assertTrue(html.contains("__STMINI_CLEANUP__"))
        assertTrue(html.contains("unhandledrejection"))
        assertTrue(html.contains("stmini:console"))
        // Zod must be mounted offline without blocking CDN script tags.
        assertFalse(html.contains("cdn.jsdelivr.net/npm/zod"))
    }

    @Test
    fun `cardHtml remains backward compatible with default arguments`() {
        val html = WebViewBootstrapBuilder.cardHtml(
            frameId = "runtime:card:default",
            documentId = "doc-default",
            html = "<p>simple</p>",
        )
        assertTrue(html.contains("<style id=\"stmini-smart-theme\">"))
        assertTrue(html.contains("color-scheme: dark;"))
        assertTrue(html.contains("<p>simple</p>"))
    }

    @Test
    fun `host bootstrap forwards console logs broadcasts theme and viewport updates and keeps security invariants`() {
        val script = WebViewBootstrapBuilder.build()
        assertTrue(script.contains("stmini:console"))
        assertTrue(script.contains("case 'theme':"))
        assertTrue(script.contains("TH_UPDATE_VIEWPORT_HEIGHT"))
        assertTrue(script.contains("eventClearAll"))
        assertFalse(script.contains("setAttribute('sandbox'"))
        assertFalse(script.contains("event.origin !== 'null'"))
        assertFalse(script.contains("tokenGeneration"))
    }

    @Test
    fun `third party preload modules contain required YAML Zod and jQuery APIs`() {
        val yaml = WebViewThirdPartyPreloads.buildYamlScript()
        assertTrue(yaml.contains("parseBlockScalarHeader"))
        assertTrue(yaml.contains("parseFlowValue"))
        assertTrue(yaml.contains("const YAML = {parse, stringify, parseDocument}"))

        val zod = WebViewThirdPartyPreloads.buildZodScript()
        for (api in listOf(
            "passthrough()",
            "strict()",
            "partial(",
            "extend(",
            "merge(",
            "pick(",
            "omit(",
            "safeParse(",
            "coerce:",
            "discriminatedUnion:",
            "tuple:",
            "record:",
        )) {
            assertTrue(zod.contains(api), "Zod script missing $api")
        }

        val jq = WebViewThirdPartyPreloads.buildJQueryScript()
        for (api in listOf(
            "fn.find =",
            "fn.children =",
            "fn.parent =",
            "fn.closest =",
            "fn.siblings =",
            "fn.attr =",
            "fn.prop =",
            "fn.data =",
            "fn.val =",
            "fn.css =",
            "fn.addClass =",
            "fn.removeClass =",
            "fn.toggleClass =",
            "fn.hasClass =",
            "fn.show =",
            "fn.hide =",
            "fn.toggle =",
            "fn.empty =",
            "fn.remove =",
            "fn.prepend =",
            "fn.before =",
            "fn.after =",
            "fn.each =",
            "fn.map =",
            "fn.eq =",
            "fn.first =",
            "fn.last =",
            "fn.on =",
            "fn.off =",
            "fn.trigger =",
            "fn.load =",
            "$.each =",
            "$.extend =",
            "$.ajax =",
            "$.get =",
            "$.getJSON =",
        )) {
            assertTrue(jq.contains(api), "jQuery script missing $api")
        }
    }
}
