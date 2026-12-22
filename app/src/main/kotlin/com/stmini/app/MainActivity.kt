package com.stmini.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.stmini.app.navigation.StminiNavGraph
import com.stmini.app.theme.StminiTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            StminiTheme { StminiNavGraph() }
        }
    }
}
