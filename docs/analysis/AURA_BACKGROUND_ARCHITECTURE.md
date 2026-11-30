# AURA Background & Task Architecture

> **Source files inspected**:
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/AssistantForegroundService.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/WakeWordListeningService.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/LiveUpdateNotificationHelper.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/StatusController.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/agent/AgentRunBridge.kt`

## 1. Foreground Services
- **`AssistantForegroundService` (`LifecycleService`)**:
  - Owns the `McpServerController` (on-device MCP server + WebRTC LAN bridge), `StatusController` (live status-bar chip transitions), and `AppPerceptionBridge`.
  - Supports **Keep-Alive mode** (`PREF_KEEP_ALIVE`) to persist background connectivity with a foreground notification (`CONNECTED_DEVICE` / `SPECIAL_USE`).
- **`WakeWordListeningService`**:
  - Foreground service (`FOREGROUND_SERVICE_MICROPHONE`) with explicit user toggle (`wake_word_enabled`), visible ongoing notification, and stop action.

## 2. Task Persistence & Status
- `RunLedger` / `RunLedgerPersister` / `RunLedgerStore` (`agent/ledger/`) persist plan steps, pause checkpoints (`PauseCheckpoint`), and resume preambles (`ResumePreamble`).
- `LiveUpdateNotificationHelper` publishes progress and Android 16+ Promoted Ongoing notifications (`POST_PROMOTED_NOTIFICATIONS`).
- `AgentCore.start()` in `AuraApplication` enqueues periodic WorkManager tasks for scheduled digests/tasks.
