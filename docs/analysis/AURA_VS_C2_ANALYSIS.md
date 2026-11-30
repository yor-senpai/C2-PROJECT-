# AURA vs C2 Architecture & Migration Analysis

> **AURA source**: `$TMPDIR/aura-android-use/aura-android/`
> **C2 source**: `C2-PROJECT-/c2-web/` (extracted from `c2-personal-ai-agent-oct-4-2026-3-10-45-pm.zip`) and `v3.1.2-hang-cancel-mic-fix` release notes (`FIX_REPORT_312.md`).

| Subsystem | AURA (`aura-android-use`) | Existing C2 (`c2-web` + 3.1.2 APK) | Migration Strategy for C2 |
|---|---|---|---|
| **App Architecture** | Native Kotlin + Compose + Hilt (`:app`, `:mcp-server`) | React/Vite WebApp + Node `server.ts` (3.1.2 wrapped in Android WebView) | Build native Kotlin Android app (`com.c2.companion`) preserving C2's purple glassmorphism UI, avatar assets, and personality. |
| **Agent Runtime** | Koog `AIAgent` + `InProcessMcpServer` + `RunBudget` | `LiveSession.ts` / `ToolManager.ts` / `server.ts` | Port lightweight Kotlin `C2AgentLoop` with direct Gemini REST/Live + tool registry + cancellation + 20s/30s deadlines. |
| **Voice Input & Live** | `LiveVoice.kt` (Gemini Live WS), `MicStream.kt`, Silero VAD | `VoiceManager.ts` (Web Speech API) + `LiveSession.ts` | Native `AudioRecord` + Gemini Live WebSocket + Android `SpeechRecognizer` fallback + `TextToSpeech` / PCM playback. |
| **Wake Word** | `WakeWordListeningService` + `sherpa-onnx` | Not present | Optional foreground-service wake word / push-to-talk with explicit mic indicator & stop control. |
| **Background & Tasks** | `AssistantForegroundService`, `RunLedger`, WorkManager | None (in-memory UI state) | Add `C2ForegroundService`, `WorkManager`, persistent task store, and ongoing notification controls. |
| **Accessibility & Actions** | `AuraAccessibilityService`, `UITreeExtractor`, `GestureInjector` | Simulated `AndroidBridge.ts` (mocked files/settings) | Implement real `C2AccessibilityService` with `LOOK → UNDERSTAND → CHECK PERMISSION → ACT → VERIFY → REPORT`. |
| **Safety & Risk Gate** | `SensitivePolicy`, `RestrictedAppAccessibilityGate`, `AskUserBroker` | `RiskManager.ts` (`LOW`/`MEDIUM`/`HIGH` + `requiresConfirmation`) | Combine C2's `RiskManager` policies with AURA's restricted-app gate & user confirmation dialog. |
| **Memory & Skills** | `EncryptedJsonStore`, `HistoryMemory`, `assets/skills/` | `MemoryManager.ts` (in-memory JSON + `data/c2_state.json`) | Persist C2 user profile (`Master`), memories, and skills in `EncryptedSharedPreferences` / encrypted local JSON. |
| **MCP Server** | `:mcp-server` (Kotlin MCP SDK + WebRTC LAN) | Not present | Add lightweight in-app tool registry + optional authenticated local MCP endpoint. |
| **2 GB RAM Footprint** | Heavy (~155 MB APK, OmniParser ONNX, Firebase) | Lightweight WebView (~2.08 MB APK) | Keep APK slim (< 25 MB), omit OmniParser ONNX, use Accessibility Tree → on-demand OCR, lazy-load audio. |
