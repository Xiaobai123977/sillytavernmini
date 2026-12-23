package com.stmini.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.stmini.app.di.AppBootstrapState
import com.stmini.app.navigation.StminiNavGraph
import com.stmini.app.theme.StminiTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val holder=(application as StminiApplication).bootstrapHolder
        setContent {
            val state by holder.bootstrapState.collectAsState()
            StminiTheme {
                when(val current=state) {
                    AppBootstrapState.Loading -> BootstrapMessage("正在安全初始化…")
                    is AppBootstrapState.Failed -> BootstrapMessage("启动失败\n${current.error::class.java.simpleName}: ${current.error.message ?: current.error.cause?.message.orEmpty()}")
                    is AppBootstrapState.Ready -> StminiNavGraph(current.container)
                }
            }
        }
    }
}

@Composable
private fun BootstrapMessage(message: String) {
    Box(Modifier.fillMaxSize(), contentAlignment=Alignment.Center) { Text(message, color=MaterialTheme.colorScheme.onBackground) }
}
