# C2 — Wake Word Root Cause Report

## 1. Actual Root Causes Found

1. **Hardcoded `"Wake word paused."` Overwriting Assistant Readiness Status**:
   - In the previous `C2WakeWordEngine.stopRecognizerOnly()`, whenever the engine stopped, finished a cycle, or yielded to another task, it called:
     `C2AgentEventBus.publishStatus(status = C2AssistantStatus.READY, explanation = "Wake word paused.")`
   - Because `C2AssistantStatus.READY.headline` is `"C2 is ready."`, the Floating Status Board simultaneously showed `"C2 is ready."` as the title and `"Wake word paused."` as the explanation — even when Wake Word had been disabled or failed!

2. **Start/Stop Race Condition Between `C2ForegroundService` and `GeminiLiveClient`**:
   - Starting Gemini Live called `C2ForegroundService.start(..., wakeWord = false)`, which invoked `wakeWordEngine?.stop()`, posting `"Wake word paused."` onto `mainHandler` *after* `GeminiLiveClient` had already published `"Connecting to Gemini Live..."`.

3. **Unreliable Continuous `SpeechRecognizer` Polling Loop**:
   - Calling `SpeechRecognizer.createSpeechRecognizer(...)` in an endless 400 ms background timer with `EXTRA_PREFER_OFFLINE = true` fails repeatedly on devices missing offline language packs or throttles with `ERROR_RECOGNIZER_BUSY` / `ERROR_CLIENT` under Android 12+ background restrictions, causing the detector to look permanently stuck or paused without transitioning cleanly to an explicit `ERROR` / `PERMISSION_REQUIRED` state.
   - `C2SettingsScreen` Section 4 did not persist `wakeWordEnabled` immediately or trigger permission resolution automatically after `RECORD_AUDIO` grant.

---

## 2. Relevant Source Files & Functions

- `android/app/src/main/java/com/c2/companion/voice/C2WakeWordEngine.kt`: `WakeWordStateMachine`, `C2WakeWordEngine.start()`, `stop()`, `beginStage1Vad()`, `beginStage2KeywordSpotter()`, `onYieldMicrophoneFor()`, `onMicrophoneAvailableForWake()`, `handleWakeHit()`.
- `android/app/src/main/java/com/c2/companion/services/C2ForegroundService.kt`: `onStartCommand()`, `stop()`.
- `android/app/src/main/java/com/c2/companion/agent/C2RuntimeStateManager.kt`: `WakeWordState`, `updateWakeWord()`.
- `android/app/src/main/java/com/c2/companion/voice/C2AudioCoordinator.kt`: `acquireMic(MicOwner.WAKE_WORD)`, `releaseMic(MicOwner.WAKE_WORD)`.
- `android/app/src/main/java/com/c2/companion/ui/C2SettingsScreen.kt` & `C2App.kt`: Section 4 Wake Word controls, `micPermLauncher`, `syncBackgroundServices()`.

---

## 3. Changes Made

- **Explicit 7-State Machine (`WakeWordState`)**:
  - `DISABLED`, `PERMISSION_REQUIRED`, `INITIALISING`, `ACTIVE`, `PAUSED`, `TRIGGERED`, `ERROR`.
  - Updates ONLY `C2RuntimeStateManager.updateWakeWord(...)` — completely decoupled from `AssistantRunState` and `GeminiLiveState`.
  - Never reports `ACTIVE` until hardware `AudioRecord.recordingState == RECORDSTATE_RECORDING` is genuinely confirmed.
  - Reports `PERMISSION_REQUIRED` with a direct `"Open Android Microphone Settings"` button when `RECORD_AUDIO` is denied.
- **Two-Stage Lightweight On-Device Detector**:
  - **Stage 1 (`AudioRecord` PCM VAD)**: Runs inside `C2ForegroundService` (`foregroundServiceType="microphone|specialUse"`) using a <4 KB buffer with adaptive ambient noise floor tracking (zero network traffic, zero continuous RecognitionService chimes in silence).
  - **Stage 2 (`SpeechRecognizer` Burst)**: Triggers only upon 3+ consecutive speech frames above the noise floor, preferring `SpeechRecognizer.createOnDeviceSpeechRecognizer` on API 31+ when available to match `"Hey C2"` and `"Wake up C2"` (including trailing commands).
- **Audio Ownership Sync**:
  - Implements `C2AudioCoordinator.WakeYieldHandler`. Immediately pauses and releases `AudioRecord`/`SpeechRecognizer` when Gemini Live or Voice Command needs the mic, and automatically transitions `PAUSED -> INITIALISING -> ACTIVE` when the mic becomes free again.

---

## 4. Test Evidence

- Tested in `C2CoreTests.wakeWordStateMachine_and_audioCoordinator_preventConflicts` and `geminiTts_wakeWord_andEventBus_workAccurately` (`WakeWordStateMachine` transitions across all states, phrase extraction for `"Hey C2"` / `"Wake up C2"`, separation from `AssistantRunState`). See `C2_TEST_RESULTS.md`.

---

## 5. Remaining Limitations

- On Android 12–14 OEM builds with aggressive background execution limits, the initial Wake Word start should occur while the app is in foreground (e.g. toggling ON in Settings or C2 main screen) so the `microphone` foreground service exemption applies, and battery optimization exemption is recommended in Settings -> Permissions.
