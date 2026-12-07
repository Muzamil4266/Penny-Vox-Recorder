# Penny-Vox-Recorder((Voice-Activated Recording )
This android voice recorder records only human speech and ignores all other noises and sounds using Silero VAD. Neural network model, ONNX format.
# Penny Vox(Voice-Activated Recording )

Android voice recorder that saves **only human speech**. Barks, TV, music, and noise are ignored. Runs in the background with the screen off and shows live status on the lock screen.

All detection runs on device. No internet, no cloud, no accounts.

## Features

- **Human speech only.** Silero VAD neural network decides what gets saved. A file with no speech segment is deleted.
- **Screen-off recording.** Foreground microphone service, partial wake lock, auto-restart after a kill.
- **Live lock screen status.** Orange `Recording human speech` or blue `Paused: listening for speech`, plus segment count and saved time.
- **Louder playback.** Auto gain boosts saved speech to about -16 dBFS (up to +24 dB) with a peak limiter, so no clipping.
- **Pre-roll and tail.** Keeps 640 ms before speech starts and 256 ms after it ends, so no clipped words.
- **Formats.** AAC/M4A (default, 32 to 128 kbps) or lossless WAV (header patched every ~5 s, crash-safe).
- **In-app library.** Lists every recording the app made, even if moved or renamed. Play, seek, delete inside the app.
- **Do Not Disturb while recording.** Alarms only, previous mode restored afterward (also after a crash).
- **Battery status in settings.** Shows Unrestricted / Optimized / Restricted without opening system pages.
- **One-tap restore defaults.**
- **JSON sidecar** per file with segment start times and durations.

## How detection works

```
Mic 16 kHz mono, 512-sample frames (32 ms)
  -> High-pass filter, 80 Hz Butterworth
  -> Silero VAD (ONNX Runtime): speech probability 0..1
  -> SpeechGate: start/end rules
  -> Pre-roll buffer + tail trim
  -> AutoGain -> AAC or WAV encoder
```

**SpeechGate rules**

| Step | Rule |
|------|------|
| Start | At least 3 to 5 voiced frames in the last 8 (256 ms). Voiced = probability above threshold **and** louder than the adaptive noise floor. |
| End | Smoothed probability under end threshold for a hang time of 450 to 1250 ms. Longer speech gets a longer pause tolerance. |
| Sensitivity | Slider 0 to 100. Strict = start threshold 0.78. Sensitive = 0.40. Default 50. |

## Defaults

| Setting | Default |
|---------|---------|
| Speech detection | 50 |
| Audio format | AAC / M4A |
| AAC bitrate | 64 kbps |
| Do Not Disturb | On |
| Battery optimization | Unrestricted |

> MP3 is not offered. Android has no built-in MP3 encoder. AAC/M4A plays everywhere.

## Requirements

- Android 10 (API 29) or newer
- Target SDK 34, Java 17
- ABIs: `arm64-v8a`, `armeabi-v7a`

## Build

1. Clone the repo and open it in Android Studio.
2. Download the Silero VAD model (v5 or v6, ONNX) and place it at:
   ```
   app/src/main/assets/silero_vad.onnx
   ```
   Source: <https://github.com/snakers4/silero-vad>
3. Make sure the layout file exists:
   ```
   app/src/main/res/layout/notification_status.xml
   ```
4. Add a notification icon drawable `ic_stat_voicegate` and launcher icons.
5. Build and run:
   ```
   ./gradlew assembleDebug
   ```

**Dependency:** `com.microsoft.onnxruntime:onnxruntime-android:1.20.0`

## Project layout

```
app/src/main/
├── AndroidManifest.xml
├── assets/silero_vad.onnx
├── java/com/voicegate/
│   ├── MainActivity.kt        UI, recording list, playback, delete
│   ├── SettingsActivity.kt    settings, battery and lock screen status
│   ├── RecorderService.kt     foreground service, main audio loop, lock screen notification
│   ├── SileroVad.kt           ONNX model wrapper
│   ├── SpeechGate.kt          high-pass filter + start/end logic
│   ├── PreRollBuffer.kt       circular buffer for pre-roll
│   ├── AutoGain.kt            loudness boost + limiter
│   ├── AudioEncoder.kt        WAV and AAC/M4A encoders
│   ├── WavWriter.kt           crash-safe WAV writer
│   ├── DndController.kt       Do Not Disturb control
│   ├── BatteryHelper.kt       battery optimization state
│   ├── LevelMeterView.kt      segmented level meter
│   └── Prefs.kt               settings and recording registry
└── res/layout/notification_status.xml
```

## Permissions

| Permission | Why |
|------------|-----|
| `RECORD_AUDIO` | Capture voice |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE` | Record with screen off |
| `POST_NOTIFICATIONS` | Lock screen status |
| `WAKE_LOCK` | Keep CPU awake while recording |
| `ACCESS_NOTIFICATION_POLICY` | Do Not Disturb |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Ask for Unrestricted battery |
| `READ_MEDIA_AUDIO` / `READ_EXTERNAL_STORAGE` (API 32 and below) | Find recordings in any folder |

## Where files go

- Audio: `Music/Penny Vox Recorder/pennyvox_YYYYMMDD_HHMMSS.m4a` (or `.wav`)
- Sidecar JSON: `Download/Penny Vox Recorder/`
- Failed exports stay in app storage and still show in the list.
- A new file starts every 30 minutes of recorded audio.

## Phone setup for reliable recording

Android cannot set these silently. The app asks on first run.

1. **Battery:** Settings > Battery > Penny Vox > **Unrestricted**.
2. **Notifications:** allow, and set Lock screen to **Show all content**.
3. **Do Not Disturb access:** grant when asked.
4. Xiaomi, Oppo, Vivo, Samsung: also allow autostart and lock screen display.

## Known limits

- Android 12+ may block auto-restart of the mic service from the background. If blocked, the service stops cleanly.
- Some phone skins force their own lock screen notification text size.
- Recording while another app holds the mic shows `MIC BUSY` and pauses.
- Playback is blocked while recording, so the mic does not hear it.

## Privacy

Audio never leaves the device. No network permission is requested.

## Credits

- [Silero VAD](https://github.com/snakers4/silero-vad) (MIT)
- [ONNX Runtime](https://onnxruntime.ai/)

## License

GPL3
