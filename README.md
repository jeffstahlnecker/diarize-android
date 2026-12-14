# diarize-android

Offline on-device speaker diarization and German/English transcription companion for **DM Cockpit** on Android (Samsung Galaxy S26 / DeX / XREAL).

Implements the exact **`diarize serve` v1 HTTP API** on `http://127.0.0.1:47653` so the DM Cockpit PWA in Brave talks directly to your phone with zero cloud calls and zero cockpit client changes.

## Features

- **100% offline ML (`sherpa-onnx` v2.0.4, `arm64-v8a`):** Pyannote 3.0 speaker segmentation + 3D-Speaker CamPlus voice embeddings + Whisper Base (German/English/Auto).
- **Cross-session speaker matching:** Voice embeddings persist in local SQLite (and average/normalize when speakers are merged) so returning players keep their identities across sessions.
- **Reliable multi-hour capture:** Android Foreground Service (`dataSync|microphone`) + `PARTIAL_WAKE_LOCK` + optional Samsung battery-optimization exemption + orphan WAV header recovery.
- **USB-C & built-in mics:** Enumerates connected USB-C microphones via `AudioManager`.
- **Loopback security:** Binds strictly to `127.0.0.1`, enforces exact-match Origin allowlist, Private Network Access preflight, single-use 6-digit pairing codes (`NNN-NNN`, 5-attempt rate limit), and SHA-256 origin-bound `dz_` bearer tokens.
- **Phone & Samsung DeX UI:** Responsive 1-column portrait / 2-column DeX Jetpack Compose dashboard.

## Install on Samsung Galaxy S26

1. Download the latest `arm64-v8a` APK from [GitHub Pre-Releases (`latest-debug`)](https://github.com/jeffstahlnecker/diarize-android/releases/tag/latest-debug) and sideload it.
2. Open **Diarize Companion**:
   - Tap **Grant Permissions** (Microphone + Notifications) and **Allow Unrestricted Battery** (recommended for 3+ hour sessions).
   - Tap **Download Models (~245 MB)** once over Wi-Fi.
   - Under **Allowed Browser Origins**, add your DM Cockpit origin (e.g. `https://<host>.ts.net`, no trailing slash).
   - Tap **Start Server**, then **Copy Code**.
3. Open **DM Cockpit** in Brave → **Settings (`⚙`) → Recording (diarize) → On → Open recording** → paste the `NNN-NNN` code.

## Architecture

See [SPEC.md](docs/specs/spec-diarize-android/SPEC.md) and [ARCHITECTURE-SPINE.md](docs/specs/spec-diarize-android/ARCHITECTURE-SPINE.md) (BMAD hexagonal `:core` pure-JVM + `:app` Android adapters).
