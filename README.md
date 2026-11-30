# C2 — Lightweight Android AI Companion

**C2** (`com.c2.companion`) is an AURA-inspired personal AI companion for Android, built natively in Kotlin and Jetpack Compose and optimized for **2 GB RAM** devices.

## Key Capabilities
- **C2 Identity, Pose & Opt-In Motion Avatar**: Purple glassmorphism UI, downsampled C2 character pose bitmaps (`c2_*.jpg`), opt-in muted video motion mode (`res/raw/c2_*.mp4`), C2 launcher icon (`mipmap/ic_launcher`), interactive personal boundary touch zones, and `C2AvatarInteraction` abuse reaction.
- **Native AI Agent & Multi-Key Quota Resilience**: Bounded 8-step loop (`C2AgentLoop.kt`) with `ActionGuard` (`perceive_first`, loop blocker, read-only background safety), `TurnTaint` untrusted-screen fencing, `[MEMORY: k=v]` extraction, primary + backup Gemini API key auto-rotation, HTTP `401/403/404/429/503` classification, multimodal photo attachments, and HIGH-risk confirmation prompts.
- **Dual Voice Engine (`GeminiLiveClient` + `C2VoiceCommandEngine`)**:
  - **Mode A (Gemini Live)**: Bidirectional WebSocket (`models/gemini-3.8-live`) awaiting `setupComplete`, `CommAudio` AEC routing (`MODE_IN_COMMUNICATION`), `inputAudioTranscription`/`outputAudioTranscription`, `speechConfig` voices, `sessionResumption`/`goAway` reconnect, and immediate `AudioTrack` flush barge-in.
  - **Mode B (Command Pipeline)**: Android `SpeechRecognizer` + `TextToSpeech` with Hinglish/Hindi/English support, speed tuning, `"go to sleep"` voice stop, and earcons.
- **Android Integration & Safety**: Accessibility-tree-first (`read_screen`), on-demand ML Kit OCR fallback (`perceive_screen` with deterministic `bitmap.recycle()`), structured `system_intent` ladder, deep-link discovery/opening, optional `C2NotificationListenerService`, and `RestrictedAppGate` + `SecretPatterns` privacy protection (banking, UPI/wallets, auth/passwords, custom blocklist).
- **Encrypted Vault, Skills, Background Tasks & Local MCP**: AES-256-GCM `EncryptedSharedPreferences`, searchable/deduped memories with full JSON export/import restore, active skills CRUD, Android 14+ FGS type guard + WorkManager background worker with Pause/Resume/Cancel/Retry + process crash recovery, and constant-time bearer-authenticated localhost MCP (`127.0.0.1:8765`).

## License & Attribution
Distributed under GNU AGPL v3.0 (`LICENSE`) with Google Play/ML Kit linking permission (`LICENSE-EXCEPTION.md`). See `AURA_ATTRIBUTION.md` and `THIRD_PARTY_NOTICES.md`.
