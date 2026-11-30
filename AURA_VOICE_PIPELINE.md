# AURA Voice Pipeline Report

> **Sources Verified**:
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/live/LiveVoice.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/live/LiveWire.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/MicStream.kt` (`CommAudio`)
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/VoiceLoop.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/local/LocalVoice.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/MoonshineStt.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/PiperSpeaker.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/WakeWordDetector.kt` & `OpenWakeWordDetector.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/agent/voice/vad/SileroVadScorer.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/audio/PcmStreamPlayer.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/WakeWordListeningService.kt`
> - APK binary asset check on `aura-1.0.712.apk` (`apk-top-entries.txt`)

---

## 1. Dual Voice Architecture Overview

AURA implements **two distinct voice execution pipelines** coordinated by `VoiceLoop.kt`:

1. **Mode A — Gemini Live Bidirectional Audio Streaming (`voice/live/LiveVoice.kt`, `LiveWire.kt`)**:
   - Full-duplex real-time speech-to-speech interaction over OkHttp WebSocket (`wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent`).
   - Uses `models/gemini-3.8-live` as the configured Live API model.
2. **Mode B — Local / Command Pipeline (`voice/local/LocalVoice.kt`, `MoonshineStt.kt`, `PiperSpeaker.kt`)**:
   - Offline/on-device STT (`MoonshineStt`), optional Piper neural TTS (`PiperSpeaker`), and wake-word trigger (`OpenWakeWordDetector`).

Only **one audio consumer** holds `AudioRecord` at any time (`WakeWordDetector.kt` line 24–25: wake word detection explicitly stops before STT or Live Voice acquires the microphone).

---

## 2. Gemini Live Transport & Protocol (`LiveVoice.kt` & `LiveWire.kt`)

### Connection & Handshake
- Opens WebSocket with API key (`?key=...`) and sends initial `BidiGenerateContentSetup` payload targeting `models/gemini-3.8-live`.
- Explicitly **awaits `setupComplete`** from the server before streaming microphone PCM frames (preventing dropped/rejected early `realtimeInput` frames).
- Requests:
  - `inputAudioTranscription` and `outputAudioTranscription` (real-time dual-sided captions)
  - `contextWindowCompression` (prevents abrupt disconnects on long sessions)
  - `sessionResumption` (stores `resumeHandle` for transparent reconnection)

### Reconnection & Lifecycle Handling
- Handles server **`goAway`** warnings proactively before WebSocket teardown.
- Supports automatic reconnect with bounded backoff up to `MAX_DROPS` using saved `sessionResumption` `resumeHandle`.
- Implements an output gating mechanism (`answering` flag) so unwanted unsolicited Live audio frames do not play unpredictably outside active `say()` / turn output windows.

---

## 3. Microphone Capture, Audio Routing & Barge-In

### Microphone Capture (`MicStream.kt`)
- Captures raw mono 16-bit PCM (`16 kHz` input format expected by Gemini Live, Silero VAD, and openWakeWord).
- Enforces single-session audio acquisition.

### Acoustic Echo Cancellation & Communication Audio (`CommAudio` in `MicStream.kt` lines 118–150)
- Uses Android communication audio routing so hardware Acoustic Echo Cancellation (AEC) suppresses speaker bleed back into the mic:
  - Sets `AudioManager.mode = AudioManager.MODE_IN_COMMUNICATION`.
  - On Android 12+ (`Build.VERSION_CODES.S`), selects `AudioDeviceInfo.TYPE_BUILTIN_SPEAKER` via `am.setCommunicationDevice(...)` when not already active; on older APIs, uses `am.isSpeakerphoneOn = true`.
  - Restores `clearCommunicationDevice()` / `isSpeakerphoneOn = false` and `AudioManager.MODE_NORMAL` cleanly via idempotent `CommAudio.leave(context)`.

### Audio Playback & Immediate Interruption (`PcmStreamPlayer.kt`)
- Decodes/streams returned server audio PCM (24 kHz 16-bit mono PCM from Gemini Live) into an `AudioTrack`.
- **Zero-latency Barge-In**: When the user interrupts (`VoiceLoop` / VAD speech onset or explicit stop), playback stops immediately via `AudioTrack.pause()` + `AudioTrack.flush()` + `AudioTrack.release()`, clearing queued audio buffers without tail echo.

---

## 4. VAD, Wake-Word, Local STT & Local TTS

| Component | Source Implementation | Bundled Binary / Native Runtime in `aura-1.0.712.apk` |
|---|---|---|
| **Voice Activity Detection** | `SileroVadScorer.kt` (Silero VAD v5) | `assets/silero_vad.onnx` (`2,327,524` bytes) + ONNX Runtime |
| **Wake-Word Detection** | `OpenWakeWordDetector.kt` + `WakeWordDetector.kt` + `WakeWordListeningService.kt` | `assets/wakeword/embedding_model.onnx` (`1,326,578` B), `melspectrogram.onnx` (`1,087,958` B), `hey_aura.onnx` (`790,682` B) |
| **Speech Recognition (Local)** | `MoonshineStt.kt` + `LocalVoice.kt` | `lib/arm64-v8a/libsherpa-onnx-jni.so` (`18.67 MB`) / `armeabi-v7a` (`12.62 MB`) via `sherpa-onnx-static-link-onnxruntime-1.12.28.aar` |
| **Local Neural TTS** | `PiperSpeaker.kt` | Piper voice models managed by `LocalVoiceModels.kt` |

### Confirmed Detail on Wake-Word Engine (`WakeWordDetector.kt`)
- Although `sherpa-onnx` JNI libraries are packaged inside `aura-1.0.712.apk` (`libsherpa-onnx-jni.so`), `WakeWordDetector.create(context)` in source instantiates `OpenWakeWordDetector(context)` (the 3-stage openWakeWord ONNX pipeline: `melspectrogram.onnx` -> `embedding_model.onnx` -> `hey_aura.onnx`), falling back to `StubWakeWordDetector` if initialization fails or `RECORD_AUDIO` is not granted.
- `WakeWordListeningService` wraps always-on listening in an Android `FOREGROUND_SERVICE_MICROPHONE` notification with an explicit user toggle (`wake_word_enabled`) and notification **Stop** action.

---

## 5. Background Audio Sessions & Cleanup

- `AuraApplication.kt` automatically restarts `WakeWordListeningService` on process boot only if `wake_word_enabled` is stored as `true`.
- Foreground service start guards against Android 14+ (`API 34+`) `SecurityException` by verifying `RECORD_AUDIO` permission before starting microphone-typed foreground services (`AssistantForegroundService.kt`).
- Cleanup order strictly stops wake-word before opening `MicStream` / `LiveVoice`, releases `AudioRecord`/`AudioTrack`, and calls `CommAudio.leave(context)` on teardown so phone call audio routing (`MODE_NORMAL`) is restored.
