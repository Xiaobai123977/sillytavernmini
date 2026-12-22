package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

class OkHttpLlmClient(
    private val configRepository: AiConfigRepository,
    private val secretStore: SecretStore,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder().build(),
    private val clock: Clock = object : Clock { override fun nowEpochMs() = System.currentTimeMillis() },
    private val privateRequestFilter: PrivateRequestFilter? = null,
) : LlmClient {
    private val httpClient = privateRequestFilter?.clientBuilder()?.build() ?: okHttpClient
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
            try {
                val prepared = prepareRequest(target, request)
                call = httpClient.newCall(prepared)
                val response = executeCancellable(call)
                response.use {
                    if (!response.isSuccessful) {
                        val failure = mapHttpFailure(response.code, response.body?.string())
                        lastFailure = failure
                        if (!emittedObservable && failure.retryable) return@use
                        emit(LlmStreamEvent.Failed(failure))
                        return@flow
                    }
                    val result = parseStream(target, response, emitEvent = { event ->
                        if (isObservable(event)) emittedObservable = true
                        emit(event)
                    })
                    if (result != null) {
                        if (result is LlmStreamEvent.Failed) {
                            lastFailure = result.error
                            if (!emittedObservable && result.error.retryable) return@use
                            emit(result)
                            return@flow
                        }
                        emit(result)
                    }
                    return@flow
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                val failure = mapException(error)
                lastFailure = failure
                if (emittedObservable || !failure.retryable) {
                    emit(LlmStreamEvent.Failed(failure))
                    return@flow
                }
            } finally {
                call?.cancel()
            }
        }
        emit(LlmStreamEvent.Failed(lastFailure ?: DomainError.LlmFailure(LlmErrorCode.PROVIDER_ERROR, retryable = false, allowCredentialFailover = false, message = "All LLM targets failed")))
    }

    override suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> {
        val provider = configRepository.providers.value.firstOrNull { it.id == providerId }
            ?: return DomainResult.Err(DomainError.NotFound("provider", providerId.value, "Provider not found"))
        val key = secretStore.get(provider.secretRef)
            ?: return DomainResult.Err(DomainError.AuthOrConfig("missing_api_key", "Provider has no API key"))
        return try {
            val result = when (provider.kind) {
                ProviderKind.OPENAI_COMPATIBLE -> fetchJsonModels(provider, key.unsafeReveal())
                ProviderKind.ANTHROPIC -> fetchJsonModels(provider, key.unsafeReveal())
                ProviderKind.GEMINI -> fetchGeminiModels(provider, key.unsafeReveal())
            }
            DomainResult.Ok(result)
        } catch (error: Throwable) {
            DomainResult.Err(mapException(error))
        }
    }

    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?): DomainResult<ConnectivityDiagnosticReport> {
        val provider = configRepository.providers.value.firstOrNull { it.id == providerId }
            ?: return DomainResult.Err(DomainError.NotFound("provider", providerId.value, "Provider not found"))
        val key = secretStore.get(provider.secretRef)
        val steps = ArrayList<DiagnosticStepResult>()
        val started = clock.nowEpochMs()
        try {
            val uri = provider.baseUrl.toHttpUrl()
            val dnsStart = clock.nowEpochMs()
            httpClient.dns.lookup(uri.host)
            steps += DiagnosticStepResult("dns", true, clock.nowEpochMs() - dnsStart, "DNS resolved")
        } catch (error: Throwable) {
            steps += DiagnosticStepResult("dns", false, clock.nowEpochMs() - started, safeDetail(error.message ?: "DNS failed"), "Check DNS or host configuration")
            return DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, steps, false))
        }
        val transportStart = clock.nowEpochMs()
        try {
            val request = Request.Builder().url(endpoint(provider.baseUrl, version(provider.kind), "models")).get().headers(headers(provider, key?.unsafeReveal(), includeAuth = true)).build()
            httpClient.newCall(request).execute().use { response ->
                steps += DiagnosticStepResult("tcp_tls", true, clock.nowEpochMs() - transportStart, "Transport connected")
                if (!response.isSuccessful) {
                    steps += DiagnosticStepResult("auth_models", false, 0, "HTTP ${response.code}", "Verify credentials and provider endpoint")
                    return DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, steps, false))
                }
            }
        } catch (error: Throwable) {
            steps += DiagnosticStepResult("tcp_tls", false, clock.nowEpochMs() - transportStart, safeDetail(error.message ?: "Transport failed"), "Check TLS or connectivity")
            return DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, steps, false))
        }
        steps += DiagnosticStepResult("auth_models", true, 0, "Authentication and model endpoint succeeded")
        steps += DiagnosticStepResult("generation_probe", true, 0, "Skipped by policy to avoid consuming provider output")
        return DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, steps, steps.all { it.passed }))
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

    private fun prepareRequest(target: ResolvedExecutionTarget, request: LlmRequest): Request {
        val url = when (target.providerKind) {
            ProviderKind.OPENAI_COMPATIBLE -> endpoint(target.baseUrl, "v1", if (target.apiWireMode == OpenAiWireMode.RESPONSES) "responses" else "chat/completions")
            ProviderKind.ANTHROPIC -> endpoint(target.baseUrl, "v1", "messages")
            ProviderKind.GEMINI -> endpoint(target.baseUrl, "v1beta", "models/${target.modelId}:streamGenerateContent").newBuilder().addQueryParameter("alt", "sse").addQueryParameter("key", target.apiKey.unsafeReveal()).build()
        }
        val body = when (target.providerKind) {
            ProviderKind.OPENAI_COMPATIBLE -> if (target.apiWireMode == OpenAiWireMode.RESPONSES) openAiResponsesBody(target, request) else openAiChatBody(target, request)
            ProviderKind.ANTHROPIC -> anthropicBody(target, request)
            ProviderKind.GEMINI -> geminiBody(target, request)
        }
        val requestBuilder = Request.Builder().url(url).post(body).headers(headers(target, target.apiKey.unsafeReveal(), includeAuth = true))
        if (target.providerKind == ProviderKind.ANTHROPIC) requestBuilder.header("anthropic-version", "2023-06-01")
        return requestBuilder.build()
    }

    private suspend fun parseStream(target: ResolvedExecutionTarget, response: Response, emitEvent: suspend (LlmStreamEvent) -> Unit): LlmStreamEvent? {
        val source = response.body?.byteStream() ?: return failed(LlmErrorCode.INCOMPLETE_STREAM, "Empty stream", true)
        var completed = false
        var finishReason: String? = null
        var usage: TokenUsage? = null
        var streamFailure: LlmStreamEvent.Failed? = null
        source.bufferedReader().useLines { lines ->
            var eventName: String? = null
            val data = StringBuilder()
            suspend fun flush() {
                if (data.isEmpty()) return
                val raw = data.toString()
                val result = parseEvent(target, eventName, raw)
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

    private fun parseEvent(target: ResolvedExecutionTarget, eventName: String?, rawData: String): Parsed {
        val data = rawData.trim()
        if (data == "[DONE]") return Parsed(emptyList(), true)
        val element = runCatching { json.parseToJsonElement(data) }.getOrElse { return Parsed(listOf(failed(LlmErrorCode.PROTOCOL_ERROR, "Malformed SSE payload", false))) }
        if (eventName == "error" || element.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "error") return Parsed(listOf(failed(LlmErrorCode.PROVIDER_ERROR, "Provider returned an error", false)))
        return when (target.providerKind) {
            ProviderKind.OPENAI_COMPATIBLE -> parseOpenAi(target, eventName, element)
            ProviderKind.ANTHROPIC -> parseAnthropic(target, eventName, element)
            ProviderKind.GEMINI -> parseGemini(target, element)
        }
    }

    private fun parseOpenAi(target: ResolvedExecutionTarget, event: String?, root: JsonElement): Parsed {
        val obj = root.jsonObject
        if (target.apiWireMode == OpenAiWireMode.RESPONSES) {
            val type = event ?: obj["type"]?.jsonPrimitive?.contentOrNull
            return when (type) {
                "response.output_text.delta" -> Parsed(listOf(LlmStreamEvent.TextDelta(obj["delta"]?.jsonPrimitive?.content.orEmpty())))
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> Parsed(listOf(LlmStreamEvent.ThinkingDelta(obj["delta"]?.jsonPrimitive?.content.orEmpty())))
                "response.output_item.added" -> {
                    val item = obj["item"]?.jsonObject
                    if (item?.stringOrNull("type") == "function_call") Parsed(listOf(LlmStreamEvent.ToolCallDelta(0, item.stringOrNull("call_id") ?: item.stringOrNull("id"), item.stringOrNull("name"), ""))) else Parsed(emptyList())
                }
                "response.function_call_arguments.delta" -> Parsed(listOf(LlmStreamEvent.ToolCallDelta(0, obj["item_id"]?.jsonPrimitive?.contentOrNull, obj["name"]?.jsonPrimitive?.contentOrNull, obj["delta"]?.jsonPrimitive?.content.orEmpty())))
                "response.completed" -> {
                    val response = obj["response"]?.jsonObject
                    val usage = response?.get("usage")?.jsonObject?.let { TokenUsage(it.intOrNull("input_tokens"), it.intOrNull("output_tokens"), it.intOrNull("total_tokens")) }
                    Parsed(emptyList(), true, response?.get("status")?.jsonPrimitive?.contentOrNull, usage)
                }
                "error" -> Parsed(listOf(failed(LlmErrorCode.PROVIDER_ERROR, "Provider returned an error", false)))
                else -> Parsed(emptyList())
            }
        }
        val choice = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject
        val delta = choice?.get("delta")?.jsonObject
        val events = ArrayList<LlmStreamEvent>()
        delta?.get("content")?.jsonPrimitive?.contentOrNull?.let { events += LlmStreamEvent.TextDelta(it) }
        delta?.get("reasoning_content")?.jsonPrimitive?.contentOrNull?.let { events += LlmStreamEvent.ThinkingDelta(it) }
        delta?.get("reasoning")?.jsonPrimitive?.contentOrNull?.let { events += LlmStreamEvent.ThinkingDelta(it) }
        delta?.get("tool_calls")?.jsonArray?.forEach { call ->
            val c = call.jsonObject
            val fn = c["function"]?.jsonObject
            events += LlmStreamEvent.ToolCallDelta(c.intOrNull("index") ?: 0, c.stringOrNull("id"), fn?.stringOrNull("name"), fn?.stringOrNull("arguments").orEmpty())
        }
        val usage = obj["usage"]?.jsonObject?.let { TokenUsage(it.intOrNull("prompt_tokens"), it.intOrNull("completion_tokens"), it.intOrNull("total_tokens")) }
        return Parsed(events, choice?.stringOrNull("finish_reason") != null, choice?.stringOrNull("finish_reason"), usage)
    }

    private fun parseAnthropic(target: ResolvedExecutionTarget, event: String?, root: JsonElement): Parsed {
        val obj = root.jsonObject
        val type = event ?: obj.stringOrNull("type")
        return when (type) {
            "content_block_delta" -> {
                val delta = obj["delta"]?.jsonObject ?: return Parsed(emptyList())
                when (delta.stringOrNull("type")) {
                    "text_delta" -> Parsed(listOf(LlmStreamEvent.TextDelta(delta.stringOrNull("text").orEmpty())))
                    "thinking_delta" -> Parsed(listOf(LlmStreamEvent.ThinkingDelta(delta.stringOrNull("thinking").orEmpty())))
                    "input_json_delta" -> Parsed(listOf(LlmStreamEvent.ToolCallDelta(0, null, null, delta.stringOrNull("partial_json").orEmpty())))
                    else -> Parsed(emptyList())
                }
            }
            "message_delta" -> {
                val delta = obj["delta"]?.jsonObject
                val usage = obj["usage"]?.jsonObject?.let { TokenUsage(null, it.intOrNull("output_tokens"), null) }
                Parsed(emptyList(), true, delta?.stringOrNull("stop_reason"), usage)
            }
            "message_stop" -> Parsed(emptyList(), true)
            "message_start" -> Parsed(emptyList(), false, usage = obj["message"]?.jsonObject?.get("usage")?.jsonObject?.let { TokenUsage(it.intOrNull("input_tokens"), null, null) })
            "error" -> Parsed(listOf(failed(LlmErrorCode.PROVIDER_ERROR, "Anthropic returned an error", false)))
            else -> Parsed(emptyList())
        }
    }

    private fun parseGemini(target: ResolvedExecutionTarget, root: JsonElement): Parsed {
        val obj = root.jsonObject
        val events = ArrayList<LlmStreamEvent>()
        obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray?.forEach { part ->
            val p = part.jsonObject
            p.stringOrNull("text")?.let { text -> if (p["thought"]?.jsonPrimitive?.booleanOrNull == true) events += LlmStreamEvent.ThinkingDelta(text) else events += LlmStreamEvent.TextDelta(text) }
            p["functionCall"]?.jsonObject?.let { fn -> events += LlmStreamEvent.ToolCallDelta(0, fn.stringOrNull("id"), fn.stringOrNull("name"), fn["args"]?.toString().orEmpty()) }
        }
        val usage = obj["usageMetadata"]?.jsonObject?.let { TokenUsage(it.intOrNull("promptTokenCount"), it.intOrNull("candidatesTokenCount"), it.intOrNull("totalTokenCount")) }
        val finish = obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject?.stringOrNull("finishReason")
        return Parsed(events, finish != null, finish, usage)
    }

    private suspend fun fetchJsonModels(provider: AiProviderConfig, apiKey: String): List<RemoteModelInfo> {
        val url = endpoint(provider.baseUrl, if (provider.kind == ProviderKind.OPENAI_COMPATIBLE) "v1" else "v1", "models")
        val request = Request.Builder().url(url).get().headers(headers(provider, apiKey, true)).build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code, response.body?.string())
            val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
            val array = (root["data"] ?: root["models"])?.jsonArray ?: throw IllegalStateException("invalid models field")
            return array.map { item ->
                val obj = item.jsonObject
                RemoteModelInfo(obj.stringOrNull("id") ?: throw IllegalStateException("invalid model id"), obj.stringOrNull("display_name") ?: obj.stringOrNull("id").orEmpty())
            }
        }
    }

    private suspend fun fetchGeminiModels(provider: AiProviderConfig, apiKey: String): List<RemoteModelInfo> {
        val result = ArrayList<RemoteModelInfo>()
        val seen = HashSet<String>()
        var token: String? = null
        do {
            val builder = endpoint(provider.baseUrl, "v1beta", "models").newBuilder().addQueryParameter("key", apiKey).addQueryParameter("pageSize", "1000")
            token?.let { builder.addQueryParameter("pageToken", it) }
            httpClient.newCall(Request.Builder().url(builder.build()).get().headers(headers(provider, apiKey, false)).build()).execute().use { response ->
                if (!response.isSuccessful) throw HttpFailure(response.code, response.body?.string())
                val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
                val models = root["models"]?.jsonArray ?: throw IllegalStateException("invalid models field")
                models.forEach { item ->
                    val obj = item.jsonObject
                    if (obj["supportedGenerationMethods"]?.jsonArray?.any { it.jsonPrimitive.contentOrNull == "generateContent" } == true) {
                        val name = obj.stringOrNull("name") ?: throw IllegalStateException("invalid name")
                        result += RemoteModelInfo(name.removePrefix("models/"), name)
                    }
                }
                val next = root.stringOrNull("nextPageToken")
                if (next != null && next.isNotEmpty() && !seen.add(next)) throw IllegalStateException("repeated page token")
                token = next?.takeIf { it.isNotEmpty() }
            }
        } while (token != null)
        return result
    }

    private fun openAiChatBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody {
        val messages = buildJsonArray { request.messages.forEach { add(buildJsonObject { put("role", it.role); put("content", it.content); it.name?.let { name -> put("name", name) } }) } }
        return buildJsonObject {
            put("model", target.modelId); put("messages", messages); put("stream", request.stream)
            samplingJson(target.sampling).forEach { (key, value) -> put(key, value) }
            put("stream_options", buildJsonObject { put("include_usage", true) })
        }.toString().toRequestBody(JSON)
    }

    private fun openAiResponsesBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody = buildJsonObject {
        put("model", target.modelId); put("stream", request.stream); put("store", false)
        put("input", buildJsonArray { request.messages.forEach { add(buildJsonObject { put("role", it.role); put("content", it.content) }) } })
        samplingJson(target.sampling).forEach { (key, value) -> put(key.replace("max_tokens", "max_output_tokens"), value) }
    }.toString().toRequestBody(JSON)

    private fun anthropicBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody = buildJsonObject {
        put("model", target.modelId); put("stream", request.stream); put("max_tokens", target.sampling.maxOutputTokens ?: 1024)
        put("messages", buildJsonArray { request.messages.filter { it.role != "system" }.forEach { add(buildJsonObject { put("role", if (it.role == "assistant") "assistant" else "user"); put("content", it.content) }) } })
        request.messages.firstOrNull { it.role == "system" }?.let { put("system", it.content) }
        target.sampling.temperature?.let { put("temperature", it) }
    }.toString().toRequestBody(JSON)

    private fun geminiBody(target: ResolvedExecutionTarget, request: LlmRequest): okhttp3.RequestBody = buildJsonObject {
        put("contents", buildJsonArray { request.messages.filter { it.role != "system" }.forEach { add(buildJsonObject { put("role", if (it.role == "assistant") "model" else "user"); put("parts", buildJsonArray { add(buildJsonObject { put("text", it.content) }) }) }) } })
        request.messages.firstOrNull { it.role == "system" }?.let { put("systemInstruction", buildJsonObject { put("parts", buildJsonArray { add(buildJsonObject { put("text", it.content) }) }) }) }
        put("generationConfig", buildJsonObject { target.sampling.temperature?.let { put("temperature", it) }; target.sampling.topP?.let { put("topP", it) }; target.sampling.maxOutputTokens?.let { put("maxOutputTokens", it) } })
    }.toString().toRequestBody(JSON)

    private fun samplingJson(sampling: SamplingConfig): Map<String, JsonElement> = buildMap {
        sampling.temperature?.let { put("temperature", JsonPrimitive(it)) }; sampling.topP?.let { put("top_p", JsonPrimitive(it)) }; sampling.maxOutputTokens?.let { put("max_tokens", JsonPrimitive(it)) }; sampling.presencePenalty?.let { put("presence_penalty", JsonPrimitive(it)) }; sampling.frequencyPenalty?.let { put("frequency_penalty", JsonPrimitive(it)) }
        if (sampling.stopSequences is OptionalField.Explicit) put("stop", Json.encodeToJsonElement((sampling.stopSequences as OptionalField.Explicit<List<String>>).value))
    }

    private fun headers(target: ResolvedExecutionTarget, apiKey: String?, includeAuth: Boolean): Headers = Headers.Builder().apply {
        target.headers.forEach { (k, v) -> add(k, v) }
        if (includeAuth) when (target.providerKind) { ProviderKind.ANTHROPIC -> add("x-api-key", apiKey.orEmpty()); ProviderKind.GEMINI -> Unit; ProviderKind.OPENAI_COMPATIBLE -> add("Authorization", "Bearer ${apiKey.orEmpty()}") }
    }.build()

    private fun headers(provider: AiProviderConfig, apiKey: String?, includeAuth: Boolean): Headers = Headers.Builder().apply {
        provider.defaultHeaders.forEach { (k, v) -> add(k, v) }
        if (includeAuth) when (provider.kind) { ProviderKind.ANTHROPIC -> add("x-api-key", apiKey.orEmpty()); ProviderKind.GEMINI -> Unit; ProviderKind.OPENAI_COMPATIBLE -> add("Authorization", "Bearer ${apiKey.orEmpty()}") }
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
    private fun safeDetail(message: String) = message.replace(Regex("(?i)(bearer\\s+|key[=:]\\s*)[^\\s,]+"), "[REDACTED]")
    private fun failed(code: LlmErrorCode, message: String, retryable: Boolean) = LlmStreamEvent.Failed(DomainError.LlmFailure(code, retryable = retryable, allowCredentialFailover = code == LlmErrorCode.RATE_LIMITED || code == LlmErrorCode.SERVER_ERROR, message = message))
    private fun mapHttpFailure(status: Int, body: String?): DomainError.LlmFailure = when (status) { 401, 403 -> DomainError.LlmFailure(LlmErrorCode.AUTH_FAILED, status, false, false, "Provider authentication failed"); 429 -> DomainError.LlmFailure(LlmErrorCode.RATE_LIMITED, status, true, true, "Provider rate limited the request"); in 500..599 -> DomainError.LlmFailure(LlmErrorCode.SERVER_ERROR, status, true, true, "Provider server error"); else -> DomainError.LlmFailure(LlmErrorCode.BAD_REQUEST, status, false, false, "Provider rejected the request") }
    private fun mapException(error: Throwable): DomainError.LlmFailure = when (error) { is HttpFailure -> mapHttpFailure(error.status, error.body); is java.net.UnknownHostException -> DomainError.LlmFailure(LlmErrorCode.DNS_FAILED, retryable = true, allowCredentialFailover = false, message = "DNS lookup failed"); else -> DomainError.LlmFailure(LlmErrorCode.PROVIDER_ERROR, retryable = error is IOException, allowCredentialFailover = error is IOException, message = safeDetail(error.message ?: "Provider request failed")) }

    private class HttpFailure(val status: Int, val body: String?) : IOException("HTTP $status")
    companion object { private val JSON = "application/json".toMediaType() }
}

private fun JsonObject.stringOrNull(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull
private fun JsonObject.intOrNull(name: String): Int? = this[name]?.jsonPrimitive?.intOrNull
