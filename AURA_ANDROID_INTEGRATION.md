# AURA Android Integration Report

> **Sources Verified**:
> - `aura-android/app/src/main/AndroidManifest.xml`
> - `aura-android/app/src/main/java/com/aura/aura_ui/accessibility/AuraAccessibilityService.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/accessibility/UITreeExtractor.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/accessibility/UITreeValidator.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/accessibility/ScreenCaptureManager.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/accessibility/gesture/GestureInjector.kt` & `GestureDispatcher.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/mcp/bridge/AppPerceptionBridge.kt` & `OnnxYoloRunner.kt`
> - `aura-android/mcp-server/src/main/kotlin/com/aura/mcp/tools/ReadScreenTool.kt`, `PerceiveScreenTool.kt`, `DeepLinkTools.kt`, `SystemIntentTools.kt`

---

## 1. Accessibility Service & Window Walking (`AuraAccessibilityService` & `UITreeExtractor`)

### Capabilities Declared
- Accessibility service bound via `BIND_ACCESSIBILITY_SERVICE` with gesture dispatch (`GestureDescription`), interactive window retrieval, and screenshot API (`AccessibilityService.takeScreenshot()` on API 30+).
- Uses `AuraAccessibilityService`'s own `service.packageName` dynamically (`ownPackage` in `UITreeExtractor.kt`) so AURA's own floating overlay is filtered out across debug and release builds rather than hardcoded package lists.

### Accessibility Tree Extraction Limits (`UITreeExtractor.kt`)
- **Depth Limit (`MAX_DEPTH = 60`)**: Raised from older lower limits after measuring complex Compose / React Native trees (comment notes Swiggy home reached depth 32 and search bar at depth 19).
- **Element Budget (`MAX_ELEMENTS = 800`)**: Applied post-walk (`ElementBudget`) instead of short-circuiting DFS early (which drops entire UI regions); truncations are explicitly flagged in `Extraction(truncatedByDepth, truncatedByCount)` — never silent.
- **Anti-Cycle Safety (`WALK_CEILING = 4000`)**: Prevents infinite recursion on pathological view trees.
- **Off-Screen Content Channel (`MAX_OFFSCREEN_TEXT = 200`, `MAX_OFFSCREEN_TEXT_LEN = 120`)**: Captures collapsed carousel text in reading order via `LinkedHashSet`.
- **Paint Order (`PAINT_WINDOW_STRIDE = 1_000_000L`)**: Orders windows topmost-first so occluded nodes behind sheets/dialogs can be detected (`x` under `som_id` in `read_screen`).

### Validation (`UITreeValidator.kt`)
- Validates extracted UI trees using structural metrics (`MIN_NODE_COUNT = 3`, `MIN_VALID_BOUNDS_RATIO = 0.1f`) rather than package blacklists, allowing WebView/hybrid/Map search bars to use lightweight accessibility reading while only escalating truly opaque canvases.

---

## 2. Two-Tier Screen Understanding (`read_screen` vs `perceive_screen`)

| Tier | MCP Tool | Mechanism | Output & Guarantees |
|---|---|---|---|
| **Tier 1 (Default)** | `read_screen` (`ReadScreenTool.kt`) | `ScreenSettle` quiescence wait (up to `1.5 s` cap) + `UITreeExtractor` | Compact ASCII/character layout grid + actionable `som_id` table (`*` tap, `e` editable, `S` scrollable, `l` long-press, `d` disabled, `x` occluded); populates `PerceptionCache` so subsequent `tap(som_id)` works without CV overhead; optional annotated image mode. |
| **Tier 2 (Vision Escalation)** | `perceive_screen` (`PerceiveScreenTool.kt`) | Parallel screenshot + tree signature check -> `OnnxYoloRunner` (`omniparser_icon_detect.onnx`) + `MlKitTextReader` (OCR) | Triggered when `read_screen` reports `ESCALATE` or missing targets (canvases, games, unlabeled icons). Assigns `som_id >= 1001` (`PerceptionCache.VISION_ID_BASE + 1`) and caches results in `CvMemo` keyed by screen signature. |

---

## 3. Capture & OCR Integration

- **Screenshot Capture (`ScreenCaptureManager.kt`)**:
  - `AccessibilityCapturePolicy.MIRROR_ENABLED = false` explicitly disables continuous `MediaProjection` + `VirtualDisplay` mirroring, eliminating idle compositor power drain and preventing wrong coordinate scaling vs decor insets. Captures use `AccessibilityService.takeScreenshot()` matched to `ScreenGeometry.realSizePx(service)`.
- **OCR (`com.google.mlkit:text-recognition:16.0.1`, `MlKitTextReader.kt`)**:
  - Runs on-device Latin text recognition on demand during vision perception (`detectElements(..., withOcr = true)`).

---

## 4. Gesture Injection, Text Entry & Control Lock

- **Coordinate Resolution & Dispatch (`GestureInjector.kt`, `GestureDispatcher.kt`)**:
  - Clamps gesture coordinates within `(0..screenWidth-1, 0..screenHeight-1)` to avoid OS rejection.
  - Uses explicit two-dispatch `continueStroke` (`executeStroke`) for press-and-move sequences and sends a lift stroke if movement fails so no pointer stays stuck down.
- **Control Lock Yielding (`ControlLockStore.kt`, `GestureDispatcher.kt`)**:
  - Stamps `ControlLockStore.shared.noteDispatch(SelfActionWindow.ActionKind)` *both* before `dispatchGesture` and inside `GestureResultCallback.onCompleted` so post-fling `TYPE_VIEW_SCROLLED` events are recognized as AURA's own motion rather than tripping human-interruption pause.
- **Text Entry**:
  - Prefers `set_value` (`StepTools.kt`) over keystroke loops and falls back to `AuraKeyboardService` (`typeViaIme`) when accessibility `ACTION_SET_TEXT` is ignored.

---

## 5. Deep Links, System Intents & Action Verification

- **Deep Link Express Lane (`DeepLinkTools.kt`, `AppDeepLinkBridge.kt`)**:
  - `list_app_deeplinks`: Discovers app schemes/URIs/shortcuts ranked by trust (`verified > shortcut > app_action > resolved > catalog > discovered`) and flags `requires_confirmation` when send/pay/delete/auth risks apply.
  - `resolve_deeplink`: Dry-run verification that an Intent resolves before firing.
  - `open_deeplink`: Fires guarded Intent instead of multi-step UI clicks.
- **Standard System Intents (`SystemIntentTools.kt`)**:
  - Supports deterministic OS actions: `set_alarm`, `set_timer`, `dial`, `compose_sms`, `add_calendar_event`, `share_text`, `navigate`.
  - Distinguishes **silent actions** (`set_alarm`/`set_timer`, verified via `AlarmManager` readback after `ALARM_READBACK_MS = 350L`) from **user-confirmation intents** (`dial`, SMS, calendar, share), which pre-fill the target app's native UI so the user taps Send/Call/Save.
- **Verification Loop (`PostActionObservation`, `VerifyActionTool.kt`, `ActionGuard.kt`)**:
  - Every UI mutation waits for `ScreenSettle` and appends `post_action_observation` diffs (`screen_changed` + refreshed `som_id`s); `ActionGuard` enforces `perceive_first`, detects repeated stuck loops, and requires `confirm_before_finish` verification.
