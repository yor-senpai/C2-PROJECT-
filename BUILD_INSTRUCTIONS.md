# Build Instructions

## GitHub Actions (Recommended)
Push to `aura-feature-integration` or trigger **Actions -> Build & Release C2 APK (AURA Integration)** (`workflow_dispatch`).
The workflow (`.github/workflows/build-c2-apk.yml`) sets up JDK 17 and Android SDK, runs `./gradlew testDebugUnitTest --no-daemon --stacktrace`, builds `app-release.apk` (`isMinifyEnabled = true`, `isShrinkResources = true`), verifies `application-label:'C2'` and `package: name='com.c2.companion'`, packages `C2-release.apk` and `C2-source-code.zip`, and publishes the GitHub Release on `aura-feature-integration`.

## Local Build (Linux / macOS / Windows with Android SDK)
```bash
cd android
./gradlew testDebugUnitTest
./gradlew assembleRelease
```
Output APK: `android/app/build/outputs/apk/release/app-release.apk`
