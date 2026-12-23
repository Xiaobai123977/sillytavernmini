package com.stmini.core.model

enum class TtsEngineKind { SYSTEM, OPENAI_COMPATIBLE }
enum class AutoSpeakMode { OFF, VOICE_ONLY, ALL }
enum class SpeechAuthMode { BEARER, X_API_KEY }

class SpeechConfig private constructor(
    val engine: TtsEngineKind, val autoSpeak: AutoSpeakMode, val voiceBubbles: Boolean,
    val baseUrl: String, val speechPath: String, val model: String, val voice: String,
    val speed: Double, val instructions: String, val authMode: SpeechAuthMode,
    val secretRef: String, val hasApiKey: Boolean,
) {
    val apiReady: Boolean get() = baseUrl.isNotBlank()
    val ready: Boolean get() = engine == TtsEngineKind.SYSTEM || (engine == TtsEngineKind.OPENAI_COMPATIBLE && apiReady)
    companion object {
        fun of(engine: TtsEngineKind = TtsEngineKind.SYSTEM, autoSpeak: AutoSpeakMode = AutoSpeakMode.OFF, voiceBubbles: Boolean = true, baseUrl: String = "", speechPath: String = "/audio/speech", model: String = "", voice: String = "", speed: Double = 1.0, instructions: String = "", authMode: SpeechAuthMode = SpeechAuthMode.BEARER, secretRef: String = "speech_api_key", hasApiKey: Boolean = false): SpeechConfig {
            if (baseUrl.isNotBlank()) { val uri = java.net.URI(baseUrl); require(uri.scheme?.lowercase() in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) }
            require(speed.isFinite())
            return SpeechConfig(engine, autoSpeak, voiceBubbles, baseUrl.trimEnd('/'), speechPath, model, voice, speed.coerceIn(0.25, 4.0), instructions, authMode, secretRef, hasApiKey)
        }
    }
}

data class SpeechPlaybackState(val messageId: MessageId?, val loading: Boolean, val playing: Boolean, val errorMessage: String?)
class SpeechAudioPayload(bytes: ByteArray, val format: String, val mimeType: String) {
    private val content = bytes.copyOf()
    val sizeBytes: Long get() = content.size.toLong()
    fun copyBytes(): ByteArray = content.copyOf()
    override fun equals(other: Any?) = other is SpeechAudioPayload && format == other.format && mimeType == other.mimeType && content.contentEquals(other.content)
    override fun hashCode() = 31 * (31 * format.hashCode() + mimeType.hashCode()) + content.contentHashCode()
    override fun toString() = "SpeechAudioPayload(sizeBytes=$sizeBytes, format=$format, mimeType=$mimeType)"
}
