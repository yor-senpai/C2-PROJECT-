# C2 — Lightweight Android AI Companion

**C2** (`com.c2.companion`) is an AURA-inspired personal AI companion for Android, built natively in Kotlin and Jetpack Compose and optimized for **2 GB RAM** devices.

## Features
- **C2 Identity & Purple Glassmorphism UI**: Preserves C2's character poses, personality, and purple nebula theme.
- **Native Agent Loop**: Direct Gemini / OpenAI-compatible tool-calling loop with 20s/22s timeouts, instant cancellation, and HIGH-risk confirmation prompts.
- **Dual Voice Engine**: Mode A (Gemini Live real-time bidirectional audio) and Mode B (Android `SpeechRecognizer` + `TextToSpeech`).
- **Accessibility Screen Control**: `LOOK -> UNDERSTAND -> CHECK PERMISSION -> ACT -> VERIFY -> REPORT` with on-demand ML Kit OCR fallback and sensitive-app gating.
- **Background Tasks & Encrypted Memory**: `C2ForegroundService`, `WorkManager`, `EncryptedSharedPreferences`, reusable skills, and an optional local-only (`127.0.0.1`) MCP server.

## License
GNU AGPL v3.0 (`LICENSE`), with `LICENSE-EXCEPTION.md` and `AURA_ATTRIBUTION.md`.
