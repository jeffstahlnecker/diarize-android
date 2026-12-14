package dev.stahlnecker.diarize.core

import dev.stahlnecker.diarize.core.events.SseEventBus
import dev.stahlnecker.diarize.core.http.DEFAULT_PORT
import dev.stahlnecker.diarize.core.http.installDiarizeApi
import dev.stahlnecker.diarize.core.model.CapabilitiesResponse
import dev.stahlnecker.diarize.core.model.ErrorEnvelope
import dev.stahlnecker.diarize.core.model.HealthResponse
import dev.stahlnecker.diarize.core.model.InputDeviceInfo
import dev.stahlnecker.diarize.core.model.PairResponse
import dev.stahlnecker.diarize.core.model.RecordingDto
import dev.stahlnecker.diarize.core.model.RecordingsListResponse
import dev.stahlnecker.diarize.core.model.SpeakerDto
import dev.stahlnecker.diarize.core.model.SpeakersListResponse
import dev.stahlnecker.diarize.core.model.StoredSegment
import dev.stahlnecker.diarize.core.model.StoredSpeaker
import dev.stahlnecker.diarize.core.model.SyncPointDto
import dev.stahlnecker.diarize.core.model.TranscriptResponse
import dev.stahlnecker.diarize.core.model.WireJson
import dev.stahlnecker.diarize.core.ports.AnalysisResult
import dev.stahlnecker.diarize.core.ports.AudioCapturePort
import dev.stahlnecker.diarize.core.ports.AudioDeviceProvider
import dev.stahlnecker.diarize.core.ports.CaptureStartResult
import dev.stahlnecker.diarize.core.ports.CaptureStopResult
import dev.stahlnecker.diarize.core.ports.Clock
import dev.stahlnecker.diarize.core.ports.DiarizationEngine
import dev.stahlnecker.diarize.core.ports.InMemoryArchiveStore
import dev.stahlnecker.diarize.core.security.SecurityManager
import dev.stahlnecker.diarize.core.service.DiarizeCoordinator
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.serialization.decodeFromString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

private class FakeClock(var now: Long = 1_763_146_500_000L) : Clock {
    override fun nowMs(): Long = now
}

private class FakeCapture(private val store: InMemoryArchiveStore, private val clock: FakeClock) : AudioCapturePort {
    private var active: String? = null
    override suspend fun startCapture(
        recordingId: String,
        micDeviceUID: String?,
        onLevel: (Double) -> Unit,
        onSyncPoint: (SyncPointDto) -> Unit,
    ): CaptureStartResult {
        active = recordingId
        val file = store.audioFileFor(recordingId)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(32000))
        onLevel(0.42)
        return CaptureStartResult(audioStartedAtMs = clock.nowMs(), audioFile = file)
    }

    override suspend fun stopCapture(recordingId: String): CaptureStopResult {
        active = null
        return CaptureStopResult(
            durationSec = 12.5,
            sampleCount = 200_000L,
            finalSyncPoint = SyncPointDto(clock.nowMs() + 12_500L, 12.5),
        )
    }

    override suspend fun repairOrphanWav(recordingId: String): Double = 5.0
    override fun activeRecordingId(): String? = active
}

private class FakeEngine(var ready: Boolean = true) : DiarizationEngine {
    override fun isReady(): Boolean = ready
    override suspend fun analyze(
        recording: RecordingDto,
        audioFile: File,
        existingSpeakers: List<StoredSpeaker>,
        onProgress: (String, Double?) -> Unit,
    ): AnalysisResult {
        onProgress("Diarizing", 0.5)
        val spk1 = StoredSpeaker(id = "spk_aaa111", label = null, notes = null, createdAt = recording.createdAt)
        val spk2 = StoredSpeaker(id = "spk_bbb222", label = null, notes = null, createdAt = recording.createdAt)
        val segs = listOf(
            StoredSegment(1, recording.id, 0.5, 4.0, spk1.id, "Willkommen in der Mühle.", 0.94),
            StoredSegment(2, recording.id, 4.2, 8.0, spk2.id, "I roll for perception.", 0.91),
        )
        onProgress("Done", 1.0)
        return AnalysisResult(segments = segs, newSpeakers = listOf(spk1, spk2))
    }
}

private object FakeDevices : AudioDeviceProvider {
    override fun listInputDevices() = listOf(
        InputDeviceInfo(uid = "builtin-mic", name = "Samsung S26 Mic", isDefault = true, channels = 1, nominalSampleRate = 16000),
    )
}

class DiarizeHttpContractTest {
    private val allowedOrigin = "https://dnd.tailnet.ts.net"
    private val secondAllowedOrigin = "https://dnd-dev.tailnet.ts.net"

    private fun buildEnv(freeBytes: Long = 20L * 1024 * 1024 * 1024, engineReady: Boolean = true): Triple<DiarizeCoordinator, SecurityManager, FakeClock> {
        val clock = FakeClock()
        val store = InMemoryArchiveStore(fakeFreeBytes = { freeBytes })
        store.setAllowedOrigins(setOf(allowedOrigin, secondAllowedOrigin))
        val capture = FakeCapture(store, clock)
        val engine = FakeEngine(ready = engineReady)
        val bus = SseEventBus()
        val coordinator = DiarizeCoordinator(store, capture, engine, FakeDevices, clock, bus)
        val security = SecurityManager(store, clock)
        return Triple(coordinator, security, clock)
    }

    @Test
    fun `rejects non-loopback Host and disallowed Origin without CORS, approves PNA preflight`() = testApplication {
        val (coord, sec, _) = buildEnv()
        application { installDiarizeApi(coord, sec, DEFAULT_PORT) }

        // Non-loopback host -> 403 invalid_host
        val badHost = client.get("/v1/health") {
            header(HttpHeaders.Host, "evil.example.com:$DEFAULT_PORT")
        }
        assertEquals(HttpStatusCode.Forbidden, badHost.status)
        assertEquals("invalid_host", WireJson.decodeFromString<ErrorEnvelope>(badHost.bodyAsText()).error.code)

        // Disallowed origin -> 403 forbidden_origin with NO CORS header
        val badOrigin = client.get("/v1/health") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Origin, "https://attacker.example")
        }
        assertEquals(HttpStatusCode.Forbidden, badOrigin.status)
        assertNull(badOrigin.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals("forbidden_origin", WireJson.decodeFromString<ErrorEnvelope>(badOrigin.bodyAsText()).error.code)

        // Origin: null -> 403
        val nullOrigin = client.get("/v1/health") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Origin, "null")
        }
        assertEquals(HttpStatusCode.Forbidden, nullOrigin.status)

        // Allowed origin PNA preflight -> 204 + Access-Control-Allow-Private-Network: true
        val preflight = client.options("/v1/capabilities") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Origin, allowedOrigin)
            header("Access-Control-Request-Private-Network", "true")
        }
        assertEquals(HttpStatusCode.NoContent, preflight.status)
        assertEquals(allowedOrigin, preflight.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals("true", preflight.headers["Access-Control-Allow-Private-Network"])
    }

    @Test
    fun `pairing rate limits after 5 wrong codes, binds token to origin, and supports revoke`() = testApplication {
        val (coord, sec, clock) = buildEnv()
        application { installDiarizeApi(coord, sec, DEFAULT_PORT) }

        // Health before pairing -> paired=false
        val h0 = client.get("/v1/health") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header("X-Request-Id", "req-custom-1")
        }
        assertEquals(HttpStatusCode.OK, h0.status)
        assertEquals("req-custom-1", h0.headers["X-Request-Id"])
        assertFalse(WireJson.decodeFromString<HealthResponse>(h0.bodyAsText()).paired)

        // 4 wrong codes -> 403, 5th -> 429 with Retry-After: 60
        repeat(4) {
            val r = client.post("/v1/pair") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                contentType(ContentType.Application.Json)
                setBody("""{"code":"000-000","clientName":"DM Cockpit"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, r.status)
            assertEquals("pairing_code_invalid", WireJson.decodeFromString<ErrorEnvelope>(r.bodyAsText()).error.code)
        }
        val fifth = client.post("/v1/pair") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            contentType(ContentType.Application.Json)
            setBody("""{"code":"000-000","clientName":"DM Cockpit"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, fifth.status)
        assertEquals("60", fifth.headers[HttpHeaders.RetryAfter])
        assertEquals("pairing_rate_limited", WireJson.decodeFromString<ErrorEnvelope>(fifth.bodyAsText()).error.code)

        // Advance clock past rate limit window and pair with current valid code from allowedOrigin
        clock.now += 61_000L
        val validCode = sec.currentPairingCode().code
        val pairRes = client.post("/v1/pair") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Origin, allowedOrigin)
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$validCode","clientName":"DM Cockpit S26"}""")
        }
        assertEquals(HttpStatusCode.OK, pairRes.status)
        val paired = WireJson.decodeFromString<PairResponse>(pairRes.bodyAsText())
        assertTrue(paired.token.startsWith("dz_"))

        // Using token from secondAllowedOrigin -> 403 forbidden_origin WITH CORS header
        val crossOrigin = client.get("/v1/capabilities") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Origin, secondAllowedOrigin)
            header(HttpHeaders.Authorization, "Bearer ${paired.token}")
        }
        assertEquals(HttpStatusCode.Forbidden, crossOrigin.status)
        assertEquals(secondAllowedOrigin, crossOrigin.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals("forbidden_origin", WireJson.decodeFromString<ErrorEnvelope>(crossOrigin.bodyAsText()).error.code)

        // Revoke token -> subsequent call is 401 unauthorized
        val revoke = client.delete("/v1/pair") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Origin, allowedOrigin)
            header(HttpHeaders.Authorization, "Bearer ${paired.token}")
        }
        assertEquals(HttpStatusCode.OK, revoke.status)

        val afterRevoke = client.get("/v1/capabilities") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Origin, allowedOrigin)
            header(HttpHeaders.Authorization, "Bearer ${paired.token}")
        }
        assertEquals(HttpStatusCode.Unauthorized, afterRevoke.status)
        assertEquals("Bearer", afterRevoke.headers[HttpHeaders.WWWAuthenticate])
    }

    @Test
    fun `full recording, analysis, transcript, speaker rename and merge, audio delete and confirm delete`() = testApplication {
        val (coord, sec, _) = buildEnv()
        application { installDiarizeApi(coord, sec, DEFAULT_PORT) }

        val code = sec.currentPairingCode().code
        val pairRes = client.post("/v1/pair") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$code","clientName":"Test"}""")
        }
        val token = WireJson.decodeFromString<PairResponse>(pairRes.bodyAsText()).token

        // Capabilities
        val capRes = client.get("/v1/capabilities") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, capRes.status)
        val caps = WireJson.decodeFromString<CapabilitiesResponse>(capRes.bodyAsText())
        assertEquals(listOf("mic"), caps.sources)
        assertEquals(1, caps.inputDevices.size)

        // Start recording -> 201
        val startRes = client.post("/v1/recordings") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Die schiefe Mühle","language":"de","clientRef":"dnd#s1"}""")
        }
        assertEquals(HttpStatusCode.Created, startRes.status)
        val rec = WireJson.decodeFromString<RecordingDto>(startRes.bodyAsText())
        assertEquals("recording", rec.state)
        assertNotNull(rec.clock.syncPoints)

        // Second start -> 409 conflict_recording_active
        val conflict = client.post("/v1/recordings") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Second"}""")
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals("conflict_recording_active", WireJson.decodeFromString<ErrorEnvelope>(conflict.bodyAsText()).error.code)

        // Transcript while recording -> 409 not_ready
        val notReady = client.get("/v1/recordings/${rec.id}/transcript") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.Conflict, notReady.status)
        assertEquals("not_ready", WireJson.decodeFromString<ErrorEnvelope>(notReady.bodyAsText()).error.code)

        // Stop -> 202 analyzing -> completes to done
        val stopRes = client.post("/v1/recordings/${rec.id}/stop") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.Accepted, stopRes.status)

        // Poll briefly for async serialized analysis job
        var finalState = ""
        repeat(30) {
            val poll = client.get("/v1/recordings/${rec.id}") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            finalState = WireJson.decodeFromString<RecordingDto>(poll.bodyAsText()).state
            if (finalState == "done") return@repeat
            delay(25)
        }
        assertEquals("done", finalState)

        // Transcript -> 200 with 2 segments & 2 speakers
        val trRes = client.get("/v1/recordings/${rec.id}/transcript") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, trRes.status)
        val tr = WireJson.decodeFromString<TranscriptResponse>(trRes.bodyAsText())
        assertEquals(2, tr.transcript.segments.size)
        assertEquals(2, tr.transcript.speakers.size)

        // List recordings omits clock.syncPoints
        val listRes = client.get("/v1/recordings?clientRef=dnd%23s1") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        val list = WireJson.decodeFromString<RecordingsListResponse>(listRes.bodyAsText())
        assertEquals(1, list.recordings.size)
        assertNull(list.recordings.first().clock.syncPoints)

        // Rename speaker + merge speakers
        val patchSpk = client.patch("/v1/speakers/spk_aaa111") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"label":"Jeff (DM)","notes":"Host"}""")
        }
        assertEquals(HttpStatusCode.OK, patchSpk.status)
        assertEquals("Jeff (DM)", WireJson.decodeFromString<SpeakerDto>(patchSpk.bodyAsText()).label)

        val mergeSpk = client.post("/v1/speakers/spk_bbb222/merge") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"into":"spk_aaa111"}""")
        }
        assertEquals(HttpStatusCode.OK, mergeSpk.status)
        val spks = WireJson.decodeFromString<SpeakersListResponse>(
            client.get("/v1/speakers") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                header(HttpHeaders.Authorization, "Bearer $token")
            }.bodyAsText(),
        ).speakers
        assertEquals(1, spks.size)
        assertEquals(2, spks.first().segmentCount)

        // Delete audio keeps recording; delete recording without confirm=true -> 422; with confirm=true -> 200
        val delAudio = client.delete("/v1/recordings/${rec.id}/audio") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, delAudio.status)
        assertFalse(WireJson.decodeFromString<RecordingDto>(delAudio.bodyAsText()).hasAudio)

        val delNoConfirm = client.delete("/v1/recordings/${rec.id}") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, delNoConfirm.status)

        val delConfirm = client.delete("/v1/recordings/${rec.id}?confirm=true") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, delConfirm.status)
    }

    @Test
    fun `enforces 2 GiB storage guard (507) and 64 KiB JSON body cap (413)`() = testApplication {
        val (coord, sec, _) = buildEnv(freeBytes = 512L * 1024 * 1024)
        application { installDiarizeApi(coord, sec, DEFAULT_PORT) }

        val code = sec.currentPairingCode().code
        val token = WireJson.decodeFromString<PairResponse>(
            client.post("/v1/pair") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                contentType(ContentType.Application.Json)
                setBody("""{"code":"$code","clientName":"Test"}""")
            }.bodyAsText(),
        ).token

        val lowDisk = client.post("/v1/recordings") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Low Disk"}""")
        }
        assertEquals(HttpStatusCode.InsufficientStorage, lowDisk.status)
        assertEquals("insufficient_storage", WireJson.decodeFromString<ErrorEnvelope>(lowDisk.bodyAsText()).error.code)

        val hugeBody = "{\"title\":\"" + "a".repeat(70_000) + "\"}"
        val tooBig = client.post("/v1/recordings") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(hugeBody)
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, tooBig.status)
        assertEquals("payload_too_large", WireJson.decodeFromString<ErrorEnvelope>(tooBig.bodyAsText()).error.code)
    }

    @Test
    fun `honors deleteAudioWhenDone, surfaces 503 models_unavailable, and recovers orphans`() = testApplication {
        val (coord, sec, _) = buildEnv(engineReady = true)
        application { installDiarizeApi(coord, sec, DEFAULT_PORT) }

        val code = sec.currentPairingCode().code
        val token = WireJson.decodeFromString<PairResponse>(
            client.post("/v1/pair") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                contentType(ContentType.Application.Json)
                setBody("""{"code":"$code","clientName":"Test"}""")
            }.bodyAsText(),
        ).token

        // 1. deleteAudioWhenDone=true deletes raw audio automatically once analysis finishes
        val started = WireJson.decodeFromString<RecordingDto>(
            client.post("/v1/recordings") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Auto-clean","deleteAudioWhenDone":true}""")
            }.bodyAsText(),
        )
        client.post("/v1/recordings/${started.id}/stop") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        var doneRec: RecordingDto? = null
        repeat(30) {
            val r = WireJson.decodeFromString<RecordingDto>(
                client.get("/v1/recordings/${started.id}") {
                    header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                    header(HttpHeaders.Authorization, "Bearer $token")
                }.bodyAsText(),
            )
            if (r.state == "done") {
                doneRec = r
                return@repeat
            }
            delay(25)
        }
        assertNotNull(doneRec)
        assertFalse(doneRec!!.hasAudio)
        assertNotNull(doneRec!!.audioDeletedAt)

        // 2. Orphan recording left in 'recording' state blocks new starts (409) until stopped
        val orphan = started.copy(id = "rec_orphan123456", state = "recording", hasAudio = true, audioDeletedAt = null, transcribe = "manual")
        coord.store.saveRecording(orphan)
        val caps = WireJson.decodeFromString<CapabilitiesResponse>(
            client.get("/v1/capabilities") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                header(HttpHeaders.Authorization, "Bearer $token")
            }.bodyAsText(),
        )
        assertEquals(listOf("rec_orphan123456"), caps.orphans.map { it.id })

        val blocked = client.post("/v1/recordings") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Blocked by orphan"}""")
        }
        assertEquals(HttpStatusCode.Conflict, blocked.status)

        val recovered = client.post("/v1/recordings/rec_orphan123456/stop") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.Accepted, recovered.status)
        assertEquals("stopped", WireJson.decodeFromString<RecordingDto>(recovered.bodyAsText()).state)
    }

    @Test
    fun `returns 503 models_unavailable when manual transcribe is triggered without models`() = testApplication {
        val (coord, sec, _) = buildEnv(engineReady = false)
        application { installDiarizeApi(coord, sec, DEFAULT_PORT) }

        val code = sec.currentPairingCode().code
        val token = WireJson.decodeFromString<PairResponse>(
            client.post("/v1/pair") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                contentType(ContentType.Application.Json)
                setBody("""{"code":"$code","clientName":"Test"}""")
            }.bodyAsText(),
        ).token

        val started = WireJson.decodeFromString<RecordingDto>(
            client.post("/v1/recordings") {
                header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"title":"No models yet","transcribe":"manual"}""")
            }.bodyAsText(),
        )
        client.post("/v1/recordings/${started.id}/stop") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        val tr = client.post("/v1/recordings/${started.id}/transcribe") {
            header(HttpHeaders.Host, "127.0.0.1:$DEFAULT_PORT")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, tr.status)
        assertEquals("models_unavailable", WireJson.decodeFromString<ErrorEnvelope>(tr.bodyAsText()).error.code)
    }
}
