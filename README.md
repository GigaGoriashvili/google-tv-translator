# Google TV Live Translator

Real-time Georgian (`ka`) live audio translator for **official YouTube TV** (`com.google.android.youtube.tv`) on Android TV / Google TV (tested on TCL Smart TV Pro / BeyondTV4 / `rtd288o`, Android 11, SDK 30, 32-bit `armeabi-v7a`).

Powered by Google's **`gemini-4-live-translate`** over Gemini Live API (`v1beta` `BidiGenerateContent` WebSocket). Built for zero-configuration, one-button UX for older adults.

## Architecture Highlights

- **Audio capture:** `MediaProjection` + `AudioPlaybackCaptureConfiguration` (16 kHz mono PCM) with one-time ADB `PROJECT_MEDIA allow` — silent, zero prompt, reboot-persistent on Android 11.
- **Smart ducking + Mute/Volume safety:** `AudioFocusRequest` uses `USAGE_ASSISTANCE_ACCESSIBILITY` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) to duck YouTube post-capture, while the translated `AudioTrack` plays on `USAGE_MEDIA` with `ALLOW_CAPTURE_BY_NONE` + `excludeUid(myUid)`. That keeps remote Volume +/- and Mute working normally (`STREAM_ACCESSIBILITY` is excluded from remote Mute on TCL Android 11).
- **One-button control:** Global `AccessibilityService` detects long-press (~0.8s) on `KEY_MENU` (`≡`) and displays a non-focusable `TYPE_ACCESSIBILITY_OVERLAY` status pill in Georgian.
- **Lightweight footprint:** Pure Kotlin + Android Views (no Compose or ML bloat) targeting 2 GB RAM TVs (`armeabi-v7a`).
- **Ad handling (Stage 3):** Geometric `640×360` `ImageReader` UI-layer detector scoped strictly to `com.google.android.youtube.tv`.

## Roadmap

- **Stage 1 (current):** Project skeleton & on-device hardware validation probe (`KEY_MENU` vs TCL `GlobalKeyService`, `USAGE_MEDIA` playback + `MAY_DUCK` + zero self-capture, `640×360` `VirtualDisplay` + transparent `MediaProjection` trampoline Activity, RAM/timing telemetry).
- **Stage 2:** End-to-end `gemini-4-live-translate` WebSocket MVP (16 kHz → 24 kHz Georgian playback, playout-aware unducking, `OFF / ARMED / TRANSLATING` state machine + 1.5–2.0s speech/VAD filter).
- **Stage 3:** `AD_PAUSED` visual ad detector calibrated on skippable, 6s bumper, QR, and CC cases.
- **Stage 4:** Seamless non-overlapping 60-minute `GoAway` handoff, reconnect/error overlay, standby/reboot testing, release APK.

## Configuration

Add your Google AI Studio API key to the untracked `local.properties` file in the project root:

```properties
sdk.dir=/path/to/Android/Sdk
GEMINI_API_KEY=your_key_here
```

`local.properties` is excluded by `.gitignore` and never committed.

## Build & Deploy

> **TCL Google TV note:** `scripts/deploy-tv.ps1` automatically grants `APP_AUTO_START allow` (required for `TclAppBootManagerImpl` to bind `AccessibilityService`) and registers the package in `TGuardService`'s `mKillWhiteList` (non-destructive, keeps TCL RAM management enabled). Reboot persistence for `mKillWhiteList` should be verified during Stage 4 (or configured via TCL's Safety Guard UI).

```powershell
# Build debug APK
.\gradlew.bat assembleDebug

# Deploy, grant one-time permissions, enable AccessibilityService & Doze whitelist
.\scripts\deploy-tv.ps1 -TvIp <TV_IP>

# Run automated Stage 1 hardware validation probe
adb -s <TV_IP>:5555 logcat -c
adb -s <TV_IP>:5555 shell am broadcast -a ge.gtv.translator.ACTION_STAGE1_PROBE
adb -s <TV_IP>:5555 logcat -d -s TvTranslator
```
