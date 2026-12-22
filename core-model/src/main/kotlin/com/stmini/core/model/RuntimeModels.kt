package com.stmini.core.model

/** The seven variable stores exposed by the upstream script runtime. */
enum class VariableScopeKind { GLOBAL, PRESET, CHARACTER, CHAT, MESSAGE, SCRIPT, EXTENSION }

class ScopeKey private constructor(
    val kind: VariableScopeKind,
    val chatId: ChatId?,
    val messageId: MessageId?,
    val swipeId: String?,
    val characterId: CharacterId?,
    val presetId: PresetId?,
    val scriptId: String?,
    val extensionId: String?,
    val scopeId: String?,
) {
    companion object {
        fun of(kind: VariableScopeKind, chatId: ChatId? = null, messageId: MessageId? = null, swipeId: String? = null, scriptId: String? = null, extensionId: String? = null, scopeId: String? = null, characterId: CharacterId? = null, presetId: PresetId? = null): ScopeKey {
            require((kind == VariableScopeKind.MESSAGE) == (chatId != null && messageId != null && swipeId != null)) { "MESSAGE scope requires chatId, messageId, and swipeId" }
            require((kind == VariableScopeKind.CHAT || kind == VariableScopeKind.MESSAGE) == (chatId != null)) { "CHAT and MESSAGE scopes require chatId" }
            require((kind == VariableScopeKind.SCRIPT) == (scriptId != null)) { "SCRIPT scope requires scriptId" }
            require((kind == VariableScopeKind.EXTENSION) == (extensionId != null)) { "EXTENSION scope requires extensionId" }
            require((kind == VariableScopeKind.CHARACTER) == (characterId != null)) { "CHARACTER scope requires characterId" }
            require((kind == VariableScopeKind.PRESET) == (presetId != null)) { "PRESET scope requires presetId" }
            require(kind == VariableScopeKind.CHAT || kind == VariableScopeKind.MESSAGE || chatId == null) { "chatId is only valid for chat/message scopes" }
            require(kind == VariableScopeKind.CHARACTER || characterId == null)
            require(kind == VariableScopeKind.PRESET || presetId == null)
            require(kind == VariableScopeKind.GLOBAL || scopeId == null) { "scopeId is only valid for GLOBAL" }
            val normalizedScopeId = if (kind == VariableScopeKind.GLOBAL) "global" else scopeId
            return ScopeKey(kind, chatId, messageId, swipeId, characterId, presetId, scriptId, extensionId, normalizedScopeId)
        }
    }

    override fun equals(other: Any?): Boolean = other is ScopeKey && kind == other.kind && chatId == other.chatId && messageId == other.messageId && swipeId == other.swipeId && characterId == other.characterId && presetId == other.presetId && scriptId == other.scriptId && extensionId == other.extensionId && scopeId == other.scopeId
    override fun hashCode(): Int = listOf(kind, chatId, messageId, swipeId, characterId, presetId, scriptId, extensionId, scopeId).hashCode()
    override fun toString(): String = "ScopeKey(kind=$kind, scopeId=${scopeId ?: extensionId ?: scriptId ?: chatId?.value})"
}

sealed interface MessageIndexTarget {
    data object LatestNonSystem : MessageIndexTarget
    data class NumericIndex(val index: Int) : MessageIndexTarget
}

data class VariableSnapshot(val scopeKey: ScopeKey, val scopeEpoch: Long, val revision: Long, val data: RawJsonDocument)
data class ExtensionDocumentSnapshot(val document: RawJsonDocument?, val scopeEpoch: Long, val revision: Long)

sealed interface VariableCommitResult {
    data class Committed(val snapshot: VariableSnapshot) : VariableCommitResult
    data class Conflict(val current: VariableSnapshot) : VariableCommitResult
    data class ExpiredEpoch(val currentEpoch: Long) : VariableCommitResult
}

enum class CapabilityLevel { L0, L1, L2, L3 }
class CapabilityManifest private constructor(
    val level: CapabilityLevel,
    val capabilities: Set<String>,
    val unsupportedCapabilities: Set<String>,
    val detectedFormats: Map<String, String>,
    val externalUrls: List<String>,
) {
    companion object {
        fun of(level: CapabilityLevel, capabilities: Set<String> = emptySet(), unsupportedCapabilities: Set<String> = emptySet(), detectedFormats: Map<String, String> = emptyMap(), externalUrls: List<String> = emptyList()) =
            CapabilityManifest(level, freezeSet(capabilities), freezeSet(unsupportedCapabilities), freezeMap(detectedFormats), freezeList(externalUrls))
        fun detect(raw: RawJsonDocument): CapabilityManifest {
            val text = raw.root.toString()
            val capabilities = linkedSetOf<String>()
            val formats = linkedMapOf<String, String>()
            val urls = Regex("https?://[^\\\"\\s]+", RegexOption.IGNORE_CASE).findAll(text).map { it.value }.toList()
            val root = raw.root as? kotlinx.serialization.json.JsonObject
            val data = root?.get("data") as? kotlinx.serialization.json.JsonObject ?: root
            val extensions = data?.get("extensions") as? kotlinx.serialization.json.JsonObject
            val knownNamespaces = listOf("tavern_helper", "th_scripts", "LittleWhiteBox", "lwb-state3", "LittleWhiteBox_state2", "regex_scripts", "world", "varevent", "mvu")
            knownNamespaces.forEach { name -> if (extensions?.containsKey(name) == true) capabilities += name }
            fun detectLegacyScriptFormat(element: kotlinx.serialization.json.JsonElement): String = when (element) {
                is kotlinx.serialization.json.JsonPrimitive -> if (element.isString) "string" else "scalar"
                is kotlinx.serialization.json.JsonObject -> "object"
                is kotlinx.serialization.json.JsonArray -> {
                    val kinds = element.map { item -> when (item) {
                        is kotlinx.serialization.json.JsonPrimitive -> if (item.isString) "string" else "scalar"
                        is kotlinx.serialization.json.JsonObject -> "object"
                        is kotlinx.serialization.json.JsonArray -> "array"
                    } }.toSet()
                    if (kinds.isEmpty()) "array_empty" else if (kinds.size > 1) "array_mixed" else "array_${kinds.single()}"
                }
            }
            extensions?.get("th_scripts")?.let { formats["th_scripts"] = detectLegacyScriptFormat(it) }
            if (Regex("<\\s*(html|script|iframe)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) capabilities += "html_script"
            if (urls.isNotEmpty()) capabilities += "external_urls"
            val level = when {
                capabilities.isEmpty() -> CapabilityLevel.L0
                capabilities.any { it in setOf("mvu", "world", "LittleWhiteBox", "lwb-state3", "LittleWhiteBox_state2") } -> CapabilityLevel.L3
                capabilities.any { it in setOf("html_script", "th_scripts", "tavern_helper") } -> CapabilityLevel.L2
                else -> CapabilityLevel.L1
            }
            return of(level, capabilities, emptySet(), formats, urls)
        }
    }
}

data class CapabilityUnsupportedError(val capability: String, override val message: String = "Unsupported capability: $capability") : DomainError {
    override val code: String = "capability_unsupported"
}

enum class ChatMessageRefreshMode { NONE, AFFECTED, ALL }
class ChatMessagePatch private constructor(
    val messageId: MessageId,
    val text: String?,
    val swipes: List<String>?,
    val swipeId: Int?,
    val swipesData: List<RawJsonDocument>?,
    val swipesInfo: List<RawJsonDocument>?,
    val isHidden: Boolean?,
    val extra: RawJsonDocument?,
    val refreshMode: ChatMessageRefreshMode,
    val overrideDuplicates: Boolean,
) {
    /** Incoming duplicate values win by default. With overrideDuplicates=false, the existing patch wins. */
    fun mergeDuplicate(incoming: ChatMessagePatch): ChatMessagePatch {
        require(messageId == incoming.messageId)
        fun <T> choose(current: T?, next: T?): T? = if (incoming.overrideDuplicates) next ?: current else current ?: next
        val refresh = if (incoming.overrideDuplicates) incoming.refreshMode else refreshMode
        return of(messageId, choose(text, incoming.text), choose(swipes, incoming.swipes), choose(swipeId, incoming.swipeId), choose(swipesData, incoming.swipesData), choose(swipesInfo, incoming.swipesInfo), choose(isHidden, incoming.isHidden), choose(extra, incoming.extra), refresh, incoming.overrideDuplicates)
    }
    /** Nullable patch properties mean unchanged when null. Explicit clearing uses OptionalField at facade boundaries. */
    companion object {
        fun of(messageId: MessageId, text: String? = null, swipes: List<String>? = null, swipeId: Int? = null, swipesData: List<RawJsonDocument>? = null, swipesInfo: List<RawJsonDocument>? = null, isHidden: Boolean? = null, extra: RawJsonDocument? = null, refreshMode: ChatMessageRefreshMode = ChatMessageRefreshMode.AFFECTED, overrideDuplicates: Boolean = true) =
            ChatMessagePatch(messageId, text, swipes?.let(::freezeList), swipeId, swipesData?.let(::freezeList), swipesInfo?.let(::freezeList), isHidden, extra, refreshMode, overrideDuplicates)
    }
}

/** Resolves negative indices against the full stored chat array, including system messages. */
fun MessageIndexTarget.resolveIndex(messages: List<ChatMessage>): Int? = when (this) {
    MessageIndexTarget.LatestNonSystem -> messages.indexOfLast { !it.isSystem }.takeIf { it >= 0 }
    is MessageIndexTarget.NumericIndex -> (if (index < 0) messages.size + index else index).takeIf { it in messages.indices }
}

/** Legacy count-only resolver retained for source compatibility. */
@Deprecated("Use resolveIndex(messages: List<ChatMessage>) instead")
fun MessageIndexTarget.resolveIndex(messageCount: Int): Int? = when (this) {
    MessageIndexTarget.LatestNonSystem -> null
    is MessageIndexTarget.NumericIndex -> if (index < 0) messageCount + index else index
}
