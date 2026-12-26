package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class Batch7EdgeTtsAndWhisperSttTest {
    private fun binaryAudioFrame(audio: ByteArray): ByteString {
        val header = "X-RequestId:req\r\nPath:audio\r\n".toByteArray(Charsets.UTF_8)
        val out = ByteArray(2 + header.size + audio.size)
        out[0] = ((header.size shr 8) and 0xFF).toByte()
        out[1] = (header.size and 0xFF).toByte()
        System.arraycopy(header, 0, out, 2, header.size)
        System.arraycopy(audio, 0, out, 2 + header.size, audio.size)
        return out.toByteString()
    }

    private fun wsUrl(server: MockWebServer): String = server.url("/edge-ws").toString().replace("http://", "ws://")

    @Test fun edgeTtsExchangeCollectsAudioVerifiesSecMsGecAndEscapesSsml() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val received = mutableListOf<String>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    received += text
                    if (text.contains("Path:ssml")) {
                        webSocket.send(binaryAudioFrame("ID3-".toByteArray()))
                        webSocket.send(binaryAudioFrame(byteArrayOf(1, 2, 3, 4)))
                        webSocket.send("X-Timestamp:now\r\nPath:turn.end\r\n\r\n{}")
                        webSocket.close(1000, "done")
                    }
                }
            }))
            val fixedNow = 1_760_000_100_000L - ((1_760_000_100L + 11_644_473_600L) % 300L) * 1000L
            val edge = EdgeTtsClient(endpointUrl = wsUrl(server), clockMs = { fixedNow })
            val config = SpeechConfig.of(engine = TtsEngineKind.EDGE_TTS, edgeVoice = "zh-CN-XiaoxiaoNeural", edgePitch = "+5Hz", speed = 1.2)
            assertTrue(config.ready)
            assertFalse(config.hasApiKey)

            val result = withContext(Dispatchers.IO) { edge.synthesize(config, "你好 <世界> & \"朋友\" 'A'") } as DomainResult.Ok
            assertArrayEquals(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), '-'.code.toByte(), 1, 2, 3, 4), result.value.copyBytes())

            val request = server.takeRequest(2, TimeUnit.SECONDS) ?: error("missing upgrade request")
            assertEquals(request.requestUrl?.queryParameter("TrustedClientToken"), EdgeTtsClient.TRUSTED_CLIENT_TOKEN)
            val gec = request.requestUrl?.queryParameter("Sec-MS-GEC")
            assertNotNull(gec)
            assertTrue(gec!!.matches(Regex("^[0-9A-F]{64}$")))
            assertEquals(gec, EdgeTtsClient.computeSecMsGec(fixedNow))
            assertNotNull(request.requestUrl?.queryParameter("Sec-MS-GEC-Version"))
            assertNotNull(request.requestUrl?.queryParameter("ConnectionId"))
            // SEC_MS_GEC differs when window advances by 5 minutes
            assertNotEquals(EdgeTtsClient.computeSecMsGec(fixedNow), EdgeTtsClient.computeSecMsGec(fixedNow + 301_000L))
            assertEquals(EdgeTtsClient.computeSecMsGec(fixedNow), EdgeTtsClient.computeSecMsGec(fixedNow + 120_000L))

            withTimeout(3000) { while (received.count { it.contains("Path:ssml") } == 0) yield() }
            val configFrame = received.first { it.contains("Path:speech.config") }
            assertTrue(configFrame.contains("audio-24khz-48kbitrate-mono-mp3"))
            val ssml = received.first { it.contains("Path:ssml") }
            assertTrue(ssml.contains("voice name=\"zh-CN-XiaoxiaoNeural\""))
            assertTrue(ssml.contains("rate=\"+20%\""))
            assertTrue(ssml.contains("pitch=\"+5Hz\""))
            assertTrue(ssml.contains("你好 &lt;世界&gt; &amp; &quot;朋友&quot; &apos;A&apos;"))
            assertFalse(ssml.contains("<世界>"))
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test fun edgeTtsCancellationClosesWebSocketWithoutHanging() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val serverClosed = CompletableDeferred<Boolean>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    serverClosed.complete(true)
                    webSocket.close(code, reason)
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    serverClosed.complete(true)
                }
            }))
            val edge = EdgeTtsClient(endpointUrl = wsUrl(server), synthesisTimeoutMs = 10_000L)
            val config = SpeechConfig.of(engine = TtsEngineKind.EDGE_TTS)
            val job = launch(Dispatchers.Default) { edge.synthesize(config, "long synthesis") }
            withTimeout(3000) { server.takeRequest(2, TimeUnit.SECONDS) }
            delay(100)
            job.cancelAndJoin()
            withTimeout(3000) { serverClosed.await() }
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test fun edgeTtsEnforces16MiBAudioCap() = runBlocking {
        assertEquals(16 * 1024 * 1024, EdgeTtsClient.MAX_BYTES)
        val server = MockWebServer()
        server.start()
        try {
            val chunk = ByteArray(32 * 1024) { 0x42 }
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("Path:ssml")) {
                        repeat(5) { webSocket.send(binaryAudioFrame(chunk)) }
                    }
                }
            }))
            val edge = EdgeTtsClient(endpointUrl = wsUrl(server), maxBytes = 64 * 1024)
            val result = withContext(Dispatchers.IO) { edge.synthesize(SpeechConfig.of(engine = TtsEngineKind.EDGE_TTS), "hi") }
            assertTrue(result is DomainResult.Err, "Expected cap failure, got $result")
            assertTrue((result as DomainResult.Err).error.message.contains("exceeds limit"))
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test fun curatedVoicesContainChineseEnglishJapaneseAndElevenLabsAzureDispatch() = runBlocking {
        val curated = EdgeTtsClient().curatedVoices()
        assertTrue(curated.size >= 15)
        assertTrue(curated.any { it.id == "zh-CN-XiaoxiaoNeural" })
        assertTrue(curated.any { it.id == "zh-CN-YunxiNeural" })
        assertTrue(curated.any { it.id.startsWith("en-US-") })
        assertTrue(curated.any { it.id.startsWith("ja-JP-") })

        val server = MockWebServer()
        server.start()
        try {
            val secrets = TestSecretStore()
            secrets.values["speech_api_key"] = SecretMaterial.of("eleven-key")
            secrets.values["azure_key"] = SecretMaterial.of("azure-key")
            val client = OkHttpSpeechClient(secrets)

            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("eleven-audio").setHeader("Content-Type", "audio/mpeg"))
            val elevenCfg = SpeechConfig.of(engine = TtsEngineKind.ELEVENLABS, baseUrl = server.url("/api").toString(), voice = "voice-123", model = "eleven_multilingual_v2", hasApiKey = true)
            val eleven = client.synthesize(elevenCfg, "hi eleven") as DomainResult.Ok
            assertEquals("eleven-audio", eleven.value.copyBytes().decodeToString())
            val req1 = server.takeRequest()
            assertEquals("/api/v1/text-to-speech/voice-123", req1.path)
            assertEquals("eleven-key", req1.getHeader("xi-api-key"))

            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("azure-audio"))
            val azureCfg = SpeechConfig.of(engine = TtsEngineKind.AZURE_TTS, baseUrl = server.url("/").toString().trimEnd('/'), voice = "zh-CN-YunxiNeural", azureRegion = "eastasia", secretRef = "azure_key", hasApiKey = true)
            val azure = client.synthesize(azureCfg, "hello & <world>") as DomainResult.Ok
            assertEquals("azure-audio", azure.value.copyBytes().decodeToString())
            val req2 = server.takeRequest()
            assertEquals("/cognitiveservices/v1", req2.path)
            assertEquals("azure-key", req2.getHeader("Ocp-Apim-Subscription-Key"))
            val body2 = req2.body.readUtf8()
            assertTrue(body2.contains("zh-CN-YunxiNeural"))
            assertTrue(body2.contains("hello &amp; &lt;world&gt;"))
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test fun whisperSttMultipartWorksWithEmptyKeyAndBearerKeyAndPlainText() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val secrets = TestSecretStore()
            val client = OkHttpSpeechClient(secrets)

            // Empty API key (local whisper server) + JSON response
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"text":"你好世界","language":"zh"}"""))
            val localCfg = SpeechConfig.of(sttEngine = SttEngineKind.WHISPER_API, sttBaseUrl = server.url("/v1").toString(), sttModel = "whisper-1", sttLanguage = "zh", hasSttApiKey = false)
            val audio = SttAudioInput(byteArrayOf(1, 2, 3, 4), "sample.wav", "audio/wav")
            val r1 = client.transcribe(localCfg, audio) as DomainResult.Ok
            assertEquals("你好世界", r1.value.text)
            val req1 = server.takeRequest()
            assertEquals("/v1/audio/transcriptions", req1.path)
            assertNull(req1.getHeader("Authorization"))
            assertTrue(req1.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
            val body1 = req1.body.readUtf8()
            assertTrue(body1.contains("""filename="sample.wav""""))
            assertTrue(body1.contains("""name="model""""))
            assertTrue(body1.contains("whisper-1"))
            assertTrue(body1.contains("""name="language""""))

            // Bearer key + plain text response
            secrets.values["stt-secret"] = SecretMaterial.of("whisper-token")
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("plain transcript"))
            val remoteCfg = localCfg.rebuild(sttSecretRef = "stt-secret", hasSttApiKey = true)
            val r2 = client.transcribe(remoteCfg, audio) as DomainResult.Ok
            assertEquals("plain transcript", r2.value.text)
            val req2 = server.takeRequest()
            assertEquals("Bearer whisper-token", req2.getHeader("Authorization"))

            // Defensive copy check
            val src = byteArrayOf(9, 8, 7)
            val safeInput = SttAudioInput(src, "a.wav", "audio/wav")
            src[0] = 0
            assertEquals(9.toByte(), safeInput.copyBytes()[0])
        } finally {
            runCatching { server.shutdown() }
        }
    }
}
