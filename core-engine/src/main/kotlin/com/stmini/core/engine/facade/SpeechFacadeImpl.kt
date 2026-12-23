package com.stmini.core.engine.facade

import com.stmini.core.model.ChatId
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.MessageId
import com.stmini.core.model.SecretUpdate
import com.stmini.core.model.SpeechAudioPayload
import com.stmini.core.model.SpeechClient
import com.stmini.core.model.SpeechConfig
import com.stmini.core.model.SpeechConfigRepository
import com.stmini.core.model.SpeechFacade
import com.stmini.core.model.SpeechOutputAdapter
import com.stmini.core.model.SpeechPlaybackState
import com.stmini.core.model.TtsEngineKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

class SpeechFacadeImpl(
    private val configRepository: SpeechConfigRepository,
    private val speechClient: SpeechClient,
    private val outputAdapter: SpeechOutputAdapter,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : SpeechFacade {
    override val config: StateFlow<SpeechConfig> = configRepository.config
    private val generation = AtomicLong(0)
    private val gate = Any()
    private var activeJob: Job? = null
    private var activeChatId: ChatId? = null
    private val _playbackState = MutableStateFlow(SpeechPlaybackState(null, false, false, null))
    override val playbackState: StateFlow<SpeechPlaybackState> = _playbackState.asStateFlow()

    override suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig> = configRepository.saveConfig(config, secretUpdate)
    override suspend fun clearEndpoint(): DomainResult<SpeechConfig> = configRepository.clearEndpoint()

    override suspend fun preview(text: String): DomainResult<Unit> {
        val myGen = supersede(null) ?: return DomainResult.Ok(Unit)
        launchPlayback(myGen, null, text)
        return DomainResult.Ok(Unit)
    }

    override suspend fun toggleMessage(chatId: ChatId, messageId: MessageId, text: String): DomainResult<Unit> {
        val wasSame = synchronized(gate) { activeChatId == chatId && _playbackState.value.messageId == messageId && (_playbackState.value.loading || _playbackState.value.playing) }
        val myGen = supersede(chatId) ?: return DomainResult.Ok(Unit)
        if (wasSame) return DomainResult.Ok(Unit)
        launchPlayback(myGen, messageId, text)
        return DomainResult.Ok(Unit)
    }

    override suspend fun stop(): DomainResult<Unit> {
        supersede(null)
        return DomainResult.Ok(Unit)
    }

    override fun stopChat(chatId: ChatId) {
        supersede(null, onlyIfChatId = chatId)
    }

    private fun supersede(nextChatId: ChatId?, onlyIfChatId: ChatId? = null): Long? {
        var old: Job? = null
        val next: Long
        synchronized(gate) {
            if (onlyIfChatId != null && activeChatId != onlyIfChatId) return null
            next = generation.incrementAndGet()
            old = activeJob
            activeJob = null
            activeChatId = nextChatId
            _playbackState.value = SpeechPlaybackState(null, false, false, null)
        }
        old?.cancel()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                outputAdapter.stop()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Error) {
                throw failure
            } catch (_: Exception) {
                // A device stop failure must not keep the new generation from starting.
            }
        }
        return next
    }

    private fun launchPlayback(myGen: Long, messageId: MessageId?, text: String) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val currentConfig = config.value
                if (currentConfig.engine == TtsEngineKind.SYSTEM) {
                    if (isCurrent(myGen)) setState(myGen, SpeechPlaybackState(messageId, false, true, null))
                    outputAdapter.speakSystem(text, currentConfig.voice, currentConfig.speed)
                } else {
                    if (isCurrent(myGen)) setState(myGen, SpeechPlaybackState(messageId, true, false, null))
                    when (val result = speechClient.synthesize(currentConfig, text)) {
                        is DomainResult.Err -> {
                            if (isCurrent(myGen)) setState(myGen, SpeechPlaybackState(messageId, false, false, result.error.message))
                            return@launch
                        }
                        is DomainResult.Ok -> {
                            if (!isCurrent(myGen)) return@launch
                            setState(myGen, SpeechPlaybackState(messageId, false, true, null))
                            outputAdapter.playAudioBytes(result.value)
                        }
                    }
                }
                if (isCurrent(myGen)) setState(myGen, SpeechPlaybackState(null, false, false, null))
            } catch (cancelled: CancellationException) {
                if (isCurrent(myGen)) setState(myGen, SpeechPlaybackState(null, false, false, null))
                throw cancelled
            } catch (failure: Error) {
                throw failure
            } catch (failure: Exception) {
                if (isCurrent(myGen)) setState(myGen, SpeechPlaybackState(messageId, false, false, failure.message ?: "Speech playback failed"))
            } finally {
                synchronized(gate) { if (generation.get() == myGen) activeJob = null }
            }
        }
        synchronized(gate) {
            if (generation.get() == myGen) {
                activeJob = job
                job.start()
            } else job.cancel()
        }
    }

    private fun isCurrent(myGen: Long): Boolean = generation.get() == myGen
    private fun setState(myGen: Long, state: SpeechPlaybackState) {
        synchronized(gate) { if (generation.get() == myGen) _playbackState.value = state }
    }
}
