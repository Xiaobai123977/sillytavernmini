package com.stmini.core.model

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
