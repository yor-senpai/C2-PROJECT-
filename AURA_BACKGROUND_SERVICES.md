# AURA Background Services Report

> **Sources Verified**:
> - `aura-android/app/src/main/AndroidManifest.xml`
> - `aura-android/app/src/main/java/com/aura/aura_ui/AuraApplication.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/AssistantForegroundService.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/WakeWordListeningService.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/LiveUpdateNotificationHelper.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/overlay/AuraOverlayService.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/notifications/AuraNotificationListenerService.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/agent/ledger/RunLedger.kt`, `RunLedgerPersister.kt`, `RunLedgerStore.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/agentcore/Scheduler.kt`, `ThreadStore.kt`, `RunLedger.kt`

---

## 1. Declared Foreground Services (`AndroidManifest.xml`)

AURA declares three long-lived foreground-capable services plus two system-bound services:

1. **`AssistantForegroundService`** (`foregroundServiceType="microphone|connectedDevice"`):
   - Core owner of `McpServerController` (on-device MCP server & WebRTC LAN transport), `StatusController` (live agent phase verb), and `AppPerceptionBridge`.
   - **Android 14+ FGS Permission Guard**: Checks `RECORD_AUDIO` before requesting `FOREGROUND_SERVICE_TYPE_MICROPHONE` so OS startup never crashes with `SecurityException`.
   - **Process Death Mitigation**: In `onTaskRemoved()`, schedules an `AlarmManager` restart when Keep-Alive (`PREF_KEEP_ALIVE`) is enabled.
2. **`WakeWordListeningService`** (`foregroundServiceType="microphone|specialUse"`):
   - Drives background `"Hey AURA"` wake-word detection.
   - Controlled by `wake_word_enabled` in `aura_settings` SharedPreferences; includes a visible notification with an immediate stop action and watchdog recovery.
3. **`AuraOverlayService`** (`foregroundServiceType="microphone|specialUse"`):
   - Floating glass/status chip and `TouchWatchOverlay` + `keepScreenOnView` overlay across apps while tasks run.
4. **System-Bound Services**:
   - `AuraAccessibilityService` (`BIND_ACCESSIBILITY_SERVICE`)
   - `AuraNotificationListenerService` (`BIND_NOTIFICATION_LISTENER_SERVICE`) — also unlocks `MediaSessionManager.getActiveSessions` (`AppNotificationBridge.kt`).
   - `AuraKeyboardService` (`InputMethodService` for IME text injection fallback).

---

## 2. Background Task Execution & WorkManager (`agentcore/Scheduler.kt`)

- **WorkManager Periodic Scheduler (`Scheduler.kt`, `JobRunner`)**:
  - Uses WorkManager (~15-minute minimum periodic cadence) for scheduled reminders, digests, and unattended background routines.
  - Also uses notification triggers/pokes (`AuraNotificationListenerService.onNotificationPosted` -> `AgentCore.ifAlwaysOn(this)`) to wake event-driven agent handlers cleanly without busy polling.
- **Unattended Background Safety**:
  - Event-driven/background triggers go through `SafetyGate` and context assembly (`ContextAssembler`) so background execution cannot arbitrarily spray destructive actions without user-configured rules.

---

## 3. Persistent Task State & Recovery (`RunLedger`, Room `agentcore.db`)

AURA prevents lost multi-step workflows via two persistence layers:

1. **Debounced Run Ledger (`agent/ledger/RunLedgerPersister.kt` & `RunLedgerStore.kt`)**:
   - Tracks task steps (`set_plan`, `mark_step`), `PauseCheckpoint`, and `ResumePreamble`.
   - `RunLedgerPersister` debounces disk writes (`debounceMs = 500L`) so rapid gesture updates do not thrash `EncryptedJsonStore`, and exposes a synchronous **`flush()`** invoked in run teardown `finally` blocks so completed runs always record `endReason="completed"` (avoiding false crash-recovery prompts on restart).
2. **Thread & Message Database (`agentcore/ThreadStore.kt`)**:
   - Uses Room database (`agentcore.db` schema v4) with FTS4 full-text search so background threads, reminders, and active turns survive process restarts.

---

## 4. Notification Architecture (`LiveUpdateNotificationHelper.kt` & `AuraNotificationListenerService.kt`)

### Outbound Status Notifications (`LiveUpdateNotificationHelper.kt`)
- Solves OS-version notification bugs with **three separate notification channels** (because Android forbids downgrading an existing channel's importance programmatically):
  1. **Android 16+ (`Build.VERSION_CODES.BAKLAVA` / `SDK_INT >= 36`)**: Channel `aura_live_update_v2` (`IMPORTANCE_HIGH` + `VISIBILITY_PUBLIC`) using `Notification.ProgressStyle` + `setShortCriticalText` + `android.requestPromotedOngoing` extra so status verbs appear as a **Promoted Ongoing status-bar pill**.
  2. **Pre-Android 16 (`SDK_INT < 36`)**: Channel `aura_live_update_quiet_v3` (`IMPORTANCE_LOW`), keeping the status update in the notification shade without flashing disruptive heads-up banners on every tool step (explicitly fixes a Redmi / Android 13 bug noted in source comments).
  3. **Idle Silent Channel**: `SILENT_CHANNEL_ID` (`IMPORTANCE_MIN`, no sound/vibration/badge, `VISIBILITY_SECRET`) to hold a Keep-Alive service cleanly with zero visual clutter when `ChipVisibilityPolicy.Mode.SILENT` applies.

### Inbound Event Sense (`AuraNotificationListenerService.kt`)
- Feeds active notification waiting summaries (`NotificationBrief(app, sender)`) to `AuraStateStore`.
- **Privacy Filter Confirmed**: Intentionally forwards **app label and sender only — never the message body** into the Google Live greeting prompt (`AuraNotificationListenerService.kt` lines 55–57). Full content & `RemoteInput` direct-reply live in `AppNotificationBridge.kt` behind MCP tool policy.

---

## 5. Battery & Connectivity Behavior

- **Disabled Persistent Screen Mirroring (`ScreenCaptureManager.kt`)**: `AccessibilityCapturePolicy.MIRROR_ENABLED = false` blocks `MediaProjection` + `VirtualDisplay` from compositing continuously when idle, switching screen capture to on-demand `AccessibilityService.takeScreenshot()`.
- **UI Tree Settle Quiescence (`ScreenSettle`)**: Avoids aggressive polling loops by waiting for accessibility events (`typeWindowContentChanged` / signature stability under a `1.5 s` cap) rather than repeatedly capturing bitmaps.
- **Connectivity**: Network outages are surfaced explicitly via `ProviderOutage` and `QuotaExhaustion` classification rather than endless background socket churn.
