# Penny Vox

**Voice-Activated Android Audio Recorder powered by Silero VAD**

Penny Vox is a lightweight, native Kotlin Android voice recorder that captures **only human speech** and automatically skips silence and background noise using an on-device **Silero VAD** (ONNX Runtime) neural network. If no human speech is detected during a session, nothing is saved.

---

## Key Features

### 1. Neural Voice Activity Detection & Speech Gating
* **On-Device Silero VAD (`SileroVad.kt`):** Processes 16 kHz mono audio in 512-sample (32 ms) frames with 64-sample context carry-over via `ai.onnxruntime`.
* **Adaptive Noise-Floor Gate (`SpeechGate.kt`):** Pairs an 80 Hz 2nd-order Butterworth high-pass filter (`HighPass`) with sliding-window onset voting, dynamic noise-floor estimation, and speech-duration-scaled hangover timing so distant noise, hums, or brief clicks do not trigger false recordings.
* **Zero-Clip Pre-Roll & Tail (`PreRollBuffer.kt`):** Maintains a 20-frame (640 ms) circular pre-roll buffer before speech starts and appends an 8-frame (256 ms) tail after speech ends so opening and closing syllables are never cut off.

### 2. Automatic Loudness Boost & Crash-Safe Encoding
* **Auto Gain & Peak Limiter (`AutoGain.kt`):** Normalizes saved speech segments toward `-16 dBFS` (up to `+24 dB` gain) with smooth per-sample gain ramping and a ceiling limiter (`31000` sample peak) to prevent distortion.
* **Dual Output Formats (`AudioEncoder.kt`, `WavWriter.kt`):**
  * **AAC / M4A (Default):** Hardware/platform `MediaCodec` + `MediaMuxer` encoding with configurable bitrates (`32` to `128 kbps`, default `64 kbps`).
  * **Lossless WAV:** 16-bit mono 16 kHz PCM that patches its RIFF header every ~5 seconds (150 frames), keeping recordings valid even if the device loses power or crashes.
* **JSON Chapter Sidecars (`RecorderService.kt`):** Generates a matching `.json` metadata file for every recording (`pennyvox_YYYYMMDD_HHMMSS.json`) containing each speech segment's index, `fileStartMs`, `durationMs`, and ISO-8601 `wallClockStart` timestamp.

### 3. Screen-Off Reliability & Interruption Protection
* **Foreground Microphone Service (`RecorderService.kt`):** Runs with `FOREGROUND_SERVICE_MICROPHONE`, a `PARTIAL_WAKE_LOCK`, `START_STICKY` process-kill recovery, automatic 30-minute file rotation, and a 50 MB minimum free-storage safeguard.
* **Live Lock-Screen Status Notification:** Displays real-time recording state (`Recording human speech` vs. `Paused: listening for speech`), segment count, and saved duration with a one-tap **Stop** action.
* **Automatic Do Not Disturb (`DndController.kt`):** Switches DND to Alarms-only (`INTERRUPTION_FILTER_ALARMS`) while recording, keeps lock-screen visual notifications visible, and restores the previous DND mode when recording stops—or on next app launch if the process was killed mid-session.
* **In-App Battery Optimization Check (`BatteryHelper.kt`):** Displays current background battery status (`Unrestricted`, `Optimized`, or `Restricted`) directly inside Settings with a direct shortcut to exempt the app from background killing.

### 4. Live Visualizer & Built-In Recording Library
* **Segmented Real-Time Meters (`LevelMeterView.kt`, `MainActivity.kt`):** Smooth attack/release segmented meters with peak hold for live Silero speech probability (including the active sensitivity threshold marker) and microphone input level (`dBFS`).
* **Persistent MediaStore Library:** Tracks all created recordings via `MediaStore` URIs so files remain playable, seekable, and deletable (along with their `.json` sidecars) even if moved or renamed externally.
* **Tunable Sensitivity & One-Tap Reset (`SettingsActivity.kt`, `Prefs.kt`):** Adjustable detection sensitivity (`Strict` to `Very sensitive`), codec/bitrate controls, DND toggle, and a **Restore defaults** option.

---

## Project Structure

```text
Penny-Vox-Recorder/
├── build.gradle.kts
├── settings.gradle.kts
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/voicegate/
            ├── MainActivity.kt        # Main UI, live meters, MediaStore library & audio player
            ├── RecorderService.kt     # Foreground service, audio capture loop, rotation & export
            ├── SileroVad.kt           # ONNX Runtime wrapper for Silero VAD (16 kHz, 512-frame)
            ├── SpeechGate.kt          # 80 Hz high-pass filter, noise floor & hangover state machine
            ├── PreRollBuffer.kt       # 640 ms circular pre-roll frame buffer
            ├── AutoGain.kt            # Dynamic speech loudness normalizer & peak limiter
            ├── AudioEncoder.kt        # MediaCodec AAC/M4A & WAV encoder interfaces
            ├── WavWriter.kt           # Crash-safe 16-bit PCM WAV writer with periodic header patching
            ├── LevelMeterView.kt      # Custom segmented audio & probability meter view
            ├── SettingsActivity.kt    # Detection, format, DND & battery optimization settings UI
            ├── DndController.kt       # Alarms-only DND toggle & crash-safe state restoration
            ├── BatteryHelper.kt       # Background restriction & battery optimization helper
            └── Prefs.kt               # SharedPreferences storage & known-recording URI registry

Where Files Go
When a recording session finishes with at least one speech segment, files are exported automatically to shared storage:

Audio Recordings: Music/Penny Vox Recorder/pennyvox_YYYYMMDD_HHMMSS.m4a (or .wav)

Segment Timestamps: Download/Penny Vox Recorder/pennyvox_YYYYMMDD_HHMMSS.json

Requirements & Building
Prerequisites
Android Studio or Android SDK (API 29+)

JDK 17+

Gradle 8.7+ (if generating the wrapper)

Build & Install via CLI
Generate the Gradle wrapper (first time only):

Bash
gradle wrapper --gradle-version 8.7
Build the debug APK:

Bash
./gradlew assembleDebug
Install onto a connected Android device:

Bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
Android Permissions
RECORD_AUDIO — Captures microphone input for voice activity detection and recording.

FOREGROUND_SERVICE & FOREGROUND_SERVICE_MICROPHONE — Keeps speech monitoring active when the screen is off or the app is in the background.

WAKE_LOCK — Holds a partial wake lock during active sessions so CPU audio processing is not suspended.

POST_NOTIFICATIONS — Displays the live lock-screen recording/listening status notification.

ACCESS_NOTIFICATION_POLICY — Enables Alarms-only Do Not Disturb during recording and restores your prior state afterward.

REQUEST_IGNORE_BATTERY_OPTIMIZATIONS — Allows users to set battery usage to Unrestricted for uninterrupted long sessions.

READ_MEDIA_AUDIO / READ_EXTERNAL_STORAGE — Lists and plays saved recordings in the in-app library.
