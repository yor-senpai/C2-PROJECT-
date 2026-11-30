# C2 Architecture

## Overview
C2 (`com.c2.companion`) is a native Kotlin Jetpack Compose Android AI companion built for **2 GB RAM** devices.

- **UI (`ui/C2App.kt`, `ui/theme/C2Theme.kt`)**: Purple glassmorphism interface with C2 avatar poses (`IDLE`, `THINKING`, `TALKING`, `UPSET`, `BOUNDARY`) and explicit status indicators.
- **Agent (`agent/C2AgentLoop.kt`, `agent/LlmClient.kt`, `agent/C2Personality.kt`)**: Bounded 8-step tool loop with 20s/22s provider deadlines, instant cancellation, and user confirmation for HIGH-risk tools.
- **Accessibility & Actions (`accessibility/C2AccessibilityService.kt`, `OcrFallback.kt`, `RestrictedAppGate.kt`)**: Accessibility-tree-first screen reading, on-demand ML Kit OCR, gesture dispatch, and post-action UI mutation verification.
- **Voice (`voice/GeminiLiveClient.kt`, `voice/C2VoiceCommandEngine.kt`)**: Mode A (Gemini Live bidirectional PCM WebSocket) and Mode B (Android `SpeechRecognizer` + `TextToSpeech`).
- **Background & Tasks (`services/C2ForegroundService.kt`, `tasks/C2BackgroundWorker.kt`, `tasks/C2TaskStore.kt`)**: Foreground service for active sessions + WorkManager for network-constrained background tasks.
- **Memory & Skills (`memory/C2EncryptedStore.kt`, `memory/C2MemoryRepository.kt`, `skills/C2SkillRepository.kt`)**: AES256-GCM `EncryptedSharedPreferences` for API keys, memories, history, and skills.
- **MCP Server (`mcp/C2McpServer.kt`)**: Optional local-only (`127.0.0.1:8765`) bearer-authenticated JSON-RPC MCP endpoint.
