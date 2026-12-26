package com.stmini.core.engine.ejs

import com.stmini.core.engine.worldinfo.WorldInfoEntry

/**
 * Placement hint matching SillyTavern's `regex_placement` enum for regex runner adapters.
 */
enum class EjsRegexPlacement(val code: Int) {
    USER_INPUT(1),
    AI_OUTPUT(2),
    SLASH_COMMAND(3),
    WORLD_INFO(5),
    REASONING(6),
}

/**
 * Chat message snapshot exposed to EJS context functions (`getChatMessage`, `getChatMessages`, `matchChat`, variable scopes).
 */
data class EjsChatMessage(
    val index: Int,
    val role: String,
    val content: String,
    val name: String = "",
    val isUser: Boolean = role == "user",
    val isSystem: Boolean = role == "system",
    val swipeId: Int = 0,
    val swipeCount: Int = 1,
    val variables: Map<Int, EjsValue.Obj> = emptyMap(),
)

/**
 * Character metadata snapshot exposed to `getchr` / `getCharaData`.
 */
data class EjsCharacterInfo(
    val name: String,
    val description: String = "",
    val personality: String = "",
    val scenario: String = "",
    val firstMessage: String = "",
    val messageExample: String = "",
    val creatorNotes: String = "",
    val creatorComment: String = "",
    val systemPrompt: String = "",
    val postHistoryInstructions: String = "",
    val alternateGreetings: List<String> = emptyList(),
    val depthPrompt: String = "",
    val creator: String = "",
    val avatar: String = "",
    val worldName: String = "",
    val tags: List<String> = emptyList(),
)

/**
 * Quick reply entry & set snapshots exposed to `getqr` / `getQuickReplyData`.
 */
data class EjsQuickReplyItem(
    val label: String,
    val message: String,
    val enabled: Boolean = true,
)

data class EjsQuickReplySet(
    val name: String,
    val items: List<EjsQuickReplyItem> = emptyList(),
)

/**
 * Preset prompt snapshot exposed to `getpreset` / `getprp`.
 */
data class EjsPresetPrompt(
    val identifier: String,
    val name: String,
    val content: String,
    val enabled: Boolean = true,
)

/**
 * Port interface for macro expansion (e.g. `{{char}}`, `{{user}}`, `{{getvar::...}}`).
 */
fun interface EjsMacroExpander {
    fun expand(text: String): String

    companion object {
        val IDENTITY: EjsMacroExpander = EjsMacroExpander { it }
    }
}

/**
 * Port interface for SillyTavern host regex pipeline integration.
 */
fun interface EjsRegexRunner {
    fun apply(
        text: String,
        placement: EjsRegexPlacement,
        depth: Int?,
        isPrompt: Boolean,
    ): String

    companion object {
        val IDENTITY: EjsRegexRunner = EjsRegexRunner { text, _, _, _ -> text }
    }
}

/**
 * Port interface for reading World Info / Lorebooks in EJS templates.
 */
interface EjsWorldInfoProvider {
    fun getEnabledLoreBooks(): List<String> = emptyList()
    fun getWorldInfoEntries(bookName: String? = null): List<WorldInfoEntry> = emptyList()
    fun getEnabledWorldInfoEntries(): List<WorldInfoEntry> {
        val books = getEnabledLoreBooks()
        if (books.isEmpty()) return getWorldInfoEntries(null)
        return books.flatMap { getWorldInfoEntries(it) }
    }

    companion object {
        val EMPTY: EjsWorldInfoProvider = object : EjsWorldInfoProvider {}
    }
}

/**
 * Port interface for reading host application state (chat, character, preset, quick replies, model, slash commands).
 */
interface EjsHostDataProvider {
    val userName: String get() = "User"
    val charName: String get() = ""
    val chatId: String get() = ""
    val characterId: Int get() = -1
    val groupId: String? get() = null
    val charAvatar: String get() = ""
    val userAvatar: String get() = ""
    val charLoreBook: String get() = ""
    val userLoreBook: String get() = ""
    val chatLoreBook: String get() = ""
    val generatingModel: String get() = ""

    fun getChatMessages(): List<EjsChatMessage> = emptyList()
    fun getCharacters(): List<EjsCharacterInfo> = emptyList()
    fun getCurrentCharacter(): EjsCharacterInfo? = getCharacters().getOrNull(characterId)
    fun getPresetPrompts(): List<EjsPresetPrompt> = emptyList()
    fun getQuickReplySets(): List<EjsQuickReplySet> = emptyList()
    fun executeSlashCommand(command: String): String = ""

    companion object {
        val EMPTY: EjsHostDataProvider = object : EjsHostDataProvider {}
    }
}

/**
 * Simple in-memory implementation of [EjsWorldInfoProvider] useful for tests and standalone usage.
 */
class InMemoryEjsWorldInfoProvider(
    private val books: Map<String, List<WorldInfoEntry>> = emptyMap(),
    private val defaultBook: String? = books.keys.firstOrNull(),
    private val enabledBooks: List<String> = books.keys.toList(),
) : EjsWorldInfoProvider {
    override fun getEnabledLoreBooks(): List<String> = enabledBooks

    override fun getWorldInfoEntries(bookName: String?): List<WorldInfoEntry> {
        val target = bookName?.takeIf { it.isNotBlank() } ?: defaultBook
        return if (target != null) books[target].orEmpty() else books.values.flatten()
    }

    override fun getEnabledWorldInfoEntries(): List<WorldInfoEntry> {
        if (enabledBooks.isEmpty()) return books.values.flatten()
        return enabledBooks.flatMap { books[it].orEmpty() }
    }
}

/**
 * Simple data-backed implementation of [EjsHostDataProvider] useful for tests and Batch 3 adapters.
 */
data class SimpleEjsHostDataProvider(
    override val userName: String = "User",
    override val charName: String = "",
    override val chatId: String = "",
    override val characterId: Int = 0,
    override val groupId: String? = null,
    override val charAvatar: String = "",
    override val userAvatar: String = "",
    override val charLoreBook: String = "",
    override val userLoreBook: String = "",
    override val chatLoreBook: String = "",
    override val generatingModel: String = "",
    val messages: List<EjsChatMessage> = emptyList(),
    @get:JvmName("charactersProp") val characters: List<EjsCharacterInfo> = emptyList(),
    @get:JvmName("presetPromptsProp") val presetPrompts: List<EjsPresetPrompt> = emptyList(),
    @get:JvmName("quickReplySetsProp") val quickReplySets: List<EjsQuickReplySet> = emptyList(),
    val slashCommandHandler: (String) -> String = { "" },
) : EjsHostDataProvider {
    override fun getChatMessages(): List<EjsChatMessage> = messages
    override fun getCharacters(): List<EjsCharacterInfo> = characters
    override fun getCurrentCharacter(): EjsCharacterInfo? =
        characters.getOrNull(characterId) ?: characters.firstOrNull { it.name == charName }
    override fun getPresetPrompts(): List<EjsPresetPrompt> = presetPrompts
    override fun getQuickReplySets(): List<EjsQuickReplySet> = quickReplySets
    override fun executeSlashCommand(command: String): String = slashCommandHandler(command)
}
