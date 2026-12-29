# Google TV Live Translator

![Platform](https://img.shields.io/badge/Platform-Android%20TV%20%2F%20Google%20TV-3DDC84?logo=android&logoColor=white)
![SDK](https://img.shields.io/badge/API-29%E2%80%9330-blue)
![Kotlin](https://img.shields.io/badge/Kotlin-Pure%20Views-7F52FF?logo=kotlin&logoColor=white)
![Model](https://img.shields.io/badge/Model-gemini--4--live--translate-4285F4?logo=google&logoColor=white)
![Language](https://img.shields.io/badge/Target-Georgian%20(ka)-DA291C)
![Version](https://img.shields.io/badge/Version-1.0.2-brightgreen)

Real-time **Georgian (`ka`)** speech-to-speech live audio translator for the official **YouTube TV** app (`com.google.android.youtube.tv`) on Android TV / Google TV, powered by Google's **`gemini-4-live-translate`** over the Gemini Live API (`v1beta` `BidiGenerateContent` WebSocket).

Designed for **zero-configuration, one-button operation** by older adults: hold the remote's menu button (`≡`) for ~0.8 seconds to toggle translation on or off, with a compact Georgian status pill overlay and normal remote Volume/Mute behavior.

---

## Features

- **One-Button Remote Control:** Global `AccessibilityService` intercepts long-press (`800 ms`) on `KEY_MENU` (`≡`, including TCL remapped `keyCode = 4514` / `scanCode = 139`) while preserving normal short-press behavior. Displays a non-focusable `TYPE_ACCESSIBILITY_OVERLAY` status pill in Georgian (`თარგმანი ჩაირთო` / `თარგმანი გაითიშა`).
- **Silent Audio Capture:** Uses `MediaProjection` + `AudioPlaybackCaptureConfiguration` (`16 kHz` mono PCM16 LE, `100 ms` chunks) with one-time ADB `PROJECT_MEDIA allow` — no recurring capture prompt on Android 11.
- **Smart Post-Capture Ducking & Remote Safety:** Requests audio focus with `USAGE_ASSISTANCE_ACCESSIBILITY` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) only when real Georgian speech arrives above `AUDIBLE_PEAK_THRESHOLD`. Plays translated audio on `USAGE_MEDIA` with `ALLOW_CAPTURE_BY_NONE` and `excludeUid(myUid)` so remote Volume +/- and Mute work normally on TCL Android 11. Unducking is tied to `AudioTrack.playbackHeadPosition` plus a `1.5 s` silence tail.
- **Instant Lookahead Output AGC & Soft Limiter (`v1.0.2`):** Because `gemini-4-live-translate` can begin phrases noticeably quieter after pauses while mirroring speaker gender/tone, `OutputAgcProcessor` applies chunk-level lookahead with a `~2 ms` click-free ramp on fresh phrases, per-sample smoothed attack/release, a noise-floor gate, and a C1-smooth `tanh` soft limiter to lift quiet starts immediately without clipping or amplifying background noise.
- **Target-Language Echo (`v1.0.2`):** Configures `echoTargetLanguage = true` so Georgian speakers in mixed-language dialogue are echoed consistently in sequence instead of being lost beneath delayed translation and ducked background audio.
- **Visual Ad Handling (`AD_PAUSED`):** Calibrated `640×360` `ImageReader` geometric UI detector scoped strictly to `com.google.android.youtube.tv` (overlay-pill excluded, `rootInActiveWindow` fallback, TCL `com.tcl.gamebar` ignored, 2-frame enter/exit hysteresis) pauses translation during YouTube TV ads.
- **Session Resilience:** Seamless non-overlapping 60-minute `GoAway` WebSocket handoff (`HandoffAudioGate`), exponential backoff reconnect (`1s → 2s → 5s`, max 3 attempts), `45 s` translation silence return-to-`ARMED`, `5 min` `ARMED` inactivity auto-OFF, and `MediaProjection.Callback.onStop` teardown guards.
- **Lightweight Footprint:** Pure Kotlin and Android Views (no Compose, no ML runtime, **0 native `.so` libraries**) targeting 2 GB RAM TVs (`armeabi-v7a`, idle PSS `~8.7 MB` when `OFF`).

---

## Architecture

### Audio & Translation Pipeline

```mermaid
flowchart LR
    YT["YouTube TV Audio<br/>(USAGE_MEDIA)"] --> CAP["AudioCaptureEngine<br/>16 kHz mono PCM16, 100 ms"]
    CAP --> VAD["SpeechVadDetector<br/>+ 2.0 s Pre-roll Buffer"]
    VAD --> WS["GeminiLiveTranslateClient<br/>gemini-4-live-translate (ka)<br/>echoTargetLanguage = true"]
    WS --> GATE["HandoffAudioGate<br/>(GoAway zero-overlap)"]
    GATE --> AGC["OutputAgcProcessor<br/>24 kHz lookahead AGC<br/>+ tanh soft limiter"]
    AGC --> PLAY["PlaybackAndDuckingEngine<br/>USAGE_MEDIA AudioTrack<br/>+ MAY_DUCK Focus"]
    SP["ScreenProbeEngine<br/>640×360 UI Frames"] --> AD["AdVisualDetector<br/>(AD_PAUSED Gate)"]
    AD -.-> WS
```

### Runtime State Machine

```mermaid
stateDiagram-v2
    [*] --> OFF
    OFF --> ARMED: "Long-press MENU (800 ms)"
    ARMED --> OFF: "Long-press MENU or 5 min inactivity"
    ARMED --> TRANSLATING: "1.8 s sustained speech (VAD)"
    TRANSLATING --> ARMED: "45 s silence timeout"
    TRANSLATING --> AD_PAUSED: "YouTube ad detected (2 frames)"
    AD_PAUSED --> ARMED: "Ad ended (2 frames) or left YouTube TV"
    TRANSLATING --> OFF: "Long-press MENU / fatal error / projection stop"
    AD_PAUSED --> OFF: "Long-press MENU / projection stop"
```

### Key Audio & DSP Parameters

| Component | Parameter | Value | Purpose |
|---|---|---|---|
| `AudioCaptureEngine` | Sample rate / chunk | `16,000 Hz` mono / `100 ms` | Input PCM16 LE stream (`3,200` bytes/chunk) |
| `SpeechVadDetector` | `triggerDurationMs` | `1,800 ms` | Avoids opening WS sessions on YouTube auto-previews |
| `LiveTranslationController` | `PRE_ROLL_CHUNKS` | `20` (`2.0 s`) | Preserves speech onset while WS connects |
| `LiveTranslationController` | `TRANSLATING_SILENCE_TIMEOUT_MS` | `45,000 ms` | Graceful return to `ARMED` when paused |
| `LiveTranslationController` | `ARMED_INACTIVITY_TIMEOUT_MS` | `300,000 ms` (`5 min`) | Auto-OFF when no real speech/audio occurs |
| `GeminiLiveTranslateClient` | `targetLanguageCode` / `echoTargetLanguage` | `"ka"` / `true` | Georgian output; preserves Georgian dialogue turns |
| `PlaybackAndDuckingEngine` | `OUTPUT_SAMPLE_RATE_HZ` | `24,000 Hz` mono | Gemini output PCM16 LE playback |
| `PlaybackAndDuckingEngine` | `AUDIBLE_PEAK_THRESHOLD` | `180` | Ignores near-silent startup peaks while triggering early |
| `PlaybackAndDuckingEngine` | `STREAM_UNDUCK_SILENCE_MS` | `1,500 ms` | Post-playout silence before releasing audio focus |
| `OutputAgcProcessor` | `targetRms` / `speechFloorRms` | `4,200` / `220` | Target loudness; avoids boosting background noise |
| `OutputAgcProcessor` | `minGain` / `maxGain` | `0.75×` / `6.0×` | Clamps loud bursts and lifts very quiet post-pause starts |
| `OutputAgcProcessor` | `freshPhraseRampMs` / `phraseGapResetMs` | `2.0 ms` / `450 ms` | Click-free instant lift on first chunk after a pause |
| `OutputAgcProcessor` | `attackTimeMs` / `releaseTimeMs` / `idleDecayTimeMs` | `15 ms` / `220 ms` / `300 ms` | Smooth steady-state gain tracking |
| `OutputAgcProcessor` | `softLimiterThreshold` / `softLimiterCeiling` | `24,000` / `32,000` | C1-smooth `tanh` limiting to prevent PCM16 clipping |

> **Design note on `AudioTrack` lifecycle:** `AudioTrack` is intentionally released on unduck (`stopAndReleaseTrackLocked()`) so `playbackHeadPosition` resets cleanly on Android 11 HALs and `LiveTranslationController`'s `45 s` silence timeout stays accurate.

---

## Project Structure

```text
app/src/main/java/ge/gtv/translator/
├── accessibility/
│   └── TranslatorAccessibilityService.kt  # KEY_MENU long-press, foreground tracking, ADB receivers
├── audio/
│   ├── OutputAgcProcessor.kt              # Pure-Kotlin 24 kHz lookahead AGC + tanh soft limiter
│   └── PlaybackAndDuckingEngine.kt        # AudioTrack playback, smart ducking, AGC diagnostics
├── capture/
│   ├── AdVisualDetector.kt                # Geometric YouTube TV ad detector with hysteresis
│   ├── AudioCaptureEngine.kt              # AudioPlaybackCapture 16 kHz loop + bandpass/ZCR stats
│   ├── ProjectionRequestActivity.kt       # Transparent trampoline for MediaProjection grant
│   └── ScreenProbeEngine.kt               # 640×360 VirtualDisplay + ImageReader frame metrics
├── core/
│   └── AppState.kt                        # TranslatorState enum, TranslatorBus, LOG_TAG
├── live/
│   ├── GeminiLiveTranslateClient.kt       # WebSocket client, setup payload, GoAway handoff
│   ├── HandoffAudioGate.kt                # Zero-overlap incoming-session audio buffer
│   ├── LiveTranslationController.kt       # ARMED / TRANSLATING / AD_PAUSED state machine
│   ├── ReconnectBackoffPolicy.kt          # 1s -> 2s -> 5s exponential backoff (max 3)
│   └── SpeechVadDetector.kt               # RMS + speech-band + ZCR sustained speech filter
├── overlay/
│   └── StatusOverlayManager.kt            # Non-focusable TYPE_ACCESSIBILITY_OVERLAY pill
├── service/
│   └── TranslatorForegroundService.kt     # Foreground mediaProjection lifecycle & Stage 1 probe
└── ui/
    └── MainActivity.kt                    # Minimal leanback launcher status/diagnostics UI

app/src/test/java/ge/gtv/translator/
├── audio/OutputAgcProcessorTest.kt        # 6 tests: snap, 6x maxGain, floor gate, limiter, edge cases
├── capture/AdVisualDetectorTest.kt        # 8 tests: ad detection & hysteresis calibration
└── live/
    ├── SpeechVadDetectorTest.kt           # 6 tests: speech vs preview/noise rejection
    └── Stage4ResilienceTest.kt            # 6 tests: backoff, handoff gate, 5-min idle timeout

scripts/
└── deploy-tv.ps1                          # Build, install, grant AppOps, whitelist, and verify
```

---

## Prerequisites & Configuration

- **JDK 17** and **Android SDK** (`compileSdk = 34`, `buildToolsVersion = "34.0.0"`, `minSdk = 29`, `targetSdk = 30`).
- **ADB** on `PATH` and **Wireless / Network Debugging** enabled on the TV.
- Create an untracked `local.properties` file in the repository root (ignored by `.gitignore`):

```properties
sdk.dir=C:/Users/<YOU>/AppData/Local/Android/Sdk
GEMINI_API_KEY=your_google_ai_studio_api_key
```

Optional custom release signing (if omitted, `assembleRelease` falls back to the local debug keystore for private sideloading):

```properties
RELEASE_STORE_FILE=path/to/release.jks
RELEASE_STORE_PASSWORD=your_store_password
RELEASE_KEY_ALIAS=your_key_alias
RELEASE_KEY_PASSWORD=your_key_password
```

---

## Build, Test & Deploy

### Build & Unit Tests

```powershell
# Run all 26 JVM unit tests and build Debug + R8-minified Release APKs
.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease
```

### Deploy to TV

```powershell
# Build & deploy Release APK (recommended)
.\scripts\deploy-tv.ps1 -TvIp <TV_IP> -Release

# Deploy an already-built Release APK
.\scripts\deploy-tv.ps1 -TvIp <TV_IP> -Release -SkipBuild

# Build & deploy Debug APK
.\scripts\deploy-tv.ps1 -TvIp <TV_IP>

# Read-only health check (permissions, whitelists, AccessibilityService binding)
.\scripts\deploy-tv.ps1 -TvIp <TV_IP> -VerifyOnly
```

### Useful ADB Diagnostics

```powershell
# Toggle translator ON/OFF remotely (same path as long-pressing KEY_MENU)
adb -s <TV_IP>:5555 shell am broadcast -a ge.gtv.translator.ACTION_TOGGLE

# Stream live translator, ducking, OutputAGC, and transcript logs
adb -s <TV_IP>:5555 logcat -v time -s TvTranslator:I

# Run the Stage 1 hardware audio/ducking validation probe
adb -s <TV_IP>:5555 shell am broadcast -a ge.gtv.translator.ACTION_STAGE1_PROBE
```

> [!NOTE]
> **TCL Google TV hardware note (`BeyondTV4` / `rtd288o`, Android 11):** `scripts/deploy-tv.ps1` grants `RECORD_AUDIO`, `PROJECT_MEDIA allow`, and `APP_AUTO_START allow` (required for `TclAppBootManagerImpl` to bind `AccessibilityService`), adds the app to the Doze whitelist, and registers it in `TGuardService`'s `mKillWhiteList`. Verified across full cold reboots: `PROJECT_MEDIA`, `RECORD_AUDIO`, `APP_AUTO_START`, Doze whitelist, and `AccessibilityService` binding all persist. `mKillWhiteList` is in-memory only and clears on reboot, so `TGuardService` may briefly kill the process under boot memory pressure, after which Android automatically restarts and rebinds `AccessibilityService` within `~1 s`.

---

## Roadmap & Version History

| Version / Stage | Commit | Highlights |
|---|---|---|
| **Stage 1** | `5fcce59`, `9076b09` | Android TV skeleton, `MediaProjection` probe, TCL `KEY_MENU` (`4514` / scan `139`) support |
| **Stage 2** | `6b17c20` | End-to-end `gemini-4-live-translate` WebSocket MVP, Smart Ducking, `SpeechVadDetector` |
| **Stage 3** | `6b3275c` | Calibrated `AD_PAUSED` visual YouTube TV ad detector, overlay exclusion, foreground fallback |
| **Stage 4 (`1.0.0`)** | `a80ddde` | Zero-overlap `GoAway` handoff (`HandoffAudioGate`), exponential backoff reconnect, R8 Release APK, `deploy-tv.ps1` |
| **`1.0.1`** | `d62418e`, `941ed0e` | `5 min` `ARMED` inactivity auto-OFF, `MediaProjection` teardown hardening, English `systemInstruction` |
| **`1.0.2`** *(current)* | `3c3bc38` | `OutputAgcProcessor` (`maxGain = 6.0×`, `tanh` limiter, `OutputAGC` logs), `echoTargetLanguage = true`, `AUDIBLE_PEAK_THRESHOLD = 180`, 26/26 unit tests |

### On-Device Validation (`v1.0.2`)

Verified during a continuous 2-minute live YouTube TV session on TCL `Smart_TV_Pro` (`BeyondTV4`, Android 11):
- **Startup latency:** `Gemini session ready` in `883 ms`, `TTFA = 1,932 ms`, zero false startup ducks.
- **Post-pause leveling:** All 4 `DUCKED` cycle onsets landed directly at target RMS (`882 → 4200` at `4.76×`, `821 → 4175` at `5.11×`, `3400 → 4200` at `1.24×`, `5385 → 4200` at `0.78×`) with peak limiting holding `outPeak ≤ 31,689` (`0` clipping).
- **Silence handling & stability:** Quiet background chunks (`rawRms = 44–173`) stayed unamplified, `26.7 s` and `8.7 s` pauses remained `UNDUCKED`, and `450+` chunks streamed with `0` disconnects.

---

## License

Private personal project. No license file is currently included; add one before redistributing.
