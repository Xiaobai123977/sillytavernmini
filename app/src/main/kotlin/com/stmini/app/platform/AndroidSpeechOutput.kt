package com.stmini.app.platform

import android.content.Context
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.stmini.core.model.SpeechAudioPayload
import com.stmini.core.model.SpeechOutputAdapter
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class SpeechInitLifecycle<T> {
    val gate = Any()
    var released = false
        private set
    var engine: T? = null
        private set
    var ready: Boolean? = null
        private set
    private val waiters = mutableListOf<kotlinx.coroutines.CancellableContinuation<T>>()

    fun register(waiter: kotlinx.coroutines.CancellableContinuation<T>): Boolean = synchronized(gate) {
        if (released) false else { waiters += waiter; true }
    }

    fun remove(waiter: kotlinx.coroutines.CancellableContinuation<T>) = synchronized(gate) { waiters.remove(waiter) }

    fun setEngine(value: T?) = synchronized(gate) { engine = value }

    fun setReady(value: Boolean?) = synchronized(gate) { ready = value }

    fun complete(created: T, succeeded: Boolean): Boolean = synchronized(gate) {
        if (released) false else {
            engine = created
            ready = succeeded
            val pending = waiters.toList()
            waiters.clear()
            pending.forEach { waiter ->
                if (waiter.isActive) {
                    if (succeeded) waiter.resume(created)
                    else waiter.resumeWithException(IllegalStateException("System speech engine unavailable"))
                }
            }
            true
        }
    }

    fun release(): List<kotlinx.coroutines.CancellableContinuation<T>> = synchronized(gate) {
        if (released) emptyList() else {
            released = true
            waiters.toList().also { waiters.clear() }
        }
    }
}

class AndroidSpeechOutput(context: Context) : SpeechOutputAdapter {
    private val appContext = context.applicationContext
    private val lifecycle = SpeechInitLifecycle<TextToSpeech>()
    private val gate = lifecycle.gate
    private var tts: TextToSpeech?
        get() = lifecycle.engine
        set(value) { lifecycle.setEngine(value) }
    private var ttsReady: Boolean?
        get() = lifecycle.ready
        set(value) { lifecycle.setReady(value) }
    private val released: Boolean get() = lifecycle.released
    private var player: MediaPlayer? = null
    private var activePlayback: kotlinx.coroutines.CancellableContinuation<Unit>? = null
    private val tempFiles = mutableSetOf<File>()

    private suspend fun engine(): TextToSpeech = suspendCancellableCoroutine { continuation ->
        synchronized(gate) {
            if (released) {
                continuation.cancel(CancellationException("Speech output released"))
                return@synchronized
            }
            ttsReady?.let { ready ->
                if (ready) tts?.let(continuation::resume)
                    ?: continuation.resumeWithException(IllegalStateException("System speech engine unavailable"))
                else continuation.resumeWithException(IllegalStateException("System speech engine unavailable"))
                return@synchronized
            }
            lifecycle.register(continuation)
            continuation.invokeOnCancellation { lifecycle.remove(continuation) }
            if (tts == null) {
                lateinit var createdTts: TextToSpeech
                createdTts = TextToSpeech(appContext) { status ->
                    val ok = status == TextToSpeech.SUCCESS
                    val wasReleased = !lifecycle.complete(createdTts, ok)
                    if (wasReleased) try { createdTts.shutdown() } catch (_: Exception) { }
                }
                tts = createdTts
            }
        }
    }

    override suspend fun stop() {
        synchronized(gate) { try { tts?.stop() } catch (_: Exception) { }; try { player?.stop() } catch (_: Exception) { } }
    }

    override suspend fun speakSystem(text: String, voice: String, speed: Double) {
        val engine = engine()
        suspendCancellableCoroutine<Unit> { continuation ->
            val utteranceId = UUID.randomUUID().toString()
            engine.setSpeechRate(speed.toFloat().coerceIn(0.25f, 4.0f))
            if (voice.isNotBlank()) engine.voices?.firstOrNull { it.name == voice }?.let { engine.voice = it }
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) { if (id == utteranceId && continuation.isActive) continuation.resume(Unit) }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { fail(id) }
                override fun onError(id: String?, errorCode: Int) { fail(id, IllegalStateException("System speech failed (TTS error $errorCode)")) }
                override fun onStop(id: String?, interrupted: Boolean) { fail(id, CancellationException("Speech stopped")) }
                private fun fail(id: String?, cause: Throwable = IllegalStateException("System speech failed")) { if (id == utteranceId && continuation.isActive) continuation.resumeWithException(cause) }
            })
            continuation.invokeOnCancellation { synchronized(gate) { try { engine.stop() } catch (_: Exception) { } } }
            val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), utteranceId)
            if (result == TextToSpeech.ERROR && continuation.isActive) continuation.resumeWithException(IllegalStateException("System speech failed"))
        }
    }

    override suspend fun playAudioBytes(audio: SpeechAudioPayload) = withContext(Dispatchers.IO) {
        val ext = audio.format.lowercase().filter { it.isLetterOrDigit() }.take(8).ifBlank { "mp3" }
        val directory = File(appContext.cacheDir, "speech_tmp")
        if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("Speech cache unavailable")
        val file = File(directory, "${UUID.randomUUID()}.$ext")
        var local: MediaPlayer? = null
        try {
            file.writeBytes(audio.copyBytes())
            synchronized(gate) { tempFiles += file }
            local = MediaPlayer()
            val activePlayer = requireNotNull(local)
            suspendCancellableCoroutine<Unit> { continuation ->
                synchronized(gate) { player = activePlayer; activePlayback = continuation }
                activePlayer.setOnCompletionListener { if (continuation.isActive) continuation.resume(Unit) }
                activePlayer.setOnErrorListener { _, what, extra -> if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Audio playback failed ($what/$extra)")); true }
                activePlayer.setDataSource(file.absolutePath)
                activePlayer.prepare()
                activePlayer.start()
                continuation.invokeOnCancellation { try { activePlayer.stop() } catch (_: Exception) { } }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Error) { throw e }
        finally {
            try { local?.stop() } catch (_: Exception) { }
            try { local?.release() } catch (_: Exception) { }
            synchronized(gate) { if (player === local) player = null; activePlayback = null; tempFiles.remove(file) }
            file.delete()
        }
    }

    override fun release() {
        val cancellation = CancellationException("Speech output released")
        synchronized(gate) {
            if (released) return
            val waiters = lifecycle.release()
            waiters.forEach { if (it.isActive) it.cancel(cancellation) }
            try { player?.stop() } catch (_: Exception) { }
            try { player?.release() } catch (_: Exception) { }
            activePlayback?.let { if (it.isActive) it.cancel(CancellationException("Speech output released")) }
            activePlayback = null
            player = null
            try { tts?.shutdown() } catch (_: Exception) { }
            tts = null
            ttsReady = null
            tempFiles.toList().forEach { it.delete() }
            tempFiles.clear()
        }
    }
}
