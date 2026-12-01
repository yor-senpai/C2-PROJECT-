# C2 — Audio Resource Ownership & Conflict Report

## 1. Actual Root Causes Found

1. **Concurrent Microphone Loops Without Ownership Arbitration**:
   - `C2ForegroundService` hosted `C2WakeWordEngine` (`SpeechRecognizer`), while `C2App` independently started `C2VoiceCommandEngine` (`SpeechRecognizer`) and `GeminiLiveClient` (`AudioRecord`).
   - There was no mutual-exclusion arbiter: tapping Voice Command while Wake Word ran collided inside Android's `RecognitionService` (`ERROR_RECOGNIZER_BUSY`), and neither engine tracked `MicOwnershipState`.

2. **Cross-Thread Lock Contention in `GeminiTtsEngine` & WebSocket Thread Audio Blocking**:
   - `GeminiTtsEngine.playPcmBlocking()` held `synchronized(trackLock)` around blocking `AudioTrack.write(...)` calls, risking main-thread freezes when `pause()` or `stop()` acquired `trackLock`.
   - `GeminiLiveClient` wrote 24 kHz output PCM synchronously inside OkHttp's WebSocket reader thread and lacked structured Android `AudioFocusRequest` coordination.

3. **Combined Status Indicator Masking Real Subsystem States**:
   - All subsystems wrote into a single `C2AgentEventBus` `headline`/`explanation` pair, causing TTS stop/Wake pause calls to overwrite active assistant and Live connection indicators.

---

## 2. Relevant Source Files & Functions

- `android/app/src/main/java/com/c2/companion/voice/C2AudioCoordinator.kt`: `acquireMic()`, `releaseMic()`, `acquirePlayback()`, `releasePlayback()`, `requestFocus()`, `abandonFocus()`, `focusListener`.
- `android/app/src/main/java/com/c2/companion/agent/C2RuntimeStateManager.kt`: `C2RuntimeSnapshot` (separate `assistantState`, `wakeWordState`, `geminiLiveState`, `geminiTtsState`, `micState`).
- `android/app/src/main/java/com/c2/companion/voice/GeminiLiveClient.kt`: `beginAudioCaptureAndPlayback()`, `startPlaybackWorker()`, `interruptPlayback()`, `stopInternal()`.
- `android/app/src/main/java/com/c2/companion/voice/GeminiTtsEngine.kt`: `speak()`, `pause()`, `resume()`, `stop()`, `playPcmBlocking()`.
- `android/app/src/main/java/com/c2/companion/voice/C2WakeWordEngine.kt`: `onYieldMicrophoneFor()`, `onMicrophoneAvailableForWake()`.
- `android/app/src/main/java/com/c2/companion/voice/C2VoiceCommandEngine.kt`: `startListening()`, `stopListening()`.
- `android/app/src/main/java/com/c2/companion/overlay/C2OverlayService.kt` & `C2App.kt`: Unified UI telemetry consumers.

---

## 3. Changes Made

- **Single Thread-Safe Audio Coordinator (`C2AudioCoordinator`)**:
  - Exclusive `MicOwner` (`NONE`, `WAKE_WORD`, `VOICE_COMMAND`, `GEMINI_LIVE`) and `PlaybackOwner` (`NONE`, `GEMINI_TTS`, `GEMINI_LIVE`, `ANDROID_TTS_FALLBACK`).
  - Priority arbitration: starting `GEMINI_LIVE` or `VOICE_COMMAND` synchronously yields `WAKE_WORD` (`onYieldMicrophoneFor`) and stops ongoing TTS before opening the mic; low-priority `WAKE_WORD` and `GEMINI_TTS` requests are rejected if `GEMINI_LIVE` holds the mic.
  - Manages Android `AudioFocusRequest` (`AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` for Live, `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` for TTS) and halts active streams on external `AUDIOFOCUS_LOSS` / `AUDIOFOCUS_LOSS_TRANSIENT`.
  - Restores `MicOwnershipState.AVAILABLE` and notifies Wake Word when Live/Voice Command releases the microphone.
- **Lock-Free Writes & Bounded Buffers**:
  - `GeminiTtsEngine` releases `trackLock` before `AudioTrack.write(...)` so UI `pause()`/`stop()` respond immediately without ANR risk.
  - `GeminiLiveClient` uses a bounded 64-frame queue (`ArrayBlockingQueue`) feeding a dedicated `C2-LiveSpk` consumer thread, releasing `AudioRecord`, `AcousticEchoCanceler`, `AudioTrack`, and `CommAudio` in `stopInternal()`.
- **Unified Separated Status UI**:
  - Both Main C2 (`C2App`) and Floating Status Board (`C2OverlayService`) consume `C2RuntimeStateManager.state`, displaying independent states for `Assistant`, `Wake Word`, `Gemini Live`, `Gemini TTS`, and `Microphone`.

---

## 4. Test Evidence

- Verified in `C2CoreTests.wakeWordStateMachine_and_audioCoordinator_preventConflicts` (yield notification, TTS preemption, rejection of duplicate `WAKE_WORD` mic / `GEMINI_TTS` playback during active Live session, clean release & wake restoration). See `C2_TEST_RESULTS.md`.

---

## 5. Remaining Limitations

- Hardware Acoustic Echo Canceler availability (`AcousticEchoCanceler.isAvailable()`) varies across budget Android 12 chipsets; `CommAudio` falls back cleanly when AEC HAL is absent.
