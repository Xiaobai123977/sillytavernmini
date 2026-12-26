package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

class OkHttpSpeechClient(
    private val secretStore: SecretStore,
    okHttpClient: OkHttpClient = OkHttpClient.Builder().build(),
    private val edgeClient: EdgeTtsClient = EdgeTtsClient(okHttpClient),
) : SpeechClient {
    private val client = okHttpClient.newBuilder().callTimeout(120, TimeUnit.SECONDS).build()

    override suspend fun synthesize(config: SpeechConfig, text: String, voiceOverride: String?): DomainResult<SpeechAudioPayload> = withContext(Dispatchers.IO) {
        try {
            when (config.engine) {
                TtsEngineKind.SYSTEM -> failure("系统朗读由系统 TTS 引擎直接合成")
                TtsEngineKind.EDGE_TTS -> edgeClient.synthesize(config, text, voiceOverride)
                TtsEngineKind.OPENAI_COMPATIBLE -> synthesizeOpenAiCompatible(config, text, voiceOverride)
                TtsEngineKind.ELEVENLABS -> synthesizeElevenLabs(config, text, voiceOverride)
                TtsEngineKind.AZURE_TTS -> synthesizeAzure(config, text, voiceOverride)
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (error: Error) { throw error
        } catch (error: Exception) { return@withContext failure(error.message ?: error.cause?.message ?: "语音合成失败") }
    }

    private suspend fun synthesizeOpenAiCompatible(config: SpeechConfig, text: String, voiceOverride: String?): DomainResult<SpeechAudioPayload> {
        val secret = secretStore.get(config.secretRef)?.unsafeReveal().orEmpty()
        val url = config.baseUrl.trimEnd('/') + "/" + config.speechPath.trim().trimStart('/').ifBlank { "audio/speech" }
        val payload = buildJsonObject {
            put("model", config.model.trim().ifBlank { "tts-1" }); put("input", text); put("voice", voiceOverride?.trim()?.takeIf { it.isNotEmpty() } ?: config.voice.trim().ifBlank { "alloy" }); put("response_format", "mp3")
            if (config.speed != 1.0) put("speed", config.speed.coerceIn(0.25, 4.0))
            if (config.instructions.isNotBlank()) put("instructions", config.instructions.trim())
        }.toString()
        val requestBuilder = Request.Builder().url(url).post(payload.toRequestBody(JSON))
        if (secret.isNotEmpty()) when (config.authMode) { SpeechAuthMode.BEARER -> requestBuilder.header("Authorization", "Bearer $secret"); SpeechAuthMode.X_API_KEY -> requestBuilder.header("x-api-key", secret) }
        return executeAudio(requestBuilder.build())
    }

    private suspend fun synthesizeElevenLabs(config: SpeechConfig, text: String, voiceOverride: String?): DomainResult<SpeechAudioPayload> {
        val secret = secretStore.get(config.secretRef)?.unsafeReveal().orEmpty()
        val base = config.baseUrl.trim().ifBlank { "https://api.elevenlabs.io" }.trimEnd('/')
        val voiceId = voiceOverride?.trim()?.takeIf { it.isNotEmpty() } ?: config.voice.trim().ifBlank { "21m00Tcm4TlvDq8ikWAM" }
        val url = if (base.endsWith("/v1")) "$base/text-to-speech/$voiceId" else "$base/v1/text-to-speech/$voiceId"
        val payload = buildJsonObject {
            put("text", text)
            put("model_id", config.model.trim().ifBlank { "eleven_multilingual_v2" })
            put("voice_settings", buildJsonObject { put("stability", 0.5); put("similarity_boost", 0.75); if (config.speed != 1.0) put("speed", config.speed) })
        }.toString()
        val requestBuilder = Request.Builder().url(url)
            .header("Accept", "audio/mpeg")
            .post(payload.toRequestBody(JSON))
        if (secret.isNotEmpty()) requestBuilder.header("xi-api-key", secret)
        return executeAudio(requestBuilder.build())
    }

    private suspend fun synthesizeAzure(config: SpeechConfig, text: String, voiceOverride: String?): DomainResult<SpeechAudioPayload> {
        val secret = secretStore.get(config.secretRef)?.unsafeReveal().orEmpty()
        val region = config.azureRegion.trim().ifBlank { return failure("请填写 Azure 语音服务的区域（如 eastasia）", code = LlmErrorCode.UNCONFIGURED) }
        val voice = voiceOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: config.voice.trim().takeIf { it.isNotEmpty() }
            ?: config.edgeVoice.trim().ifBlank { EdgeTtsClient.DEFAULT_VOICE }
        val url = if (config.baseUrl.startsWith("http://") || config.baseUrl.startsWith("https://"))
            config.baseUrl.trimEnd('/') + "/cognitiveservices/v1" else "https://${region}.tts.speech.microsoft.com/cognitiveservices/v1"
        val ssml = "<speak version=\"1.0\" xmlns=\"http://www.w3.org/2001/10/synthesis\" xml:lang=\"zh-CN\"><voice name=\"${EdgeTtsClient.xmlEscape(voice)}\"><prosody rate=\"${EdgeTtsClient.speedToRate(config.speed)}\">${EdgeTtsClient.xmlEscape(text)}</prosody></voice></speak>"
        val requestBuilder = Request.Builder().url(url)
            .header("Ocp-Apim-Subscription-Key", secret)
            .header("X-Microsoft-OutputFormat", "audio-24khz-48kbitrate-mono-mp3")
            .header("User-Agent", "STmini")
            .post(ssml.toRequestBody("application/ssml+xml; charset=utf-8".toMediaType()))
        return executeAudio(requestBuilder.build())
    }

    override suspend fun listVoices(config: SpeechConfig): DomainResult<List<VoiceInfo>> {
        if (config.engine == TtsEngineKind.EDGE_TTS) return edgeClient.listVoices(config)
        return DomainResult.Ok(emptyList())
    }

    override suspend fun transcribe(config: SpeechConfig, audio: SttAudioInput): DomainResult<SttTranscriptResult> = withContext(Dispatchers.IO) {
        try {
            if (audio.sizeBytes == 0L) return@withContext failure("录音内容为空，请重新录音", code = LlmErrorCode.BAD_REQUEST)
            if (audio.sizeBytes > MAX_BYTES) return@withContext failure("录音文件超过 16 MiB 上限", code = LlmErrorCode.BAD_REQUEST)
            val base = config.sttBaseUrl.trim().ifBlank { config.baseUrl.trim() }.ifBlank {
                return@withContext failure("请填写 Whisper 接口地址（支持本地 http:// 服务）", code = LlmErrorCode.UNCONFIGURED)
            }
            val baseTrimmed = base.trimEnd('/')
            val pathPart = config.sttPath.trim().ifBlank { "/audio/transcriptions" }
            val url = if (pathPart.startsWith("http://") || pathPart.startsWith("https://")) pathPart
                else baseTrimmed + "/" + pathPart.trimStart('/')
            val fileMime = audio.mimeType.ifBlank { "audio/wav" }
            val mediaType = runCatching { fileMime.toMediaType() }.getOrDefault("application/octet-stream".toMediaType())
            val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", audio.fileName.ifBlank { "recording.wav" }, audio.copyBytes().toRequestBody(mediaType))
                .addFormDataPart("model", config.sttModel.trim().ifBlank { "whisper-1" })
            if (config.sttLanguage.isNotBlank()) multipart.addFormDataPart("language", config.sttLanguage.trim())
            val requestBuilder = Request.Builder().url(url).post(multipart.build())
            val secret = secretStore.get(config.sttSecretRef)?.unsafeReveal()
                ?: secretStore.get(config.secretRef)?.unsafeReveal()
            if (!secret.isNullOrBlank()) requestBuilder.header("Authorization", "Bearer $secret")
            client.newCall(requestBuilder.build()).execute().use { response ->
                val body = response.body ?: return@withContext failure("语音识别响应为空")
                val bytes = readLimited(body.byteStream())
                val raw = bytes.toString(Charsets.UTF_8).trim()
                if (!response.isSuccessful) {
                    return@withContext failure("语音识别接口返回 HTTP ${response.code}: ${raw.take(400)}", response.code)
                }
                if (raw.isEmpty()) return@withContext failure("未识别到语音内容，请靠近麦克风重试")
                if (raw.startsWith("{")) {
                    val json = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
                    val text = json?.get("text")?.jsonPrimitive?.contentOrNull
                    val errorMsg = (json?.get("error") as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                    if (!text.isNullOrBlank()) {
                        val lang = json["language"]?.jsonPrimitive?.contentOrNull ?: config.sttLanguage
                        return@withContext DomainResult.Ok(SttTranscriptResult(text.trim(), lang))
                    }
                    return@withContext failure(errorMsg ?: "语音识别响应格式不正确: ${raw.take(200)}")
                }
                return@withContext DomainResult.Ok(SttTranscriptResult(raw, config.sttLanguage))
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (error: Error) { throw error
        } catch (error: Exception) { return@withContext failure(error.message ?: "语音识别失败") }
    }

    private fun executeAudio(request: Request): DomainResult<SpeechAudioPayload> {
        client.newCall(request).execute().use { response ->
            val bytes = readLimited(response.body?.byteStream() ?: throw IOException("Speech response body is empty"))
            if (!response.isSuccessful) return failure("Speech endpoint returned HTTP ${response.code}: ${bytes.toString(Charsets.UTF_8).take(500)}", response.code)
            if (bytes.isEmpty()) return failure("Speech endpoint returned no audio")
            val first = bytes.firstOrNull { it != 0x20.toByte() && it != 0x09.toByte() && it != 0x0a.toByte() && it != 0x0d.toByte() }
            if (first == '{'.code.toByte() || first == '['.code.toByte()) {
                val raw = bytes.toString(Charsets.UTF_8)
                val parsed = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
                val message = (parsed as? JsonObject)?.get("error")?.let { err -> (err as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: err.jsonPrimitive.contentOrNull }
                    ?: (parsed as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: "Speech endpoint returned JSON instead of audio"
                return failure(message.take(300), response.code)
            }
            return DomainResult.Ok(SpeechAudioPayload(bytes, "mp3", "audio/mpeg"))
        }
    }

    private fun readLimited(input: java.io.InputStream): ByteArray {
        input.use { stream -> val output = ByteArrayOutputStream(); val buffer = ByteArray(8192); while (true) { val read = stream.read(buffer); if (read < 0) break; if (output.size() + read > MAX_BYTES) throw IOException("Speech response exceeds limit"); output.write(buffer, 0, read) }; return output.toByteArray() }
    }
    private fun failure(message: String, status: Int? = null, code: LlmErrorCode = LlmErrorCode.PROVIDER_ERROR): DomainResult.Err =
        DomainResult.Err(DomainError.LlmFailure(code, status, false, false, message))
    companion object { const val MAX_BYTES = 16 * 1024 * 1024; private val JSON = "application/json".toMediaType() }
}
