package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

enum class TavernGenerateMode { GENERATE, GENERATE_RAW }

data class TavernGenerateImage(
    val mimeType: String = "image/png",
    val base64: String,
    val fileName: String = "image.png",
)

data class TavernCustomApiConfig(
    val proxyPreset: String? = null,
    val apiUrl: String? = null,
    val key: String? = null,
    val model: String? = null,
    val source: String? = null,
    val maxTokens: Int? = null,
    val temperature: Double? = null,
    val frequencyPenalty: Double? = null,
    val presencePenalty: Double? = null,
    val topP: Double? = null,
    val topK: Int? = null,
    val customIncludeBody: JsonObject? = null,
    val customIncludeHeaders: JsonObject? = null,
)

data class TavernGeneratePrompt(
    val role: String? = null,
    val content: String? = null,
    val placeholder: String? = null,
    val images: List<TavernGenerateImage> = emptyList(),
)

data class TavernToolSpec(
    val name: String,
    val description: String = "",
    val parameters: JsonObject = JsonObject(mapOf("type" to JsonPrimitive("object"))),
)

data class TavernToolChoice(val mode: String, val name: String? = null)

/** Fully parsed generation request handed to the host-provided generation pipeline. */
data class TavernGenerateRequest(
    val generationId: String,
    val mode: TavernGenerateMode,
    val frameId: String,
    val runtimeId: String,
    val scopeEpoch: Long,
    val chatId: ChatId?,
    val presetName: String?,
    val userInput: String?,
    val images: List<TavernGenerateImage>,
    val shouldStream: Boolean,
    val shouldSilence: Boolean,
    val shouldReturnReasoning: Boolean,
    val maxChatHistory: Int?,
    val overrides: JsonObject?,
    val injects: List<TavernPromptInjection>,
    val orderedPrompts: List<TavernGeneratePrompt>,
    val systemPrompt: String?,
    val customApi: TavernCustomApiConfig?,
    val tools: List<TavernToolSpec>,
    val toolChoice: TavernToolChoice?,
    val jsonSchema: JsonObject?,
)

data class TavernGenerateEvent(
    val type: String,
    val text: String = "",
    val callId: String? = null,
    val name: String? = null,
    val argumentsDelta: String = "",
    val finishReason: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("type", type)
        put("text", text)
        callId?.let { put("call_id", it) }
        name?.let { put("name", it) }
        if (argumentsDelta.isNotEmpty()) put("arguments_delta", argumentsDelta)
        finishReason?.let { put("finish_reason", it) }
    }
}

/**
 * Pure-JVM generation port. The app module implements this with LlmClient/ModelConfigResolver/ToolCallingLoop;
 * tests can plug a deterministic fake. Stream deltas are forwarded through onEvent.
 */
interface TavernGeneratePort {
    suspend fun generate(request: TavernGenerateRequest, onEvent: suspend (TavernGenerateEvent) -> Unit): DomainResult<JsonElement>
    suspend fun stop(generationId: String): Boolean = false
    suspend fun stopAll(): Int = 0
    suspend fun getModelList(customApi: TavernCustomApiConfig?): DomainResult<List<String>> = DomainResult.Ok(emptyList())
}

/** Tavern Helper generate/generateRaw orchestration (P1-05): parsing, streaming events, id tracking and cancellation. */
class TavernGenerateApiService(
    private val port: TavernGeneratePort? = null,
    private val eventSink: (suspend (frameId: String, scopeEpoch: Long, event: TavernGenerateEvent, request: TavernGenerateRequest) -> Unit)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val maxConcurrent: Int = 16,
    private val generationIdProvider: () -> String = { "gen-" + java.util.UUID.randomUUID().toString().replace("-", "").take(12) },
) {
    private class ActiveGeneration(val id: String, val deferred: CompletableDeferred<DomainResult<JsonElement>>) {
        var job: Job? = null
    }

    private val active = ConcurrentHashMap<String, ActiveGeneration>()

    @Volatile
    var lastGenerationId: String? = null
        private set

    val activeCount: Int get() = active.size

    suspend fun generate(params: JsonObject, context: TavernCallContext): DomainResult<JsonElement> =
        runGeneration(params, TavernGenerateMode.GENERATE, context)

    suspend fun generateRaw(params: JsonObject, context: TavernCallContext): DomainResult<JsonElement> =
        runGeneration(params, TavernGenerateMode.GENERATE_RAW, context)

    suspend fun handle(operation: String, params: JsonObject, context: TavernCallContext): DomainResult<JsonElement> {
        return when (operation) {
            "generate" -> generate(params, context)
            "generateRaw" -> generateRaw(params, context)
            "stopGenerationById" -> {
                val id = params.optString("id", "generation_id", "generationId")
                    ?: return jsonFailValidation("missing_generation_id", "generation id is required")
                DomainResult.Ok(JsonPrimitive(stopGenerationById(id)))
            }
            "stopAllGeneration" -> DomainResult.Ok(JsonObject(mapOf("stopped" to JsonPrimitive(stopAllGeneration()))))
            "getLastGenerationId" -> DomainResult.Ok(lastGenerationId?.let(::JsonPrimitive) ?: JsonNull)
            "getModelList" -> {
                val port = port ?: return jsonFailUnsupported("tavern.generate.getModelList")
                val custom = params.optObject("custom_api", "customApi")?.let(::parseCustomApi)
                when (val models = port.getModelList(custom)) {
                    is DomainResult.Err -> models
                    is DomainResult.Ok -> DomainResult.Ok(JsonArray(models.value.map(::JsonPrimitive)))
                }
            }
            else -> jsonFailUnsupported("tavern.generate." + operation)
        }
    }

    suspend fun stopGenerationById(id: String): Boolean {
        val entry = active.remove(id) ?: return false
        entry.job?.cancel(CancellationException("Generation stopped: " + id))
        if (!entry.deferred.isCompleted) entry.deferred.complete(DomainResult.Err(DomainError.Cancelled("Generation stopped: " + id)))
        runCatching { port?.stop(id) }
        return true
    }

    suspend fun stopAllGeneration(): Int {
        val entries = active.values.toList()
        active.clear()
        for (entry in entries) {
            entry.job?.cancel(CancellationException("Generation stopped: " + entry.id))
            if (!entry.deferred.isCompleted) entry.deferred.complete(DomainResult.Err(DomainError.Cancelled("Generation stopped: " + entry.id)))
        }
        runCatching { port?.stopAll() }
        return entries.size
    }

    suspend fun getModelList(customApi: TavernCustomApiConfig? = null): DomainResult<List<String>> =
        port?.getModelList(customApi) ?: jsonFailUnsupported("tavern.generate.getModelList")

    private suspend fun runGeneration(params: JsonObject, mode: TavernGenerateMode, context: TavernCallContext): DomainResult<JsonElement> {
        val generatePort = port ?: return jsonFailUnsupported(if (mode == TavernGenerateMode.GENERATE_RAW) "tavern.generateRaw" else "tavern.generate")
        val parsed = parseRequest(params, mode, context)
        val request = when (parsed) {
            is DomainResult.Err -> return parsed
            is DomainResult.Ok -> parsed.value
        }
        if (mode == TavernGenerateMode.GENERATE_RAW && request.orderedPrompts.isEmpty() && request.systemPrompt.isNullOrBlank() && request.userInput.isNullOrBlank()) {
            return jsonFailValidation("empty_prompt", "generateRaw requires ordered_prompts, system_prompt or user_input")
        }
        if (active.size >= maxConcurrent) {
            return jsonFailValidation("too_many_generations", "Too many concurrent generations are active")
        }
        val id = request.generationId.ifBlank { generationIdProvider() }
        val effective = if (id == request.generationId) request else request.copy(generationId = id)
        lastGenerationId = id
        val deferred = CompletableDeferred<DomainResult<JsonElement>>()
        val entry = ActiveGeneration(id, deferred)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = generatePort.generate(effective) { event ->
                    if (eventSink != null) {
                        try {
                            eventSink.invoke(context.frameId, context.scopeEpoch, event, effective)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                        }
                    }
                }
                if (!deferred.isCompleted) deferred.complete(result)
            } catch (cancelled: CancellationException) {
                if (!deferred.isCompleted) deferred.complete(DomainResult.Err(DomainError.Cancelled("Generation cancelled")))
                runCatching { eventSink?.invoke(context.frameId, context.scopeEpoch, TavernGenerateEvent("stopped"), effective) }
                throw cancelled
            } catch (failure: Throwable) {
                if (!deferred.isCompleted) {
                    deferred.complete(DomainResult.Err(DomainError.IntegrityFailed("generation_failed", failure.message ?: "Generation failed")))
                }
            } finally {
                active.remove(id, entry)
            }
        }
        entry.job = job
        active[id] = entry
        job.invokeOnCompletion { active.remove(id, entry) }
        job.start()
        return try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            job.cancel()
            throw cancelled
        }
    }

    private fun parseRequest(params: JsonObject, mode: TavernGenerateMode, context: TavernCallContext): DomainResult<TavernGenerateRequest> {
        val rawMaxHistory = params["max_chat_history"] ?: params["maxChatHistory"]
        val maxHistory = when {
            rawMaxHistory == null || rawMaxHistory is JsonNull -> null
            rawMaxHistory is JsonPrimitive && !rawMaxHistory.isString -> rawMaxHistory.intOrNull?.coerceAtLeast(0)
            rawMaxHistory is JsonPrimitive && rawMaxHistory.contentOrNull?.equals("all", true) == true -> null
            rawMaxHistory is JsonPrimitive -> rawMaxHistory.contentOrNull?.toIntOrNull()?.coerceAtLeast(0)
            else -> null
        }
        val injects = mutableListOf<TavernPromptInjection>()
        params.optArray("injects", "inject")?.forEachIndexed { index, element ->
            val parsed = TavernPromptInjection.parse(element, "gen-inject-" + index)
                ?: return DomainResult.Err(DomainError.Validation("invalid_inject", "Invalid inject entry at index " + index))
            injects += parsed
        }
        val promptList = mutableListOf<TavernGeneratePrompt>()
        params.optArray("ordered_prompts", "orderedPrompts")?.forEach { element ->
            when (element) {
                is JsonPrimitive -> element.contentOrNull?.let { promptList += TavernGeneratePrompt(placeholder = it) }
                is JsonObject -> {
                    val placeholder = element.optString("placeholder")
                    val role = element.optString("role")
                    val content = element.optString("content")
                    val images = parseImages(element["image"] ?: element["images"])
                    if (placeholder != null && role == null && content == null) {
                        promptList += TavernGeneratePrompt(placeholder = placeholder, images = images)
                    } else if (role != null || content != null || images.isNotEmpty()) {
                        promptList += TavernGeneratePrompt(role = role, content = content, images = images)
                    }
                }
                else -> Unit
            }
        }
        val tools = mutableListOf<TavernToolSpec>()
        params.optArray("tools")?.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            val function = obj.optObject("function") ?: obj
            val name = function.optString("name")?.takeIf { it.isNotBlank() } ?: return@forEach
            tools += TavernToolSpec(
                name = name,
                description = function.optString("description") ?: "",
                parameters = function.optObject("parameters") ?: JsonObject(mapOf("type" to JsonPrimitive("object"))),
            )
        }
        val toolChoice = when (val raw = params["tool_choice"] ?: params["toolChoice"]) {
            null, is JsonNull -> null
            is JsonPrimitive -> when (raw.contentOrNull?.lowercase()) {
                "auto" -> TavernToolChoice("auto")
                "none" -> TavernToolChoice("none")
                "required", "any" -> TavernToolChoice("required")
                else -> TavernToolChoice("auto")
            }
            is JsonObject -> {
                val fnName = raw.optObject("function")?.optString("name") ?: raw.optString("name")
                if (fnName != null) TavernToolChoice("named", fnName) else TavernToolChoice("auto")
            }
            else -> null
        }
        return DomainResult.Ok(TavernGenerateRequest(
            generationId = params.optString("generation_id", "generationId")?.takeIf { it.isNotBlank() } ?: "",
            mode = mode,
            frameId = context.frameId,
            runtimeId = context.runtimeId,
            scopeEpoch = context.scopeEpoch,
            chatId = context.chatId ?: params.optString("chat_id", "chatId")?.takeIf { it.isNotBlank() }?.let(::ChatId),
            presetName = params.optString("preset_name", "presetName"),
            userInput = params.optString("user_input", "userInput", "prompt", "content"),
            images = parseImages(params["image"] ?: params["images"]),
            shouldStream = params.optBoolean(false, "should_stream", "shouldStream", "stream"),
            shouldSilence = params.optBoolean(false, "should_silence", "shouldSilence"),
            shouldReturnReasoning = params.optBoolean(false, "should_return_reasoning", "shouldReturnReasoning"),
            maxChatHistory = maxHistory,
            overrides = params.optObject("overrides"),
            injects = injects,
            orderedPrompts = promptList,
            systemPrompt = params.optString("system_prompt", "systemPrompt"),
            customApi = params.optObject("custom_api", "customApi")?.let(::parseCustomApi),
            tools = tools,
            toolChoice = toolChoice,
            jsonSchema = params.optObject("json_schema", "jsonSchema"),
        ))
    }

    private fun parseImages(element: JsonElement?): List<TavernGenerateImage> {
        if (element == null || element is JsonNull) return emptyList()
        val list = if (element is JsonArray) element.toList() else listOf(element)
        return list.mapNotNull { item ->
            when (item) {
                is JsonPrimitive -> parseImageString(item.contentOrNull ?: return@mapNotNull null)
                is JsonObject -> {
                    val data = item.optString("base64", "data") ?: item.optString("url")?.let { url ->
                        if (url.startsWith("data:")) url.substringAfter(',', "") else null
                    } ?: return@mapNotNull null
                    val mime = item.optString("mime_type", "mimeType", "mime")
                        ?: if ((item.optString("url") ?: "").startsWith("data:")) (item.optString("url") ?: "").removePrefix("data:").substringBefore(';') else "image/png"
                    TavernGenerateImage(mime.ifBlank { "image/png" }, data, item.optString("file_name", "fileName", "name") ?: "image.png")
                }
                else -> null
            }
        }
    }

    private fun parseImageString(raw: String): TavernGenerateImage? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("data:")) {
            val header = trimmed.removePrefix("data:").substringBefore(',')
            val data = trimmed.substringAfter(',', "")
            if (data.isBlank()) return null
            val mime = header.substringBefore(';').ifBlank { "image/png" }
            return TavernGenerateImage(mime, data, "image.png")
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return null
        return TavernGenerateImage("image/png", trimmed, "image.png")
    }

    private fun parseCustomApi(obj: JsonObject): TavernCustomApiConfig = TavernCustomApiConfig(
        proxyPreset = obj.optString("proxy_preset", "proxyPreset")?.takeIf { it.isNotBlank() },
        apiUrl = obj.optString("apiurl", "api_url", "apiUrl")?.takeIf { it.isNotBlank() },
        key = obj.optString("key")?.takeIf { it.isNotBlank() },
        model = obj.optString("model")?.takeIf { it.isNotBlank() },
        source = obj.optString("source")?.takeIf { it.isNotBlank() },
        maxTokens = obj.optInt(null, "max_tokens", "maxTokens")?.takeIf { it > 0 },
        temperature = obj.optDouble(null, "temperature"),
        frequencyPenalty = obj.optDouble(null, "frequency_penalty", "frequencyPenalty"),
        presencePenalty = obj.optDouble(null, "presence_penalty", "presencePenalty"),
        topP = obj.optDouble(null, "top_p", "topP"),
        topK = obj.optInt(null, "top_k", "topK"),
        customIncludeBody = obj.optObject("custom_include_body", "customIncludeBody"),
        customIncludeHeaders = obj.optObject("custom_include_headers", "customIncludeHeaders"),
    )
}
