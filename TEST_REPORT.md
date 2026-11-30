# Test Report

## Test Categories
- **Unit Tests (`android/app/src/test/java/com/c2/companion/C2CoreTests.kt`)**:
  - `memoryRepository_crudAndPersistence`: Verifies memory upsert, update, and deletion.
  - `skillRepository_addToggleAndDelete`: Verifies skill creation, toggling, prompt injection, and deletion.
  - `taskStore_createAndUpdate`: Verifies background task creation and status/progress updates.
  - `restrictedAppGate_blocksSensitivePackages`: Verifies sensitive banking/payment app blocking.
  - `speechErrorMapping_returnsReadableMessages`: Verifies Android `SpeechRecognizer` error mapping.
  - `agentToolParser_parsesJsonAndIgnoresPlainText`: Verifies tool JSON parsing.
- **CI Build Verification**: Executed by `.github/workflows/build-c2-apk.yml` on `ubuntu-latest`.
- **Physical Device / Emulator Tests**: Pending real-device installation of the CI-built APK (local Termux environment has no `adb` or Android emulator).
