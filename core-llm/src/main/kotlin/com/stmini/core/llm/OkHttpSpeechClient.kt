package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

class OkHttpSpeechClient(
    private val secretStore: SecretStore,
    okHttpClient: OkHttpClient = OkHttpClient.Builder().build(),
    private val privateRequestFilter: PrivateRequestFilter = PrivateRequestFilter(),
) : SpeechClient {
    private val client = privateRequestFilter.clientBuilder(okHttpClient).callTimeout(120, TimeUnit.SECONDS).build()

    override suspend fun synthesize(config: SpeechConfig, text: String, voiceOverride: String?): DomainResult<SpeechAudioPayload> {
        try {
            val secret = if (config.hasApiKey) secretStore.get(config.secretRef)?.unsafeReveal() else null
            if (secret == null) return failure("Speech API key is missing")
            val url = config.baseUrl.trimEnd('/') + "/" + config.speechPath.trim().trimStart('/').ifBlank { "audio/speech" }
            val payload = buildJsonObject {
                put("model", config.model.trim().ifBlank { "tts-1" }); put("input", text); put("voice", voiceOverride?.trim()?.takeIf { it.isNotEmpty() } ?: config.voice.trim().ifBlank { "alloy" }); put("response_format", "mp3")
                if (config.speed != 1.0) put("speed", config.speed.coerceIn(0.25, 4.0))
                if (config.instructions.isNotBlank()) put("instructions", config.instructions.trim())
            }.toString()
            val requestBuilder = Request.Builder().url(url).post(payload.toRequestBody(JSON))
            if (!secret.isNullOrEmpty()) when (config.authMode) { SpeechAuthMode.BEARER -> requestBuilder.header("Authorization", "Bearer $secret"); SpeechAuthMode.X_API_KEY -> requestBuilder.header("x-api-key", secret) }
            client.newCall(requestBuilder.build()).execute().use { response ->
                val bytes = readLimited(response.body?.byteStream() ?: throw IOException("Speech response body is empty"))
                if (!response.isSuccessful) return failure("Speech endpoint returned HTTP ${response.code}: ${bytes.toString(Charsets.UTF_8).take(500)}", response.code)
                if (bytes.isEmpty()) return failure("Speech endpoint returned no audio")
                val first = bytes.firstOrNull { it != 0x20.toByte() && it != 0x09.toByte() && it != 0x0a.toByte() && it != 0x0d.toByte() }
                if (first == '{'.code.toByte() || first == '['.code.toByte()) {
                    val raw = bytes.toString(Charsets.UTF_8)
                    val parsed = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
                    val message = (parsed as? JsonObject)?.get("error")?.let { err -> (err as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: err.jsonPrimitive.contentOrNull }
                        ?: (parsed as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: "Speech endpoint returned JSON instead of audio"
                    val safe = secret.takeIf { it.isNotEmpty() }?.let { message.replace(it, "[REDACTED]") } ?: message
                    return failure(safe.take(300), response.code)
                }
                val format = "mp3"
                return DomainResult.Ok(SpeechAudioPayload(bytes, format, "audio/mpeg"))
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (error: Error) { throw error
        } catch (error: Exception) { return failure(error.message ?: error.cause?.message ?: "Speech request failed") }
    }

    private fun readLimited(input: java.io.InputStream): ByteArray {
        input.use { stream -> val output = ByteArrayOutputStream(); val buffer = ByteArray(8192); while (true) { val read = stream.read(buffer); if (read < 0) break; if (output.size() + read > MAX_BYTES) throw IOException("Speech response exceeds limit"); output.write(buffer, 0, read) }; return output.toByteArray() }
    }
    private fun failure(message: String, status: Int? = null): DomainResult.Err = DomainResult.Err(DomainError.LlmFailure(LlmErrorCode.PROVIDER_ERROR, status, false, false, message))
    companion object { const val MAX_BYTES = 16 * 1024 * 1024; private val JSON = "application/json".toMediaType() }
}
