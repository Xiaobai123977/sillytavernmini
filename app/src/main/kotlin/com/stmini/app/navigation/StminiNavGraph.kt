package com.stmini.app.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.feature.characters.CharactersPlaceholderScreen
import com.stmini.app.feature.chat.ChatPlaceholderScreen
import com.stmini.app.feature.resources.ResourcesPlaceholderScreen
import com.stmini.app.feature.settings.SettingsPlaceholderScreen

private data class PrimaryDestination(val route: String, val title: String)

private val primaryDestinations = listOf(
    PrimaryDestination("chat", "Chat"),
    PrimaryDestination("characters", "Characters"),
    PrimaryDestination("resources", "Resources"),
    PrimaryDestination("settings", "Settings"),
)

@Composable
fun StminiNavGraph(container: StminiAppContainer) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    Scaffold(
        bottomBar = {
            NavigationBar {
                primaryDestinations.forEach { destination ->
                    NavigationBarItem(
                        selected = currentRoute == destination.route,
                        onClick = {
                            navController.navigate(destination.route) {
                                popUpTo(navController.graph.startDestinationId) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = {},
                        label = { Text(destination.title) },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "chat",
            modifier = Modifier.padding(padding),
        ) {
            composable("chat") { ChatPlaceholderScreen(container) }
            composable("characters") { CharactersPlaceholderScreen() }
            composable("resources") { ResourcesPlaceholderScreen() }
            composable("settings") { SettingsPlaceholderScreen() }
        }
    }
}
