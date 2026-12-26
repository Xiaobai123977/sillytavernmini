package com.stmini.app.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.stmini.app.R
import com.stmini.app.platform.AppThemeMode
import com.stmini.app.platform.DisplayPreferences

/** Bundled Noto Serif SC Regular subset (SIL OFL 1.1, GB2312 + common literary Hanzi + CJK punct). */
val BuiltInSerifFontFamily: FontFamily = FontFamily(
    Font(R.font.stmini_serif_regular, FontWeight.Normal),
)

/** Strictly 4 corner radius tokens across the entire app. */
object StminiShapes {
    val Small = RoundedCornerShape(10.dp)
    val Medium = RoundedCornerShape(14.dp)
    val Large = RoundedCornerShape(18.dp)
    val Pill = RoundedCornerShape(999.dp)
}

/** Retained for backwards compatibility with SettingsViewModel and unit tests. */
object AppearancePreference {
    var mode by mutableStateOf("跟随系统")
}

@Immutable
data class StminiPalette(
    val canvas: Color,
    val surface: Color,
    val surfaceSunk: Color,
    val ink: Color,
    val secondary: Color,
    val tertiary: Color,
    val hairline: Color,
    val clay: Color,
    val cta: Color,
    val ctaInk: Color,
    val danger: Color,
    val success: Color,
    val isDark: Boolean,
)

val LightStminiPalette = StminiPalette(
    canvas = Color(0xFFFAF9F5),
    surface = Color(0xFFFFFFFF),
    surfaceSunk = Color(0xFFF0EEE6),
    ink = Color(0xFF141413),
    secondary = Color(0xFF5E5D59),
    tertiary = Color(0xFF8A8880),
    hairline = Color(0xFFE6E3DA),
    clay = Color(0xFFD97757),
    cta = Color(0xFF141413),
    ctaInk = Color(0xFFFAF9F5),
    danger = Color(0xFFB94A3B),
    success = Color(0xFF3F6F4E),
    isDark = false,
)

val DarkStminiPalette = StminiPalette(
    canvas = Color(0xFF191917),
    surface = Color(0xFF222220),
    surfaceSunk = Color(0xFF2B2A27),
    ink = Color(0xFFF2F0E8),
    secondary = Color(0xFFA8A59D),
    tertiary = Color(0xFF7A7770),
    hairline = Color(0xFF383733),
    clay = Color(0xFFD97757),
    cta = Color(0xFFF2F0E8),
    ctaInk = Color(0xFF141413),
    danger = Color(0xFFD46A5A),
    success = Color(0xFF6FA17E),
    isDark = true,
)

val LocalStminiPalette = staticCompositionLocalOf { LightStminiPalette }

/**
 * Batch 8B (P2-04): optional theme preset palette overrides.
 * Each field is a hex string (#RRGGBB / #AARRGGBB) or null to inherit the default palette.
 * Invalid hex values fall back to the base palette (no crash, no visual break).
 */
@Immutable
data class ThemeColorOverrides(
    val canvas: String? = null,
    val surface: String? = null,
    val ink: String? = null,
    val mutedInk: String? = null,
    val accent: String? = null,
    val hairline: String? = null,
    val userBubble: String? = null,
    val assistantBubble: String? = null,
) {
    /** Parses a hex color safely; returns null for null/blank/invalid input. */
    fun parseColorOrNull(raw: String?): Color? {
        val value = raw?.trim().orEmpty()
        if (!value.startsWith("#")) return null
        val body = value.substring(1)
        if (body.length != 6 && body.length != 8) return null
        val argb = body.toLongOrNull(16)?.toInt() ?: return null
        return Color(argb)
    }

    val hasAnyOverride: Boolean
        get() = canvas != null || surface != null || ink != null || mutedInk != null ||
            accent != null || hairline != null || userBubble != null || assistantBubble != null
}

/**
 * Applies optional hex overrides onto a base palette. Invalid or absent fields keep the base value.
 * userBubble / assistantBubble map onto surfaceSunk and surface respectively so bubble chat
 * styles inherit preset tints without new palette fields.
 */
fun StminiPalette.withOverrides(overrides: ThemeColorOverrides?): StminiPalette {
    if (overrides == null || !overrides.hasAnyOverride) return this
    return copy(
        canvas = overrides.parseColorOrNull(overrides.canvas) ?: canvas,
        surface = overrides.parseColorOrNull(overrides.assistantBubble ?: overrides.surface) ?: surface,
        surfaceSunk = overrides.parseColorOrNull(overrides.userBubble) ?: surfaceSunk,
        ink = overrides.parseColorOrNull(overrides.ink) ?: ink,
        secondary = overrides.parseColorOrNull(overrides.mutedInk) ?: secondary,
        hairline = overrides.parseColorOrNull(overrides.hairline) ?: hairline,
        clay = overrides.parseColorOrNull(overrides.accent) ?: clay,
    )
}

/** System density before displayScale is applied, used to convert WebView CSS px accurately. */
val LocalSystemDensity = staticCompositionLocalOf { Density(1f, 1f) }

val LocalVoiceTextStyle = staticCompositionLocalOf {
    TextStyle(
        fontFamily = BuiltInSerifFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 25.sp,
    )
}

object StminiThemeTokens {
    val palette: StminiPalette
        @Composable get() = LocalStminiPalette.current

    val voiceStyle: TextStyle
        @Composable get() = LocalVoiceTextStyle.current

    val kickerStyle: TextStyle
        @Composable get() = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.6.sp)
}

private fun resolveFont(
    fontId: String?,
    defaultFamily: FontFamily,
    resolveCustom: (String) -> FontFamily?,
): FontFamily = when (fontId) {
    null, "" -> defaultFamily
    "system_serif" -> FontFamily.Serif
    "system_sans" -> FontFamily.SansSerif
    "system_mono" -> FontFamily.Monospace
    else -> resolveCustom(fontId) ?: defaultFamily
}

private fun buildEditorialTypography(
    uiFamily: FontFamily,
    headingFamily: FontFamily,
    uiScale: Float,
): Typography {
    val s = uiScale.coerceIn(0.9f, 1.2f)
    return Typography(
        displayLarge = TextStyle(
            fontFamily = headingFamily,
            fontWeight = FontWeight.Normal,
            fontSize = (28f * s).sp,
            lineHeight = (36f * s).sp,
            letterSpacing = (-0.3).sp,
        ),
        headlineSmall = TextStyle(
            fontFamily = headingFamily,
            fontWeight = FontWeight.Bold,
            fontSize = (20f * s).sp,
            lineHeight = (26f * s).sp,
            letterSpacing = (-0.1).sp,
        ),
        titleLarge = TextStyle(
            fontFamily = headingFamily,
            fontWeight = FontWeight.Bold,
            fontSize = (20f * s).sp,
            lineHeight = (26f * s).sp,
        ),
        titleMedium = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = (16f * s).sp,
            lineHeight = (22f * s).sp,
        ),
        titleSmall = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Medium,
            fontSize = (15f * s).sp,
            lineHeight = (22f * s).sp,
        ),
        bodyLarge = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Normal,
            fontSize = (15f * s).sp,
            lineHeight = (22f * s).sp,
        ),
        bodyMedium = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Normal,
            fontSize = (15f * s).sp,
            lineHeight = (22f * s).sp,
        ),
        bodySmall = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Normal,
            fontSize = (13f * s).sp,
            lineHeight = (18f * s).sp,
        ),
        labelLarge = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Medium,
            fontSize = (13f * s).sp,
            lineHeight = (18f * s).sp,
        ),
        labelMedium = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Medium,
            fontSize = (12f * s).sp,
            lineHeight = (16f * s).sp,
        ),
        labelSmall = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Medium,
            fontSize = (12f * s).sp,
            lineHeight = (16f * s).sp,
            letterSpacing = 0.2.sp,
        ),
    )
}

private val EditorialShapes = Shapes(
    extraSmall = StminiShapes.Small,
    small = StminiShapes.Small,
    medium = StminiShapes.Medium,
    large = StminiShapes.Large,
    extraLarge = StminiShapes.Large,
)

private fun StminiPalette.toLightScheme() = lightColorScheme(
    primary = cta,
    onPrimary = ctaInk,
    primaryContainer = surfaceSunk,
    onPrimaryContainer = ink,
    secondary = secondary,
    onSecondary = surface,
    secondaryContainer = surfaceSunk,
    onSecondaryContainer = ink,
    tertiary = clay,
    onTertiary = surface,
    background = canvas,
    onBackground = ink,
    surface = surface,
    onSurface = ink,
    surfaceVariant = surfaceSunk,
    onSurfaceVariant = secondary,
    outline = hairline,
    outlineVariant = hairline,
    error = danger,
    onError = surface,
)

private fun StminiPalette.toDarkScheme() = darkColorScheme(
    primary = cta,
    onPrimary = ctaInk,
    primaryContainer = surfaceSunk,
    onPrimaryContainer = ink,
    secondary = secondary,
    onSecondary = canvas,
    secondaryContainer = surfaceSunk,
    onSecondaryContainer = ink,
    tertiary = clay,
    onTertiary = canvas,
    background = canvas,
    onBackground = ink,
    surface = surface,
    onSurface = ink,
    surfaceVariant = surfaceSunk,
    onSurfaceVariant = secondary,
    outline = hairline,
    outlineVariant = hairline,
    error = danger,
    onError = canvas,
)

@Composable
fun StminiTheme(
    displayPreferences: DisplayPreferences = DisplayPreferences(),
    resolveFontFamily: (String) -> FontFamily? = { null },
    paletteOverrides: ThemeColorOverrides? = null,
    darkTheme: Boolean = when (displayPreferences.themeMode) {
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    },
    content: @Composable () -> Unit,
) {
    val palette = (if (darkTheme) DarkStminiPalette else LightStminiPalette).withOverrides(
        remember(paletteOverrides) { paletteOverrides },
    )
    val colorScheme = if (darkTheme) palette.toDarkScheme() else palette.toLightScheme()
    val systemDensity = LocalDensity.current
    val scale = displayPreferences.displayScale.coerceIn(0.85f, 1.20f)
    val scaledDensity = remember(systemDensity.density, systemDensity.fontScale, scale) {
        Density(density = systemDensity.density * scale, fontScale = systemDensity.fontScale)
    }

    val chatFontFamily = remember(displayPreferences.chatFontId, displayPreferences.importedFonts) {
        resolveFont(displayPreferences.chatFontId, BuiltInSerifFontFamily, resolveFontFamily)
    }
    val uiFontFamily = remember(displayPreferences.uiFontId, displayPreferences.importedFonts) {
        resolveFont(displayPreferences.uiFontId, BuiltInSerifFontFamily, resolveFontFamily)
    }
    val headingFontFamily = remember(displayPreferences.uiFontId, displayPreferences.importedFonts) {
        if (displayPreferences.uiFontId.isNullOrBlank()) BuiltInSerifFontFamily
        else resolveFont(displayPreferences.uiFontId, BuiltInSerifFontFamily, resolveFontFamily)
    }
    val typography = remember(uiFontFamily, headingFontFamily, displayPreferences.uiFontScale) {
        buildEditorialTypography(uiFontFamily, headingFontFamily, displayPreferences.uiFontScale)
    }
    val voiceStyle = remember(chatFontFamily, displayPreferences.chatFontSizeSp, displayPreferences.lineHeightMultiplier) {
        val sizeSp = displayPreferences.chatFontSizeSp.coerceIn(13f, 24f)
        val lineSp = sizeSp * displayPreferences.lineHeightMultiplier.coerceIn(1.3f, 2.0f)
        TextStyle(
            fontFamily = chatFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = sizeSp.sp,
            lineHeight = lineSp.sp,
        )
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
            @Suppress("DEPRECATION")
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
            }
        }
    }
    CompositionLocalProvider(
        LocalStminiPalette provides palette,
        LocalSystemDensity provides systemDensity,
        LocalDensity provides scaledDensity,
        LocalVoiceTextStyle provides voiceStyle,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            shapes = EditorialShapes,
        ) {
            CompositionLocalProvider(
                LocalTextStyle provides typography.bodyMedium,
                content = content,
            )
        }
    }
}
