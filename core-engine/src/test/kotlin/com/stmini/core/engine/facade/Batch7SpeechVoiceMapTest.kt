package com.stmini.core.engine.facade

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch7SpeechVoiceMapTest {
    private class Repo(initial: SpeechConfig) : SpeechConfigRepository {
        override val config = MutableStateFlow(initial)
        override suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig> {
            this.config.value = config
            return DomainResult.Ok(config)
        }
        override suspend fun clearEndpoint(): DomainResult<SpeechConfig> = DomainResult.Ok(config.value)
    }

    private class FakeClient : SpeechClient {
        val voicesUsed = mutableListOf<String?>()
        var lastAudioSize = -1L
        override suspend fun synthesize(config: SpeechConfig, text: String, voiceOverride: String?): DomainResult<SpeechAudioPayload> {
            voicesUsed += voiceOverride
            return DomainResult.Ok(SpeechAudioPayload(byteArrayOf(1, 2), "mp3", "audio/mpeg"))
        }
        override suspend fun listVoices(config: SpeechConfig): DomainResult<List<VoiceInfo>> =
            DomainResult.Ok(listOf(VoiceInfo("v1", "声线一", "zh-CN", "Female", config.engine)))
        override suspend fun transcribe(config: SpeechConfig, audio: SttAudioInput): DomainResult<SttTranscriptResult> {
            lastAudioSize = audio.sizeBytes
            return DomainResult.Ok(SttTranscriptResult("识别文本:" + audio.fileName, "zh"))
        }
    }

    private class Adapter : SpeechOutputAdapter {
        val played = java.util.concurrent.atomic.AtomicInteger()
        override suspend fun stop() = Unit
        override suspend fun speakSystem(text: String, voice: String, speed: Double) = Unit
        override suspend fun playAudioBytes(audio: SpeechAudioPayload) { played.incrementAndGet() }
    }

    @Test fun voiceMapPriorityIsCharacterIdOverSpeakerName() {
        val cfg = SpeechConfig.of(voiceMap = mapOf("char-1" to "VoiceChar", "小云" to "VoiceName"))
        assertEquals("VoiceChar", cfg.resolveVoiceFor("char-1", "小云"))
        assertEquals("VoiceName", cfg.resolveVoiceFor("unknown-char", "小云"))
        assertEquals("VoiceName", cfg.resolveVoiceFor("小云", null))
        assertNull(cfg.resolveVoiceFor("other", "别人"))
        assertNull(cfg.resolveVoiceFor(null, null))
    }

    @Test fun edgeTtsReadyWithoutKeyAndFacadeUsesCharacterVoiceMapAndSetCharacterVoice() = runBlocking {
        val initial = SpeechConfig.of(
            engine = TtsEngineKind.EDGE_TTS,
            edgeVoice = "zh-CN-XiaoxiaoNeural",
            voiceMap = mapOf("c1" to "zh-CN-YunjianNeural", "旁白君" to "zh-CN-YunyangNeural"),
        )
        assertTrue(initial.ready)
        assertFalse(initial.hasApiKey)
        val repo = Repo(initial)
        val client = FakeClient()
        val adapter = Adapter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val facade = SpeechFacadeImpl(repo, client, adapter, scope)
        try {
            val chatId = ChatId("chat-batch7")
            facade.toggleMessage(chatId, MessageId("m1"), "第一句", "c1", "小云")
            withTimeout(2000) { while (client.voicesUsed.isEmpty()) delay(10) }
            assertEquals("zh-CN-YunjianNeural", client.voicesUsed.first())

            facade.toggleMessage(chatId, MessageId("m2"), "第二句", "c-other", "旁白君")
            withTimeout(2000) { while (client.voicesUsed.size < 2) delay(10) }
            assertEquals("zh-CN-YunyangNeural", client.voicesUsed[1])

            val setResult = facade.setCharacterVoice("c2", "zh-CN-XiaoyiNeural") as DomainResult.Ok
            assertEquals("zh-CN-XiaoyiNeural", setResult.value.voiceMap["c2"])

            val removed = facade.setCharacterVoice("c2", null) as DomainResult.Ok
            assertFalse("c2" in removed.value.voiceMap)
            assertEquals("zh-CN-YunjianNeural", removed.value.voiceMap["c1"])
            assertEquals("zh-CN-XiaoxiaoNeural", removed.value.edgeVoice)

            val voices = facade.listVoices() as DomainResult.Ok
            assertEquals("v1", voices.value.first().id)

            val tr = facade.transcribe(SttAudioInput(byteArrayOf(1, 2, 3), "mic.wav", "audio/wav")) as DomainResult.Ok
            assertEquals("识别文本:mic.wav", tr.value.text)
            assertEquals(3L, client.lastAudioSize)
        } finally {
            scope.cancel()
        }
    }
}
