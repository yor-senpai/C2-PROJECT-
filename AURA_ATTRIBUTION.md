# AURA Attribution & License Compliance

**C2** (`com.c2.companion`) is an AURA-inspired Android AI companion.

## Upstream Attribution
- **AURA**: [`https://github.com/Dinesh210805/aura-android-use`](https://github.com/Dinesh210805/aura-android-use)
- **Copyright**: Copyright (C) 2026 Dinesh Kumar C
- **License**: GNU Affero General Public License v3.0 (`LICENSE`), with the additional linking permission in `LICENSE-EXCEPTION.md` for Google ML Kit / Google Play Services.

## What C2 Adapts from AURA's Architecture
- On-device Accessibility Service perception & gesture dispatch (`LOOK -> UNDERSTAND -> CHECK PERMISSION -> ACT -> VERIFY -> REPORT`)
- Restricted sensitive-app gating and user confirmation for HIGH-risk actions
- Dual-mode voice architecture (Gemini Live WebSocket + Android SpeechRecognizer/TTS command pipeline)
- Foreground service + WorkManager background task persistence
- Encrypted local memory, reusable skills, and local-only authenticated MCP tool server

## What C2 Preserves & Optimizes
- **Identity & UI**: C2 name, purple glassmorphism design, C2 character poses (`c2_idle_pose`, `c2_thinking_pose`, `c2_talking_pose`, `c2_upset_pose`, `c2_boundary_pose`), and loyal companion persona.
- **2 GB RAM Optimization**: Omits OmniParser ONNX (`omniparser_icon_detect.onnx`), Firebase SDKs, and eager model preloading; uses Accessibility Tree first with on-demand ML Kit OCR and bounded audio/task buffers.
