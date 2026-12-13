---
id: SPEC-diarize-android
companions:
  - ARCHITECTURE-SPINE.md
sources: []
---

> **Canonical contract.** This SPEC and the files in `companions:` are the complete, preservation-validated contract for what to build, test, and validate.

# Diarize Android — Offline On-Device Companion for DM Cockpit

## Why

Running D&D sessions on a Samsung Galaxy S26 (DeX + monitor or XREAL glasses) with the DM Cockpit PWA cannot perform multi-hour German/English speaker diarization inside the mobile browser due to WASM memory limits, lack of NPU access, and Android background tab suspension, while `diarize-dnd` is macOS/CoreML-only. A native Android companion app that runs locally on the S26 and exposes the exact `diarize serve` v1 HTTP API on `127.0.0.1:47653` enables a completely self-contained, offline, travel-ready S26 DM kit with zero changes to the DM Cockpit client.

## Capabilities

- **CAP-1** — Loopback HTTP API v1 Server
  - **intent:** The app exposes the `diarize serve` v1 HTTP API on `http://127.0.0.1:47653` (configurable port) so the DM Cockpit PWA in Brave on the same device can control recordings, stream live status, read transcripts, and manage speakers without modifying the cockpit client.
  - **success:** Automated JVM HTTP contract tests verify all v1 routes, status codes, JSON envelopes, `X-Request-Id`, CORS, Private Network Access preflight (`Access-Control-Allow-Private-Network: true`), and SSE `GET /v1/events` stream against `diarize-dnd/docs/http-api.md`.
- **CAP-2** — Pairing, Origin Allowlist & Token Security
  - **intent:** The app protects microphone access and transcripts via Host loopback validation, exact-match Origin allowlisting, single-use 6-digit pairing codes (`NNN-NNN`, 5-minute TTL, 5-attempt rate limit), and origin-bound `dz_` bearer tokens stored only as SHA-256 hashes.
  - **success:** Disallowed origins get `403 forbidden_origin` with no CORS headers; cross-origin token use gets `403 forbidden_origin` with CORS; 5 wrong codes return `429 pairing_rate_limited` with `Retry-After: 60`; `DELETE /v1/pair` immediately invalidates the token (`401 unauthorized`).
- **CAP-3** — Reliable Background Microphone Capture
  - **intent:** The app records 16 kHz mono WAV audio from the built-in or connected USB-C microphone inside an Android `FOREGROUND_SERVICE_TYPE_MICROPHONE` service so multi-hour D&D sessions survive screen lock, app switching, and DeX multitasking.
  - **success:** `POST /v1/recordings` returns `201` with `clock.audioStartedAtMs`, emits ~10 Hz `levels` and ~30 s `syncPoints`, finalizes WAV headers on `POST .../stop`, surfaces crashed recordings in `capabilities.orphans`, and rejects starts with `507 insufficient_storage` when under 2 GiB free.
- **CAP-4** — On-Device Model Manager
  - **intent:** The user can download, checksum-verify, inspect storage usage of, and delete the required `sherpa-onnx` ASR and diarization/embedding models directly inside the companion UI.
  - **success:** Downloaded model archives pass SHA-256 verification into app-private storage, `capabilities` reflects model readiness, analysis runs with airplane mode enabled, and missing models return `503 models_unavailable` when analysis is triggered without crashing capture.
- **CAP-5** — Offline Diarization, DE/EN Transcription & Cross-Session Speaker Matching
  - **intent:** After capture stops (`transcribe: "onStop"`) or on `POST /v1/recordings/{id}/transcribe`, the app runs serialized on-device speaker segmentation, voice-embedding matching against the persistent speaker library, and German/English Whisper transcription while streaming `progress` and `ready` SSE events.
  - **success:** A multi-speaker DE/EN recording transitions `recording → analyzing → done` (or `empty` for silence), serves speaker-attributed segments at `GET /v1/recordings/{id}/transcript`, recognizes returning speakers across separate recordings, and honors `PATCH /v1/speakers/{id}`, `POST /v1/speakers/{id}/merge`, and `deleteAudioWhenDone`.
- **CAP-6** — Minimal Companion UI
  - **intent:** A compact Jetpack Compose UI lets the GM configure allowed PWA origins, start/stop the local server, read/refresh the `NNN-NNN` pairing code, grant microphone/notification permissions, view live recording/analysis status, manage models, and revoke paired tokens.
  - **success:** On a Samsung S26 without ADB or terminal access, the GM installs the APK, enters their Tailscale PWA origin, starts the server, pairs Brave's DM Cockpit via the displayed code, and completes a recorded session.
- **CAP-7** — Automated Android CI & Sideloadable APK Artifacts
  - **intent:** GitHub Actions runs Gradle unit and HTTP contract tests on every push/PR and builds an `arm64-v8a` APK artifact for direct sideloading onto the S26.
  - **success:** CI workflow completes `./gradlew testDebugUnitTest assembleDebug` green and publishes `diarize-android-debug.apk`.

## Constraints

- **Wire compatibility:** Every v1 endpoint, error code, header, and JSON field consumed by `jeffstahlnecker/dnd/web/src/platform/diarize/client.ts` must match `jeffstahlnecker/diarize-dnd/docs/http-api.md` verbatim.
- **100% offline processing:** Zero audio or transcript bytes leave the phone; network access is used solely for explicit user-initiated model downloads.
- **Loopback-only binding:** HTTP server binds exclusively to `127.0.0.1` (never `0.0.0.0` or `::1`); no wildcard CORS origins.
- **Single-source mic only in v1:** Android restricts third-party system-audio capture; `capabilities.sources` reports `["mic"]` (phone mic or USB-C mic).
- **APK footprint:** Native `sherpa-onnx` packaging filters to `arm64-v8a` (Samsung S26 ABI).
- **Phased delivery:** Ship and validate a real S26 APK slice (CAP-1, CAP-2, CAP-3, CAP-6, CAP-7) before integrating `sherpa-onnx` ML (CAP-4, CAP-5).

## Non-goals

- In-app transcript reader, synced audio playback scrubber, folders, or FTS5 search UI (transcript review and campaign log import live in the DM Cockpit PWA).
- Multichannel (>1 mic channel) simultaneous capture or system-audio capture.
- MCP server or CLI binary.
- Google Play Store distribution or iOS support.

## Success signal

- A GM running the DM Cockpit PWA in Brave on a Samsung Galaxy S26 (DeX + monitor or XREAL) pairs once with `diarize-android` on `127.0.0.1:47653`, records a German/English D&D session completely offline in the background, stops recording from the Cockpit, and imports speaker-attributed transcript segments into the campaign log with zero cloud calls.

## Assumptions

- Brave on Android permits an `https://` Tailscale PWA origin to call `http://127.0.0.1:47653` when `Access-Control-Allow-Private-Network: true` is returned (verified on real S26 at Story 3 checkpoint).
- `minSdk = 29` (Android 10+) and `compileSdk = targetSdk = 35` cover Samsung Galaxy S26 cleanly with `FOREGROUND_SERVICE_TYPE_MICROPHONE`.
