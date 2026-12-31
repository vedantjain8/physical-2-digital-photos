# Android App (`android/`)

Kotlin + Jetpack Compose + CameraX (with Camera2Interop) + OpenCV + MediaPipe Hand Landmarker + Room + WorkManager + OkHttp + DataStore.

Tested against target hardware profile: **Samsung Galaxy S21 FE, Android 16 (API 36)**.

## Important Setup Step: MediaPipe Hand Landmarker Model

The binary model (`hand_landmarker.task`, ~7.5 MB) is gitignored so it stays out of the repo. Download it before building locally (GitHub Actions downloads it automatically):

```bash
mkdir -p android/app/src/main/assets
curl -fsSL \
  "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/latest/hand_landmarker.task" \
  -o android/app/src/main/assets/hand_landmarker.task
```

If the model is missing at runtime, the debug overlay displays `MODEL MISSING` clearly instead of crashing silently.

## Build & Unit Tests

Requirements: JDK 17+, Android SDK 36 (`platforms/android-36`, `build-tools/36.1.0`), Gradle 8.13 (or Android Studio).

```bash
cd android
gradle testDebugUnitTest
gradle assembleDebug
```

Pure JVM unit tests replay synthetic frame sequences through `CaptureStateMachine`, verify exponential backoff (`2s → 5m` cap with jitter), and test SHA-256 + dHash Hamming distance.

## Release Signing Keystore (for Consistent Over-the-Top Installs)

Create **one** fixed keystore and store it in GitHub Secrets so every CI APK upgrades over the previous install without uninstalling (preserving the offline Room queue!):

```bash
keytool -genkeypair \
  -v \
  -keystore photo-digitizer-release.jks \
  -alias photo-digitizer \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000
```

Encode it for GitHub Secrets:

```bash
base64 -w 0 photo-digitizer-release.jks
```

Add these **4 repository secrets** in GitHub (`Settings → Secrets and variables → Actions`):

| Secret name | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Output of `base64 -w 0 photo-digitizer-release.jks` |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | `photo-digitizer` |
| `ANDROID_KEY_PASSWORD` | Key password |

**Keep a private offline backup of `photo-digitizer-release.jks` and never commit it.**

For local signed builds, create `android/signing.properties` (gitignored):

```properties
storeFile=/path/to/photo-digitizer-release.jks
storePassword=your-store-password
keyAlias=photo-digitizer
keyPassword=your-key-password
```

## Platform & Permission Notes

- **Android 16 (API 36) / Android 17 (API 37+)**: `targetSdk` is `36`. `ACCESS_LOCAL_NETWORK` is already declared in `AndroidManifest.xml` and runtime-guarded with `Build.VERSION.SDK_INT >= 37` in `PermissionsHelper.kt`. If denied on API 37+, a red banner explains how to enable it.
- **Cleartext HTTP over Tailscale**: Android's `network_security_config.xml` does not support CIDR blocks (`100.64.0.0/10`), so `base-config cleartextTrafficPermitted="true"` is set so the server IP can remain dynamic in Settings. Tailscale encrypts traffic via WireGuard underneath.
- **Samsung S21 FE Camera2 lock**: Pins primary rear camera (`id="0"`), turns off flash, and locks AF/AE/AWB directly after calibration. If your specific Exynos/Snapdragon firmware shifts tint under full manual lock, toggle **"Manual Camera2 AF/AE/AWB lock"** off in Settings to fall back to `CONTROL_AE_LOCK` / `CONTROL_AWB_LOCK`.
