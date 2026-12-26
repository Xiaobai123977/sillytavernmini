package com.stmini.app.platform

import android.media.AudioManager
import android.media.ToneGenerator
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight completion chime backed by Android [ToneGenerator].
 * Safe on headless/JVM unit tests, muted devices and audio hardware failures;
 * release idempotently and never throw.
 */
class CompletionChimePlayer(
    private val toneFactory: () -> ToneGenerator? = {
        ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
    },
) {
    private val released = AtomicBoolean(false)
    private val generatorRef = AtomicReference<ToneGenerator?>(null)
    @Volatile var playCount: Int = 0
        private set

    fun playCompletionChime() {
        if (released.get()) return
        try {
            val tone = generatorRef.get() ?: toneFactory()?.also { created ->
                if (!generatorRef.compareAndSet(null, created)) {
                    runCatching { created.release() }
                }
            } ?: return
            tone.startTone(ToneGenerator.TONE_PROP_ACK, CHIME_DURATION_MS)
            playCount += 1
        } catch (_: Throwable) {
            // Headless JVM tests, missing audio service or muted hardware must never crash chat.
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val existing = generatorRef.getAndSet(null) ?: return
        runCatching { existing.stopTone() }
        runCatching { existing.release() }
    }

    companion object {
        const val CHIME_DURATION_MS: Int = 160
    }
}
