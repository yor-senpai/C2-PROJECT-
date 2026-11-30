# Performance Report (2 GB RAM Target)

## Design Choices for 2 GB RAM
1. **No OmniParser ONNX (`omniparser_icon_detect.onnx`)**: Avoids ~40+ MB APK bloat and ~150+ MB ONNX Runtime RAM allocation.
2. **No Firebase / Crashlytics / Firestore SDKs**: Eliminates background telemetry threads and reduces APK size.
3. **Accessibility Tree First, On-Demand OCR**: `OcrFallback` runs ML Kit Text Recognition only when `read_screen` finds no text in the accessibility tree, and immediately recycles bitmaps.
4. **Lazy Audio & Bounded Buffers**: `GeminiLiveClient` and `C2VoiceCommandEngine` allocate `AudioRecord`/`AudioTrack` (3.2 KB read buffer) only during active voice sessions and release them immediately on `stop()`.
5. **R8 Minification & Resource Shrinking**: Enabled in `release` build (`isMinifyEnabled = true`, `isShrinkResources = true`, `arm64-v8a` + `armeabi-v7a` only).

## Measured Results
- **APK Size & CI Build**: Recorded in the GitHub Actions release notes after `.github/workflows/build-c2-apk.yml` completes.
- **Device RAM / Startup / Battery**: Not yet measured on a physical 2 GB RAM device from this environment (no `adb` connected); install the released APK and measure via `adb shell dumpsys meminfo com.c2.companion`.
