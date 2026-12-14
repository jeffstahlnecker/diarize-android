package dev.stahlnecker.diarize.core.ports

import dev.stahlnecker.diarize.core.model.ClockDto
import dev.stahlnecker.diarize.core.model.InputDeviceInfo
import dev.stahlnecker.diarize.core.model.RecordingDto
import dev.stahlnecker.diarize.core.model.SpeakerDto
import dev.stahlnecker.diarize.core.model.StoredSegment
import dev.stahlnecker.diarize.core.model.StoredSpeaker
import dev.stahlnecker.diarize.core.model.StoredToken
import dev.stahlnecker.diarize.core.model.SyncPointDto
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

interface Clock {
    fun nowMs(): Long
    fun nowIso(): String = Instant.ofEpochMilli(nowMs()).toString()
}

object SystemClock : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

interface AudioDeviceProvider {
    fun listInputDevices(): List<InputDeviceInfo>
}

data class CaptureStartResult(
    val audioStartedAtMs: Long,
    val audioFile: File,
)

data class CaptureStopResult(
    val durationSec: Double,
    val sampleCount: Long,
    val finalSyncPoint: SyncPointDto,
)

class CaptureException(val hint: String, message: String) : Exception(message)

interface AudioCapturePort {
    suspend fun startCapture(
        recordingId: String,
        micDeviceUID: String?,
        onLevel: (micLevel: Double) -> Unit,
        onSyncPoint: (SyncPointDto) -> Unit,
    ): CaptureStartResult

    suspend fun stopCapture(recordingId: String): CaptureStopResult

    /** Repairs WAV header for an orphaned recording left behind by a killed process. */
    suspend fun repairOrphanWav(recordingId: String): Double

    fun activeRecordingId(): String?
}

data class AnalysisResult(
    val segments: List<StoredSegment>,
    val newSpeakers: List<StoredSpeaker>,
)

interface DiarizationEngine {
    fun isReady(): Boolean
    suspend fun analyze(
        recording: RecordingDto,
        audioFile: File,
        existingSpeakers: List<StoredSpeaker>,
        onProgress: (step: String, fraction: Double?) -> Unit,
    ): AnalysisResult
}

interface ArchiveStore {
    fun instanceId(): String
    fun archivePath(): String
    fun freeBytes(): Long
    fun audioFileFor(recordingId: String): File

    // Origin allowlist
    fun allowedOrigins(): Set<String>
    fun setAllowedOrigins(origins: Set<String>)

    // Tokens
    fun listTokens(): List<StoredToken>
    fun findTokenByHash(hashHex: String): StoredToken?
    fun saveToken(token: StoredToken)
    fun touchToken(tokenId: String, usedAtIso: String)
    fun deleteToken(tokenId: String): Boolean
    fun revokeAllTokens()

    // Recordings
    fun saveRecording(recording: RecordingDto)
    fun getRecording(id: String): RecordingDto?
    fun listRecordings(clientRef: String? = null, state: String? = null, limit: Int = 20, beforeIso: String? = null): List<RecordingDto>
    fun deleteRecordingAudio(id: String, deletedAtIso: String): RecordingDto?
    fun deleteRecording(id: String): Boolean

    // Speakers & Segments
    fun listSpeakers(): List<SpeakerDto>
    fun getSpeaker(id: String): SpeakerDto?
    fun upsertSpeaker(speaker: StoredSpeaker)
    fun updateSpeaker(id: String, hasLabel: Boolean, label: String?, hasNotes: Boolean, notes: String?): SpeakerDto?
    fun mergeSpeaker(fromId: String, intoId: String): SpeakerDto?
    fun replaceSegments(recordingId: String, segments: List<StoredSegment>)
    fun appendSegment(recordingId: String, segment: StoredSegment)
    fun listSegments(recordingId: String): List<StoredSegment>
    fun listStoredSpeakers(): List<StoredSpeaker>
}

/** Pure JVM in-memory ArchiveStore for fast unit & HTTP contract testing. */
class InMemoryArchiveStore(
    private val baseDir: File = File(System.getProperty("java.io.tmpdir"), "diarize-test-${UUID.randomUUID()}"),
    private val fakeFreeBytes: () -> Long = { 20L * 1024 * 1024 * 1024 },
) : ArchiveStore {
    private val id = UUID.randomUUID().toString()
    private val origins = ConcurrentHashMap.newKeySet<String>()
    private val tokens = ConcurrentHashMap<String, StoredToken>()
    private val recordings = ConcurrentHashMap<String, RecordingDto>()
    private val speakers = ConcurrentHashMap<String, StoredSpeaker>()
    private val segmentsByRec = ConcurrentHashMap<String, List<StoredSegment>>()

    override fun instanceId(): String = id
    override fun archivePath(): String = baseDir.absolutePath
    override fun freeBytes(): Long = fakeFreeBytes()
    override fun audioFileFor(recordingId: String): File = File(File(baseDir, "recordings/$recordingId"), "mix.wav")

    override fun allowedOrigins(): Set<String> = origins.toSet()
    override fun setAllowedOrigins(origins: Set<String>) {
        this.origins.clear()
        this.origins.addAll(origins)
    }

    override fun listTokens(): List<StoredToken> = tokens.values.sortedBy { it.createdAt }
    override fun findTokenByHash(hashHex: String): StoredToken? = tokens.values.firstOrNull { it.tokenHashHex == hashHex }
    override fun saveToken(token: StoredToken) { tokens[token.tokenId] = token }
    override fun touchToken(tokenId: String, usedAtIso: String) {
        tokens[tokenId]?.let { tokens[tokenId] = it.copy(lastUsedAt = usedAtIso) }
    }
    override fun deleteToken(tokenId: String): Boolean = tokens.remove(tokenId) != null
    override fun revokeAllTokens() { tokens.clear() }

    override fun saveRecording(recording: RecordingDto) { recordings[recording.id] = recording }
    override fun getRecording(id: String): RecordingDto? = recordings[id]

    override fun listRecordings(clientRef: String?, state: String?, limit: Int, beforeIso: String?): List<RecordingDto> {
        return recordings.values
            .asSequence()
            .filter { clientRef == null || it.clientRef == clientRef }
            .filter { state == null || it.state == state }
            .filter { beforeIso == null || it.createdAt < beforeIso }
            .sortedByDescending { it.createdAt }
            .take(limit)
            .toList()
    }

    override fun deleteRecordingAudio(id: String, deletedAtIso: String): RecordingDto? {
        val rec = recordings[id] ?: return null
        val file = audioFileFor(id)
        if (file.exists()) file.delete()
        val updated = rec.copy(hasAudio = false, audioDeletedAt = rec.audioDeletedAt ?: deletedAtIso)
        recordings[id] = updated
        return updated
    }

    override fun deleteRecording(id: String): Boolean {
        val removed = recordings.remove(id) != null
        segmentsByRec.remove(id)
        val dir = File(baseDir, "recordings/$id")
        if (dir.exists()) dir.deleteRecursively()
        return removed
    }

    override fun listSpeakers(): List<SpeakerDto> = speakers.values.map { toSpeakerDto(it) }.sortedBy { it.createdAt }
    override fun getSpeaker(id: String): SpeakerDto? = speakers[id]?.let { toSpeakerDto(it) }
    override fun upsertSpeaker(speaker: StoredSpeaker) { speakers.putIfAbsent(speaker.id, speaker) }
    override fun listStoredSpeakers(): List<StoredSpeaker> = speakers.values.toList()

    override fun updateSpeaker(id: String, hasLabel: Boolean, label: String?, hasNotes: Boolean, notes: String?): SpeakerDto? {
        val cur = speakers[id] ?: return null
        val next = cur.copy(
            label = if (hasLabel) label?.takeIf { it.isNotBlank() } else cur.label,
            notes = if (hasNotes) notes?.takeIf { it.isNotBlank() } else cur.notes,
        )
        speakers[id] = next
        return toSpeakerDto(next)
    }

    override fun mergeSpeaker(fromId: String, intoId: String): SpeakerDto? {
        if (!speakers.containsKey(fromId) || !speakers.containsKey(intoId)) return null
        for ((recId, segs) in segmentsByRec) {
            segmentsByRec[recId] = segs.map { if (it.speakerId == fromId) it.copy(speakerId = intoId) else it }
        }
        speakers.remove(fromId)
        return speakers[intoId]?.let { toSpeakerDto(it) }
    }

    override fun replaceSegments(recordingId: String, segments: List<StoredSegment>) {
        segmentsByRec[recordingId] = segments
    }

    override fun appendSegment(recordingId: String, segment: StoredSegment) {
        segmentsByRec[recordingId] = segmentsByRec[recordingId].orEmpty() + segment
    }

    override fun listSegments(recordingId: String): List<StoredSegment> = segmentsByRec[recordingId].orEmpty()

    private fun toSpeakerDto(sp: StoredSpeaker): SpeakerDto {
        var segCount = 0
        var speechSec = 0.0
        val recIds = mutableSetOf<String>()
        for ((recId, segs) in segmentsByRec) {
            for (s in segs) {
                if (s.speakerId == sp.id) {
                    segCount++
                    speechSec += (s.end - s.start).coerceAtLeast(0.0)
                    recIds.add(recId)
                }
            }
        }
        return SpeakerDto(
            id = sp.id,
            label = sp.label,
            notes = sp.notes,
            segmentCount = segCount,
            speechSec = speechSec,
            recordingCount = recIds.size,
            createdAt = sp.createdAt,
        )
    }
}
