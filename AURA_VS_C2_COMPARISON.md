# AURA vs C2 Architecture & Migration Comparison

> **Baselines Compared**:
> 1. **AURA** (`aura-1.0.712.apk` + `Dinesh210805/aura-android-use` HEAD `a46a4b4`)
> 2. **C2 v3.1.2 / Web** (`C2_Ai_3.1.2-hang-cancel-mic-fix.apk` — 2.1 MB WebView + React/Vite `c2-web/` + `c2-backend.js`/`c2-voice.js`/`c2-native-enhancements.js`)
> 3. **C2 Native v4.0.0 Baseline** (`C2-v4.0.0-aura-c2.apk` — 25.2 MB native Kotlin Compose skeleton on branch `aura-inspired-c2`)

---

## Executive Summary

C2 v4.0.0 established the native Kotlin Jetpack Compose shell (`com.c2.companion`, `app_name = "C2"`, purple glassmorphism, 5 avatar poses, basic `C2AgentLoop`, `C2AccessibilityService`, `C2McpServer`, `C2EncryptedStore`, `GeminiLiveClient`), **but left major functional regressions vs both `c2-web`/`v3.1.2` and AURA**, including stale default Gemini models, missing multi-key rotation & quota classification, thread-unsafe UI callbacks from OkHttp/WebSocket threads, lack of AEC/`setupComplete`/`sessionResumption` in Gemini Live, incomplete Skills/Tasks/Memory management UI, missing C2 launcher icons & animated avatar motion/touch boundaries, missing ActionGuard/RestrictedApp UPI coverage, and FGS crash risks on Android 14+ without `RECORD_AUDIO`.

---

## Subsystem-by-Subsystem Comparison (9-Point Matrix)

### 1. Agent Architecture
1. **AURA Implementation**: JetBrains Koog `AIAgent` (`auraVisionToolLoopStrategy`) + `agentcore/AgentEngine` with `RunBudget`, `RunLedger`, `ActionGuard`, `TurnTaint`, and `ReplySanitizer`/`ToolCallDebris`.
2. **AURA Source Path**: `aura-android/app/src/main/java/com/aura/aura_ui/agent/AuraAgent.kt`, `agentcore/AgentEngine.kt`, `mcp-server/.../ActionGuard.kt`
3. **C2 Implementation**: `v3.1.2` uses JS/Node `server.ts` + 30s chat timeout banner; `v4.0.0` uses `C2AgentLoop` (8-step loop parsing `{tool, arguments}` JSON).
4. **C2 Source Path**: `android/app/src/main/java/com/c2/companion/agent/C2AgentLoop.kt`, `c2-web/server.ts`, `v312-assets/assets/assets/c2-backend.js`
5. **Missing Functionality**: `perceive_first` and repeated-action loop blocking (`ActionGuard`), `TurnTaint` prompt-injection delimiter, `ReplySanitizer`/`ToolCallDebris` JSON leakage stripping, inline `[MEMORY: key=value]` tag extraction (`v3.1.2` feature missing in `v4.0.0`), multi-step task plan progress, multimodal image prompt input.
6. **Existing Bugs**: Single unguarded JSON parser breaks if model wraps multiple blocks or leaks tool preamble; cancel/failure doesn't preserve retryable failed turn cleanly.
7. **Recommended Improvement**: Upgrade `C2AgentLoop` with deterministic `ActionGuard` (`perceive_first`, duplicate call/stuck-loop breaker, `confirm_before_finish`), `TurnTaint` fencing around untrusted screen/notification text, `ToolCallDebris` sanitization, inline `[MEMORY: ...]` extraction, and multimodal image attachment support.
8. **Migration Plan**: Enhance `C2AgentLoop.kt` + add `ActionGuard.kt` + keep pure Kotlin logic testable on JVM (`C2CoreTests.kt`).
9. **Test Requirements**: Unit tests for `ActionGuard` (loop detection, perceive-first gate), `ToolCallDebris` stripping, `[MEMORY: k=v]` extraction, and clean cancellation state.

### 2. Voice Engine & Gemini Live (`Gemini Live`, `STT`, `TTS`, `Audio Streaming`, `Mic Lifecycle`, `Interruption`)
1. **AURA Implementation**: `LiveVoice.kt` (`models/gemini-3.8-live`, awaits `setupComplete`, `inputAudioTranscription`/`outputAudioTranscription`, `contextWindowCompression`, `sessionResumption`, `goAway`), `CommAudio` AEC (`MODE_IN_COMMUNICATION`), `PcmStreamPlayer` immediate `AudioTrack` `pause()+flush()+release()` barge-in, single mic lock, plus local `MoonshineStt`/`PiperSpeaker`/`OpenWakeWordDetector`.
2. **AURA Source Path**: `voice/live/LiveVoice.kt`, `voice/live/LiveWire.kt`, `voice/MicStream.kt`, `audio/PcmStreamPlayer.kt`, `voice/local/LocalVoice.kt`, `voice/OpenWakeWordDetector.kt`
3. **C2 Implementation**: `v3.1.2` had `c2-voice.js` with 30 Gemini voices, speed slider, `hinglish`/`hi`/`en` selection, synthesized mic chimes (`playTapSound`), and Native `SpeechRecognizer` bridge; `v4.0.0` has `GeminiLiveClient.kt` + `C2VoiceCommandEngine.kt` (`SpeechRecognizer` + Android `TextToSpeech`).
4. **C2 Source Path**: `android/.../voice/GeminiLiveClient.kt`, `android/.../voice/C2VoiceCommandEngine.kt`, `v312-assets/.../c2-voice.js`
5. **Missing Functionality**: `v4.0.0` lacks `setupComplete` await, `realtimeInput.audio` (uses deprecated `mediaChunks`), `inputAudioTranscription`/`outputAudioTranscription`, `speechConfig` voice selection (30 voices like `Aoede`, `Kore`), `sessionResumption`/`goAway` reconnect, `CommAudio` AEC, single-mic arbitration (live vs STT), TTS speed/pitch/language controls (`hinglish`/`hi-IN`/`en-US`), mic tap sound feedback, and optional local Gemini REST TTS or Android TTS parity. **Wake word**: AURA uses ~26 MB ONNX (`hey_aura.onnx` + `embedding` + `mel`) — intentionally **omitted** by default on C2 for 2 GB RAM (replaced by manual mic/Live toggle + optional foreground push-to-talk + `"go to sleep"` voice command from `v3.1.2`).
6. **Existing Bugs (`v4.0.0`)**:
   - `GeminiLiveClient` defaults to stale `models/gemini-2.0-flash-live-001` instead of `models/gemini-3.8-live`.
   - Mutates Compose UI state (`onCaption`, `onState`, `onError`) directly from OkHttp/background threads -> UI race/crash risk.
   - No `AudioRecord.STATE_INITIALIZED` check, no `RECORD_AUDIO` permission guard before `startRecording()`, and `player?.write` lacks `IllegalStateException` guard during teardown.
   - `interruptPlayback()` tries to resume paused track with `play()` after `flush()` instead of cleanly resetting playback state for next turn / stopping TTS simultaneously.
   - Android 14+ `C2ForegroundService` declares `foregroundServiceType="microphone|specialUse"` unconditionally even without `RECORD_AUDIO` permission (`SecurityException`).
7. **Recommended Improvement**: Create `CommAudio.kt`, upgrade `GeminiLiveClient.kt` to `models/gemini-3.8-live` + `setupComplete` + `sessionResumption` + `goAway` + `speechConfig` + `Dispatchers.Main` dispatching + AEC + safe `AudioTrack` flush barge-in, upgrade `C2VoiceCommandEngine.kt` with `hinglish`/`hi-IN`/`en-US` locale switching, speed control, `ToneGenerator`/short PCM earcons, and exclusive mic arbitration.
8. **Migration Plan**: Refactor `GeminiLiveClient.kt` + `C2VoiceCommandEngine.kt` + add `CommAudio.kt` & `LiveWireParser` helper (unit-tested on JVM).
9. **Test Requirements**: JVM unit tests for LiveWire setup/transcript/`goAway`/`sessionResumption` JSON parsing, speech error codes, voice selection validation, and mic state transitions.

### 3. Background Execution, Task Persistence, Recovery & Notifications
1. **AURA Implementation**: `AssistantForegroundService` (FGS `RECORD_AUDIO` guard, `onTaskRemoved` `AlarmManager`), `AgentCore/Scheduler` (15-min WorkManager + notifications), `RunLedgerPersister` (debounced + teardown `flush()`), `LiveUpdateNotificationHelper` (Android 16 `ProgressStyle` / `< 36` `IMPORTANCE_LOW` / silent `IMPORTANCE_MIN`), `AuraNotificationListenerService` (app+sender-only prompt feed).
2. **AURA Source Path**: `services/AssistantForegroundService.kt`, `services/LiveUpdateNotificationHelper.kt`, `notifications/AuraNotificationListenerService.kt`, `agent/ledger/RunLedgerPersister.kt`, `agentcore/Scheduler.kt`
3. **C2 Implementation**: `C2ForegroundService.kt`, `C2BackgroundWorker.kt`, `C2TaskStore.kt`.
4. **Missing Functionality**: `PAUSE`/`CANCELLED` task states, cooperative `isStopped` check inside `C2BackgroundWorker`, unattended background read-only safety rule, restart recovery (`RUNNING -> PENDING` reset or resumable marker), completion/error notifications, and notification actions (`Stop`/`Pause`) + separate quiet notification channels for pre-API-36 vs idle.
5. **Existing Bugs**:
   - `C2ForegroundService.onStartCommand` starts foreground with `microphone|specialUse` manifest flags without runtime Android 14+ `RECORD_AUDIO` guard.
   - `C2BackgroundWorker` marks failed (`"Error: ..."`) or paused tasks as `COMPLETED`.
   - `C2App.kt` Tasks dialog shows only first 5 items and has no Pause/Cancel/Retry/Clear buttons.
6. **Recommended Improvement**: Add Android 14+ FGS type guard (`SPECIAL_USE` unless mic active & permitted), STOP Broadcast action on foreground notification, quiet/active notification channels, `PAUSED`/`CANCELLED`/`FAILED` states in `C2TaskStore` with pause/resume/cancel/retry + crash recovery on boot/process start, and unattended read-only guard in `C2BackgroundWorker`.
7. **Migration Plan**: Upgrade `C2ForegroundService.kt`, `C2TaskStore.kt`, `C2BackgroundWorker.kt`, `C2Application.kt`, and `C2App.kt`.
8. **Test Requirements**: Unit tests for `C2TaskStore` pause/resume/cancel/retry, failure state handling, and interrupted `RUNNING` task recovery.

### 4. Accessibility, Screen Understanding & Android Actions
1. **AURA Implementation**: `UITreeExtractor` (`MAX_DEPTH=60`, `MAX_ELEMENTS=800`, `ownPackage` filter), `UITreeValidator`, `GestureInjector` (`executeStroke` two-dispatch hold, bounds clamping), `ControlLockStore` (`human > agent > mcp`, self-action echo suppression), `DeepLinkTools` (`list`/`resolve`/`open`), `SystemIntentTools`, `PostActionObservation`, `RestrictedAppAccessibilityGate`.
2. **AURA Source Path**: `accessibility/UITreeExtractor.kt`, `gesture/GestureInjector.kt`, `services/ControlLockStore.kt`, `mcp-server/.../DeepLinkTools.kt`, `SystemIntentTools.kt`
3. **C2 Implementation**: `C2AccessibilityService.kt` (tree dump + `GestureDescription` tap/swipe/scroll/setText + basic mutation check + notification panel), `OcrFallback.kt` (on-demand ML Kit), `RestrictedAppGate.kt`, `C2ToolRegistry.kt`.
4. **Missing Functionality**: Depth/node caps lower or unguarded on deep Compose UIs; missing `press_enter`, `double_tap`, `long_press`, `clipboard`, `list_app_deeplinks`, `resolve_deeplink`, `set_alarm`/`set_timer`/`dial`/`compose_sms`/`navigate` structured `system_intent` ladder, post-action observation on `swipe`/`scroll`/`launch_app`, and optional Notification reader.
5. **Existing Bugs**:
   - `RestrictedAppGate` only lists 14 substrings (missing Indian UPI/wallet apps like `gpay`/`nbu.paisa`/`phonepe`/`paytm`, `upi://` deep link URI scheme, authenticator/password apps, plus user-added restricted packages).
   - `tap`/`swipe`/`scroll`/`launch_app`/`open_deeplink` in `C2ToolRegistry` bypass `RestrictedAppGate` and `SecretPatterns` screening.
   - `OcrFallback` doesn't guarantee `bitmap.recycle()` inside the caller cleanly when exception occurs.
6. **Recommended Improvement**: Expand `RestrictedAppGate` + `SecretPatterns` enforcement across *all* UI/deep-link/clipboard/intent tools; add `double_tap`, `long_press`, `press_enter`, `clipboard`, `list_app_deeplinks`, `resolve_deeplink`, structured `system_intent` actions (`set_alarm`, `set_timer`, `dial`, `compose_sms`, `add_calendar_event`, `share_text`, `navigate`), `ownPackage` filtering + deeper tree walk (`MAX_DEPTH=50`, `MAX_ELEMENTS=400` bounded for 2 GB RAM), and verified post-action screen state.
7. **Migration Plan**: Upgrade `RestrictedAppGate.kt`, `C2AccessibilityService.kt`, `OcrFallback.kt`, `C2ToolRegistry.kt`, `c2_accessibility_service_config.xml`.
8. **Test Requirements**: Unit tests for `RestrictedAppGate` (UPI schemes, wallets, banking, user deny-list), `SecretPatterns` redaction, and deep-link/system-intent confirmation gating.

### 5. MCP Server
1. **AURA Implementation**: `:mcp-server` Kotlin MCP SDK + Ktor + WebRTC LAN DataChannel (`aura-mcp-connect` PIN pairing) + `SensitivePolicy` + `McpAuditLogger`.
2. **AURA Source Path**: `mcp-server/.../McpServerController.kt`, `McpServerBuilder.kt`, `SensitivePolicy.kt`
3. **C2 Implementation**: `C2McpServer.kt` — lightweight localhost (`127.0.0.1:8765`) JSON-RPC TCP HTTP server with bearer token auth.
4. **Missing Functionality**: `initialize`, `prompts/list`, `resources/list` MCP standard methods; HIGH-risk action safety refusal in unattended headless MCP calls (`HIGH` risk actions require confirmation or explicit user opt-in); socket `soTimeout` guard; constant-time token comparison.
5. **Existing Bugs**: Standard string `==` token comparison; no `soTimeout` on accepted sockets (stalled clients hold coroutines); `tools/call` executes `MEDIUM`/`HIGH` risk tools directly without MCP risk boundary.
6. **Recommended Improvement**: Retain lightweight pure-Kotlin `ServerSocket` on `127.0.0.1:8765` (zero WebRTC/Ktor bloat for 2 GB RAM), add `MessageDigest.isEqual` auth check, `soTimeout = 10_000`, `initialize`/`prompts/list`/`resources/list` support, and block unattended `HIGH`-risk tools unless explicitly allowed by C2 settings.
7. **Migration Plan**: Upgrade `C2McpServer.kt`.
8. **Test Requirements**: Unit tests validating JSON-RPC routing (`initialize`, `tools/list`, `tools/call` auth failure, high-risk block).

### 6. Memory, Skills & Model Routing
1. **AURA Implementation**: Room `agentcore.db` v4 + FTS4 + `EncryptedJsonStore` + `Memory.kt` + `Skills.kt` (`SKILL.md`) + idle `Learning.kt` + `ModelCatalog` (`gemini-3.5-flash-lite`) + `QuotaExhaustion` (`PER_MINUTE`/`PER_DAY`/`OUT_OF_CREDIT`) + `AgentRetryPolicy` + multi-provider fallback.
2. **AURA Source Path**: `agentcore/Memory.kt`, `Skills.kt`, `Learning.kt`, `agent/llm/QuotaExhaustion.kt`, `ModelCatalog.kt`, `AgentRetryPolicy.kt`
3. **C2 Implementation**: `v3.1.2` had primary+backup API keys + quota switch notice + chat/TTS model settings + `[MEMORY: k=v]` extraction + `c2_state.json`; `v4.0.0` has `C2EncryptedStore`, `C2MemoryRepository` (40 msgs history + memories), `C2SkillRepository`, single-key `LlmClient` (`gemini-2.5-flash`).
4. **Missing Functionality**: Primary + backup key rotation, fallback model routing, HTTP `401`/`403`/`404`/`429`/`503` quota classification (`PER_MINUTE` vs `PER_DAY` vs `OUT_OF_CREDIT`), memory search & edit/delete UI, validated backup JSON import/restore (`v4.0.0` only had `exportBackupJson()`), duplicate memory deduplication, full Skills CRUD UI, and secure keystore fallback warning (instead of silent unencrypted `_fallback`).
5. **Existing Bugs (`v4.0.0`)**:
   - `LlmClient` defaults to older `gemini-2.5-flash` with single key and zero classification/rotation/backoff.
   - `C2EncryptedStore` silently drops down to plain `SharedPreferences` (`_fallback`) without surfacing status.
   - UI only lets users *add* a memory or see top 5; users cannot delete/edit/restore memories or create/toggle/delete Skills at all!
6. **Recommended Improvement**: Upgrade `LlmClient.kt` to default `gemini-3.8-flash` with fallback `gemini-3.5-flash-lite` / `gemini-flash-latest` (matching live Google AI docs verified 2026-11-30), primary+backup API key auto-rotation + `QuotaExhaustion` error classifier + bounded retry, `C2MemoryRepository` search/dedup/validated backup import+export, `C2EncryptedStore` status transparency, and full Memory/Skills/Backup UI screens.
7. **Migration Plan**: Upgrade `LlmClient.kt`, `C2EncryptedStore.kt`, `C2MemoryRepository.kt`, `C2SkillRepository.kt`, and `C2App.kt`.
8. **Test Requirements**: Unit tests for HTTP error classification & key rotation, memory search/dedup/export/import round-trip, skill CRUD & prompt formatting.

### 7. C2 Branding, Avatar, UI, Battery & 2 GB RAM Footprint
1. **AURA vs C2**: AURA APK (`aura-1.0.712.apk`) is `161.8 MB` (`228.9 MB` uncompressed: 8 DEX >96 MB, OmniParser 20.6 MB ONNX + ORT + Sherpa + WebRTC + Firebase). C2 `v4.0.0` is `25.2 MB` (`27.5 MB` uncompressed), keeping C2 branding & 5 avatar pose JPEGs (`3.5 MB`), but omitted C2's launcher icon (`mipmap/ic_launcher`), C2's avatar videos (`c2-web` `.mp4`s ~717 KB total), touch boundary zones + `AbuseClassifier`, image gallery attachment picker, Cancel button, Retry button, and scrollable Settings!
2. **Improvements for Upgraded C2**:
   - Copy C2's original launcher icon assets from `C2_Ai_3.1.2-hang-cancel-mic-fix.apk` (`mipmap-*/ic_launcher.png`).
   - Add `resConfigs("en")` + keep `isMinifyEnabled = true`, `isShrinkResources = true`, `arm64-v8a` + `armeabi-v7a`, NO ONNX, NO Sherpa-ONNX, NO WebRTC, NO Firebase.
   - Downsample C2 avatar JPEG drawables & user-selected gallery photos (`BitmapFactory.Options(inSampleSize)`) cleanly; offer opt-in low-RAM Video Avatar toggle (using lightweight muted `VideoView` with C2's ~116-173 KB `.mp4` loops) alongside zero-overhead Pose mode + native Kotlin `TouchBoundaryOverlay` + `AbuseClassifier` (`IDLE`, `THINKING`, `TALKING`, `UPSET`, `BOUNDARY`).
   - Fix non-scrollable Settings dialog overflow, add primary/backup key manager with Verify & Get Key link, add Cancel button during thinking & Retry button on failed/cancelled messages, and add Permission Health Checklist.
