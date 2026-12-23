package com.stmini.app.platform

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

class PersistentConfigRepositoryTest {
    private class MemorySecrets : SecretStore {
        private val values = mutableMapOf<String, SecretMaterial>()
        override suspend fun get(ref: String) = values[ref]
        override suspend fun put(ref: String, secret: SecretMaterial) { values[ref] = secret }
        override suspend fun delete(ref: String) { values.remove(ref) }
        override suspend fun has(ref: String) = ref in values
    }

    @Test fun `AI and speech configuration use simple snapshots and restore after restart`() = runBlocking {
        val directory = Files.createTempDirectory("persistent-config").toFile()
        try {
            val secrets = MemorySecrets()
            val aiFile = AtomicJsonFile(directory.resolve("ai-config.json"))
            val speechFile = AtomicJsonFile(directory.resolve("speech-config.json"))
            val ai = PersistentAiConfigRepository(secrets, aiFile)
            assertTrue(ai.recoverOnStartup() is DomainResult.Ok)
            val provider = AiProviderConfig.of(ProviderId("provider"), "Provider", ProviderKind.OPENAI_COMPATIBLE,
                "https://api.example", OpenAiWireMode.CHAT_COMPLETIONS, secretRef = "api", hasApiKey = false,
                enabled = true, updatedAtEpochMs = 1)
            assertTrue(ai.saveProvider(provider, SecretUpdate.Set(SecretMaterial.of("test-key"))) is DomainResult.Ok)
            val speech = PersistentSpeechConfigRepository(secrets, speechFile)
            assertTrue(speech.recoverOnStartup() is DomainResult.Ok)
            val speechConfig = SpeechConfig.of(engine = TtsEngineKind.OPENAI_COMPATIBLE, baseUrl = "https://voice.example", secretRef = "speech")
            assertTrue(speech.saveConfig(speechConfig, SecretUpdate.Set(SecretMaterial.of("speech-key"))) is DomainResult.Ok)

            val aiReload = PersistentAiConfigRepository(secrets, AtomicJsonFile(directory.resolve("ai-config.json")))
            val speechReload = PersistentSpeechConfigRepository(secrets, AtomicJsonFile(directory.resolve("speech-config.json")))
            assertTrue(aiReload.recoverOnStartup() is DomainResult.Ok)
            assertTrue(speechReload.recoverOnStartup() is DomainResult.Ok)
            assertEquals("Provider", aiReload.providers.value.single().name)
            assertTrue(aiReload.providers.value.single().hasApiKey)
            assertEquals("https://voice.example", speechReload.config.value.baseUrl)
            assertTrue(speechReload.config.value.hasApiKey)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `damaged config snapshots report an error with default runtime state`() = runBlocking {
        val directory = Files.createTempDirectory("persistent-config-damaged").toFile()
        try {
            directory.resolve("ai-config.json").writeText("{")
            directory.resolve("speech-config.json").writeText("{")
            val ai = PersistentAiConfigRepository(MemorySecrets(), AtomicJsonFile(directory.resolve("ai-config.json")))
            val speech = PersistentSpeechConfigRepository(MemorySecrets(), AtomicJsonFile(directory.resolve("speech-config.json")))
            assertTrue(ai.recoverOnStartup() is DomainResult.Err)
            assertTrue(speech.recoverOnStartup() is DomainResult.Err)
            assertTrue(ai.providers.value.isEmpty())
            assertEquals(SpeechConfig.of().baseUrl, speech.config.value.baseUrl)
            assertEquals(SpeechConfig.of().hasApiKey, speech.config.value.hasApiKey)
        } finally { directory.deleteRecursively() }
    }
}
