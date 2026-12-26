package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.*

/** One prompt injection registered through Tavern Helper's injectPrompts API. */
data class TavernPromptInjection(
    val id: String,
    val content: String,
    val position: String = "after",
    val depth: Int = 4,
    val role: String = "system",
    val shouldScan: Boolean = false,
    val ephemeral: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("content", content)
        put("position", position)
        put("depth", depth)
        put("role", role)
        put("should_scan", shouldScan)
        put("ephemeral", ephemeral)
    }

    companion object {
        fun normalizePosition(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "before" -> "before"
            "in_chat", "in-chat", "inchat", "chat" -> "chat"
            "none", "hidden" -> "none"
            "after", null, "" -> "after"
            else -> "after"
        }

        fun normalizeRole(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "user" -> "user"
            "assistant" -> "assistant"
            else -> "system"
        }

        fun parse(element: JsonElement, fallbackId: String): TavernPromptInjection? {
            val obj = element as? JsonObject ?: return null
            val content = obj.optString("content", "value", "text") ?: ""
            if (content.length > 200_000) return null
            return TavernPromptInjection(
                id = obj.optString("id")?.takeIf { it.isNotBlank() } ?: fallbackId,
                content = content,
                position = normalizePosition(obj.optString("position")),
                depth = (obj.optInt(4, "depth") ?: 4).coerceIn(0, 10_000),
                role = normalizeRole(obj.optString("role")),
                shouldScan = obj.optBoolean(false, "should_scan", "scan"),
                ephemeral = obj.optBoolean(false, "ephemeral"),
            )
        }
    }
}

/** Chat-scoped injection queue consumed by the prompt pipeline. */
interface TavernPromptInjectionSink {
    fun put(chatId: String, injection: TavernPromptInjection): TavernPromptInjection?
    fun list(chatId: String): List<TavernPromptInjection>
    fun remove(chatId: String, id: String): Boolean
    fun flush(chatId: String, id: String? = null): Int
    fun removeEphemeral(chatId: String): Int
}

/** Bounded in-memory fallback sink. The app wires StscriptPromptInjectionStore.shared through an adapter. */
class InMemoryTavernPromptInjectionSink(
    private val maxPerChat: Int = 128,
    private val maxContentChars: Int = 200_000,
) : TavernPromptInjectionSink {
    private val chats = ConcurrentHashMap<String, LinkedHashMap<String, TavernPromptInjection>>()
    private val lock = Any()

    override fun put(chatId: String, injection: TavernPromptInjection): TavernPromptInjection? {
        if (chatId.isBlank() || injection.id.isBlank() || injection.content.length > maxContentChars) return null
        synchronized(lock) {
            val entries = chats.getOrPut(chatId) { LinkedHashMap() }
            if (injection.id !in entries && entries.size >= maxPerChat) return null
            val stored = injection.copy(role = TavernPromptInjection.normalizeRole(injection.role), depth = injection.depth.coerceIn(0, 10_000))
            entries[stored.id] = stored
            return stored
        }
    }

    override fun list(chatId: String): List<TavernPromptInjection> = synchronized(lock) {
        chats[chatId]?.values?.toList().orEmpty()
    }

    override fun remove(chatId: String, id: String): Boolean = synchronized(lock) {
        val entries = chats[chatId] ?: return false
        val removed = entries.remove(id) != null
        if (entries.isEmpty()) chats.remove(chatId)
        removed
    }

    override fun flush(chatId: String, id: String?): Int = synchronized(lock) {
        if (chatId.isBlank()) return 0
        if (!id.isNullOrBlank()) return if (remove(chatId, id)) 1 else 0
        chats.remove(chatId)?.size ?: 0
    }

    override fun removeEphemeral(chatId: String): Int = synchronized(lock) {
        val entries = chats[chatId] ?: return 0
        val ids = entries.values.filter { it.ephemeral }.map { it.id }
        ids.forEach { entries.remove(it) }
        if (entries.isEmpty()) chats.remove(chatId)
        ids.size
    }
}

fun interface TavernMacroResolver {
    fun resolve(text: String, context: JsonObject?): String
}

/** Registered macro-like rule. JS callbacks are mirrored by pattern/flags or executed locally in the bootstrap. */
data class TavernMacroRule(
    val id: String,
    val pattern: String,
    val flags: String = "",
    val replacement: String = "",
)

class TavernMacroLikeRegistry {
    private val rules = LinkedHashMap<String, TavernMacroRule>()
    private val lock = Any()
    private val sequence = AtomicLong(0L)

    fun register(rule: TavernMacroRule): TavernMacroRule {
        val id = rule.id.takeIf { it.isNotBlank() } ?: "macro-like-" + sequence.incrementAndGet()
        val stored = rule.copy(id = id)
        synchronized(lock) {
            val existingKey = rules.values.firstOrNull { it.pattern == stored.pattern }?.id
            if (existingKey != null) rules.remove(existingKey)
            rules[id] = stored
        }
        return stored
    }

    fun unregister(id: String?, pattern: String? = null): Boolean = synchronized(lock) {
        val key = id?.takeIf { it.isNotBlank() }?.takeIf { rules.containsKey(it) }
            ?: pattern?.let { value -> rules.values.firstOrNull { it.pattern == value }?.id }
            ?: return false
        rules.remove(key) != null
    }

    fun list(): List<TavernMacroRule> = synchronized(lock) { rules.values.toList() }

    fun clear() = synchronized(lock) { rules.clear() }

    fun apply(text: String, context: JsonObject? = null): String {
        var output = text
        for (rule in list()) {
            val regex = compile(rule.pattern, rule.flags) ?: continue
            output = try {
                regex.replace(output) { match -> expandReplacement(rule.replacement, match) }
            } catch (_: Throwable) {
                output
            }
        }
        return output
    }

    private fun compile(pattern: String, flags: String): Regex? {
        val options = buildSet {
            if ('i' in flags) add(RegexOption.IGNORE_CASE)
            if ('m' in flags) add(RegexOption.MULTILINE)
            if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
        }
        return runCatching { Regex(pattern, options) }.getOrNull()
    }

    private fun expandReplacement(template: String, match: MatchResult): String {
        val raw = template.replace("{{match}}", "\u0000")
        val out = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch != '$' || i == raw.length - 1) { out.append(ch); i++; continue }
            val next = raw[i + 1]
            when {
                next == '$' -> { out.append('$'); i += 2 }
                next == '&' -> { out.append(match.value); i += 2 }
                next in '0'..'9' -> {
                    var count = 1
                    var digits = next.digitToInt()
                    if (i + 2 < raw.length && raw[i + 2] in '0'..'9' && (digits * 10 + raw[i + 2].digitToInt()) <= match.groupValues.lastIndex) {
                        digits = digits * 10 + raw[i + 2].digitToInt()
                        count = 2
                    }
                    out.append(match.groupValues.getOrElse(digits) { "" })
                    i += 1 + count
                }
                next == '<' -> {
                    val close = raw.indexOf('>', i + 2)
                    if (close > 0) {
                        val name = raw.substring(i + 2, close)
                        // Kotlin MatchResult has no named group lookup without pattern access; leave literally.
                        out.append(raw.substring(i, close + 1))
                        i = close + 1
                    } else { out.append(ch); i++ }
                }
                else -> { out.append(ch); i++ }
            }
        }
        return out.toString().replace("\u0000", match.value)
    }
}

data class TavernAudioTrack(val title: String, val url: String) {
    fun toJson(): JsonObject = buildJsonObject { put("title", title); put("url", url) }
}

data class TavernAudioSettings(
    val enabled: Boolean = true,
    val mode: String = "repeat_all",
    val muted: Boolean = false,
    val volume: Int = 100,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("enabled", enabled); put("mode", mode); put("muted", muted); put("volume", volume)
    }
}

data class TavernAudioState(
    val type: String,
    val playlist: List<TavernAudioTrack>,
    val src: String,
    val title: String,
    val playing: Boolean,
    val progress: Double,
    val settings: TavernAudioSettings,
) {
    fun currentJson(): JsonObject = buildJsonObject {
        put("src", src); put("title", title); put("playing", playing); put("progress", progress)
    }
}

/** Host port so later batches can replace the in-memory audio state machine with a real player. */
fun interface TavernAudioHostPort {
    fun onStateChanged(state: TavernAudioState)
}

/** Raw import/export bridge to host repositories. */
interface TavernRawImportPort {
    suspend fun importCharacter(name: String, bytes: ByteArray, fileName: String): DomainResult<JsonElement>
    suspend fun importWorldbook(name: String, content: String): DomainResult<Boolean>
    suspend fun importPreset(name: String, content: String): DomainResult<Boolean>
    suspend fun importTavernRegex(name: String, content: String): DomainResult<Boolean>
}

class TavernAudioStateMachine(private val host: TavernAudioHostPort? = null) {
    private val states = LinkedHashMap<String, MutableState>()
    private val lock = Any()

    private data class MutableState(
        var playlist: MutableList<TavernAudioTrack> = mutableListOf(),
        var src: String = "",
        var title: String = "",
        var playing: Boolean = false,
        var progress: Double = 0.0,
        var settings: TavernAudioSettings = TavernAudioSettings(),
    )

    private fun stateFor(type: String): MutableState = states.getOrPut(type) { MutableState() }

    fun snapshot(type: String): TavernAudioState = synchronized(lock) {
        val state = stateFor(type)
        TavernAudioState(type, state.playlist.toList(), state.src, state.title, state.playing, state.progress, state.settings)
    }

    fun play(type: String, title: String?, url: String): TavernAudioState = synchronized(lock) {
        val state = stateFor(type)
        val derivedTitle = title?.takeIf { it.isNotBlank() } ?: handleUrlToTitle(url)
        val existing = state.playlist.firstOrNull { it.title == derivedTitle || it.url == url }
        if (existing != null) {
            val index = state.playlist.indexOf(existing)
            state.playlist[index] = TavernAudioTrack(derivedTitle, url)
        } else {
            if (state.playlist.size >= MAX_PLAYLIST) state.playlist.removeAt(0)
            state.playlist += TavernAudioTrack(derivedTitle, url)
        }
        state.src = url
        state.title = derivedTitle
        state.progress = 0.0
        state.playing = true
        snapshot(type).also { host?.onStateChanged(it) }
    }

    fun pause(type: String): TavernAudioState = synchronized(lock) {
        stateFor(type).playing = false
        snapshot(type).also { host?.onStateChanged(it) }
    }

    fun stop(type: String): TavernAudioState = synchronized(lock) {
        val state = stateFor(type)
        state.playing = false
        state.progress = 0.0
        state.src = ""
        state.title = ""
        snapshot(type).also { host?.onStateChanged(it) }
    }

    fun replaceList(type: String, tracks: List<TavernAudioTrack>): List<TavernAudioTrack> = synchronized(lock) {
        val state = stateFor(type)
        state.playlist = tracks.takeLast(MAX_PLAYLIST).toMutableList()
        if (state.src.isNotEmpty() && state.playlist.none { it.url == state.src }) {
            state.src = ""
            state.title = ""
            state.playing = false
        }
        snapshot(type).let { host?.onStateChanged(it) }
        state.playlist.toList()
    }

    fun appendList(type: String, tracks: List<TavernAudioTrack>): List<TavernAudioTrack> = synchronized(lock) {
        val state = stateFor(type)
        tracks.forEach { track ->
            if (state.playlist.size >= MAX_PLAYLIST) state.playlist.removeAt(0)
            state.playlist += track
        }
        snapshot(type).let { host?.onStateChanged(it) }
        state.playlist.toList()
    }

    fun updateSettings(type: String, update: (TavernAudioSettings) -> TavernAudioSettings): TavernAudioState = synchronized(lock) {
        val state = stateFor(type)
        state.settings = update(state.settings)
        if (!state.settings.enabled || state.settings.muted) state.playing = false
        snapshot(type).also { host?.onStateChanged(it) }
    }

    companion object {
        const val MAX_PLAYLIST = 200
        fun handleUrlToTitle(url: String): String =
            url.substringAfterLast('/').substringBefore('?').substringBefore('#').substringBefore('.', url).ifBlank { url }
    }
}

/** Tavern Helper runtime/general-purpose API (P1-03). */
class TavernRuntimeApiService(
    private val injections: TavernPromptInjectionSink = InMemoryTavernPromptInjectionSink(),
    private val macroResolver: TavernMacroResolver? = null,
    private val macroRegistry: TavernMacroLikeRegistry = TavernMacroLikeRegistry(),
    audioHost: TavernAudioHostPort? = null,
    private val rawImport: TavernRawImportPort? = null,
    private val lastGenerationIdProvider: () -> String? = { null },
) {
    private val audio = TavernAudioStateMachine(audioHost)
    private val injectionSequence = AtomicLong(0L)

    val audioStateMachine: TavernAudioStateMachine get() = audio
    val macroRules: TavernMacroLikeRegistry get() = macroRegistry

    private fun chatKey(context: TavernCallContext, params: JsonObject): String =
        context.chatId?.value ?: params.optString("chat_id", "chatId")?.takeIf { it.isNotBlank() } ?: "default"

    suspend fun injectPrompts(
        chatId: String,
        prompts: List<JsonElement>,
        once: Boolean = false,
    ): DomainResult<List<TavernPromptInjection>> {
        if (chatId.isBlank()) return DomainResult.Err(DomainError.Validation("missing_chat_id", "chatId is required for prompt injection"))
        val stored = mutableListOf<TavernPromptInjection>()
        for ((index, element) in prompts.withIndex()) {
            val fallback = "th-inject-" + injectionSequence.incrementAndGet()
            val parsed = TavernPromptInjection.parse(element, fallback)
                ?: return DomainResult.Err(DomainError.Validation("invalid_injection_prompt", "Invalid prompt injection at index " + index))
            val effective = if (once) parsed.copy(ephemeral = true) else parsed
            val entry = injections.put(chatId, effective)
                ?: return DomainResult.Err(DomainError.Validation("injection_limit", "Prompt injection limit or content size exceeded"))
            stored += entry
        }
        return DomainResult.Ok(stored)
    }

    suspend fun uninjectPrompts(chatId: String, ids: List<String>): Int = ids.count { id -> injections.remove(chatId, id) }

    fun listInjections(chatId: String): List<TavernPromptInjection> = injections.list(chatId)

    fun flushInjections(chatId: String, id: String? = null): Int = injections.flush(chatId, id)

    fun removeEphemeralInjections(chatId: String): Int = injections.removeEphemeral(chatId)

    fun registerMacroLike(rule: TavernMacroRule): TavernMacroRule = macroRegistry.register(rule)

    fun unregisterMacroLike(id: String?, pattern: String? = null): Boolean = macroRegistry.unregister(id, pattern)

    fun substitudeMacros(text: String, context: JsonObject? = null): String {
        var output = text
        macroResolver?.let { resolver ->
            output = runCatching { resolver.resolve(output, context) }.getOrElse { output }
        }
        val charName = context?.optString("char", "character", "characterName") ?: ""
        val userName = context?.optString("user", "userName") ?: "You"
        val lastMessageId = context?.optString("lastMessageId") ?: "-1"
        val lastMessage = context?.optString("lastMessage") ?: ""
        val builtins = linkedMapOf(
            "char" to charName,
            "user" to userName,
            "lastMessageId" to lastMessageId,
            "lastmessage" to lastMessage,
        )
        for ((key, value) in builtins) {
            output = Regex("\\{\\{$key\\}\\}", RegexOption.IGNORE_CASE).replace(output) { value }
        }
        output = output.replace("{{newline}}", "\n", ignoreCase = true)
        return macroRegistry.apply(output, context)
    }

    fun replaceMacroLike(text: String, context: JsonObject? = null): String = macroRegistry.apply(text, context)

    fun getTavernHelperVersion(): String = HELPER_VERSION
    fun getTavernVersion(): String = TAVERN_VERSION
    fun getLastGenerationId(): String? = lastGenerationIdProvider()

    fun playAudio(type: String, title: String?, url: String): DomainResult<TavernAudioState> {
        if (url.isBlank()) return DomainResult.Err(DomainError.Validation("missing_audio_url", "audio.url is required"))
        return DomainResult.Ok(audio.play(type, title, url))
    }

    fun pauseAudio(type: String): TavernAudioState = audio.pause(type)
    fun stopAudio(type: String): TavernAudioState = audio.stop(type)
    fun getAudioList(type: String): List<TavernAudioTrack> = audio.snapshot(type).playlist
    fun getCurrentAudio(type: String): TavernAudioState = audio.snapshot(type)
    fun getAudioSettings(type: String): TavernAudioSettings = audio.snapshot(type).settings

    fun replaceAudioList(type: String, tracks: List<TavernAudioTrack>): List<TavernAudioTrack> = audio.replaceList(type, tracks)
    fun appendAudioList(type: String, tracks: List<TavernAudioTrack>): List<TavernAudioTrack> = audio.appendList(type, tracks)

    fun setAudioSettings(type: String, settings: JsonObject): TavernAudioState = audio.updateSettings(type) { current ->
        TavernAudioSettings(
            enabled = if ("enabled" in settings) settings.optBoolean(current.enabled, "enabled") else current.enabled,
            mode = settings.optString("mode") ?: current.mode,
            muted = if ("muted" in settings) settings.optBoolean(current.muted, "muted") else current.muted,
            volume = (settings.optInt(current.volume, "volume") ?: current.volume).coerceIn(0, 100),
        )
    }

    suspend fun importRawCharacter(name: String, content: String, fileName: String? = null): DomainResult<JsonElement> {
        val port = rawImport ?: return jsonFailUnsupported("tavern.runtime.importRawCharacter")
        val bytes = decodeRawContent(content)
            ?: return DomainResult.Err(DomainError.Validation("invalid_raw_character", "Character content is not valid base64 or JSON"))
        val targetName = name.trim().ifBlank { "character" }
        val looksJson = bytes.firstOrNull { !it.toInt().toChar().isWhitespace() }?.toInt() == '{'.code
        val inferredExtension = if (looksJson) ".json" else ".png"
        val resolvedFile = fileName?.takeIf { it.isNotBlank() }
            ?: if (targetName.contains('.')) targetName else targetName + inferredExtension
        return port.importCharacter(targetName, bytes, resolvedFile)
    }

    suspend fun importRawWorldbook(name: String, content: String): DomainResult<Boolean> {
        val port = rawImport ?: return jsonFailUnsupported("tavern.runtime.importRawWorldbook")
        if (content.isBlank()) return DomainResult.Err(DomainError.Validation("empty_worldbook", "Worldbook content is required"))
        return port.importWorldbook(name.trim().ifBlank { "worldbook" }, content)
    }

    suspend fun importRawPreset(name: String, content: String): DomainResult<Boolean> {
        val port = rawImport ?: return jsonFailUnsupported("tavern.runtime.importRawPreset")
        if (content.isBlank()) return DomainResult.Err(DomainError.Validation("empty_preset", "Preset content is required"))
        return port.importPreset(name.trim().ifBlank { "preset" }, content)
    }

    suspend fun importRawTavernRegex(name: String, content: String): DomainResult<Boolean> {
        val port = rawImport ?: return jsonFailUnsupported("tavern.runtime.importRawTavernRegex")
        val parsed = runCatching { Json.parseToJsonElement(content) as? JsonObject }.getOrNull()
            ?: return DomainResult.Ok(false)
        if ("findRegex" !in parsed && "find_regex" !in parsed) return DomainResult.Ok(false)
        return port.importTavernRegex(name.trim(), content)
    }

    suspend fun handle(operation: String, params: JsonObject, context: TavernCallContext): DomainResult<JsonElement> {
        return when (operation) {
            "injectPrompts" -> {
                val promptArray = params.optArray("prompts") ?: params["prompt"]?.let { JsonArray(listOf(it)) }
                    ?: return DomainResult.Err(DomainError.Validation("missing_prompts", "prompts is required"))
                val once = params.optBoolean(false, "once")
                injectPrompts(chatKey(context, params), promptArray, once).mapJson { list ->
                    JsonObject(linkedMapOf(
                        "ids" to JsonArray(list.map { JsonPrimitive(it.id) }),
                        "prompts" to JsonArray(list.map { it.toJson() }),
                    ))
                }
            }
            "uninjectPrompts" -> {
                val ids = params.optArray("ids")?.mapNotNull { it.asStringOrNull() }
                    ?: params.optString("id")?.let { listOf(it) } ?: emptyList()
                DomainResult.Ok(JsonObject(mapOf("removed" to JsonPrimitive(uninjectPrompts(chatKey(context, params), ids)))))
            }
            "listInjections" -> DomainResult.Ok(JsonArray(listInjections(chatKey(context, params)).map { it.toJson() }))
            "flushInjections" -> DomainResult.Ok(JsonObject(mapOf("removed" to JsonPrimitive(flushInjections(chatKey(context, params), params.optString("id"))))))
            "substitudeMacros", "substituteMacros" -> {
                val text = params.optString("text") ?: ""
                DomainResult.Ok(JsonPrimitive(substitudeMacros(text, params.optObject("context"))))
            }
            "replaceMacroLike" -> {
                val text = params.optString("text") ?: ""
                DomainResult.Ok(JsonPrimitive(replaceMacroLike(text, params.optObject("context"))))
            }
            "registerMacroLike" -> DomainResult.Ok(registerMacroFromParams(params))
            "unregisterMacroLike" -> DomainResult.Ok(JsonPrimitive(unregisterMacroLike(params.optString("id"), params.optString("pattern", "source"))))
            "listMacroLike" -> DomainResult.Ok(JsonArray(macroRegistry.list().map { rule ->
                JsonObject(mapOf("id" to JsonPrimitive(rule.id), "pattern" to JsonPrimitive(rule.pattern), "flags" to JsonPrimitive(rule.flags)))
            }))
            "getTavernHelperVersion" -> DomainResult.Ok(JsonPrimitive(getTavernHelperVersion()))
            "getTavernVersion" -> DomainResult.Ok(JsonPrimitive(getTavernVersion()))
            "getLastGenerationId" -> DomainResult.Ok(getLastGenerationId()?.let(::JsonPrimitive) ?: JsonNull)
            "playAudio" -> routeAudioPlay(params)
            "pauseAudio" -> routeAudioSimple(params, ::pauseAudio) { it.currentJson() }
            "stopAudio" -> routeAudioSimple(params, ::stopAudio) { it.currentJson() }
            "getAudioList" -> audioType(params)?.let { type -> DomainResult.Ok(JsonArray(getAudioList(type).map { it.toJson() })) }
                ?: DomainResult.Err(DomainError.Validation("invalid_audio_type", "Audio type must be bgm or ambient"))
            "getCurrentAudio" -> audioType(params)?.let { type -> DomainResult.Ok(getCurrentAudio(type).currentJson()) }
                ?: DomainResult.Err(DomainError.Validation("invalid_audio_type", "Audio type must be bgm or ambient"))
            "getAudioSettings" -> audioType(params)?.let { type -> DomainResult.Ok(getAudioSettings(type).toJson()) }
                ?: DomainResult.Err(DomainError.Validation("invalid_audio_type", "Audio type must be bgm or ambient"))
            "setAudioSettings" -> routeAudioSettings(params)
            "replaceAudioList" -> routeAudioList(params, replace = true)
            "appendAudioList" -> routeAudioList(params, replace = false)
            "importRawCharacter" -> {
                val name = params.optString("name") ?: "character"
                val content = params.optString("content", "content_base64", "base64")
                    ?: return DomainResult.Err(DomainError.Validation("missing_content", "content is required"))
                importRawCharacter(name, content, params.optString("file_name", "fileName"))
            }
            "importRawWorldbook" -> {
                val name = params.optString("name") ?: "worldbook"
                val content = params["content"]?.let { if (it is JsonObject || it is JsonArray) it.toString() else it.asStringOrNull() } ?: ""
                importRawWorldbook(name, content).mapJson { JsonPrimitive(it) }
            }
            "importRawPreset" -> {
                val name = params.optString("name") ?: "preset"
                val content = params["content"]?.let { if (it is JsonObject || it is JsonArray) it.toString() else it.asStringOrNull() } ?: ""
                importRawPreset(name, content).mapJson { JsonPrimitive(it) }
            }
            "importRawTavernRegex" -> {
                val name = params.optString("name") ?: "regex"
                val content = params["content"]?.let { if (it is JsonObject || it is JsonArray) it.toString() else it.asStringOrNull() } ?: ""
                importRawTavernRegex(name, content).mapJson { JsonPrimitive(it) }
            }
            else -> jsonFailUnsupported("tavern.runtime." + operation)
        }
    }

    private fun registerMacroFromParams(params: JsonObject): JsonObject {
        var source = params.optString("pattern", "source") ?: ""
        var flags = params.optString("flags") ?: ""
        when (val regex = params["regex"]) {
            is JsonObject -> {
                source = regex.optString("source") ?: source
                flags = regex.optString("flags") ?: flags
            }
            is JsonPrimitive -> {
                val raw = regex.contentOrNull ?: regex.content
                parseRegexLiteral(raw)?.let { parsed -> source = parsed.first; flags = parsed.second }
            }
            else -> Unit
        }
        val replacement = params.optString("replacement", "replace") ?: ""
        val rule = registerMacroLike(TavernMacroRule(params.optString("id") ?: "", source, flags, replacement))
        return JsonObject(mapOf("id" to JsonPrimitive(rule.id), "pattern" to JsonPrimitive(rule.pattern), "flags" to JsonPrimitive(rule.flags)))
    }

    private fun parseRegexLiteral(raw: String): Pair<String, String>? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("/")) return trimmed.takeIf { it.isNotEmpty() }?.let { it to "" }
        val lastSlash = trimmed.lastIndexOf('/')
        if (lastSlash <= 0) return null
        return trimmed.substring(1, lastSlash) to trimmed.substring(lastSlash + 1)
    }

    private fun audioType(params: JsonObject): String? =
        params.optString("type", "track_type")?.trim()?.lowercase()?.takeIf { it == "bgm" || it == "ambient" }

    private fun routeAudioPlay(params: JsonObject): DomainResult<JsonElement> {
        val type = audioType(params) ?: return DomainResult.Err(DomainError.Validation("invalid_audio_type", "Audio type must be bgm or ambient"))
        val audioObj = params.optObject("audio")
        val url = audioObj?.optString("url") ?: params.optString("url")
        val title = audioObj?.optString("title") ?: params.optString("title")
        if (url.isNullOrBlank()) return DomainResult.Err(DomainError.Validation("missing_audio_url", "audio.url is required"))
        return playAudio(type, title, url).mapJson { it.currentJson() }
    }

    private fun routeAudioSimple(params: JsonObject, action: (String) -> TavernAudioState, render: (TavernAudioState) -> JsonObject): DomainResult<JsonElement> {
        val type = audioType(params) ?: return DomainResult.Err(DomainError.Validation("invalid_audio_type", "Audio type must be bgm or ambient"))
        return DomainResult.Ok(render(action(type)))
    }

    private fun routeAudioSettings(params: JsonObject): DomainResult<JsonElement> {
        val type = audioType(params) ?: return DomainResult.Err(DomainError.Validation("invalid_audio_type", "Audio type must be bgm or ambient"))
        val settings = params.optObject("settings") ?: params
        val state = setAudioSettings(type, settings)
        val merged = LinkedHashMap<String, JsonElement>(state.currentJson())
        state.settings.toJson().forEach { (key, value) -> merged[key] = value }
        return DomainResult.Ok(JsonObject(merged))
    }

    private fun routeAudioList(params: JsonObject, replace: Boolean): DomainResult<JsonElement> {
        val type = audioType(params) ?: return DomainResult.Err(DomainError.Validation("invalid_audio_type", "Audio type must be bgm or ambient"))
        val list = params.optArray("audio_list", "list", "audio") ?: JsonArray(emptyList())
        val tracks = list.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val url = obj.optString("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = obj.optString("title")?.takeIf { it.isNotBlank() } ?: TavernAudioStateMachine.handleUrlToTitle(url)
            TavernAudioTrack(title, url)
        }
        val result = if (replace) replaceAudioList(type, tracks) else appendAudioList(type, tracks)
        return DomainResult.Ok(JsonArray(result.map { it.toJson() }))
    }

    private fun decodeRawContent(content: String): ByteArray? {
        val trimmed = content.trim()
        if (trimmed.startsWith("data:")) {
            val encoded = trimmed.substringAfter(',', "")
            return runCatching { Base64.getMimeDecoder().decode(encoded) }.getOrNull()
        }
        if (trimmed.startsWith("{")) return trimmed.toByteArray(Charsets.UTF_8)
        return runCatching { Base64.getMimeDecoder().decode(trimmed) }.getOrNull() ?: trimmed.toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val HELPER_VERSION = "4.8.0"
        const val TAVERN_VERSION = "1.12.0"
        fun newInjectionId(): String = UUID.randomUUID().toString().replace("-", "").take(12)
    }
}
