package dev.stahlnecker.diarize.app.ml

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import dev.stahlnecker.diarize.app.models.ModelManager
import dev.stahlnecker.diarize.core.model.RecordingDto
import dev.stahlnecker.diarize.core.model.StoredSegment
import dev.stahlnecker.diarize.core.model.StoredSpeaker
import dev.stahlnecker.diarize.core.ports.AnalysisResult
import dev.stahlnecker.diarize.core.ports.DiarizationEngine
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import kotlin.math.sqrt

/**
 * Offline on-device diarization + DE/EN Whisper ASR + cross-session speaker matching
 * backed by sherpa-onnx (AD-3, AD-5).
 */
class SherpaOnnxDiarizationEngine(
    private val models: ModelManager,
) : DiarizationEngine {
    private val random = SecureRandom()

    override fun isReady(): Boolean = models.isReady()

    override suspend fun analyze(
        recording: RecordingDto,
        audioFile: File,
        existingSpeakers: List<StoredSpeaker>,
        onProgress: (step: String, fraction: Double?) -> Unit,
    ): AnalysisResult {
        val paths = models.paths()
        require(paths.allExist()) { "Offline models are not downloaded." }
        require(audioFile.isFile) { "Audio file not found: ${audioFile.absolutePath}" }

        onProgress("Loading audio", 0.02)
        val samples = readPcm16MonoWav(audioFile)
        if (samples.isEmpty()) {
            return AnalysisResult(segments = emptyList(), newSpeakers = emptyList())
        }

        val numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

        // 1. Offline Speaker Diarization (pyannote-segmentation-3-0 + 3dspeaker campplus)
        onProgress("Diarizing speakers", 0.05)
        val rawDiarSegments = run {
            val diarConfig = OfflineSpeakerDiarizationConfig(
                segmentation = OfflineSpeakerSegmentationModelConfig(
                    pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                        model = paths.segmentationModel.absolutePath,
                    ),
                    numThreads = numThreads,
                    provider = "cpu",
                ),
                embedding = SpeakerEmbeddingExtractorConfig(
                    model = paths.embeddingModel.absolutePath,
                    numThreads = numThreads,
                    provider = "cpu",
                ),
                clustering = FastClusteringConfig(
                    numClusters = -1,
                    threshold = 0.55f,
                ),
                minDurationOn = 0.3f,
                minDurationOff = 0.5f,
            )
            val diar = OfflineSpeakerDiarization(assetManager = null, config = diarConfig)
            try {
                diar.processWithCallback(
                    samples = samples,
                    callback = { done, total, _ ->
                        if (total > 0) {
                            val frac = 0.05 + 0.35 * (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
                            onProgress("Diarizing speakers ($done/$total)", frac)
                        }
                        0
                    },
                )
            } finally {
                diar.release()
            }
        }

        if (rawDiarSegments.isEmpty()) {
            return AnalysisResult(segments = emptyList(), newSpeakers = emptyList())
        }

        // Merge tiny same-speaker gaps (<= 0.4s) and split > 28s chunks for Whisper's 30s window
        val merged = mergeAndChunkTurns(rawDiarSegments.map { Turn(it.start.toDouble(), it.end.toDouble(), it.speaker) })

        // 2. Match discovered speaker clusters against persistent speaker library via voice embeddings
        onProgress("Matching speaker voices", 0.42)
        val localToGlobalSpeaker = mutableMapOf<Int, String>()
        val createdSpeakers = mutableListOf<StoredSpeaker>()
        val knownEmbeddings = existingSpeakers.mapNotNull { sp ->
            sp.embedding?.takeIf { it.isNotEmpty() }?.let { sp.id to it.toFloatArray() }
        }.toMutableList()

        val extractor = SpeakerEmbeddingExtractor(
            assetManager = null,
            config = SpeakerEmbeddingExtractorConfig(
                model = paths.embeddingModel.absolutePath,
                numThreads = numThreads,
                provider = "cpu",
            ),
        )
        try {
            val turnsByLocal = merged.groupBy { it.localSpeaker }
            for ((localSpk, spkTurns) in turnsByLocal) {
                val emb = extractSpeakerEmbedding(extractor, samples, spkTurns)
                val matchedId = if (emb != null) bestMatchSpeaker(emb, knownEmbeddings, MATCH_THRESHOLD) else null
                if (matchedId != null) {
                    localToGlobalSpeaker[localSpk] = matchedId
                } else {
                    val freshId = nextSpeakerId()
                    localToGlobalSpeaker[localSpk] = freshId
                    createdSpeakers.add(
                        StoredSpeaker(
                            id = freshId,
                            label = null,
                            notes = null,
                            createdAt = recording.createdAt,
                            embedding = emb?.toList(),
                        ),
                    )
                    if (emb != null) knownEmbeddings.add(freshId to emb)
                }
            }
        } finally {
            extractor.release()
        }

        // 3. Offline Whisper ASR per diarized segment
        val whisperLang = when (recording.language) {
            "de", "en" -> recording.language
            else -> "" // auto-detect
        }
        val recConfig = OfflineRecognizerConfig(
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
        )
        val recognizer = OfflineRecognizer(assetManager = null, config = recConfig)
        val storedSegments = mutableListOf<StoredSegment>()
        try {
            val total = merged.size
            merged.forEachIndexed { idx, turn ->
                val startIdx = (turn.start * SAMPLE_RATE).toInt().coerceIn(0, samples.size)
                val endIdx = (turn.end * SAMPLE_RATE).toInt().coerceIn(startIdx, samples.size)
                if (endIdx - startIdx >= SAMPLE_RATE / 5) { // >= 200 ms
                    val slice = samples.copyOfRange(startIdx, endIdx)
                    val stream = recognizer.createStream()
                    try {
                        stream.acceptWaveform(slice, SAMPLE_RATE)
                        recognizer.decode(stream)
                        val text = recognizer.getResult(stream).text.trim()
                        if (text.isNotEmpty()) {
                            storedSegments.add(
                                StoredSegment(
                                    id = storedSegments.size + 1,
                                    recordingId = recording.id,
                                    start = turn.start,
                                    end = turn.end,
                                    speakerId = localToGlobalSpeaker[turn.localSpeaker] ?: createdSpeakers.first().id,
                                    text = text,
                                    confidence = null,
                                ),
                            )
                        }
                    } finally {
                        stream.release()
                    }
                }
                val frac = 0.45 + 0.53 * ((idx + 1).toDouble() / total.toDouble())
                onProgress("Transcribing segments ${idx + 1}/$total", frac)
            }
        } finally {
            recognizer.release()
        }

        onProgress("Finalizing transcript", 1.0)
        return AnalysisResult(segments = storedSegments, newSpeakers = createdSpeakers)
    }

    private data class Turn(val start: Double, val end: Double, val localSpeaker: Int)

    private fun mergeAndChunkTurns(turns: List<Turn>): List<Turn> {
        val sorted = turns.sortedBy { it.start }
        val merged = mutableListOf<Turn>()
        for (t in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null && prev.localSpeaker == t.localSpeaker && (t.start - prev.end) <= 0.4 && (t.end - prev.start) <= MAX_WHISPER_CHUNK_SEC) {
                merged[merged.lastIndex] = prev.copy(end = maxOf(prev.end, t.end))
            } else {
                // Split any single turn longer than 28s so Whisper never truncates
                var cur = t.start
                while (cur < t.end) {
                    val nextEnd = minOf(cur + MAX_WHISPER_CHUNK_SEC, t.end)
                    if (nextEnd - cur >= 0.2) {
                        merged.add(Turn(cur, nextEnd, t.localSpeaker))
                    }
                    cur = nextEnd
                }
            }
        }
        return merged
    }

    private fun extractSpeakerEmbedding(
        extractor: SpeakerEmbeddingExtractor,
        samples: FloatArray,
        turns: List<Turn>,
    ): FloatArray? {
        // Concatenate up to 12 seconds of this speaker's longest segments
        val picked = turns.sortedByDescending { it.end - it.start }
        val maxSamples = 12 * SAMPLE_RATE
        val buf = ArrayList<Float>(maxSamples)
        for (t in picked) {
            if (buf.size >= maxSamples) break
            val s = (t.start * SAMPLE_RATE).toInt().coerceIn(0, samples.size)
            val e = (t.end * SAMPLE_RATE).toInt().coerceIn(s, samples.size)
            for (i in s until e) {
                if (buf.size >= maxSamples) break
                buf.add(samples[i])
            }
        }
        if (buf.size < SAMPLE_RATE / 2) return null
        val stream = extractor.createStream()
        return try {
            val arr = FloatArray(buf.size) { buf[it] }
            stream.acceptWaveform(arr, SAMPLE_RATE)
            stream.inputFinished()
            if (extractor.isReady(stream)) extractor.compute(stream) else null
        } finally {
            stream.release()
        }
    }

    private fun bestMatchSpeaker(
        emb: FloatArray,
        known: List<Pair<String, FloatArray>>,
        threshold: Float,
    ): String? {
        var bestId: String? = null
        var bestScore = threshold
        for ((id, vec) in known) {
            if (vec.size != emb.size) continue
            val sim = cosineSimilarity(emb, vec)
            if (sim > bestScore) {
                bestScore = sim
                bestId = id
            }
        }
        return bestId
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom > 1e-8) (dot / denom).toFloat() else 0f
    }

    private fun readPcm16MonoWav(file: File): FloatArray {
        val totalBytes = file.length()
        if (totalBytes <= 44L) return FloatArray(0)
        val dataBytes = (totalBytes - 44L).toInt()
        val raw = ByteArray(dataBytes)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(44L)
            raf.readFully(raw)
        }
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val count = dataBytes / 2
        return FloatArray(count) { bb.short / 32768.0f }
    }

    private fun nextSpeakerId(): String {
        val bytes = ByteArray(6).also { random.nextBytes(it) }
        return "spk_" + bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_WHISPER_CHUNK_SEC = 28.0
        const val MATCH_THRESHOLD = 0.58f
    }
}
