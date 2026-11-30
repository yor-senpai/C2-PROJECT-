# C2 Test & Verification Report

> **Branch**: `aura-feature-integration`  
> **Package ID**: `com.c2.companion` · **Application Name**: `C2` (`versionName="4.1.0-aura-c2"`, `versionCode=13`)  
> **Verification Environments**:
> 1. **GitHub Actions CI (`ubuntu-latest`, JDK 17)** — Gradle `./gradlew testDebugUnitTest --no-daemon --stacktrace`, `./gradlew assembleRelease --no-daemon --stacktrace`, `aapt2 dump badging`.
> 2. **Local REA (`rea@7.0.0`, Apktool `3.0.3`, APK Signature Reader)** — Static inspection of the downloaded CI-built APK.
> 3. **Physical Device / Emulator Runtime**: **Not executed** in this environment because no Android device (`adb`) or emulator is attached.

---

## 1. Automated JVM Unit Tests (`./gradlew testDebugUnitTest`)

Executed on CI Run `46436897323` (`commit 1701ec6`): **10 / 10 passed, 0 failed, 0 skipped**.

| Test Case (`com.c2.companion.C2CoreTests`) | Status | Duration | Verified Behavior |
|---|---|---|---|
| `memoryRepository_searchDedupAndBackupRoundTrip` | PASS | 0.006s | Case-insensitive deduplication, search query matching, secret redaction (`AIza...`), v2 JSON export + import restore of memories & skills, deletion. |
| `skillRepository_addDedupToggleAndDelete` | PASS | 0.016s | Skill creation, case-insensitive name deduplication, enable/disable toggle, prompt block injection, deletion. |
| `taskStore_pauseResumeCancelAndRecovery` | PASS | 0.005s | `PENDING -> RUNNING -> PAUSED -> PENDING` transition clearing errors, process-kill `RUNNING -> PAUSED` recovery, `CANCELLED` terminal handling, cleanup. |
| `restrictedAppGate_blocksBankingUpiPaymentsAndRedactsSecrets` | PASS | 0.025s | Blocks GPay (`nbu.paisa`), PhonePe, Paytm, WhatsApp Payments, custom CSV blocklist, `upi://` & `tez://` schemes; allows regular browser; redacts API keys & Bearer tokens. |
| `actionGuard_enforcesPerceiveFirstLoopBreakReadOnlyAndSanitizer` | PASS | 0.021s | Blocks blind `tap` before `read_screen` and requires re-observation after screen change; blocks 3x identical loop repeats; blocks writes in `readOnlyMode`; verifies `TurnTaint` wrapper, `[MEMORY: k=v]` extraction, and tool-debris stripping. |
| `llmClient_classifiesHttpErrorsAndRotatesKeys` | PASS | 0.006s | Classifies HTTP `401` (`AUTH_INVALID`), `404` (`MODEL_NOT_FOUND`), `429` per-minute (`retryAfterMs=1500ms`), `429` daily quota (`QUOTA_EXHAUSTED_DAY`), and validates backup-first key slot ordering. |
| `liveWireCodec_buildsSetupAndParsesServerFrames` | PASS | 0.028s | Serializes `models/gemini-3.8-live` setup frame (`voiceName=Aoede`, `inputAudioTranscription`, `sessionResumption`), parses `setupComplete`, `goAway`, `sessionResumptionUpdate`, `interrupted`, `turnComplete`, transcripts, and PCM chunks. |
| `mcpServer_authConstantTimeCheck` | PASS | 0.003s | Verifies constant-time Bearer token matching and rejects malformed schemes, missing headers, or invalid tokens. |
| `avatarInteraction_touchZonesAndAbuseClassifier` | PASS | 0.001s | Validates personal boundary zone hits/misses (`C2AvatarInteraction.hitTestTouchZone`) and abusive vs polite prompt classification (`UPSET` vs `THINKING`). |
| `voiceEngine_languageMappingAndSpeechErrors` | PASS | 0.001s | Validates `hinglish`/`hi`/`en` recognizer tags and human-readable `SpeechRecognizer` error strings. |

---

## 2. CI Release Build & APK Packaging Checks

- **`./gradlew assembleRelease`**: Passed (with R8 minification `isMinifyEnabled = true` and `isShrinkResources = true`).
- **`aapt2 dump badging`**: Confirmed `package: name='com.c2.companion'` and `application-label:'C2'`.

---

## 3. REA Static Binary Verification (`C2-release.apk`)

- **`rea inspect-apk-signature`**:
  - Observed APK Signature Scheme **v2** (`present = true`, `self_consistent = true`, `matches_apk = true`, RSA SHA-256). Note: signed with Android debug signing key because no release keystore secret is configured in CI.
- **`rea decode-android-resources` (Apktool `3.0.3`)**:
  - `package_name`: `com.c2.companion`
  - `version_name`: `4.1.0-aura-c2` · `version_code`: `13`
  - `minSdkVersion`: `26` · `targetSdkVersion`: `35`
  - `decoded_file_count`: `441`
  - Declared Components Verified: `MainActivity`, `C2AccessibilityService` (`BIND_ACCESSIBILITY_SERVICE`), `C2NotificationListenerService` (`BIND_NOTIFICATION_LISTENER_SERVICE`), `C2ForegroundService` (`foregroundServiceType="microphone|specialUse"`), `android:icon="@mipmap/ic_launcher"`, `android:allowBackup="false"`, `android:largeHeap="false"`, `android:usesCleartextTraffic="false"`.
- **REA Provider Limitation Observed**:
  - `rea inspect-android-package` and `rea search-android-classes` returned `unsupported_provider` (`Expected engine 0.8.0; JAR reported 0.7.1`) in the pre-installed JADX environment; full class/method verification relies on Kotlin source compilation (`compileReleaseKotlin`), R8 shrink pass, and JVM tests.

---

## 4. Device / Manual Verification Checklist (Pending Hardware)

Because no physical Android phone or emulator is attached via `adb` here, the following end-to-end checks must be verified manually after installing `C2-release.apk` on device:
1. Launch `C2`, verify Settings scrolling, add primary & backup Gemini keys, and tap **Verify Key**.
2. Tap Photo picker, attach a gallery photo, send a multimodal query, and test **Cancel** mid-request + **Retry** on failure.
3. Grant Accessibility & Notification access via Permission Health buttons and verify `read_screen` / `read_notifications` / `system_intent` (e.g., set timer) and `RestrictedAppGate` refusal on GPay/banking apps.
4. Test Gemini Live (`models/gemini-3.8-live`) bidirectional speech + barge-in interrupt, plus Command Mic + `"go to sleep"`, plus opt-in Video Avatar toggle and boundary touch zone response.
