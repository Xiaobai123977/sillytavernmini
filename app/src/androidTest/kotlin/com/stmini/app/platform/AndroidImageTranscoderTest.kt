package com.stmini.app.platform

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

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

    @Test fun oversized_pixel_header_is_rejected_before_full_decode() = runBlocking {
        val png = ByteArray(33).apply {
            val header = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52)
            header.copyInto(this)
            java.nio.ByteBuffer.wrap(this, 16, 8).putInt(Int.MAX_VALUE).putInt(Int.MAX_VALUE)
        }
        assertNull(AndroidImageTranscoder().decodeAndEncodeJpeg(png, 1568, 5 * 1024 * 1024, listOf(90, 75, 55)))
    }
}
