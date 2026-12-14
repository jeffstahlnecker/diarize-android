package dev.stahlnecker.diarize.app.ml

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import dev.stahlnecker.diarize.app.models.ModelManager
import dev.stahlnecker.diarize.core.model.StoredSegment
import dev.stahlnecker.diarize.core.model.StoredSpeaker
import dev.stahlnecker.diarize.core.ports.ArchiveStore
import dev.stahlnecker.diarize.core.ports.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * Near-realtime live transcription + live speaker-matching pipeline (~3-6s latency):
 * AudioRecord 16 kHz PCM -> Silero VAD utterance cuts -> 3D-Speaker embedding cosine match
 * against persistent SQLite speakers -> Whisper Base DE/EN transcription -> immediate callback.
 */
class LiveTranscriptionPipeline(
    private val models: ModelManager,
    private val store: ArchiveStore,
    private val clock: Clock,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val workerDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val random = SecureRandom()

    private var channel: Channel<FloatArray>? = null
    private var workerJob: Job? = null
    @Volatile
    private var activeRecordingId: String? = null
    private val segmentSeq = AtomicInteger(0)

    fun start(
        recordingId: String,
        language: String,
        onSegment: (StoredSegment) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (!models.isLiveReady()) return
        stop()
        val paths = models.paths()
        val ch = Channel<FloatArray>(capacity = 256)
        channel = ch
        activeRecordingId = recordingId
        segmentSeq.set(0)

        workerJob = scope.launch {
            var vad: Vad? = null
            var extractor: SpeakerEmbeddingExtractor? = null
            var recognizer: OfflineRecognizer? = null
            try {
                val numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                vad = Vad(
                    assetManager = null,
                    config = VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = paths.sileroVad.absolutePath,
                            threshold = 0.45f,
                            minSilenceDuration = 0.55f,
                            minSpeechDuration = 0.35f,
                            windowSize = 512,
                            maxSpeechDuration = 12.0f,
                        ),
                        sampleRate = SAMPLE_RATE,
                        numThreads = 1,
                        provider = "cpu",
                    ),
                )
                extractor = SpeakerEmbeddingExtractor(
                    assetManager = null,
                    config = SpeakerEmbeddingExtractorConfig(
                        model = paths.embeddingModel.absolutePath,
                        numThreads = 2,
                        provider = "cpu",
                    ),
                )
                val whisperLang = when (language) {
                    "de", "en" -> language
                    else -> ""
                }
                recognizer = OfflineRecognizer(
                    assetManager = null,
                    config = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            whisper = OfflineWhisperModelConfig(
                                encoder = paths.whisperEncoder.absolutePath,
                                decoder = paths.whisperDecoder.absolutePath,
                                language = whisperLang,
                                task = "transcribe",
                            ),
                            tokens = paths.whisperTokens.absolutePath,
                            numThreads = numThreads,
                            provider = "cpu",
                        ),
                        decodingMethod = "greedy_search",
                    ),
                )

                val windowBuf = FloatArray(512)
                var windowFill = 0

                for (chunk in ch) {
                    var offset = 0
                    while (offset < chunk.size) {
                        val take = minOf(512 - windowFill, chunk.size - offset)
                        System.arraycopy(chunk, offset, windowBuf, windowFill, take)
                        windowFill += take
                        offset += take
                        if (windowFill == 512) {
                            vad.acceptWaveform(windowBuf)
                            windowFill = 0
                            drainVad(vad, extractor, recognizer, recordingId, onSegment)
                        }
                    }
                }
                // Flush trailing speech on stop
                vad.flush()
                drainVad(vad, extractor, recognizer, recordingId, onSegment)
            } catch (t: Throwable) {
                onError("Live transcription stopped: ${t.message}")
            } finally {
                runCatching { vad?.release() }
                runCatching { extractor?.release() }
                runCatching { recognizer?.release() }
            }
        }
    }

    fun offerSamples(recordingId: String, samples: FloatArray) {
        if (activeRecordingId != recordingId) return
        channel?.trySend(samples)
    }

    fun stop() {
        activeRecordingId = null
        channel?.close()
        channel = null
    }

    private fun drainVad(
        vad: Vad,
        extractor: SpeakerEmbeddingExtractor,
        recognizer: OfflineRecognizer,
        recordingId: String,
        onSegment: (StoredSegment) -> Unit,
    ) {
        while (!vad.empty()) {
            val seg = vad.front()
            vad.pop()
            val samples = seg.samples
            if (samples.size < SAMPLE_RATE / 3) continue // skip tiny <330ms pops

            val startSec = seg.start.toDouble() / SAMPLE_RATE
            val endSec = startSec + (samples.size.toDouble() / SAMPLE_RATE)

            // 1. Transcribe utterance
            val recStream = recognizer.createStream()
            val text = try {
                recStream.acceptWaveform(samples, SAMPLE_RATE)
                recognizer.decode(recStream)
                recognizer.getResult(recStream).text.trim()
            } finally {
                recStream.release()
            }
            if (text.isEmpty() || isBlankHallucination(text)) continue

            // 2. Match or create speaker via voice embedding against live SQLite library
            val spkStream = extractor.createStream()
            val emb = try {
                spkStream.acceptWaveform(samples, SAMPLE_RATE)
                spkStream.inputFinished()
                if (extractor.isReady(spkStream)) extractor.compute(spkStream) else null
            } finally {
                spkStream.release()
            }
            val speakerId = resolveSpeaker(emb)

            val stored = StoredSegment(
                id = segmentSeq.incrementAndGet(),
                recordingId = recordingId,
                start = startSec,
                end = endSec,
                speakerId = speakerId,
                text = text,
                confidence = null,
            )
            store.appendSegment(recordingId, stored)
            onSegment(stored)
        }
    }

    private fun resolveSpeaker(emb: FloatArray?): String {
        val known = store.listStoredSpeakers()
        if (emb != null) {
            var bestId: String? = null
            var bestScore = MATCH_THRESHOLD
            for (sp in known) {
                val vec = sp.embedding ?: continue
                if (vec.size != emb.size) continue
                val sim = cosineSimilarity(emb, vec)
                if (sim > bestScore) {
                    bestScore = sim
                    bestId = sp.id
                }
            }
            if (bestId != null) return bestId
        }
        val freshId = nextSpeakerId()
        store.upsertSpeaker(
            StoredSpeaker(
                id = freshId,
                label = null,
                notes = null,
                createdAt = clock.nowIso(),
                embedding = emb?.toList(),
            ),
        )
        return freshId
    }

    private fun isBlankHallucination(text: String): Boolean {
        val lower = text.lowercase().trim()
        return lower == "[blank_audio]" || lower == "(music)" || lower == "[music]" || lower == "you" && text.length <= 3
    }

    private fun cosineSimilarity(a: FloatArray, b: List<Float>): Float {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val bv = b[i]
            dot += a[i] * bv
            na += a[i] * a[i]
            nb += bv * bv
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom > 1e-8) (dot / denom).toFloat() else 0f
    }

    private fun nextSpeakerId(): String {
        val bytes = ByteArray(6).also { random.nextBytes(it) }
        return "spk_" + bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MATCH_THRESHOLD = 0.56f
    }
}
