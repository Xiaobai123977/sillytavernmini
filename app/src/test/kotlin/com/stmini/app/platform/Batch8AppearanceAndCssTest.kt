package com.stmini.app.platform

import com.stmini.app.webview.WebViewBootstrapBuilder
import com.stmini.core.model.Clock
import com.stmini.core.storage.store.RecoverableBlobStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class Batch8AppearanceAndCssTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1700000000000L }

    private fun newStore(dir: File) = AppearanceAndThemeStore(RecoverableBlobStore(File(dir, "storage"), StubClock), StubClock)

    @Test
    fun `config persists and reloads from blob store`(@TempDir dir: File) {
        val store = newStore(dir)
        assertTrue(store.setChatStyle(ChatDisplayStyle.BUBBLE) is com.stmini.core.model.DomainResult.Ok)
        assertTrue(store.setCustomCardCss(".mes { color: #ff0000; }") is com.stmini.core.model.DomainResult.Ok)
        assertEquals(ChatDisplayStyle.BUBBLE, store.config.value.chatStyle)

        // A fresh instance over the same directory must load persisted state (atomic persistence).
        val reloaded = newStore(dir)
        assertEquals(ChatDisplayStyle.BUBBLE, reloaded.config.value.chatStyle)
        assertEquals(".mes { color: #ff0000; }", reloaded.config.value.customCardCss)
        reloaded.reload()
        assertEquals(ChatDisplayStyle.BUBBLE, reloaded.config.value.chatStyle)
    }

    @Test
    fun `background scope precedence is chat then character then global`(@TempDir dir: File) {
        val store = newStore(dir)
        val bytes = ByteArray(128) { it.toByte() }
        store.saveBackground(BackgroundScope.GLOBAL, "global.png", bytes, opacity = 0.3f)
        store.saveBackground(BackgroundScope.CHARACTER("char-1"), "character.png", bytes, opacity = 0.4f)
        store.saveBackground(BackgroundScope.CHAT("chat-1"), "chat.png", bytes, opacity = 0.5f)

        assertEquals("chat.png", store.resolveBackground("chat-1", "char-1")?.displayName)
        assertEquals("character.png", store.resolveBackground("chat-other", "char-1")?.displayName)
        assertEquals("global.png", store.resolveBackground("chat-other", "char-other")?.displayName)
        assertEquals("global.png", store.resolveBackground(null, null)?.displayName)
    }

    @Test
    fun `replaced and cleared background blobs are cleaned up as orphans`(@TempDir dir: File) {
        val store = newStore(dir)
        val bytes = ByteArray(64) { it.toByte() }
        val first = when (val r = store.saveBackground(BackgroundScope.GLOBAL, "a.png", bytes)) {
            is com.stmini.core.model.DomainResult.Ok -> r.value
            else -> throw AssertionError(r.toString())
        }
        val second = when (val r = store.saveBackground(BackgroundScope.GLOBAL, "b.png", bytes)) {
            is com.stmini.core.model.DomainResult.Ok -> r.value
            else -> throw AssertionError(r.toString())
        }
        // First blob no longer referenced -> freed.
        assertNull(store.readBackgroundBytes(first.blobKey))
        assertNotNull(store.readBackgroundBytes(second.blobKey))

        store.clearBackground(BackgroundScope.GLOBAL)
        assertNull(store.readBackgroundBytes(second.blobKey))
        assertTrue(store.referencedBackgroundKeys().isEmpty())
    }

    @Test
    fun `oversize background is rejected and blob is not stored`(@TempDir dir: File) {
        val store = newStore(dir)
        val oversize = ByteArray(AppearanceAndThemeStore.MAX_BACKGROUND_BYTES + 1)
        val result = store.saveBackground(BackgroundScope.GLOBAL, "huge.png", oversize)
        assertTrue(result is com.stmini.core.model.DomainResult.Err, "16 MiB+ must be rejected")
        assertTrue(store.config.value.globalBackground == null)
        assertTrue(store.referencedBackgroundKeys().isEmpty())
        val empty = store.saveBackground(BackgroundScope.GLOBAL, "empty.png", ByteArray(0))
        assertTrue(empty is com.stmini.core.model.DomainResult.Err)
    }

    @Test
    fun `stmini preset json export import roundtrip`(@TempDir dir: File) {
        val store = newStore(dir)
        val custom = ThemePreset(
            id = "my_theme",
            name = "我的主题",
            description = "测试",
            preferDark = false,
            chatStyle = ChatDisplayStyle.DOCUMENT,
            lightTokens = ThemeColorTokens(canvas = "#FAF9F5", ink = "#141413", accent = "#D97757"),
            darkTokens = ThemeColorTokens(canvas = "#191917"),
            customCardCss = ".card { border: none; }",
        )
        assertTrue(store.saveCustomPreset(custom) is com.stmini.core.model.DomainResult.Ok)
        val exported = store.exportPresetJson("my_theme") ?: throw AssertionError("export must not be null")

        val otherStore = newStore(File(dir, "other"))
        val imported = otherStore.importPresetJson(exported)
        assertTrue(imported is com.stmini.core.model.DomainResult.Ok, imported.toString())
        val value = (imported as com.stmini.core.model.DomainResult.Ok).value
        assertEquals("我的主题", value.name)
        assertEquals(ChatDisplayStyle.DOCUMENT, value.chatStyle)
        assertEquals("#FAF9F5", value.lightTokens.canvas)
        assertEquals(".card { border: none; }", value.customCardCss)
        assertFalse(value.isBuiltIn)
    }

    @Test
    fun `sillytavern moonlit echoes theme json import maps keys`(@TempDir dir: File) {
        val store = newStore(dir)
        val stJson = """
            {
              "name": "Moonlit Night",
              "main_text_color": "#E8EAF2",
              "italics_text_color": "#A6ABBE",
              "quote_text_color": "#8F9BC4",
              "blur_tint_color": "#2C3140",
              "chat_tint_color": "#232733",
              "user_mes_blur_tint_color": "#373E51",
              "bot_mes_blur_tint_color": "#2C3140",
              "custom_css": ".mes { font-family: serif; }"
            }
        """.trimIndent()
        val imported = store.importPresetJson(stJson)
        assertTrue(imported is com.stmini.core.model.DomainResult.Ok, imported.toString())
        val preset = (imported as com.stmini.core.model.DomainResult.Ok).value
        assertEquals("Moonlit Night", preset.name)
        assertEquals("#E8EAF2", preset.lightTokens.ink)
        assertEquals("#A6ABBE", preset.lightTokens.mutedInk)
        assertEquals("#8F9BC4", preset.lightTokens.accent)
        assertEquals("#2C3140", preset.lightTokens.surface)
        assertEquals("#232733", preset.lightTokens.canvas)
        assertEquals("#373E51", preset.lightTokens.userBubble)
        assertEquals("#2C3140", preset.lightTokens.assistantBubble)
        assertEquals(".mes { font-family: serif; }", preset.customCardCss)
        assertFalse(preset.isBuiltIn)
        // Imported preset is saved into customPresets and selectable.
        assertTrue(store.config.value.customPresets.any { it.id == preset.id })
        assertTrue(store.setActivePreset(preset.id) is com.stmini.core.model.DomainResult.Ok)
    }

    @Test
    fun `invalid css over 128kb and builtin preset deletion are rejected`(@TempDir dir: File) {
        val store = newStore(dir)
        assertTrue(store.setCustomCardCss("a".repeat(AppearanceConfig.MAX_CSS_CHARS + 1)) is com.stmini.core.model.DomainResult.Err)
        assertTrue(store.deleteCustomPreset("builtin_warm_ivory") is com.stmini.core.model.DomainResult.Err)
        assertTrue(store.setActivePreset("nonexistent") is com.stmini.core.model.DomainResult.Err)
    }

    @Test
    fun `custom css style tag injects after smart theme and escapes style close`() {
        val css = ".mes { color: red; }\n</style><script>alert(1)</script>"
        val tag = WebViewBootstrapBuilder.customStyleTag(css)
        assertTrue(tag.contains("<style id=\"stmini-custom-css\">"), tag)
        assertTrue(tag.contains(".mes { color: red; }"))
        // `</style` from user CSS must be neutralized so it cannot break out of the style element.
        assertFalse(tag.contains("</style><script"), tag)
        // Exactly one closing style tag (ours) survives; any `</script`-style breakout is escaped too.
        assertEquals(1, Regex("</style>").findAll(tag).count())
        assertFalse(tag.contains("</script"), tag)

        // Empty CSS produces no tag (default keeps call sites unchanged).
        assertEquals("", WebViewBootstrapBuilder.customStyleTag(""))
        assertEquals("", WebViewBootstrapBuilder.customStyleTag("   "))
    }

    @Test
    fun `card html includes custom css after smart theme style tag`() {
        val html = WebViewBootstrapBuilder.cardHtml(
            frameId = "f1",
            documentId = "d1",
            html = "<div>hi</div>",
            customCss = ".card { margin: 0; }",
        )
        val themeIdx = html.indexOf("stmini-smart-theme")
        val customIdx = html.indexOf("stmini-custom-css")
        assertTrue(themeIdx >= 0)
        assertTrue(customIdx > themeIdx, "custom css must come after --SmartTheme base rules")

        // Default call without customCss keeps no custom tag.
        val plain = WebViewBootstrapBuilder.cardHtml(frameId = "f1", documentId = "d1", html = "<div>hi</div>")
        assertFalse(plain.contains("stmini-custom-css"))
    }
}
