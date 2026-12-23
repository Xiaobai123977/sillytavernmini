package com.stmini.app.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

object AppearancePreference {
    var mode by mutableStateOf("跟随系统")
}

private val BassLight = lightColorScheme(
    background = Color(0xFFF3F4F6), surface = Color.White, primary = Color(0xFF229AF0),
    onBackground = Color(0xFF111114), onSurface = Color(0xFF111114),
)
private val BassDark = darkColorScheme(
    background = Color(0xFF121821), surface = Color(0xFF1A222D), primary = Color(0xFF64B5EF),
    onBackground = Color(0xFFF4F5F8), onSurface = Color(0xFFF4F5F8),
)

@Composable
fun StminiTheme(darkTheme: Boolean = AppearancePreference.mode == "深色" ||
    (AppearancePreference.mode == "跟随系统" && isSystemInDarkTheme()), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) BassDark else BassLight, content = content)
}
