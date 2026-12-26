package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

class OkHttpLlmClient(
    private val configRepository: AiConfigRepository,
    private val secretStore: SecretStore,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder().build(),
    private val clock: Clock = object : Clock { override fun nowEpochMs() = System.currentTimeMillis() },
    private val mediaAttachmentStore: MediaAttachmentStore? = null,
    private val modelCatalogRegistry: ModelCatalogRegistry = ModelCatalogRegistry.defaultOffline(),
    private val requestLogRepository: RequestLogRepository? = null,
    private val recordRequestsProvider: () -> Boolean = { true },
) : LlmClient {
    private val httpClient = okHttpClient
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
        if (plan.status != PlanStatus.READY || plan.targets.isEmpty()) {
            emit(LlmStreamEvent.Failed(DomainError.LlmFailure(LlmErrorCode.UNCONFIGURED, retryable = false, allowCredentialFailover = false, message = plan.diagnosticMessage ?: "LLM is not configured")))
            return@flow
        }
        var attempts = 0
        var emittedObservable = false
        var lastFailure: DomainError.LlmFailure? = null
        for (target in plan.targets) {
            if (attempts++ >= max(1, plan.routingConfig.maxFailoverAttempts)) break
            var call: Call? = null
            val attemptStart = clock.nowEpochMs()
            var status: Int? = null
            var succeeded = false
            var errorCode: String? = null
            var requestPath = ""
            try {
                val prepared = prepareRequest(target, request)
                requestPath = prepared.url.encodedPath
                call = clientForRouting(plan.routingConfig).newCall(prepared)
                val response = executeCancellable(call)
                response.use {
                    status = response.code
                    if (!response.isSuccessful) {
                        val failure = mapHttpFailure(response.code, response.body?.string())
                        lastFailure = failure
                        errorCode = failure.llmCode.name
                        if (!emittedObservable && failure.retryable) return@use
                        emit(LlmStreamEvent.Failed(failure))
                        return@flow
                    }
                    val result = if (request.stream) {
                        parseStream(target, response) { event ->
                            if (isObservable(event)) emittedObservable = true
                            emit(event)
                        }
                    } else {
                        parseNonStreaming(target, response) { event ->
                            if (isObservable(event)) emittedObservable = true
                            emit(event)
                        }
                    }
                    if (result != null) {
                        if (result is LlmStreamEvent.Failed) {
                            lastFailure = result.error
                            errorCode = result.error.llmCode.name
                            if (!emittedObservable && result.error.retryable) return@use
                            emit(result)
                            return@flow
                        }
                        succeeded = result is LlmStreamEvent.Completed
                        emit(result)
                    } else {
                        succeeded = true
                    }
                    return@flow
                }
            } catch (cancelled: CancellationException) {
                errorCode = LlmErrorCode.CANCELLED.name
                throw cancelled
            } catch (error: Throwable) {
                val failure = mapException(error)
                lastFailure = failure
                errorCode = failure.llmCode.name
                if (emittedObservable || !failure.retryable) {
                    emit(LlmStreamEvent.Failed(failure))
                    return@flow
                }
            } finally {
                call?.cancel()
                recordAttemptLog(target, requestPath, request.stream, status, attemptStart, succeeded, errorCode)
            }
        }
        emit(LlmStreamEvent.Failed(lastFailure ?: DomainError.LlmFailure(LlmErrorCode.PROVIDER_ERROR, retryable = false, allowCredentialFailover = false, message = "All LLM targets failed")))
    }

    override suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> = withContext(Dispatchers.IO) {
        val provider = configRepository.providers.value.firstOrNull { it.id == providerId }
            ?: return@withContext DomainResult.Err(DomainError.NotFound("provider", providerId.value, "Provider not found"))
        val key = secretStore.get(provider.secretRef)
        try {
            val remoteModels = fetchModelsInternal(provider, key?.unsafeReveal().orEmpty())
            DomainResult.Ok(remoteModels.map { modelCatalogRegistry.enrich(it, provider.id.value) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        } catch (error: IllegalArgumentException) {
            DomainResult.Err(DomainError.Validation("invalid_url", error.message ?: "Invalid provider base URL"))
        } catch (error: Throwable) {
            DomainResult.Err(mapException(error))
        }
    }

    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?): DomainResult<ConnectivityDiagnosticReport> = withContext(Dispatchers.IO) {
        val provider = configRepository.providers.value.firstOrNull { it.id == providerId }
            ?: return@withContext DomainResult.Err(DomainError.NotFound("provider", providerId.value, "Provider not found"))
        val dnsHost = try {
            provider.baseUrl.toHttpUrl().host
        } catch (error: IllegalArgumentException) {
            return@withContext DomainResult.Err(DomainError.Validation("invalid_url", error.message ?: "Invalid provider base URL"))
        }
        val activeClient = clientForRouting()
        val steps = ArrayList<DiagnosticStepResult>()
        val dnsStart = clock.nowEpochMs()
        try {
            activeClient.dns.lookup(dnsHost)
            steps += DiagnosticStepResult("dns", true, clock.nowEpochMs() - dnsStart, "DNS resolved")
        } catch (error: Throwable) {
            steps += DiagnosticStepResult("dns", false, clock.nowEpochMs() - dnsStart, (error.message ?: "DNS failed"), "Check DNS or host configuration")
            return@withContext DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, steps, false))
        }

        val key = secretStore.get(provider.secretRef)?.unsafeReveal().orEmpty()

        val modelsStart = clock.nowEpochMs()
        val models = try {
            val result = fetchModelsInternal(provider, key)
            steps += DiagnosticStepResult("tcp_tls", true, clock.nowEpochMs() - modelsStart, "Provider connection succeeded")
            steps += DiagnosticStepResult("auth_models", true, clock.nowEpochMs() - modelsStart, "Authentication and model endpoint succeeded")
            result
        } catch (error: Throwable) {
            val httpResponseReceived = error is HttpFailure || error is GoogleModels.HttpFailureException || error !is IOException
            steps += DiagnosticStepResult("tcp_tls", httpResponseReceived, clock.nowEpochMs() - modelsStart, if (httpResponseReceived) "Provider returned an HTTP response" else (error.message ?: "Transport failed"), if (httpResponseReceived) null else "Check TLS or connectivity")
            steps += DiagnosticStepResult("auth_models", false, 0, (error.message ?: "Model endpoint failed"), "Verify credentials and provider endpoint")
            steps += DiagnosticStepResult("generation_probe", false, 0, "Skipped because model discovery failed", "Resolve the provider model endpoint before probing generation")
            return@withContext DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, steps, false))
        }

        val probeModelId = modelId ?: models.firstOrNull()?.id
        if (probeModelId == null) {
            steps += DiagnosticStepResult("generation_probe", false, 0, "No model is available for the generation probe", "Add or select a provider model before running this probe")
            return@withContext DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, null, steps, false))
        }

        val probeStart = clock.nowEpochMs()
        val target = ResolvedExecutionTarget.of(
            PoolEntryId("diagnostic-probe"), provider.id, provider.kind, provider.baseUrl, provider.apiWireMode,
            probeModelId, provider.defaultHeaders, provider.additionalSensitiveHeaderNames, SecretMaterial.of(key),
            SamplingConfig.of(maxOutputTokens = 1),
        )
        val probeRequest = LlmRequest.of(
            "diagnostic-probe", listOf(LlmMessage("user", "Reply with one token.")), SamplingConfig.of(maxOutputTokens = 1), true,
        )
        try {
            val request = prepareRequest(target, probeRequest)
            activeClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw HttpFailure(response.code, response.body?.string())
                when (val result = parseStream(target, response) { }) {
                    is LlmStreamEvent.Completed -> steps += DiagnosticStepResult("generation_probe", true, clock.nowEpochMs() - probeStart, "Generation probe completed for $probeModelId")
                    is LlmStreamEvent.Failed -> steps += DiagnosticStepResult("generation_probe", false, clock.nowEpochMs() - probeStart, result.error.message, "Verify model access and generation settings")
                    else -> steps += DiagnosticStepResult("generation_probe", false, clock.nowEpochMs() - probeStart, "Provider returned no completed generation response", "Verify the provider streaming response")
                }
            }
        } catch (error: Throwable) {
            steps += DiagnosticStepResult("generation_probe", false, clock.nowEpochMs() - probeStart, mapException(error).message, "Verify model access and provider connectivity")
        }
        DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, probeModelId, steps, steps.all { it.passed }))
    }

    private suspend fun fetchModelsInternal(provider: AiProviderConfig, apiKey: String): List<RemoteModelInfo> = when (provider.kind) {
        ProviderKind.OPENAI_COMPATIBLE, ProviderKind.ANTHROPIC -> fetchJsonModels(provider, apiKey)
        ProviderKind.GEMINI -> fetchGeminiModels(provider, apiKey)
    }

    private suspend fun executeCancellable(call: Call): Response = kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
        continuation.invokeOnCancellation { call.cancel() }
    }

    private suspend fun prepareRequest(target: ResolvedExecutionTarget, request: LlmRequest): Request {
        val admitted = AttachmentBudgetAdmission.admit(request.messages, target.capabilities, mediaAttachmentStore)
        // AttachmentBudgetAdmission rebuilds LlmMessage without tool metadata; restore it positionally for tool calling.
        val admittedWithTools = admitted.mapIndexed { index, message ->
            val original = request.messages.getOrNull(index)
            if (original == null || (original.toolCalls.isEmpty() && original.toolCallId == null && original.thoughtSignature == null)) {
                message
            } else {
                message.copy(
                    toolCalls = original.toolCalls,
                    toolCallId = original.toolCallId,
                    thoughtSignature = original.thoughtSignature,
                )
            }
        }
        val preparedRequest = LlmRequest.of(
            request.sessionKey, admittedWithTools, request.samplingOverride, request.stream,
            request.tools, request.toolChoiceMode, request.toolChoiceName, request.reasoningEffort,
        )
        val url = when (target.providerKind) {
            ProviderKind.OPENAI_COMPATIBLE -> endpoint(target.baseUrl, "v1", if (target.apiWireMode == OpenAiWireMode.RESPONSES) "responses" else "chat/completions")
            ProviderKind.ANTHROPIC -> endpoint(target.baseUrl, "v1", "messages")
            ProviderKind.GEMINI -> {
                val action = if (request.stream) "streamGenerateContent" else "generateContent"
                val builder = endpoint(target.baseUrl, "v1beta", "models/${target.modelId}:$action").newBuilder()
                if (request.stream) builder.addQueryParameter("alt", "sse")
                if (target.apiKey.unsafeReveal().isNotEmpty()) builder.addQueryParameter("key", target.apiKey.unsafeReveal())
                builder.build()
            }
        }
        val body = when (target.providerKind) {
            ProviderKind.OPENAI_COMPATIBLE -> if (target.apiWireMode == OpenAiWireMode.RESPONSES) openAiResponsesBody(target, preparedRequest) else openAiChatBody(target, preparedRequest)
            ProviderKind.ANTHROPIC -> anthropicBody(target, preparedRequest)
            ProviderKind.GEMINI -> geminiBody(target, preparedRequest)
        }
        val requestBuilder = Request.Builder().url(url).post(body).headers(headers(target, target.apiKey.unsafeReveal(), includeAuth = true))
        if (target.providerKind == ProviderKind.ANTHROPIC) {
            requestBuilder.header("anthropic-version", "2023-06-01")
            val caching = target.sampling.anthropicPromptCaching
            if (caching.enabled) {
                val betaHeaders = mutableListOf("prompt-caching-2024-07-31")
                if (caching.normalizedTtl == "1h") betaHeaders += "extended-cache-ttl-2025-04-11"
                val existing = target.headers.entries
                    .filter { it.key.equals("anthropic-beta", ignoreCase = true) }
                    .flatMap { it.value.split(",") }
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val merged = (existing + betaHeaders).distinct().joinToString(",")
                if (merged.isNotEmpty()) {
                    requestBuilder.removeHeader("anthropic-beta")
                    requestBuilder.header("anthropic-beta", merged)
                }
            }
        }
        return requestBuilder.build()
    }

    private suspend fun parseNonStreaming(target: ResolvedExecutionTarget, response: Response, emitEvent: suspend (LlmStreamEvent) -> Unit): LlmStreamEvent? {
        val raw = response.body?.string().orEmpty()
        val root = runCatching { json.parseToJsonElement(raw) }.getOrElse {
            return failed(LlmErrorCode.PROTOCOL_ERROR, "Malformed JSON response", false)
        }
        val obj = root.objOrNull() ?: return failed(LlmErrorCode.PROTOCOL_ERROR, "Malformed JSON response", false)
        if (obj.hasNonNullError()) return failed(LlmErrorCode.PROVIDER_ERROR, formatProviderError(obj), false)
        val parsed = when (target.providerKind) {
            ProviderKind.OPENAI_COMPATIBLE -> {
                if (target.apiWireMode == OpenAiWireMode.RESPONSES) {
                    val events = mutableListOf<LlmStreamEvent>()
                    var toolIndex = 0
                    obj.arrayOrNull("output")?.forEach { item ->
                        val outputItem = item.objOrNull() ?: return@forEach
                        when (outputItem.stringOrNull("type")) {
                            "message" -> outputItem.arrayOrNull("content")?.forEach { part ->
                                val content = part.objOrNull() ?: return@forEach
                                when (content.stringOrNull("type")) {
                                    "output_text" -> events += LlmStreamEvent.TextDelta(content.stringOrNull("text").orEmpty())
                                    "reasoning_text", "summary_text" -> events += LlmStreamEvent.ThinkingDelta(content.stringOrNull("text").orEmpty())
                                }
                            }
                            "function_call" -> events += LlmStreamEvent.ToolCallDelta(toolIndex++, outputItem.stringOrNull("call_id") ?: outputItem.stringOrNull("id"), outputItem.stringOrNull("name"), outputItem.stringOrNull("arguments").orEmpty())
                        }
                    }
                    val usage = parseOpenAiResponsesUsage(obj.objOrNull("usage"))
                    Parsed(events, true, obj.stringOrNull("status"), usage)
                } else {
                    val choice = obj.arrayOrNull("choices")?.firstOrNull().objOrNull()
                    val message = choice?.objOrNull("message")
                    val events = mutableListOf<LlmStreamEvent>()
                    message?.stringOrNull("content")?.let { events += LlmStreamEvent.TextDelta(it) }
                    (message?.stringOrNull("reasoning_content") ?: message?.stringOrNull("reasoning"))?.let { events += LlmStreamEvent.ThinkingDelta(it) }
                    message?.arrayOrNull("tool_calls")?.forEachIndexed { index, call ->
                        val c = call.objOrNull() ?: return@forEachIndexed
                        val fn = c.objOrNull("function")
                        events += LlmStreamEvent.ToolCallDelta(index, c.stringOrNull("id"), fn?.stringOrNull("name"), fn?.stringOrNull("arguments").orEmpty())
                    }
                    val usage = parseOpenAiUsage(obj.objOrNull("usage"))
                    Parsed(events, true, choice?.stringOrNull("finish_reason"), usage, parseOpenAiLogprobs(choice?.objOrNull("logprobs")))
                }
            }
            ProviderKind.ANTHROPIC -> {
                val events = obj.arrayOrNull("content").orEmpty().flatMapIndexed { index, block ->
                    val item = block.objOrNull() ?: return@flatMapIndexed emptyList()
                    when (item.stringOrNull("type")) {
                        "text" -> listOf(LlmStreamEvent.TextDelta(item.stringOrNull("text").orEmpty()))
                        "thinking" -> listOf(LlmStreamEvent.ThinkingDelta(item.stringOrNull("thinking").orEmpty()))
                        "tool_use" -> listOf(LlmStreamEvent.ToolCallDelta(index, item.stringOrNull("id"), item.stringOrNull("name"), item["input"]?.toString().orEmpty()))
                        else -> emptyList()
                    }
                }
                val usage = parseAnthropicUsage(obj.objOrNull("usage"))
                Parsed(events, true, obj.stringOrNull("stop_reason"), usage)
            }
            ProviderKind.GEMINI -> parseGemini(target, root).copy(completed = true)
        }
        for (event in parsed.events) emitEvent(event)
        return LlmStreamEvent.Completed(target.providerId, target.poolEntryId, target.modelId, parsed.finishReason, parsed.usage, parsed.logprobs)
    }

    private suspend fun parseStream(target: ResolvedExecutionTarget, response: Response, emitEvent: suspend (LlmStreamEvent) -> Unit): LlmStreamEvent? {
        val source = response.body?.byteStream() ?: return failed(LlmErrorCode.INCOMPLETE_STREAM, "Empty stream", true)
        var completed = false
        var finishReason: String? = null
        var usage: TokenUsage? = null
        var streamFailure: LlmStreamEvent.Failed? = null
        val logprobs = ArrayList<LlmTokenLogprob>()
        val anthropicToolBlocks = HashMap<Int, AnthropicToolBlock>()
        val geminiToolIndex = intArrayOf(0)
        source.bufferedReader().useLines { lines ->
            var eventName: String? = null
            val data = StringBuilder()
            suspend fun flush() {
                if (data.isEmpty()) return
                val raw = data.toString()
                val result = parseEvent(target, eventName, raw, anthropicToolBlocks, geminiToolIndex)
                if (result.completed) {
                    completed = true
                    if (result.finishReason != null) finishReason = result.finishReason
                }
                result.usage?.let { current ->
                    val previous = usage
                    usage = TokenUsage(
                        current.promptTokens ?: previous?.promptTokens,
                        current.completionTokens ?: previous?.completionTokens,
                        current.totalTokens ?: previous?.totalTokens,
                        current.cacheCreationInputTokens ?: previous?.cacheCreationInputTokens,
                        current.cacheReadInputTokens ?: previous?.cacheReadInputTokens,
                    )
                }
                if (result.logprobs.isNotEmpty()) logprobs.addAll(result.logprobs)
                result.events.forEach {
                    if (it is LlmStreamEvent.Failed) streamFailure = it else emitEvent(it)
                }
                data.clear()
                eventName = null
            }
            for (line in lines) {
                when {
                    line.startsWith("event:") -> eventName = line.substringAfter(':').trim()
                    line.startsWith("data:") -> data.append(line.substringAfter(':').trim()).append('\n')
                    line.isBlank() -> flush()
                }
            }
            flush()
        }
        if (streamFailure != null) return streamFailure
        if (!completed) return failed(LlmErrorCode.INCOMPLETE_STREAM, "Provider stream ended before completion", true)
        return LlmStreamEvent.Completed(target.providerId, target.poolEntryId, target.modelId, finishReason, usage, logprobs.toList())
    }

    private data class Parsed(
        val events: List<LlmStreamEvent>,
        val completed: Boolean = false,
        val finishReason: String? = null,
        val usage: TokenUsage? = null,
        val logprobs: List<LlmTokenLogprob> = emptyList(),
    )
    private data class AnthropicToolBlock(val id: String?, val name: String?)

    private fun parseOpenAiUsage(usage: JsonObject?): TokenUsage? {
        if (usage == null) return null
        val cached = usage.objOrNull("prompt_tokens_details")?.intOrNull("cached_tokens")
            ?: usage.intOrNull("prompt_cache_hit_tokens")
        return TokenUsage(
            usage.intOrNull("prompt_tokens"),
            usage.intOrNull("completion_tokens"),
            usage.intOrNull("total_tokens"),
            cacheReadInputTokens = cached,
        )
    }

    private fun parseOpenAiResponsesUsage(usage: JsonObject?): TokenUsage? {
        if (usage == null) return null
        val cached = usage.objOrNull("input_tokens_details")?.intOrNull("cached_tokens")
        return TokenUsage(
            usage.intOrNull("input_tokens"),
            usage.intOrNull("output_tokens"),
            usage.intOrNull("total_tokens"),
            cacheReadInputTokens = cached,
        )
    }

    private fun parseAnthropicUsage(usage: JsonObject?): TokenUsage? {
        if (usage == null) return null
        return TokenUsage(
            usage.intOrNull("input_tokens"),
            usage.intOrNull("output_tokens"),
            null,
            cacheCreationInputTokens = usage.intOrNull("cache_creation_input_tokens"),
            cacheReadInputTokens = usage.intOrNull("cache_read_input_tokens"),
        )
    }

    private fun parseGeminiUsage(usage: JsonObject?): TokenUsage? {
        if (usage == null) return null
        return TokenUsage(
            usage.intOrNull("promptTokenCount"),
            usage.intOrNull("candidatesTokenCount"),
            usage.intOrNull("totalTokenCount"),
            cacheReadInputTokens = usage.intOrNull("cachedContentTokenCount"),
        )
    }

    private fun parseOpenAiLogprobs(element: JsonElement?): List<LlmTokenLogprob> {
        val content = (element as? JsonObject)?.arrayOrNull("content") ?: return emptyList()
        return content.mapNotNull { entry ->
            val obj = entry.objOrNull() ?: return@mapNotNull null
            val token = obj.stringOrNull("token") ?: return@mapNotNull null
            val logprob = (obj["logprob"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            val bytes = obj.arrayOrNull("bytes")?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
            val top = obj.arrayOrNull("top_logprobs").orEmpty().mapNotNull { topEntry ->
                val topObj = topEntry.objOrNull() ?: return@mapNotNull null
                val topToken = topObj.stringOrNull("token") ?: return@mapNotNull null
                val topLogprob = (topObj["logprob"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
                val topBytes = topObj.arrayOrNull("bytes")?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                LlmTopLogprob(topToken, topLogprob, topBytes)
            }
            LlmTokenLogprob(token, logprob, bytes, top)
        }
    }

    private fun parseEvent(
        target: ResolvedExecutionTarget,
        eventName: String?,
        rawData: String,
        anthropicToolBlocks: MutableMap<Int, AnthropicToolBlock>,
        geminiToolIndex: IntArray,
    ): Parsed {
        val data = rawData.trim()
        if (data == "[DONE]") return Parsed(emptyList(), true)
        val element = runCatching { json.parseToJsonElement(data) }.getOrElse { error -> return Parsed(listOf(failed(LlmErrorCode.PROTOCOL_ERROR, "Malformed SSE payload: ${error.message ?: data.take(200)}", false))) }
        val obj = element.objOrNull()
        if (eventName == "error" || obj?.stringOrNull("type") == "error" || obj?.hasNonNullError() == true) {
            return Parsed(listOf(failed(LlmErrorCode.PROVIDER_ERROR, formatProviderError(element), false)))
        }
        return when (target.providerKind) {
            ProviderKind.OPENAI_COMPATIBLE -> parseOpenAi(target, eventName, element)
            ProviderKind.ANTHROPIC -> parseAnthropic(target, eventName, element, anthropicToolBlocks)
            ProviderKind.GEMINI -> parseGemini(target, element, geminiToolIndex)
        }
    }

    private fun parseOpenAi(target: ResolvedExecutionTarget, event: String?, root: JsonElement): Parsed {
        val obj = root.objOrNull() ?: return Parsed(emptyList())
        if (obj.hasNonNullError()) {
            return Parsed(listOf(failed(LlmErrorCode.PROVIDER_ERROR, formatProviderError(obj), false)))
        }
        if (target.apiWireMode == OpenAiWireMode.RESPONSES) {
            val type = event ?: obj.stringOrNull("type")
            return when (type) {
                "response.output_text.delta" -> Parsed(listOf(LlmStreamEvent.TextDelta(obj.stringOrNull("delta").orEmpty())))
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> Parsed(listOf(LlmStreamEvent.ThinkingDelta(obj.stringOrNull("delta").orEmpty())))
                "response.output_item.added" -> {
                    val item = obj.objOrNull("item")
                    if (item?.stringOrNull("type") == "function_call") Parsed(listOf(LlmStreamEvent.ToolCallDelta(0, item.stringOrNull("call_id") ?: item.stringOrNull("id"), item.stringOrNull("name"), ""))) else Parsed(emptyList())
                }
                "response.function_call_arguments.delta" -> Parsed(listOf(LlmStreamEvent.ToolCallDelta(0, obj.stringOrNull("item_id"), obj.stringOrNull("name"), obj.stringOrNull("delta").orEmpty())))
                "response.completed" -> {
                    val response = obj.objOrNull("response")
                    val usage = parseOpenAiResponsesUsage(response?.objOrNull("usage"))
                    Parsed(emptyList(), true, response?.stringOrNull("status"), usage)
                }
                "error" -> Parsed(listOf(failed(LlmErrorCode.PROVIDER_ERROR, formatProviderError(obj), false)))
                else -> Parsed(emptyList())
            }
        }
        val choice = obj.arrayOrNull("choices")?.firstOrNull().objOrNull()
        val delta = choice?.objOrNull("delta")
        val events = ArrayList<LlmStreamEvent>()
        delta?.stringOrNull("content")?.let { events += LlmStreamEvent.TextDelta(it) }
        delta?.stringOrNull("reasoning_content")?.let { events += LlmStreamEvent.ThinkingDelta(it) }
        delta?.stringOrNull("reasoning")?.let { events += LlmStreamEvent.ThinkingDelta(it) }
        delta?.arrayOrNull("tool_calls")?.forEach { call ->
            val c = call.objOrNull() ?: return@forEach
            val fn = c.objOrNull("function")
            events += LlmStreamEvent.ToolCallDelta(c.intOrNull("index") ?: 0, c.stringOrNull("id"), fn?.stringOrNull("name"), fn?.stringOrNull("arguments").orEmpty())
        }
        val usage = parseOpenAiUsage(obj.objOrNull("usage"))
        val logprobs = parseOpenAiLogprobs(choice?.objOrNull("logprobs"))
        return Parsed(events, choice?.stringOrNull("finish_reason") != null, choice?.stringOrNull("finish_reason"), usage, logprobs)
    }

    private fun parseAnthropic(target: ResolvedExecutionTarget, event: String?, root: JsonElement, toolBlocks: MutableMap<Int, AnthropicToolBlock>): Parsed {
        val obj = root.objOrNull() ?: return Parsed(emptyList())
        val type = event ?: obj.stringOrNull("type")
        return when (type) {
            "content_block_start" -> {
                val index = obj.intOrNull("index") ?: return Parsed(emptyList())
                val block = obj.objOrNull("content_block") ?: return Parsed(emptyList())
                if (block.stringOrNull("type") != "tool_use") return Parsed(emptyList())
                val tool = AnthropicToolBlock(block.stringOrNull("id"), block.stringOrNull("name"))
                toolBlocks[index] = tool
                Parsed(listOf(LlmStreamEvent.ToolCallDelta(index, tool.id, tool.name, "")))
            }
            "content_block_delta" -> {
                val delta = obj.objOrNull("delta") ?: return Parsed(emptyList())
                when (delta.stringOrNull("type")) {
                    "text_delta" -> Parsed(listOf(LlmStreamEvent.TextDelta(delta.stringOrNull("text").orEmpty())))
                    "thinking_delta" -> Parsed(listOf(LlmStreamEvent.ThinkingDelta(delta.stringOrNull("thinking").orEmpty())))
                    "input_json_delta" -> {
                        val index = obj.intOrNull("index") ?: 0
                        val tool = toolBlocks[index]
                        Parsed(listOf(LlmStreamEvent.ToolCallDelta(index, tool?.id, tool?.name, delta.stringOrNull("partial_json").orEmpty())))
                    }
                    else -> Parsed(emptyList())
                }
            }
            "message_delta" -> {
                val delta = obj.objOrNull("delta")
                val usage = obj.objOrNull("usage")?.let {
                    TokenUsage(
                        it.intOrNull("input_tokens"),
                        it.intOrNull("output_tokens"),
                        null,
                        cacheCreationInputTokens = it.intOrNull("cache_creation_input_tokens"),
                        cacheReadInputTokens = it.intOrNull("cache_read_input_tokens"),
                    )
                }
                Parsed(emptyList(), true, delta?.stringOrNull("stop_reason"), usage)
            }
            "message_stop" -> Parsed(emptyList(), true)
            "message_start" -> Parsed(emptyList(), false, usage = parseAnthropicUsage(obj.objOrNull("message")?.objOrNull("usage")))
            "error" -> Parsed(listOf(failed(LlmErrorCode.PROVIDER_ERROR, formatProviderError(obj), false)))
            else -> Parsed(emptyList())
        }
    }

    private fun parseGemini(target: ResolvedExecutionTarget, root: JsonElement, toolIndex: IntArray = intArrayOf(0)): Parsed {
        val obj = root.objOrNull() ?: return Parsed(emptyList())
        val events = ArrayList<LlmStreamEvent>()
        val candidate = obj.arrayOrNull("candidates")?.firstOrNull().objOrNull()
        candidate?.objOrNull("content")?.arrayOrNull("parts")?.forEach { part ->
            val p = part.objOrNull() ?: return@forEach
            p.stringOrNull("text")?.let { text -> if (p.boolOrNull("thought") == true) events += LlmStreamEvent.ThinkingDelta(text) else events += LlmStreamEvent.TextDelta(text) }
            p.objOrNull("functionCall")?.let { fn ->
                val index = toolIndex[0]++
                val args = fn["args"]?.takeIf { it !is JsonNull }?.toString() ?: "{}"
                val signature = p.stringOrNull("thoughtSignature") ?: fn.stringOrNull("thoughtSignature")
                events += LlmStreamEvent.ToolCallDelta(
                    index,
                    fn.stringOrNull("id") ?: "gemini_call_$index",
                    fn.stringOrNull("name"),
                    args,
                    signature,
                )
            }
        }
        val usage = parseGeminiUsage(obj.objOrNull("usageMetadata"))
        val finish = candidate?.stringOrNull("finishReason")
        return Parsed(events, finish != null, finish, usage)
    }

    private suspend fun fetchJsonModels(provider: AiProviderConfig, apiKey: String): List<RemoteModelInfo> {
        val url = endpoint(provider.baseUrl, "v1", "models")
        val request = Request.Builder().url(url).get().headers(headers(provider, apiKey, true)).build()
        clientForRouting().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code, response.body?.string())
            val root = json.parseToJsonElement(response.body?.string().orEmpty()).objOrNull() ?: throw IllegalStateException("invalid models response")
            val array = root.arrayOrNull("data") ?: root.arrayOrNull("models") ?: throw IllegalStateException("invalid models field")
            return array.map { item ->
                val obj = item.objOrNull() ?: throw IllegalStateException("invalid model entry")
                RemoteModelInfo(obj.stringOrNull("id") ?: throw IllegalStateException("invalid model id"), obj.stringOrNull("display_name") ?: obj.stringOrNull("id").orEmpty())
            }
        }
    }

    private suspend fun fetchGeminiModels(provider: AiProviderConfig, apiKey: String): List<RemoteModelInfo> {
        val modelsUrl = endpoint(provider.baseUrl, "v1beta", "models")
            .newBuilder()
            .addQueryParameter("key", apiKey)
            .build()
            .toString()
        return GoogleModels.fetch(modelsUrl, clientForRouting(), headers(provider, apiKey, includeAuth = false))
    }

    private fun clientForRouting(routing: AiRoutingConfig = configRepository.routingConfig.value): OkHttpClient {
        val connectMs = routing.connectTimeoutMs.coerceAtLeast(1L)
        val readMs = routing.readTimeoutMs.coerceAtLeast(1L)
        if (httpClient.connectTimeoutMillis.toLong() == connectMs && httpClient.readTimeoutMillis.toLong() == readMs) {
            return httpClient
        }
        return httpClient.newBuilder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .build()
    }

    private suspend fun recordAttemptLog(
        target: ResolvedExecutionTarget,
        path: String,
        stream: Boolean,
        status: Int?,
        startEpochMs: Long,
        succeeded: Boolean,
        errorCode: String?,
    ) {
        val repo = requestLogRepository ?: return
        if (!recordRequestsProvider()) return
        val now = clock.nowEpochMs()
        val summary = RequestLogRedactor.redactSummary(
            "POST ${path.ifBlank { target.baseUrl }} stream=$stream status=${status ?: "none"} model=${target.modelId}",
            target.additionalSensitiveHeaderNames,
            listOf(target.apiKey.unsafeReveal()),
        )
        runCatching {
            repo.append(
                RedactedRequestLog(
                    id = UUID.randomUUID().toString(),
                    timestampEpochMs = now,
                    providerId = target.providerId,
                    poolEntryId = target.poolEntryId,
                    modelId = target.modelId,
                    httpStatus = status,
                    durationMs = (now - startEpochMs).coerceAtLeast(0L),
                    succeeded = succeeded,
                    errorCode = errorCode,
                    redactedSummary = summary,
                ),
            )
        }
    }

    private fun activeTools(target: ResolvedExecutionTarget, request: LlmRequest): List<LlmToolDefinition> =
        if (target.sampling.toolCallingEnabled) request.tools else emptyList()

    private fun openAiToolChoice(mode: ToolChoiceMode, name: String?): JsonElement = when (mode) {
        ToolChoiceMode.AUTO -> JsonPrimitive("auto")
        ToolChoiceMode.NONE -> JsonPrimitive("none")
        ToolChoiceMode.REQUIRED -> JsonPrimitive("required")
        ToolChoiceMode.NAMED -> buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject { put("name", name.orEmpty()) })
        }
    }

    private fun openAiChatBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody {
        val messages = buildJsonArray {
            request.messages.forEach { message ->
                add(buildJsonObject {
                    put("role", message.role)
                    sanitizeOpenAiName(message.name)?.let { put("name", it) }
                    when {
                        message.role == "tool" -> {
                            put("tool_call_id", message.toolCallId ?: "")
                            put("content", message.content)
                        }
                        message.toolCalls.isNotEmpty() -> {
                            if (message.content.isNotEmpty()) put("content", message.content) else put("content", JsonNull)
                            put("tool_calls", buildJsonArray {
                                message.toolCalls.forEach { call ->
                                    add(buildJsonObject {
                                        put("id", call.id)
                                        put("type", "function")
                                        put("function", buildJsonObject {
                                            put("name", call.name)
                                            put("arguments", call.arguments)
                                        })
                                    })
                                }
                            })
                        }
                        message.attachments.isEmpty() -> put("content", message.content)
                        else -> put("content", buildJsonArray {
                            if (message.content.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", message.content) })
                            message.attachments.forEach { part -> add(attachmentJson(part, responses = false)) }
                        })
                    }
                })
            }
        }
        val sampling = target.sampling
        val tools = activeTools(target, request)
        return buildJsonObject {
            put("model", target.modelId); put("messages", messages); put("stream", request.stream)
            samplingJson(sampling).forEach { (key, value) -> put(key, value) }
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.parameters)
                                tool.strict?.let { put("strict", it) }
                            })
                        })
                    }
                })
                put("tool_choice", openAiToolChoice(request.toolChoiceMode ?: ToolChoiceMode.AUTO, request.toolChoiceName))
            }
            if (sampling.logitBias.isNotEmpty()) {
                put("logit_bias", buildJsonObject { sampling.logitBias.forEach { (token, bias) -> put(token, JsonPrimitive(bias.coerceIn(-100.0, 100.0))) } })
            }
            if (sampling.logprobs || sampling.topLogprobs != null) {
                put("logprobs", true)
                sampling.topLogprobs?.let { put("top_logprobs", it.coerceIn(0, 20)) }
            }
            (request.reasoningEffort ?: sampling.reasoningEffort)?.let { put("reasoning_effort", it) }
            if (request.stream) put("stream_options", buildJsonObject { put("include_usage", true) })
        }.toString().toRequestBody(JSON)
    }

    private fun openAiResponsesBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody = buildJsonObject {
        put("model", target.modelId); put("stream", request.stream); put("store", false)
        put("input", buildJsonArray { request.messages.forEach { message -> add(buildJsonObject { put("role", message.role); put("content", buildJsonArray {
            if (message.content.isNotEmpty()) add(buildJsonObject { put("type", "input_text"); put("text", message.content) })
            message.attachments.forEach { add(attachmentJson(it, responses = true)) }
        }) }) } })
        samplingJson(target.sampling).forEach { (key, value) -> put(key.replace("max_tokens", "max_output_tokens"), value) }
        val tools = activeTools(target, request)
        if (tools.isNotEmpty()) {
            put("tools", buildJsonArray {
                tools.forEach { tool ->
                    add(buildJsonObject {
                        put("type", "function")
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", tool.parameters)
                        tool.strict?.let { put("strict", it) }
                    })
                }
            })
            request.toolChoiceMode?.let { mode ->
                when (mode) {
                    ToolChoiceMode.AUTO -> put("tool_choice", "auto")
                    ToolChoiceMode.NONE -> put("tool_choice", "none")
                    ToolChoiceMode.REQUIRED -> put("tool_choice", "required")
                    ToolChoiceMode.NAMED -> put("tool_choice", buildJsonObject { put("type", "function"); put("name", request.toolChoiceName.orEmpty()) })
                }
            }
        }
        (request.reasoningEffort ?: target.sampling.reasoningEffort)?.let { effort ->
            put("reasoning", buildJsonObject { put("effort", effort) })
        }
    }.toString().toRequestBody(JSON)

    private fun attachmentJson(part: LlmAttachmentPart, responses: Boolean): JsonObject = when (part.kind) {
        AttachmentKind.IMAGE -> buildJsonObject {
            if (responses) { put("type", "input_image"); put("image_url", "data:${part.mimeType};base64,${part.base64Data}") }
            else { put("type", "image_url"); put("image_url", buildJsonObject { put("url", "data:${part.mimeType};base64,${part.base64Data}") }) }
        }
        AttachmentKind.PDF -> buildJsonObject {
            if (responses) { put("type", "input_file"); put("filename", part.fileName); put("file_data", "data:application/pdf;base64,${part.base64Data}") }
            else { put("type", "file"); put("file", buildJsonObject { put("filename", part.fileName); put("file_data", "data:application/pdf;base64,${part.base64Data}") }) }
        }
        AttachmentKind.DOCUMENT_TEXT -> buildJsonObject { put("type", if (responses) "input_text" else "text"); put("text", part.fallbackText) }
    }

    private data class AnthropicTurnDraft(
        val role: String,
        val blocks: MutableList<JsonElement> = mutableListOf(),
        val texts: MutableList<String> = mutableListOf(),
        var structured: Boolean = false,
    )

    private data class GeminiTurnDraft(
        val role: String,
        val parts: MutableList<JsonElement> = mutableListOf(),
        var plain: Boolean = true,
    )

    private fun parseToolArguments(arguments: String): JsonObject {
        val trimmed = arguments.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
        return parsed as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun withoutSchema(parameters: JsonObject): JsonObject =
        if ("$" + "schema" in parameters) JsonObject(parameters - ("$" + "schema")) else parameters

    private fun anthropicBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody {
        val sampling = target.sampling
        val caching = sampling.anthropicPromptCaching
        val forceBlocks = caching.enabled
        val effectiveTools = if (request.toolChoiceMode == ToolChoiceMode.NONE) emptyList() else activeTools(target, request)
        val cacheControl = caching.cacheControlJson()
        val systems = request.messages.filter { it.role == "system" }.map { it.content }
        val turns = mutableListOf<AnthropicTurnDraft>()
        val toolNamesById = HashMap<String, String>()
        request.messages.filterNot { it.role == "system" }.forEach { message ->
            val role = if (message.role == "assistant") "assistant" else "user"
            val messageBlocks = mutableListOf<JsonElement>()
            val messageTexts = mutableListOf<String>()
            var structured = forceBlocks
            when {
                message.role == "assistant" && message.toolCalls.isNotEmpty() -> {
                    structured = true
                    if (message.content.isNotEmpty()) {
                        messageBlocks += buildJsonObject { put("type", "text"); put("text", message.content) }
                        messageTexts += message.content
                    }
                    message.toolCalls.forEach { call ->
                        toolNamesById[call.id] = call.name
                        messageBlocks += buildJsonObject {
                            put("type", "tool_use")
                            put("id", call.id)
                            put("name", call.name)
                            put("input", parseToolArguments(call.arguments))
                        }
                    }
                }
                message.role == "tool" -> {
                    structured = true
                    messageBlocks += buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", message.toolCallId ?: "")
                        put("content", message.content)
                    }
                }
                message.attachments.isNotEmpty() -> {
                    structured = true
                    if (message.content.isNotEmpty()) {
                        messageBlocks += buildJsonObject { put("type", "text"); put("text", message.content) }
                        messageTexts += message.content
                    }
                    message.attachments.forEach { part ->
                        when (part.kind) {
                            AttachmentKind.IMAGE -> messageBlocks += buildJsonObject {
                                put("type", "image")
                                put("source", buildJsonObject {
                                    put("type", "base64")
                                    put("media_type", part.mimeType)
                                    put("data", part.base64Data.orEmpty())
                                })
                            }
                            AttachmentKind.PDF -> messageBlocks += buildJsonObject {
                                put("type", "document")
                                put("source", buildJsonObject {
                                    put("type", "base64")
                                    put("media_type", "application/pdf")
                                    put("data", part.base64Data.orEmpty())
                                })
                            }
                            AttachmentKind.DOCUMENT_TEXT -> messageBlocks += buildJsonObject { put("type", "text"); put("text", part.fallbackText) }
                        }
                    }
                }
                else -> {
                    val textForBlock = if (message.content.isEmpty()) "\u200b" else message.content
                    if (message.content.isNotEmpty() || forceBlocks) {
                        messageBlocks += buildJsonObject { put("type", "text"); put("text", textForBlock) }
                    }
                    messageTexts += message.content
                }
            }
            val last = turns.lastOrNull()
            if (last != null && last.role == role) {
                if (structured) {
                    if (!last.structured) {
                        val combined = last.texts.joinToString("\n\n")
                        last.blocks.clear()
                        if (combined.isNotEmpty()) last.blocks += buildJsonObject { put("type", "text"); put("text", combined) }
                        last.structured = true
                    }
                    last.blocks += messageBlocks
                } else if (last.structured) {
                    last.blocks += messageBlocks
                } else {
                    last.texts += messageTexts
                    last.blocks += messageBlocks
                }
            } else {
                turns += AnthropicTurnDraft(role, messageBlocks.toMutableList(), messageTexts.toMutableList(), structured)
            }
        }
        if (turns.isEmpty()) {
            turns += AnthropicTurnDraft("user", mutableListOf(buildJsonObject { put("type", "text"); put("text", "\u200b") }), mutableListOf(""), true)
        } else if (turns.first().role == "assistant") {
            turns.add(0, AnthropicTurnDraft("user", mutableListOf(buildJsonObject { put("type", "text"); put("text", "\u200b") }), mutableListOf(""), true))
        }

        var usedBreakpoints = 0
        val toolsJson = if (effectiveTools.isEmpty()) null else buildJsonArray {
            effectiveTools.forEachIndexed { index, tool ->
                add(buildJsonObject {
                    put("name", tool.name)
                    if (tool.description.isNotEmpty()) put("description", tool.description)
                    put("input_schema", withoutSchema(tool.parameters))
                    if (caching.enabled && caching.cacheSystemPrompt && index == effectiveTools.lastIndex) {
                        put("cache_control", cacheControl)
                    }
                })
            }
        }
        if (toolsJson != null && caching.enabled && caching.cacheSystemPrompt) usedBreakpoints++

        val systemJson: JsonElement? = if (systems.isEmpty()) null else if (!caching.enabled) {
            JsonPrimitive(systems.joinToString("\n\n"))
        } else {
            var systemCached = false
            val blocks = buildJsonArray {
                systems.forEachIndexed { index, system ->
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", system)
                        if (caching.cacheSystemPrompt && index == systems.lastIndex && usedBreakpoints < 4) {
                            put("cache_control", cacheControl)
                            systemCached = true
                        }
                    })
                }
            }
            if (systemCached) usedBreakpoints++
            blocks
        }

        if (caching.enabled && caching.cacheDepth >= 0 && usedBreakpoints < 4) {
            var passedPrefill = false
            var depth = 0
            var previousRole = ""
            for (index in turns.indices.reversed()) {
                val turn = turns[index]
                if (!passedPrefill && turn.role == "assistant") continue
                passedPrefill = true
                if (turn.role != previousRole) {
                    if ((depth == caching.cacheDepth || depth == caching.cacheDepth + 2) && usedBreakpoints < 4) {
                        val blockIndex = turn.blocks.indexOfLast { it is JsonObject }
                        if (blockIndex >= 0) {
                            val block = turn.blocks[blockIndex] as JsonObject
                            turn.blocks[blockIndex] = JsonObject(block + ("cache_control" to cacheControl))
                            usedBreakpoints++
                        }
                    }
                    if (depth == caching.cacheDepth + 2) break
                    depth++
                    previousRole = turn.role
                }
            }
        }

        return buildJsonObject {
            put("model", target.modelId)
            put("stream", request.stream)
            put("max_tokens", sampling.maxOutputTokens ?: 1024)
            put("messages", buildJsonArray {
                turns.forEach { turn ->
                    add(buildJsonObject {
                        put("role", turn.role)
                        if (turn.structured) {
                            put("content", JsonArray(turn.blocks))
                        } else {
                            put("content", turn.texts.joinToString("\n\n").ifEmpty { "\u200b" })
                        }
                    })
                }
            })
            systemJson?.let { put("system", it) }
            toolsJson?.let { put("tools", it) }
            if (effectiveTools.isNotEmpty()) {
                val mode = request.toolChoiceMode ?: ToolChoiceMode.AUTO
                when (mode) {
                    ToolChoiceMode.AUTO -> put("tool_choice", buildJsonObject { put("type", "auto") })
                    ToolChoiceMode.REQUIRED -> put("tool_choice", buildJsonObject { put("type", "any") })
                    ToolChoiceMode.NAMED -> put("tool_choice", buildJsonObject { put("type", "tool"); put("name", request.toolChoiceName.orEmpty()) })
                    ToolChoiceMode.NONE -> Unit
                }
            }
            sampling.temperature?.let { put("temperature", it) }
            sampling.topP?.let { put("top_p", it) }
            sampling.topK?.let { put("top_k", it) }
            if (sampling.stopSequences is OptionalField.Explicit) {
                put("stop_sequences", Json.encodeToJsonElement((sampling.stopSequences as OptionalField.Explicit<List<String>>).value))
            }
        }.toString().toRequestBody(JSON)
    }

    private fun geminiBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody {
        val sampling = target.sampling
        val systems = request.messages.filter { it.role == "system" }.map { it.content }
        val tools = activeTools(target, request)
        val toolNamesById = HashMap<String, String>()
        val turns = mutableListOf<GeminiTurnDraft>()
        request.messages.filterNot { it.role == "system" }.forEach { message ->
            val role = if (message.role == "assistant") "model" else "user"
            val parts = mutableListOf<JsonElement>()
            var plain = false
            when {
                message.role == "assistant" && message.toolCalls.isNotEmpty() -> {
                    if (message.content.isNotEmpty()) {
                        parts += buildJsonObject {
                            put("text", message.content)
                            message.thoughtSignature?.takeIf { it.isNotBlank() }?.let { put("thoughtSignature", it) }
                        }
                    }
                    message.toolCalls.forEach { call ->
                        toolNamesById[call.id] = call.name
                        parts += buildJsonObject {
                            put("functionCall", buildJsonObject {
                                put("name", call.name)
                                put("args", parseToolArguments(call.arguments))
                            })
                            val signature = call.thoughtSignature ?: message.thoughtSignature
                            if (!signature.isNullOrBlank()) put("thoughtSignature", signature)
                        }
                    }
                }
                message.role == "tool" -> {
                    val toolName = message.name?.takeIf { it.isNotBlank() } ?: toolNamesById[message.toolCallId] ?: "unknown"
                    parts += buildJsonObject {
                        put("functionResponse", buildJsonObject {
                            put("name", toolName)
                            put("response", buildJsonObject {
                                put("name", toolName)
                                put("content", message.content)
                            })
                        })
                    }
                }
                message.content.isNotEmpty() || message.attachments.isNotEmpty() -> {
                    if (message.content.isNotEmpty()) {
                        parts += buildJsonObject {
                            put("text", message.content)
                            if (message.role == "assistant") {
                                message.thoughtSignature?.takeIf { it.isNotBlank() }?.let { put("thoughtSignature", it) }
                            }
                        }
                    }
                    message.attachments.forEach { part ->
                        when (part.kind) {
                            AttachmentKind.IMAGE, AttachmentKind.PDF -> parts += buildJsonObject {
                                put("inlineData", buildJsonObject {
                                    put("mimeType", if (part.kind == AttachmentKind.PDF) "application/pdf" else part.mimeType)
                                    put("data", part.base64Data.orEmpty())
                                })
                            }
                            AttachmentKind.DOCUMENT_TEXT -> parts += buildJsonObject { put("text", part.fallbackText) }
                        }
                    }
                    plain = message.attachments.isEmpty()
                }
                else -> {
                    parts += buildJsonObject { put("text", "") }
                    plain = true
                }
            }
            val last = turns.lastOrNull()
            if (last != null && last.role == role) {
                val firstPart = parts.firstOrNull() as? JsonObject
                val firstText = firstPart?.stringOrNull("text")
                if (last.plain && plain && parts.size == 1 && firstText != null && last.parts.isNotEmpty()) {
                    val textIndex = last.parts.indexOfLast { it is JsonObject && it["text"] != null }
                    if (textIndex >= 0) {
                        val old = last.parts[textIndex] as JsonObject
                        val oldText = old["text"]!!.jsonPrimitive.content
                        last.parts[textIndex] = JsonObject(old + ("text" to JsonPrimitive(oldText + "\n\n" + firstText)))
                    } else {
                        last.parts += parts
                    }
                } else {
                    last.parts += parts
                    last.plain = false
                }
            } else {
                turns += GeminiTurnDraft(role, parts.toMutableList(), plain)
            }
        }
        if (turns.isEmpty()) {
            turns += GeminiTurnDraft("user", mutableListOf(buildJsonObject { put("text", "\u200b") }), false)
        } else if (turns.first().role == "model") {
            turns.add(0, GeminiTurnDraft("user", mutableListOf(buildJsonObject { put("text", "\u200b") }), false))
        }

        return buildJsonObject {
            put("contents", buildJsonArray {
                turns.forEach { turn ->
                    add(buildJsonObject {
                        put("role", turn.role)
                        put("parts", JsonArray(turn.parts))
                    })
                }
            })
            if (systems.isNotEmpty()) {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", systems.joinToString("\n\n")) }) })
                })
            }
            put("generationConfig", buildJsonObject {
                sampling.temperature?.let { put("temperature", it) }
                sampling.topP?.let { put("topP", it) }
                sampling.topK?.let { put("topK", it) }
                sampling.maxOutputTokens?.let { put("maxOutputTokens", it) }
                sampling.presencePenalty?.let { put("presencePenalty", it) }
                sampling.frequencyPenalty?.let { put("frequencyPenalty", it) }
                if (sampling.stopSequences is OptionalField.Explicit) {
                    put("stopSequences", Json.encodeToJsonElement((sampling.stopSequences as OptionalField.Explicit<List<String>>).value))
                }
            })
            put("safetySettings", buildJsonArray {
                sampling.geminiSafety.resolvedThresholds().forEach { (category, level) ->
                    add(buildJsonObject {
                        put("category", category.wireName)
                        put("threshold", level.wireName)
                    })
                }
            })
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject {
                        put("functionDeclarations", buildJsonArray {
                            tools.forEach { tool ->
                                add(buildJsonObject {
                                    put("name", tool.name)
                                    if (tool.description.isNotEmpty()) put("description", tool.description)
                                    put("parameters", withoutSchema(tool.parameters))
                                })
                            }
                        })
                    })
                })
                val mode = request.toolChoiceMode ?: ToolChoiceMode.AUTO
                put("toolConfig", buildJsonObject {
                    put("functionCallingConfig", buildJsonObject {
                        when (mode) {
                            ToolChoiceMode.AUTO -> put("mode", "AUTO")
                            ToolChoiceMode.NONE -> put("mode", "NONE")
                            ToolChoiceMode.REQUIRED -> put("mode", "ANY")
                            ToolChoiceMode.NAMED -> {
                                put("mode", "ANY")
                                request.toolChoiceName?.takeIf { it.isNotBlank() }?.let { put("allowedFunctionNames", JsonArray(listOf(JsonPrimitive(it)))) }
                            }
                        }
                    })
                })
            }
        }.toString().toRequestBody(JSON)
    }

    private fun samplingJson(sampling: SamplingConfig): Map<String, JsonElement> = buildMap {
        sampling.temperature?.let { put("temperature", JsonPrimitive(it)) }; sampling.topP?.let { put("top_p", JsonPrimitive(it)) }; sampling.maxOutputTokens?.let { put("max_tokens", JsonPrimitive(it)) }; sampling.presencePenalty?.let { put("presence_penalty", JsonPrimitive(it)) }; sampling.frequencyPenalty?.let { put("frequency_penalty", JsonPrimitive(it)) }
        if (sampling.stopSequences is OptionalField.Explicit) put("stop", Json.encodeToJsonElement((sampling.stopSequences as OptionalField.Explicit<List<String>>).value))
    }

    private fun headers(target: ResolvedExecutionTarget, apiKey: String?, includeAuth: Boolean): Headers = Headers.Builder().apply {
        target.headers.forEach { (k, v) -> add(k, v) }
        if (includeAuth && !apiKey.isNullOrEmpty()) when (target.providerKind) { ProviderKind.ANTHROPIC -> add("x-api-key", apiKey); ProviderKind.GEMINI -> Unit; ProviderKind.OPENAI_COMPATIBLE -> add("Authorization", "Bearer $apiKey") }
    }.build()

    private fun headers(provider: AiProviderConfig, apiKey: String?, includeAuth: Boolean): Headers = Headers.Builder().apply {
        provider.defaultHeaders.forEach { (k, v) -> add(k, v) }
        if (includeAuth && !apiKey.isNullOrEmpty()) when (provider.kind) { ProviderKind.ANTHROPIC -> add("x-api-key", apiKey); ProviderKind.GEMINI -> Unit; ProviderKind.OPENAI_COMPATIBLE -> add("Authorization", "Bearer $apiKey") }
    }.build()

    private fun endpoint(base: String, version: String, path: String): okhttp3.HttpUrl {
        val url = base.toHttpUrl()
        val segments = url.pathSegments.filter { it.isNotEmpty() }.toMutableList()
        if (segments.lastOrNull() != version) segments += version
        segments += path.trim('/').split('/').filter { it.isNotEmpty() }
        return url.newBuilder().encodedPath("/" + segments.joinToString("/")).build()
    }

    private fun version(kind: ProviderKind) = when (kind) { ProviderKind.GEMINI -> "v1beta"; else -> "v1" }
    private fun isObservable(event: LlmStreamEvent) = event is LlmStreamEvent.TextDelta || event is LlmStreamEvent.ThinkingDelta || event is LlmStreamEvent.ToolCallDelta || event is LlmStreamEvent.StructuredOutputDelta
    private fun failed(code: LlmErrorCode, message: String, retryable: Boolean) = LlmStreamEvent.Failed(DomainError.LlmFailure(code, retryable = retryable, allowCredentialFailover = code == LlmErrorCode.RATE_LIMITED || code == LlmErrorCode.SERVER_ERROR, message = message))
    private fun mapHttpFailure(status: Int, body: String?): DomainError.LlmFailure {
        val summary = when (status) { 401, 403 -> "Provider authentication failed"; 429 -> "Provider rate limited the request"; in 500..599 -> "Provider server error"; else -> "Provider rejected the request" }
        val detail = body.orEmpty().trim().take(500)
        return when (status) {
            401, 403 -> DomainError.LlmFailure(LlmErrorCode.AUTH_FAILED, status, false, false, listOfNotNull(summary, detail.takeIf(String::isNotBlank)).joinToString(": "))
            429 -> DomainError.LlmFailure(LlmErrorCode.RATE_LIMITED, status, true, true, listOfNotNull(summary, detail.takeIf(String::isNotBlank)).joinToString(": "))
            in 500..599 -> DomainError.LlmFailure(LlmErrorCode.SERVER_ERROR, status, true, true, listOfNotNull(summary, detail.takeIf(String::isNotBlank)).joinToString(": "))
            else -> DomainError.LlmFailure(LlmErrorCode.BAD_REQUEST, status, false, false, listOfNotNull(summary, detail.takeIf(String::isNotBlank)).joinToString(": "))
        }
    }
    private fun mapException(error: Throwable): DomainError.LlmFailure = when (error) { is HttpFailure -> mapHttpFailure(error.status, error.body); is GoogleModels.HttpFailureException -> mapHttpFailure(error.statusCode, error.message); else -> DomainError.LlmFailure(LlmErrorCode.PROVIDER_ERROR, retryable = error is IOException, allowCredentialFailover = error is IOException, message = error.message ?: "Provider request failed") }

    private fun formatProviderError(element: JsonElement): String {
        val errorField = element.objOrNull()?.get("error")
        val message = errorField.objOrNull()?.stringOrNull("message")
            ?: (errorField as? JsonPrimitive)?.contentOrNull
            ?: element.objOrNull()?.stringOrNull("message")
        val detail = message?.takeIf { it.isNotBlank() } ?: element.toString()
        return "Provider returned an error: ${detail.take(500)}"
    }

    private fun sanitizeOpenAiName(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (OPENAI_NAME_REGEX.matches(trimmed)) return trimmed
        return trimmed.replace(INVALID_OPENAI_NAME_CHARS, "_").trim('_').take(64).takeIf { it.isNotEmpty() }
    }

    private class HttpFailure(val status: Int, val body: String?) : IOException("HTTP $status")
    companion object {
        private val JSON = "application/json".toMediaType()
        private val OPENAI_NAME_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")
        private val INVALID_OPENAI_NAME_CHARS = Regex("[^a-zA-Z0-9_-]+")
    }
}

private fun JsonElement?.objOrNull(): JsonObject? = this as? JsonObject
private fun JsonElement?.arrayOrNull(): JsonArray? = this as? JsonArray
private fun JsonObject.objOrNull(name: String): JsonObject? = this[name] as? JsonObject
private fun JsonObject.arrayOrNull(name: String): JsonArray? = this[name] as? JsonArray
private fun JsonObject.stringOrNull(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.intOrNull(name: String): Int? = (this[name] as? JsonPrimitive)?.intOrNull
private fun JsonObject.boolOrNull(name: String): Boolean? = (this[name] as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.hasNonNullError(): Boolean = this["error"]?.let { it !is JsonNull } == true
