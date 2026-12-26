package com.stmini.app

import android.graphics.Typeface
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.stmini.app.di.AppBootstrapState
import com.stmini.app.navigation.StminiNavGraph
import com.stmini.app.platform.DisplayPreferences
import com.stmini.app.theme.StminiTheme
import com.stmini.app.theme.StminiThemeTokens

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val holder = (application as StminiApplication).bootstrapHolder
        setContent {
            val state by holder.bootstrapState.collectAsState()
            when (val current = state) {
                AppBootstrapState.Loading -> StminiTheme {
                    BootstrapMessage("正在准备纸页…", null)
                }
                is AppBootstrapState.Failed -> StminiTheme {
                    BootstrapMessage(
                        "启动失败",
                        "${current.error::class.java.simpleName}: ${current.error.message ?: current.error.cause?.message.orEmpty()}",
                    )
                }
                is AppBootstrapState.Ready -> {
                    val displayPrefs by current.container.displayPreferences.collectAsState()
                    val appearanceConfig by current.container.appearanceStore.config.collectAsState()
                    val activePreset = remember(appearanceConfig) {
                        current.container.appearanceStore.findPreset(appearanceConfig.activePresetId)
                    }
                    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
                    val effectiveDark = when (displayPrefs.themeMode) {
                        com.stmini.app.platform.AppThemeMode.DARK -> true
                        com.stmini.app.platform.AppThemeMode.LIGHT -> false
                        com.stmini.app.platform.AppThemeMode.SYSTEM -> activePreset?.preferDark ?: systemDark
                    }
                    val paletteOverrides = remember(activePreset, effectiveDark) {
                        val tokens = if (effectiveDark) activePreset?.darkTokens else activePreset?.lightTokens
                        tokens?.let {
                            com.stmini.app.theme.ThemeColorOverrides(
                                canvas = it.canvas,
                                surface = it.surface,
                                ink = it.ink,
                                mutedInk = it.mutedInk,
                                accent = it.accent,
                                hairline = it.hairline,
                                userBubble = it.userBubble,
                                assistantBubble = it.assistantBubble,
                            )
                        }
                    }
                    val fontCache = remember(current.container) { mutableMapOf<String, FontFamily?>() }
                    val resolveFont: (String) -> FontFamily? = remember(current.container, displayPrefs.importedFonts) {
                        { fontId ->
                            val validIds = displayPrefs.importedFonts.mapTo(mutableSetOf()) { it.id }
                            fontCache.keys.retainAll(validIds)
                            if (fontId !in validIds) {
                                null
                            } else {
                                fontCache.getOrPut(fontId) {
                                    runCatching {
                                        val file = current.container.resolveFontFile(fontId) ?: return@runCatching null
                                        FontFamily(Typeface.createFromFile(file))
                                    }.getOrNull()
                                }
                            }
                        }
                    }
                    StminiTheme(
                        displayPreferences = displayPrefs,
                        resolveFontFamily = resolveFont,
                        paletteOverrides = paletteOverrides,
                        darkTheme = effectiveDark,
                    ) {
                        StminiNavGraph(current.container)
                    }
                }
            }
        }
    }
}

@Composable
private fun BootstrapMessage(title: String, detail: String?) {
    val palette = StminiThemeTokens.palette
    Box(
        Modifier.fillMaxSize().background(palette.canvas).padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = palette.ink)
            if (!detail.isNullOrBlank()) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = palette.danger)
            }
        }
    }
}
