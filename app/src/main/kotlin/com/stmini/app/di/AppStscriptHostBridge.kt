package com.stmini.app.di

import com.stmini.core.engine.facade.ChatFacadeImpl
import com.stmini.core.engine.facade.ConnectionProfileService
import com.stmini.core.engine.facade.ConnectionProfileHost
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
import com.stmini.core.engine.worldinfo.WorldInfoTraceStore
import com.stmini.core.model.ConnectionProfileCodec
import com.stmini.core.model.*
import com.stmini.core.runtime.xiaobaix.*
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
private val xbSlashPrettyJson = Json { prettyPrint = true }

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
    private val xiaobaiStateService: XiaobaiStateService? = null,
    private val xiaobaiVarResolver: XiaobaiVarResolver? = null,
    private val xiaobaiVariableRepository: ScopedVariableRepository? = null,
    private val xiaobaiState2Engine: XiaobaiState2Engine? = null,
    private val xiaobaiState3Engine: XiaobaiState3Engine? = null,
    private val xiaobaiVariableUpdater: XiaobaiVariableUpdater? = null,
    private val vareventEngine: VareventEngine = VareventEngine(),
    private val traceStore: WorldInfoTraceStore = WorldInfoTraceStore.shared,
    private val connectionProfileService: ConnectionProfileService? = null,
    private val audioPlayer: com.stmini.app.platform.AndroidBgmAmbientPlayer? = null,
) : StscriptHostBridge {
    private val rerollSeeds = ConcurrentHashMap<String, Int>()
    private val resolvedState2: XiaobaiState2Engine by lazy { xiaobaiState2Engine ?: XiaobaiState2Engine(xiaobaiStateService) }
    private val resolvedState3: XiaobaiState3Engine by lazy { xiaobaiState3Engine ?: XiaobaiState3Engine(xiaobaiStateService) }
    private val resolvedUpdater: XiaobaiVariableUpdater by lazy { xiaobaiVariableUpdater ?: XiaobaiVariableUpdater() }
    private val resolvedResolver: XiaobaiVarResolver?
        get() = xiaobaiVarResolver ?: xiaobaiVariableRepository?.let { XiaobaiVarResolver(it) }
    private val resolvedProfileService: ConnectionProfileService?
        get() = connectionProfileService ?: ConnectionProfileHost.resolveOptional()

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
            "xbgetvar" -> handleXbGetVar(args, named, context, activeChat)
            "xbsetvar" -> handleXbSetVar(args, named, context, activeChat)
            "xb-state2-rebuild" -> handleXbState2Rebuild(args, named, context)
            "xb-state3-eval" -> handleXbState3Eval(args, named, context)
            "xb-var-diff" -> handleXbVarDiff(args, named, context)
            "xb-varevent" -> handleXbVarevent(args, named, context)
            "wi-triggered" -> handleWiTriggered(args, named, context, activeChat)
            "profile" -> handleProfile(args, named, context)
            "profile-list" -> handleProfileList(named)
            "profile-get" -> handleProfileGet(args, named)
            "profile-create" -> handleProfileCreate(args, named, context)
            "profile-update" -> handleProfileUpdate(args, named, context)
            "audio" -> {
                val player = audioPlayer
                    ?: return unsupported("audio")
                val rawArgs = buildList {
                    named.forEach { (k, v) -> add("$k=$v") }
                    addAll(args)
                }.joinToString(" ")
                ok(player.executeSlashAudio(rawArgs))
            }
            else -> {
                @Suppress("UNUSED_VARIABLE") val boundFacades = listOf(extensions)
                if (name in com.stmini.core.engine.stscript.StscriptCommandNames.browserUi) unsupported(name)
                else DomainResult.Err(DomainError.Validation("stscript_command_unimplemented", "STscript command /$name has no native facade binding"))
            }
        }
        return result
    }

    private fun handleWiTriggered(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
        activeChat: ChatId?,
    ): DomainResult<ScriptExecutionResult> {
        val chatId = activeChat?.value ?: context.chatId?.value
        if (chatId.isNullOrBlank()) return validation("stscript.chat_unavailable", "/wi-triggered 需要当前对话")
        val snapshot = traceStore.latestFor(chatId)
        val traces = snapshot?.traces.orEmpty()
        val asJson = (named["format"] ?: args.firstOrNull())?.trim()?.lowercase() == "json"
        val entries = traces.map { trace ->
            val keys = (trace.matchedPrimaryKeys + trace.matchedSecondaryKeys + trace.matchedAdditionalKeys).distinct()
            val reasonZh = when (trace.reason) {
                com.stmini.core.engine.worldinfo.WorldInfoActivationReason.CONSTANT -> "常驻激活"
                com.stmini.core.engine.worldinfo.WorldInfoActivationReason.STICKY -> "粘滞激活"
                com.stmini.core.engine.worldinfo.WorldInfoActivationReason.KEYWORD -> "关键词命中"
                com.stmini.core.engine.worldinfo.WorldInfoActivationReason.DECORATOR -> "装饰器激活"
                com.stmini.core.engine.worldinfo.WorldInfoActivationReason.RECURSION -> "递归激活"
            }
            buildJsonObject {
                put("uid", trace.uid)
                put("comment", trace.comment)
                put("source", trace.source)
                put("reason", trace.reason.name)
                put("reasonLabel", reasonZh)
                put("keys", JsonArray(keys.map(::JsonPrimitive)))
                put("tokens", trace.estimatedTokens)
                put("recursionDepth", trace.recursionDepth)
            }
        }
        if (asJson) {
            val json = buildJsonObject {
                put("chatId", chatId)
                put("count", traces.size)
                put("totalTokens", snapshot?.totalTokens ?: 0)
                put("entries", JsonArray(entries))
            }
            return ok(xbSlashPrettyJson.encodeToString(JsonObject.serializer(), json), RawJsonDocument.of(json))
        }
        val output = if (traces.isEmpty()) {
            "上一轮未激活任何世界书条目"
        } else buildString {
            appendLine("上一轮激活世界书：${traces.size} 条")
            traces.forEachIndexed { index, trace ->
                val keys = (trace.matchedPrimaryKeys + trace.matchedSecondaryKeys + trace.matchedAdditionalKeys).distinct()
                appendLine("${index + 1}. ${trace.comment.ifBlank { trace.uid }}（${trace.uid}）· ${trace.estimatedTokens} 词元")
                if (keys.isNotEmpty()) appendLine("   命中关键词：${keys.joinToString("、")}")
                appendLine("   激活原因：${trace.reason.name} · 递归层级 ${trace.recursionDepth}")
            }
        }
        return ok(output, RawJsonDocument.of(JsonArray(entries)))
    }

    private fun profileService(): ConnectionProfileService =
        resolvedProfileService ?: ConnectionProfileHost.resolve()

    private suspend fun handleProfile(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
    ): DomainResult<ScriptExecutionResult> {
        val service = profileService()
        val raw = args.joinToString(" ").ifBlank { context.input.orEmpty() }.trim()
        if (raw.isEmpty()) {
            val name = service.activeProfileName().orEmpty()
            return ok(name, RawJsonDocument.fromJsonObject(buildJsonObject { put("active", JsonPrimitive(name)) }))
        }
        if (raw.equals("None", true) || raw.equals("off", true)) {
            when (val cleared = service.clearActiveProfile()) {
                is DomainResult.Err -> return cleared
                is DomainResult.Ok -> Unit
            }
            return ok("", RawJsonDocument.fromJsonObject(buildJsonObject { put("active", JsonNull) }))
        }
        return when (val applied = service.applyProfile(raw) { DomainResult.Ok(Unit) }) {
            is DomainResult.Err -> applied
            is DomainResult.Ok -> ok(applied.value.name, RawJsonDocument.fromJsonObject(buildJsonObject {
                put("active", JsonPrimitive(applied.value.name))
                put("id", JsonPrimitive(applied.value.id))
            }))
        }
    }

    private suspend fun handleProfileList(named: Map<String, String>): DomainResult<ScriptExecutionResult> {
        val service = profileService()
        val profiles = service.listProfiles()
        val asJson = (named["format"] ?: named["return"])?.trim()?.lowercase() == "json"
        if (asJson) {
            val json = buildJsonObject {
                put("active", service.activeProfileName()?.let { JsonPrimitive(it) } ?: JsonNull)
                put("profiles", JsonArray(profiles.map { JsonPrimitive(it.name) }))
            }
            return ok(JsonArray(profiles.map { JsonPrimitive(it.name) }).toString(), RawJsonDocument.of(json))
        }
        val output = if (profiles.isEmpty()) "" else profiles.joinToString("\n") { it.name }
        return ok(output, RawJsonDocument.of(JsonArray(profiles.map { JsonPrimitive(it.name) })))
    }

    private suspend fun handleProfileGet(
        args: List<String>,
        named: Map<String, String>,
    ): DomainResult<ScriptExecutionResult> {
        val service = profileService()
        val query = args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: named["name"]?.takeIf { it.isNotBlank() }
            ?: return validation("stscript.profile_name_required", "/profile-get 需要档案名称或 id")
        val profile = service.findByIdOrName(query)
            ?: return validation("stscript.profile_not_found", "连接档案不存在：$query")
        val json = ConnectionProfileCodec.encodeProfile(profile)
        return ok(json.toString(), RawJsonDocument.of(json))
    }

    private suspend fun handleProfileCapture(
        args: List<String>,
        named: Map<String, String>,
        updateExisting: Boolean,
    ): DomainResult<ScriptExecutionResult> {
        val service = profileService()
        val name = args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: named["name"]?.takeIf { it.isNotBlank() }
            ?: return validation("stscript.profile_name_required", "/profile-${if (updateExisting) "update" else "create"} 需要档案名称")
        val description = args.drop(1).joinToString(" ").ifBlank { named["description"].orEmpty() }.trim()
        val capture = currentConnectionSnapshot()
        val result = if (updateExisting) {
            val existing = service.findByIdOrName(name)
                ?: return validation("stscript.profile_not_found", "连接档案不存在：$name")
            service.saveProfile(existing.copy(
                description = description.ifBlank { existing.description },
                providerId = capture.providerId,
                poolEntryId = capture.poolEntryId,
                modelId = capture.modelId,
                presetId = capture.presetId,
                reasoningTemplateId = capture.reasoningTemplateId,
                temperature = capture.temperature,
                maxOutputTokens = capture.maxOutputTokens,
                streamEnabled = capture.streamEnabled,
            ))
        } else {
            service.captureCurrentAsProfile(
                name = name,
                description = description,
                currentProviderId = capture.providerId,
                currentPoolEntryId = capture.poolEntryId,
                currentModelId = capture.modelId,
                currentPresetId = capture.presetId,
                currentReasoningTemplateId = capture.reasoningTemplateId,
                currentTemp = capture.temperature,
                currentMaxTokens = capture.maxOutputTokens,
                currentStream = capture.streamEnabled,
            )
        }
        return when (result) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> ok(result.value.name, RawJsonDocument.of(ConnectionProfileCodec.encodeProfile(result.value)))
        }
    }

    private suspend fun handleProfileCreate(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
    ): DomainResult<ScriptExecutionResult> = handleProfileCapture(args, named, updateExisting = false)

    private suspend fun handleProfileUpdate(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
    ): DomainResult<ScriptExecutionResult> = handleProfileCapture(args, named, updateExisting = true)

    /** 采集当前 AI 连接快照：优先用协调者注入的回调，否则退化为服务商/模型 + 激活预设。 */
    private suspend fun currentConnectionSnapshot(): ProfileCapture {
        val hostCapture = ConnectionProfileHost.currentSetupProvider?.invoke()
        if (hostCapture != null) {
            return ProfileCapture(
                providerId = hostCapture.providerId,
                poolEntryId = hostCapture.poolEntryId,
                modelId = hostCapture.modelId,
                presetId = hostCapture.presetId,
                reasoningTemplateId = hostCapture.reasoningTemplateId,
                temperature = hostCapture.temperature,
                maxOutputTokens = hostCapture.maxOutputTokens,
                streamEnabled = hostCapture.streamEnabled,
            )
        }
        val target = ((chat as? ChatFacadeImpl)?.resolveCurrentModelTarget(chat.activeSession.value?.summary?.id) as? DomainResult.Ok)?.value
        return ProfileCapture(
            providerId = target?.providerId,
            poolEntryId = null,
            modelId = target?.modelId,
            presetId = resources.activePresetId.value?.value,
            reasoningTemplateId = null,
            temperature = null,
            maxOutputTokens = null,
            streamEnabled = null,
        )
    }

    private data class ProfileCapture(
        val providerId: String?,
        val poolEntryId: String?,
        val modelId: String?,
        val presetId: String?,
        val reasoningTemplateId: String?,
        val temperature: Double?,
        val maxOutputTokens: Int?,
        val streamEnabled: Boolean?,
    )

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

    // ------------------------------------------------------ XiaobaiX slash

    private fun JsonObject.xbStr(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun xbScope(context: ScriptCommandContext, named: Map<String, String>, activeChat: ChatId?): ScopeKey? =
        context.scopeKey
            ?: named["chatId"]?.trim()?.takeIf { it.isNotEmpty() }?.let { ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId(it)) }
            ?: (activeChat ?: context.chatId)?.let { ScopeKey.of(VariableScopeKind.CHAT, chatId = it) }

    private fun xbPretty(payload: JsonObject): String = xbSlashPrettyJson.encodeToString(JsonElement.serializer(), payload)

    private fun xbOkJson(payload: JsonObject): DomainResult<ScriptExecutionResult> =
        ok(xbPretty(payload), RawJsonDocument.fromJsonObject(payload))

    private fun xbParseJson(raw: String?): JsonElement? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        runCatching { Json.parseToJsonElement(text) }.getOrNull()?.let { parsed ->
            if (parsed is JsonObject || parsed is JsonArray || parsed is JsonPrimitive && parsed.isString) return parsed
        }
        return runCatching { XiaobaiVarResolver.parseYaml(text) }.getOrNull()
    }

    private fun xbParseScalar(raw: String): JsonElement {
        val text = raw.trim()
        if (text.isEmpty()) return JsonPrimitive("")
        if (text.startsWith("{") || text.startsWith("[")) {
            runCatching { Json.parseToJsonElement(text) }.getOrNull()?.let { return it }
        }
        if (text.length >= 2 && ((text.first() == '"' && text.last() == '"') || (text.first() == '\'' && text.last() == '\''))) {
            return JsonPrimitive(text.substring(1, text.length - 1))
        }
        if (text.equals("true", true)) return JsonPrimitive(true)
        if (text.equals("false", true)) return JsonPrimitive(false)
        if (text.equals("null", true) || text == "~") return JsonNull
        text.toLongOrNull()?.let { return JsonPrimitive(it) }
        text.toDoubleOrNull()?.let { return JsonPrimitive(it) }
        return JsonPrimitive(text)
    }

    private fun xbRequestObject(args: List<String>, named: Map<String, String>): JsonObject? {
        named["request"]?.let { raw -> (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject)?.let { return it } }
        val joined = args.joinToString(" ").trim()
        if (joined.startsWith("{")) {
            (runCatching { Json.parseToJsonElement(joined) }.getOrNull() as? JsonObject)?.let { return it }
        }
        return null
    }

    private fun xbFieldString(named: Map<String, String>, request: JsonObject?, vararg keys: String): String? {
        for (key in keys) {
            named[key]?.takeIf { it.isNotBlank() }?.let { return it }
            val element = request?.get(key)
            val text = when (element) {
                is JsonPrimitive -> element.contentOrNull
                null, is JsonNull -> null
                else -> element.toString()
            }
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    private fun xbJsonObjectField(named: Map<String, String>, request: JsonObject?, vararg keys: String): JsonObject? {
        for (key in keys) {
            (request?.get(key) as? JsonObject)?.let { return it }
            named[key]?.takeIf { it.isNotBlank() }?.let { raw ->
                val parsed = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
                (parsed as? JsonObject)?.let { return it }
                (XiaobaiVarResolver.parseYaml(raw) as? JsonObject)?.let { return it }
            }
            (request?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { raw ->
                (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject)?.let { return it }
            }
        }
        return null
    }

    private fun xbJsonArrayField(named: Map<String, String>, request: JsonObject?, vararg keys: String): JsonArray? {
        for (key in keys) {
            (request?.get(key) as? JsonArray)?.let { return it }
            named[key]?.takeIf { it.isNotBlank() }?.let { raw ->
                (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray)?.let { return it }
            }
            (request?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { raw ->
                (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray)?.let { return it }
            }
        }
        return null
    }

    private fun xbBoolField(named: Map<String, String>, request: JsonObject?, key: String, default: Boolean = false): Boolean {
        named[key]?.takeIf { it.isNotBlank() }?.let { return boolArg(it, default) }
        (request?.get(key) as? JsonPrimitive)?.booleanOrNull?.let { return it }
        return default
    }

    private fun xbDiffJson(entry: VariableDiffEntry): JsonObject = buildJsonObject {
        put("path", entry.path)
        put("kind", entry.kind.name)
        put("oldValue", entry.oldValue ?: JsonNull)
        put("newValue", entry.newValue ?: JsonNull)
    }

    private fun xbDiagnosticJson(d: State3Diagnostic): JsonObject = buildJsonObject {
        put("code", d.code)
        put("severity", d.severity.name.lowercase())
        put("message", d.message)
        put("path", d.path?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun xbFieldViewJson(view: State3FieldView): JsonObject = buildJsonObject {
        put("key", view.key)
        put("label", view.label)
        put("type", view.type.name.lowercase())
        put("value", view.value ?: JsonNull)
        put("computed", view.computed)
        put("mutable", view.mutable)
        view.min?.let { put("min", it) }
        view.max?.let { put("max", it) }
        if (view.enumValues.isNotEmpty()) put("enum", JsonArray(view.enumValues.map { JsonPrimitive(it) }))
        if (view.description.isNotBlank()) put("description", view.description)
    }

    private fun xbDefinitionSummary(def: State3Definition): JsonObject = buildJsonObject {
        put("ok", true)
        put("id", def.id)
        put("title", def.title)
        put("version", def.version)
        put("digest", def.digest)
        put("fields", JsonArray(def.fields.map { field ->
            buildJsonObject {
                put("key", field.key)
                put("label", field.label)
                put("type", field.type.name.lowercase())
                put("computed", field.computed)
                put("mutable", field.mutable)
                field.defaultValue?.let { put("default", it) }
                field.min?.let { put("min", it) }
                field.max?.let { put("max", it) }
                field.expression?.let { put("expression", it) }
                if (field.enumValues.isNotEmpty()) put("enum", JsonArray(field.enumValues.map { JsonPrimitive(it) }))
                if (field.description.isNotBlank()) put("description", field.description)
            }
        }))
        put("settlement", buildJsonObject {
            put("enabled", def.settlement.enabled)
            put("clamp", def.settlement.clamp)
            put("maxRuleSteps", def.settlement.maxRuleSteps)
            put("ruleCount", def.settlement.rules.size)
            put("validationRuleCount", def.settlement.validationRules.size)
            put("rules", JsonArray(def.settlement.rules.map { rule ->
                buildJsonObject {
                    put("name", rule.name)
                    put("condition", rule.condition ?: "")
                    put("set", JsonObject(rule.set))
                    put("add", JsonObject(rule.add.mapValues { JsonPrimitive(it.value) }))
                    rule.message?.let { put("message", it) }
                }
            }))
            put("validationRules", JsonArray(def.settlement.validationRules.map { rule ->
                buildJsonObject {
                    put("name", rule.name)
                    put("path", rule.path ?: "")
                    put("expression", rule.expression ?: "")
                    put("required", rule.required)
                    rule.min?.let { put("min", it) }
                    rule.max?.let { put("max", it) }
                    rule.message?.let { put("message", it) }
                }
            }))
        })
    }

    private fun xbActionJson(action: VareventAction): JsonObject = buildJsonObject {
        put("kind", action.kind)
        put("value", action.value)
        put("path", action.path?.let { JsonPrimitive(it) } ?: JsonNull)
        action.payload?.let { put("payload", it) }
        if (action.operations.isNotEmpty()) {
            put("operations", JsonArray(action.operations.map { op ->
                buildJsonObject {
                    put("op", op.type)
                    put("path", op.path)
                    op.value?.let { put("value", it) }
                    op.min?.let { put("min", it) }
                    op.max?.let { put("max", it) }
                }
            }))
        }
    }

    private fun xbVareventEventJson(event: VareventEngine.EventDescriptor): JsonObject = buildJsonObject {
        put("order", event.order)
        put("id", event.id)
        put("condition", event.condition ?: "")
        put("blocks", event.blockIndex)
        put("blockIndex", event.blockIndex)
        put("actions", JsonObject(event.actions.mapValues { JsonPrimitive(it.value) }))
    }

    private suspend fun handleXbGetVar(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
        activeChat: ChatId?,
    ): DomainResult<ScriptExecutionResult> {
        val request = xbRequestObject(args, named)
        val path = xbFieldString(named, request, "path", "name", "key")
            ?: args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return validation("xbgetvar_path_required", "/xbgetvar 需要变量路径")
        val yamlMode = xbBoolField(named, request, "yaml", false) ||
            xbFieldString(named, request, "format")?.equals("yaml", true) == true
        val resolver = resolvedResolver
        val scope = xbScope(context, named, activeChat)
        if (resolver != null && scope != null) {
            val epoch = context.scopeEpoch
            val result = if (yamlMode) {
                resolver.xbgetvarYaml(scope, epoch, path, xbBoolField(named, request, "yamlIdx", false))
            } else {
                resolver.xbgetvar(scope, epoch, path)
            }
            return when (result) {
                is DomainResult.Err -> result
                is DomainResult.Ok -> {
                    val payload = buildJsonObject {
                        put("ok", true)
                        put("path", path)
                        put("text", result.value)
                    }
                    ok(result.value, RawJsonDocument.fromJsonObject(payload))
                }
            }
        }
        val root = (request?.get("variables") as? JsonObject) ?: (context.variables.root as? JsonObject) ?: JsonObject(emptyMap())
        val value = XiaobaiVarResolver.resolveInRoot(root, path)
        if (value == null) {
            val payload = buildJsonObject {
                put("ok", true)
                put("path", path)
                put("value", JsonNull)
                put("text", "")
            }
            return ok("", RawJsonDocument.fromJsonObject(payload))
        }
        val output = if (yamlMode) value.toString() else XiaobaiVarResolver.compactValue(value)
        val payload = buildJsonObject {
            put("ok", true)
            put("path", path)
            put("value", value)
            put("text", output)
        }
        return ok(output, RawJsonDocument.fromJsonObject(payload))
    }

    private suspend fun handleXbSetVar(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
        activeChat: ChatId?,
    ): DomainResult<ScriptExecutionResult> {
        val request = xbRequestObject(args, named)
        val pathFromNamed = named["path"]?.takeIf { it.isNotBlank() }
        val requestPath = request?.xbStr("path")?.takeIf { it.isNotBlank() }
        val path = pathFromNamed ?: requestPath ?: args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return validation("xbsetvar_path_required", "/xbsetvar 需要变量路径")
        val positionalValue = if (pathFromNamed != null || requestPath != null) args.joinToString(" ") else args.drop(1).joinToString(" ")
        val explicitValue: JsonElement? = when {
            request != null && request.containsKey("value") -> request["value"]
            named.containsKey("json") -> runCatching { Json.parseToJsonElement(named["json"].orEmpty()) }.getOrNull() ?: xbParseScalar(named["json"].orEmpty())
            named.containsKey("value") -> xbParseScalar(named["value"].orEmpty())
            positionalValue.isNotBlank() -> xbParseScalar(positionalValue)
            !context.input.isNullOrBlank() -> xbParseScalar(context.input!!)
            else -> null
        }
        val value = explicitValue ?: return validation("xbsetvar_value_required", "/xbsetvar 需要写入值")
        val resolver = resolvedResolver
            ?: return validation("xiaobai_vars_service_unavailable", "/xbsetvar 需要可用的变量仓库服务")
        val scope = xbScope(context, named, activeChat)
            ?: return validation("scope_required", "/xbsetvar 需要作用域编号或活跃聊天")
        val result = resolver.xbsetvar(scope, context.scopeEpoch, path, value)
        if (result is DomainResult.Err) return result
        val value2 = (result as DomainResult.Ok).value
        val payload = buildJsonObject {
            put("ok", true)
            put("path", value2.path)
            put("previous", value2.previous ?: JsonNull)
            put("current", value2.current)
            put("revision", value2.revision)
        }
        return xbOkJson(payload)
    }

    private fun handleXbState2Rebuild(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
    ): DomainResult<ScriptExecutionResult> {
        val inputJson = context.input?.trim()?.takeIf { it.startsWith("{") }
            ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }
        val request = xbRequestObject(args, named) ?: inputJson
        val engine = resolvedState2
        val initialState = xbJsonObjectField(named, request, "initialState", "state") ?: JsonObject(emptyMap())
        val guardsRaw = xbJsonArrayField(named, request, "guards")
        val guards = engine.parseGuards(guardsRaw)
        val recordsRaw = xbJsonArrayField(named, request, "records", "messages")
        val records = mutableListOf<State2RebuildRecord>()
        if (recordsRaw != null) {
            recordsRaw.forEachIndexed { index, item ->
                when (item) {
                    is JsonObject -> {
                        val messageId = item.xbStr("messageId") ?: item.xbStr("id") ?: ("message-" + index)
                        val opsRaw = item["operations"] as? JsonArray ?: item["ops"] as? JsonArray
                        val operations = opsRaw?.let { ops ->
                            engine.parseBlock(JsonObject(mapOf("updates" to ops)).toString()).orEmpty()
                        } ?: emptyList()
                        val floor = (item["floor"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: -1
                        records += State2RebuildRecord(
                            messageId = messageId,
                            swipeId = item.xbStr("swipeId") ?: "0",
                            floor = floor,
                            text = item.xbStr("text") ?: item.xbStr("content") ?: "",
                            operations = operations,
                        )
                    }
                    is JsonPrimitive -> records += State2RebuildRecord(messageId = "message-" + index, text = item.content)
                    else -> Unit
                }
            }
        }
        if (records.isEmpty()) {
            val text = named["text"]?.takeIf { it.isNotBlank() }
                ?: request?.xbStr("text")?.takeIf { it.isNotBlank() }
                ?: context.input?.takeUnless { it.trim().startsWith("{") }?.takeIf { it.isNotBlank() }
                ?: args.joinToString(" ").takeIf { it.isNotBlank() }
            if (!text.isNullOrBlank()) {
                records += State2RebuildRecord(messageId = named["messageId"] ?: request?.xbStr("messageId") ?: "message-1", text = text)
            }
        }
        val preview = engine.previewRebuild(initialState, guards, records)
        if (preview is DomainResult.Err) return preview
        val p = (preview as DomainResult.Ok).value
        val payload = buildJsonObject {
            put("ok", true)
            put("before", p.before)
            put("after", p.after)
            put("steps", JsonArray(p.steps.map { step ->
                buildJsonObject {
                    put("messageId", step.messageId)
                    put("swipeId", step.swipeId)
                    put("operationCount", step.operationCount)
                    put("appliedCount", step.appliedCount)
                    put("rejectedCount", step.rejectedCount)
                    put("changedPaths", JsonArray(step.changedPaths.map { JsonPrimitive(it) }))
                    put("diagnostics", JsonArray(step.diagnostics.map { JsonPrimitive(it) }))
                    put("after", step.after)
                }
            }))
            put("diffs", JsonArray(p.diffs.map { xbDiffJson(it) }))
            put("diagnostics", JsonArray(p.diagnostics.map { JsonPrimitive(it) }))
        }
        return xbOkJson(payload)
    }

    private fun handleXbState3Eval(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
    ): DomainResult<ScriptExecutionResult> {
        val inputJson = context.input?.trim()?.takeIf { it.startsWith("{") }
            ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }
        val request = xbRequestObject(args, named) ?: inputJson
        val engine = resolvedState3
        val definitionFromRequest = request?.get("definition")
        val compiled: DomainResult<State3Definition> = when {
            definitionFromRequest is JsonObject -> engine.compileDefinition(definitionFromRequest)
            definitionFromRequest is JsonPrimitive && !definitionFromRequest.contentOrNull.isNullOrBlank() ->
                engine.compileDefinition(definitionFromRequest.contentOrNull!!)
            named["definition"]?.isNotBlank() == true -> {
                val raw = named["definition"]!!.trim()
                val obj = if (raw.startsWith("{")) runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject else null
                if (obj != null) engine.compileDefinition(obj) else engine.compileDefinition(raw)
            }
            definitionFromRequest != null && definitionFromRequest !is JsonNull -> engine.compileDefinition(definitionFromRequest.toString())
            else -> return validation("xb_state3_definition_required", "/xb-state3-eval 需要状态 3 定义 definition")
        }
        if (compiled is DomainResult.Err) return compiled
        val def = (compiled as DomainResult.Ok).value
        val state = xbJsonObjectField(named, request, "state") ?: JsonObject(emptyMap())
        val action = (named["action"] ?: request?.xbStr("action"))?.lowercase()
        val expression = xbFieldString(named, request, "expression", "expr")
        val event = xbFieldString(named, request, "event") ?: "turn"
        return when (action) {
            "compile" -> xbOkJson(xbDefinitionSummary(def))
            "init", "initialize" -> {
                val init = engine.initializeState(def)
                if (init is DomainResult.Err) return init
                val initial = (init as DomainResult.Ok).value
                xbOkJson(buildJsonObject {
                    put("ok", true)
                    put("state", initial)
                    put("view", engine.projectHostView(initial, def))
                })
            }
            "view" -> {
                val target = if (state.isEmpty()) (engine.initializeState(def) as? DomainResult.Ok)?.value ?: JsonObject(emptyMap()) else state
                xbOkJson(buildJsonObject {
                    put("ok", true)
                    put("view", engine.projectHostView(target, def))
                })
            }
            "expr", "eval", "evaluate" -> {
                if (expression.isNullOrBlank()) return validation("xb_state3_expression_required", "/xb-state3-eval expression 需要表达式")
                val evaluated = engine.evaluateExpression(expression, state, def)
                if (evaluated is DomainResult.Err) return evaluated
                xbOkJson(buildJsonObject {
                    put("ok", true)
                    put("expression", expression)
                    put("value", (evaluated as DomainResult.Ok).value)
                })
            }
            null, "settle" -> {
                if (action == null && !expression.isNullOrBlank()) {
                    val evaluated = engine.evaluateExpression(expression, state, def)
                    if (evaluated is DomainResult.Err) return evaluated
                    return xbOkJson(buildJsonObject {
                        put("ok", true)
                        put("expression", expression)
                        put("value", (evaluated as DomainResult.Ok).value)
                    })
                }
                val settled = engine.settle(state, def, event)
                if (settled is DomainResult.Err) return settled
                val r = (settled as DomainResult.Ok).value
                xbOkJson(buildJsonObject {
                    put("ok", r.valid)
                    put("definitionId", r.definitionId)
                    put("event", r.event)
                    put("changed", r.changed)
                    put("valid", r.valid)
                    put("appliedRules", JsonArray(r.appliedRules.map { JsonPrimitive(it) }))
                    put("diagnostics", JsonArray(r.diagnostics.map { xbDiagnosticJson(it) }))
                    put("fields", JsonArray(r.fields.map { xbFieldViewJson(it) }))
                    put("before", r.before)
                    put("after", r.after)
                    put("diffs", JsonArray(r.diffs.map { xbDiffJson(it) }))
                    put("view", engine.projectHostView(r.after, def))
                })
            }
            else -> validation("xb_state3_unknown_action", "未知的状态 3 操作：" + action)
        }
    }

    private fun handleXbVarDiff(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
    ): DomainResult<ScriptExecutionResult> {
        val inputJson = context.input?.trim()?.takeIf { it.startsWith("{") }
            ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }
        val request = xbRequestObject(args, named) ?: inputJson
        val before: JsonElement? = request?.get("before")
            ?: named["before"]?.let { xbParseJson(it) }
            ?: args.getOrNull(0)?.let { xbParseJson(it) }
        val after: JsonElement? = request?.get("after")
            ?: named["after"]?.let { xbParseJson(it) }
            ?: args.getOrNull(1)?.let { xbParseJson(it) }
        if (before == null || after == null) {
            return validation("xb_var_diff_input_required", "/xb-var-diff 需要 before 与 after")
        }
        val includeUnchanged = xbBoolField(named, request, "includeUnchanged", false)
        val diffs = XiaobaiStateDiff.compute(before, after, includeUnchanged)
        val payload = buildJsonObject {
            put("ok", true)
            put("count", diffs.size)
            put("diffs", JsonArray(diffs.map { xbDiffJson(it) }))
            put("lines", JsonArray(diffs.map { JsonPrimitive(XiaobaiStateDiff.describe(it)) }))
        }
        return xbOkJson(payload)
    }

    private fun handleXbVarevent(
        args: List<String>,
        named: Map<String, String>,
        context: ScriptCommandContext,
    ): DomainResult<ScriptExecutionResult> {
        val modes = setOf("parse", "test", "dryrun", "format", "serialize", "actions", "apply")
        val inputJson = context.input?.trim()?.takeIf { it.startsWith("{") }
            ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }
        val explicitMode = (named["action"] ?: named["mode"] ?: inputJson?.xbStr("action"))?.lowercase()?.takeIf { it in modes }
        val firstArg = args.firstOrNull()?.lowercase()
        val mode = explicitMode ?: if (firstArg in modes) firstArg!! else "test"
        val sourceFromArgs = if (firstArg in modes) args.drop(1).joinToString(" ") else args.joinToString(" ")
        val source = named["source"]?.takeIf { it.isNotBlank() }
            ?: inputJson?.xbStr("source")?.takeIf { it.isNotBlank() }
            ?: sourceFromArgs.takeIf { it.isNotBlank() }
            ?: context.input?.takeUnless { it.trim().startsWith("{") }.orEmpty()
        val values = (inputJson?.get("values") as? JsonObject)
            ?: xbJsonObjectField(named, inputJson, "values")
            ?: JsonObject(emptyMap())
        return when (mode) {
            "parse" -> {
                val parsed = vareventEngine.parse(source)
                xbOkJson(buildJsonObject {
                    put("ok", true)
                    put("count", parsed.size)
                    put("blocks", parsed.blocks.size)
                    put("events", JsonArray(parsed.map { xbVareventEventJson(it) }))
                })
            }
            "format", "serialize" -> {
                val eventsRaw = named["events"]?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonArray }
                    ?: (inputJson?.get("events") as? JsonArray)
                    ?: (if (source.trim().startsWith("[")) runCatching { Json.parseToJsonElement(source.trim()) }.getOrNull() as? JsonArray else null)
                    ?: return validation("xb_varevent_events_required", "/xb-varevent format 需要事件数组")
                val events = eventsRaw.mapIndexedNotNull { index, item ->
                    val obj = item as? JsonObject ?: return@mapIndexedNotNull null
                    val actions = LinkedHashMap<String, String>()
                    (obj["actions"] as? JsonObject)?.forEach { (key, value) ->
                        (value as? JsonPrimitive)?.contentOrNull?.let { actions[key] = it }
                    }
                    if (obj.containsKey("display") && !actions.containsKey("display")) {
                        (obj["display"] as? JsonPrimitive)?.contentOrNull?.let { actions["display"] = it }
                    }
                    VareventEngine.EventDescriptor(
                        order = (obj["order"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: index,
                        id = obj.xbStr("id") ?: ("event" + (index + 1)),
                        condition = obj.xbStr("condition"),
                        variableTargets = emptyList(),
                        actions = actions,
                        rawPayload = "",
                        blockIndex = (obj["blockIndex"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
                    )
                }
                val block = vareventEngine.formatVareventBlock(events)
                val reparsed = vareventEngine.parse(block)
                xbOkJson(buildJsonObject {
                    put("ok", true)
                    put("block", block)
                    put("roundtripCount", reparsed.size)
                })
            }
            "actions", "apply" -> {
                val dry = vareventEngine.dryRun(source) { path -> XiaobaiVarResolver.resolveInRoot(values, path) }
                if (dry is DomainResult.Err) return dry
                val result = (dry as DomainResult.Ok).value
                val initialState = xbJsonObjectField(named, inputJson, "state") ?: JsonObject(emptyMap())
                val applied = vareventEngine.applyActions(result.actions, initialState, resolvedState2)
                xbOkJson(buildJsonObject {
                    put("ok", true)
                    put("display", result.display ?: "")
                    put("displays", JsonArray(applied.displays.map { JsonPrimitive(it) }))
                    put("slashCommands", JsonArray(applied.slashCommands.map { JsonPrimitive(it) }))
                    put("setvarPaths", JsonArray(applied.setvarPaths.map { JsonPrimitive(it) }))
                    put("addvarPaths", JsonArray(applied.addvarPaths.map { JsonPrimitive(it) }))
                    put("state2Operations", JsonArray(applied.state2Operations.map { op ->
                        buildJsonObject {
                            put("op", op.type)
                            put("path", op.path)
                            op.value?.let { put("value", it) }
                        }
                    }))
                    put("state3Patches", JsonArray(applied.state3Patches.map { it }))
                    put("state", applied.state)
                    put("diagnostics", JsonArray(applied.diagnostics.map { JsonPrimitive(it) }))
                })
            }
            else -> {
                val dry = vareventEngine.dryRun(source) { path -> XiaobaiVarResolver.resolveInRoot(values, path) }
                if (dry is DomainResult.Err) return dry
                val result = (dry as DomainResult.Ok).value
                xbOkJson(buildJsonObject {
                    put("ok", true)
                    put("matched", result.winners.size)
                    put("display", result.display ?: "")
                    put("winners", JsonArray(result.winners.map { winner ->
                        buildJsonObject {
                            put("eventId", winner.event.id)
                            put("blockIndex", winner.event.blockIndex)
                            put("display", winner.display ?: "")
                            put("actions", JsonArray(winner.actions.map { xbActionJson(it) }))
                        }
                    }))
                    put("actions", JsonArray(result.actions.map { xbActionJson(it) }))
                    put("diagnostics", JsonArray(result.diagnostics.map { JsonPrimitive(it) }))
                })
            }
        }
    }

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
