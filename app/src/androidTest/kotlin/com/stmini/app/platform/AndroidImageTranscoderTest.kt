package com.stmini.app.platform

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher

class AndroidImageTranscoderTest {
    @Test fun large_image_is_downsampled_and_fake_payload_is_rejected() = runBlocking {
        val transcoder = AndroidImageTranscoder()
        val bitmap = Bitmap.createBitmap(2200, 1600, Bitmap.Config.ARGB_8888)
        val source = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val converted = transcoder.decodeAndEncodeJpeg(source, 1568, 5 * 1024 * 1024, listOf(90, 75, 55))
        assertNotNull(converted)
        assertTrue(converted!!.width <= 1568 && converted.height <= 1568)
        assertTrue(converted.copyBytes().size <= 5 * 1024 * 1024)
        assertTrue(transcoder.isValidFirstFrame(source))
        assertFalse(transcoder.isValidFirstFrame("not an image".toByteArray()))
        assertNull(transcoder.decodeAndEncodeJpeg("not an image".toByteArray(), 1568, 5 * 1024 * 1024, listOf(90, 75, 55)))
    }

    @Test fun first_frame_validation_runs_off_main_and_observes_cancellation() = runBlocking {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val source = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "image-decode-test") }.asCoroutineDispatcher()
        try {
            withContext(Dispatchers.Main) {
                val completed = withTimeout(5_000) { AndroidImageTranscoder(dispatcher).isValidFirstFrame(source) }
                assertTrue(completed)
            }
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val gatedExecutor = Executors.newSingleThreadExecutor { Thread(it, "gated-image-decode-test") }
            val gatedDispatcher = java.util.concurrent.Executor { command -> gatedExecutor.execute {
                entered.countDown()
                resume.await()
                command.run()
            } }.asCoroutineDispatcher()
            try {
                val observedCancellation = CompletableDeferred<Boolean>()
                val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        AndroidImageTranscoder(gatedDispatcher).isValidFirstFrame(source)
                        observedCancellation.complete(false)
                    } catch (_: CancellationException) { observedCancellation.complete(true) }
                }
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                cancelled.cancel()
                resume.countDown()
                assertTrue(withTimeout(5_000) { observedCancellation.await() })
                cancelled.join()
            } finally {
                resume.countDown()
                gatedExecutor.shutdownNow()
            }
        } finally { dispatcher.close() }
    }

    @Test fun quality_fallback_fits_the_requested_output_limit() = runBlocking {
        val bitmap = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        val random = java.util.Random(7)
        val row = IntArray(1200 * 900) { 0xff000000.toInt() or random.nextInt(0x1000000) }
        bitmap.setPixels(row, 0, 1200, 0, 0, 1200, 900)
        val source = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val transcoder = AndroidImageTranscoder()
        val quality55 = transcoder.decodeAndEncodeJpeg(source, 1568, 5 * 1024 * 1024, listOf(55))
        assertNotNull(quality55)
        val outputLimit = quality55!!.sizeBytes.toInt()
        val fallback = transcoder.decodeAndEncodeJpeg(source, 1568, outputLimit, listOf(90, 75, 55))
        assertNotNull(fallback)
        assertTrue(fallback!!.sizeBytes <= outputLimit)
        assertEquals("image/jpeg", fallback.mimeType)
    }

    @Test fun oversized_pixel_header_is_rejected_before_full_decode() = runBlocking {
        val png = ByteArray(33).apply {
            val header = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52)
            header.copyInto(this)
            java.nio.ByteBuffer.wrap(this, 16, 8).putInt(Int.MAX_VALUE).putInt(Int.MAX_VALUE)
        }
        assertNull(AndroidImageTranscoder().decodeAndEncodeJpeg(png, 1568, 5 * 1024 * 1024, listOf(90, 75, 55)))
    }
}
