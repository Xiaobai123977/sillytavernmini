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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val stopMutex = Mutex()
    private var activeJob: Job? = null
    private var activeChatId: ChatId? = null
    private var stopJob: Job? = null
    private val _playbackState = MutableStateFlow(SpeechPlaybackState(null, false, false, null))
    override val playbackState: StateFlow<SpeechPlaybackState> = _playbackState.asStateFlow()

    override suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig> = configRepository.saveConfig(config, secretUpdate)
    override suspend fun clearEndpoint(): DomainResult<SpeechConfig> = configRepository.clearEndpoint()

    override suspend fun preview(text: String): DomainResult<Unit> {
        val transition = supersede(null) ?: return DomainResult.Ok(Unit)
        launchPlayback(transition.generation, null, text, transition.stopJob)
        return DomainResult.Ok(Unit)
    }

    override suspend fun toggleMessage(chatId: ChatId, messageId: MessageId, text: String): DomainResult<Unit> {
        val wasSame = synchronized(gate) { activeChatId == chatId && _playbackState.value.messageId == messageId && (_playbackState.value.loading || _playbackState.value.playing) }
        val transition = supersede(chatId) ?: return DomainResult.Ok(Unit)
        if (wasSame) return DomainResult.Ok(Unit)
        launchPlayback(transition.generation, messageId, text, transition.stopJob)
        return DomainResult.Ok(Unit)
    }

    override suspend fun stop(): DomainResult<Unit> {
        supersede(null)
        return DomainResult.Ok(Unit)
    }

    override fun stopChat(chatId: ChatId) {
        supersede(null, onlyIfChatId = chatId)
    }

    private data class SupersedeResult(val generation: Long, val stopJob: Job?)

    private fun supersede(nextChatId: ChatId?, onlyIfChatId: ChatId? = null): SupersedeResult? {
        var old: Job? = null
        var result: SupersedeResult? = null
        synchronized(gate) {
            if (onlyIfChatId != null && activeChatId != onlyIfChatId) return null
            val next = generation.incrementAndGet()
            old = activeJob
            activeJob = null
            activeChatId = nextChatId
            _playbackState.value = SpeechPlaybackState(null, false, false, null)
            val previousStop = stopJob
            val nextStop = scope.launch {
                previousStop?.join()
                stopMutex.withLock {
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
            }
            stopJob = nextStop
            result = SupersedeResult(next, nextStop)
        }
        old?.cancel()
        return result
    }

    private fun launchPlayback(myGen: Long, messageId: MessageId?, text: String, previousStopJob: Job?) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val currentConfig = config.value
                if (currentConfig.engine == TtsEngineKind.SYSTEM) {
                    if (!awaitPreviousStop(myGen, previousStopJob)) return@launch
                    setState(myGen, SpeechPlaybackState(messageId, false, true, null))
                    outputAdapter.speakSystem(text, currentConfig.voice, currentConfig.speed)
                } else {
                    if (isCurrent(myGen)) setState(myGen, SpeechPlaybackState(messageId, true, false, null))
                    when (val result = speechClient.synthesize(currentConfig, text)) {
                        is DomainResult.Err -> {
                            if (isCurrent(myGen)) setState(myGen, SpeechPlaybackState(messageId, false, false, result.error.message))
                            return@launch
                        }
                        is DomainResult.Ok -> {
                            if (!awaitPreviousStop(myGen, previousStopJob)) return@launch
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

    private suspend fun awaitPreviousStop(myGen: Long, previousStopJob: Job?): Boolean {
        previousStopJob?.join()
        return isCurrent(myGen)
    }

    private fun isCurrent(myGen: Long): Boolean = generation.get() == myGen
    private fun setState(myGen: Long, state: SpeechPlaybackState) {
        synchronized(gate) { if (generation.get() == myGen) _playbackState.value = state }
    }
}
