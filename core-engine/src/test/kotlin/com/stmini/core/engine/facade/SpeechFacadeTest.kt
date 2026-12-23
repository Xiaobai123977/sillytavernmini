package com.stmini.core.engine.facade

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SpeechFacadeTest {
    private class ConfigRepo(initial: SpeechConfig) : SpeechConfigRepository {
        override val config = MutableStateFlow(initial)
        override suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig> { this.config.value = config; return DomainResult.Ok(config) }
        override suspend fun clearEndpoint(): DomainResult<SpeechConfig> = DomainResult.Ok(config.value)
    }
    private class Client : SpeechClient {
        var count = 0
        var cancelNext = false
        override suspend fun synthesize(config: SpeechConfig, text: String, voiceOverride: String?): DomainResult<SpeechAudioPayload> {
            count++
            if (cancelNext) throw CancellationException("synthesis cancelled")
            return DomainResult.Ok(SpeechAudioPayload(byteArrayOf(1), "mp3", "audio/mpeg"))
        }
    }
    private class Adapter : SpeechOutputAdapter {
        val started = mutableListOf<String>()
        val stopped = java.util.concurrent.atomic.AtomicInteger()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val entered = mutableMapOf<String, CompletableDeferred<Unit>>()
        override suspend fun stop() { stopped.incrementAndGet() }
        override suspend fun speakSystem(text: String, voice: String, speed: Double) {
            started += text
            entered.getOrPut(text) { CompletableDeferred() }.complete(Unit)
            gates.getOrPut(text) { CompletableDeferred() }.await()
        }
        override suspend fun playAudioBytes(audio: SpeechAudioPayload) {
            started += "audio"
            awaitCancellation()
        }
    }
    private class DelayedStopAdapter : SpeechOutputAdapter {
        val stopCalls = java.util.concurrent.atomic.AtomicInteger()
        val firstStopEntered = CompletableDeferred<Unit>()
        val firstStopRelease = CompletableDeferred<Unit>()
        val secondStopEntered = CompletableDeferred<Unit>()
        val secondStopRelease = CompletableDeferred<Unit>()
        val started = java.util.concurrent.CopyOnWriteArrayList<String>()
        val speakEntered = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val speakRelease = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        override suspend fun stop() {
            when (stopCalls.incrementAndGet()) {
                1 -> {
                    firstStopEntered.complete(Unit)
                    firstStopRelease.await()
                }
                else -> {
                    secondStopEntered.complete(Unit)
                    secondStopRelease.await()
                }
            }
        }

        override suspend fun speakSystem(text: String, voice: String, speed: Double) {
            started += text
            speakEntered.computeIfAbsent(text) { CompletableDeferred() }.complete(Unit)
            speakRelease.computeIfAbsent(text) { CompletableDeferred() }.await()
        }

        override suspend fun playAudioBytes(audio: SpeechAudioPayload) = awaitCancellation()
    }
    private fun config(engine: TtsEngineKind) = SpeechConfig.of(engine = engine, baseUrl = if (engine == TtsEngineKind.OPENAI_COMPATIBLE) "https://example.com" else "", model = "voice-model", voice = "alloy")

    @Test fun `new message waits for previous adapter stop before starting playback`() = runBlocking {
        val adapter = DelayedStopAdapter()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val facade = SpeechFacadeImpl(ConfigRepo(config(TtsEngineKind.SYSTEM)), Client(), adapter, testScope)
        try {
            facade.toggleMessage(ChatId("chat"), MessageId("a"), "A")
            withTimeout(1000) { adapter.firstStopEntered.await() }
            assertTrue(adapter.started.isEmpty())
            adapter.firstStopRelease.complete(Unit)
            withTimeout(1000) { adapter.speakEntered.getOrPut("A") { CompletableDeferred() }.await() }

            facade.toggleMessage(ChatId("chat"), MessageId("b"), "B")
            withTimeout(1000) { adapter.secondStopEntered.await() }
            assertEquals(listOf("A"), adapter.started)
            adapter.secondStopRelease.complete(Unit)
            withTimeout(1000) { adapter.speakEntered.getOrPut("B") { CompletableDeferred() }.await() }
            assertEquals(listOf("A", "B"), adapter.started)

            adapter.speakRelease.getValue("B").complete(Unit)
            withTimeout(1000) {
                while (facade.playbackState.value.playing) yield()
            }
            assertFalse(facade.playbackState.value.playing)
        } finally {
            testScope.cancel()
        }
    }

    @Test fun `new message and stop immediately cancel blocked system playback`() = runBlocking {
        val adapter = Adapter()
        val facade = SpeechFacadeImpl(ConfigRepo(config(TtsEngineKind.SYSTEM)), Client(), adapter, this)
        facade.toggleMessage(ChatId("chat"), MessageId("one"), "one")
        withTimeout(1000) { adapter.entered.getOrPut("one") { CompletableDeferred() }.await() }
        val before = System.nanoTime()
        facade.toggleMessage(ChatId("chat"), MessageId("two"), "two")
        assertTrue((System.nanoTime() - before) / 1_000_000 < 500)
        withTimeout(1000) { adapter.entered.getOrPut("two") { CompletableDeferred() }.await() }
        assertEquals("two", facade.playbackState.value.messageId?.value?.let { if (it == "two") "two" else it })
        val stopBefore = System.nanoTime()
        facade.stop()
        assertTrue((System.nanoTime() - stopBefore) / 1_000_000 < 500)
        assertFalse(facade.playbackState.value.playing)
    }

    @Test fun `toggle same message and stopChat supersede current playback`() = runBlocking {
        val adapter = Adapter()
        val facade = SpeechFacadeImpl(ConfigRepo(config(TtsEngineKind.SYSTEM)), Client(), adapter, this)
        val chat = ChatId("chat")
        facade.toggleMessage(chat, MessageId("same"), "same")
        withTimeout(1000) { adapter.entered.getOrPut("same") { CompletableDeferred() }.await() }
        facade.toggleMessage(chat, MessageId("same"), "same")
        assertFalse(facade.playbackState.value.playing)
        facade.toggleMessage(chat, MessageId("next"), "next")
        withTimeout(1000) { adapter.entered.getOrPut("next") { CompletableDeferred() }.await() }
        facade.stopChat(chat)
        assertFalse(facade.playbackState.value.playing)
    }

    @Test fun `synthesis cancellation is not converted into a playback error`() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = Client().also { it.cancelNext = true }
        val facade = SpeechFacadeImpl(ConfigRepo(config(TtsEngineKind.OPENAI_COMPATIBLE)), client, Adapter(), testScope)
        try {
            facade.toggleMessage(ChatId("chat"), MessageId("cancel"), "cancel me")
            withTimeout(1000) { while (client.count == 0 || facade.playbackState.value.loading) yield() }
            assertEquals(1, client.count)
            assertNull(facade.playbackState.value.errorMessage)
            assertFalse(facade.playbackState.value.playing)
        } finally {
            testScope.cancel()
        }
    }

    @Test fun `openai compatible synthesis toggles loading then playing and system config remains usable`() = runBlocking {
        val adapter = Adapter()
        val client = Client()
        val repository = ConfigRepo(config(TtsEngineKind.OPENAI_COMPATIBLE))
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val facade = SpeechFacadeImpl(repository, client, adapter, testScope)
        try {
            facade.toggleMessage(ChatId("chat"), MessageId("api"), "say this")
            withTimeout(1000) { while (!facade.playbackState.value.playing) yield() }
            assertEquals(1, client.count)
            assertEquals(MessageId("api"), facade.playbackState.value.messageId)
            repository.config.value = config(TtsEngineKind.SYSTEM)
            facade.toggleMessage(ChatId("chat"), MessageId("system"), "system")
            withTimeout(1000) { adapter.entered.getOrPut("system") { CompletableDeferred() }.await() }
            assertEquals(1, client.count)
        } finally {
            testScope.cancel()
        }
    }
}
