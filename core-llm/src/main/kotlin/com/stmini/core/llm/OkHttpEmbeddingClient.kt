package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class OkHttpEmbeddingClient(
    private val configRepository: AiConfigRepository,
    private val secretStore: SecretStore,
    private val requestLogRepository: RequestLogRepository,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder().build(),
    private val clock: Clock = object : Clock { override fun nowEpochMs() = System.currentTimeMillis() },
    private val privateRequestFilter: PrivateRequestFilter = PrivateRequestFilter(),
) : EmbeddingClient {
    private val httpClient = privateRequestFilter.clientBuilder(okHttpClient).build()
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun embed(texts: List<String>, identity: EmbeddingModelIdentity): DomainResult<EmbeddingBatch> {
        if (texts.isEmpty()) return invalid("Embedding input cannot be empty")
        val provider = configRepository.providers.value.firstOrNull { it.enabled }
            ?: return DomainResult.Err(DomainError.AuthOrConfig("provider_unavailable", "No enabled embedding provider is configured"))
        if (provider.kind == ProviderKind.ANTHROPIC) return failure(LlmErrorCode.UNSUPPORTED_WIRE_MODE, "Anthropic does not provide a native embeddings endpoint")
        val secret = secretStore.get(provider.secretRef)
            ?: return DomainResult.Err(DomainError.AuthOrConfig("missing_api_key", "Provider has no API key"))
        val apiKey = secret.unsafeReveal()
        if (provider.kind == ProviderKind.OPENAI_COMPATIBLE) {
            return execute(provider, identity.modelTag, apiKey, openAiRequest(provider, identity.modelTag, texts, apiKey), identity, texts.size) { root ->
                val data = root.jsonObject["data"] as? JsonArray ?: throw InvalidEmbeddingResponse("Missing embedding data")
                val indexed = data.map { element ->
                    val item = element.jsonObject
                    val index = item["index"]?.jsonPrimitive?.content?.toIntOrNull() ?: throw InvalidEmbeddingResponse("Missing embedding index")
                    index to parseVector(item["embedding"])
                }
                val expectedIndices = (0 until texts.size).toSet()
                if (indexed.size != texts.size || indexed.map { it.first }.toSet() != expectedIndices) {
                    throw InvalidEmbeddingResponse("Embedding indices do not match input positions")
                }
                indexed.sortedBy { it.first }.map { it.second }
            }
        }
        return execute(provider, identity.modelTag, apiKey, geminiRequest(provider, identity.modelTag, texts, apiKey), identity, texts.size) { root ->
            val obj = root.jsonObject
            val entries = (obj["embeddings"] as? JsonArray)?.map { it.jsonObject["values"] }
                ?: listOf(obj["embedding"]?.jsonObject?.get("values"))
            entries.map(::parseVector)
        }
    }

    private suspend fun execute(
        provider: AiProviderConfig,
        modelId: String,
        apiKey: String,
        request: Request,
        identity: EmbeddingModelIdentity,
        expectedCount: Int,
        parse: (kotlinx.serialization.json.JsonElement) -> List<FloatArray>,
    ): DomainResult<EmbeddingBatch> {
        val start = clock.nowEpochMs()
        var status: Int? = null
        var succeeded = false
        var errorCode: String? = null
        var call: Call? = null
        try {
            call = httpClient.newCall(request)
            val response = executeCancellable(call)
            response.use {
                status = response.code
                if (!response.isSuccessful) {
                    val error = mapHttpFailure(response.code, response.body?.string())
                    errorCode = error.llmCode.name
                    return DomainResult.Err(error)
                }
                val batch = try {
                    val vectors = parse(json.parseToJsonElement(response.body?.string().orEmpty()))
                    if (vectors.size != expectedCount) throw InvalidEmbeddingResponse("Embedding vector count does not match input count")
                    EmbeddingBatch.of(identity, vectors.map { EmbeddingVector.of(it) })
                } catch (_: Throwable) {
                    errorCode = LlmErrorCode.INVALID_RESPONSE_FORMAT.name
                    return DomainResult.Err(DomainError.LlmFailure(LlmErrorCode.INVALID_RESPONSE_FORMAT, retryable = false, allowCredentialFailover = false, message = "Provider returned embeddings with invalid count, values, or dimensions"))
                }
                succeeded = true
                return DomainResult.Ok(batch)
            }
        } catch (cancelled: CancellationException) {
            errorCode = LlmErrorCode.CANCELLED.name
            throw cancelled
        } catch (error: Throwable) {
            val mapped = mapException(error)
            errorCode = mapped.llmCode.name
            return DomainResult.Err(mapped)
        } finally {
            call?.cancel()
            val safeSummary = RequestLogRedactor.redactSummary(
                "POST ${request.url.encodedPath} status=${status ?: "none"} model=$modelId",
                provider.additionalSensitiveHeaderNames,
                listOf(apiKey),
            )
            runCatching {
                requestLogRepository.append(
                    RedactedRequestLog(UUID.randomUUID().toString(), clock.nowEpochMs(), provider.id, null,
                        modelId, status, (clock.nowEpochMs() - start).coerceAtLeast(0), succeeded, errorCode, safeSummary),
                )
            }
        }
    }

    private suspend fun executeCancellable(call: Call): Response = suspendCancellableCoroutine { continuation ->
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

    private fun openAiRequest(provider: AiProviderConfig, model: String, texts: List<String>, apiKey: String): Request {
        val body = buildJsonObject {
            put("model", model)
            put("input", buildJsonArray { texts.forEach { add(it) } })
        }.toString().toRequestBody(JSON)
        return Request.Builder().url(endpoint(provider.baseUrl, "v1", "embeddings"))
            .post(body).headers(headers(provider, apiKey, ProviderKind.OPENAI_COMPATIBLE)).build()
    }

    private fun geminiRequest(provider: AiProviderConfig, model: String, texts: List<String>, apiKey: String): Request {
        val body = buildJsonObject {
            put("requests", buildJsonArray {
                texts.forEach { text -> add(buildJsonObject {
                    put("model", "models/$model")
                    put("content", buildJsonObject { put("parts", buildJsonArray { add(buildJsonObject { put("text", text) }) }) })
                }) }
            })
        }.toString().toRequestBody(JSON)
        val url = endpoint(provider.baseUrl, "v1beta", "models/$model:batchEmbedContents")
            .newBuilder().addQueryParameter("key", apiKey).build()
        return Request.Builder().url(url).post(body).headers(headers(provider, apiKey, ProviderKind.GEMINI)).build()
    }

    private fun headers(provider: AiProviderConfig, apiKey: String, kind: ProviderKind): Headers = Headers.Builder().apply {
        provider.defaultHeaders.forEach { (name, value) -> add(name, value) }
        if (kind == ProviderKind.OPENAI_COMPATIBLE) add("Authorization", "Bearer $apiKey")
    }.build()

    private fun endpoint(base: String, version: String, path: String): HttpUrl {
        val url = base.toHttpUrl()
        val segments = url.pathSegments.filter { it.isNotEmpty() }.toMutableList()
        if (segments.lastOrNull() != version) segments += version
        segments += path.trim('/').split('/').filter { it.isNotEmpty() }
        return url.newBuilder().encodedPath("/" + segments.joinToString("/")).build()
    }

    private fun parseVector(element: kotlinx.serialization.json.JsonElement?): FloatArray {
        val values = element as? JsonArray ?: throw InvalidEmbeddingResponse("Missing vector values")
        return try { values.map { it.jsonPrimitive.content.toFloatOrNull() ?: throw InvalidEmbeddingResponse("Invalid vector values") }.toFloatArray() }
        catch (_: Throwable) { throw InvalidEmbeddingResponse("Invalid vector values") }
    }

    private fun mapHttpFailure(status: Int, body: String?): DomainError.LlmFailure {
        val detail = body.orEmpty().trim().take(500)
        val suffix = detail.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty()
        return when (status) {
        401, 403 -> DomainError.LlmFailure(LlmErrorCode.AUTH_FAILED, status, false, false, "Provider authentication failed$suffix")
        429 -> DomainError.LlmFailure(LlmErrorCode.RATE_LIMITED, status, true, true, "Provider rate limited the request$suffix")
        in 500..599 -> DomainError.LlmFailure(LlmErrorCode.SERVER_ERROR, status, true, true, "Provider server error$suffix")
        else -> DomainError.LlmFailure(LlmErrorCode.BAD_REQUEST, status, false, false, "Provider rejected the request$suffix")
        }
    }

    private fun mapException(error: Throwable): DomainError.LlmFailure = when (error) {
        is PrivateRequestFilter.PrivateRequestBlockedException -> DomainError.LlmFailure(LlmErrorCode.PROXY_FAILED, retryable = false, allowCredentialFailover = false, message = "Provider request blocked by network policy")
        is java.net.UnknownHostException -> DomainError.LlmFailure(LlmErrorCode.DNS_FAILED, retryable = true, allowCredentialFailover = false, message = "DNS lookup failed")
        else -> DomainError.LlmFailure(LlmErrorCode.PROVIDER_ERROR, retryable = error is IOException, allowCredentialFailover = error is IOException, message = "Provider embedding request failed")
    }

    private fun invalid(message: String): DomainResult<EmbeddingBatch> = DomainResult.Err(DomainError.LlmFailure(LlmErrorCode.INVALID_RESPONSE_FORMAT, retryable = false, allowCredentialFailover = false, message = message))
    private fun failure(code: LlmErrorCode, message: String): DomainResult<EmbeddingBatch> = DomainResult.Err(DomainError.LlmFailure(code, retryable = false, allowCredentialFailover = false, message = message))
    private class InvalidEmbeddingResponse(message: String) : RuntimeException(message)

    companion object {
        private val JSON = "application/json".toMediaType()
    }
}
