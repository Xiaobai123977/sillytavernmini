package com.stmini.app.webview

import androidx.compose.ui.graphics.Color
import com.stmini.app.theme.DarkStminiPalette
import com.stmini.app.theme.LightStminiPalette
import com.stmini.app.theme.StminiPalette
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

/** Parsed RGBA color with 0..255 integer channels and 0.0..1.0 alpha. */
data class RgbaColor(
    val r: Int,
    val g: Int,
    val b: Int,
    val a: Double = 1.0,
) {
    init {
        require(r in 0..255 && g in 0..255 && b in 0..255) { "RGB channels must be in 0..255" }
        require(a in 0.0..1.0) { "Alpha must be in 0.0..1.0" }
    }
}

/**
 * Perceptual luminance and contrast helpers aligned with JS-Slash-Runner's `src/util/color.ts`.
 */
object SmartThemeColorMath {
    private const val GAMMA = 2.2
    private const val LUMINANCE_K = 0.547373141
    private val RGBA_REGEX = Regex(
        """^rgba?\s*\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*([0-9]*\.?[0-9]+)\s*)?\)$""",
        RegexOption.IGNORE_CASE,
    )
    private val HEX_REGEX = Regex("""^#([0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$""")

    fun calculateLightness(r: Int, g: Int, b: Int): Double {
        val rNorm = r.coerceIn(0, 255) / 255.0
        val gNorm = g.coerceIn(0, 255) / 255.0
        val bNorm = b.coerceIn(0, 255) / 255.0
        val physical = rNorm.pow(GAMMA) + (1.5 * gNorm).pow(GAMMA) + (0.6 * bNorm).pow(GAMMA)
        return LUMINANCE_K * physical.pow(1.0 / GAMMA)
    }

    fun rgb2gray(r: Int, g: Int, b: Int): Int {
        val rc = r.coerceIn(0, 255).toDouble()
        val gc = g.coerceIn(0, 255).toDouble()
        val bc = b.coerceIn(0, 255).toDouble()
        val physical = rc.pow(GAMMA) + (1.5 * gc).pow(GAMMA) + (0.6 * bc).pow(GAMMA)
        return (LUMINANCE_K * physical.pow(1.0 / GAMMA)).roundToInt().coerceIn(0, 255)
    }

    fun determineTextColorFromRgba(r: Int, g: Int, b: Int, a: Double = 1.0): String {
        val lightness = calculateLightness(r, g, b)
        return when {
            lightness > 0.62 -> "black"
            a < 0.4 -> "black"
            else -> "white"
        }
    }

    fun determineTextColor(cssColor: String, fallback: String = "white"): String {
        val parsed = parseCssColor(cssColor) ?: return fallback
        return determineTextColorFromRgba(parsed.r, parsed.g, parsed.b, parsed.a)
    }

    fun parseCssColor(colorStr: String): RgbaColor? {
        val trimmed = colorStr.trim()
        RGBA_REGEX.matchEntire(trimmed)?.let { match ->
            val r = match.groupValues[1].toIntOrNull() ?: return null
            val g = match.groupValues[2].toIntOrNull() ?: return null
            val b = match.groupValues[3].toIntOrNull() ?: return null
            val a = match.groupValues[4].takeIf { it.isNotEmpty() }?.toDoubleOrNull() ?: 1.0
            if (r !in 0..255 || g !in 0..255 || b !in 0..255 || a !in 0.0..1.0) return null
            return RgbaColor(r, g, b, a)
        }
        HEX_REGEX.matchEntire(trimmed)?.let { match ->
            val hex = match.groupValues[1]
            return when (hex.length) {
                3 -> RgbaColor(
                    r = hex.substring(0, 1).repeat(2).toInt(16),
                    g = hex.substring(1, 2).repeat(2).toInt(16),
                    b = hex.substring(2, 3).repeat(2).toInt(16),
                    a = 1.0,
                )
                4 -> RgbaColor(
                    r = hex.substring(0, 1).repeat(2).toInt(16),
                    g = hex.substring(1, 2).repeat(2).toInt(16),
                    b = hex.substring(2, 3).repeat(2).toInt(16),
                    a = hex.substring(3, 4).repeat(2).toInt(16) / 255.0,
                )
                6 -> RgbaColor(
                    r = hex.substring(0, 2).toInt(16),
                    g = hex.substring(2, 4).toInt(16),
                    b = hex.substring(4, 6).toInt(16),
                    a = 1.0,
                )
                8 -> RgbaColor(
                    r = hex.substring(0, 2).toInt(16),
                    g = hex.substring(2, 4).toInt(16),
                    b = hex.substring(4, 6).toInt(16),
                    a = hex.substring(6, 8).toInt(16) / 255.0,
                )
                else -> null
            }
        }
        return null
    }

    fun formatRgb(r: Int, g: Int, b: Int): String =
        "rgb(${r.coerceIn(0, 255)}, ${g.coerceIn(0, 255)}, ${b.coerceIn(0, 255)})"

    fun formatRgba(r: Int, g: Int, b: Int, a: Double): String {
        val alpha = a.coerceIn(0.0, 1.0)
        val alphaStr = when {
            alpha == 0.0 -> "0"
            alpha == 1.0 -> "1"
            else -> String.format(Locale.US, "%.2f", alpha).trimEnd('0').trimEnd('.')
        }
        return "rgba(${r.coerceIn(0, 255)}, ${g.coerceIn(0, 255)}, ${b.coerceIn(0, 255)}, $alphaStr)"
    }

    internal fun Color.toRgbString(): String =
        formatRgb((red * 255f).roundToInt(), (green * 255f).roundToInt(), (blue * 255f).roundToInt())

    internal fun Color.toRgbaString(alphaOverride: Double? = null): String = formatRgba(
        (red * 255f).roundToInt(),
        (green * 255f).roundToInt(),
        (blue * 255f).roundToInt(),
        alphaOverride ?: alpha.toDouble(),
    )
}

/**
 * SillyTavern-compatible `--SmartTheme*` CSS custom properties derived from STmini's theme and font preferences.
 */
data class SmartThemeCssTokens(
    val isDark: Boolean,
    val bodyColor: String,
    val emColor: String,
    val underlineColor: String,
    val quoteColor: String,
    val blurTintColor: String,
    val chatTintColor: String,
    val userMesBlurTintColor: String,
    val botMesBlurTintColor: String,
    val shadowColor: String,
    val borderColor: String,
    val fastUiBgColor: String,
    val fontSizePx: Float = 15f,
    val blurStrengthPx: Int = 10,
    val quoteTextColor: String = SmartThemeColorMath.determineTextColor(quoteColor, if (isDark) "white" else "black"),
    val bodyContrastColor: String = SmartThemeColorMath.determineTextColor(blurTintColor, if (isDark) "white" else "black"),
) {
    val colorScheme: String get() = if (isDark) "dark" else "light"

    private val safeFontSizePx: Float get() = fontSizePx.coerceIn(10f, 32f)
    private val safeBlurStrengthPx: Int get() = blurStrengthPx.coerceIn(0, 64)

    fun toCssVariableMap(): Map<String, String> {
        val bodyRgba = SmartThemeColorMath.parseCssColor(bodyColor)
            ?: if (isDark) RgbaColor(242, 240, 232) else RgbaColor(20, 20, 19)
        val checkboxTick = SmartThemeColorMath.determineTextColorFromRgba(bodyRgba.r, bodyRgba.g, bodyRgba.b)
        val tickRgb = if (checkboxTick == "black") "rgb(0, 0, 0)" else "rgb(255, 255, 255)"
        val fontSizeFormatted = formatDecimal(safeFontSizePx.toDouble())
        val fontScaleFormatted = formatDecimal(safeFontSizePx / 15.0)
        return linkedMapOf(
            "--SmartThemeBodyColor" to bodyColor,
            "--SmartThemeEmColor" to emColor,
            "--SmartThemeUnderlineColor" to underlineColor,
            "--SmartThemeQuoteColor" to quoteColor,
            "--SmartThemeQuoteTextColor" to quoteTextColor,
            "--SmartThemeBlurTintColor" to blurTintColor,
            "--SmartThemeChatTintColor" to chatTintColor,
            "--SmartThemeUserMesBlurTintColor" to userMesBlurTintColor,
            "--SmartThemeBotMesBlurTintColor" to botMesBlurTintColor,
            "--SmartThemeShadowColor" to shadowColor,
            "--SmartThemeBorderColor" to borderColor,
            "--SmartThemeFastUIBGColor" to fastUiBgColor,
            "--SmartThemeBlurStrength" to "${safeBlurStrengthPx}px",
            "--blurStrength" to "$safeBlurStrengthPx",
            "--SmartThemeFontSize" to "${fontSizeFormatted}px",
            "--mainFontSize" to "${fontSizeFormatted}px",
            "--fontScale" to fontScaleFormatted,
            "--SmartThemeBodyContrastColor" to bodyContrastColor,
            "--SmartThemeCheckboxBgColorR" to "${bodyRgba.r}",
            "--SmartThemeCheckboxBgColorG" to "${bodyRgba.g}",
            "--SmartThemeCheckboxBgColorB" to "${bodyRgba.b}",
            "--SmartThemeCheckboxTickColor" to tickRgb,
            "--reasoning-body-color" to "var(--SmartThemeEmColor)",
        )
    }

    fun toRootCss(): String {
        val declarations = buildString {
            append("  color-scheme: ").append(colorScheme).append(";\n")
            toCssVariableMap().forEach { (name, value) ->
                append("  ").append(name).append(": ").append(sanitizeCssValue(value)).append(";\n")
            }
        }
        return buildString {
            append(":root {\n")
            append(declarations)
            append("}\n")
            append("html, body {\n")
            append("  color: var(--SmartThemeBodyColor);\n")
            append("  font-size: var(--SmartThemeFontSize);\n")
            append("}")
        }
    }

    fun toStyleTag(): String = "<style id=\"stmini-smart-theme\">\n${toRootCss()}\n</style>"

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("isDark", isDark)
        put("colorScheme", colorScheme)
        put("cssVars", buildJsonObject {
            toCssVariableMap().forEach { (name, value) -> put(name, sanitizeCssValue(value)) }
        })
    }

    companion object {
        val DefaultDark: SmartThemeCssTokens = fromPalette(DarkStminiPalette, fontSizeSp = 15f)
        val DefaultLight: SmartThemeCssTokens = fromPalette(LightStminiPalette, fontSizeSp = 15f)
        val Default: SmartThemeCssTokens = DefaultDark

        fun dark(fontSizeSp: Float = 15f, blurStrengthPx: Int = 10): SmartThemeCssTokens =
            fromPalette(DarkStminiPalette, fontSizeSp = fontSizeSp, blurStrengthPx = blurStrengthPx)

        fun light(fontSizeSp: Float = 15f, blurStrengthPx: Int = 10): SmartThemeCssTokens =
            fromPalette(LightStminiPalette, fontSizeSp = fontSizeSp, blurStrengthPx = blurStrengthPx)

        fun fromPalette(
            palette: StminiPalette,
            fontSizeSp: Float = 15f,
            blurStrengthPx: Int = 10,
        ): SmartThemeCssTokens = with(SmartThemeColorMath) {
            val bodyColor = palette.ink.toRgbString()
            val emColor = palette.secondary.toRgbString()
            val underlineColor = palette.success.toRgbString()
            val quoteColor = palette.clay.toRgbString()
            val blurTintColor = palette.surface.toRgbaString(1.0)
            val chatTintColor = palette.canvas.toRgbaString(1.0)
            val userMesBlurTintColor = palette.surfaceSunk.toRgbaString(if (palette.isDark) 0.55 else 0.72)
            val botMesBlurTintColor = palette.surface.toRgbaString(if (palette.isDark) 0.65 else 0.85)
            val shadowColor = if (palette.isDark) "rgba(0, 0, 0, 0.5)" else "rgba(20, 20, 19, 0.16)"
            val borderColor = palette.hairline.toRgbaString(1.0)
            val fastUiBgColor = palette.surface.toRgbaString(0.95)
            SmartThemeCssTokens(
                isDark = palette.isDark,
                bodyColor = bodyColor,
                emColor = emColor,
                underlineColor = underlineColor,
                quoteColor = quoteColor,
                blurTintColor = blurTintColor,
                chatTintColor = chatTintColor,
                userMesBlurTintColor = userMesBlurTintColor,
                botMesBlurTintColor = botMesBlurTintColor,
                shadowColor = shadowColor,
                borderColor = borderColor,
                fastUiBgColor = fastUiBgColor,
                fontSizePx = fontSizeSp.coerceIn(10f, 32f),
                blurStrengthPx = blurStrengthPx.coerceIn(0, 64),
            )
        }

        private fun formatDecimal(value: Double): String =
            String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')

        private fun sanitizeCssValue(value: String): String =
            value.replace("</", "").replace('\n', ' ').replace('\r', ' ').trim()
    }
}
