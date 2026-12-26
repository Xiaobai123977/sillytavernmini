package com.stmini.core.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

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

/** Standard SillyTavern + Tavern Helper event names broadcast across cards and scripts. */
object TavernEventType {
    const val GENERATION_STARTED: String = "generation_started"
    const val GENERATION_ENDED: String = "generation_ended"
    const val GENERATION_STOPPED: String = "generation_stopped"
    const val CHAT_COMPLETION_PROMPT_READY: String = "chat_completion_prompt_ready"
    const val WORLD_INFO_ACTIVATED: String = "world_info_activated"
    const val CHARACTER_MESSAGE_RENDERED: String = "character_message_rendered"
    const val USER_MESSAGE_RENDERED: String = "user_message_rendered"
    const val CHAT_CHANGED: String = "chat_id_changed"
    const val MESSAGE_SENT: String = "message_sent"
    const val MESSAGE_RECEIVED: String = "message_received"
    const val MESSAGE_UPDATED: String = "message_updated"
    const val MESSAGE_DELETED: String = "message_deleted"
    const val MESSAGE_SWIPED: String = "message_swiped"
    const val MESSAGE_SWIPE_DELETED: String = "message_swipe_deleted"
    const val VARIABLE_UPDATED: String = "variable_updated"
    const val GENERATION_AFTER_COMMANDS: String = "GENERATION_AFTER_COMMANDS"

    val ALL: List<String> = listOf(
        GENERATION_STARTED, GENERATION_ENDED, GENERATION_STOPPED, CHAT_COMPLETION_PROMPT_READY,
        WORLD_INFO_ACTIVATED, CHARACTER_MESSAGE_RENDERED, USER_MESSAGE_RENDERED, CHAT_CHANGED,
        MESSAGE_SENT, MESSAGE_RECEIVED, MESSAGE_UPDATED, MESSAGE_DELETED, MESSAGE_SWIPED,
        MESSAGE_SWIPE_DELETED, VARIABLE_UPDATED, GENERATION_AFTER_COMMANDS,
    )
    val CONSTANT_NAMES: List<Pair<String, String>> = listOf(
        "GENERATION_STARTED" to GENERATION_STARTED,
        "GENERATION_ENDED" to GENERATION_ENDED,
        "GENERATION_STOPPED" to GENERATION_STOPPED,
        "CHAT_COMPLETION_PROMPT_READY" to CHAT_COMPLETION_PROMPT_READY,
        "WORLD_INFO_ACTIVATED" to WORLD_INFO_ACTIVATED,
        "CHARACTER_MESSAGE_RENDERED" to CHARACTER_MESSAGE_RENDERED,
        "USER_MESSAGE_RENDERED" to USER_MESSAGE_RENDERED,
        "CHAT_CHANGED" to CHAT_CHANGED,
        "MESSAGE_SENT" to MESSAGE_SENT,
        "MESSAGE_RECEIVED" to MESSAGE_RECEIVED,
        "MESSAGE_UPDATED" to MESSAGE_UPDATED,
        "MESSAGE_DELETED" to MESSAGE_DELETED,
        "MESSAGE_SWIPED" to MESSAGE_SWIPED,
        "MESSAGE_SWIPE_DELETED" to MESSAGE_SWIPE_DELETED,
        "VARIABLE_UPDATED" to VARIABLE_UPDATED,
        "GENERATION_AFTER_COMMANDS" to GENERATION_AFTER_COMMANDS,
    )
    val ALL_SET: Set<String> = freezeSet(ALL.toSet())

    /** Ordered constant-name to wire-value map matching SillyTavern's `tavern_events` object. */
    fun asMap(): Map<String, String> = freezeMap(linkedMapOf<String, String>().apply { CONSTANT_NAMES.forEach { (name, value) -> put(name, value) } })
}

/** A chat-scoped event crossing the ChatFacade -> runtime broadcast boundary. */
class TavernEvent private constructor(
    val type: String,
    val chatId: ChatId?,
    val payload: Map<String, String>,
    val eventId: String?,
) {
    fun withEventId(value: String?): TavernEvent = TavernEvent(type, chatId, payload, value?.takeIf(String::isNotBlank))
    fun withPayload(extra: Map<String, String>): TavernEvent = TavernEvent(type, chatId, freezeMap(LinkedHashMap(payload).apply { putAll(extra) }), eventId)
    override fun toString(): String = "TavernEvent(type=$type, chatId=${chatId?.value}, keys=${payload.keys})"

    companion object {
        fun of(type: String, chatId: ChatId? = null, payload: Map<String, String> = emptyMap(), eventId: String? = null): TavernEvent {
            require(type.isNotBlank()) { "Event type cannot be blank" }
            return TavernEvent(type, chatId, freezeMap(LinkedHashMap(payload)), eventId?.takeIf(String::isNotBlank))
        }
    }
}

data class TavernContextMessage(
    val name: String,
    val isUser: Boolean,
    val isSystem: Boolean,
    val message: String,
    val swipeId: Int = 0,
    val swipeCount: Int = 1,
    val sendDateEpochMs: Long = 0L,
    val messageId: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("is_user", isUser)
        put("is_system", isSystem)
        put("mes", message)
        put("swipe_id", swipeId)
        put("swipes_count", swipeCount)
        put("send_date", sendDateEpochMs)
        if (messageId != null) put("message_id", messageId)
    }
}

/** Realtime snapshot exposed to `SillyTavern.getContext()` / `TavernHelper.getContext()`. */
class TavernContextSnapshot private constructor(
    val chatId: String?,
    val characterId: String?,
    val name1: String,
    val name2: String,
    val chat: List<TavernContextMessage>,
    val chatCount: Int,
    val groupId: String?,
    val model: String,
    val eventTypes: Map<String, String>,
    val variables: RawJsonDocument,
    val extra: Map<String, JsonElement>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("chatId", chatId?.let { JsonPrimitive(it) } ?: JsonNull)
        put("characterId", characterId?.let { JsonPrimitive(it) } ?: JsonNull)
        put("name1", name1)
        put("name2", name2)
        put("chat", JsonArray(chat.map { it.toJson() }))
        put("chatCount", chatCount)
        put("groupId", groupId?.let { JsonPrimitive(it) } ?: JsonNull)
        put("model", model)
        put("eventTypes", buildJsonObject { eventTypes.forEach { (key, value) -> put(key, value) } })
        put("variables", variables.root)
        extra.forEach { (key, value) -> put(key, value) }
    }

    fun toRawDocument(): RawJsonDocument = RawJsonDocument.fromJsonObject(toJson())

    companion object {
        fun of(
            chatId: String? = null,
            characterId: String? = null,
            name1: String = "You",
            name2: String = "",
            chat: List<TavernContextMessage> = emptyList(),
            chatCount: Int = chat.size,
            groupId: String? = null,
            model: String = "",
            eventTypes: Map<String, String> = TavernEventType.asMap(),
            variables: RawJsonDocument = RawJsonDocument.empty(),
            extra: Map<String, JsonElement> = emptyMap(),
        ): TavernContextSnapshot = TavernContextSnapshot(
            chatId, characterId, name1, name2, freezeList(chat), chatCount, groupId, model,
            freezeMap(LinkedHashMap(eventTypes)), variables, freezeMap(LinkedHashMap(extra)),
        )
    }
}

/** Pure-JVM snapshot assembler shared by the facade and the WebView runtime. */
object TavernContextAssembler {
    fun assemble(
        snapshot: ChatSessionSnapshot,
        character: CharacterDetail? = null,
        userName: String = "You",
        model: String = "",
        variables: RawJsonDocument = RawJsonDocument.empty(),
        maxChatMessages: Int = 512,
        extra: Map<String, JsonElement> = emptyMap(),
    ): TavernContextSnapshot {
        val limit = maxChatMessages.coerceAtLeast(0)
        val selected = if (snapshot.messages.size <= limit) snapshot.messages else snapshot.messages.takeLast(limit)
        val charName = character?.summary?.name
            ?: snapshot.messages.lastOrNull { it.role.equals("assistant", true) }?.speakerName.orEmpty()
        val chat = selected.map { message ->
            TavernContextMessage(
                name = message.speakerName.ifBlank { if (message.role.equals("user", true)) userName else charName },
                isUser = message.role.equals("user", true),
                isSystem = message.isSystem || message.role.equals("system", true),
                message = message.text,
                swipeId = message.activeSwipeIndex,
                swipeCount = message.swipes.size.coerceAtLeast(1),
                sendDateEpochMs = message.createdAtEpochMs,
                messageId = message.id.value,
            )
        }
        return TavernContextSnapshot.of(
            chatId = snapshot.summary.id.value,
            characterId = snapshot.summary.characterId?.value ?: character?.summary?.id?.value,
            name1 = userName,
            name2 = charName,
            chat = chat,
            chatCount = snapshot.messages.size,
            groupId = snapshot.summary.groupId?.value,
            model = model,
            eventTypes = TavernEventType.asMap(),
            variables = variables,
            extra = extra,
        )
    }
}

/** Key for persisted variable JSON Schema rules. Owner id scopes per preset/character/chat; null is the kind-level rule. */
data class VariableSchemaKey(val kind: VariableScopeKind, val ownerId: String? = null) {
    init {
        require(kind in SUPPORTED_KINDS) { "Variable schemas support global/preset/character/chat/message scopes" }
    }

    fun storageKey(): String = buildString {
        append(kind.name.lowercase())
        ownerId?.takeIf(String::isNotBlank)?.let { append(':').append(it) }
    }

    fun fallback(): VariableSchemaKey = VariableSchemaKey(kind)

    companion object {
        val SUPPORTED_KINDS: Set<VariableScopeKind> = freezeSet(setOf(
            VariableScopeKind.GLOBAL, VariableScopeKind.PRESET, VariableScopeKind.CHARACTER,
            VariableScopeKind.CHAT, VariableScopeKind.MESSAGE,
        ))

        fun of(scopeKey: ScopeKey): VariableSchemaKey? = when (scopeKey.kind) {
            VariableScopeKind.GLOBAL -> VariableSchemaKey(VariableScopeKind.GLOBAL)
            VariableScopeKind.PRESET -> VariableSchemaKey(VariableScopeKind.PRESET, scopeKey.presetId?.value)
            VariableScopeKind.CHARACTER -> VariableSchemaKey(VariableScopeKind.CHARACTER, scopeKey.characterId?.value)
            VariableScopeKind.CHAT -> VariableSchemaKey(VariableScopeKind.CHAT, scopeKey.chatId?.value)
            VariableScopeKind.MESSAGE -> VariableSchemaKey(VariableScopeKind.MESSAGE, scopeKey.chatId?.value)
            else -> null
        }
    }
}

data class VariableSchemaRecord(val key: VariableSchemaKey, val schema: RawJsonDocument, val revision: Long)
data class VariableSchemaIssue(val path: String, val code: String, val message: String)
data class VariableSchemaValidation(
    val valid: Boolean,
    val data: RawJsonDocument,
    val issues: List<VariableSchemaIssue>,
) {
    fun toDomainError(): DomainError.Validation = DomainError.Validation(
        "variable_schema_violation",
        issues.joinToString("; ") { "${it.path}: ${it.message}" }.ifBlank { "Variable data does not match schema" },
    )
}

/** Small dependency-free JSON Schema subset: type/required/properties/default/items/enum/const/range/length/pattern. */
object VariableSchemaValidator {
    private const val MAX_DEPTH = 64

    fun validate(data: RawJsonDocument, schema: RawJsonDocument, fillDefaults: Boolean = true): VariableSchemaValidation {
        val rootSchema = schema.root as? JsonObject
            ?: return VariableSchemaValidation(false, data, listOf(VariableSchemaIssue("$", "invalid_schema", "Variable schema must be a JSON object")))
        val nextRoot = if (fillDefaults) applyDefaults(data.root, rootSchema, "$", 0) else data.root
        val issues = mutableListOf<VariableSchemaIssue>()
        validateNode(nextRoot, rootSchema, "$", issues, 0)
        return VariableSchemaValidation(issues.isEmpty(), RawJsonDocument.of(nextRoot), freezeList(issues))
    }

    private fun applyDefaults(value: JsonElement, schema: JsonObject, path: String, depth: Int): JsonElement {
        if (depth > MAX_DEPTH) return value
        if (value !is JsonObject) return value
        val properties = schema["properties"] as? JsonObject ?: emptyMap()
        val result = LinkedHashMap<String, JsonElement>(value)
        properties.forEach { (name, raw) ->
            val propSchema = raw as? JsonObject ?: return@forEach
            val childPath = appendPath(path, name)
            val existing = result[name]
            if (existing == null) {
                propSchema["default"]?.let { result[name] = it }
            } else {
                result[name] = applyDefaults(existing, propSchema, childPath, depth + 1)
            }
        }
        return JsonObject(result)
    }

    private fun validateNode(value: JsonElement, schema: JsonObject, path: String, issues: MutableList<VariableSchemaIssue>, depth: Int) {
        if (depth > MAX_DEPTH) {
            issues += VariableSchemaIssue(path, "schema_depth_exceeded", "Schema validation depth exceeds ${MAX_DEPTH}")
            return
        }
        validateType(value, schema, path, issues)
        (schema["enum"] as? JsonArray)?.let { allowed ->
            if (allowed.none { it == value }) issues += VariableSchemaIssue(path, "enum_mismatch", "Value is not one of the allowed enum values")
        }
        schema["const"]?.let { expected ->
            if (expected != value) issues += VariableSchemaIssue(path, "const_mismatch", "Value does not match the declared const")
        }
        when (value) {
            is JsonObject -> validateObject(value, schema, path, issues, depth)
            is JsonArray -> validateArray(value, schema, path, issues, depth)
            is JsonPrimitive -> validatePrimitive(value, schema, path, issues)
            JsonNull -> Unit
        }
    }

    private fun validateType(value: JsonElement, schema: JsonObject, path: String, issues: MutableList<VariableSchemaIssue>) {
        val rawType = schema["type"] ?: return
        val expected = when (rawType) {
            is JsonPrimitive -> listOfNotNull(rawType.contentOrNull)
            is JsonArray -> rawType.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> emptyList()
        }
        if (expected.isEmpty()) return
        val actual = when (value) {
            is JsonObject -> "object"
            is JsonArray -> "array"
            is JsonNull -> "null"
            is JsonPrimitive -> when {
                value.isString -> "string"
                value.booleanOrNull != null -> "boolean"
                value.longOrNull != null -> "integer"
                value.doubleOrNull != null -> "number"
                else -> "string"
            }
        }
        val matches = expected.any { candidate ->
            candidate == actual || (candidate == "number" && actual == "integer") ||
                (candidate == "integer" && actual == "number" && (value as? JsonPrimitive)?.doubleOrNull?.let { it % 1.0 == 0.0 } == true)
        }
        if (!matches) issues += VariableSchemaIssue(path, "type_mismatch", "Expected ${expected.joinToString("|")} but found $actual")
    }

    private fun validateObject(value: JsonObject, schema: JsonObject, path: String, issues: MutableList<VariableSchemaIssue>, depth: Int) {
        (schema["required"] as? JsonArray)?.forEach { element ->
            val name = (element as? JsonPrimitive)?.contentOrNull ?: return@forEach
            if (!value.containsKey(name)) issues += VariableSchemaIssue(appendPath(path, name), "required_missing", "Required property '$name' is missing")
        }
        val properties = schema["properties"] as? JsonObject
        properties?.forEach { (name, raw) ->
            val child = value[name] ?: return@forEach
            val propSchema = raw as? JsonObject ?: return@forEach
            validateNode(child, propSchema, appendPath(path, name), issues, depth + 1)
        }
        val additional = schema["additionalProperties"]
        when {
            additional is JsonPrimitive && additional.booleanOrNull == false -> {
                val known = properties?.keys.orEmpty()
                value.keys.filterNot { it in known }.forEach { name ->
                    issues += VariableSchemaIssue(appendPath(path, name), "additional_property", "Property '$name' is not allowed by the schema")
                }
            }
            additional is JsonObject -> {
                val known = properties?.keys.orEmpty()
                value.forEach { (name, child) ->
                    if (name !in known) validateNode(child, additional, appendPath(path, name), issues, depth + 1)
                }
            }
        }
    }

    private fun validateArray(value: JsonArray, schema: JsonObject, path: String, issues: MutableList<VariableSchemaIssue>, depth: Int) {
        (schema["minItems"] as? JsonPrimitive)?.intOrNull?.let { min ->
            if (value.size < min) issues += VariableSchemaIssue(path, "min_items", "Array requires at least $min items")
        }
        (schema["maxItems"] as? JsonPrimitive)?.intOrNull?.let { max ->
            if (value.size > max) issues += VariableSchemaIssue(path, "max_items", "Array allows at most $max items")
        }
        val itemSchema = schema["items"] as? JsonObject ?: return
        value.forEachIndexed { index, item -> validateNode(item, itemSchema, "$path[$index]", issues, depth + 1) }
    }

    private fun validatePrimitive(value: JsonPrimitive, schema: JsonObject, path: String, issues: MutableList<VariableSchemaIssue>) {
        if (value.isString) {
            val text = value.content
            (schema["minLength"] as? JsonPrimitive)?.intOrNull?.let { min ->
                if (text.length < min) issues += VariableSchemaIssue(path, "min_length", "String length must be at least $min")
            }
            (schema["maxLength"] as? JsonPrimitive)?.intOrNull?.let { max ->
                if (text.length > max) issues += VariableSchemaIssue(path, "max_length", "String length must be at most $max")
            }
            (schema["pattern"] as? JsonPrimitive)?.contentOrNull?.let { pattern ->
                val matched = try { Regex(pattern).containsMatchIn(text) } catch (_: Exception) { true }
                if (!matched) issues += VariableSchemaIssue(path, "pattern_mismatch", "String does not match pattern $pattern")
            }
            return
        }
        val number = value.doubleOrNull ?: return
        (schema["minimum"] as? JsonPrimitive)?.doubleOrNull?.let { min ->
            if (number < min) issues += VariableSchemaIssue(path, "minimum", "Number must be >= $min")
        }
        (schema["maximum"] as? JsonPrimitive)?.doubleOrNull?.let { max ->
            if (number > max) issues += VariableSchemaIssue(path, "maximum", "Number must be <= $max")
        }
    }

    private fun appendPath(path: String, key: String): String = if (path == "$") "$.$key" else "$path.$key"
}

/** Request passed through the pre-LLM interceptor chain. */
data class GenerationInterceptorRequest(
    val chatId: ChatId,
    val sessionKey: String,
    val generationId: String? = null,
    val messages: List<LlmMessage>,
    val sampling: SamplingConfig = SamplingConfig.of(),
    val modelId: String = "",
    val characterId: CharacterId? = null,
    val metadata: Map<String, String> = emptyMap(),
)

/** Result of one interceptor: rewrite messages/sampling or abort before any provider call. */
data class GenerationInterceptorResult(
    val messages: List<LlmMessage>,
    val sampling: SamplingConfig,
    val abort: Boolean = false,
    val abortReason: String? = null,
) {
    companion object {
        fun proceed(
            request: GenerationInterceptorRequest,
            messages: List<LlmMessage> = request.messages,
            sampling: SamplingConfig = request.sampling,
        ): GenerationInterceptorResult = GenerationInterceptorResult(messages, sampling)

        fun abort(request: GenerationInterceptorRequest, reason: String = "Generation aborted by interceptor"): GenerationInterceptorResult =
            GenerationInterceptorResult(request.messages, request.sampling, abort = true, abortReason = reason.ifBlank { "Generation aborted by interceptor" })
    }
}

fun interface GenerationInterceptor {
    suspend fun intercept(request: GenerationInterceptorRequest): GenerationInterceptorResult

    companion object {
        fun of(block: suspend (GenerationInterceptorRequest) -> GenerationInterceptorResult): GenerationInterceptor =
            GenerationInterceptor { request -> block(request) }
    }
}

data class GenerationInterceptorFailure(val interceptorId: String, val code: String, val message: String)

data class GenerationInterceptorOutcome(
    val request: GenerationInterceptorRequest,
    val aborted: Boolean = false,
    val abortReason: String? = null,
    val executed: Int = 0,
    val failures: List<GenerationInterceptorFailure> = emptyList(),
)

/**
 * Ordered, thread-safe interceptor chain with per-interceptor timeout, total chain cap and
 * single-interceptor exception isolation so one faulty extension cannot break generation.
 */
class GenerationInterceptorRegistry {
    private data class Entry(val id: String, val order: Int, val sequence: Long, val interceptor: GenerationInterceptor)
    private val lock = Any()
    private val entries = mutableListOf<Entry>()
    private var nextId = 0L
    private var nextSequence = 0L

    fun register(interceptor: GenerationInterceptor, order: Int = 0, id: String? = null): AutoCloseable {
        val entry = synchronized(lock) {
            val entryId = id?.takeIf(String::isNotBlank) ?: "interceptor-${++nextId}"
            Entry(entryId, order, ++nextSequence, interceptor).also { entries += it }
        }
        return AutoCloseable { synchronized(lock) { entries.remove(entry) } }
    }

    fun register(name: String, order: Int = 0, interceptor: GenerationInterceptor): AutoCloseable = register(interceptor, order, name)

    fun register(name: String, order: Int = 0, block: suspend (GenerationInterceptorRequest) -> GenerationInterceptorResult): AutoCloseable =
        register(GenerationInterceptor.of(block), order, name)

    fun clear() = synchronized(lock) { entries.clear() }

    fun size(): Int = synchronized(lock) { entries.size }

    fun ids(): List<String> = synchronized(lock) { sortedLocked().map { it.id } }

    suspend fun run(
        request: GenerationInterceptorRequest,
        maxChainLength: Int = 64,
        timeoutMs: Long = 5_000L,
    ): GenerationInterceptorOutcome {
        val limit = maxChainLength.coerceIn(1, 256)
        val timeout = timeoutMs.coerceIn(1L, 60_000L)
        val snapshot = synchronized(lock) { sortedLocked() }
        val failures = mutableListOf<GenerationInterceptorFailure>()
        if (snapshot.size > limit) {
            failures += GenerationInterceptorFailure("chain", "chain_limit_exceeded", "Only the first $limit of ${snapshot.size} interceptors were executed")
        }
        var current = request
        var executed = 0
        for (entry in snapshot.take(limit)) {
            val outcome = try {
                withTimeoutOrNull(timeout) { entry.interceptor.intercept(current) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failures += GenerationInterceptorFailure(entry.id, "interceptor_failed", failure.message ?: failure::class.simpleName ?: "Interceptor failed")
                continue
            }
            if (outcome == null) {
                failures += GenerationInterceptorFailure(entry.id, "interceptor_timeout", "Interceptor exceeded ${timeout}ms")
                continue
            }
            executed++
            current = current.copy(messages = outcome.messages.toList(), sampling = outcome.sampling)
            if (outcome.abort) {
                val reason = outcome.abortReason?.takeIf(String::isNotBlank) ?: "Generation aborted by ${entry.id}"
                return GenerationInterceptorOutcome(current, aborted = true, abortReason = reason, executed = executed, failures = freezeList(failures))
            }
        }
        return GenerationInterceptorOutcome(current, aborted = false, abortReason = null, executed = executed, failures = freezeList(failures))
    }

    private fun sortedLocked(): List<Entry> = entries.sortedWith(compareBy<Entry> { it.order }.thenBy { it.sequence }.thenBy { it.id })
}

/** Emitted after a swipe is deleted so variable/MVU indexes can drop the slot and shift the rest. */
data class SwipeDeletion(
    val chatId: ChatId,
    val messageId: MessageId,
    val swipeIndex: Int,
    val previousSwipeCount: Int,
    val remainingSwipeCount: Int,
    val activeSwipeIndex: Int,
)

