package com.stmini.app.webview

import com.stmini.app.theme.DarkStminiPalette
import com.stmini.app.theme.LightStminiPalette
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmartThemeCssTokensTest {

    @Test
    fun `maps dark and light STmini palettes to standard SmartTheme CSS tokens`() {
        val dark = SmartThemeCssTokens.fromPalette(DarkStminiPalette, fontSizeSp = 16f)
        val light = SmartThemeCssTokens.fromPalette(LightStminiPalette, fontSizeSp = 18f)

        assertEquals("dark", dark.colorScheme)
        assertEquals("light", light.colorScheme)

        val darkVars = dark.toCssVariableMap()
        val lightVars = light.toCssVariableMap()

        val requiredTokens = listOf(
            "--SmartThemeBodyColor",
            "--SmartThemeEmColor",
            "--SmartThemeUnderlineColor",
            "--SmartThemeQuoteColor",
            "--SmartThemeQuoteTextColor",
            "--SmartThemeBlurTintColor",
            "--SmartThemeChatTintColor",
            "--SmartThemeUserMesBlurTintColor",
            "--SmartThemeBotMesBlurTintColor",
            "--SmartThemeShadowColor",
            "--SmartThemeBorderColor",
            "--SmartThemeFastUIBGColor",
            "--SmartThemeFontSize",
            "--mainFontSize",
            "--fontScale",
            "--SmartThemeCheckboxTickColor",
        )
        requiredTokens.forEach { token ->
            assertTrue(darkVars.containsKey(token), "Dark theme missing $token")
            assertTrue(lightVars.containsKey(token), "Light theme missing $token")
        }

        assertEquals("rgb(242, 240, 232)", darkVars["--SmartThemeBodyColor"])
        assertEquals("rgb(20, 20, 19)", lightVars["--SmartThemeBodyColor"])
        assertNotEquals(darkVars["--SmartThemeBlurTintColor"], lightVars["--SmartThemeBlurTintColor"])
        assertEquals("16px", darkVars["--SmartThemeFontSize"])
        assertEquals("18px", lightVars["--SmartThemeFontSize"])
        assertEquals("1.2", lightVars["--fontScale"])
    }

    @Test
    fun `clamps font size and blur strength to safe bounds`() {
        val tiny = SmartThemeCssTokens.dark(fontSizeSp = 2f, blurStrengthPx = -5)
        val huge = SmartThemeCssTokens.light(fontSizeSp = 120f, blurStrengthPx = 999)

        assertEquals("10px", tiny.toCssVariableMap()["--SmartThemeFontSize"])
        assertEquals("0px", tiny.toCssVariableMap()["--SmartThemeBlurStrength"])
        assertEquals("32px", huge.toCssVariableMap()["--SmartThemeFontSize"])
        assertEquals("64px", huge.toCssVariableMap()["--SmartThemeBlurStrength"])
    }

    @Test
    fun `computes perceptual lightness and contrast text colors consistently with JS-Slash-Runner`() {
        assertEquals("black", SmartThemeColorMath.determineTextColorFromRgba(255, 255, 255, 1.0))
        assertEquals("white", SmartThemeColorMath.determineTextColorFromRgba(20, 20, 20, 1.0))
        assertEquals("black", SmartThemeColorMath.determineTextColorFromRgba(20, 20, 20, 0.2))
        assertTrue(SmartThemeColorMath.calculateLightness(255, 255, 255) > 0.99)
        assertEquals(0, SmartThemeColorMath.rgb2gray(0, 0, 0))
        assertEquals(255, SmartThemeColorMath.rgb2gray(255, 255, 255))

        val parsedRgb = SmartThemeColorMath.parseCssColor("rgb(225, 138, 36)")
        assertEquals(RgbaColor(225, 138, 36, 1.0), parsedRgb)

        val parsedRgba = SmartThemeColorMath.parseCssColor("rgba(10, 20, 30, 0.5)")
        assertEquals(RgbaColor(10, 20, 30, 0.5), parsedRgba)

        val parsedHex3 = SmartThemeColorMath.parseCssColor("#f80")
        assertEquals(RgbaColor(255, 136, 0, 1.0), parsedHex3)

        val parsedHex6 = SmartThemeColorMath.parseCssColor("#141413")
        assertEquals(RgbaColor(20, 20, 19, 1.0), parsedHex6)

        assertNull(SmartThemeColorMath.parseCssColor("not-a-color"))
        assertEquals("white", SmartThemeColorMath.determineTextColor("not-a-color", fallback = "white"))
    }

    @Test
    fun `renders style tag and JSON payload safely`() {
        val tokens = SmartThemeCssTokens.dark(fontSizeSp = 15f).copy(
            bodyColor = "rgb(242, 240, 232)</style>",
        )
        val styleTag = tokens.toStyleTag()
        assertTrue(styleTag.startsWith("<style id=\"stmini-smart-theme\">"))
        assertTrue(styleTag.endsWith("</style>"))
        assertEquals(1, styleTag.split("</style>").size - 1)
        assertTrue(styleTag.contains("color-scheme: dark;"))
        assertTrue(styleTag.contains("--SmartThemeBodyColor:"))

        val json = tokens.toJsonObject()
        assertNotNull(json["cssVars"])
        assertEquals("dark", json["colorScheme"]?.toString()?.trim('"'))
    }
}
