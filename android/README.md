# Android App (`android/`)

Kotlin + Jetpack Compose + CameraX (with Camera2Interop) + OpenCV + MediaPipe Hand Landmarker + Room + WorkManager + OkHttp + DataStore.

Reference hardware profile: **Samsung Galaxy S21 FE, Android 16 (API 36)**.

## Features

- Hands-free state machine: `CALIBRATE -> EMPTY -> SETTLING -> CAPTURING -> WAIT_FOR_CHANGE`.
- Main 1x lens pinning with deterministic Camera2 AF/AE/AWB lock (plus `AE_LOCK`/`AWB_LOCK` fallback toggle in Settings).
- 3-shot full-resolution burst picking the sharpest image, with post-capture hand and blur re-check.
- Gated MediaPipe Hand Landmarker (runs during `SETTLING` and winning-still check to reduce heat and battery draw).
- Off-center quad detection, corner stability, edge-crossing check, and live debug overlay with configurable thresholds.
- Per-session dHash repeat warnings (plays a distinct sound and flags the upload without discarding it).
- Durable offline queue backed by Room and app-private storage (`filesDir/queue/`), exponential backoff (`2s -> 5 min`, jittered, never gives up), immediate retry on Wi-Fi/Ethernet/VPN return, and local delete only after matching SHA-256 server acknowledgement.
- Multi-phone support with stable per-install `device_id` and editable phone label in Settings.
- Local-only network guard (`strictLocalOnly = true` default) blocking outbound calls to non-local hosts, with `Proxy.NO_PROXY`, `followRedirects(false)`, and `android:allowBackup="false"`.

## Prerequisites

- **JDK 17+**
- **Android SDK 36** (`platforms/android-36`, `build-tools/36.1.0`)
- **Gradle 8.13** (or Android Studio)
- Android **8.0+ (API 26+)** phone with a rear camera

## MediaPipe Hand Landmarker Model

The model file (`hand_landmarker.task`, ~7.5 MB) is gitignored. Download it once before building locally (GitHub Actions downloads it automatically during CI builds):

```bash
mkdir -p android/app/src/main/assets
curl -fsSL \
  "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/latest/hand_landmarker.task" \
  -o android/app/src/main/assets/hand_landmarker.task
```

Once bundled into the APK, hand detection runs entirely on-device with no network calls. If the model is absent at runtime, the debug overlay displays `MODEL MISSING` instead of failing silently.

## Build & Unit Tests

```bash
cd android
gradle testDebugUnitTest
gradle assembleDebug
```

Pure JVM unit tests cover `CaptureStateMachine` (frame sequence replay), `BackoffCalculator` (`2s -> 5 min` cap with jitter), `HashUtils` (SHA-256 and dHash Hamming distance), and `LocalNetworkGuard`.

## Release Signing (for In-Place Upgrades)

Generate one fixed keystore so every CI APK installs over previous versions without losing the offline Room queue:

```bash
keytool -genkeypair \
  -v \
  -keystore photo-digitizer-release.jks \
  -alias photo-digitizer \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000
```

Base64-encode it:

```bash
base64 -w 0 photo-digitizer-release.jks
```

Add these 4 repository secrets in GitHub (`Settings -> Secrets and variables -> Actions`):

| Secret name | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Output of `base64 -w 0 photo-digitizer-release.jks` |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | `photo-digitizer` |
| `ANDROID_KEY_PASSWORD` | Key password |

Keep a private offline backup of `photo-digitizer-release.jks` and never commit it.

For local signed builds, create `android/signing.properties` (gitignored):

```properties
storeFile=/path/to/photo-digitizer-release.jks
storePassword=your-store-password
keyAlias=photo-digitizer
keyPassword=your-key-password
```

## App Configuration

Open **Settings** (gear icon):
- **Server IP or hostname**: Tailscale IP or LAN IP/hostname of the server.
- **Port**: default `8000`.
- **Shared API Token**: matches `API_TOKEN` in server `.env`.
- **Session ID**: groups calibration references with scans (use distinct IDs per stand if running multiple rigs).
- **Phone label**: human-readable name shown in the server Web UI.
- **Strict local-only mode**: on by default; disable only if connecting through your own domain/reverse proxy.
- **Manual Camera2 AF/AE/AWB lock**: on by default; turn off to fall back to standard `CONTROL_AE_LOCK` / `CONTROL_AWB_LOCK` if your firmware shifts color tint.
- **Detection thresholds**: live-tunable values matching the Debug Overlay.

## Platform Notes

- **Android 16 (API 36) / Android 17 (API 37+)**: `targetSdk` is `36`. `ACCESS_LOCAL_NETWORK` is declared in `AndroidManifest.xml` and runtime-guarded with `Build.VERSION.SDK_INT >= 37` in `PermissionsHelper.kt`. If denied on API 37+, a banner explains how to enable it.
- **Offline LAN & Tailscale HTTP**: `UploadScheduler` listens on Wi-Fi, Ethernet, and VPN transports without requiring `NET_CAPABILITY_INTERNET`, so offline routers work immediately. `network_security_config.xml` enables `cleartextTrafficPermitted="true"` because Android XML does not support CIDR blocks (`100.64.0.0/10`) for dynamic IPs; use Tailscale (WireGuard-encrypted) or a trusted home LAN.
- **Samsung Camera2 quirks**: pins primary rear camera (`id="0"`) and disables flash. Use the manual-lock fallback toggle in Settings if exposure or tint drifts across shots.
