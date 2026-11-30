# C2 Performance & 2 GB RAM Footprint Report

> **Verification Scope**:
> - **Measured Statically (CI Build + `unzip -l` + REA Apktool)**: Exact APK size, uncompressed payload size, `classes.dex` weight, resource/locale footprint, asset breakdown, and comparison against both `aura-1.0.712.apk` and `C2-v4.0.0-aura-c2.apk`.
> - **Not Measured Live**: Runtime PSS/heap RAM (`dumpsys meminfo`), cold-start latency, live CPU %, and battery %/hr are **unmeasured** because no physical Android device or emulator (`adb`) is attached in this environment.

---

## 1. Binary Size Comparison (Observed APK Measurements)

| Artifact | Compressed Size (Bytes / MiB) | Uncompressed Archive Bytes | DEX Count / Weight | Heavy ML / SDK Payloads |
|---|---:|---:|---|---|
| **AURA (`aura-1.0.712.apk`)** | `161,788,364` B (~154.3 MiB) | `228,914,168` B | 8+ DEX (>96.9 MB top 8 DEX) | OmniParser YOLO `20.58 MB`, ONNX Runtime `~30.7 MB`, Sherpa-ONNX `~31.3 MB`, WebRTC `~16.3 MB`, Silero VAD + WakeWord `~5.5 MB`, Firebase |
| **C2 Baseline (`C2-v4.0.0-aura-c2.apk`)** | `25,212,642` B (~24.0 MiB) | `27,466,355` B | 1 DEX (`3,779,736` B) | ML Kit Latin OCR (`~17.8 MB` `.so` across 2 ABIs + TFLite models); `resources.arsc = 393,736` B (78 locales) |
| **C2 Upgraded (`C2-release.apk` v4.1.0)** | `25,914,086` B (~24.7 MiB) | `28,362,349` B | 1 DEX (`4,087,516` B) | Same slim ML Kit OCR (`11.06 MB` `arm64-v8a` + `6.78 MB` `armeabi-v7a`); restored 5 C2 `.mp4` videos (`~731 KB` total) + C2 launcher mipmaps (`~154 KB`); `resources.arsc` **reduced 77.8% to `87,384` B** (`resConfigs "en", "hi"`) |

**Net Reduction vs AURA**: **`C2-release.apk` is 84.0% smaller compressed (`25.9 MB` vs `161.8 MB`) and 87.6% smaller uncompressed (`28.4 MB` vs `228.9 MB`).**

---

## 2. Architecture Choices for 2 GB RAM & Battery Efficiency

1. **Zero ONNX Runtime / Sherpa-ONNX / WebRTC / Firebase Native Heaps**:
   - C2 omits `omniparser_icon_detect.onnx`, ONNX Runtime (`libonnxruntime.so`), Sherpa-ONNX (`libsherpa-onnx-jni.so`), WebRTC (`libjingle_peerconnection_so.so`), and Firebase telemetry services.
   - `C2McpServer` uses pure Kotlin loopback `ServerSocket` (`127.0.0.1:8765`) with a `10 s` socket `soTimeout`, preventing leaked coroutine threads.
2. **Downsampled Image & Avatar Decoding (`C2AvatarCard.kt`, `C2App.kt`)**:
   - The 5 bundled character pose JPEGs (`617 KB` – `830 KB` compressed) are decoded with `BitmapFactory.Options(inSampleSize)` bounded to `<= 420 px` in `Bitmap.Config.RGB_565` (~0.35 MB heap per rendered pose instead of 8–16 MB uncompressed ARGB_8888).
   - User-picked gallery photos (`encodeScaledJpegBase64`) are downsampled to `<= 768 px` (`RGB_565`, JPEG quality `72%`), encoded, and **recycled immediately** (`bmp.recycle()`).
3. **Opt-In Motion Video Avatar (Off by Default on 2 GB RAM)**:
   - Default mode renders static/pulsed downsampled poses; users may enable animated muted `VideoView` loops (`res/raw/c2_*.mp4`, `116–173 KB` each, `AUDIOFOCUS_NONE`) from Settings when desired, with `stopPlayback()` called automatically in `onRelease`.
4. **On-Demand Accessibility + Recyclable OCR Fallback (`OcrFallback.kt`, `C2AccessibilityService.kt`)**:
   - Tree reads come first via `AccessibilityService` (`maxNodes = 320`, `MAX_TREE_DEPTH = 45`).
   - `perceive_screen` captures a single `AccessibilityService.takeScreenshot()` bitmap only on explicit fallback calls (no persistent `MediaProjection` `VirtualDisplay` mirror), closes `TextRecognition` immediately, and forces deterministic `bitmap.recycle()` in success, failure, and cancellation paths.
5. **Lazy Voice Capture & Hardware AEC (`GeminiLiveClient.kt`, `CommAudio.kt`)**:
   - `AudioRecord` (16 kHz PCM, `1600`-byte loop chunks) and `AudioTrack` (24 kHz PCM) allocate only during active voice sessions and tear down cleanly inside `stop()`, restoring `AudioManager.MODE_NORMAL`.
6. **R8 Shrinking & Resource Stripping (`build.gradle.kts`)**:
   - `isMinifyEnabled = true`, `isShrinkResources = true`, `resourceConfigurations += listOf("en", "hi")`, `abiFilters = ["arm64-v8a", "armeabi-v7a"]`, and `android:largeHeap="false"`.

---

## 3. Recommended Live Benchmarking Commands (On Physical 2 GB Device)

After installing `C2-release.apk` (`adb install -r C2-release.apk`):
```bash
# Measure idle RSS/PSS memory footprint
adb shell dumpsys meminfo com.c2.companion

# Measure cold start time
adb shell am start -W com.c2.companion/.MainActivity

# Inspect active wakelocks / battery attribution
adb shell dumpsys batterystats com.c2.companion
```
