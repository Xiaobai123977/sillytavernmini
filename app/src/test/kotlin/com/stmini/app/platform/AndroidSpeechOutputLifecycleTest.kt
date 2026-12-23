package com.stmini.app.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AndroidSpeechOutputLifecycleTest {
    @Test
    fun `release cancels initialization waiters and rejects a late callback`() = runBlocking {
        val lifecycle = SpeechInitLifecycle<String>()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine { continuation -> assertTrue(lifecycle.register(continuation)) }
        }

        val waiters = lifecycle.release()
        assertEquals(1, waiters.size)
        waiters.forEach { it.cancel(CancellationException("Speech output released")) }
        val failure = runCatching { waiting.await() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(lifecycle.complete("late-engine", succeeded = true))
        assertTrue(lifecycle.released)
        assertNull(lifecycle.engine)
    }
}
