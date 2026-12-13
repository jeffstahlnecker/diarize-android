---
name: 'diarize-android'
type: architecture-spine
purpose: build-substrate
altitude: feature
paradigm: 'hexagonal (ports-and-adapters)'
scope: 'diarize-android native Android companion app implementing diarize serve v1 HTTP API'
status: final
created: '2026-12-13'
updated: '2026-12-13'
binds: [CAP-1, CAP-2, CAP-3, CAP-4, CAP-5, CAP-6, CAP-7]
sources: [SPEC.md]
companions: []
---

# Architecture Spine — diarize-android

## Design Paradigm

**Hexagonal (Ports & Adapters)** split into two Gradle modules so the entire HTTP v1 API, pairing security, recording state machine, and storage contract are fast-tested on pure JVM in CI without an Android emulator:

- `:core` (pure Kotlin/JVM library) — domain models, v1 wire DTOs, pairing/token/origin security, recording state machine, Ktor CIO HTTP v1 server, SSE event bus, and port interfaces (`ArchiveStore`, `AudioCapturePort`, `DiarizationEngine`, `ModelRepository`, `AudioDeviceProvider`, `Clock`).
- `:app` (Android application) — Android adapters (`ForegroundRecordingService` + `AudioRecord` WAV writer, SQLite/Room `ArchiveStore`, `SherpaOnnxEngine`, `ModelDownloadManager`, `AudioManager` device provider) and minimal Jetpack Compose UI.

## Invariants & Rules

```mermaid
flowchart LR
  UI["app: Compose UI"] --> Service["app: DiarizeForegroundService"]
  Service --> CoreServer["core: Ktor v1 HTTP Server"]
  CoreServer --> CoreDomain["core: State Machine & Security"]
  CoreDomain --> Ports["core: Port Interfaces"]
  Adapters["app: Android Adapters (AudioRecord, SQLite, SherpaOnnx)"] -.implements.-> Ports
```

### AD-1 — Strict Module Boundary (`:core` has zero Android dependencies)

- **Binds:** all
- **Prevents:** Coupling HTTP routing, pairing security, or state transitions to Android `Context`/`Service`, which would block fast JVM contract tests in CI.
- **Rule:** `:core` MUST be a pure `org.jetbrains.kotlin.jvm` module with zero `android.*` imports. Every Android capability enters `:core` through an interface in `core/ports/`.

### AD-2 — Loopback Security Gate Before All Routing

- **Binds:** CAP-1, CAP-2
- **Prevents:** Unauthenticated or cross-site web pages accessing the phone microphone or transcripts over `127.0.0.1`.
- **Rule:** Ktor binds strictly to `host = "127.0.0.1"`. A single Ktor plugin runs before every route in fixed order: (1) `Host` must be `127.0.0.1:<port>` or `localhost:<port>` (`403 invalid_host`), (2) if `Origin` header is present, exact-match against configured allowlist (`403 forbidden_origin`, NO CORS headers; `Origin: null` rejected; `OPTIONS` returns `204` with `Access-Control-Allow-Private-Network: true` when requested), (3) except `GET /v1/health` and `POST /v1/pair`, require `Authorization: Bearer dz_...` matching a stored SHA-256 hash (`401 unauthorized`) and matching the token's issued origin (`403 forbidden_origin` WITH CORS headers).

### AD-3 — Single Active Recording & Serialized Analysis Queue

- **Binds:** CAP-3, CAP-5
- **Prevents:** Concurrent microphone contention, duplicate WAV corruption, or parallel ONNX sessions OOM-killing the phone.
- **Rule:** At most one recording may be in `recording` state at a time (`409 conflict_recording_active` with `details.recordingId` otherwise, including when an unrecovered orphan exists). All diarization/ASR jobs execute strictly one at a time on a single-threaded coroutine dispatcher (`Dispatchers.Default.limitedParallelism(1)`).

### AD-4 — Incremental WAV Capture with Wall-Clock SyncPoints

- **Binds:** CAP-3
- **Prevents:** Losing multi-hour audio on process kill or drifting out of sync with DM Cockpit's session log timeline.
- **Rule:** Capture writes 16 kHz mono 16-bit PCM WAV directly to `<filesDir>/archive/recordings/<id>/mix.wav`, updating the WAV data-size header periodically and on stop. `audioStartedAtMs` is anchored on the first audio buffer; `(wallMs, audioSec)` syncPoints are recorded at 0s, every 30s, and on stop. Any row left in `recording` state on startup whose service is not active is exposed in `capabilities.orphans`; `POST .../stop` repairs its WAV header and transitions it to `analyzing` or `stopped`.

### AD-5 — On-Device Model Isolation & `arm64-v8a` Packaging

- **Binds:** CAP-4, CAP-5, CAP-7
- **Prevents:** Bloated 120 MB APKs, silent cloud fallback, or crash-on-launch when models are not yet downloaded.
- **Rule:** `sherpa-onnx` AAR is packaged with `abiFilters += "arm64-v8a"`. Models live under `<filesDir>/models/<model-id>/` and are never bundled inside the APK. `DiarizationEngine.isReady()` is checked before analysis; missing models fail cleanly with `503 models_unavailable` without preventing audio capture.

### AD-6 — Durable Single-Service Lifecycle on Android

- **Binds:** CAP-1, CAP-3, CAP-6
- **Prevents:** Android Doze / background limits killing the loopback HTTP server or microphone capture while the GM is using Brave.
- **Rule:** A single `DiarizeForegroundService` owns both the Ktor server lifecycle and active `AudioRecord` capture, starting with a persistent notification (`FOREGROUND_SERVICE_TYPE_DATA_SYNC` while idle/serving, promoted to `FOREGROUND_SERVICE_TYPE_MICROPHONE` while recording).

## Consistency Conventions

| Concern | Convention |
| --- | --- |
| Package root | `dev.stahlnecker.diarize` (`core.*`, `app.*`) |
| IDs | Recordings `rec_<12hex>`, Speakers `spk_<12hex>`, Tokens `tok_<8hex>`, Bearer `dz_<43b64url>` |
| Timestamps | ISO-8601 UTC millisecond precision (`Instant.toString()`) paired with `...Ms` epoch millis where specified by v1 API |
| Error envelope | `{"error":{"code":"<snake_case>","message":"<english>","details":{...},"requestId":"<id>"}}` matching `diarize-dnd/docs/http-api.md` |
| Serialization | `kotlinx.serialization.json` with `ignoreUnknownKeys = true`, `encodeDefaults = true`, `explicitNulls = true` |
| JSON body limit | 64 KiB cap on non-upload requests (`413 payload_too_large`) |

## Stack

| Name | Version |
| --- | --- |
| Kotlin | `2.1.20` |
| Android Gradle Plugin (AGP) | `8.9.1` |
| Gradle | `8.11.1` |
| Android SDK | `minSdk 29`, `compileSdk 35`, `targetSdk 35` |
| Ktor Server CIO | `3.1.2` |
| kotlinx.serialization / coroutines | `1.8.0` / `1.10.1` |
| Jetpack Compose BOM | `2025.03.01` |
| SQLite (AndroidX Room / SQLite) | `2.7.0` |
| `sherpa-onnx` Android AAR (Story 4) | latest `1.12.x` release (`arm64-v8a`) |

## Structural Seed

```text
diarize-android/
  .github/workflows/android-ci.yml   # JVM tests + assembleDebug APK upload
  docs/specs/spec-diarize-android/   # BMAD SPEC.md, ARCHITECTURE-SPINE.md, stories.yaml, .memlog.md
  core/                              # Pure Kotlin/JVM: domain, security, Ktor v1 API, SSE, ports, contract tests
  app/                               # Android: DiarizeForegroundService, AudioRecord WAV, Room DB, SherpaOnnx, Compose UI
```

## Capability → Architecture Map

| Capability / Area | Lives in | Governed by |
| --- | --- | --- |
| CAP-1 (HTTP v1 API + SSE) | `core/http/` | AD-1, AD-2 |
| CAP-2 (Pairing, Origin, Tokens) | `core/security/` | AD-1, AD-2 |
| CAP-3 (Foreground WAV Recorder) | `app/audio/`, `app/service/` | AD-3, AD-4, AD-6 |
| CAP-4 (Model Manager) | `app/models/`, `app/ui/` | AD-5 |
| CAP-5 (Diarization + ASR + Speakers) | `app/ml/`, `core/pipeline/` | AD-3, AD-5 |
| CAP-6 (Companion Compose UI) | `app/ui/` | AD-6 |
| CAP-7 (Android CI + APK) | `.github/workflows/android-ci.yml` | AD-1, AD-5 |

## Deferred

- **Multichannel USB audio interfaces:** Deferred beyond v1; `capabilities.features.multichannel` reports `false`.
- **Upload endpoint (`POST /v1/transcriptions`):** Deferred to Story 4/5 after live capture works; `capabilities.features.upload` reports `false` until enabled.
- **Release keystore signing:** Debug APK sideloading is sufficient for S26 testing; Play/release signing deferred until needed.
