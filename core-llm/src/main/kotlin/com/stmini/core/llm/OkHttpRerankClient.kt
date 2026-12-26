package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Pure JVM OkHttp client for standard `/rerank` endpoints (OpenAI-compatible, Cohere, Jina,
 * SiliconFlow). Sends {model, query, documents, top_n} with a Bearer token when a secret is
 * configured, parses `results` accepting both `relevance_score` and `score`, validates document
 * index bounds, caps the response at 4 MiB, and honours per-call timeout and coroutine cancellation.
 */
class OkHttpRerankClient(
    private val secretStore: SecretStore,
    okHttpClient: OkHttpClient = OkHttpClient.Builder().build(),
) : RerankClient {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun rerank(query: String, documents: List<String>, config: RerankConfig): DomainResult<List<RerankScore>> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext DomainResult.Ok(emptyList())
        if (documents.isEmpty()) return@withContext DomainResult.Ok(emptyList())
        val base = config.baseUrl.trim().ifBlank {
            return@withContext failure("Rerank endpoint address is not configured", LlmErrorCode.UNCONFIGURED)
        }
        val model = config.model.trim().ifBlank {
            return@withContext failure("Rerank model is not configured", LlmErrorCode.UNCONFIGURED)
        }
        val url = buildEndpoint(base)
        val topN = config.topN.coerceIn(1, documents.size)
        val payload = buildJsonObject {
            put("model", model)
            put("query", query)
            put("documents", JsonArray(documents.map { JsonPrimitive(it) }))
            put("top_n", topN)
        }.toString()
        val builder = Request.Builder().url(url).post(payload.toRequestBody(JSON))
        val secret = if (config.secretRef.isBlank()) null else runCatching { secretStore.get(config.secretRef)?.unsafeReveal() }.getOrNull()
        if (!secret.isNullOrBlank()) builder.header("Authorization", "Bearer $secret")
        val callTimeout = if (config.timeoutMs > 0) config.timeoutMs else DEFAULT_TIMEOUT_MS
        val client = if (callTimeout == DEFAULT_TIMEOUT_MS) baseClient else baseClient.newBuilder().callTimeout(callTimeout, TimeUnit.MILLISECONDS).build()
        try {
            suspendCancellableCoroutine { continuation ->
                val call = client.newCall(builder.build())
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!continuation.isActive) return
                        continuation.resumeWithException(e)
                    }
                    override fun onResponse(call: Call, response: Response) {
                        val parsed = executeParse(response, documents)
                        if (continuation.isActive) continuation.resume(parsed)
                    }
                })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        } catch (error: Exception) {
            return@withContext failure(error.message ?: "Rerank request failed")
        }
    }

    private fun executeParse(response: Response, documents: List<String>): DomainResult<List<RerankScore>> {
        try {
            response.use {
                val bytes = readLimited(it.body?.byteStream() ?: throw IOException("Rerank response body is empty"))
                val raw = bytes.toString(Charsets.UTF_8).trim()
                if (!it.isSuccessful) {
                    return failure("Rerank endpoint returned HTTP ${it.code}: ${raw.take(400)}", mapHttpStatus(it.code))
                }
                if (raw.isEmpty()) return failure("Rerank endpoint returned an empty body", LlmErrorCode.INVALID_RESPONSE_FORMAT)
                val root = try { json.parseToJsonElement(raw).jsonObject } catch (_: Exception) {
                    return failure("Rerank response is not valid JSON", LlmErrorCode.INVALID_RESPONSE_FORMAT)
                }
                val results = root["results"] as? JsonArray ?: return failure("Rerank response missing results array", LlmErrorCode.INVALID_RESPONSE_FORMAT)
                val scores = LinkedHashMap<Int, Double>()
                for (element in results) {
                    val item = element as? JsonObject ?: continue
                    val index = (item["index"] ?: item["document_index"])?.jsonPrimitive?.intOrNull ?: continue
                    val score = (item["relevance_score"] ?: item["score"])?.jsonPrimitive?.doubleOrNull ?: continue
                    if (index !in documents.indices) continue
                    if (!score.isFinite()) continue
                    if (index !in scores || score > scores.getValue(index)) scores[index] = score
                }
                return DomainResult.Ok(scores.entries.sortedWith(compareByDescending<Map.Entry<Int, Double>> { it.value }.thenBy { it.key }).map { RerankScore(it.key, it.value) })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        } catch (error: Exception) {
            return failure(error.message ?: "Rerank response parse failed", LlmErrorCode.INVALID_RESPONSE_FORMAT)
        }
    }

    private fun buildEndpoint(base: String): String {
        val trimmed = base.trimEnd('/')
        return if (trimmed.endsWith("/rerank")) trimmed else "$trimmed/rerank"
    }

    private fun readLimited(input: java.io.InputStream): ByteArray {
        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (output.size() + read > MAX_BYTES) throw IOException("Rerank response exceeds 4 MiB limit")
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    private fun mapHttpStatus(status: Int): LlmErrorCode = when (status) {
        401, 403 -> LlmErrorCode.AUTH_FAILED
        429 -> LlmErrorCode.RATE_LIMITED
        in 500..599 -> LlmErrorCode.SERVER_ERROR
        else -> LlmErrorCode.BAD_REQUEST
    }

    private fun failure(message: String, code: LlmErrorCode = LlmErrorCode.PROVIDER_ERROR): DomainResult.Err =
        DomainResult.Err(DomainError.LlmFailure(code, retryable = code == LlmErrorCode.RATE_LIMITED || code == LlmErrorCode.SERVER_ERROR, allowCredentialFailover = false, message = message))

    private val baseClient = OkHttpClient.Builder().callTimeout(DEFAULT_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
        const val DEFAULT_TIMEOUT_MS = 15_000L
        private val JSON = "application/json".toMediaType()
    }
}
