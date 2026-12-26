package com.stmini.core.engine.prompt

import com.stmini.core.engine.tokenizer.ItemizedPromptBreakdown
import com.stmini.core.engine.tokenizer.PromptSectionInput
import com.stmini.core.engine.tokenizer.PromptTokenCategory
import com.stmini.core.engine.tokenizer.TokenizerEngine
import com.stmini.core.model.AuthorsNoteConfig
import com.stmini.core.model.AttachmentKind
import com.stmini.core.model.LlmMessage
import com.stmini.core.model.PromptPostProcessingMode
import com.stmini.core.model.ProviderKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.util.IdentityHashMap

fun interface TokenCounter { fun count(text: String): Int }

/** Origin of a segment in the assembled prompt, for human-readable source attribution. */
enum class PromptSourceKind(val labelZh: String) {
    PRESET("预设条目"),
    WORLDBOOK("世界书条目"),
    MEMORY("记忆"),
    INJECTION("动态注入"),
    AUTHORS_NOTE("作者注释"),
    CHARACTER("角色设定"),
    PERSONA("用户人设"),
    HISTORY("对话历史"),
    SYSTEM("系统"),
    UNKNOWN("其他"),
}

data class PromptSegmentSource(
    val index: Int,
    val role: String,
    val sourceKind: PromptSourceKind,
    val sourceLabel: String,
    val detail: String = "",
    val tokens: Int = 0,
)

private fun PromptTokenCategory.toSourceKind(): PromptSourceKind = when (this) {
    PromptTokenCategory.WORLD_INFO -> PromptSourceKind.WORLDBOOK
    PromptTokenCategory.AUTHORS_NOTE -> PromptSourceKind.AUTHORS_NOTE
    PromptTokenCategory.MEMORY -> PromptSourceKind.MEMORY
    PromptTokenCategory.INJECT -> PromptSourceKind.INJECTION
    PromptTokenCategory.CHARACTER_DESCRIPTION,
    PromptTokenCategory.CHARACTER_PERSONALITY,
    PromptTokenCategory.CHARACTER_SCENARIO,
    PromptTokenCategory.EXAMPLES -> PromptSourceKind.CHARACTER
    PromptTokenCategory.PERSONA -> PromptSourceKind.PERSONA
    PromptTokenCategory.CHAT_HISTORY,
    PromptTokenCategory.POST_HISTORY -> PromptSourceKind.HISTORY
    PromptTokenCategory.SYSTEM_PROMPT -> PromptSourceKind.SYSTEM
    else -> PromptSourceKind.UNKNOWN
}

data class PromptInputs(
    val values: Map<String, String> = emptyMap(),
    val chatHistory: List<PromptMessage> = emptyList(),
    val worldInfoBefore: List<String> = emptyList(),
    val worldInfoAfter: List<String> = emptyList(),
    val dialogueExamples: List<String> = emptyList(),
    val authorNote: String = "",
    /** SillyTavern Author's Note positions 0=after scenario, 1=in-chat, 2=before scenario. */
    val authorNotePosition: Int = 1,
    val authorNoteDepth: Int = 4,
    val authorNoteRole: String = "system",
    /** Activated World Info entries placed at an exact chat depth (D=0 is after the last message). */
    val worldInfoDepth: List<PromptDepthInjection> = emptyList(),
    val worldInfoAnBefore: List<String> = emptyList(),
    val worldInfoAnAfter: List<String> = emptyList(),
    val worldInfoEmBefore: List<String> = emptyList(),
    val worldInfoEmAfter: List<String> = emptyList(),
    /** Structured three-layer Author's Note config; when set it overrides the scalar note fields above. */
    val authorNoteConfig: AuthorsNoteConfig? = null,
    /** Script-driven in-memory injections consumed from STscript /inject. */
    val promptInjections: List<PromptInjectionSpec> = emptyList(),
)
data class PromptInjectionSpec(
    val id: String,
    val content: String,
    val position: String = "after",
    val depth: Int = 4,
    val role: String = "system",
)
data class PromptEntryState(val identifier: String, val name: String, val enabled: Boolean)
data class PromptDepthInjection(val depth: Int, val role: String, val content: String)
data class AssembledPrompt(
    val messages: List<PromptMessage>,
    val systemPrompt: String,
    val tokenCount: Int,
    val trimmedHistoryMessages: Int,
    val breakdown: ItemizedPromptBreakdown? = null,
    val postProcessingMode: PromptPostProcessingMode = PromptPostProcessingMode.NONE,
    val segmentSources: List<PromptSegmentSource> = emptyList(),
) {
    fun toLlmMessages(): List<LlmMessage> = messages.map { message ->
        LlmMessage(message.role, if (message.content is JsonPrimitive && message.content.isString) message.content.content else message.content.toString(), message.name, message.attachments)
    }
}

/** Ordered assembler for SillyTavern's Chat Completion PromptManager. */
class PromptManager(
    /** Optional explicit token counter override (kept for backward compatibility & deterministic tests). */
    private val tokenCounter: TokenCounter? = null,
    /** Model-aware tokenizer used by default when no explicit [tokenCounter] is supplied. */
    private val tokenizerEngine: TokenizerEngine = TokenizerEngine(),
) {
    fun assemble(
        preset: OpenAiPreset,
        inputs: PromptInputs = PromptInputs(),
        maxContext: Int = Int.MAX_VALUE,
        maxResponse: Int = 0,
        modelId: String = "",
        providerKind: ProviderKind? = null,
        postProcessingMode: PromptPostProcessingMode = PromptPostProcessingMode.NONE,
        promptNames: PromptNames = PromptNames(),
    ): AssembledPrompt {
        val budget = (maxContext - maxResponse).coerceAtLeast(0)
        val effectiveCounter: TokenCounter = tokenCounter
            ?: tokenizerEngine.asPromptTokenCounter(modelId = modelId.takeIf { it.isNotBlank() }, providerHint = providerKind)
        val byId = preset.prompts.associateBy { it.identifier }
        val order = if (preset.promptOrder.isNotEmpty()) preset.promptOrder else preset.prompts.map { OpenAiPromptOrderEntry(it.identifier, it.enabled) }
        val ordered = order.mapNotNull { entry -> byId[entry.identifier]?.takeIf { entry.enabled } }
        val beforeSystem = mutableListOf<PromptMessage>()
        val afterSystem = mutableListOf<PromptMessage>()
        val beforeMessages = mutableListOf<PromptMessage>()
        val afterMessages = mutableListOf<PromptMessage>()
        val injections = mutableListOf<OpenAiPrompt>()
        val sectionByMessage = IdentityHashMap<PromptMessage, PromptSectionInput>()
        var afterChatHistory = false
        var chatMarkerPresent = false

        val noteConfig = inputs.authorNoteConfig
        val authorNoteText = if (noteConfig != null) noteConfig.prompt.takeIf { noteConfig.hasContent }.orEmpty() else inputs.authorNote
        val authorNotePosition = noteConfig?.position?.wireCode ?: inputs.authorNotePosition
        val authorNoteDepth = (noteConfig?.depth ?: inputs.authorNoteDepth).coerceAtLeast(0)
        val authorNoteRole = noteConfig?.normalizedRole ?: inputs.authorNoteRole
        val specialIdentifiers = setOf("newMainChat", "newChat", "groupNudge")

        fun messageText(message: PromptMessage): String = when (val content = message.content) {
            is JsonPrimitive -> content.content
            else -> content.toString()
        }
        fun noteSection(): PromptSectionInput = PromptSectionInput(
            id = "authorsNote",
            name = "Author's Note",
            category = PromptTokenCategory.AUTHORS_NOTE,
            role = authorNoteRole,
            content = authorNoteText,
            sourceType = "authors_note",
        )
        fun addSystem(body: String, extraIdentifier: String? = null, section: PromptSectionInput? = null) {
            if (body.isEmpty()) return
            val message = PromptMessage(
                "system",
                JsonPrimitive(body),
                extra = if (extraIdentifier != null) buildJsonObject { put("identifier", JsonPrimitive(extraIdentifier)) } else JsonObject(emptyMap()),
            )
            section?.let { sectionByMessage[message] = it }
            (if (afterChatHistory) afterSystem else beforeSystem) += message
        }
        fun addMessage(message: PromptMessage, section: PromptSectionInput? = null) {
            section?.let { sectionByMessage[message] = it }
            (if (afterChatHistory) afterMessages else beforeMessages) += message
        }
        fun addPositionNote(position: Int) {
            if (authorNoteText.isEmpty()) return
            if (authorNoteRole == "system") {
                if (position == 0) addSystem(authorNoteText, section = noteSection())
                else {
                    val list = if (afterChatHistory) afterSystem else beforeSystem
                    val message = PromptMessage("system", JsonPrimitive(authorNoteText))
                    sectionByMessage[message] = noteSection()
                    list.add((list.size - 1).coerceAtLeast(0), message)
                }
            } else {
                val message = PromptMessage(authorNoteRole, JsonPrimitive(authorNoteText))
                sectionByMessage[message] = noteSection()
                val list = if (afterChatHistory) afterMessages else beforeMessages
                if (position == 0) list += message else list.add((list.size - 1).coerceAtLeast(0), message)
            }
        }
        fun addLeadingNote() {
            if (authorNoteText.isEmpty()) return
            val message = PromptMessage(authorNoteRole, JsonPrimitive(authorNoteText))
            sectionByMessage[message] = noteSection()
            when {
                authorNoteRole == "system" -> beforeSystem.add(0, message)
                else -> beforeMessages.add(0, message)
            }
        }

        fun categoryFor(identifier: String): PromptTokenCategory = when (identifier) {
            "system", "main" -> PromptTokenCategory.SYSTEM_PROMPT
            "description" -> PromptTokenCategory.CHARACTER_DESCRIPTION
            "personality" -> PromptTokenCategory.CHARACTER_PERSONALITY
            "persona" -> PromptTokenCategory.PERSONA
            else -> PromptTokenCategory.fromPromptIdentifier(identifier)
        }
        fun sectionForPrompt(prompt: OpenAiPrompt, body: String, role: String): PromptSectionInput = PromptSectionInput(
            id = prompt.identifier,
            name = prompt.name,
            category = categoryFor(prompt.identifier),
            role = role,
            content = body,
            sourceType = if (prompt.marker) "marker" else "preset_prompt",
        )
        fun sectionForInjection(injection: OpenAiPrompt): PromptSectionInput {
            if (injection.identifier.startsWith("stscriptInject:")) {
                return PromptSectionInput(
                    id = injection.identifier,
                    name = "动态注入",
                    category = PromptTokenCategory.INJECT,
                    role = injection.role,
                    content = injection.content,
                    sourceType = "script_injection",
                )
            }
            val category = when {
                injection.identifier == "authorsNote" -> PromptTokenCategory.AUTHORS_NOTE
                injection.identifier.startsWith("worldInfoDepth") -> PromptTokenCategory.WORLD_INFO
                injection.identifier.startsWith("worldInfo") -> PromptTokenCategory.WORLD_INFO
                else -> categoryFor(injection.identifier)
            }
            val name = when (category) {
                PromptTokenCategory.AUTHORS_NOTE -> "Author's Note"
                PromptTokenCategory.WORLD_INFO -> "World Info"
                else -> injection.name
            }
            return PromptSectionInput(
                id = injection.identifier,
                name = name,
                category = category,
                role = injection.role,
                content = injection.content,
                sourceType = "injection",
            )
        }

        fun injectionPosition(spec: PromptInjectionSpec): String = when (spec.position.trim().lowercase()) {
            "before" -> "before"
            "chat", "in_chat", "in-chat", "inchat" -> "chat"
            "none", "hidden" -> "none"
            else -> "after"
        }
        fun injectionSection(spec: PromptInjectionSpec): PromptSectionInput = PromptSectionInput(
            id = "stscriptInject:${spec.id}",
            name = "动态注入",
            category = PromptTokenCategory.INJECT,
            role = spec.role,
            content = spec.content,
            sourceType = "script_injection",
        )
        val scriptInjections = inputs.promptInjections.filter { it.content.isNotEmpty() }
        inputs.worldInfoAnBefore.forEachIndexed { index, body ->
            addSystem(body, section = PromptSectionInput("worldInfoAnBefore:$index", "World Info", PromptTokenCategory.WORLD_INFO, "system", body, "world_info"))
        }
        inputs.worldInfoEmBefore.forEachIndexed { index, body ->
            addSystem(body, section = PromptSectionInput("worldInfoEmBefore:$index", "World Info", PromptTokenCategory.WORLD_INFO, "system", body, "world_info"))
        }
        scriptInjections.filter { injectionPosition(it) == "before" }.forEach { spec ->
            addSystem(spec.content, section = injectionSection(spec))
        }
        for (prompt in ordered) {
            if (prompt.injectionPosition == 1) {
                if (!prompt.marker && prompt.content.isNotEmpty()) injections += prompt
                continue
            }
            val body = inputs.values[prompt.identifier] ?: prompt.content
            if (!prompt.marker && body.isNotEmpty()) {
                if (prompt.systemPrompt && prompt.role == "system") {
                    addSystem(body, prompt.identifier.takeIf { it in specialIdentifiers }, sectionForPrompt(prompt, body, "system"))
                } else {
                    addMessage(PromptMessage(prompt.role, JsonPrimitive(body)), sectionForPrompt(prompt, body, prompt.role))
                }
            }
            when (prompt.identifier) {
                "worldInfoBefore" -> inputs.worldInfoBefore.forEachIndexed { index, body ->
                    addSystem(body, section = PromptSectionInput("worldInfoBefore:$index", "World Info", PromptTokenCategory.WORLD_INFO, "system", body, "world_info"))
                }
                "worldInfoAfter" -> inputs.worldInfoAfter.forEachIndexed { index, body ->
                    addSystem(body, section = PromptSectionInput("worldInfoAfter:$index", "World Info", PromptTokenCategory.WORLD_INFO, "system", body, "world_info"))
                }
                "dialogueExamples" -> inputs.dialogueExamples.forEachIndexed { index, body ->
                    if (body.isNotEmpty()) addMessage(
                        PromptMessage("system", JsonPrimitive(body)),
                        PromptSectionInput("dialogueExamples:$index", "Dialogue Examples", PromptTokenCategory.EXAMPLES, "system", body, "dialogue_examples"),
                    )
                }
                "chatHistory" -> {
                    chatMarkerPresent = true
                    afterChatHistory = true
                }
            }
            if (prompt.identifier == "scenario" && authorNoteText.isNotEmpty()) {
                if (authorNotePosition == 0) addPositionNote(0)
                if (authorNotePosition == 2) addPositionNote(2)
            }
        }
        if (authorNoteText.isNotEmpty() && authorNotePosition in 0..2 && ordered.none { it.identifier == "scenario" }) {
            if (authorNotePosition == 0) addPositionNote(0)
            else if (authorNotePosition == 2) addLeadingNote()
        }
        scriptInjections.filter { injectionPosition(it) == "after" }.forEach { spec ->
            val message = PromptMessage("system", JsonPrimitive(spec.content))
            sectionByMessage[message] = injectionSection(spec)
            beforeSystem += message
        }
        if (authorNoteText.isNotEmpty() && authorNotePosition == 1) {
            injections += OpenAiPrompt("authorsNote", "Author's Note", authorNoteRole, authorNoteText, true, false, 1, authorNoteDepth, 100, false, true, JsonObject(emptyMap()))
        }
        inputs.worldInfoDepth.forEachIndexed { index, injection ->
            injections += OpenAiPrompt("worldInfoDepth:$index", "World Info", injection.role, injection.content, true, false, 1, injection.depth, 100, false, true, JsonObject(emptyMap()))
        }
        scriptInjections.forEachIndexed { index, spec ->
            if (injectionPosition(spec) == "chat") {
                injections += OpenAiPrompt(
                    identifier = "stscriptInject:${spec.id}",
                    name = "动态注入",
                    role = spec.role,
                    content = spec.content,
                    systemPrompt = false,
                    marker = false,
                    injectionPosition = 1,
                    injectionDepth = spec.depth.coerceAtLeast(0),
                    injectionOrder = 200 + index,
                    forbidOverrides = false,
                    enabled = true,
                    raw = JsonObject(emptyMap()),
                )
            }
        }
        injections.sortWith(compareBy<OpenAiPrompt> { it.injectionDepth }.thenBy { it.injectionOrder })
        val history = inputs.chatHistory.toMutableList()
        val historyIndices = IdentityHashMap<PromptMessage, Int>()
        inputs.chatHistory.forEachIndexed { index, message -> historyIndices[message] = index }
        val grouped = injections.groupBy { it.injectionDepth.coerceAtLeast(0) }
        var inserted = 0
        for ((depth, items) in grouped.toSortedMap()) {
            val index = (history.size - depth + inserted).coerceIn(0, history.size)
            items.forEachIndexed { offset, injection ->
                val identifier = injection.identifier.takeIf { it in specialIdentifiers }
                val extra = if (identifier != null) buildJsonObject { put("identifier", JsonPrimitive(identifier)) } else JsonObject(emptyMap())
                val message = PromptMessage(injection.role, JsonPrimitive(injection.content), extra = extra)
                sectionByMessage[message] = sectionForInjection(injection)
                history.add(index + offset, message)
            }
            inserted += items.size
        }
        val pinnedText = (beforeSystem + afterSystem).joinToString("\n\n") { messageText(it) } + (beforeMessages + afterMessages).joinToString("\n") { messageText(it) }
        var keptHistory = history.toMutableList()
        fun renderedTokens(): Int = effectiveCounter.count(pinnedText + keptHistory.joinToString("\n") { it.content.toString() })
        while (keptHistory.any { it in inputs.chatHistory } && renderedTokens() > budget) {
            val oldest = keptHistory.indexOfFirst { it in inputs.chatHistory }
            if (oldest < 0) break
            keptHistory.removeAt(oldest)
        }
        val trimmedCount = inputs.chatHistory.size - keptHistory.count { it in inputs.chatHistory }
        val messages = mutableListOf<PromptMessage>()
        if (beforeSystem.isNotEmpty()) messages += beforeSystem
        messages += beforeMessages
        inputs.worldInfoAnAfter.forEachIndexed { index, body ->
            val message = PromptMessage("system", JsonPrimitive(body))
            sectionByMessage[message] = PromptSectionInput("worldInfoAnAfter:$index", "World Info", PromptTokenCategory.WORLD_INFO, "system", body, "world_info")
            messages += message
        }
        inputs.worldInfoEmAfter.forEachIndexed { index, body ->
            val message = PromptMessage("system", JsonPrimitive(body))
            sectionByMessage[message] = PromptSectionInput("worldInfoEmAfter:$index", "World Info", PromptTokenCategory.WORLD_INFO, "system", body, "world_info")
            messages += message
        }
        if (chatMarkerPresent) messages += keptHistory
        if (afterSystem.isNotEmpty()) messages += afterSystem
        messages += afterMessages
        if (!chatMarkerPresent) messages += keptHistory
        val systemText = (beforeSystem + afterSystem).joinToString("\n\n") { it.content.toString().removeSurrounding("\"") }
        val finalTokens = effectiveCounter.count(messages.joinToString("\n") { messageText(it) })

        val sections = messages.mapNotNull { message ->
            sectionByMessage[message] ?: historyIndices[message]?.let { originalIndex ->
                PromptSectionInput(
                    id = "chatHistory:$originalIndex",
                    name = message.name ?: if (message.role == "user") "User Message" else "Chat History",
                    category = PromptTokenCategory.CHAT_HISTORY,
                    role = message.role,
                    content = messageText(message),
                    sourceType = "chat_history",
                    nameField = message.name,
                    imageCount = message.attachments.count { it.kind == AttachmentKind.IMAGE },
                )
            } ?: PromptSectionInput(
                id = "message:${message.role}",
                name = message.role.replaceFirstChar { it.uppercase() } + " Message",
                category = PromptTokenCategory.OTHER,
                role = message.role,
                content = messageText(message),
                sourceType = "message",
                nameField = message.name,
            )
        }
        val breakdown = tokenizerEngine.buildBreakdown(
            sections = sections,
            modelId = modelId,
            contextLimit = maxContext,
            maxResponseTokens = maxResponse,
            providerHint = providerKind,
            trimmedHistoryMessages = trimmedCount,
        )
        val sectionTokensById = breakdown?.items?.associate { it.id to it.tokenCount }
        val segmentSources = sections.mapIndexed { index, section ->
            val kind = section.category.toSourceKind()
            val label = when (kind) {
                PromptSourceKind.WORLDBOOK, PromptSourceKind.AUTHORS_NOTE -> kind.labelZh
                else -> section.name.ifBlank { kind.labelZh }
            }
            PromptSegmentSource(
                index = index,
                role = section.role,
                sourceKind = kind,
                sourceLabel = label,
                detail = section.id,
                tokens = sectionTokensById?.get(section.id) ?: effectiveCounter.count(section.content),
            )
        }
        val finalMessages = if (postProcessingMode == PromptPostProcessingMode.NONE) messages else PromptConverters.postProcessPrompt(messages, postProcessingMode, promptNames)
        return AssembledPrompt(
            messages = finalMessages,
            systemPrompt = systemText,
            tokenCount = finalTokens,
            trimmedHistoryMessages = trimmedCount,
            breakdown = breakdown,
            postProcessingMode = postProcessingMode,
            segmentSources = segmentSources,
        )
    }

    /** Current enabled state of every preset prompt entry for the parsed prompt order. */
    fun promptEntryStates(preset: OpenAiPreset): List<PromptEntryState> {
        val order = preset.promptOrder.associateBy { it.identifier }
        return preset.prompts.map { prompt ->
            PromptEntryState(
                identifier = prompt.identifier,
                name = prompt.name,
                enabled = order[prompt.identifier]?.enabled ?: prompt.enabled,
            )
        }
    }

    /** Resolves requested identifiers/names to their enabled states, preserving prompt order. */
    fun resolvePromptEntryStates(
        preset: OpenAiPreset,
        identifiers: List<String>,
        names: List<String>,
    ): LinkedHashMap<String, Boolean> {
        val states = promptEntryStates(preset)
        val byId = states.associateBy { it.identifier }
        val byName = states.groupBy { it.name }
        val result = LinkedHashMap<String, Boolean>()
        for (identifier in identifiers) {
            byId[identifier]?.let { result[it.identifier] = it.enabled }
        }
        for (name in names) {
            byName[name].orEmpty().forEach { result[it.identifier] = it.enabled }
        }
        return result
    }

    /**
     * Applies STscript /setpromptentry semantics to a preset root JSON document.
     * Returns the updated root JSON, or null when nothing changed / no target matched.
     */
    fun updatePromptOrderDocument(
        root: JsonObject,
        characterId: String?,
        identifiers: List<String>,
        names: List<String>,
        targetState: String,
    ): JsonObject? {
        val prompts = (root["prompts"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val promptIds = prompts.mapNotNull { (it["identifier"] as? JsonPrimitive)?.contentOrNull }.toSet()
        val targets = LinkedHashSet<String>()
        for (identifier in identifiers) if (identifier in promptIds) targets += identifier
        for (name in names) {
            prompts.forEach { prompt ->
                val id = (prompt["identifier"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                val promptName = (prompt["name"] as? JsonPrimitive)?.contentOrNull ?: id
                if (promptName == name) targets += id
            }
        }
        if (targets.isEmpty()) return null

        val oldOrderArray = root["prompt_order"] as? JsonArray
        val oldOrders = oldOrderArray.orEmpty().mapNotNull { it as? JsonObject }
        var chosenIndex = if (characterId != null) {
            oldOrders.indexOfFirst { (it["character_id"] as? JsonPrimitive)?.contentOrNull == characterId }
        } else -1
        if (chosenIndex < 0) {
            chosenIndex = oldOrders.indexOfFirst {
                (it["character_id"] as? JsonPrimitive)?.contentOrNull in setOf("100001", "100000")
            }
        }
        if (chosenIndex < 0 && oldOrders.isNotEmpty()) chosenIndex = 0
        val chosen = oldOrders.getOrNull(chosenIndex)
        val chosenCharacterId = (chosen?.get("character_id") as? JsonPrimitive)?.contentOrNull ?: (characterId ?: "100001")
        val orders = ((chosen?.get("order") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }).toMutableList()
        if (orders.isEmpty()) {
            prompts.forEach { prompt ->
                val id = (prompt["identifier"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                val enabled = (prompt["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true
                orders += buildJsonObject {
                    put("identifier", JsonPrimitive(id))
                    put("enabled", JsonPrimitive(enabled))
                }
            }
        }
        val normalizedTarget = targetState.trim().lowercase()
        val promptEnabled = prompts.associate {
            val id = (it["identifier"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            id to ((it["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true)
        }
        var changed = false
        for (id in targets) {
            val index = orders.indexOfFirst { (it["identifier"] as? JsonPrimitive)?.contentOrNull == id }
            val current = if (index >= 0) {
                (orders[index]["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true
            } else {
                promptEnabled[id] ?: true
            }
            val next = when (normalizedTarget) {
                "", "toggle", "t" -> !current
                "on", "true", "1", "yes" -> true
                "off", "false", "0", "no" -> false
                else -> current
            }
            if (index >= 0) {
                if (next != current) {
                    orders[index] = JsonObject(orders[index].toMutableMap().also { it["enabled"] = JsonPrimitive(next) })
                    changed = true
                }
            } else if (next != current || normalizedTarget in setOf("on", "true", "1", "yes")) {
                orders += buildJsonObject {
                    put("identifier", JsonPrimitive(id))
                    put("enabled", JsonPrimitive(next))
                }
                changed = true
            }
        }
        if (!changed) return null
        val updatedEntry = buildJsonObject {
            chosen?.forEach { (key, value) -> if (key != "order") put(key, value) }
            put("character_id", JsonPrimitive(chosenCharacterId))
            put("order", JsonArray(orders))
        }
        val updatedOrders = oldOrders.toMutableList()
        if (chosenIndex >= 0) updatedOrders[chosenIndex] = updatedEntry else updatedOrders += updatedEntry
        return JsonObject(root.toMutableMap().also { it["prompt_order"] = JsonArray(updatedOrders) })
    }
}
