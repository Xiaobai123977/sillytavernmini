package com.stmini.app.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.feature.characters.CharactersScreen
import com.stmini.app.feature.chat.ChatScreen
import com.stmini.app.feature.resources.ResourcesScreen
import com.stmini.app.feature.settings.SettingsScreen
import com.stmini.app.theme.AppearancePreference

private data class PrimaryDestination(val route: String, val title: String)
private val primaryDestinations = listOf(
    PrimaryDestination("chat", "Chat"), PrimaryDestination("characters", "Characters"),
    PrimaryDestination("resources", "Resources"), PrimaryDestination("settings", "Settings"),
)

@Composable
fun StminiNavGraph(container: StminiAppContainer) {
    val context = LocalContext.current.applicationContext
    remember { AppearancePreference.mode = context.getSharedPreferences("stmini_ui", android.content.Context.MODE_PRIVATE).getString("appearance", "跟随系统") ?: "跟随系统" }
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    Scaffold(bottomBar = {
        NavigationBar {
            primaryDestinations.forEach { destination ->
                NavigationBarItem(selected = currentRoute == destination.route, onClick = {
                    navController.navigate(destination.route) {
                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }, icon = {}, label = { Text(destination.title) })
            }
        }
    }) { padding ->
        NavHost(navController, startDestination = "chat", modifier = Modifier.padding(padding)) {
            composable("chat") { ChatScreen(container, onSwitchToCharacters = { navController.navigate("characters") }) }
            composable("characters") { CharactersScreen(container) { navController.navigate("chat") } }
            composable("resources") { ResourcesScreen(container) }
            composable("settings") { SettingsScreen(container) }
        }
    }
}
