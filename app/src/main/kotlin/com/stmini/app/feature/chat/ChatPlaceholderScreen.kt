package com.stmini.app.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.stmini.app.di.StminiAppContainer

@Composable
fun ChatPlaceholderScreen(container: StminiAppContainer) {
    val context = LocalContext.current
    val host = remember(context, container) { container.createWebViewHost(context) }
    DisposableEffect(host) {
        host.loadHostPage()
        onDispose { host.close() }
    }
    Scaffold { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            AndroidView(factory = { host.view }, modifier = Modifier.fillMaxSize())
            Text("Chat")
        }
    }
}
