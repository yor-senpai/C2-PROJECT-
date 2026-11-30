# AURA Reverse Engineering Report

> **Source inspected**: `https://github.com/Dinesh210805/aura-android-use` (`main`, cloned locally to `$TMPDIR/aura-android-use`).
> **APK note**: `/storage/emulated/0/MT2/apks/AURA Assistant_1.0.712.apk` (155 MB) returned `Permission denied` from Termux user `u0_a232`; all findings below are verified directly from the official AURA source repository.

## 1. High-Level Architecture

AURA (`com.aura.aura_ui`) is a multi-module Kotlin/Android project (`aura-android/`) consisting of:
- **`:app`** (`com.aura.aura_ui.feature`): Jetpack Compose UI, Hilt DI (`AuraApplication`), Koog-based on-device `AuraAgent`, AccessibilityService (`AuraAccessibilityService`), Voice pipelines (`LiveVoice`, `WakeWordListeningService`, `MoonshineStt`, `PiperSpeaker`), Foreground Services (`AssistantForegroundService`), Room/WorkManager/EncryptedJsonStore persistence, and On-device Perception (UI tree + ML Kit OCR + OmniParser ONNX).
- **`:mcp-server`** (`com.aura.mcp`): Embedded Kotlin MCP Server (`io.modelcontextprotocol:kotlin-sdk-server`) with in-process transport for the on-device agent and WebRTC DataChannel transport (`com.aura.mcp.lan`) for `aura-mcp-connect` desktop clients.

## 2. Entry Points & Lifecycle
- `AuraApplication.onCreate()` (`aura-android/app/src/main/java/com/aura/aura_ui/AuraApplication.kt`):
  - Hydrates `AppearanceStore`, `DiagnosticsStore`, `RemoteGateManager`, `RecordableVoiceStore`, and `ReadScreenImageStore`.
  - Restarts `WakeWordListeningService` if `wake_word_enabled` is true in `aura_settings` SharedPreferences.
  - Starts `AgentCore` in an `IO` coroutine scope.
- `MainActivity.kt`: Single-task launcher activity supporting `aura://mcp/oauth` deep links and transparent overlay/splash styling.
- `AndroidManifest.xml`: `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36`, declares `RECORD_AUDIO`, `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `QUERY_ALL_PACKAGES`, `BIND_ACCESSIBILITY_SERVICE`, `POST_NOTIFICATIONS`, etc.

## 3. Licensing
- **Primary License**: GNU AGPL-3.0 (`LICENSE`).
- **Linking Exception**: `LICENSE-EXCEPTION.md` grants Section 7 permission to link against Google Play Services, Firebase SDKs, and Google ML Kit.
- **Third-Party Notices**: `THIRD_PARTY_NOTICES.md` lists OmniParser (`AGPL-3.0`), Silero VAD (`MIT`), Sherpa-ONNX (`Apache-2.0`), Koog (`Apache-2.0`), MCP Kotlin SDK (`MIT`), Stream WebRTC (`Apache-2.0`).
