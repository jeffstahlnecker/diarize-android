package dev.stahlnecker.diarize.app.ml

import dev.stahlnecker.diarize.core.model.RecordingDto
import dev.stahlnecker.diarize.core.model.StoredSpeaker
import dev.stahlnecker.diarize.core.ports.AnalysisResult
import dev.stahlnecker.diarize.core.ports.DiarizationEngine
import java.io.File

/**
 * Story 3 placeholder engine: reports models unavailable until Story 4 integrates
 * sherpa-onnx (pyannote-segmentation-3.0 + WeSpeaker + Whisper DE/EN).
 * Audio capture and WAV archival work 100% end-to-end without models.
 */
class StubDiarizationEngine : DiarizationEngine {
    override fun isReady(): Boolean = false

    override suspend fun analyze(
        recording: RecordingDto,
        audioFile: File,
        existingSpeakers: List<StoredSpeaker>,
        onProgress: (step: String, fraction: Double?) -> Unit,
    ): AnalysisResult {
        error("On-device sherpa-onnx models are not installed yet (Story 4).")
    }
}
