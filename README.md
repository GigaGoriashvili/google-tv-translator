# Google TV Live Translator

Real-time Georgian (`ka`) live audio translator for **official YouTube TV** (`com.google.android.youtube.tv`) on Android TV / Google TV (tested on TCL Smart TV Pro / BeyondTV4 / `rtd288o`, Android 11, SDK 30, 32-bit `armeabi-v7a`).

Powered by Google's **`gemini-4-live-translate`** over Gemini Live API (`v1beta` `BidiGenerateContent` WebSocket). Built for zero-configuration, one-button UX for older adults.

## Architecture Highlights

- **Audio capture:** `MediaProjection` + `AudioPlaybackCaptureConfiguration` (16 kHz mono PCM16 LE, 100 ms chunks) with one-time ADB `PROJECT_MEDIA allow` — silent, zero prompt, reboot-persistent on Android 11.
- **Smart ducking + Mute/Volume safety:** `AudioFocusRequest` uses `USAGE_ASSISTANCE_ACCESSIBILITY` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) to duck YouTube post-capture only when real audible Georgian PCM arrives; unducking is tied to `AudioTrack.playbackHeadPosition` (+1.5s silence). Playback uses `USAGE_MEDIA` with `ALLOW_CAPTURE_BY_NONE` + `excludeUid(myUid)` so remote Volume +/- and Mute work normally on TCL Android 11.
- **One-button control:** Global `AccessibilityService` detects long-press (~0.8s) on `KEY_MENU` (`≡`, TCL `keyCode = 4514` / `scanCode = 139`) and displays a non-focusable `TYPE_ACCESSIBILITY_OVERLAY` status pill in Georgian.
- **Ad handling (`AD_PAUSED`):** Calibrated geometric `640×360` `ImageReader` UI-layer detector scoped strictly to `com.google.android.youtube.tv` (overlay-pill excluded, `rootInActiveWindow` fallback, TCL `com.tcl.gamebar` ignored, 2-frame enter/exit hysteresis).
- **Resilience (`v1.0.1`):** Seamless non-overlapping 60-minute `GoAway` WebSocket handoff (`HandoffAudioGate`), exponential backoff reconnect (`1s → 2s → 5s`, max 3), 5-minute `ARMED` inactivity auto-OFF (resets only on real speech/audio), `MediaProjection.onStop` / `onDestroy` state reset guards, and R8-minified Release APK with 0 native `.so` libraries.
- **Lightweight footprint:** Pure Kotlin + Android Views (no Compose or ML bloat) targeting 2 GB RAM TVs (`armeabi-v7a`).

## Roadmap

- **Stage 1 (completed):** Project skeleton & on-device hardware validation probe (`5fcce59`, `9076b09`).
- **Stage 2 (completed):** End-to-end `gemini-4-live-translate` WebSocket MVP (16 kHz → 24 kHz Georgian playback, playout-aware ducking, `OFF / ARMED / TRANSLATING` + 1.8s speech/VAD filter) (`6b17c20`).
- **Stage 3 (completed):** `AD_PAUSED` visual ad detector calibrated on real YouTube TV ad metrics, top-right overlay exclusion, and `rootInActiveWindow` fallback (`6b3275c`).
- **Stage 4 (completed):** Non-overlapping `GoAway` handoff, exponential backoff reconnect, R8-minified Release APK (`1.0.0`), and `-Release` / `-VerifyOnly` deploy tooling.

## Configuration

Add your Google AI Studio API key to the untracked `local.properties` file in the project root:

```properties
sdk.dir=/path/to/Android/Sdk
GEMINI_API_KEY=your_key_here
```

Optionally, configure a custom release keystore in `local.properties` (`RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`). If omitted, `assembleRelease` signs with the local debug key for private sideloading. `local.properties` is excluded by `.gitignore` and never committed.

## Build & Deploy

> **TCL Google TV note (cold reboot verified):** `scripts/deploy-tv.ps1` grants `APP_AUTO_START allow` (required for `TclAppBootManagerImpl` to bind `AccessibilityService`) and adds the package to `TGuardService`'s `mKillWhiteList`. Verified after a full cold reboot: `PROJECT_MEDIA`, `RECORD_AUDIO`, `APP_AUTO_START`, `Doze whitelist`, and `AccessibilityService` binding all persist. `mKillWhiteList` is in-memory only and clears on reboot, so `TGuardService` can kill the process during boot memory pressure — however, Android automatically restarts and rebinds `AccessibilityService` within ~1s (idle PSS ~8.7 MB when `OFF`). Run `-VerifyOnly` anytime to inspect status.

```powershell
# Run unit tests and build Debug + Release APKs
.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease

# Deploy Release APK (recommended)
.\scripts\deploy-tv.ps1 -TvIp <TV_IP> -Release

# Deploy Debug APK
.\scripts\deploy-tv.ps1 -TvIp <TV_IP>

# Read-only health check (e.g., after TV reboot)
.\scripts\deploy-tv.ps1 -TvIp <TV_IP> -VerifyOnly
```
