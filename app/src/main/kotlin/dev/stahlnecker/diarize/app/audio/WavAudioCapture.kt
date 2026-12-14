package dev.stahlnecker.diarize.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import dev.stahlnecker.diarize.core.model.SyncPointDto
import dev.stahlnecker.diarize.core.ports.ArchiveStore
import dev.stahlnecker.diarize.core.ports.AudioCapturePort
import dev.stahlnecker.diarize.core.ports.CaptureException
import dev.stahlnecker.diarize.core.ports.CaptureStartResult
import dev.stahlnecker.diarize.core.ports.CaptureStopResult
import dev.stahlnecker.diarize.core.ports.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 16 kHz mono 16-bit PCM WAV recorder using Android AudioRecord (AD-4).
 * Writes incrementally with periodic WAV header flushes, 10 Hz perceptual levels,
 * and 30 s wall-clock SyncPoints.
 */
class WavAudioCapture(
    private val context: Context,
    private val store: ArchiveStore,
    private val clock: Clock,
    private val onActiveChanged: (Boolean) -> Unit = {},
    private val onPcmChunk: (recordingId: String, samples: FloatArray) -> Unit = { _, _ -> },
) : AudioCapturePort {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var currentRecordingId: String? = null
    private var captureJob: Job? = null
    private val stopping = AtomicBoolean(false)
    private val totalSamples = AtomicLong(0L)
    private var currentFile: File? = null

    override fun activeRecordingId(): String? = currentRecordingId

    @SuppressLint("MissingPermission")
    override suspend fun startCapture(
        recordingId: String,
        micDeviceUID: String?,
        onLevel: (Double) -> Unit,
        onSyncPoint: (SyncPointDto) -> Unit,
    ): CaptureStartResult {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            throw CaptureException(
                hint = "Grant Microphone permission in the Diarize Companion app before recording.",
                message = "RECORD_AUDIO permission not granted.",
            )
        }

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            throw CaptureException(hint = "Device audio hardware rejected 16 kHz mono PCM.", message = "Invalid AudioRecord buffer size.")
        }
        val bufBytes = (minBuf * 2).coerceAtLeast(SAMPLE_RATE / 5 * 2) // >= 200 ms

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufBytes,
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw CaptureException(hint = "AudioRecord failed to initialize. Check if another app holds the mic.", message = "AudioRecord not initialized.")
        }

        // Route to specific USB/Bluetooth mic if requested
        if (micDeviceUID != null && micDeviceUID.startsWith("android-audio-")) {
            val targetId = micDeviceUID.removePrefix("android-audio-").toIntOrNull()
            if (targetId != null) {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val dev = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull { it.id == targetId }
                if (dev != null) recorder.preferredDevice = dev
            }
        }

        val wavFile = store.audioFileFor(recordingId)
        wavFile.parentFile?.mkdirs()
        currentFile = wavFile
        currentRecordingId = recordingId
        stopping.set(false)
        totalSamples.set(0L)
        onActiveChanged(true)

        val firstSampleMs = CompletableDeferred<Long>()

        try {
            recorder.startRecording()
        } catch (t: Throwable) {
            recorder.release()
            currentRecordingId = null
            onActiveChanged(false)
            throw CaptureException(hint = "Android blocked microphone capture: ${t.message}", message = t.message ?: "startRecording failed")
        }

        captureJob = scope.launch {
            val raf = RandomAccessFile(wavFile, "rw")
            try {
                raf.setLength(0L)
                writeWavHeader(raf, 0L)
                val shortBuf = ShortArray(SAMPLE_RATE / 10) // 100 ms chunks -> ~10 Hz levels
                val byteBuf = ByteArray(shortBuf.size * 2)
                var lastSyncSec = 0.0
                var lastHeaderFlushMs = clock.nowMs()
                var smoothedLevel = 0.0

                while (isActive && !stopping.get()) {
                    val read = recorder.read(shortBuf, 0, shortBuf.size)
                    if (read > 0) {
                        val now = clock.nowMs()
                        val samplesSoFar = totalSamples.addAndGet(read.toLong())
                        if (!firstSampleMs.isCompleted) {
                            val startMs = now - (read * 1000L / SAMPLE_RATE)
                            firstSampleMs.complete(startMs)
                        }
                        // Little-endian PCM16 write + normalized FloatArray for live VAD
                        val bb = ByteBuffer.wrap(byteBuf).order(ByteOrder.LITTLE_ENDIAN)
                        val floatChunk = FloatArray(read)
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val s = shortBuf[i]
                            bb.putShort(s)
                            val norm = s / 32768.0f
                            floatChunk[i] = norm
                            sumSq += (norm * norm).toDouble()
                        }
                        raf.write(byteBuf, 0, read * 2)
                        onPcmChunk(recordingId, floatChunk)

                        // Perceptual smoothed mic level (0..1)
                        val rms = sqrt(sumSq / read)
                        val db = if (rms > 1e-6) (20.0 * ln(rms) / ln(10.0)) else -60.0
                        val pct = ((db + 55.0) / 55.0).coerceIn(0.0, 1.0)
                        smoothedLevel = smoothedLevel * 0.45 + pct * 0.55
                        onLevel(smoothedLevel)

                        val audioSec = samplesSoFar.toDouble() / SAMPLE_RATE
                        if (audioSec - lastSyncSec >= 30.0) {
                            lastSyncSec = audioSec
                            onSyncPoint(SyncPointDto(wallMs = now, audioSec = audioSec))
                        }
                        if (now - lastHeaderFlushMs >= 5000L) {
                            lastHeaderFlushMs = now
                            flushWavSize(raf, samplesSoFar * 2L)
                        }
                    }
                }
            } finally {
                val dataBytes = totalSamples.get() * 2L
                runCatching { flushWavSize(raf, dataBytes) }
                runCatching { raf.close() }
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }

        val startedAtMs = withTimeoutOrNull(2000L) { firstSampleMs.await() } ?: clock.nowMs()
        return CaptureStartResult(audioStartedAtMs = startedAtMs, audioFile = wavFile)
    }

    override suspend fun stopCapture(recordingId: String): CaptureStopResult {
        stopping.set(true)
        captureJob?.join()
        captureJob = null
        currentRecordingId = null
        onActiveChanged(false)
        val samples = totalSamples.get()
        val durationSec = samples.toDouble() / SAMPLE_RATE
        return CaptureStopResult(
            durationSec = durationSec,
            sampleCount = samples,
            finalSyncPoint = SyncPointDto(wallMs = clock.nowMs(), audioSec = durationSec),
        )
    }

    override suspend fun repairOrphanWav(recordingId: String): Double {
        val file = store.audioFileFor(recordingId)
        if (!file.exists() || file.length() <= 44L) return 0.0
        val dataBytes = (file.length() - 44L).coerceAtLeast(0L)
        RandomAccessFile(file, "rw").use { raf ->
            flushWavSize(raf, dataBytes)
        }
        return (dataBytes / 2.0) / SAMPLE_RATE
    }

    private fun flushWavSize(raf: RandomAccessFile, dataBytes: Long) {
        val pos = raf.filePointer
        writeWavHeader(raf, dataBytes)
        raf.seek(pos)
    }

    private fun writeWavHeader(raf: RandomAccessFile, dataBytes: Long) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        val riffSize = (36L + dataBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val dataSize = dataBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(riffSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM fmt chunk size
        header.putShort(1) // AudioFormat = 1 (PCM)
        header.putShort(1) // NumChannels = 1 (mono)
        header.putInt(SAMPLE_RATE)
        header.putInt(SAMPLE_RATE * 2) // ByteRate
        header.putShort(2) // BlockAlign
        header.putShort(16) // BitsPerSample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        raf.seek(0L)
        raf.write(header.array())
    }

    companion object {
        const val SAMPLE_RATE = 16_000
    }
}
