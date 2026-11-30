# AURA Performance Analysis (2 GB RAM Target Assessment)

> **Source files inspected**:
> - `aura-android/app/build.gradle.kts`
> - `aura-android/app/src/main/assets/`
> - `aura-android/app/src/main/java/com/aura/aura_ui/services/AssistantForegroundService.kt`

## Heavy Components Identified in AURA
1. **Bundled ONNX Visual Model (`assets/omniparser_icon_detect.onnx`)**:
   - Plus `onnxruntime-android` + `sherpa-onnx-static-link-onnxruntime-1.12.28.aar` (28 MB AAR) + `hey_aura_v1.onnx` + `silero_vad.onnx`.
   - Warming up `AppPerceptionBridge` eagerly in `AssistantForegroundService.onCreate()` allocates ONNX sessions in RAM even when only accessibility-tree inspection is needed.
2. **Simultaneous Services**:
   - `AssistantForegroundService` + `WakeWordListeningService` + `AuraOverlayService` + `AuraAccessibilityService` + WebRTC MCP server can all run concurrently.
3. **Firebase + Google Services**:
   - Adds Crashlytics, Analytics, Firestore, Remote Config SDKs and requires `google-services.json`.

## Recommendations for C2 (2 GB RAM Target)
- **Exclude `omniparser_icon_detect.onnx`** from default APK assets and default runtime path; use **Accessibility Tree → on-demand ML Kit OCR** only.
- **Lazy-load** `LiveVoice`, `WakeWordDetector`, and OCR only when actively invoked; release `AudioRecord`/`AudioTrack` immediately on stop.
- **Single bounded agent run** at a time with explicit cancellation and `trimMemory` handling.
- **Keep APK slim**: target `arm64-v8a` / `armeabi-v7a`, enable R8 minification/resource shrinking for release builds, and omit unused Firebase/OmniParser weight.
