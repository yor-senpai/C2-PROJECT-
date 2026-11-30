# Build Instructions

## GitHub Actions (Recommended)
Push to `aura-inspired-c2` or trigger **Actions -> Build & Release C2 APK** (`workflow_dispatch`).
The workflow installs JDK 17 and Android SDK, runs `./gradlew testDebugUnitTest`, builds `app-release.apk`, verifies `app_name=C2` and `applicationId=com.c2.companion`, and attaches the APK to the GitHub Release.

## Local Build (Linux / macOS / Windows with Android SDK)
```bash
cd android
./gradlew testDebugUnitTest
./gradlew assembleRelease
```
Output APK: `android/app/build/outputs/apk/release/app-release.apk`
