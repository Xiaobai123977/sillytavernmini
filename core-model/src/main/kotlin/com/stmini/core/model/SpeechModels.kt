package com.stmini.core.model

enum class TtsEngineKind { SYSTEM, EDGE_TTS, OPENAI_COMPATIBLE, ELEVENLABS, AZURE_TTS }
enum class SttEngineKind { SYSTEM, WHISPER_API }
enum class AutoSpeakMode { OFF, VOICE_ONLY, ALL }
enum class SpeechAuthMode { BEARER, X_API_KEY }

data class VoiceInfo(
    val id: String,
    val displayName: String,
    val locale: String,
    val gender: String,
    val engine: TtsEngineKind,
)

class SttAudioInput(bytes: ByteArray, val fileName: String, val mimeType: String) {
    private val content = bytes.copyOf()
    val sizeBytes: Long get() = content.size.toLong()
    fun copyBytes(): ByteArray = content.copyOf()
    override fun equals(other: Any?) = other is SttAudioInput && fileName == other.fileName && mimeType == other.mimeType && content.contentEquals(other.content)
    override fun hashCode() = 31 * (31 * fileName.hashCode() + mimeType.hashCode()) + content.contentHashCode()
    override fun toString() = "SttAudioInput(fileName=$fileName, mimeType=$mimeType, sizeBytes=$sizeBytes)"
}

data class SttTranscriptResult(val text: String, val language: String? = null)

class SpeechConfig private constructor(
    val engine: TtsEngineKind, val autoSpeak: AutoSpeakMode, val voiceBubbles: Boolean,
    val baseUrl: String, val speechPath: String, val model: String, val voice: String,
    val speed: Double, val instructions: String, val authMode: SpeechAuthMode,
    val secretRef: String, val hasApiKey: Boolean,
    val edgeVoice: String, val edgePitch: String, val azureRegion: String,
    val voiceMap: Map<String, String>,
    val sttEngine: SttEngineKind, val sttBaseUrl: String, val sttPath: String,
    val sttModel: String, val sttLanguage: String, val sttSecretRef: String, val hasSttApiKey: Boolean,
) {
    val apiReady: Boolean get() = baseUrl.isNotBlank()
    val ready: Boolean get() = when (engine) {
        TtsEngineKind.SYSTEM -> true
        TtsEngineKind.EDGE_TTS -> true
        TtsEngineKind.OPENAI_COMPATIBLE -> apiReady
        TtsEngineKind.ELEVENLABS -> true
        TtsEngineKind.AZURE_TTS -> azureRegion.isNotBlank() || baseUrl.isNotBlank()
    }
    val sttReady: Boolean get() = when (sttEngine) {
        SttEngineKind.SYSTEM -> true
        SttEngineKind.WHISPER_API -> sttBaseUrl.isNotBlank()
    }

    fun rebuild(
        engine: TtsEngineKind = this.engine, autoSpeak: AutoSpeakMode = this.autoSpeak, voiceBubbles: Boolean = this.voiceBubbles,
        baseUrl: String = this.baseUrl, speechPath: String = this.speechPath, model: String = this.model, voice: String = this.voice,
        speed: Double = this.speed, instructions: String = this.instructions, authMode: SpeechAuthMode = this.authMode,
        secretRef: String = this.secretRef, hasApiKey: Boolean = this.hasApiKey,
        edgeVoice: String = this.edgeVoice, edgePitch: String = this.edgePitch, azureRegion: String = this.azureRegion,
        voiceMap: Map<String, String> = this.voiceMap,
        sttEngine: SttEngineKind = this.sttEngine, sttBaseUrl: String = this.sttBaseUrl, sttPath: String = this.sttPath,
        sttModel: String = this.sttModel, sttLanguage: String = this.sttLanguage, sttSecretRef: String = this.sttSecretRef,
        hasSttApiKey: Boolean = this.hasSttApiKey,
    ): SpeechConfig = of(engine, autoSpeak, voiceBubbles, baseUrl, speechPath, model, voice, speed, instructions, authMode, secretRef, hasApiKey,
        edgeVoice, edgePitch, azureRegion, voiceMap, sttEngine, sttBaseUrl, sttPath, sttModel, sttLanguage, sttSecretRef, hasSttApiKey)

    fun resolveVoiceFor(characterId: String?, speakerName: String?): String? {
        characterId?.trim()?.takeIf { it.isNotEmpty() }?.let { voiceMap[it]?.takeIf { v -> v.isNotBlank() }?.let { v -> return v } }
        speakerName?.trim()?.takeIf { it.isNotEmpty() }?.let { voiceMap[it]?.takeIf { v -> v.isNotBlank() }?.let { v -> return v } }
        return null
    }

    companion object {
        fun of(
            engine: TtsEngineKind = TtsEngineKind.SYSTEM, autoSpeak: AutoSpeakMode = AutoSpeakMode.OFF, voiceBubbles: Boolean = true,
            baseUrl: String = "", speechPath: String = "/audio/speech", model: String = "", voice: String = "",
            speed: Double = 1.0, instructions: String = "", authMode: SpeechAuthMode = SpeechAuthMode.BEARER,
            secretRef: String = "speech_api_key", hasApiKey: Boolean = false,
            edgeVoice: String = "zh-CN-XiaoxiaoNeural", edgePitch: String = "+0Hz", azureRegion: String = "",
            voiceMap: Map<String, String> = emptyMap(),
            sttEngine: SttEngineKind = SttEngineKind.SYSTEM, sttBaseUrl: String = "", sttPath: String = "/audio/transcriptions",
            sttModel: String = "whisper-1", sttLanguage: String = "zh", sttSecretRef: String = "speech:stt_api_key",
            hasSttApiKey: Boolean = false,
        ): SpeechConfig {
            if (baseUrl.isNotBlank()) { val uri = java.net.URI(baseUrl); require(uri.scheme?.lowercase() in setOf("http", "https") && uri.host != null) }
            if (sttBaseUrl.isNotBlank()) { val uri = java.net.URI(sttBaseUrl); require(uri.scheme?.lowercase() in setOf("http", "https") && uri.host != null) }
            require(speed.isFinite())
            val cleanMap = java.util.Collections.unmodifiableMap(LinkedHashMap<String, String>().apply {
                voiceMap.forEach { (k, v) -> val key = k.trim(); if (key.isNotEmpty() && v.isNotBlank()) put(key, v.trim()) }
            })
            return SpeechConfig(
                engine, autoSpeak, voiceBubbles, baseUrl.trimEnd('/'), speechPath, model, voice,
                speed.coerceIn(0.25, 4.0), instructions, authMode, secretRef, hasApiKey,
                edgeVoice.trim().ifBlank { "zh-CN-XiaoxiaoNeural" }, edgePitch.trim().ifBlank { "+0Hz" }, azureRegion.trim(),
                cleanMap, sttEngine, sttBaseUrl.trimEnd('/'), sttPath.trim().ifBlank { "/audio/transcriptions" },
                sttModel.trim().ifBlank { "whisper-1" }, sttLanguage.trim(), sttSecretRef.trim().ifBlank { "speech:stt_api_key" }, hasSttApiKey,
            )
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
