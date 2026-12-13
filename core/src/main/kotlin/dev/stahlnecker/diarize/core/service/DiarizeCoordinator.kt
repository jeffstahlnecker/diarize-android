package dev.stahlnecker.diarize.core.service

import dev.stahlnecker.diarize.core.events.SseEventBus
import dev.stahlnecker.diarize.core.model.CapabilitiesResponse
import dev.stahlnecker.diarize.core.model.ClockDto
import dev.stahlnecker.diarize.core.model.ErrorEvent
import dev.stahlnecker.diarize.core.model.FeaturesInfo
import dev.stahlnecker.diarize.core.model.HealthResponse
import dev.stahlnecker.diarize.core.model.LevelsEvent
import dev.stahlnecker.diarize.core.model.LimitsInfo
import dev.stahlnecker.diarize.core.model.ProgressDto
import dev.stahlnecker.diarize.core.model.ProgressEvent
import dev.stahlnecker.diarize.core.model.ReadyEvent
import dev.stahlnecker.diarize.core.model.RecordingDto
import dev.stahlnecker.diarize.core.model.RecordingsListResponse
import dev.stahlnecker.diarize.core.model.SnapshotEvent
import dev.stahlnecker.diarize.core.model.SpeakerDto
import dev.stahlnecker.diarize.core.model.SseErrorPayload
import dev.stahlnecker.diarize.core.model.StartRecordingRequest
import dev.stahlnecker.diarize.core.model.StateEvent
import dev.stahlnecker.diarize.core.model.StorageInfo
import dev.stahlnecker.diarize.core.model.SyncPointDto
import dev.stahlnecker.diarize.core.model.TranscriptDocument
import dev.stahlnecker.diarize.core.model.TranscriptResponse
import dev.stahlnecker.diarize.core.model.TranscriptSegmentDto
import dev.stahlnecker.diarize.core.model.TranscriptSpeakerDto
import dev.stahlnecker.diarize.core.model.WireJson
import dev.stahlnecker.diarize.core.ports.ArchiveStore
import dev.stahlnecker.diarize.core.ports.AudioCapturePort
import dev.stahlnecker.diarize.core.ports.AudioDeviceProvider
import dev.stahlnecker.diarize.core.ports.CaptureException
import dev.stahlnecker.diarize.core.ports.Clock
import dev.stahlnecker.diarize.core.ports.DiarizationEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.time.Instant

class ApiException(
    val statusCode: Int,
    val code: String,
    override val message: String,
    val details: JsonObject? = null,
    val retryAfterSec: Int? = null,
) : Exception(message)

class DiarizeCoordinator(
    val store: ArchiveStore,
    private val capture: AudioCapturePort,
    private val engine: DiarizationEngine,
    private val devices: AudioDeviceProvider,
    val clock: Clock,
    val events: SseEventBus,
    val version: String = "0.1.0",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val stateMutex = Mutex()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val analysisDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val random = SecureRandom()

    fun health(): HealthResponse {
        val nowMs = clock.nowMs()
        return HealthResponse(
            service = "diarize",
            version = version,
            apiVersion = 1,
            paired = store.listTokens().isNotEmpty(),
            serverTime = Instant.ofEpochMilli(nowMs).toString(),
            serverTimeMs = nowMs,
        )
    }

    fun snapshot(): SnapshotEvent {
        val nowMs = clock.nowMs()
        val activeId = capture.activeRecordingId()
        val activeRec = activeId?.let { store.getRecording(it) }?.withoutSyncPoints()
        return SnapshotEvent(
            serverTime = Instant.ofEpochMilli(nowMs).toString(),
            serverTimeMs = nowMs,
            recording = activeRec,
        )
    }

    fun capabilities(): CapabilitiesResponse {
        val activeId = capture.activeRecordingId()
        val activeRec = activeId?.let { store.getRecording(it) }?.withoutSyncPoints()
        val orphans = findOrphans(activeId).map { it.withoutSyncPoints() }
        return CapabilitiesResponse(
            apiVersion = 1,
            version = version,
            instanceId = store.instanceId(),
            languages = listOf("auto", "de", "en"),
            defaultLanguage = "de",
            sources = listOf("mic"),
            inputDevices = devices.listInputDevices(),
            storage = StorageInfo(archivePath = store.archivePath(), freeBytes = store.freeBytes()),
            limits = LimitsInfo(),
            features = FeaturesInfo(upload = false, deleteAudio = true, speakerMerge = true, multichannel = false),
            recording = activeRec,
            orphans = orphans,
        )
    }

    suspend fun startRecording(req: StartRecordingRequest): RecordingDto = stateMutex.withLock {
        val fields = mutableListOf<JsonObject>()
        val title = req.title?.trim() ?: "Recording ${clock.nowIso()}"
        if (title.isEmpty() || title.length > 200) {
            fields.add(fieldErr("title", "title must be 1..200 characters"))
        }
        val language = req.language ?: "de"
        if (language !in setOf("auto", "de", "en")) {
            fields.add(fieldErr("language", "language must be auto, de, or en"))
        }
        val sources = req.sources ?: listOf("mic")
        if (sources.isEmpty() || sources.any { it != "mic" }) {
            fields.add(fieldErr("sources", "Android supports single-source mic capture only"))
        }
        val transcribe = req.transcribe ?: "onStop"
        if (transcribe !in setOf("onStop", "manual")) {
            fields.add(fieldErr("transcribe", "transcribe must be onStop or manual"))
        }
        if (req.clientRef != null && req.clientRef.length > 200) {
            fields.add(fieldErr("clientRef", "clientRef must be at most 200 characters"))
        }
        if (req.clientMeta != null && WireJson.encodeToString(req.clientMeta).toByteArray().size > 4096) {
            fields.add(fieldErr("clientMeta", "clientMeta must be at most 4 KiB serialized"))
        }
        if (fields.isNotEmpty()) {
            throw ApiException(
                statusCode = 422,
                code = "validation_failed",
                message = "Invalid start recording request.",
                details = buildJsonObject { put("fields", JsonArray(fields)) },
            )
        }

        // Check active recording or orphan conflict (AD-3)
        val activeId = capture.activeRecordingId()
        if (activeId != null) {
            throw ApiException(
                statusCode = 409,
                code = "conflict_recording_active",
                message = "A recording is already running ($activeId).",
                details = buildJsonObject { put("recordingId", activeId) },
            )
        }
        val orphan = findOrphans(null).firstOrNull()
        if (orphan != null) {
            throw ApiException(
                statusCode = 409,
                code = "conflict_recording_active",
                message = "An orphaned recording must be stopped first (${orphan.id}).",
                details = buildJsonObject { put("recordingId", orphan.id) },
            )
        }

        // Storage guard: 2 GiB minimum free
        val freeBytes = store.freeBytes()
        if (freeBytes < MIN_FREE_BYTES) {
            throw ApiException(
                statusCode = 507,
                code = "insufficient_storage",
                message = "Less than 2 GiB free on archive storage.",
                details = buildJsonObject { put("freeBytes", freeBytes) },
            )
        }

        val recId = nextId("rec_")
        val createdAt = clock.nowIso()
        val startResult = try {
            capture.startCapture(
                recordingId = recId,
                micDeviceUID = req.micDeviceUID,
                onLevel = { mic ->
                    events.emit(
                        "levels",
                        WireJson.encodeToString(LevelsEvent(recordingId = recId, t = clock.nowMs(), mic = mic)),
                    )
                },
                onSyncPoint = { pt ->
                    val existing = store.getRecording(recId) ?: return@startCapture
                    val updatedPts = existing.clock.syncPoints.orEmpty() + pt
                    store.saveRecording(
                        existing.copy(
                            durationSec = pt.audioSec,
                            clock = existing.clock.copy(syncPoints = updatedPts),
                        ),
                    )
                },
            )
        } catch (ce: CaptureException) {
            throw ApiException(
                statusCode = 422,
                code = "capture_failed",
                message = ce.message ?: "Microphone capture failed to start.",
                details = buildJsonObject { put("hint", ce.hint) },
            )
        }

        val initialSync = SyncPointDto(wallMs = startResult.audioStartedAtMs, audioSec = 0.0)
        val rec = RecordingDto(
            id = recId,
            title = title,
            state = "recording",
            language = language,
            sources = listOf("mic"),
            clientRef = req.clientRef,
            transcribe = transcribe,
            createdAt = createdAt,
            stoppedAt = null,
            durationSec = 0.0,
            hasAudio = true,
            audioDeletedAt = null,
            deleteAudioWhenDone = req.deleteAudioWhenDone ?: false,
            clientMeta = req.clientMeta,
            captureQuality = "asr",
            channels = null,
            errorMessage = null,
            progress = null,
            clock = ClockDto(
                audioStartedAt = Instant.ofEpochMilli(startResult.audioStartedAtMs).toString(),
                audioStartedAtMs = startResult.audioStartedAtMs,
                audioStartedAtSource = "recorder",
                syncPoints = listOf(initialSync),
            ),
        )
        store.saveRecording(rec)
        emitState(rec)
        rec
    }

    suspend fun stopRecording(id: String): RecordingDto = stateMutex.withLock {
        val rec = store.getRecording(id) ?: throw notFound("Recording $id not found.")
        if (rec.state != "recording") {
            throw ApiException(
                statusCode = 409,
                code = "wrong_state",
                message = "Recording $id is not currently recording (state=${rec.state}).",
                details = buildJsonObject { put("state", rec.state) },
            )
        }

        val stoppedAt = clock.nowIso()
        val isLive = capture.activeRecordingId() == id
        val finalDuration: Double
        val sampleCount: Long
        val updatedSyncPoints: List<SyncPointDto>

        if (isLive) {
            val res = capture.stopCapture(id)
            finalDuration = res.durationSec
            sampleCount = res.sampleCount
            updatedSyncPoints = rec.clock.syncPoints.orEmpty() + res.finalSyncPoint
        } else {
            // Orphan recovery
            finalDuration = capture.repairOrphanWav(id)
            sampleCount = (finalDuration * 16000.0).toLong()
            updatedSyncPoints = rec.clock.syncPoints.orEmpty() + SyncPointDto(clock.nowMs(), finalDuration)
        }

        if (sampleCount <= 0L) {
            val failed = rec.copy(
                state = "failed",
                stoppedAt = stoppedAt,
                durationSec = 0.0,
                errorMessage = "No audio samples were captured. Check Android microphone permission.",
                clock = rec.clock.copy(syncPoints = updatedSyncPoints),
            )
            store.saveRecording(failed)
            emitState(failed)
            events.emit(
                "error",
                WireJson.encodeToString(
                    ErrorEvent(
                        recordingId = id,
                        error = SseErrorPayload("capture_failed", failed.errorMessage!!),
                    ),
                ),
            )
            return@withLock failed
        }

        val wantAnalyze = rec.transcribe == "onStop"
        val nextState = if (wantAnalyze && engine.isReady()) "analyzing" else "stopped"
        val updated = rec.copy(
            state = nextState,
            stoppedAt = stoppedAt,
            durationSec = finalDuration,
            errorMessage = if (wantAnalyze && !engine.isReady()) "On-device models are not downloaded yet." else null,
            clock = rec.clock.copy(syncPoints = updatedSyncPoints),
        )
        store.saveRecording(updated)
        emitState(updated)

        if (nextState == "analyzing") {
            enqueueAnalysis(id)
        }
        updated
    }

    suspend fun triggerTranscribe(id: String): RecordingDto = stateMutex.withLock {
        val rec = store.getRecording(id) ?: throw notFound("Recording $id not found.")
        if (rec.state !in setOf("stopped", "failed", "empty")) {
            throw ApiException(
                statusCode = 409,
                code = "wrong_state",
                message = "Recording $id cannot be transcribed in state ${rec.state}.",
                details = buildJsonObject { put("state", rec.state) },
            )
        }
        if (!rec.hasAudio || !store.audioFileFor(id).exists()) {
            throw ApiException(
                statusCode = 409,
                code = "wrong_state",
                message = "Audio for recording $id has been deleted.",
                details = buildJsonObject {
                    put("state", rec.state)
                    put("reason", "audio_deleted")
                },
            )
        }
        if (!engine.isReady()) {
            throw ApiException(
                statusCode = 503,
                code = "models_unavailable",
                message = "On-device ASR/diarization models are not downloaded yet.",
            )
        }
        val updated = rec.copy(state = "analyzing", errorMessage = null, progress = null)
        store.saveRecording(updated)
        emitState(updated)
        enqueueAnalysis(id)
        updated
    }

    fun listRecordings(clientRef: String?, state: String?, limitRaw: Int?, before: String?): RecordingsListResponse {
        val limit = (limitRaw ?: 20).coerceIn(1, 200)
        val rows = store.listRecordings(clientRef = clientRef, state = state, limit = limit + 1, beforeIso = before)
        val hasMore = rows.size > limit
        val page = rows.take(limit).map { it.withoutSyncPoints() }
        val nextBefore = if (hasMore) page.lastOrNull()?.createdAt else null
        return RecordingsListResponse(recordings = page, nextBefore = nextBefore)
    }

    fun getRecording(id: String): RecordingDto =
        store.getRecording(id) ?: throw notFound("Recording $id not found.")

    suspend fun patchRecording(id: String, hasTitle: Boolean, title: String?, hasClientMeta: Boolean, clientMeta: JsonElement?): RecordingDto =
        stateMutex.withLock {
            val rec = store.getRecording(id) ?: throw notFound("Recording $id not found.")
            val fields = mutableListOf<JsonObject>()
            var nextTitle = rec.title
            if (hasTitle) {
                val t = title?.trim() ?: ""
                if (t.isEmpty() || t.length > 200) {
                    fields.add(fieldErr("title", "title must be 1..200 characters"))
                } else {
                    nextTitle = t
                }
            }
            var nextMeta = rec.clientMeta
            if (hasClientMeta) {
                when (clientMeta) {
                    null, JsonNull -> nextMeta = null
                    is JsonObject -> {
                        if (WireJson.encodeToString(clientMeta).toByteArray().size > 4096) {
                            fields.add(fieldErr("clientMeta", "clientMeta must be at most 4 KiB"))
                        } else {
                            nextMeta = clientMeta
                        }
                    }
                    else -> fields.add(fieldErr("clientMeta", "clientMeta must be a JSON object or null"))
                }
            }
            if (fields.isNotEmpty()) {
                throw ApiException(
                    statusCode = 422,
                    code = "validation_failed",
                    message = "Invalid patch recording request.",
                    details = buildJsonObject { put("fields", JsonArray(fields)) },
                )
            }
            val updated = rec.copy(title = nextTitle, clientMeta = nextMeta)
            store.saveRecording(updated)
            emitState(updated)
            updated
        }

    fun getTranscript(id: String): TranscriptResponse {
        val rec = store.getRecording(id) ?: throw notFound("Recording $id not found.")
        if (rec.state == "recording" || rec.state == "analyzing") {
            throw ApiException(
                statusCode = 409,
                code = "not_ready",
                message = "Transcript is not ready while recording is ${rec.state}.",
                details = buildJsonObject { put("state", rec.state) },
            )
        }
        val segments = store.listSegments(id)
        val speakerMap = store.listStoredSpeakers().associateBy { it.id }
        val segDtos = segments.map { seg ->
            TranscriptSegmentDto(
                id = seg.id,
                start = seg.start,
                end = seg.end,
                speakerId = seg.speakerId,
                speakerLabel = speakerMap[seg.speakerId]?.label,
                text = seg.text,
                confidence = seg.confidence,
                channel = null,
                bleed = false,
            )
        }
        val spkStats = segments.groupBy { it.speakerId }.map { (spkId, segs) ->
            TranscriptSpeakerDto(
                id = spkId,
                label = speakerMap[spkId]?.label,
                segmentCount = segs.size,
                speechSec = segs.sumOf { (it.end - it.start).coerceAtLeast(0.0) },
                channel = null,
            )
        }
        return TranscriptResponse(
            recording = rec,
            transcript = TranscriptDocument(
                recordingId = rec.id,
                title = rec.title,
                language = rec.language,
                durationSec = rec.durationSec,
                createdAt = rec.createdAt,
                speakers = spkStats,
                segments = segDtos,
            ),
        )
    }

    suspend fun deleteAudio(id: String): RecordingDto = stateMutex.withLock {
        val rec = store.getRecording(id) ?: throw notFound("Recording $id not found.")
        if (rec.state == "recording" || rec.state == "analyzing") {
            throw ApiException(
                statusCode = 409,
                code = "wrong_state",
                message = "Cannot delete audio while recording is ${rec.state}.",
                details = buildJsonObject { put("state", rec.state) },
            )
        }
        val updated = store.deleteRecordingAudio(id, clock.nowIso()) ?: throw notFound("Recording $id not found.")
        emitState(updated)
        updated
    }

    suspend fun deleteRecording(id: String, confirm: Boolean) = stateMutex.withLock {
        if (!confirm) {
            throw ApiException(
                statusCode = 422,
                code = "validation_failed",
                message = "DELETE /v1/recordings/{id} requires ?confirm=true.",
                details = buildJsonObject {
                    put("fields", JsonArray(listOf(fieldErr("confirm", "must be true"))))
                },
            )
        }
        val rec = store.getRecording(id) ?: throw notFound("Recording $id not found.")
        if (rec.state == "recording" || rec.state == "analyzing") {
            throw ApiException(
                statusCode = 409,
                code = "wrong_state",
                message = "Cannot delete recording while state is ${rec.state}.",
                details = buildJsonObject { put("state", rec.state) },
            )
        }
        store.deleteRecording(id)
    }

    fun listSpeakers(): List<SpeakerDto> = store.listSpeakers()

    fun patchSpeaker(id: String, hasLabel: Boolean, label: String?, hasNotes: Boolean, notes: String?): SpeakerDto {
        val fields = mutableListOf<JsonObject>()
        if (hasLabel && label != null && label.length > 100) {
            fields.add(fieldErr("label", "label must be at most 100 characters"))
        }
        if (hasNotes && notes != null && notes.length > 2000) {
            fields.add(fieldErr("notes", "notes must be at most 2000 characters"))
        }
        if (fields.isNotEmpty()) {
            throw ApiException(
                statusCode = 422,
                code = "validation_failed",
                message = "Invalid speaker update.",
                details = buildJsonObject { put("fields", JsonArray(fields)) },
            )
        }
        return store.updateSpeaker(id, hasLabel, label, hasNotes, notes) ?: throw notFound("Speaker $id not found.")
    }

    fun mergeSpeaker(fromId: String, intoId: String): SpeakerDto {
        if (fromId == intoId || intoId.isBlank()) {
            throw ApiException(
                statusCode = 422,
                code = "validation_failed",
                message = "Target speaker 'into' must be a different speaker id.",
                details = buildJsonObject {
                    put("fields", JsonArray(listOf(fieldErr("into", "must differ from source speaker"))))
                },
            )
        }
        return store.mergeSpeaker(fromId, intoId) ?: throw notFound("Speaker $fromId or $intoId not found.")
    }

    private fun enqueueAnalysis(recordingId: String) {
        scope.launch(analysisDispatcher) {
            val rec = store.getRecording(recordingId) ?: return@launch
            val audioFile = store.audioFileFor(recordingId)
            try {
                var lastProgressEmitMs = 0L
                val result = engine.analyze(
                    recording = rec,
                    audioFile = audioFile,
                    existingSpeakers = store.listStoredSpeakers(),
                    onProgress = { step, fraction ->
                        val now = clock.nowMs()
                        if (now - lastProgressEmitMs >= 900L || fraction == 1.0) {
                            lastProgressEmitMs = now
                            val prog = ProgressDto(step = step, fraction = fraction, t = now)
                            store.getRecording(recordingId)?.let { cur ->
                                store.saveRecording(cur.copy(progress = prog))
                            }
                            events.emit(
                                "progress",
                                WireJson.encodeToString(ProgressEvent(recordingId, now, step, fraction)),
                            )
                        }
                    },
                )
                result.newSpeakers.forEach { store.upsertSpeaker(it) }
                store.replaceSegments(recordingId, result.segments)
                val finalState = if (result.segments.isEmpty()) "empty" else "done"
                var updated = (store.getRecording(recordingId) ?: rec).copy(
                    state = finalState,
                    progress = null,
                    errorMessage = null,
                )
                store.saveRecording(updated)
                if (updated.deleteAudioWhenDone) {
                    updated = store.deleteRecordingAudio(recordingId, clock.nowIso()) ?: updated
                }
                emitState(updated)
                events.emit(
                    "ready",
                    WireJson.encodeToString(ReadyEvent(recordingId, finalState, result.segments.size)),
                )
            } catch (t: Throwable) {
                val failed = (store.getRecording(recordingId) ?: rec).copy(
                    state = "failed",
                    progress = null,
                    errorMessage = t.message ?: "Analysis failed.",
                )
                store.saveRecording(failed)
                emitState(failed)
                events.emit(
                    "error",
                    WireJson.encodeToString(
                        ErrorEvent(recordingId, SseErrorPayload("internal", failed.errorMessage!!)),
                    ),
                )
            }
        }
    }

    private fun findOrphans(activeId: String?): List<RecordingDto> =
        store.listRecordings(state = "recording", limit = 200).filter { it.id != activeId }

    private fun emitState(rec: RecordingDto) {
        events.emit("state", WireJson.encodeToString(StateEvent(rec.withoutSyncPoints())))
    }

    private fun nextId(prefix: String): String {
        val bytes = ByteArray(6).also { random.nextBytes(it) }
        return prefix + bytes.joinToString("") { "%02x".format(it) }
    }

    private fun notFound(msg: String) = ApiException(404, "not_found", msg)

    private fun fieldErr(field: String, message: String) = buildJsonObject {
        put("field", JsonPrimitive(field))
        put("message", JsonPrimitive(message))
    }

    companion object {
        const val MIN_FREE_BYTES: Long = 2L * 1024 * 1024 * 1024
    }
}
