package com.stmini.app.platform

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import com.stmini.core.model.ImagePlatformTranscoder
import com.stmini.core.model.SafeImageAttachment
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AndroidImageTranscoder(private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : ImagePlatformTranscoder {
    override suspend fun isValidFirstFrame(sourceBytes: ByteArray): Boolean = withContext(ioDispatcher) {
        var bitmap: Bitmap? = null
        try {
            bitmap = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size)
            bitmap != null && bitmap.width > 0 && bitmap.height > 0
        } catch (e: CancellationException) { throw e
        } catch (e: Error) { throw e
        } catch (_: Exception) { false
        } finally { bitmap?.let { if (!it.isRecycled) it.recycle() } }
    }

    override suspend fun decodeAndEncodeJpeg(sourceBytes: ByteArray, maxEdge: Int, maxOutputBytes: Int, qualities: List<Int>): SafeImageAttachment? = withContext(ioDispatcher) {
        if (sourceBytes.isEmpty() || maxEdge <= 0 || maxOutputBytes <= 0 || qualities.isEmpty()) return@withContext null
        var bitmap: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0 || width.toLong() * height.toLong() > MAX_PIXELS) return@withContext null
            if (Build.VERSION.SDK_INT >= 28) {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(sourceBytes))
                bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val sourceWidth = info.size.width
                    val sourceHeight = info.size.height
                    if (sourceWidth <= 0 || sourceHeight <= 0 || sourceWidth.toLong() * sourceHeight.toLong() > MAX_PIXELS) throw IllegalArgumentException("Image dimensions exceed safe limits")
                    val ratio = minOf(1.0, maxEdge.toDouble() / maxOf(sourceWidth, sourceHeight))
                    decoder.setTargetSize((sourceWidth * ratio).toInt().coerceAtLeast(1), (sourceHeight * ratio).toInt().coerceAtLeast(1))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } else {
                val sample = sampleSize(width, height, maxEdge)
                bitmap = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            }
            val decoded = bitmap ?: return@withContext null
            val edge = maxOf(decoded.width, decoded.height)
            if (edge <= 0) return@withContext null
            val output = if (edge > maxEdge) {
                val factor = maxEdge.toDouble() / edge
                Bitmap.createScaledBitmap(decoded, (decoded.width * factor).toInt().coerceAtLeast(1), (decoded.height * factor).toInt().coerceAtLeast(1), true).also { if (it !== decoded) scaled = it }
            } else decoded
            if (output.width > maxEdge || output.height > maxEdge) return@withContext null
            for (quality in qualities) {
                val bytes = ByteArrayOutputStream().use { stream ->
                    if (!output.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(0, 100), stream)) return@use null
                    stream.toByteArray()
                } ?: continue
                if (bytes.size <= maxOutputBytes) return@withContext SafeImageAttachment(bytes, "image/jpeg", output.width, output.height, true)
            }
            null
        } catch (e: CancellationException) { throw e
        } catch (e: Error) { throw e
        } catch (_: Exception) { null
        } finally {
            val scaledBitmap = scaled
            if (scaledBitmap != null && scaledBitmap !== bitmap && !scaledBitmap.isRecycled) scaledBitmap.recycle()
            bitmap?.let { decodedBitmap -> if (!decodedBitmap.isRecycled) decodedBitmap.recycle() }
        }
    }

    private fun sampleSize(width: Int, height: Int, edge: Int): Int {
        var sample = 1
        while (maxOf(width.toLong() / (sample.toLong() * 2L), height.toLong() / (sample.toLong() * 2L)) > edge.toLong()) {
            if (sample > (1 shl 29)) break
            sample *= 2
        }
        return sample

    }

    companion object { private const val MAX_PIXELS = 100_000_000L }
}
