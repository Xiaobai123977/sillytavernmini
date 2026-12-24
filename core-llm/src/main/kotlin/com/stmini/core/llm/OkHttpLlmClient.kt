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
        val preparedRequest = LlmRequest.of(request.sessionKey, admitted, request.samplingOverride, request.stream)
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
        if (target.providerKind == ProviderKind.ANTHROPIC) requestBuilder.header("anthropic-version", "2023-06-01")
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
                            "function_call" -> events += LlmStreamEvent.ToolCallDelta(0, outputItem.stringOrNull("call_id") ?: outputItem.stringOrNull("id"), outputItem.stringOrNull("name"), outputItem.stringOrNull("arguments").orEmpty())
                        }
                    }
                    val usage = obj.objOrNull("usage")?.let { TokenUsage(it.intOrNull("input_tokens"), it.intOrNull("output_tokens"), it.intOrNull("total_tokens")) }
                    Parsed(events, true, obj.stringOrNull("status"), usage)
                } else {
                    val choice = obj.arrayOrNull("choices")?.firstOrNull().objOrNull()
                    val message = choice?.objOrNull("message")
                    val events = mutableListOf<LlmStreamEvent>()
                    message?.stringOrNull("content")?.let { events += LlmStreamEvent.TextDelta(it) }
                    message?.stringOrNull("reasoning_content")?.let { events += LlmStreamEvent.ThinkingDelta(it) }
                    message?.arrayOrNull("tool_calls")?.forEach { call ->
                        val c = call.objOrNull() ?: return@forEach
                        val fn = c.objOrNull("function")
                        events += LlmStreamEvent.ToolCallDelta(0, c.stringOrNull("id"), fn?.stringOrNull("name"), fn?.stringOrNull("arguments").orEmpty())
                    }
                    val usage = obj.objOrNull("usage")?.let { TokenUsage(it.intOrNull("prompt_tokens"), it.intOrNull("completion_tokens"), it.intOrNull("total_tokens")) }
                    Parsed(events, true, choice?.stringOrNull("finish_reason"), usage)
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
                val usage = obj.objOrNull("usage")?.let { TokenUsage(it.intOrNull("input_tokens"), it.intOrNull("output_tokens"), null) }
                Parsed(events, true, obj.stringOrNull("stop_reason"), usage)
            }
            ProviderKind.GEMINI -> parseGemini(target, root).copy(completed = true)
        }
        for (event in parsed.events) emitEvent(event)
        return LlmStreamEvent.Completed(target.providerId, target.poolEntryId, target.modelId, parsed.finishReason, parsed.usage)
    }

    private suspend fun parseStream(target: ResolvedExecutionTarget, response: Response, emitEvent: suspend (LlmStreamEvent) -> Unit): LlmStreamEvent? {
        val source = response.body?.byteStream() ?: return failed(LlmErrorCode.INCOMPLETE_STREAM, "Empty stream", true)
        var completed = false
        var finishReason: String? = null
        var usage: TokenUsage? = null
        var streamFailure: LlmStreamEvent.Failed? = null
        val anthropicToolBlocks = HashMap<Int, AnthropicToolBlock>()
        source.bufferedReader().useLines { lines ->
            var eventName: String? = null
            val data = StringBuilder()
            suspend fun flush() {
                if (data.isEmpty()) return
                val raw = data.toString()
                val result = parseEvent(target, eventName, raw, anthropicToolBlocks)
                if (result.completed) {
                    completed = true
                    if (result.finishReason != null) finishReason = result.finishReason
                }
                result.usage?.let { current ->
                    val previous = usage
                    usage = TokenUsage(current.promptTokens ?: previous?.promptTokens, current.completionTokens ?: previous?.completionTokens, current.totalTokens ?: previous?.totalTokens)
                }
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
        return LlmStreamEvent.Completed(target.providerId, target.poolEntryId, target.modelId, finishReason, usage)
    }

    private data class Parsed(val events: List<LlmStreamEvent>, val completed: Boolean = false, val finishReason: String? = null, val usage: TokenUsage? = null)
    private data class AnthropicToolBlock(val id: String?, val name: String?)

    private fun parseEvent(target: ResolvedExecutionTarget, eventName: String?, rawData: String, anthropicToolBlocks: MutableMap<Int, AnthropicToolBlock>): Parsed {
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
            ProviderKind.GEMINI -> parseGemini(target, element)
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
                    val usage = response?.objOrNull("usage")?.let { TokenUsage(it.intOrNull("input_tokens"), it.intOrNull("output_tokens"), it.intOrNull("total_tokens")) }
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
        val usage = obj.objOrNull("usage")?.let { TokenUsage(it.intOrNull("prompt_tokens"), it.intOrNull("completion_tokens"), it.intOrNull("total_tokens")) }
        return Parsed(events, choice?.stringOrNull("finish_reason") != null, choice?.stringOrNull("finish_reason"), usage)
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
                val usage = obj.objOrNull("usage")?.let { TokenUsage(null, it.intOrNull("output_tokens"), null) }
                Parsed(emptyList(), true, delta?.stringOrNull("stop_reason"), usage)
            }
            "message_stop" -> Parsed(emptyList(), true)
            "message_start" -> Parsed(emptyList(), false, usage = obj.objOrNull("message")?.objOrNull("usage")?.let { TokenUsage(it.intOrNull("input_tokens"), null, null) })
            "error" -> Parsed(listOf(failed(LlmErrorCode.PROVIDER_ERROR, formatProviderError(obj), false)))
            else -> Parsed(emptyList())
        }
    }

    private fun parseGemini(target: ResolvedExecutionTarget, root: JsonElement): Parsed {
        val obj = root.objOrNull() ?: return Parsed(emptyList())
        val events = ArrayList<LlmStreamEvent>()
        val candidate = obj.arrayOrNull("candidates")?.firstOrNull().objOrNull()
        candidate?.objOrNull("content")?.arrayOrNull("parts")?.forEach { part ->
            val p = part.objOrNull() ?: return@forEach
            p.stringOrNull("text")?.let { text -> if (p.boolOrNull("thought") == true) events += LlmStreamEvent.ThinkingDelta(text) else events += LlmStreamEvent.TextDelta(text) }
            p.objOrNull("functionCall")?.let { fn -> events += LlmStreamEvent.ToolCallDelta(0, fn.stringOrNull("id"), fn.stringOrNull("name"), fn["args"]?.toString().orEmpty()) }
        }
        val usage = obj.objOrNull("usageMetadata")?.let { TokenUsage(it.intOrNull("promptTokenCount"), it.intOrNull("candidatesTokenCount"), it.intOrNull("totalTokenCount")) }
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

    private fun openAiChatBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody {
        val messages = buildJsonArray { request.messages.forEach { message -> add(buildJsonObject {
            put("role", message.role)
            sanitizeOpenAiName(message.name)?.let { put("name", it) }
            if (message.attachments.isEmpty()) put("content", message.content) else put("content", buildJsonArray {
                if (message.content.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", message.content) })
                message.attachments.forEach { part -> add(attachmentJson(part, responses = false)) }
            })
        }) } }
        return buildJsonObject {
            put("model", target.modelId); put("messages", messages); put("stream", request.stream)
            samplingJson(target.sampling).forEach { (key, value) -> put(key, value) }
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

    private fun anthropicBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody {
        if (request.messages.none { it.attachments.isNotEmpty() }) {
            val systems = request.messages.filter { it.role == "system" }.map { it.content }
            val turns = mutableListOf<Pair<String, String>>()
            request.messages.filterNot { it.role == "system" }.forEach { message ->
                val role = if (message.role == "assistant") "assistant" else "user"
                val previous = turns.lastOrNull()
                if (previous?.first == role) turns[turns.lastIndex] = role to "${previous.second}\n\n${message.content}" else turns += role to message.content
            }
            if (turns.isEmpty()) turns += "user" to "\\u200b" else if (turns.first().first == "assistant") turns.add(0, "user" to "\\u200b")
            return buildJsonObject {
                put("model", target.modelId); put("stream", request.stream); put("max_tokens", target.sampling.maxOutputTokens ?: 1024)
                put("messages", buildJsonArray { turns.forEach { (role, content) -> add(buildJsonObject { put("role", role); put("content", content.ifEmpty { "\\u200b" }) }) } })
                if (systems.isNotEmpty()) put("system", systems.joinToString("\n\n"))
                target.sampling.temperature?.let { put("temperature", it) }
            }.toString().toRequestBody(JSON)
        }
        val systems = request.messages.filter { it.role == "system" }.map { it.content }
        val turns = mutableListOf<Pair<String, JsonArray>>()
        request.messages.filterNot { it.role == "system" }.forEach { message ->
            val role = if (message.role == "assistant") "assistant" else "user"
            val blocks = buildJsonArray {
                if (message.content.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", message.content) })
                message.attachments.forEach { part -> when (part.kind) {
                    AttachmentKind.IMAGE -> add(buildJsonObject { put("type", "image"); put("source", buildJsonObject { put("type", "base64"); put("media_type", part.mimeType); put("data", part.base64Data.orEmpty()) }) })
                    AttachmentKind.PDF -> add(buildJsonObject { put("type", "document"); put("source", buildJsonObject { put("type", "base64"); put("media_type", "application/pdf"); put("data", part.base64Data.orEmpty()) }) })
                    AttachmentKind.DOCUMENT_TEXT -> add(buildJsonObject { put("type", "text"); put("text", part.fallbackText) })
                } }
            }
            val previous = turns.lastOrNull()
            if (previous?.first == role) turns[turns.lastIndex] = role to buildJsonArray { previous.second.forEach { add(it) }; blocks.forEach { add(it) } } else turns += role to blocks
        }
        if (turns.isEmpty()) turns += "user" to buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "\\u200b") }) }
        else if (turns.first().first == "assistant") turns.add(0, "user" to buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "\\u200b") }) })
        return buildJsonObject {
            put("model", target.modelId); put("stream", request.stream); put("max_tokens", target.sampling.maxOutputTokens ?: 1024)
            put("messages", buildJsonArray { turns.forEach { (role, content) -> add(buildJsonObject { put("role", role); put("content", content) }) } })
            if (systems.isNotEmpty()) put("system", systems.joinToString("\n\n"))
            target.sampling.temperature?.let { put("temperature", it) }
        }.toString().toRequestBody(JSON)
    }

    private fun geminiBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody {
        if (request.messages.none { it.attachments.isNotEmpty() }) {
            val systems = request.messages.filter { it.role == "system" }.map { it.content }
            val turns = mutableListOf<Pair<String, String>>()
            request.messages.filterNot { it.role == "system" }.forEach { message ->
                val role = if (message.role == "assistant") "model" else "user"
                val previous = turns.lastOrNull()
                if (previous?.first == role) turns[turns.lastIndex] = role to "${previous.second}\n\n${message.content}" else turns += role to message.content
            }
            if (turns.isEmpty()) turns += "user" to "\\u200b" else if (turns.first().first == "model") turns.add(0, "user" to "\\u200b")
            return buildJsonObject {
                put("contents", buildJsonArray { turns.forEach { (role, content) -> add(buildJsonObject { put("role", role); put("parts", buildJsonArray { add(buildJsonObject { put("text", content) }) }) }) } })
                if (systems.isNotEmpty()) put("systemInstruction", buildJsonObject { put("parts", buildJsonArray { add(buildJsonObject { put("text", systems.joinToString("\n\n")) }) }) })
                put("generationConfig", buildJsonObject { target.sampling.temperature?.let { put("temperature", it) }; target.sampling.topP?.let { put("topP", it) }; target.sampling.maxOutputTokens?.let { put("maxOutputTokens", it) } })
            }.toString().toRequestBody(JSON)
        }
        val systems = request.messages.filter { it.role == "system" }.map { it.content }
        return buildJsonObject {
            put("contents", buildJsonArray { request.messages.filterNot { it.role == "system" }.forEach { message -> add(buildJsonObject {
                put("role", if (message.role == "assistant") "model" else "user")
                put("parts", buildJsonArray {
                    if (message.content.isNotEmpty()) add(buildJsonObject { put("text", message.content) })
                    message.attachments.forEach { part -> when (part.kind) {
                        AttachmentKind.IMAGE, AttachmentKind.PDF -> add(buildJsonObject { put("inlineData", buildJsonObject { put("mimeType", if (part.kind == AttachmentKind.PDF) "application/pdf" else part.mimeType); put("data", part.base64Data.orEmpty()) }) })
                        AttachmentKind.DOCUMENT_TEXT -> add(buildJsonObject { put("text", part.fallbackText) })
                    } }
                })
            }) } })
            if (systems.isNotEmpty()) put("systemInstruction", buildJsonObject { put("parts", buildJsonArray { systems.forEach { add(buildJsonObject { put("text", it) }) } }) })
            put("generationConfig", buildJsonObject { target.sampling.temperature?.let { put("temperature", it) }; target.sampling.topP?.let { put("topP", it) }; target.sampling.maxOutputTokens?.let { put("maxOutputTokens", it) } })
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
