package com.stmini.core.llm

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmErrorCode
import com.stmini.core.model.SpeechAudioPayload
import com.stmini.core.model.SpeechConfig
import com.stmini.core.model.TtsEngineKind
import com.stmini.core.model.VoiceInfo
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * Native Microsoft Edge readaloud WebSocket TTS client.
 * Pure JVM (OkHttp WebSocket + MessageDigest), zero extra libraries, zero API key.
 */
class EdgeTtsClient(
    okHttpClient: OkHttpClient = OkHttpClient.Builder().build(),
    private val endpointUrl: String = DEFAULT_WS_URL,
    private val voicesUrl: String = DEFAULT_VOICES_URL,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxBytes: Int = MAX_BYTES,
    private val synthesisTimeoutMs: Long = 45_000L,
) {
    private val client = okHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    suspend fun synthesize(config: SpeechConfig, text: String, voiceOverride: String? = null): DomainResult<SpeechAudioPayload> {
        if (text.isBlank()) return failure("朗读文本为空", LlmErrorCode.BAD_REQUEST)
        val voice = voiceOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: config.edgeVoice.trim().takeIf { it.isNotEmpty() }
            ?: DEFAULT_VOICE
        val url = buildSynthesisUrl(config)
        val audioOut = ByteArrayOutputStream()
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        return try {
            withTimeout(synthesisTimeoutMs) {
                suspendCancellableCoroutine<DomainResult<SpeechAudioPayload>> { cont ->
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", EDGE_USER_AGENT)
                        .header("Origin", EDGE_ORIGIN)
                        .header("Pragma", "no-cache")
                        .header("Cache-Control", "no-cache")
                        .build()
                    val wsRef = AtomicReference<WebSocket?>()
                    val listener = object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val configFrame = buildString {
                                append("X-Timestamp:").append(timestampHeader()).append("\r\n")
                                append("Content-Type:application/json; charset=utf-8\r\n")
                                append("Path:speech.config\r\n\r\n")
                                append("{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}")
                            }
                            val ssml = buildSsml(text, voice, config.speed, config.edgePitch)
                            val ssmlFrame = buildString {
                                append("X-RequestId:").append(UUID.randomUUID().toString().replace("-", "")).append("\r\n")
                                append("Content-Type:application/ssml+xml\r\n")
                                append("X-Timestamp:").append(timestampHeader()).append("\r\n")
                                append("Path:ssml\r\n\r\n").append(ssml)
                            }
                            if (!webSocket.send(configFrame) || !webSocket.send(ssmlFrame)) {
                                fail(finished, cont, IOException("Edge TTS WebSocket send failed"), webSocket)
                            }
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (text.contains("Path:turn.end")) {
                                succeed(finished, cont, audioOut, webSocket)
                            } else if (text.contains("Path:turn.start") || text.contains("Path:response") || text.contains("Path:audio.metadata")) {
                                // Expected intermediate metadata frames; keep collecting.
                            }
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            try {
                                val data = bytes.toByteArray()
                                if (data.size < 2) return
                                val headerLength = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                                if (2 + headerLength > data.size) return
                                val header = String(data, 2, headerLength, Charsets.UTF_8)
                                if (header.contains("Path:audio")) {
                                    val payloadLength = data.size - 2 - headerLength
                                    synchronized(audioOut) {
                                        if (audioOut.size() + payloadLength > maxBytes) {
                                            fail(finished, cont, IOException("Edge TTS audio exceeds limit ($maxBytes bytes, cap ${MAX_BYTES / (1024 * 1024)} MiB)"), webSocket)
                                            return
                                        }
                                        audioOut.write(data, 2 + headerLength, payloadLength)
                                    }
                                }
                            } catch (ex: Exception) {
                                fail(finished, cont, ex, webSocket)
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            if (!finished.get()) fail(finished, cont, IOException("Edge TTS WebSocket closed early: $code $reason"), webSocket)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            if (!finished.get()) fail(finished, cont, IOException("Edge TTS WebSocket closed: $code $reason"))
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            fail(finished, cont, if (t is Exception) t else IOException(t.message ?: "Edge TTS WebSocket failure", t), webSocket)
                        }
                    }
                    val ws = client.newWebSocket(request, listener)
                    wsRef.set(ws)
                    cont.invokeOnCancellation {
                        finished.set(true)
                        try { ws.cancel() } catch (_: Exception) { }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            failure("Edge TTS 合成超时，请稍后重试", LlmErrorCode.TIMEOUT)
        } catch (ex: Exception) {
            failure(ex.message ?: "Edge TTS 合成失败")
        }
    }

    private fun succeed(finished: java.util.concurrent.atomic.AtomicBoolean, cont: kotlinx.coroutines.CancellableContinuation<DomainResult<SpeechAudioPayload>>, audio: ByteArrayOutputStream, ws: WebSocket) {
        if (!finished.compareAndSet(false, true)) return
        val bytes = synchronized(audio) { audio.toByteArray() }
        try { ws.close(1000, "done") } catch (_: Exception) { }
        if (!cont.isActive) return
        if (bytes.isEmpty()) cont.resume(failure("Edge TTS 未返回音频数据"))
        else cont.resume(DomainResult.Ok(SpeechAudioPayload(bytes, "mp3", "audio/mpeg")))
    }

    private fun fail(finished: java.util.concurrent.atomic.AtomicBoolean, cont: kotlinx.coroutines.CancellableContinuation<DomainResult<SpeechAudioPayload>>, error: Exception, ws: WebSocket? = null) {
        if (!finished.compareAndSet(false, true)) return
        try { ws?.cancel() ?: Unit } catch (_: Exception) { }
        if (cont.isActive) cont.resume(failure(error.message ?: "Edge TTS 连接失败"))
    }

    fun buildSynthesisUrl(config: SpeechConfig? = null): String {
        val base = when {
            endpointUrl != DEFAULT_WS_URL -> endpointUrl
            config != null && (config.baseUrl.startsWith("wss://") || config.baseUrl.startsWith("ws://")) -> config.baseUrl
            else -> endpointUrl
        }
        if (base.contains("TrustedClientToken=") && base.contains("Sec-MS-GEC=")) return base
        val sep = if (base.contains("?")) "&" else "?"
        val token = TRUSTED_CLIENT_TOKEN
        val gec = computeSecMsGec(clockMs(), token)
        val cid = UUID.randomUUID().toString().replace("-", "").uppercase(Locale.ROOT)
        return "$base$sep" + "TrustedClientToken=$token&Sec-MS-GEC=$gec&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION&ConnectionId=$cid"
    }

    fun curatedVoices(): List<VoiceInfo> = CURATED_VOICES

    suspend fun listVoices(config: SpeechConfig? = null, fetchRemote: Boolean = false): DomainResult<List<VoiceInfo>> {
        if (!fetchRemote) return DomainResult.Ok(CURATED_VOICES)
        return fetchLiveVoices()
    }

    suspend fun fetchLiveVoices(): DomainResult<List<VoiceInfo>> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(voicesUrl).header("User-Agent", EDGE_USER_AGENT).build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: ""
                if (!resp.isSuccessful) return@withContext failure("Edge 音色列表请求失败 (HTTP ${resp.code})")
                val arr = Json.parseToJsonElement(body).jsonArray
                val list = arr.mapNotNull { el ->
                    val obj = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                    val shortName = obj["ShortName"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val locale = obj["Locale"]?.jsonPrimitive?.content ?: shortName.take(5)
                    val name = obj["LocalName"]?.jsonPrimitive?.content ?: shortName
                    val gender = obj["Gender"]?.jsonPrimitive?.content ?: ""
                    VoiceInfo(shortName, "$name (${locale.substringBefore('-')})", locale, gender, TtsEngineKind.EDGE_TTS)
                }
                if (list.isEmpty()) DomainResult.Ok(CURATED_VOICES) else DomainResult.Ok(list)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (ex: Exception) { DomainResult.Ok(CURATED_VOICES) }
    }

    private fun timestampHeader(): String = java.time.format.DateTimeFormatter
        .ofPattern("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        .format(java.time.Instant.ofEpochMilli(clockMs()).atZone(java.time.ZoneOffset.UTC))

    companion object {
        const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        const val SEC_MS_GEC_VERSION = "1-130.0.2849.68"
        const val DEFAULT_WS_URL = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
        const val DEFAULT_VOICES_URL = "https://speech.platform.bing.com/consumer/speech/synthesize/readaloud/voices/list?trustedclienttoken=$TRUSTED_CLIENT_TOKEN"
        const val DEFAULT_VOICE = "zh-CN-XiaoxiaoNeural"
        const val MAX_BYTES = 16 * 1024 * 1024
        const val EDGE_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0"
        const val EDGE_ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        private const val FILETIME_EPOCH_OFFSET_SEC = 11_644_473_600L
        private const val WINDOW_SEC = 300L

        fun computeSecMsGec(epochMs: Long, token: String = TRUSTED_CLIENT_TOKEN): String {
            val unixSec = epochMs / 1000L
            var filetimeSec = unixSec + FILETIME_EPOCH_OFFSET_SEC
            filetimeSec -= filetimeSec % WINDOW_SEC
            val ticks = filetimeSec * 10_000_000L
            return sha256Hex("$ticks$token")
        }

        fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format(Locale.ROOT, "%02X", b.toInt() and 0xFF))
            return sb.toString()
        }

        fun xmlEscape(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }

        fun speedToRate(speed: Double): String {
            val percent = ((speed.coerceIn(0.25, 4.0) - 1.0) * 100.0).roundToInt()
            return if (percent >= 0) "+${percent}%" else "${percent}%"
        }

        fun buildSsml(text: String, voice: String, speed: Double, pitch: String): String {
            val locale = voice.take(5).takeIf { it.length == 5 && it[2] == '-' } ?: "zh-CN"
            val rate = speedToRate(speed)
            val safePitch = pitch.trim().ifBlank { "+0Hz" }
            return "<speak version=\"1.0\" xmlns=\"http://www.w3.org/2001/10/synthesis\" xml:lang=\"$locale\">" +
                "<voice name=\"${xmlEscape(voice)}\"><prosody pitch=\"${xmlEscape(safePitch)}\" rate=\"$rate\" volume=\"+0%\">" +
                "${xmlEscape(text)}</prosody></voice></speak>"
        }

        private fun v(id: String, name: String, locale: String, gender: String) =
            VoiceInfo(id, name, locale, gender, TtsEngineKind.EDGE_TTS)

        val CURATED_VOICES: List<VoiceInfo> = listOf(
            v("zh-CN-XiaoxiaoNeural", "晓晓 · 温柔女声 (普通话)", "zh-CN", "Female"),
            v("zh-CN-YunxiNeural", "云希 · 清朗男声 (普通话)", "zh-CN", "Male"),
            v("zh-CN-YunjianNeural", "云健 · 沉稳男声 (普通话)", "zh-CN", "Male"),
            v("zh-CN-XiaoyiNeural", "晓伊 · 活泼少女 (普通话)", "zh-CN", "Female"),
            v("zh-CN-YunyangNeural", "云扬 · 新闻男声 (普通话)", "zh-CN", "Male"),
            v("zh-CN-XiaochenNeural", "晓辰 · 自然女声 (普通话)", "zh-CN", "Female"),
            v("zh-HK-HiuMaanNeural", "曉曼 · 粤语女声 (香港)", "zh-HK", "Female"),
            v("zh-HK-WanLungNeural", "雲龍 · 粤语男声 (香港)", "zh-HK", "Male"),
            v("zh-TW-HsiaoChenNeural", "曉臻 · 繁中女声 (台湾)", "zh-TW", "Female"),
            v("zh-TW-YunJheNeural", "雲哲 · 繁中男声 (台湾)", "zh-TW", "Male"),
            v("zh-TW-HsiaoYuNeural", "曉雨 · 甜美繁中 (台湾)", "zh-TW", "Female"),
            v("en-US-AriaNeural", "Aria · Warm English Female", "en-US", "Female"),
            v("en-US-GuyNeural", "Guy · Casual English Male", "en-US", "Male"),
            v("en-US-JennyNeural", "Jenny · Conversational Female", "en-US", "Female"),
            v("ja-JP-NanamiNeural", "七海 Nanami · 日语女声", "ja-JP", "Female"),
            v("ja-JP-KeitaNeural", "圭太 Keita · 日语男声", "ja-JP", "Male"),
        )
    }

    private fun failure(message: String, code: LlmErrorCode = LlmErrorCode.PROVIDER_ERROR): DomainResult.Err =
        DomainResult.Err(DomainError.LlmFailure(code, null, true, false, message))
}
