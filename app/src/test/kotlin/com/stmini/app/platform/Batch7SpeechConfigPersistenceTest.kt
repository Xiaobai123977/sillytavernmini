package com.stmini.app.platform

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class Batch7SpeechConfigPersistenceTest {
    private class MemorySecrets : SecretStore {
        private val values = mutableMapOf<String, SecretMaterial>()
        override suspend fun get(ref: String) = values[ref]
        override suspend fun put(ref: String, secret: SecretMaterial) { values[ref] = secret }
        override suspend fun delete(ref: String) { values.remove(ref) }
        override suspend fun has(ref: String) = ref in values
    }

    @Test fun roundtripPersistsEdgeVoiceMapAndSttFieldsAndSecrets() = runBlocking {
        val dir = Files.createTempDirectory("batch7-speech-persist").toFile()
        try {
            val secrets = MemorySecrets()
            val file = AtomicJsonFile(dir.resolve("speech-config.json"))
            val repo = PersistentSpeechConfigRepository(secrets, file)
            assertTrue(repo.recoverOnStartup() is DomainResult.Ok)

            val config = SpeechConfig.of(
                engine = TtsEngineKind.EDGE_TTS,
                autoSpeak = AutoSpeakMode.VOICE_ONLY,
                edgeVoice = "zh-CN-YunxiNeural",
                edgePitch = "+4Hz",
                azureRegion = "eastasia",
                voiceMap = mapOf("char-1" to "zh-CN-YunjianNeural", "Alice" to "en-US-AriaNeural"),
                sttEngine = SttEngineKind.WHISPER_API,
                sttBaseUrl = "http://192.168.1.50:8080",
                sttPath = "/inference",
                sttModel = "large-v3-turbo",
                sttLanguage = "zh",
                sttSecretRef = "speech:custom_stt_key",
                hasSttApiKey = true,
            )
            assertTrue(repo.saveConfig(config, SecretUpdate.Keep) is DomainResult.Ok)
            assertTrue(repo.saveSttSecret(SecretUpdate.Set(SecretMaterial.of("local-whisper-token"))) is DomainResult.Ok)

            val reload = PersistentSpeechConfigRepository(secrets, AtomicJsonFile(dir.resolve("speech-config.json")))
            assertTrue(reload.recoverOnStartup() is DomainResult.Ok)
            val restored = reload.config.value
            assertEquals(TtsEngineKind.EDGE_TTS, restored.engine)
            assertEquals("zh-CN-YunxiNeural", restored.edgeVoice)
            assertEquals("+4Hz", restored.edgePitch)
            assertEquals("eastasia", restored.azureRegion)
            assertEquals("zh-CN-YunjianNeural", restored.voiceMap["char-1"])
            assertEquals("en-US-AriaNeural", restored.voiceMap["Alice"])
            assertEquals(SttEngineKind.WHISPER_API, restored.sttEngine)
            assertEquals("http://192.168.1.50:8080", restored.sttBaseUrl)
            assertEquals("/inference", restored.sttPath)
            assertEquals("large-v3-turbo", restored.sttModel)
            assertEquals("speech:custom_stt_key", restored.sttSecretRef)
            assertTrue(restored.hasSttApiKey)
            assertTrue(restored.ready)

            assertTrue(reload.saveSttSecret(SecretUpdate.Clear) is DomainResult.Ok)
            val cleared = PersistentSpeechConfigRepository(secrets, AtomicJsonFile(dir.resolve("speech-config.json")))
            assertTrue(cleared.recoverOnStartup() is DomainResult.Ok)
            assertFalse(cleared.config.value.hasSttApiKey)
        } finally { dir.deleteRecursively() }
    }

    @Test fun legacyV1SpeechConfigWithoutNewFieldsLoadsWithDefaults() = runBlocking {
        val dir = Files.createTempDirectory("batch7-speech-legacy").toFile()
        try {
            val legacy = """
                {"schemaVersion":1,"engine":"OPENAI_COMPATIBLE","autoSpeak":"OFF","voiceBubbles":true,"baseUrl":"https://voice.legacy.test/v1","speechPath":"/audio/speech","model":"tts-1","voice":"alloy","speed":1.0,"instructions":"","authMode":"BEARER","secretRef":"speech_api_key","hasApiKey":true}
            """.trimIndent()
            dir.resolve("speech-config.json").writeText(legacy, Charsets.UTF_8)
            val secrets = MemorySecrets()
            secrets.put("speech_api_key", SecretMaterial.of("legacy-key"))
            val repo = PersistentSpeechConfigRepository(secrets, AtomicJsonFile(dir.resolve("speech-config.json")))
            assertTrue(repo.recoverOnStartup() is DomainResult.Ok)
            val c = repo.config.value
            assertEquals(TtsEngineKind.OPENAI_COMPATIBLE, c.engine)
            assertEquals("https://voice.legacy.test/v1", c.baseUrl)
            assertEquals("alloy", c.voice)
            assertTrue(c.hasApiKey)
            assertEquals("zh-CN-XiaoxiaoNeural", c.edgeVoice)
            assertEquals("+0Hz", c.edgePitch)
            assertEquals("", c.azureRegion)
            assertTrue(c.voiceMap.isEmpty())
            assertEquals(SttEngineKind.SYSTEM, c.sttEngine)
            assertEquals("/audio/transcriptions", c.sttPath)
            assertEquals("whisper-1", c.sttModel)
            assertEquals("zh", c.sttLanguage)
            assertEquals("speech:stt_api_key", c.sttSecretRef)
            assertFalse(c.hasSttApiKey)
        } finally { dir.deleteRecursively() }
    }
}
