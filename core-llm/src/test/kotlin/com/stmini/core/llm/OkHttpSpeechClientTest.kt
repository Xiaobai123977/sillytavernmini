package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class OkHttpSpeechClientTest {
    @Test fun requestCarriesAuthSpeedAndInstructionsAndReturnsAudio() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val secrets = TestSecretStore(); secrets.values["speech"] = SecretMaterial.of("sensitive-key")
            val client = OkHttpSpeechClient(secrets, privateRequestFilter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false)))
            server.enqueue(MockResponse().setBody("audio-bytes"))
            val config = SpeechConfig.of(engine = TtsEngineKind.OPENAI_COMPATIBLE, baseUrl = server.url("/v1").toString(), speechPath = "/audio/speech", model = "tts-1", voice = "alloy", speed = 7.0, instructions = "calm", secretRef = "speech", hasApiKey = true)
            val result = client.synthesize(config, "hello") as DomainResult.Ok
            assertEquals("audio/mpeg", result.value.mimeType)
            val req = server.takeRequest()
            assertEquals("/v1/audio/speech", req.path)
            assertEquals("Bearer sensitive-key", req.getHeader("Authorization"))
            val body = req.body.readUtf8()
            assertTrue(body.contains("\"speed\":4.0")); assertTrue(body.contains("\"instructions\":\"calm\""))
        } finally { server.shutdown() }
    }

    @Test fun jsonAndEmptyResponsesFailWithoutLeakingSecret() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val secrets = TestSecretStore(); secrets.values["speech"] = SecretMaterial.of("top-secret")
            val client = OkHttpSpeechClient(secrets, privateRequestFilter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false)))
            val config = SpeechConfig.of(engine = TtsEngineKind.OPENAI_COMPATIBLE, baseUrl = server.url("/").toString(), authMode = SpeechAuthMode.X_API_KEY, secretRef = "speech", hasApiKey = true)
            server.enqueue(MockResponse().setBody("  {\"error\":{\"message\":\"top-secret denied\"}}"))
            val json = client.synthesize(config, "hello") as DomainResult.Err
            assertFalse(json.error.message.contains("top-secret"))
            assertTrue(json.error.message.contains("[REDACTED]"))
            server.enqueue(MockResponse().setBody(""))
            assertTrue((client.synthesize(config, "hello") as DomainResult.Err).error.message.contains("no audio"))
        } finally { server.shutdown() }
    }

    @Test fun responseLimitIsEnforced() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val secrets = TestSecretStore(); secrets.values["speech"] = SecretMaterial.of("speech-key")
            val client = OkHttpSpeechClient(secrets, privateRequestFilter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false)))
            val config = SpeechConfig.of(engine = TtsEngineKind.OPENAI_COMPATIBLE, baseUrl = server.url("/").toString(), authMode = SpeechAuthMode.X_API_KEY, secretRef = "speech", hasApiKey = true)
            server.enqueue(MockResponse().setBody("x".repeat(OkHttpSpeechClient.MAX_BYTES + 1)))
            val result = client.synthesize(config, "hello") as DomainResult.Err
            assertTrue(result.error.message.contains("Speech response exceeds limit"))
        } finally { server.shutdown() }
    }
}
