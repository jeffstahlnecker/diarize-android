package dev.stahlnecker.diarize.core.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@OptIn(ExperimentalSerializationApi::class)
val WireJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

@Serializable
data class ErrorEnvelope(
    val error: ErrorBody,
)

@Serializable
data class ErrorBody(
    val code: String,
    val message: String,
    val details: JsonObject? = null,
    val requestId: String,
)

@Serializable
data class HealthResponse(
    val service: String = "diarize",
    val version: String,
    val apiVersion: Int = 1,
    val paired: Boolean,
    val serverTime: String,
    val serverTimeMs: Long,
)

@Serializable
data class PairRequest(
    val code: String = "",
    val clientName: String = "",
)

@Serializable
data class PairResponse(
    val token: String,
    val tokenId: String,
    val instanceId: String,
    val apiVersion: Int = 1,
)

@Serializable
data class RevokeResponse(
    val revoked: Boolean = true,
)

@Serializable
data class DeletedResponse(
    val deleted: Boolean = true,
)

@Serializable
data class InputDeviceInfo(
    val uid: String,
    val name: String,
    val isDefault: Boolean,
    val channels: Int = 1,
    val nominalSampleRate: Int = 16000,
)

@Serializable
data class StorageInfo(
    val archivePath: String,
    val freeBytes: Long,
)

@Serializable
data class LimitsInfo(
    val maxUploadBytes: Long = 2L * 1024 * 1024 * 1024,
    val maxDurationSec: Int = 36000,
    val jsonBodyBytes: Int = 65536,
)

@Serializable
data class FeaturesInfo(
    val upload: Boolean = false,
    val deleteAudio: Boolean = true,
    val speakerMerge: Boolean = true,
    val multichannel: Boolean = false,
)

@Serializable
data class CapabilitiesResponse(
    val apiVersion: Int = 1,
    val version: String,
    val instanceId: String,
    val languages: List<String> = listOf("auto", "de", "en"),
    val defaultLanguage: String = "de",
    val sources: List<String> = listOf("mic"),
    val inputDevices: List<InputDeviceInfo>,
    val storage: StorageInfo,
    val limits: LimitsInfo = LimitsInfo(),
    val features: FeaturesInfo = FeaturesInfo(),
    val recording: RecordingDto?,
    val orphans: List<RecordingDto>,
)

@Serializable
data class StartRecordingRequest(
    val title: String? = null,
    val language: String? = null,
    val sources: List<String>? = null,
    val micDeviceUID: String? = null,
    val clientRef: String? = null,
    val clientMeta: JsonObject? = null,
    val transcribe: String? = null,
    val deleteAudioWhenDone: Boolean? = null,
)

@Serializable
data class PatchRecordingRequest(
    val title: String? = null,
    val clientMeta: JsonElement? = null,
)

@Serializable
data class SyncPointDto(
    val wallMs: Long,
    val audioSec: Double,
)

@Serializable
data class ClockDto(
    val audioStartedAt: String,
    val audioStartedAtMs: Long,
    val audioStartedAtSource: String = "recorder",
    val syncPoints: List<SyncPointDto>? = null,
)

@Serializable
data class ProgressDto(
    val step: String,
    val fraction: Double?,
    val t: Long,
)

@Serializable
data class RecordingDto(
    val id: String,
    val title: String,
    val state: String,
    val language: String,
    val sources: List<String> = listOf("mic"),
    val clientRef: String? = null,
    val transcribe: String = "onStop",
    val createdAt: String,
    val stoppedAt: String? = null,
    val durationSec: Double = 0.0,
    val hasAudio: Boolean = true,
    val audioDeletedAt: String? = null,
    val deleteAudioWhenDone: Boolean = false,
    val clientMeta: JsonObject? = null,
    val captureQuality: String = "asr",
    val channels: JsonElement? = null,
    val errorMessage: String? = null,
    val progress: ProgressDto? = null,
    val clock: ClockDto,
) {
    /** List items and SSE state events omit clock.syncPoints per http-api.md. */
    fun withoutSyncPoints(): RecordingDto = copy(clock = clock.copy(syncPoints = null))
}

@Serializable
data class RecordingsListResponse(
    val recordings: List<RecordingDto>,
    val nextBefore: String?,
)

@Serializable
data class TranscriptSpeakerDto(
    val id: String,
    val label: String?,
    val segmentCount: Int,
    val speechSec: Double,
    val channel: Int? = null,
)

@Serializable
data class TranscriptSegmentDto(
    val id: Int,
    val start: Double,
    val end: Double,
    val speakerId: String,
    val speakerLabel: String?,
    val text: String,
    val confidence: Double? = null,
    val channel: Int? = null,
    val bleed: Boolean = false,
)

@Serializable
data class TranscriptDocument(
    val recordingId: String,
    val title: String,
    val language: String,
    val durationSec: Double,
    val createdAt: String,
    val speakers: List<TranscriptSpeakerDto>,
    val segments: List<TranscriptSegmentDto>,
)

@Serializable
data class TranscriptResponse(
    val recording: RecordingDto,
    val transcript: TranscriptDocument,
)

@Serializable
data class SpeakerDto(
    val id: String,
    val label: String?,
    val notes: String?,
    val segmentCount: Int,
    val speechSec: Double,
    val recordingCount: Int,
    val createdAt: String,
)

@Serializable
data class SpeakersListResponse(
    val speakers: List<SpeakerDto>,
)

@Serializable
data class PatchSpeakerRequest(
    val label: String? = null,
    val notes: String? = null,
)

@Serializable
data class MergeSpeakerRequest(
    val into: String = "",
)

// SSE Event payloads
@Serializable
data class SnapshotEvent(
    val serverTime: String,
    val serverTimeMs: Long,
    val recording: RecordingDto?,
)

@Serializable
data class LevelsEvent(
    val recordingId: String,
    val t: Long,
    val mic: Double?,
    val system: Double? = null,
    val channels: JsonElement? = null,
)

@Serializable
data class StateEvent(
    val recording: RecordingDto,
)

@Serializable
data class ProgressEvent(
    val recordingId: String,
    val t: Long,
    val step: String,
    val fraction: Double?,
)

@Serializable
data class ReadyEvent(
    val recordingId: String,
    val state: String,
    val segmentCount: Int,
)

@Serializable
data class SseErrorPayload(
    val code: String,
    val message: String,
)

@Serializable
data class ErrorEvent(
    val recordingId: String,
    val error: SseErrorPayload,
)

@Serializable
data class StoredToken(
    val tokenId: String,
    val tokenHashHex: String,
    val clientName: String,
    val origin: String?,
    val createdAt: String,
    val lastUsedAt: String,
)

@Serializable
data class StoredSegment(
    val id: Int,
    val recordingId: String,
    val start: Double,
    val end: Double,
    val speakerId: String,
    val text: String,
    val confidence: Double? = null,
)

@Serializable
data class StoredSpeaker(
    val id: String,
    val label: String? = null,
    val notes: String? = null,
    val createdAt: String,
    val embedding: List<Float>? = null,
)
