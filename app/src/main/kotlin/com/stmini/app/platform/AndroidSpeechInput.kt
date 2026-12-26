package com.stmini.app.platform

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.SttAudioInput
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Android 语音输入：系统 SpeechRecognizer 听写 + AudioRecord 录制 WAV 供 Whisper 接口识别。
 * 60 秒上限；权限/识别器缺失时返回中文友好错误，不抛崩溃；取消与 release 释放全部资源。
 */
class AndroidSpeechInput(private val context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val gate = Mutex()
    private val released = AtomicBoolean(false)

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var activeRecorder: AudioRecord? = null
    @Volatile private var captureJob: Job? = null
    private val pcmBuffer = ByteArrayOutputStream()

    fun hasRecordPermission(): Boolean = try {
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) { false }

    private fun permissionError() = DomainResult.Err(
        DomainError.Validation("record_audio_permission_denied", "需要麦克风权限才能语音输入，请在系统设置中允许 STmini 录音权限")
    )

    suspend fun startSystemRecognition(language: String = "zh"): DomainResult<String> {
        if (released.get()) return err("语音输入已关闭")
        if (!hasRecordPermission()) return permissionError()
        val localeTag = when (language.lowercase().substringBefore('-')) {
            "zh" -> if (language.contains("HK", true) || language.contains("TW", true)) "zh-HK" else "zh-CN"
            "en" -> "en-US"
            "ja" -> "ja-JP"
            else -> language.ifBlank { "zh-CN" }
        }
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                if (released.get()) { cont.resume(err("语音输入已关闭")); return@suspendCancellableCoroutine }
                val available = try { SpeechRecognizer.isRecognitionAvailable(appContext) } catch (_: Exception) { false }
                if (!available) {
                    cont.resume(err("当前设备未安装系统语音识别服务，可在语音设置中改用 Whisper 兼容接口"))
                    return@suspendCancellableCoroutine
                }
                val sr = try { SpeechRecognizer.createSpeechRecognizer(appContext) } catch (e: Exception) {
                    cont.resume(err("系统语音识别初始化失败：${e.message ?: "不可用"}")); return@suspendCancellableCoroutine
                }
                recognizer = sr
                _isListening.value = true
                val finished = AtomicBoolean(false)
                val cleanup = {
                    _isListening.value = false
                    if (recognizer === sr) recognizer = null
                    try { sr.stopListening() } catch (_: Exception) { }
                    try { sr.cancel() } catch (_: Exception) { }
                    try { sr.destroy() } catch (_: Exception) { }
                }
                cont.invokeOnCancellation { cleanup() }
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    override fun onError(error: Int) {
                        if (!finished.compareAndSet(false, true)) return
                        cleanup()
                        if (cont.isActive) cont.resume(err("系统语音识别未成功（错误码 $error），请重试或改用 Whisper 接口"))
                    }
                    override fun onResults(results: Bundle?) {
                        if (!finished.compareAndSet(false, true)) return
                        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val best = list.firstOrNull { it.isNotBlank() }.orEmpty()
                        cleanup()
                        if (cont.isActive) {
                            if (best.isBlank()) cont.resume(err("没有听清内容，请靠近麦克风重试"))
                            else cont.resume(DomainResult.Ok(best))
                        }
                    }
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                }
                try { sr.startListening(intent) } catch (e: Exception) {
                    if (finished.compareAndSet(false, true)) {
                        cleanup()
                        if (cont.isActive) cont.resume(err("无法启动系统语音识别：${e.message ?: "未知错误"}"))
                    }
                }
            }
        }
    }

    suspend fun startWhisperRecording(maxDurationMs: Long = 60_000L): DomainResult<Unit> = gate.withLock {
        if (released.get()) return@withLock err("语音输入已关闭")
        if (!hasRecordPermission()) return@withLock permissionError()
        if (captureJob?.isActive == true) return@withLock err("正在录音中，请先点击结束")
        val capMs = maxDurationMs.coerceIn(2_000L, 60_000L)
        withContext(Dispatchers.IO) {
            try {
                val sampleRate = 16_000
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val bufferSize = maxOf(minBuf, 4096)
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize,
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    return@withContext err("麦克风初始化失败，请检查是否被其他应用占用")
                }
                synchronized(pcmBuffer) { pcmBuffer.reset() }
                activeRecorder = recorder
                _isListening.value = true
                recorder.startRecording()
                captureJob = scope.launch {
                    val tmp = ByteArray(bufferSize)
                    val maxPcmBytes = (sampleRate * 2L * (capMs / 1000L)).coerceAtMost(2 * 1024 * 1024L)
                    val start = System.currentTimeMillis()
                    try {
                        while (isActive && System.currentTimeMillis() - start < capMs) {
                            val n = recorder.read(tmp, 0, tmp.size)
                            if (n > 0) {
                                synchronized(pcmBuffer) {
                                    if (pcmBuffer.size() + n > maxPcmBytes) break
                                    pcmBuffer.write(tmp, 0, n)
                                }
                            } else if (n < 0) break
                            delay(5)
                        }
                    } catch (_: Exception) {
                        // Stopped concurrently
                    } finally {
                        _isListening.value = false
                        try { recorder.stop() } catch (_: Exception) { }
                        try { recorder.release() } catch (_: Exception) { }
                        if (activeRecorder === recorder) activeRecorder = null
                    }
                }
                DomainResult.Ok(Unit)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: SecurityException) { _isListening.value = false; permissionError() }
            catch (e: Exception) { _isListening.value = false; err("麦克风启动失败：${e.message ?: "不可用"}") }
        }
    }

    suspend fun stopWhisperRecording(): DomainResult<SttAudioInput> {
        val job = captureJob
        _isListening.value = false
        activeRecorder?.let { try { it.stop() } catch (_: Exception) { } }
        job?.join()
        captureJob = null
        val pcm = synchronized(pcmBuffer) { val b = pcmBuffer.toByteArray(); pcmBuffer.reset(); b }
        if (pcm.isEmpty()) return err("录音时间太短，未采集到声音")
        val wav = wrapWavPcm16(pcm, 16_000, 1)
        return DomainResult.Ok(SttAudioInput(wav, "recording.wav", "audio/wav"))
    }

    suspend fun cancelCurrent() {
        try { withContext(Dispatchers.Main) { recognizer?.cancel(); recognizer?.destroy() } } catch (_: Exception) { }
        recognizer = null
        _isListening.value = false
        activeRecorder?.let { try { it.stop() } catch (_: Exception) { } }
        captureJob?.cancel()
        captureJob?.join()
        captureJob = null
        activeRecorder = null
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        _isListening.value = false
        try { recognizer?.destroy() } catch (_: Exception) { }
        recognizer = null
        try { activeRecorder?.stop() } catch (_: Exception) { }
        try { activeRecorder?.release() } catch (_: Exception) { }
        activeRecorder = null
        captureJob?.cancel()
        captureJob = null
        scope.cancel()
    }

    companion object {
        fun wrapWavPcm16(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
            val byteRate = sampleRate * channels * 2
            val totalSize = 36 + pcm.size
            val out = ByteArray(44 + pcm.size)
            fun writeAscii(offset: Int, value: String) { value.forEachIndexed { i, c -> out[offset + i] = c.code.toByte() } }
            fun writeInt(offset: Int, v: Int) {
                out[offset] = (v and 0xFF).toByte()
                out[offset + 1] = ((v shr 8) and 0xFF).toByte()
                out[offset + 2] = ((v shr 16) and 0xFF).toByte()
                out[offset + 3] = ((v shr 24) and 0xFF).toByte()
            }
            fun writeShort(offset: Int, v: Int) {
                out[offset] = (v and 0xFF).toByte()
                out[offset + 1] = ((v shr 8) and 0xFF).toByte()
            }
            writeAscii(0, "RIFF"); writeInt(4, totalSize); writeAscii(8, "WAVE")
            writeAscii(12, "fmt "); writeInt(16, 16); writeShort(20, 1)
            writeShort(22, channels); writeInt(24, sampleRate); writeInt(28, byteRate)
            writeShort(32, channels * 2); writeShort(34, 16)
            writeAscii(36, "data"); writeInt(40, pcm.size)
            System.arraycopy(pcm, 0, out, 44, pcm.size)
            return out
        }
    }

    private fun err(message: String): DomainResult.Err = DomainResult.Err(DomainError.Validation("stt_input_error", message))
}
