# AURA Performance & Footprint Report

> **Verification Boundary**:
> - **Statically Verified (REA & Binary/Source Inspection)**: APK sizes, signature metadata, uncompressed entry breakdown (`apk-top-entries.txt`), DEX count, asset/native library weights, Gradle configuration (`aura-android/app/build.gradle.kts`), and lifecycle allocation patterns in AURA source files.
> - **Not Measured Live**: Runtime heap/PSS RAM, live CPU %, battery drain mAh/h, and cold-start stopwatch latency could **not** be measured on hardware because no `adb`-connected Android device or emulator exists in this environment. Architectural runtime conclusions are explicitly labeled as static inferences below.

---

## 1. Binary & APK Composition (`aura-1.0.712.apk`)

Inspected from local verified APK (`SHA-256: 645ed31b81e573cfd99c7874c49806734db906b926d3c8ef07981d0483bfeefb`):
- **Compressed APK Size**: `161,788,364` bytes (~154.3 MiB / 155M)
- **Uncompressed Archive Payload**: `228,914,168` bytes (~218.3 MiB)
- **Signing Scheme (REA `inspect-apk-signature`)**: APK Signature Scheme v2 only (`v1=false`, `v3=false`), signer `"O=AURA\nCN=AURA"`, RSA SHA-256 self-consistent digest match.

### Top Asset & Native Library Footprint (Observed via `unzip -l`)
1. **Multi-DEX Code (>96.9 MB uncompressed across top 8 DEX files)**:
   - `classes2.dex` (`31.16 MB`), `classes.dex` (`11.72 MB`), `classes7.dex` (`11.04 MB`), `classes3.dex` (`10.91 MB`), `classes4.dex` (`10.07 MB`), `classes6.dex` (`9.05 MB`), `classes5.dex` (`7.00 MB`), `classes8.dex` (`5.99 MB`).
   - Driven by JetBrains Koog, Ktor server/client, MCP Kotlin SDK, Room, Hilt, Firebase BOM (Crashlytics, Analytics, Firestore, Remote Config), Stream WebRTC, ML Kit, and ONNX stacks.
2. **Bundled ML Models in `assets/` (~26.1 MB uncompressed)**:
   - `assets/omniparser_icon_detect.onnx`: `20,577,382` B (~20.6 MB) — YOLO UI element detector
   - `assets/silero_vad.onnx`: `2,327,524` B (~2.3 MB) — Voice activity detection
   - `assets/wakeword/embedding_model.onnx`: `1,326,578` B
   - `assets/wakeword/melspectrogram.onnx`: `1,087,958` B
   - `assets/wakeword/hey_aura.onnx`: `790,682` B
3. **Native `.so` Libraries (`arm64-v8a` + `armeabi-v7a`)**:
   - `libsherpa-onnx-jni.so`: `18,674,048` B (`arm64-v8a`) + `12,616,440` B (`armeabi-v7a`)
   - `libonnxruntime.so`: `17,575,328` B (`arm64-v8a`) + `12,290,140` B (`armeabi-v7a`) + `libonnxruntime4j_jni.so` (`866,128` B)
   - `libmlkit_google_ocr_pipeline.so`: `11,064,544` B (`arm64-v8a`) + `6,781,940` B (`armeabi-v7a`)
   - `libjingle_peerconnection_so.so`: `9,857,608` B (`arm64-v8a`) + `6,455,752` B (`armeabi-v7a`)
   - `libcrashlytics-common.so`: `755,864` B (`arm64-v8a`)

---

## 2. Startup, Model Loading & Background Cost (Source Analysis)

- **Startup Path (`AuraApplication.kt`)**:
  - Hydrates multiple stores (`AppearanceStore`, `DiagnosticsStore`, `RemoteGateManager`, `RecordableVoiceStore`, `ReadScreenImageStore`), launches `WakeWordListeningService` if enabled, and starts `AgentCore` on `Dispatchers.IO`.
- **Service Co-Residency (`AssistantForegroundService.kt`, `WakeWordListeningService.kt`, `AuraOverlayService.kt`, `AuraAccessibilityService.kt`, `AuraNotificationListenerService.kt`)**:
  - When all features are active, AURA runs an embedded Ktor + WebRTC MCP server (`McpServerController`), ONNX perception bridge (`AppPerceptionBridge` + `OnnxYoloRunner`), continuous wake-word DSP (`OpenWakeWordDetector` running `melspectrogram` + `embedding_model` + `hey_aura`), overlay window rendering, and accessibility tree hooks inside the same process.
- **Audio Buffers & Streaming (`MicStream.kt`, `PcmStreamPlayer.kt`)**:
  - Single-consumer rule ensures `WakeWordDetector` stops before `MicStream` / `LiveVoice` opens `AudioRecord`.
  - Gemini Live exchanges 16 kHz mono PCM input and 24 kHz mono PCM output, with hardware AEC enabled via `CommAudio` (`MODE_IN_COMMUNICATION`).
- **Battery Optimizations Already Present in AURA**:
  - Continuous `MediaProjection` mirroring is disabled (`AccessibilityCapturePolicy.MIRROR_ENABLED = false`), replaced by on-demand `AccessibilityService.takeScreenshot()`.
  - `ScreenSettle` uses accessibility event quiescence with a `1.5 s` cap instead of polling screenshots.
  - `RunLedgerPersister` debounces writes at `500 ms` rather than writing disk on every step.

---

## 3. Suitability Assessment for 2 GB RAM Devices (Inference)

On an entry-level **2 GB RAM** Android phone (where total available user-space memory after kernel, SystemUI, Launcher, and GSM services is typically narrow):
1. **High Risk (Needs Stripping for C2)**:
   - Bundling and loading **OmniParser YOLOv8 ONNX + ONNX Runtime (`~17.5 MB` native lib + `20.6 MB` model)** alongside **OpenWakeWord (3 `.onnx` graphs) + Silero VAD** + **`libsherpa-onnx-jni.so`** + **WebRTC (`libjingle_peerconnection_so.so`)** + **Firebase** introduces substantial native heap allocations that cannot be reclaimed by Dalvik/ART GC, sharply elevating Android `lmkd` kill risk during multitasking when another target app (Chrome, YouTube, WhatsApp) is open on screen.
2. **Adoptable Low-Overhead Strengths for C2**:
   - Accessibility-tree-first (`read_screen`-style layout extraction) before any vision/OCR pass.
   - Lazy `AudioRecord`/`AudioTrack` + `CommAudio` AEC + immediate `AudioTrack` flush barge-in.
   - `AccessibilityService.takeScreenshot()` on-demand (zero idle `VirtualDisplay`).
   - `RunLedgerPersister` debounced saves + single-consumer mic lock.
