package com.stmini.core.model

import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

enum class CardContainerFormat { PNG, CHARX, BYAF, JSON }
enum class CardSpecVersion { V1, V2, V3 }
enum class PresetKind { OPENAI, TEXT_COMPLETION_LEGACY_READONLY, CONTEXT, INSTRUCT, SYS_PROMPT }
enum class GroupActivationStrategy { NATURAL, LIST, POOLED, MANUAL }
data class ImportWarning(val code: String, val path: String?, val message: String)
class CardImportResult private constructor(val character: CharacterDetail, val warnings: List<ImportWarning>) { companion object { fun of(character: CharacterDetail, warnings: List<ImportWarning> = emptyList()) = CardImportResult(character, freezeList(warnings)) } }
class CharacterSummary private constructor(val id: CharacterId,val name:String,val creator:String,val tags:List<String>,val containerFormat:CardContainerFormat,val specVersion:CardSpecVersion,val hasEmbeddedWorldbook:Boolean,val hasAvatar:Boolean,val revision:Long,val updatedAtEpochMs:Long) { companion object { fun of(id:CharacterId,name:String,creator:String,tags:List<String>,containerFormat:CardContainerFormat,specVersion:CardSpecVersion,hasEmbeddedWorldbook:Boolean,hasAvatar:Boolean,revision:Long,updatedAtEpochMs:Long)=CharacterSummary(id,name,creator,freezeList(tags),containerFormat,specVersion,hasEmbeddedWorldbook,hasAvatar,revision,updatedAtEpochMs) } }
class CharacterDetail private constructor(val summary:CharacterSummary,val description:String,val personality:String,val scenario:String,val firstMessage:String,val alternateGreetings:List<String>,val systemPrompt:String,val postHistoryInstructions:String,val creatorNotes:String,val linkedWorldbookName:String?,val rawDocument:RawJsonDocument) { companion object { fun of(summary:CharacterSummary,description:String,personality:String,scenario:String,firstMessage:String,alternateGreetings:List<String>,systemPrompt:String,postHistoryInstructions:String,creatorNotes:String,linkedWorldbookName:String?,rawDocument:RawJsonDocument)=CharacterDetail(summary,description,personality,scenario,firstMessage,freezeList(alternateGreetings),systemPrompt,postHistoryInstructions,creatorNotes,linkedWorldbookName,rawDocument) } }
data class WorldbookSummary(val id:WorldbookId,val name:String,val entryCount:Int,val revision:Long,val updatedAtEpochMs:Long)
data class WorldbookDetail(val summary:WorldbookSummary,val rawDocument:RawJsonDocument)
class ActiveWorldbookState private constructor(val globalEnabledIds:List<WorldbookId>,val characterBindings:Map<CharacterId,List<WorldbookId>>,val chatBindings:Map<ChatId,List<WorldbookId>>,val revision:Long) { companion object { fun of(globalEnabledIds:List<WorldbookId> = emptyList(),characterBindings:Map<CharacterId,List<WorldbookId>> = emptyMap(),chatBindings:Map<ChatId,List<WorldbookId>> = emptyMap(),revision:Long)=ActiveWorldbookState(freezeList(globalEnabledIds),freezeMap(characterBindings.mapValues { freezeList(it.value) }),freezeMap(chatBindings.mapValues { freezeList(it.value) }),revision) } }
data class PresetSummary(val id:PresetId,val name:String,val kind:PresetKind,val isActive:Boolean,val revision:Long,val updatedAtEpochMs:Long)
data class PresetDetail(val summary:PresetSummary,val rawDocument:RawJsonDocument)
data class RegexScriptSummary(val id:RegexScriptId,val name:String,val disabled:Boolean,val revision:Long,val updatedAtEpochMs:Long)
data class RegexScriptDetail(val summary:RegexScriptSummary,val rawDocument:RawJsonDocument)
data class QuickReplySetSummary(val id:QuickReplySetId,val name:String,val itemCount:Int,val revision:Long,val updatedAtEpochMs:Long)
data class QuickReplySetDetail(val summary:QuickReplySetSummary,val rawDocument:RawJsonDocument)
data class PersonaSummary(val id:PersonaId,val name:String,val isDefault:Boolean,val revision:Long,val updatedAtEpochMs:Long)
data class PersonaDetail(val summary:PersonaSummary,val description:String,val rawDocument:RawJsonDocument)
class GroupSummary private constructor(val id:GroupId,val name:String,val memberIds:List<CharacterId>,val activationStrategy:GroupActivationStrategy,val revision:Long,val updatedAtEpochMs:Long) { companion object { fun of(id:GroupId,name:String,memberIds:List<CharacterId>,activationStrategy:GroupActivationStrategy,revision:Long,updatedAtEpochMs:Long)=GroupSummary(id,name,freezeList(memberIds),activationStrategy,revision,updatedAtEpochMs) } }
class GroupDetail private constructor(val summary:GroupSummary,val disabledMemberIds:Set<CharacterId>,val allowSelfResponses:Boolean,val rawDocument:RawJsonDocument) { companion object { fun of(summary:GroupSummary,disabledMemberIds:Set<CharacterId>,allowSelfResponses:Boolean,rawDocument:RawJsonDocument)=GroupDetail(summary,freezeSet(disabledMemberIds),allowSelfResponses,rawDocument) } }
data class ChatSessionSummary(
    val id: ChatId,
    val characterId: CharacterId?,
    val groupId: GroupId?,
    val title: String,
    val messageCount: Int,
    val revision: Long,
    val updatedAtEpochMs: Long,
    val lastMessagePreview: String = "",
)
class ChatMessage private constructor(
    val id: MessageId, val role: String, val speakerName: String, val speakerCharacterId: CharacterId?,
    val text: String, val swipes: List<String>, val activeSwipeIndex: Int, val isSystem: Boolean,
    val createdAtEpochMs: Long, val extra: RawJsonDocument, val swipesData: List<RawJsonDocument>,
    val swipesInfo: List<RawJsonDocument>, val isHidden: Boolean,
) {
    val swipeId: Int get() = activeSwipeIndex
    fun withoutSwipe(index: Int): DomainResult<ChatMessage> {
        if (index !in swipes.indices) return DomainResult.Err(DomainError.Validation("invalid_swipe_index", "Swipe index is out of range"))
        if (swipes.size <= 1) return DomainResult.Err(DomainError.Validation("cannot_delete_last_swipe", "The last swipe cannot be deleted"))
        val remaining = swipes.filterIndexed { i, _ -> i != index }
        val nextIndex = when {
            activeSwipeIndex > index -> activeSwipeIndex - 1
            activeSwipeIndex == index -> minOf(index, remaining.lastIndex)
            else -> activeSwipeIndex
        }
        return DomainResult.Ok(of(id, role, speakerName, speakerCharacterId, remaining[nextIndex], remaining,
            nextIndex, isSystem, createdAtEpochMs, extra,
            swipesData.filterIndexed { i, _ -> i != index },
            swipesInfo.filterIndexed { i, _ -> i != index }, isHidden))
    }
    companion object {
        fun of(
            id: MessageId, role: String, speakerName: String, speakerCharacterId: CharacterId?, text: String,
            swipes: List<String>, activeSwipeIndex: Int, isSystem: Boolean, createdAtEpochMs: Long,
            extra: RawJsonDocument, swipesData: List<RawJsonDocument> = emptyList(),
            swipesInfo: List<RawJsonDocument> = emptyList(), isHidden: Boolean = false,
        ): ChatMessage {
            require(swipes.isNotEmpty() || activeSwipeIndex == 0)
            require(swipes.isEmpty() || activeSwipeIndex in swipes.indices)
            fun align(items: List<RawJsonDocument>): List<RawJsonDocument> =
                freezeList((0 until swipes.size).map { items.getOrElse(it) { RawJsonDocument.empty() } })
            return ChatMessage(id, role, speakerName, speakerCharacterId, text, freezeList(swipes), activeSwipeIndex, isSystem, createdAtEpochMs, extra, align(swipesData), align(swipesInfo), isHidden)
        }
    }
}
class ChatSessionSnapshot private constructor(
    val summary: ChatSessionSummary,
    val messages: List<ChatMessage>,
    val activePersonaId: PersonaId?,
    val boundWorldbookIds: List<WorldbookId>,
    val integritySlug: String? = null,
    val chatMetadata: RawJsonDocument = RawJsonDocument.empty(),
) {
    companion object {
        fun of(
            summary: ChatSessionSummary,
            messages: List<ChatMessage>,
            activePersonaId: PersonaId?,
            boundWorldbookIds: List<WorldbookId>,
            integritySlug: String? = null,
            chatMetadata: RawJsonDocument = RawJsonDocument.empty(),
        ) = ChatSessionSnapshot(
            summary,
            freezeList(messages),
            activePersonaId,
            freezeList(boundWorldbookIds),
            integritySlug,
            chatMetadata,
        )
    }
}
data class SettingsSnapshot(val revision:Long,val rawDocument:RawJsonDocument)

/** SillyTavern Author's Note positions: 0=after scenario, 1=in-chat depth, 2=before scenario. */
enum class AuthorsNotePosition(val wireCode: Int) {
    AFTER_SCENARIO(0), IN_CHAT(1), BEFORE_SCENARIO(2);
    companion object {
        fun fromWire(code: Int?): AuthorsNotePosition? = entries.firstOrNull { it.wireCode == code }
        fun fromText(raw: String?): AuthorsNotePosition? {
            val text = raw?.trim()?.lowercase()?.replace('-', '_') ?: return null
            return when (text) {
                "0", "after_scenario", "after_char", "after" -> AFTER_SCENARIO
                "1", "in_chat", "inchat", "chat" -> IN_CHAT
                "2", "before_scenario", "before_char", "before" -> BEFORE_SCENARIO
                else -> null
            }
        }
    }
}

/** Three-layer Author's Note configuration (chat override > card depth_prompt > global default). */
data class AuthorsNoteConfig(
    val prompt: String = "",
    val position: AuthorsNotePosition = AuthorsNotePosition.IN_CHAT,
    val depth: Int = 4,
    val role: String = "system",
    val interval: Int = 1,
    val enabled: Boolean = true,
) {
    val normalizedRole: String get() = role.trim().lowercase().takeIf { it in setOf("system", "user", "assistant") } ?: "system"
    val hasContent: Boolean get() = enabled && prompt.isNotBlank()

    /**
     * SillyTavern authors-note.js frequency semantics:
     * interval == 0 disables the note, interval == 1 inserts every turn,
     * interval == N inserts when the user-message count is a positive multiple of N.
     */
    fun isActiveAt(userMessageCount: Int): Boolean {
        if (!enabled || prompt.isBlank()) return false
        if (interval <= 0) return false
        if (interval == 1) return true
        if (userMessageCount <= 0) return false
        return userMessageCount % interval == 0
    }

    fun toJson(): kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.buildJsonObject {
        put("prompt", kotlinx.serialization.json.JsonPrimitive(prompt))
        put("position", kotlinx.serialization.json.JsonPrimitive(position.wireCode))
        put("depth", kotlinx.serialization.json.JsonPrimitive(depth.coerceAtLeast(0)))
        put("role", kotlinx.serialization.json.JsonPrimitive(normalizedRole))
        put("interval", kotlinx.serialization.json.JsonPrimitive(interval.coerceAtLeast(0)))
        put("enabled", kotlinx.serialization.json.JsonPrimitive(enabled))
    }
    companion object {
        fun fromJson(obj: kotlinx.serialization.json.JsonObject): AuthorsNoteConfig? {
            val promptPrimitive = obj["prompt"] as? kotlinx.serialization.json.JsonPrimitive
            if (promptPrimitive == null && obj.keys.none { it in setOf("position", "depth", "role", "interval", "enabled") }) return null
            val prompt = promptPrimitive?.contentOrNull.orEmpty()
            val position = AuthorsNotePosition.fromWire((obj["position"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull)
                ?: AuthorsNotePosition.fromText((obj["position"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull)
                ?: AuthorsNotePosition.IN_CHAT
            val depth = ((obj["depth"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: 4).coerceAtLeast(0)
            val roleRaw = (obj["role"] as? kotlinx.serialization.json.JsonPrimitive)
            val role = when {
                roleRaw?.intOrNull != null -> when (roleRaw.intOrNull) { 0 -> "system"; 1 -> "user"; 2 -> "assistant"; else -> "system" }
                else -> roleRaw?.contentOrNull?.trim()?.lowercase()?.takeIf { it in setOf("system", "user", "assistant") } ?: "system"
            }
            val interval = ((obj["interval"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
                ?: (obj["frequency"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: 1).coerceAtLeast(0)
            val enabled = (obj["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: true
            return AuthorsNoteConfig(prompt, position, depth, role, interval, enabled)
        }
    }
}

/** Prompt post-processing modes aligned with SillyTavern prompt-post-processing. */
enum class PromptPostProcessingMode {
    NONE, MERGE, MERGE_TOOLS, SEMI_STRICT, SEMI_STRICT_TOOLS, STRICT, STRICT_TOOLS, SINGLE_USER;
    companion object {
        fun fromWire(raw: String?): PromptPostProcessingMode = when (raw?.trim()?.lowercase()) {
            "merge", "claude" -> MERGE
            "merge_tools" -> MERGE_TOOLS
            "semi", "semi_strict" -> SEMI_STRICT
            "semi_tools", "semi_strict_tools" -> SEMI_STRICT_TOOLS
            "strict" -> STRICT
            "strict_tools" -> STRICT_TOOLS
            "single", "single_user" -> SINGLE_USER
            else -> NONE
        }
    }
}

/** Model-layer projection of ItemizedPromptBreakdown for prompt preview UI/transport. */
data class PromptTokenItemView(
    val id: String,
    val name: String,
    val category: String,
    val role: String,
    val tokenCount: Int,
    val charCount: Int,
)

data class PromptTokenCategoryTotal(val category: String, val tokenCount: Int, val percentage: Double)

data class PromptItemizedSummary(
    val modelId: String,
    val tokenizerFamily: String,
    val usedExactBpe: Boolean,
    val totalTokens: Int,
    val contextLimit: Int,
    val maxResponseTokens: Int,
    val availableBudget: Int,
    val remainingTokens: Int,
    val overflowTokens: Int,
    val framingTokens: Int,
    val trimmedHistoryMessages: Int,
    val categoryTotals: List<PromptTokenCategoryTotal>,
    val items: List<PromptTokenItemView>,
) {
    fun formatSummary(): String = buildString {
        append("Model: ").append(modelId.ifBlank { "(default)" })
        append(" | Tokenizer: ").append(tokenizerFamily)
        append(" [").append(if (usedExactBpe) "Exact BPE" else "Subword").appendLine("]")
        append("Total: ").append(totalTokens).append(" / ").append(availableBudget)
        append(" tokens (context=").append(contextLimit).append(", maxResponse=").append(maxResponseTokens)
        if (overflowTokens > 0) append(", overflow=").append(overflowTokens) else append(", remaining=").append(remainingTokens)
        append(')')
        if (trimmedHistoryMessages > 0) append(" | Trimmed history: ").append(trimmedHistoryMessages)
        for (total in categoryTotals) {
            appendLine()
            append("  - ").append(total.category).append(": ").append(total.tokenCount)
            append(" (").append(String.format(java.util.Locale.US, "%.1f", total.percentage)).append("%)")
        }
    }
}

/** Keys stored inside chat metadata for conversation-scoped pipeline state. */
object ChatMetadataKeys {
    const val AUTHORS_NOTE = "stmini_authors_note"
    const val WORLD_INFO_TIMED_STATE = "stmini_world_info_timed_state"
    const val EJS_VARIABLES = "stmini_ejs_variables"
    const val GLOBAL_AUTHORS_NOTE = "stmini_authors_note_global"
}
