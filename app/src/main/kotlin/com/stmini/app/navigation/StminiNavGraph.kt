package com.stmini.app.navigation

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.feature.characters.CharacterEditorScreen
import com.stmini.app.feature.characters.GroupEditorScreen
import com.stmini.app.feature.chat.ChatRoomScreen
import com.stmini.app.feature.chat.ChatsListScreen
import com.stmini.app.feature.editors.CharacterRegexScreen
import com.stmini.app.feature.editors.PersonaEditorScreen
import com.stmini.app.feature.editors.PresetEditorScreen
import com.stmini.app.feature.editors.QuickReplyEditorScreen
import com.stmini.app.feature.editors.RegexEditorScreen
import com.stmini.app.feature.editors.WorldbookEditorScreen
import com.stmini.app.feature.resources.ResourcesScreen
import com.stmini.app.feature.settings.SettingsAiProviderEditorScreen
import com.stmini.app.feature.settings.SettingsAiScreen
import com.stmini.app.feature.settings.SettingsAppearanceScreen
import com.stmini.app.feature.settings.SettingsBackupScreen
import com.stmini.app.feature.settings.SettingsChatGenScreen
import com.stmini.app.feature.settings.SettingsDeveloperScreen
import com.stmini.app.feature.settings.SettingsImageGenScreen
import com.stmini.app.feature.settings.SettingsScreen
import com.stmini.app.feature.settings.SettingsSpeechScreen
import com.stmini.app.feature.settings.SettingsTavernHelperScreen
import com.stmini.app.feature.settings.SettingsTranslateCaptionScreen
import com.stmini.app.feature.settings.SettingsXiaobaiXScreen
import com.stmini.app.theme.AppearancePreference
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.HairlineDivider
import com.stmini.app.ui.StminiIcons
import com.stmini.core.model.*
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private data class PrimaryDestination(val route: String, val label: String, val icon: ImageVector)

private val primaryDestinations = listOf(
    PrimaryDestination("chats", "聊天", StminiIcons.Chat),
    PrimaryDestination("resources", "资源", StminiIcons.Resources),
    PrimaryDestination("settings", "设置", StminiIcons.Settings),
)

private fun encodeArg(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())
private fun decodeArg(value: String?): String = value?.let { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.orEmpty()

@Composable
fun StminiNavGraph(container: StminiAppContainer) {
    val context = LocalContext.current.applicationContext
    remember {
        AppearancePreference.mode = context.getSharedPreferences("stmini_ui", Context.MODE_PRIVATE)
            .getString("appearance", "跟随系统") ?: "跟随系统"
    }
    val palette = StminiThemeTokens.palette
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showBottomBar = primaryDestinations.any { it.route == currentRoute }

    fun openChat(chatId: ChatId) {
        navController.navigate("chat/${encodeArg(chatId.value)}") {
            launchSingleTop = true
        }
    }

    Scaffold(
        containerColor = palette.canvas,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBottomBar) {
                Column(Modifier.fillMaxWidth().background(palette.canvas)) {
                    HairlineDivider()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .height(60.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        primaryDestinations.forEach { destination ->
                            val selected = currentRoute == destination.route
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                    ) {
                                        navController.navigate(destination.route) {
                                            popUpTo(navController.graph.startDestinationId) { saveState = true }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    destination.icon,
                                    contentDescription = destination.label,
                                    tint = if (selected) palette.ink else palette.tertiary,
                                    modifier = Modifier.size(21.dp),
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    destination.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) palette.ink else palette.tertiary,
                                )
                                Spacer(Modifier.height(2.dp))
                                Box(
                                    Modifier
                                        .size(3.dp)
                                        .clip(CircleShape)
                                        .background(if (selected) palette.clay else Color.Transparent),
                                )
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "chats",
            modifier = Modifier
                .padding(padding)
                .consumeWindowInsets(padding),
        ) {
            // 3 Top-level Tabs
            composable("chats") {
                ChatsListScreen(
                    container = container,
                    onOpenChat = ::openChat,
                    onOpenResources = {
                        navController.navigate("resources") {
                            popUpTo(navController.graph.startDestinationId) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                )
            }
            composable("resources") {
                ResourcesScreen(
                    container = container,
                    onOpenChat = ::openChat,
                    onEditCharacter = { id -> navController.navigate("editor/character/${encodeArg(id.value)}") },
                    onEditGroup = { id -> navController.navigate("editor/group/${encodeArg(id.value)}") },
                    onOpenWorldbook = { id -> navController.navigate("editor/worldbook/${encodeArg(id.value)}") },
                    onOpenPreset = { id -> navController.navigate("editor/preset/${encodeArg(id.value)}") },
                    onOpenRegex = { id -> navController.navigate("editor/regex/${encodeArg(id.value)}") },
                    onOpenPersona = { id -> navController.navigate("editor/persona/${encodeArg(id.value)}") },
                    onOpenQuickReply = { id -> navController.navigate("editor/quickreply/${encodeArg(id.value)}") },
                    onOpenTavernHelperSettings = { navController.navigate("settings/tavern_helper") },
                    onOpenXiaobaiXSettings = { navController.navigate("settings/xiaobaix") },
                )
            }
            composable("settings") {
                SettingsScreen(
                    container = container,
                    onOpenAi = { navController.navigate("settings/ai") },
                    onOpenChatGen = { navController.navigate("settings/chat_gen") },
                    onOpenSpeech = { navController.navigate("settings/speech") },
                    onOpenImageGen = { navController.navigate("settings/imagegen") },
                    onOpenTavernHelper = { navController.navigate("settings/tavern_helper") },
                    onOpenXiaobaiX = { navController.navigate("settings/xiaobaix") },
                    onOpenAppearance = { navController.navigate("settings/appearance") },
                    onOpenBackup = { navController.navigate("settings/backup") },
                    onOpenDeveloper = { navController.navigate("settings/developer") },
                    onOpenTranslateCaption = { navController.navigate("settings/translate_caption") },
                )
            }

            // Fullscreen immersive ChatRoom route (chatId is sole source of truth)
            composable(
                "chat/{chatId}",
                arguments = listOf(navArgument("chatId") { type = NavType.StringType }),
            ) { entry ->
                val id = ChatId(decodeArg(entry.arguments?.getString("chatId")))
                ChatRoomScreen(
                    container = container,
                    chatId = id,
                    onBack = { navController.popBackStack() },
                    onOpenChat = { nextId ->
                        navController.navigate("chat/${encodeArg(nextId.value)}") {
                            popUpTo("chat/{chatId}") { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                    onEditCharacter = { cid -> navController.navigate("editor/character/${encodeArg(cid.value)}") },
                    onEditGroup = { gid -> navController.navigate("editor/group/${encodeArg(gid.value)}") },
                )
            }

            // Layered Settings sub-screens (0 -> 1 -> 2)
            composable("settings/ai") {
                SettingsAiScreen(
                    container = container,
                    onBack = { navController.popBackStack() },
                    onOpenProvider = { providerId ->
                        navController.navigate("settings/ai/provider/${encodeArg(providerId.value)}")
                    },
                )
            }
            composable(
                "settings/ai/provider/{providerId}",
                arguments = listOf(navArgument("providerId") { type = NavType.StringType }),
            ) { entry ->
                val providerId = ProviderId(decodeArg(entry.arguments?.getString("providerId")))
                SettingsAiProviderEditorScreen(
                    container = container,
                    providerId = providerId,
                    onBack = { navController.popBackStack() },
                )
            }
            composable("settings/chat_gen") {
                SettingsChatGenScreen(container = container, onBack = { navController.popBackStack() })
            }
            composable("settings/imagegen") {
                SettingsImageGenScreen(container = container, onBack = { navController.popBackStack() })
            }
            composable("settings/speech") {
                SettingsSpeechScreen(container = container, onBack = { navController.popBackStack() })
            }
            composable("settings/tavern_helper") {
                SettingsTavernHelperScreen(
                    container = container,
                    onBack = { navController.popBackStack() },
                    onOpenExtensions = {
                        navController.navigate("resources") {
                            popUpTo(navController.graph.startDestinationId) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                )
            }
            composable("settings/xiaobaix") {
                SettingsXiaobaiXScreen(container = container, onBack = { navController.popBackStack() })
            }
            composable("settings/backup") {
                SettingsBackupScreen(container = container, onBack = { navController.popBackStack() })
            }
            composable("settings/appearance") {
                SettingsAppearanceScreen(
                    container = container,
                    onBack = { navController.popBackStack() },
                    appearanceStore = container.appearanceStore,
                )
            }
            composable("settings/translate_caption") {
                SettingsTranslateCaptionScreen(
                    container = container,
                    onBack = { navController.popBackStack() },
                )
            }
            composable("settings/developer") {
                SettingsDeveloperScreen(container = container, onBack = { navController.popBackStack() })
            }

            // All 9 existing editor routes preserved
            composable(
                "editor/character/{characterId}",
                arguments = listOf(navArgument("characterId") { type = NavType.StringType }),
            ) { entry ->
                val id = CharacterId(decodeArg(entry.arguments?.getString("characterId")))
                CharacterEditorScreen(
                    container = container,
                    characterId = id,
                    onBack = { navController.popBackStack() },
                    onOpenEmbeddedWorldbook = { cid -> navController.navigate("editor/character/${encodeArg(cid.value)}/worldbook") },
                    onOpenEmbeddedRegex = { cid -> navController.navigate("editor/character/${encodeArg(cid.value)}/regex") },
                    onStartNewChat = ::openChat,
                    expressionStore = container.expressionSpriteStore,
                )
            }
            composable(
                "editor/group/{groupId}",
                arguments = listOf(navArgument("groupId") { type = NavType.StringType }),
            ) { entry ->
                val id = GroupId(decodeArg(entry.arguments?.getString("groupId")))
                GroupEditorScreen(
                    container = container,
                    groupId = id,
                    onBack = { navController.popBackStack() },
                )
            }
            composable(
                "editor/character/{characterId}/worldbook",
                arguments = listOf(navArgument("characterId") { type = NavType.StringType }),
            ) { entry ->
                val id = CharacterId(decodeArg(entry.arguments?.getString("characterId")))
                WorldbookEditorScreen(container = container, characterId = id, onBack = { navController.popBackStack() })
            }
            composable(
                "editor/character/{characterId}/regex",
                arguments = listOf(navArgument("characterId") { type = NavType.StringType }),
            ) { entry ->
                val id = CharacterId(decodeArg(entry.arguments?.getString("characterId")))
                CharacterRegexScreen(container = container, characterId = id, onBack = { navController.popBackStack() })
            }
            composable(
                "editor/worldbook/{worldbookId}",
                arguments = listOf(navArgument("worldbookId") { type = NavType.StringType }),
            ) { entry ->
                val id = WorldbookId(decodeArg(entry.arguments?.getString("worldbookId")))
                WorldbookEditorScreen(container = container, worldbookId = id, onBack = { navController.popBackStack() })
            }
            composable(
                "editor/preset/{presetId}",
                arguments = listOf(navArgument("presetId") { type = NavType.StringType }),
            ) { entry ->
                val id = PresetId(decodeArg(entry.arguments?.getString("presetId")))
                PresetEditorScreen(container = container, presetId = id, onBack = { navController.popBackStack() })
            }
            composable(
                "editor/regex/{regexId}",
                arguments = listOf(navArgument("regexId") { type = NavType.StringType }),
            ) { entry ->
                val id = RegexScriptId(decodeArg(entry.arguments?.getString("regexId")))
                RegexEditorScreen(container = container, regexId = id, onBack = { navController.popBackStack() })
            }
            composable(
                "editor/persona/{personaId}",
                arguments = listOf(navArgument("personaId") { type = NavType.StringType }),
            ) { entry ->
                val id = PersonaId(decodeArg(entry.arguments?.getString("personaId")))
                PersonaEditorScreen(container = container, personaId = id, onBack = { navController.popBackStack() })
            }
            composable(
                "editor/quickreply/{quickReplyId}",
                arguments = listOf(navArgument("quickReplyId") { type = NavType.StringType }),
            ) { entry ->
                val id = QuickReplySetId(decodeArg(entry.arguments?.getString("quickReplyId")))
                QuickReplyEditorScreen(container = container, quickReplyId = id, onBack = { navController.popBackStack() })
            }
        }
    }
}
