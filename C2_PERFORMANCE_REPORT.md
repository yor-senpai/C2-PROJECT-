# C2 Performance & 2 GB RAM Overhaul Report

> **Verification Scope**:
> - **Implemented & Statically Verified**: Shared singleton `OkHttpClient` (`C2Network`), `DevicePerformanceProfile` (`AUTO`/`LOW`/`BALANCED`/`HIGH` RAM detection), staged cold startup (`C2Application` deferred recovery + `avatarReady` post-frame load), lazy `LlmClient`/`C2ToolRegistry`/`C2AgentLoop` initialization, paginated chat history (`getHistoryPage`), `C2AvatarBitmapCache` + `ON_STOP` lifecycle pausing + `onTrimMemory` eviction, and lightweight native `WindowManager` pill (`C2OverlayService`).
> - **Not Measured Live**: Live runtime metrics on a physical **2 GB RAM / Android 12** device (`Cold startup`, `Idle RAM`, `Chat RAM`, `TTS RAM`, `Live RAM`, `Avatar RAM`, `Overlay RAM`, `Peak RAM`, `CPU %`, `Battery`) are **unmeasured** because no `adb` device or emulator exists in this environment. Per policy, release publication is gated until hardware measurements are recorded below.

---

## 1. Performance-First Architecture Implemented

1. **Single Shared Network Pool (`network/C2Network.kt`)**:
   - Consolidated `LlmClient` and `GeminiLiveClient` onto one shared `OkHttpClient` (`Dispatcher(maxRequests=8, maxRequestsPerHost=4)`, `ConnectionPool(maxIdleConnections=3, 30s)`), eliminating duplicate thread pools and idle socket caches.
   - Evicts idle sockets automatically in `C2Application.onTrimMemory(...)`.
2. **Adaptive Device Mode (`perf/DevicePerformanceProfile.kt`)**:
   - Reads `ActivityManager.MemoryInfo` (`totalMem`, `availMem`, `isLowRamDevice`) and auto-selects:
     - **`LOW`** (`isLowRamDevice || totalMem <= 2560 MB || availMem <= 450 MB`): Static poses (`<= 280 px`, `RGB_565`), pulse animations OFF, video avatar disabled, gallery images scaled `<= 512 px`, initial chat page `12` messages, cache cleared on `ON_STOP`.
     - **`BALANCED`** (`<= 4608 MB`): `420 px` poses, subtle pulse, gallery `<= 768 px`, initial chat page `20` messages.
     - **`HIGH`** (`> 4608 MB`): `640 px` poses, full animations + opt-in video avatar, gallery `<= 1024 px`, initial chat page `35` messages.
   - Manual override (`AUTO`, `LOW`, `BALANCED`, `HIGH`) available in **Settings -> Adaptive Performance & Avatar**.
3. **Staged Cold Startup (`C2Application.kt`, `ui/C2App.kt`)**:
   - `C2Application.onCreate()` defers `C2TaskStore.recoverInterruptedTasks()` off the main thread onto `Dispatchers.IO`.
   - `C2App` renders the lightweight chat UI on frame 1 using paginated history, then sets `avatarReady = true` after `120 ms`.
   - `LlmClient`, `C2ToolRegistry`, and `C2AgentLoop` use lazy initialization (`LazyThreadSafetyMode.NONE`).
4. **Avatar & Memory Hygiene (`ui/C2AvatarCard.kt`)**:
   - `C2AvatarBitmapCache` bounds pose decoding to at most **2 entries**, pauses animations & `VideoView` on `Lifecycle.Event.ON_STOP`, and clears caches on `TRIM_MEMORY_BACKGROUND` / `TRIM_MEMORY_RUNNING_LOW`.
5. **Lightweight Native Overlay (`overlay/C2OverlayService.kt`)**:
   - Uses a tiny native `LinearLayout` + `TextView` floating pill via `WindowManager.TYPE_APPLICATION_OVERLAY` (`FLAG_NOT_FOCUSABLE`) instead of a heavy full-screen transparent Activity or WebView.

---

## 2. Physical 2 GB RAM / Android 12 Benchmark Ledger (Pending Device Execution)

Run the following after `adb install -r C2-release.apk` on the target 2 GB RAM Android 12 device and fill in the observed values:

| Metric | Measurement Command / Method | Measured Value |
|---|---|---|
| **APK Size (Compressed)** | `ls -lh C2-release.apk` / CI verify step | Recorded in CI (`~25–26 MB`) |
| **Cold Startup Time** | `adb shell am start -W com.c2.companion/.MainActivity` (`TotalTime`) | *Pending device* |
| **Idle RAM (PSS)** | `adb shell dumpsys meminfo com.c2.companion` (`TOTAL PSS`) | *Pending device* |
| **Chat RAM (Active)** | `dumpsys meminfo` after 20-message turn | *Pending device* |
| **Gemini TTS / Command RAM** | `dumpsys meminfo` during Mode B TTS playback | *Pending device* |
| **Gemini Live RAM** | `dumpsys meminfo` during Mode A WebSocket audio | *Pending device* |
| **Avatar RAM (Pose vs Video)** | `dumpsys meminfo` (`Graphics` + `Java Heap`) | *Pending device* |
| **Overlay Pill RAM** | `dumpsys meminfo` with `C2OverlayService` active | *Pending device* |
| **Peak RAM / CPU / Battery** | `adb shell top -n 5` / `dumpsys batterystats com.c2.companion` | *Pending device* |
