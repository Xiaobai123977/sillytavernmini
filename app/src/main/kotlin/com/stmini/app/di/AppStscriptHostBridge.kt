package com.stmini.app.di

import com.stmini.core.engine.facade.ChatFacadeImpl
import com.stmini.core.engine.prompt.OpenAiPresetParser
import com.stmini.core.engine.prompt.PromptManager
import com.stmini.core.engine.stscript.StscriptButtonLabel
import com.stmini.core.engine.stscript.StscriptButtonsRequest
import com.stmini.core.engine.stscript.StscriptClosure
import com.stmini.core.engine.stscript.StscriptHostBridge
import com.stmini.core.engine.stscript.StscriptInjectionPosition
import com.stmini.core.engine.stscript.StscriptInputRequest
import com.stmini.core.engine.stscript.StscriptPopupRequest
import com.stmini.core.engine.stscript.StscriptPopupResult
import com.stmini.core.engine.stscript.StscriptPromptInjection
import com.stmini.core.engine.stscript.StscriptPromptInjectionStore
import com.stmini.core.engine.stscript.StscriptUiBroker
import com.stmini.core.engine.tokenizer.TokenizerEngine
import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private object RunDepthKey : CoroutineContext.Key<RunDepthElement>
private data class RunDepthElement(val depth: Int) : AbstractCoroutineContextElement(RunDepthKey)

/** Routes host-dependent STscript commands through application facades. */
class AppStscriptHostBridge(
    private val chat: ChatFacade,
    private val characters: CharacterFacade,
    private val resources: ResourceFacade,
    private val groups: GroupFacade,
    private val extensions: ExtensionFacade,
    private val executorAbort: (() -> Unit)? = null,
    private val injections: StscriptPromptInjectionStore = StscriptPromptInjectionStore.shared,
    private val ui: StscriptUiBroker = StscriptUiBroker.shared,
    private val tokenizer: TokenizerEngine = TokenizerEngine(),
    private val promptManager: PromptManager = PromptManager(),
) : StscriptHostBridge {
    private val rerollSeeds = ConcurrentHashMap<String, Int>()

    override suspend fun execute(commandName: String, context: ScriptCommandContext): DomainResult<ScriptExecutionResult> =
        execute(commandName, context, emptyMap(), emptyMap(), null)

    override suspend fun execute(
        commandName: String,
        context: ScriptCommandContext,
        namedArguments: Map<String, String>,
        closures: Map<String, StscriptClosure>,
        caller: com.stmini.core.engine.stscript.StscriptExecutor?,
    ): DomainResult<ScriptExecutionResult> = executeRich(commandName, context, namedArguments, closures, caller)

    private suspend fun executeRich(
        commandName: String,
        context: ScriptCommandContext,
        named: Map<String, String>,
        closures: Map<String, StscriptClosure>,
        caller: com.stmini.core.engine.stscript.StscriptExecutor?,
    ): DomainResult<ScriptExecutionResult> {
        val name = commandName.removePrefix("/").lowercase()
        val args = context.arguments
        val activeChat = chat.activeSession.value?.summary?.id
        val concrete = chat as? ChatFacadeImpl
        val result: DomainResult<ScriptExecutionResult> = when (name) {
            "abort", "stop" -> {
                if (activeChat != null) chat.cancelGeneration(activeChat)
                executorAbort?.invoke()
                ok("", stop = true)
            }
            "send" -> {
                val id = activeChat ?: return unsupported(name)
                val text = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                when (val sent = chat.sendUserMessage(id, text, "stscript-${System.nanoTime()}")) {
                    is DomainResult.Err -> sent
                    is DomainResult.Ok -> ok(sent.value.value, RawJsonDocument.fromJsonString("{\"messageId\":${JsonPrimitive(sent.value.value)}}"))
                }
            }
            "sys" -> {
                val text = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (activeChat != null && concrete != null && text.isNotBlank()) {
                    val narrator = when (val read = concrete.getNarratorName(activeChat)) {
                        is DomainResult.Ok -> read.value.ifBlank { "System" }
                        is DomainResult.Err -> "System"
                    }
                    when (val appended = concrete.appendChatMessage(activeChat, "system", narrator, text)) {
                        is DomainResult.Err -> appended
                        is DomainResult.Ok -> ok(text)
                    }
                } else ok(text)
            }
            "sysname" -> {
                if (activeChat == null || concrete == null) {
                    validation("chat_unavailable", "/sysname requires an active chat")
                } else {
                    val value = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                    if (value.isBlank()) {
                        when (val read = concrete.getNarratorName(activeChat)) {
                            is DomainResult.Err -> read
                            is DomainResult.Ok -> ok(read.value)
                        }
                    } else {
                        when (val saved = concrete.setNarratorName(activeChat, value)) {
                            is DomainResult.Err -> saved
                            is DomainResult.Ok -> ok(saved.value)
                        }
                    }
                }
            }
            "comment" -> {
                val text = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (activeChat == null || concrete == null) validation("chat_unavailable", "/comment requires an active chat")
                else if (text.isBlank()) validation("empty_comment", "/comment requires text")
                else when (val appended = concrete.appendChatMessage(activeChat, "system", "Comment", text, isSystem = true, insertAt = intNamed(named, "at"))) {
                    is DomainResult.Err -> appended
                    is DomainResult.Ok -> ok(appended.value.value)
                }
            }
            "instruct-state" -> ok(resources.activePresetId.value?.value.orEmpty())
            "instruct-on" -> {
                val selected = args.firstOrNull()?.let(::PresetId) ?: resources.presets.value.firstOrNull()?.id
                if (selected == null) validation("stscript.preset_unavailable", "No preset is available to enable")
                else resources.setActivePreset(selected).mapOutput { ok(selected.value) }
            }
            "instruct-off" -> resources.setActivePreset(null).mapOutput { ok("") }
            "instruct" -> ok(resources.presets.value.firstOrNull { it.id == resources.activePresetId.value }?.name.orEmpty())
            "char-find" -> {
                val query = args.joinToString(" ").lowercase()
                val matches = characters.characters.value.filter { query.isBlank() || it.name.lowercase().contains(query) }
                ok(
                    matches.joinToString("\n") { "${it.id.value} ${it.name}" },
                    RawJsonDocument.of(JsonArray(matches.map { character -> buildJsonObject { put("id", character.id.value); put("name", character.name) } })),
                )
            }
            "char-duplicate" -> {
                val id = args.firstOrNull() ?: return validation("stscript.char_id_required", "/char-duplicate requires a character id")
                val source = when (val result = characters.getCharacter(CharacterId(id))) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
                val fields = source.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val nameText = args.drop(1).joinToString(" ").ifBlank { "${source.summary.name} (copy)" }
                characters.createCharacter(nameText, fields).mapScript { ScriptExecutionResult(it.summary.id.value, it.rawDocument) }
            }
            "char-get" -> {
                val id = args.firstOrNull() ?: return validation("stscript.char_id_required", "/char-get requires a character id")
                characters.getCharacter(CharacterId(id)).mapScript { ScriptExecutionResult(it.rawDocument.root.toString(), it.rawDocument) }
            }
            "char-create" -> {
                val nameText = args.joinToString(" ").ifBlank { return validation("stscript.char_name_required", "/char-create requires a name") }
                characters.createCharacter(nameText).mapScript { ScriptExecutionResult(it.summary.id.value, it.rawDocument) }
            }
            "char-update", "rename-char" -> {
                val id = args.firstOrNull() ?: return validation("stscript.char_id_required", "/$name requires a character id")
                val newName = args.drop(1).joinToString(" ").ifBlank { return validation("stscript.char_name_required", "/$name requires a new name") }
                val character = when (val result = characters.getCharacter(CharacterId(id))) { is DomainResult.Err -> return result; is DomainResult.Ok -> result.value }
                val root = character.rawDocument.root as? JsonObject ?: JsonObject(emptyMap())
                val data = root["data"] as? JsonObject
                val path = if (data != null) listOf("data", "name") else listOf("name")
                val existing = data?.get("name") ?: root["name"]
                val expected = existing?.let { PatchExpected.Present.of(it) } ?: PatchExpected.Absent()
                val patch = FieldPatch.of(character.summary.revision, listOf(FieldPatchOp.of(path, expected, PatchValue.Set.of(JsonPrimitive(newName)))))
                characters.patchCharacter(CharacterId(id), patch).mapScript { ScriptExecutionResult(it.summary.id.value, it.rawDocument) }
            }
            "char-delete" -> {
                val id = args.firstOrNull() ?: return validation("stscript.char_id_required", "/char-delete requires a character id")
                characters.deleteCharacter(CharacterId(id)).mapScript { ScriptExecutionResult(id, RawJsonDocument.empty()) }
            }
            "delchat" -> {
                val id = args.firstOrNull()?.let(::ChatId) ?: activeChat ?: return unsupported(name)
                chat.deleteSession(id).mapScript { ScriptExecutionResult(id.value, RawJsonDocument.empty()) }
            }
            "renamechat" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/renamechat requires an active chat")
                val title = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (title.isBlank()) validation("stscript.title_required", "/renamechat requires a new chat title")
                else if (concrete == null) unsupported(name)
                else concrete.renameSession(id, title).mapOutput { ok("") }
            }
            "getchatname" -> ok(chat.activeSession.value?.summary?.title.orEmpty())
            "forcesave" -> {
                if (activeChat == null) ok("")
                else chat.openSession(activeChat).mapOutput { ok("") }
            }
            "chat-manager" -> {
                val sessions = chat.sessions.value
                ok(
                    sessions.joinToString("\n") { "${it.id.value} ${it.title}" },
                    RawJsonDocument.of(JsonArray(sessions.map { session -> buildJsonObject { put("id", session.id.value); put("title", session.title); put("messageCount", session.messageCount) } })),
                )
            }
            "context" -> {
                val state = extensions.runtimeState.value
                ok(state.activeFrameCount.toString(), RawJsonDocument.fromJsonObject(buildJsonObject {
                    put("activeFrameCount", state.activeFrameCount)
                    put("settings", state.settings.root)
                }))
            }
            "closechat" -> {
                val id = activeChat ?: return unsupported(name)
                chat.cancelGeneration(id).mapOutput { ok(id.value) }
            }
            "member-count", "member-get", "member-disable", "member-enable", "member-add", "member-remove", "member-up", "member-down", "member-peek" ->
                handleGroupMember(name, args, activeChat)
            "regenerate", "continue" -> {
                val id = activeChat ?: return unsupported(name)
                chat.regenerate(id, null).mapOutput { ok(id.value) }
            }
            "trigger" -> {
                val id = activeChat ?: return unsupported(name)
                val target = args.firstOrNull()?.let { raw ->
                    val index = raw.toIntOrNull()
                    val snapshot = chat.activeSession.value
                    if (index != null) snapshot?.summary?.groupId?.let { gid -> (groups.getGroup(gid) as? DomainResult.Ok)?.value?.summary?.memberIds?.getOrNull(index) }
                    else characters.characters.value.firstOrNull { it.name.equals(raw, true) || it.id.value == raw }?.id
                }
                chat.triggerGroupTurn(id, target).mapOutput { ok("") }
            }
            "message-role" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/message-role requires an active chat")
                val snapshot = chat.activeSession.value ?: (chat.openSession(id) as? DomainResult.Ok)?.value
                    ?: return validation("chat_unavailable", "No active chat snapshot")
                val target = resolveMessageAt(snapshot, named["at"]) ?: return validation("message_not_found", "Message index out of range")
                val role = args.firstOrNull()?.takeIf { it.isNotBlank() } ?: named["role"]?.takeIf { it.isNotBlank() }
                if (role == null) ok(target.role)
                else if (concrete == null) unsupported(name)
                else concrete.updateMessageRole(id, target.id, role).asTextResult()
            }
            "message-name" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/message-name requires an active chat")
                val snapshot = chat.activeSession.value ?: (chat.openSession(id) as? DomainResult.Ok)?.value
                    ?: return validation("chat_unavailable", "No active chat snapshot")
                val target = resolveMessageAt(snapshot, named["at"]) ?: return validation("message_not_found", "Message index out of range")
                val newName = args.joinToString(" ").takeIf { it.isNotBlank() } ?: named["name"]?.takeIf { it.isNotBlank() }
                if (newName == null) ok(target.speakerName)
                else if (concrete == null) unsupported(name)
                else concrete.updateMessageName(id, target.id, newName).asTextResult()
            }
            "sendas" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/sendas requires an active chat")
                val speaker = named["name"]?.takeIf { it.isNotBlank() } ?: return validation("stscript.character_name_required", "/sendas requires name=...")
                val text = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (text.isBlank()) return validation("empty_message", "/sendas requires message text")
                if (concrete == null) unsupported(name)
                else {
                    val character = characters.characters.value.firstOrNull { it.name.equals(speaker, true) || it.id.value == speaker }
                    when (val appended = concrete.appendChatMessage(id, "assistant", character?.name ?: speaker, text, insertAt = intNamed(named, "at"))) {
                        is DomainResult.Err -> appended
                        is DomainResult.Ok -> ok(appended.value.value)
                    }
                }
            }
            "delname" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/delname requires an active chat")
                val speaker = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (speaker.isBlank()) validation("stscript.character_name_required", "/delname requires a name")
                else if (concrete == null) unsupported(name)
                else concrete.deleteMessagesBySpeakerName(id, speaker).mapOutput { ok(it.toString()) }
            }
            "hide", "unhide" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/$name requires an active chat")
                val snapshot = chat.activeSession.value ?: (chat.openSession(id) as? DomainResult.Ok)?.value
                    ?: return validation("chat_unavailable", "No active chat snapshot")
                if (concrete == null) return unsupported(name)
                val filterName = named["name"]?.takeIf { it.isNotBlank() }
                val indices = resolveRange(args.firstOrNull(), snapshot.messages.size)
                val targets = indices.mapNotNull { index ->
                    snapshot.messages.getOrNull(index)?.takeIf { filterName == null || it.speakerName.equals(filterName, true) }?.id
                }
                concrete.setMessagesHidden(id, targets.toSet(), hidden = name == "hide").mapOutput { ok(it.toString()) }
            }
            "swipe" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/swipe requires an active chat")
                val snapshot = chat.activeSession.value ?: (chat.openSession(id) as? DomainResult.Ok)?.value
                    ?: return validation("chat_unavailable", "No active chat snapshot")
                val target = snapshot.messages.lastOrNull { it.role.equals("assistant", true) }
                    ?: return validation("message_not_found", "No assistant message to swipe")
                val left = named["direction"]?.trim()?.equals("left", true) == true
                val next = (target.activeSwipeIndex + if (left) -1 else 1)
                if (next !in target.swipes.indices) return validation("swipe_out_of_range", "Swipe index is out of range")
                chat.swipeMessage(id, target.id, next).mapOutput { ok(next.toString()) }
            }
            "addswipe" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/addswipe requires an active chat")
                val text = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (concrete == null) unsupported(name)
                else concrete.addSwipe(id, text, switchToNew = boolArg(named["switch"])).mapOutput { ok(it.toString()) }
            }
            "delswipe" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/delswipe requires an active chat")
                val snapshot = chat.activeSession.value ?: (chat.openSession(id) as? DomainResult.Ok)?.value
                    ?: return validation("chat_unavailable", "No active chat snapshot")
                val last = snapshot.messages.lastOrNull() ?: return validation("empty_chat", "Chat has no messages")
                val swipeIndex = args.firstOrNull()?.toIntOrNull()?.let { it - 1 } ?: last.activeSwipeIndex
                chat.deleteSwipe(id, last.id, swipeIndex).mapOutput {
                    val refreshed = chat.activeSession.value?.messages?.lastOrNull()
                    ok((refreshed?.activeSwipeIndex ?: 0).toString())
                }
            }
            "go" -> {
                val raw = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (raw.isBlank()) return validation("stscript.character_name_required", "/go requires a character or group name")
                val character = characters.characters.value.firstOrNull { it.name.equals(raw, true) || it.id.value == raw }
                val group = groups.groups.value.firstOrNull { it.name.equals(raw, true) || it.id.value == raw }
                if (character != null) {
                    val existing = chat.sessions.value.filter { it.characterId == character.id }.maxByOrNull { it.updatedAtEpochMs }
                    val opened = if (existing != null) chat.openSession(existing.id) else chat.createSession(character.id)
                    when (opened) { is DomainResult.Err -> opened; is DomainResult.Ok -> ok(character.name) }
                } else if (group != null) {
                    val existing = chat.sessions.value.filter { it.groupId == group.id }.maxByOrNull { it.updatedAtEpochMs }
                    val opened = if (existing != null) chat.openSession(existing.id) else chat.createGroupSession(group.id)
                    when (opened) { is DomainResult.Err -> opened; is DomainResult.Ok -> ok(group.name) }
                } else validation("stscript.character_not_found", "No character or group named $raw")
            }
            "messages" -> handleMessages(args, named, activeChat)
            "inject" -> handleInject(activeChat ?: context.chatId, args, named, closures, context)
            "listinjects" -> handleListInjects(activeChat ?: context.chatId, named)
            "flushinject", "flushinjects" -> handleFlushInject(activeChat ?: context.chatId, args, named, context)
            "getpromptentry", "getpromptentries" -> handleGetPromptEntry(named, activeChat)
            "setpromptentry", "setpromptentries" -> handleSetPromptEntry(args, named, activeChat)
            "pm-render" -> {
                val id = activeChat ?: context.chatId ?: return validation("chat_unavailable", "/pm-render requires an active chat")
                if (concrete != null) {
                    concrete.renderPromptText(id).asTextResult()
                } else {
                    when (val preview = chat.previewPrompt(id)) {
                        is DomainResult.Err -> preview
                        is DomainResult.Ok -> ok(
                            (preview.value.systemMessages + preview.value.conversationMessages)
                                .joinToString("\n\n") { message -> "[${message.role}] ${message.content}" },
                        )
                    }
                }
            }
            "tokens" -> {
                val text = if (args.isNotEmpty()) args.joinToString(" ") else context.input.orEmpty()
                val count = concrete?.countTokensForChat(activeChat, text) ?: tokenizer.countTokens(text)
                ok(count.toString())
            }
            "model" -> {
                val value = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (concrete == null) unsupported(name)
                else if (value.isNotBlank()) validation("stscript.model_change_unsupported", "Changing the model through /model is unavailable; edit AI settings instead")
                else when (val target = concrete.resolveCurrentModelTarget(activeChat)) {
                    is DomainResult.Err -> target
                    is DomainResult.Ok -> ok(target.value.modelId)
                }
            }
            "api" -> {
                val value = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (concrete == null) unsupported(name)
                else if (value.isNotBlank()) validation("stscript.api_change_unsupported", "Changing the API through /api is unavailable; edit AI settings instead")
                else when (val target = concrete.resolveCurrentModelTarget(activeChat)) {
                    is DomainResult.Err -> target
                    is DomainResult.Ok -> ok(target.value.providerKind?.name?.lowercase() ?: target.value.providerId.orEmpty())
                }
            }
            "api-url" -> {
                val value = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (concrete == null) unsupported(name)
                else if (value.isNotBlank()) validation("stscript.api_url_change_unsupported", "Changing the API URL through /api-url is unavailable; edit AI settings instead")
                else when (val target = concrete.resolveCurrentModelTarget(activeChat)) {
                    is DomainResult.Err -> target
                    is DomainResult.Ok -> ok(target.value.baseUrl)
                }
            }
            "tokenizer" -> {
                val value = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (value.isNotBlank()) return validation("stscript.tokenizer_change_unsupported", "Selecting a tokenizer through /tokenizer is unavailable")
                val target = (concrete?.resolveCurrentModelTarget(activeChat) as? DomainResult.Ok)?.value
                val family = tokenizer.resolveFamily(target?.modelId, target?.providerKind)
                ok(family.name.lowercase())
            }
            "gen" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/gen requires an active chat")
                if (concrete == null) return unsupported(name)
                val prompt = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                concrete.generateQuiet(
                    id, prompt,
                    speakerName = named["name"]?.takeIf { it.isNotBlank() },
                    responseLength = named["length"]?.toIntOrNull(),
                    trimToSentence = boolArg(named["trim"]),
                ).asTextResult()
            }
            "genraw" -> {
                if (concrete == null) return unsupported(name)
                val prompt = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (prompt.isBlank()) return validation("stscript.prompt_required", "/genraw requires a prompt")
                concrete.generateRaw(
                    activeChat, prompt,
                    systemPrompt = named["system"]?.takeIf { it.isNotBlank() },
                    prefill = named["prefill"]?.takeIf { it.isNotBlank() },
                    responseLength = named["length"]?.toIntOrNull(),
                    trimToSentence = boolArg(named["trim"], default = true),
                ).asTextResult()
            }
            "impersonate" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/impersonate requires an active chat")
                if (concrete == null) return unsupported(name)
                concrete.impersonateUser(id, args.joinToString(" ").ifBlank { context.input.orEmpty() }).asTextResult()
            }
            "ask" -> {
                val speaker = named["name"]?.takeIf { it.isNotBlank() }
                    ?: return validation("stscript.character_name_required", "/ask requires name=...")
                val character = characters.characters.value.firstOrNull { it.name.equals(speaker, true) || it.id.value == speaker }
                    ?: return validation("stscript.character_not_found", "Character not found: $speaker")
                if (concrete == null) return unsupported(name)
                concrete.askCharacterProfile(character.id, activeChat, args.joinToString(" ").ifBlank { context.input.orEmpty() }).asTextResult()
            }
            "sysgen" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/sysgen requires an active chat")
                if (concrete == null) return unsupported(name)
                val prompt = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (prompt.isBlank()) return validation("stscript.prompt_required", "/sysgen requires a prompt")
                concrete.generateSystemTurn(id, prompt, boolArg(named["trim"])).asTextResult()
            }
            "run", "call", "exec" -> handleRun(args, named, context, caller)
            "tempchat" -> {
                if (concrete == null) return unsupported(name)
                val title = args.joinToString(" ").ifBlank { context.input.orEmpty() }.takeIf { it.isNotBlank() }
                concrete.createTemporaryChat(title).mapOutput { ok(it.value) }
            }
            "chat-jump", "chat-scrollto", "floor-teleport" -> {
                val floor = args.firstOrNull()?.toIntOrNull() ?: intNamed(named, "floor") ?: intNamed(named, "at")
                    ?: return validation("stscript.floor_required", "/chat-jump requires a floor index")
                ui.chatJump(activeChat?.value, floor)
                ok(floor.toString())
            }
            "chat-reload" -> {
                ui.chatReload(activeChat?.value)
                if (activeChat == null) ok("") else chat.openSession(activeChat).mapOutput { ok("") }
            }
            "chat-render" -> {
                val id = activeChat ?: return validation("chat_unavailable", "/chat-render requires an active chat")
                chat.renderMessagesForDisplay(id).mapOutput { ok("") }
            }
            "beep", "ding" -> {
                ui.beep(activeChat?.value)
                ok("")
            }
            "echo" -> {
                val value = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                if (value.isEmpty()) return ok("")
                val severity = named["severity"]?.takeIf { it in setOf("error", "warning", "success", "info") } ?: "info"
                val timeout = named["timeout"]?.toLongOrNull()?.coerceIn(0, 60_000)
                ui.echo(named["title"]?.takeIf { it.isNotBlank() }, value, severity, timeout, activeChat?.value)
                ok(value)
            }
            "bg", "background" -> {
                val value = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                val current = if (value.isEmpty()) ui.background(null, activeChat?.value) else ui.background(value, activeChat?.value)
                ok(current)
            }
            "input", "prompt" -> {
                val request = StscriptInputRequest(
                    prompt = args.joinToString(" ").ifBlank { context.input.orEmpty() },
                    defaultValue = named["default"].orEmpty(),
                    okButton = named["okButton"]?.takeIf { it.isNotBlank() } ?: "OK",
                    placeholder = named["placeholder"]?.takeIf { it.isNotBlank() },
                    tooltip = named["tooltip"]?.takeIf { it.isNotBlank() },
                    rows = named["rows"]?.toIntOrNull()?.coerceIn(1, 20) ?: 4,
                    large = boolArg(named["large"]),
                    wide = boolArg(named["wide"]),
                    chatId = activeChat?.value,
                )
                ok(ui.input(request))
            }
            "popup" -> {
                val message = args.joinToString(" ").ifBlank { context.input.orEmpty() }
                val resultRequested = boolArg(named["result"])
                val request = StscriptPopupRequest(
                    message = message,
                    header = named["header"]?.takeIf { it.isNotBlank() },
                    okButton = named["okButton"]?.takeIf { it.isNotBlank() } ?: "OK",
                    cancelButton = named["cancelButton"]?.takeIf { it.isNotBlank() },
                    tooltip = named["tooltip"]?.takeIf { it.isNotBlank() },
                    large = boolArg(named["large"]),
                    wide = boolArg(named["wide"]),
                    chatId = activeChat?.value,
                )
                val result = ui.popup(request)
                if (resultRequested) ok(result.code.toString()) else ok(message)
            }
            "buttons" -> {
                val labels = parseButtonLabels(named["labels"])
                if (labels.isEmpty()) return ok("")
                val multiple = boolArg(named["multiple"])
                val request = StscriptButtonsRequest(
                    message = args.joinToString(" ").ifBlank { context.input.orEmpty() },
                    labels = labels,
                    multiple = multiple,
                    chatId = activeChat?.value,
                )
                val selected = ui.buttons(request)
                if (multiple) ok(JsonArray(selected.map { JsonPrimitive(it) }).toString()) else ok(selected.firstOrNull().orEmpty())
            }
            "setinput" -> {
                val text = if (args.isNotEmpty()) args.joinToString(" ") else context.input.orEmpty()
                ui.setInput(text, activeChat?.value)
                ok(text)
            }
            "clipboard-get" -> ok(ui.clipboardGet())
            "clipboard-set" -> {
                val text = if (args.isNotEmpty()) args.joinToString(" ") else context.input.orEmpty()
                ui.clipboardSet(text)
                ok("")
            }
            "is-mobile" -> ok("true")
            "panels", "togglepanels" -> {
                ui.showPanels(activeChat?.value)
                ok("")
            }
            "pick-icon" -> ok(ui.pickIcon(activeChat?.value) ?: "false")
            "single", "story" -> {
                ui.setChatDisplayMode("single", activeChat?.value)
                ok("")
            }
            "bubble", "bubbles" -> {
                ui.setChatDisplayMode("bubble", activeChat?.value)
                ok("")
            }
            "flat", "default" -> {
                ui.setChatDisplayMode("flat", activeChat?.value)
                ok("")
            }
            "reroll-pick" -> {
                val key = (activeChat?.value ?: context.chatId?.value ?: "default")
                val current = rerollSeeds[key] ?: 0
                val requested = args.firstOrNull()?.toIntOrNull()
                val next = requested ?: (current + 1)
                rerollSeeds[key] = next
                ok(next.toString())
            }
            else -> {
                @Suppress("UNUSED_VARIABLE") val boundFacades = listOf(extensions)
                if (name in com.stmini.core.engine.stscript.StscriptCommandNames.browserUi) unsupported(name)
                else DomainResult.Err(DomainError.Validation("stscript_command_unimplemented", "STscript command /$name has no native facade binding"))
            }
        }
        return result
    }

    private suspend fun handleGroupMember(name: String, args: List<String>, activeChat: ChatId?): DomainResult<ScriptExecutionResult> {
        val groupId = chat.activeSession.value?.summary?.groupId
            ?: return validation("stscript.group_chat_required", "/$name requires an active group chat")
        val group = when (val result = groups.getGroup(groupId)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val memberId = args.firstOrNull()?.let(::CharacterId)
        return when (name) {
            "member-count" -> ok(group.summary.memberIds.size.toString())
            "member-get" -> {
                val position = args.firstOrNull()?.toIntOrNull()
                val member = memberId?.let { id -> group.summary.memberIds.firstOrNull { it == id } }
                    ?: position?.let { group.summary.memberIds.getOrNull(it) }
                ok(member?.value.orEmpty())
            }
            "member-peek" -> ok(group.rawDocument.root.toString(), group.rawDocument)
            "member-up", "member-down" -> {
                val index = memberId?.let(group.summary.memberIds::indexOf) ?: args.firstOrNull()?.toIntOrNull() ?: -1
                if (index !in group.summary.memberIds.indices) validation("stscript.member_not_found", "Group member was not found")
                else {
                    val destination = (index + if (name == "member-up") -1 else 1).coerceIn(0, group.summary.memberIds.lastIndex)
                    val members = group.summary.memberIds.toMutableList().also { list -> val item = list.removeAt(index); list.add(destination, item) }
                    groups.setGroupMembers(groupId, group.summary.revision, members, group.disabledMemberIds)
                        .mapOutput { ok(destination.toString(), it.rawDocument) }
                }
            }
            else -> {
                val members = group.summary.memberIds.toMutableList()
                val disabled = group.disabledMemberIds.toMutableSet()
                when (name) {
                    "member-add" -> if (memberId != null && memberId !in members) members += memberId
                    "member-remove" -> if (memberId != null) { members.remove(memberId); disabled.remove(memberId) }
                    "member-disable" -> if (memberId != null && memberId in members) disabled += memberId
                    "member-enable" -> if (memberId != null) disabled.remove(memberId)
                }
                groups.setGroupMembers(groupId, group.summary.revision, members, disabled)
                    .mapOutput { ok(it.summary.memberIds.size.toString(), it.rawDocument) }
            }
        }
    }

    private suspend fun handleInject(
        chatId: ChatId?,
        args: List<String>,
        named: Map<String, String>,
        closures: Map<String, StscriptClosure>,
        context: ScriptCommandContext,
    ): DomainResult<ScriptExecutionResult> {
        if (chatId == null) return validation("chat_unavailable", "/inject requires an active chat")
        val value = if (args.isNotEmpty()) args.joinToString(" ") else context.input.orEmpty()
        val requestedId = named["id"]?.trim().orEmpty()
        val filterClosure = closures["filter"]
        if (named.containsKey("filter") && filterClosure == null) {
            val rawFilter = named["filter"]?.trim().orEmpty()
            if (rawFilter.isNotEmpty() && rawFilter != "[Closure]") {
                return validation("stscript.inject_filter_invalid", "/inject filter must be a closure")
            }
        }
        if (value.isEmpty()) {
            if (requestedId.isNotEmpty()) injections.remove(chatId.value, requestedId)
            return ok(requestedId)
        }
        var id = requestedId.ifEmpty {
            var generated = UUID.randomUUID().toString().replace("-", "").take(10)
            var attempts = 0
            while (injections.contains(chatId.value, generated) && attempts++ < 8) {
                generated = UUID.randomUUID().toString().replace("-", "").take(10)
            }
            generated
        }
        val role = StscriptPromptInjection.normalizeRole(named["role"])
        val stored = injections.put(
            chatId.value,
            StscriptPromptInjection(
                id = id,
                value = value,
                position = StscriptInjectionPosition.parse(named["position"]),
                depth = named["depth"]?.toIntOrNull()?.coerceIn(0, StscriptPromptInjectionStore.MAX_DEPTH) ?: 4,
                role = role,
                scan = boolArg(named["scan"]),
                ephemeral = boolArg(named["ephemeral"]),
                filter = filterClosure,
                filterText = filterClosure?.let { describeClosure(it) },
            ),
        ) ?: return validation("stscript.inject_limit", "Injection limit or size limit exceeded for this chat")
        return ok(stored.id, RawJsonDocument.fromJsonObject(buildJsonObject { put("id", JsonPrimitive(stored.id)) }))
    }

    private fun handleListInjects(chatId: ChatId?, named: Map<String, String>): DomainResult<ScriptExecutionResult> {
        if (chatId == null) return validation("chat_unavailable", "/listinjects requires an active chat")
        val items = injections.list(chatId.value)
        val returnType = named["return"]?.trim()?.lowercase()
        if (returnType in setOf("text", "list", "html", "popup", "popup-html")) {
            val text = if (items.isEmpty()) "No script injections for the current chat"
            else items.joinToString("\n") { item ->
                "${item.id}: ${item.value} (position=${item.position.wire}, depth=${item.depth}, role=${item.role}, scan=${item.scan}, ephemeral=${item.ephemeral})"
            }
            return ok(text)
        }
        val root = buildJsonObject {
            items.forEach { item ->
                put(item.id, buildJsonObject {
                    put("value", item.value)
                    put("position", item.position.wire)
                    put("depth", item.depth)
                    put("role", item.role)
                    put("scan", item.scan)
                    put("ephemeral", item.ephemeral)
                    item.filterText?.let { put("filter", it) }
                })
            }
        }
        val doc = RawJsonDocument.fromJsonObject(root)
        return ok(doc.root.toString(), doc)
    }

    private fun handleFlushInject(chatId: ChatId?, args: List<String>, named: Map<String, String>, context: ScriptCommandContext): DomainResult<ScriptExecutionResult> {
        if (chatId == null) return validation("chat_unavailable", "/flushinject requires an active chat")
        val id = args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: named["id"]?.takeIf { it.isNotBlank() }
            ?: context.input?.takeIf { it.isNotBlank() }
        injections.flush(chatId.value, id)
        return ok("")
    }

    private suspend fun activePresetDetail(): DomainResult<PresetDetail> {
        val presetId = resources.activePresetId.value
            ?: return validation("stscript.preset_unavailable", "No active preset is available")
        return resources.getPreset(presetId)
    }

    private fun activeCharacterId(): String? = chat.activeSession.value?.summary?.characterId?.value

    private suspend fun handleGetPromptEntry(named: Map<String, String>, activeChat: ChatId?): DomainResult<ScriptExecutionResult> {
        val detail = when (val loaded = activePresetDetail()) { is DomainResult.Err -> return loaded; is DomainResult.Ok -> loaded.value }
        val identifiers = parseListArg(named["identifier"])
        val names = parseListArg(named["name"])
        val preset = OpenAiPresetParser.parse(detail.rawDocument, activeCharacterId())
        val states = promptManager.resolvePromptEntryStates(preset, identifiers, names)
        val requestedType = named["return"]?.trim()?.lowercase() ?: "simple"
        val effectiveType = if (requestedType == "simple" && states.size > 1) {
            if (identifiers.isNotEmpty()) "dict" else "list"
        } else requestedType
        val output = when (effectiveType) {
            "list" -> JsonArray(states.values.map { JsonPrimitive(it) }).toString()
            "dict" -> buildJsonObject { states.forEach { (key, value) -> put(key, JsonPrimitive(value)) } }.toString()
            else -> states.values.firstOrNull()?.toString().orEmpty()
        }
        return ok(output)
    }

    private suspend fun handleSetPromptEntry(
        args: List<String>,
        named: Map<String, String>,
        activeChat: ChatId?,
    ): DomainResult<ScriptExecutionResult> {
        val detail = when (val loaded = activePresetDetail()) { is DomainResult.Err -> return loaded; is DomainResult.Ok -> loaded.value }
        val root = detail.rawDocument.root as? JsonObject ?: return validation("stscript.preset_invalid", "Active preset document is not a JSON object")
        val identifiers = parseListArg(named["identifier"])
        val names = parseListArg(named["name"])
        val targetState = args.firstOrNull()?.takeIf { it.isNotBlank() } ?: named["state"] ?: "toggle"
        val updated = promptManager.updatePromptOrderDocument(root, activeCharacterId(), identifiers, names, targetState)
            ?: return ok("")
        val oldOrder = root["prompt_order"]
        val newOrder = updated["prompt_order"] ?: return ok("")
        val expected = if (oldOrder != null) PatchExpected.Present.of(oldOrder) else PatchExpected.Absent()
        val patch = FieldPatch.of(
            detail.summary.revision,
            listOf(FieldPatchOp.of(listOf("prompt_order"), expected, PatchValue.Set.of(newOrder))),
        )
        return when (val patched = resources.patchPreset(detail.summary.id, patch)) {
            is DomainResult.Err -> patched
            is DomainResult.Ok -> ok("")
        }
    }

    private suspend fun handleRun(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
        caller: com.stmini.core.engine.stscript.StscriptExecutor?,
    ): DomainResult<ScriptExecutionResult> {
        val requested = args.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: context.input?.trim()?.takeIf { it.isNotEmpty() }
            ?: return validation("stscript.run_name_required", "No name provided for /run command")
        var foundMessage: String? = null
        val setDetails = resources.quickReplySets.value.mapNotNull { (resources.getQuickReplySet(it.id) as? DomainResult.Ok)?.value }
        fun findIn(detail: QuickReplySetDetail, label: String): JsonObject? {
            val root = detail.rawDocument.root as? JsonObject ?: return null
            val qrList = root["qrList"] as? JsonArray ?: return null
            return qrList.mapNotNull { it as? JsonObject }.firstOrNull { item ->
                (item["label"] as? JsonPrimitive)?.contentOrNull == label
            }
        }
        // 1) direct label across every available set
        for (detail in setDetails) {
            val item = findIn(detail, requested)
            if (item != null) { foundMessage = messageOf(item); break }
        }
        // 2) set.label form
        if (foundMessage == null && requested.contains('.')) {
            val setPart = requested.substringBefore('.')
            val labelPart = requested.substringAfter('.')
            val setDetail = setDetails.firstOrNull { detail ->
                val root = detail.rawDocument.root as? JsonObject
                ((root?.get("name") as? JsonPrimitive)?.contentOrNull ?: detail.summary.name) == setPart
            }
            if (setDetail != null) foundMessage = findIn(setDetail, labelPart)?.let(::messageOf)
        }
        val message = foundMessage ?: return validation("stscript.qr_not_found", "No Quick Reply found for \"$requested\".")
        if (message.isBlank()) return ok("")
        val trimmed = message.trim()
        if (!trimmed.startsWith("/")) return ok(message)
        val executor = caller ?: return validation("stscript.executor_unavailable", "/run requires an active STscript executor")
        val depth = currentCoroutineContext()[RunDepthKey]?.depth ?: 0
        if (depth >= MAX_RUN_DEPTH) {
            return validation("stscript_run_recursion_limit", "/run recursion exceeded $MAX_RUN_DEPTH levels")
        }
        val nestedContext = ScriptCommandContext.of(
            commandName = "run",
            input = context.input,
            scopeKey = context.scopeKey,
            variables = context.variables,
            scopeEpoch = context.scopeEpoch,
            chatId = context.chatId,
            messageId = context.messageId,
            swipeIndex = context.swipeIndex,
            extensionId = context.extensionId,
        )
        val nested = withContext(RunDepthElement(depth + 1)) { executor.execute(message, nestedContext) }
        return when (nested) {
            is DomainResult.Err -> nested
            is DomainResult.Ok -> ok(nested.value.output ?: nested.value.value?.root?.toString().orEmpty(), nested.value.value)
        }
    }

    private fun messageOf(item: JsonObject): String = (item["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun handleMessages(args: List<String>, named: Map<String, String>, activeChat: ChatId?): DomainResult<ScriptExecutionResult> {
        if (activeChat == null) return validation("chat_unavailable", "/messages requires an active chat")
        val snapshot = chat.activeSession.value ?: return validation("chat_unavailable", "No active chat snapshot")
        val indices = resolveRange(args.firstOrNull(), snapshot.messages.size)
        val includeNames = boolArg(named["names"])
        val includeHidden = boolArg(named["hidden"], default = false)
        val role = named["role"]?.trim()?.lowercase()
        val lines = indices.mapNotNull { index ->
            val message = snapshot.messages.getOrNull(index) ?: return@mapNotNull null
            if (!includeHidden && message.isSystem) return@mapNotNull null
            if (role != null && !message.role.equals(role, true)) return@mapNotNull null
            if (includeNames) "${message.speakerName}: ${message.text}" else message.text
        }
        return ok(lines.joinToString("\n\n"))
    }

    private fun resolveMessageAt(snapshot: ChatSessionSnapshot, rawAt: String?): ChatMessage? {
        if (snapshot.messages.isEmpty()) return null
        val index = rawAt?.trim()?.toIntOrNull() ?: (snapshot.messages.size - 1)
        val resolved = if (index < 0) snapshot.messages.size + index else index
        return snapshot.messages.getOrNull(resolved)
    }

    private fun resolveRange(raw: String?, size: Int): List<Int> {
        if (size <= 0) return emptyList()
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return listOf(size - 1)
        fun normalize(index: Int): Int = if (index < 0) size + index else index
        val range = if (text.contains('-')) {
            val parts = text.split('-', limit = 2)
            val start = parts.getOrNull(0)?.trim()?.toIntOrNull()
            val end = parts.getOrNull(1)?.trim()?.toIntOrNull()
            if (start != null && end != null) normalize(start).coerceIn(0, size - 1)..normalize(end).coerceIn(0, size - 1) else null
        } else {
            text.toIntOrNull()?.let { normalize(it).let { value -> value..value } }
        } ?: return emptyList()
        return range.filter { it in 0 until size }
    }

    private fun parseListArg(raw: String?): List<String> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return emptyList()
        if (value.startsWith("[")) {
            val parsed = runCatching { Json.parseToJsonElement(value) }.getOrNull() as? JsonArray
            if (parsed != null) {
                return parsed.mapNotNull { element -> (element as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } }
            }
        }
        return listOf(value)
    }

    private fun parseButtonLabels(raw: String?): List<StscriptButtonLabel> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return emptyList()
        val parsed = runCatching { Json.parseToJsonElement(value) }.getOrNull()
        val array = parsed as? JsonArray ?: return listOf(StscriptButtonLabel(value))
        return array.mapNotNull { element ->
            when (element) {
                is JsonPrimitive -> element.contentOrNull?.takeIf { it.isNotEmpty() }?.let { StscriptButtonLabel(it) }
                is JsonObject -> {
                    val text = (element["text"] as? JsonPrimitive)?.contentOrNull
                    if (text.isNullOrEmpty()) null else StscriptButtonLabel(
                        text = text,
                        tooltip = (element["tooltip"] as? JsonPrimitive)?.contentOrNull,
                        icon = (element["icon"] as? JsonPrimitive)?.contentOrNull,
                    )
                }
                else -> null
            }
        }
    }

    private fun describeClosure(closure: StscriptClosure): String =
        closure.program.commands.joinToString(" | ") { call -> "/${call.name}" }.ifBlank { "[Closure]" }

    private fun intNamed(named: Map<String, String>, key: String): Int? = named[key]?.trim()?.toIntOrNull()

    private fun boolArg(raw: String?, default: Boolean = false): Boolean {
        if (raw == null) return default
        return when (raw.trim().lowercase()) {
            "true", "on", "yes", "1", "y" -> true
            "false", "off", "no", "0", "n" -> false
            else -> default
        }
    }

    private fun ok(output: String, value: RawJsonDocument? = null, stop: Boolean = false): DomainResult.Ok<ScriptExecutionResult> =
        DomainResult.Ok(ScriptExecutionResult(output, value, stop))

    private fun DomainResult<String>.asTextResult(): DomainResult<ScriptExecutionResult> = when (this) {
        is DomainResult.Err -> this
        is DomainResult.Ok -> DomainResult.Ok(ScriptExecutionResult(
            value,
            RawJsonDocument.fromJsonObject(buildJsonObject { put("value", JsonPrimitive(value)) }),
        ))
    }

    private fun validation(code: String, message: String): DomainResult.Err = DomainResult.Err(DomainError.Validation(code, message))
    private fun unsupported(name: String): DomainResult.Err = DomainResult.Err(CapabilityUnsupportedError("stscript.$name", "STscript command /$name is unavailable in the native host"))

    private companion object {
        const val MAX_RUN_DEPTH = 16
    }
}

private fun <A> DomainResult<A>.mapScript(transform: (A) -> ScriptExecutionResult): DomainResult<ScriptExecutionResult> = when (this) {
    is DomainResult.Err -> this
    is DomainResult.Ok -> DomainResult.Ok(transform(value))
}

private fun <A> DomainResult<A>.mapOutput(transform: (A) -> DomainResult<ScriptExecutionResult>): DomainResult<ScriptExecutionResult> = when (this) {
    is DomainResult.Err -> this
    is DomainResult.Ok -> transform(value)
}
