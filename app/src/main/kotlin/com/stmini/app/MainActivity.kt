package com.stmini.app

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.di.AppBootstrapState
import com.stmini.app.navigation.StminiNavGraph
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
            StminiTheme {
                when (val current = state) {
                    AppBootstrapState.Loading -> BootstrapMessage("正在准备纸页…", null)
                    is AppBootstrapState.Failed -> BootstrapMessage(
                        "启动失败",
                        "${current.error::class.java.simpleName}: ${current.error.message ?: current.error.cause?.message.orEmpty()}",
                    )
                    is AppBootstrapState.Ready -> StminiNavGraph(current.container)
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
