# AURA Android Actions & Accessibility Architecture

> **Source files inspected**:
> - `aura-android/app/src/main/java/com/aura/aura_ui/accessibility/AuraAccessibilityService.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/accessibility/UITreeExtractor.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/accessibility/RestrictedAppAccessibilityGate.kt`

## 1. Accessibility Service (`AuraAccessibilityService`)
- Inspects `AccessibilityWindowInfo` and `AccessibilityNodeInfo` via `UITreeExtractor` with `ElementBudget` and `VisibleBounds` filtering.
- Dispatches gestures (`GestureDescription`, `TAP_DURATION_MS = 50ms`) with a `TAP_REACTION_WINDOW_MS = 600ms` (25ms poll) to verify UI mutation before falling back to semantic clicks (`SemanticClicker` / `SemanticFallbackPolicy`).
- Supports `AuraKeyboardService` (`typeViaIme`) for reliable text input.
- Enforces `RestrictedAppAccessibilityGate` and `OwnAppDetector` to protect sensitive apps and avoid interfering with AURA's own overlay.
- `ScreenCaptureManager` + `AccessibilityScreenshotSource` provide screenshots on demand, with ML Kit OCR and optional OmniParser (`omniparser_icon_detect.onnx`) as fallback.
