package dev.stahlnecker.diarize.app.models

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ModelPaths(
    val segmentationModel: File,
    val embeddingModel: File,
    val whisperEncoder: File,
    val whisperDecoder: File,
    val whisperTokens: File,
) {
    fun allExist(): Boolean =
        segmentationModel.isFile &&
            embeddingModel.isFile &&
            whisperEncoder.isFile &&
            whisperDecoder.isFile &&
            whisperTokens.isFile
}

data class ModelManagerState(
    val ready: Boolean = false,
    val downloading: Boolean = false,
    val currentStep: String = "",
    val progress: Float = 0f,
    val installedMb: Int = 0,
    val error: String? = null,
)

/**
 * Manages on-device sherpa-onnx model packs under <filesDir>/models/ (AD-5).
 * Downloads run only on explicit user action; transcription is 100% offline.
 */
class ModelManager(context: Context) {
    private val modelsRoot = File(context.applicationContext.filesDir, "models").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null

    private val _state = MutableStateFlow(computeIdleState())
    val state: StateFlow<ModelManagerState> = _state.asStateFlow()

    fun paths(): ModelPaths = ModelPaths(
        segmentationModel = findFirstExisting(
            File(modelsRoot, "sherpa-onnx-pyannote-segmentation-3-0/model.int8.onnx"),
            File(modelsRoot, "sherpa-onnx-pyannote-segmentation-3-0/model.onnx"),
        ),
        embeddingModel = File(modelsRoot, EMBEDDING_FILENAME),
        whisperEncoder = findFirstExisting(
            File(modelsRoot, "sherpa-onnx-whisper-base/base-encoder.int8.onnx"),
            File(modelsRoot, "sherpa-onnx-whisper-base/base-encoder.onnx"),
        ),
        whisperDecoder = findFirstExisting(
            File(modelsRoot, "sherpa-onnx-whisper-base/base-decoder.int8.onnx"),
            File(modelsRoot, "sherpa-onnx-whisper-base/base-decoder.onnx"),
        ),
        whisperTokens = File(modelsRoot, "sherpa-onnx-whisper-base/base-tokens.txt"),
    )

    fun isReady(): Boolean = paths().allExist()

    fun refresh() {
        if (!_state.value.downloading) {
            _state.value = computeIdleState()
        }
    }

    fun startDownload() {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            _state.value = ModelManagerState(
                ready = false,
                downloading = true,
                currentStep = "Starting model download...",
                progress = 0f,
                installedMb = installedSizeMb(),
                error = null,
            )
            try {
                // 1. Pyannote segmentation (~7 MB)
                if (!paths().segmentationModel.isFile) {
                    val tmp = File(modelsRoot, "pyannote.tar.bz2.tmp")
                    downloadFile(PYANNOTE_URL, tmp, "1/3 Pyannote segmentation (~7 MB)", 0.0f, 0.08f)
                    _state.value = _state.value.copy(currentStep = "1/3 Extracting pyannote...", progress = 0.09f)
                    extractTarBz2(tmp, modelsRoot)
                    tmp.delete()
                }

                // 2. 3D-Speaker CamPlus embeddings (~29 MB)
                val embDest = File(modelsRoot, EMBEDDING_FILENAME)
                if (!embDest.isFile) {
                    val tmp = File(modelsRoot, "$EMBEDDING_FILENAME.tmp")
                    downloadFile(EMBEDDING_URL, tmp, "2/3 Speaker embeddings (~29 MB)", 0.10f, 0.25f)
                    tmp.renameTo(embDest)
                }

                // 3. Whisper Base multilingual DE/EN (~207 MB)
                if (!paths().whisperEncoder.isFile || !paths().whisperDecoder.isFile || !paths().whisperTokens.isFile) {
                    val tmp = File(modelsRoot, "whisper-base.tar.bz2.tmp")
                    downloadFile(WHISPER_BASE_URL, tmp, "3/3 Whisper Base DE/EN (~207 MB)", 0.25f, 0.90f)
                    _state.value = _state.value.copy(currentStep = "3/3 Extracting Whisper Base...", progress = 0.93f)
                    extractTarBz2(tmp, modelsRoot)
                    tmp.delete()
                    // Keep int8 weights only to save ~140 MB on phone storage if both exist
                    val dir = File(modelsRoot, "sherpa-onnx-whisper-base")
                    if (File(dir, "base-encoder.int8.onnx").isFile) File(dir, "base-encoder.onnx").delete()
                    if (File(dir, "base-decoder.int8.onnx").isFile) File(dir, "base-decoder.onnx").delete()
                }

                val ready = isReady()
                _state.value = ModelManagerState(
                    ready = ready,
                    downloading = false,
                    currentStep = if (ready) "All offline models ready" else "Models incomplete",
                    progress = if (ready) 1f else 0f,
                    installedMb = installedSizeMb(),
                    error = if (ready) null else "Expected model files were not found after extraction.",
                )
            } catch (t: Throwable) {
                _state.value = ModelManagerState(
                    ready = isReady(),
                    downloading = false,
                    currentStep = "",
                    progress = 0f,
                    installedMb = installedSizeMb(),
                    error = "Download failed: ${t.message}",
                )
            }
        }
    }

    fun deleteAllModels() {
        downloadJob?.cancel()
        modelsRoot.listFiles()?.forEach { it.deleteRecursively() }
        _state.value = computeIdleState()
    }

    private fun downloadFile(urlStr: String, dest: File, label: String, startFrac: Float, endFrac: Float) {
        var currentUrl = urlStr
        var redirects = 0
        var conn: HttpURLConnection
        while (true) {
            conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "diarize-android/0.1.0")
            }
            val code = conn.responseCode
            if (code in 300..399 && redirects < 8) {
                val loc = conn.getHeaderField("Location") ?: error("Redirect without Location header")
                conn.disconnect()
                currentUrl = URL(URL(currentUrl), loc).toString()
                redirects++
            } else if (code in 200..299) {
                break
            } else {
                val msg = "HTTP $code downloading $label"
                conn.disconnect()
                error(msg)
            }
        }

        val total = conn.contentLengthLong.coerceAtLeast(1L)
        var readTotal = 0L
        var lastEmit = 0L
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    readTotal += n
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 250L) {
                        lastEmit = now
                        val ratio = (readTotal.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        val overall = startFrac + (endFrac - startFrac) * ratio
                        val mbDone = (readTotal / (1024 * 1024)).toInt()
                        val mbTot = (total / (1024 * 1024)).toInt()
                        _state.value = _state.value.copy(
                            currentStep = "$label ($mbDone/$mbTot MB)",
                            progress = overall,
                        )
                    }
                }
            }
        }
        conn.disconnect()
    }

    private fun extractTarBz2(archive: File, destDir: File) {
        val canonicalRoot = destDir.canonicalPath
        FileInputStream(archive).use { fis ->
            BufferedInputStream(fis).use { bis ->
                BZip2CompressorInputStream(bis).use { bzis ->
                    TarArchiveInputStream(bzis).use { tar ->
                        while (true) {
                            val entry = tar.nextEntry ?: break
                            val outFile = File(destDir, entry.name)
                            if (!outFile.canonicalPath.startsWith(canonicalRoot + File.separator)) {
                                error("Blocked path traversal in model archive: ${entry.name}")
                            }
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { out ->
                                    tar.copyTo(out, bufferSize = 64 * 1024)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun findFirstExisting(preferred: File, fallback: File): File =
        if (preferred.isFile) preferred else fallback

    private fun computeIdleState(): ModelManagerState = ModelManagerState(
        ready = isReady(),
        downloading = false,
        currentStep = if (isReady()) "All offline models ready" else "Not downloaded",
        progress = if (isReady()) 1f else 0f,
        installedMb = installedSizeMb(),
        error = null,
    )

    private fun installedSizeMb(): Int {
        var bytes = 0L
        modelsRoot.walkTopDown().filter { it.isFile }.forEach { bytes += it.length() }
        return (bytes / (1024 * 1024)).toInt()
    }

    companion object {
        const val PYANNOTE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2"
        const val EMBEDDING_FILENAME = "3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx"
        const val EMBEDDING_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/$EMBEDDING_FILENAME"
        const val WHISPER_BASE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-base.tar.bz2"
    }
}
