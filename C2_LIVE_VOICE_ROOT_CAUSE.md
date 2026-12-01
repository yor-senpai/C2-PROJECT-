# C2 — Gemini Live Voice-to-Voice Root Cause Report

## 1. Actual Root Causes Found

1. **Composer Microphone Button Routed to Mode A (STT → Text Chat → TTS) Instead of Gemini Live**:
   - In `C2App.kt`, tapping the composer Microphone button (`Icons.Default.Mic`) unconditionally called `voiceEngine.startListening()` (`Android SpeechRecognizer` speech-to-text) -> `sendTurn()` -> `C2AgentLoop.runTurn()` (`generateContent` HTTP text chat) -> `GeminiTtsEngine.speak()`.
   - Worse, if a Gemini Live session happened to be open, tapping the Microphone button actually called `liveClient.stop()` and replaced Live with text chat (`C2App.kt`). When asked whether C2 was in Gemini Live, the text chat model accurately answered *"I am not in a Direct Gemini Live (audio-to-audio) stream..."*.
   - There was no persistent `VoiceMode` (`TEXT_CHAT_TTS` vs `GEMINI_LIVE`) connecting the Microphone button or Wake Word trigger to the Live pipeline.

2. **Fake `"LIVE"` Status Before Connection Handshake & Silent Server Error Swallowing**:
   - `C2App.toggleLiveVoice()` immediately set `isLiveActive = true` before the WebSocket handshake or `setupComplete` frame even occurred.
   - `LiveWireCodec.parseServerFrame()` ignored top-level JSON `"error"` frames (`{"error": {"code": ..., "status": ..., "message": ...}}`), and `GeminiLiveClient.onClosed()` silently called `stop()` without surfacing non-1000 server rejection reasons (e.g., `1007` / `1008` unsupported model or invalid payload).
   - Default model `models/gemini-3.8-live` was used without verifying `/v1beta/models` `supportedGenerationMethods` for `bidiGenerateContent` on the user's API key.

3. **Blocking Speaker Writes on OkHttp WebSocket Thread & HAL Mic Fallback**:
   - `GeminiLiveClient` previously wrote decoded 24 kHz PCM bytes directly onto `AudioTrack` inside OkHttp's `WebSocketListener.onMessage` thread, risking frame-read stalls and sluggish barge-in/interruption (`interrupted = true`).
   - `AudioRecord` hardcoded `MediaRecorder.AudioSource.VOICE_COMMUNICATION` without fallback to `MediaRecorder.AudioSource.MIC` on low-end Android 12 HALs.
   - `android.util.Base64` returned empty byte arrays under JVM test stubs instead of throwing.

---

## 2. Relevant Source Files & Functions

- `android/app/src/main/java/com/c2/companion/ui/C2App.kt`: `C2App()`, `toggleLiveVoice()`, `sendTurn()`, Voice Mode switcher & composer Mic button handler.
- `android/app/src/main/java/com/c2/companion/voice/GeminiLiveClient.kt`: `start()`, `openSocketConnection()`, `handleServerMessage()`, `beginAudioCaptureAndPlayback()`, `startPlaybackWorker()`, `interruptPlayback()`, `stopInternal()`.
- `android/app/src/main/java/com/c2/companion/voice/LiveWireCodec.kt`: `endpointUrl()`, `buildSetupJson()`, `buildAudioFrameJson()`, `buildAudioStreamEndJson()`, `parseServerFrame()`.
- `android/app/src/main/java/com/c2/companion/agent/LlmClient.kt`: `fetchVerifiedCatalog()`, `findVerifiedBidiModels()`.
- `android/app/src/main/java/com/c2/companion/agent/C2RuntimeStateManager.kt`: `GeminiLiveState`, `VoiceMode`.
- `android/app/src/main/java/com/c2/companion/model/C2Models.kt`: `C2Defaults.DEFAULT_LIVE_MODEL`, `C2Defaults.LIVE_MODEL_CANDIDATES`, `GeminiLiveState`.
- `android/app/src/main/java/com/c2/companion/agent/C2Personality.kt`: `buildSystemPrompt(inLiveAudioSession = true)`.

---

## 3. Changes Made

- **Two Independent Selectable Voice Modes (`VoiceMode`)**:
  - **Mode A (`TEXT_CHAT_TTS`)**: Typed messages or Push-to-Talk -> `C2AgentLoop` -> `GeminiTtsEngine` -> Speaker.
  - **Mode B (`GEMINI_LIVE`)**: Microphone audio -> `GeminiLiveClient` (`BidiGenerateContent` WebSocket) -> Live native audio response -> Speaker.
  - Composer Mic button and Wake Word trigger follow the active selected mode cleanly; Mode A and Mode B are strictly isolated.
- **Verified Official Endpoint & Dynamic `bidiGenerateContent` Discovery**:
  - Official WebSocket endpoint: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=...`.
  - Default verified AI Studio Free Tier native-audio model updated to `models/gemini-2.5-flash-native-audio-preview-12-2025`, with dynamic `/v1beta/models` inspection (`findVerifiedBidiModels`) and automatic one-time fallback across verified `bidiGenerateContent` models on `404`/`1007`/`1008`.
- **Honest Lifecycle State & Error Surfacing**:
  - `GeminiLiveState.CONNECTED` is entered ONLY after receiving `setupComplete` AND confirming `AudioRecord.startRecording()` reaches `RECORDSTATE_RECORDING`.
  - `LiveWireCodec.parseServerFrame()` now parses server `"error"` frames; unexpected socket closures and failures transition cleanly to `GeminiLiveState.ERROR` with actionable diagnostics.
- **Dedicated Non-Blocking Playback Worker & Instant Barge-In**:
  - Moved PCM playback to a dedicated `C2-LiveSpk` consumer thread backed by a bounded `ArrayBlockingQueue<ByteArray>(64)`; `interrupted` frames and `interruptPlayback()` drain the queue and flush `AudioTrack` immediately.
  - Added `AudioSource.VOICE_COMMUNICATION` -> `AudioSource.MIC` HAL fallback and `java.util.Base64` codecs.

---

## 4. Test Evidence

- Automated protocol & state verification executed in `android/app/src/test/java/com/c2/companion/C2CoreTests.kt` (`liveWireCodec_buildsSetupAndParsesServerFrames`, `quotaFallback_deduplicatesNotice_keepsReplyClean_andRecoversPrimaryModel` catalog `bidiGenerateContent` check, and `wakeWordStateMachine_and_audioCoordinator_preventConflicts`). See `C2_TEST_RESULTS.md` for full CI run results.

---

## 5. Remaining Limitations

- Live end-to-end WebSocket audio round-trip with Google's production server requires an active API key and network access on a physical Android device with a hardware microphone and speaker (CI runs in an offline-mocked headless JVM environment).
