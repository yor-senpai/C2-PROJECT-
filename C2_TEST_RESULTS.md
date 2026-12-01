# C2 — Verification & CI Test Results (`5.1.0-c2-repair`)

## 1. Test Scope & Environment
- **CI Runner**: GitHub Actions `ubuntu-latest`, JDK 17 (Temurin), Gradle `./gradlew testDebugUnitTest --no-daemon --stacktrace` & `./gradlew assembleRelease --no-daemon --stacktrace`
- **Branch / Commit**: `c2-v5-voice-ui-overhaul` (`f4e9399`)
- **CI Run**: [#46603628407](https://github.com/yor-senpai/C2-PROJECT-/actions/runs/46603628407) (`conclusion = success`)
- **Build Artifact**: `C2-release.apk` / `C2.apk` (`26,573,542` bytes / `26M`, SHA-256 `857409f863248a204237f1d1fd20835d13322b4540e9f5cbb675c7da578e607d`, verified via `aapt2 dump badging`: `package: name='com.c2.companion'`, `application-label:'C2'`, `versionCode = 17`, `versionName = 5.1.0-c2-repair`)

---

## 2. Observed Unit Test Results (`SUMMARY: total=14, failed=0, skipped=0`)

1. `[PASS] com.c2.companion.C2CoreTests.restrictedAppGate_blocksBankingUpiPaymentsAndRedactsSecrets` (`0.039s`)
2. `[PASS] com.c2.companion.C2CoreTests.geminiTts_wakeWord_andEventBus_workAccurately` (`0.05s`)
   - Verified TTS text normalization, TTS audio payload generation (`AUDIO` modality + prebuilt voice), WAV header stripping + 24 kHz PCM16 extraction, wake phrase matching (`"Hey C2 open YouTube"`, `"wake up see to"`), and `C2AgentEventBus` tool status mapping.
3. `[PASS] com.c2.companion.C2CoreTests.voiceEngine_languageMappingAndSpeechErrors` (`0.001s`)
4. `[PASS] com.c2.companion.C2CoreTests.mcpServer_authConstantTimeCheck` (`0.001s`)
5. `[PASS] com.c2.companion.C2CoreTests.liveWireCodec_buildsSetupAndParsesServerFrames` (`0.005s`)
   - Verified `BidiGenerateContentSetup` JSON with verified Live model (`models/gemini-2.5-flash-native-audio-preview-12-2025`), `realtimeInput.audioStreamEnd`, server `error` JSON parsing, `interrupted`, `turnComplete`, `inputTranscription`, `outputTranscription`, and inline PCM chunks.
6. `[PASS] com.c2.companion.C2CoreTests.actionGuard_enforcesPerceiveFirstLoopBreakReadOnlyAndSanitizer` (`0.024s`)
7. `[PASS] com.c2.companion.C2CoreTests.skillRepository_addDedupToggleAndDelete` (`0.018s`)
8. `[PASS] com.c2.companion.C2CoreTests.llmClient_classifiesHttpErrorsWithoutBillingMisclassificationAndPurgesBackupKeys` (`0.035s`)
   - Verified 400/401/403/404/429 classification, prevented Google `"plan and billing details"` 429 text from turning into false `OUT_OF_CREDIT`, and confirmed legacy backup keys are purged safely without removing the primary key or user memories.
9. `[PASS] com.c2.companion.C2CoreTests.taskStore_pauseResumeCancelAndRecovery` (`0.005s`)
10. `[PASS] com.c2.companion.C2CoreTests.avatarInteraction_touchZonesAndAbuseClassifier` (`0.002s`)
11. `[PASS] com.c2.companion.C2CoreTests.performanceProfile_selectsLowTierFor2GbRamAndPaginatesHistory` (`0.023s`)
12. `[PASS] com.c2.companion.C2CoreTests.quotaFallback_deduplicatesNotice_keepsReplyClean_andRecoversPrimaryModel` (`0.435s`)
    - Mocked `/v1beta/models` catalog with `supportedGenerationMethods` (`generateContent` & `bidiGenerateContent`), simulated `gemini-3.8-flash` 429 `RequestsPerDay`, verified clean fallback to verified `gemini-3.5-flash-lite` with zero quota message leakage into reply text, verified Turn 2 cooldown prevented redundant doomed requests to the primary model, verified `probeAndRecoverPrimaryModel()` restored `gemini-3.8-flash` and cleared `C2RuntimeStateManager.state.value.systemModelNotice`, and verified `ReplySanitizer.stripLegacyQuotaPrefix()` cleaned historical polluted messages.
13. `[PASS] com.c2.companion.C2CoreTests.memoryRepository_searchDedupAndBackupRoundTrip` (`0.002s`)
14. `[PASS] com.c2.companion.C2CoreTests.wakeWordStateMachine_and_audioCoordinator_preventConflicts` (`0.004s`)
    - Verified all `WakeWordStateMachine` states (`DISABLED`, `PERMISSION_REQUIRED`, `ERROR`, `INITIALISING`, `ACTIVE`, `PAUSED`, `TRIGGERED`), confirmed `WakeWordState.PAUSED` never mutates `AssistantRunState.READY` or `GeminiLiveState`, and verified `C2AudioCoordinator` mutual exclusion (yielding Wake Word & stopping TTS when `MicOwner.GEMINI_LIVE` starts, rejecting duplicate `MicOwner.WAKE_WORD` / `PlaybackOwner.GEMINI_TTS` during Live, and firing `onMicrophoneAvailableForWake()` when Live releases the mic).

---

## 3. Mandatory Test Plan Coverage Matrix

- **TEST 1 (Genuine Gemini Live)**: `LiveWireCodec` wire setup/frame/error tests + `/v1beta/models` `bidiGenerateContent` discovery verified in automated tests; full microphone-to-speaker live audio conversation requires physical Android hardware + active Gemini API key.
- **TEST 2 (Text chat with Gemini TTS)**: Payload construction, WAV stripping, and reply normalization verified in JVM tests (`geminiTts_wakeWord_andEventBus_workAccurately`); playback requires device speaker & API key.
- **TEST 3 (Wake word)**: `WakeWordStateMachine` transitions (`DISABLED`, `PERMISSION_REQUIRED`, `INITIALISING`, `ACTIVE`, `PAUSED`, `TRIGGERED`, `ERROR`) + phrase matcher verified in JVM tests; physical background voice detection depends on device Android 12 foreground mic HAL & permission grant.
- **TEST 4 & TEST 5 (Quota, Fallback & Recovery)**: Simulated primary 429 RPD, cooldown avoidance, clean reply preservation, and `probeAndRecoverPrimaryModel()` recovery all verified under mocked OkHttp interceptor in `quotaFallback_deduplicatesNotice_keepsReplyClean_andRecoversPrimaryModel`.
- **TEST 6 (Resource Management)**: Mutual exclusion across `MicOwner` & `PlaybackOwner` verified in `wakeWordStateMachine_and_audioCoordinator_preventConflicts`.
- **TEST 7 (Background Operation)**: Manifest permissions (`FOREGROUND_SERVICE_MICROPHONE`, `SYSTEM_ALERT_WINDOW`), `C2ForegroundService`, and `C2OverlayService` wired cleanly; requires on-device validation across OEM background policies.

---

## 4. Remaining Limitations

- Automated tests execute on headless JVM (`testDebugUnitTest`) with mocked HTTP / Android framework stubs (`isReturnDefaultValues = true`). Hardware microphone capture (`AudioRecord`), `AudioTrack` output, and live Google AI WebSocket sessions must be verified on the target Android 12 device with a valid Primary Gemini API key.
