package com.stmini.app.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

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

object StminiThemeTokens {
    val palette: StminiPalette
        @Composable get() = LocalStminiPalette.current

    val voiceStyle: TextStyle
        get() = TextStyle(
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Normal,
            fontSize = 17.sp,
            lineHeight = 27.sp,
        )

    val kickerStyle: TextStyle
        get() = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            letterSpacing = 0.6.sp,
        )
}

private val EditorialTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Normal,
        fontSize = 30.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Bold,
        fontSize = 21.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.5.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.4.sp,
    ),
)

private val EditorialShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(28.dp),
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
    darkTheme: Boolean = AppearancePreference.mode == "深色" ||
        (AppearancePreference.mode == "跟随系统" && isSystemInDarkTheme()),
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) DarkStminiPalette else LightStminiPalette
    val colorScheme = if (darkTheme) palette.toDarkScheme() else palette.toLightScheme()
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
    CompositionLocalProvider(LocalStminiPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = EditorialTypography,
            shapes = EditorialShapes,
            content = content,
        )
    }
}
