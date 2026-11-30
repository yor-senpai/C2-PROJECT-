# AURA Voice Architecture

> **Source files inspected**:
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/live/LiveVoice.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/live/LiveWire.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/MicStream.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/OpenWakeWordDetector.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/WakeWordDetector.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/MoonshineStt.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/voice/PiperSpeaker.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/WakeWordListeningService.kt`

## 1. Dual Voice Modes
1. **Mode A — Gemini Live (`LiveVoice.kt`)**:
   - Connects via OkHttp WebSocket to `wss://generativelanguage.googleapis.com` using the user's API key.
   - Uses `MicStream` (16 kHz PCM) + Silero VAD (`assets/silero_vad.onnx`) for local speech-end detection and `PcmStreamPlayer` for audio output.
   - Implements an **output gate** (`answering` flag): audio from Live is only played while a `say()` call is active.
   - Supports reconnection with `resumeHandle`, backoff up to `MAX_DROPS`, and `CommAudio` communication audio focus.
2. **Mode B — Local / Command Pipeline**:
   - Wake word: `WakeWordListeningService.kt` + `WakeWordDetector.kt` using `sherpa-onnx-static-link-onnxruntime-1.12.28.aar` (Apache-2.0) and `assets/kws/*.onnx` / `hey_aura_v1.onnx`.
   - Offline STT/TTS options: `MoonshineStt.kt` and `PiperSpeaker.kt` (optional local voice models in `LocalVoiceModels.kt`).
