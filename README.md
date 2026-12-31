# Photo Digitizer

Hands-free system for digitizing printed photos straight into **Immich 4.0.0**:
**place a print, hear a beep, swap it, repeat.**

An Android phone mounted overhead detects when a print settles with no hands in view, captures a burst of full-resolution stills, queues them safely to disk, and uploads them to a self-hosted Docker server. The server handles perspective cropping, optional white-border removal, calibration-based lighting and color correction, auto-rotation, chronological scan numbering, EXIF tagging, a live monitoring/edit Web UI, and duplicate-safe upload to Immich.

## Features

- **Hands-free capture state machine** (`CALIBRATE -> EMPTY -> SETTLING -> CAPTURING -> WAIT_FOR_CHANGE`) with live debug overlay and distinct audio/haptic cues for capture, repeat warning, stuck print, and errors.
- **Burst capture & quality checks**: 3-shot full-resolution burst picking the sharpest frame, gated MediaPipe hand detection, off-center quad detection, edge-crossing guard, corner jitter check, and per-session dHash repeat warnings (never silently discards).
- **Offline-safe durable queue**: captures persist to disk and Room SQLite, survive app kills and reboots, retry with exponential backoff (`2s -> 5 min`, jittered, never gives up), and trigger automatically on Wi-Fi, Ethernet, or VPN without requiring internet validation. Local copies are deleted only after a matching SHA-256 server acknowledgement.
- **Multi-phone scanning**: concurrent uploads and a SQLite-backed atomic worker pool (`WORKER_CONCURRENCY`, default `2`) allow multiple phones to scan simultaneously with per-device calibration scoping and live device tracking.
- **Chronological scan numbering**: every unique print (`media_id`) receives an atomic sequential number (`#0001`, `#0002`, ...) written to XMP metadata, the Immich filename (`0001_<id>.jpg`), and searchable in the Web UI. Retakes reuse the same scan number.
- **Image processing (fidelity, not enhancement)**:
  - Off-center 4-corner detection and perspective warp.
  - Conservative white-border trimming (`KEEP_WHITE_BORDER=false` by default; toggleable globally or per photo).
  - Flat-field illumination correction from a white sheet and color balance from an optional 18% grey card (no auto-enhance, contrast boost, or AI restoration).
  - High-quality sRGB JPEG output (`q=95`, 4:4:4 chroma subsampling when supported).
  - Immutable raw originals preserved in `data/upload/raw/`.
- **Auto-rotation**: detects sideways (`90°`/`270°`) and upside-down (`180°`) prints using OpenCV's bundled frontal-face cascade plus a conservative sky-up check for `180°` flips, with 1-click manual override in the Web UI.
- **Built-in Web UI** (served at `/`): zero-build offline dashboard with live 2-second stats (throughput, queue depth, workers, Immich status, connected phones, recent errors), searchable gallery, draggable 4-corner crop editor, rotation controls, white-border toggle, reprocess, and retry-upload actions.
- **Immich 4.0.0 integration**: uses `x-api-key`, pre-checks duplicates via `POST /api/assets/bulk-upload-check`, sends strictly documented `POST /api/assets` fields (no removed `deviceId`/`deviceAssetId`), treats HTTP `200` duplicate responses as success, and collects undated assets into a configurable album (default `"Date unknown"`).
- **Offline & zero-egress by design**: no third-party APIs, CDNs, cloud backups, analytics, or telemetry. `STRICT_LOCAL_ONLY=true` on both server and Android blocks outbound calls to non-local hosts. FastAPI's CDN-backed `/docs` and `/redoc` are disabled, and the Web UI enforces a strict `Content-Security-Policy: default-src 'self'; connect-src 'self'`.

> Date reading from photo stamps is intentionally skipped in v1. `server/app/date_reader.py` provides a `DateReader` protocol stub for adding local date reading later.

## Architecture

```text
Android Phone(s) (CameraX + OpenCV + MediaPipe + Room + WorkManager)
        |  HTTP over Tailscale / LAN (Bearer token, SHA-256 verified)
        v
Server (Docker, amd64 & arm64 — FastAPI + SQLite WAL + Worker Pool)
  ├── Web UI Dashboard (/) — live stats, crop/rotate editor, phone tracking
  ├── data/upload/raw/<media_id>/<capture_id>.jpg       (immutable originals)
  ├── data/upload/processed/<media_id>/<capture_id>.jpg
  └── Immich 4.0.0 API (duplicate-checked upload + album assignment)
```

## Prerequisites

### Server (Docker — recommended)
- **Docker** and **Docker Compose** (Linux, macOS, or Windows with WSL2; supports `linux/amd64` and `linux/arm64`).
- An **Immich 4.0.0+** instance and an API key with `asset.upload`, `album.read`, `album.create`, and `albumAsset.create` permissions *(optional while testing — leave `IMMICH_URL` and `IMMICH_API_KEY` empty to process locally without uploading)*.
- **Tailscale** or a local LAN connecting the phone(s) and server.

### Server (local without Docker — optional)
- Python **3.11+** (3.12 recommended)
- **ExifTool** (`exiftool` on `PATH`)
- [`uv`](https://github.com/astral-sh/uv) or `pip`

### Android App
- **Android 8.0+ (API 26+)** device with a rear camera (reference profile: Galaxy S21 FE, Android 16 / API 36).
- For building locally: **JDK 17+**, **Android SDK 36**, **Gradle 8.13** (or Android Studio).
- Physical rig: overhead phone mount, matte dark background mat, and diffused lamps — see [`docs/STAND_SETUP.md`](docs/STAND_SETUP.md).

## Quick Start

### 1. Clone and configure

```bash
git clone <your-repo-url>
cd physical-photo-digital-photo
cp .env.example .env
```

Generate a strong API token:

```bash
openssl rand -hex 32
```

Edit `.env` and set at minimum:

```env
API_TOKEN=<paste-generated-token>
IMMICH_URL=http://<immich-host>:2283
IMMICH_API_KEY=<your-immich-api-key>
```

### 2. Start the server with Docker

```bash
docker compose up -d --build
```

Verify health:

```bash
curl http://localhost:8000/api/v1/health
```

Open the Web UI at `http://<server-host>:8000/` and enter your `API_TOKEN` when prompted (stored only in your browser's `localStorage`).

### 3. Install and configure the Android app

Build the APK locally or download it from GitHub Actions — see [`android/README.md`](android/README.md) for full build and signing instructions.

In the app:
1. Tap the **Settings** (gear) icon.
2. Enter your server **IP/hostname**, **port** (`8000`), **`API_TOKEN`**, and an optional **phone label** (shown in the Web UI when using multiple phones).
3. Tap **Test connection** and confirm `Connected (ok)`.
4. Back on the scanner screen, calibrate once per session:
   - Place the **empty mat** and tap **Capture Empty mat**.
   - Place a **plain white sheet** and tap **Capture White sheet**.
   - *(Optional)* Place an **18% grey card** and tap **Capture Grey card**, or tap **Start Scanning** to skip.
5. The camera locks focus, exposure, and white balance on the main 1x lens. Place prints one by one — no shutter button required.

### 4. Set up the physical stand

See [`docs/STAND_SETUP.md`](docs/STAND_SETUP.md) for overhead height, leveling, matte dark background recommendations (especially important for white-bordered prints), and diffused 45° lighting for glossy prints.

## Docker Setup

### Using Docker Compose (recommended)

[`docker-compose.yml`](docker-compose.yml) builds the multi-stage, non-root image from `server/Dockerfile`, mounts `./data:/app/data`, runs with a read-only root filesystem, drops all Linux capabilities (`cap_drop: [ALL]`), and restarts automatically.

```bash
# Build and start
docker compose up -d --build

# Follow logs
docker compose logs -f

# Restart (in-flight SQLite jobs resume automatically)
docker compose restart

# Stop
docker compose down
```

### Multi-architecture build (`amd64` and `arm64`)

```bash
docker buildx build \
  --platform linux/amd64,linux/arm64 \
  -t photo-digitizer-server:local \
  ./server
```

### Data directory layout

```text
data/
  state.db                                      # SQLite WAL state, counters, job queue
  upload/raw/<media_id>/<capture_id>.jpg        # Immutable original captures
  upload/processed/<media_id>/<capture_id>.jpg  # Cropped, calibrated, rotated JPEGs
  temp/                                         # Atomic write staging
```

## Configuration

All server options live in `.env` (see [`.env.example`](.env.example)):

| Variable | Default | Description |
| --- | --- | --- |
| `API_TOKEN` | *(required)* | Shared Bearer token. Server fails closed (`503`) if empty unless `ALLOW_UNAUTHENTICATED=true`. |
| `ALLOW_UNAUTHENTICATED` | `false` | Explicit opt-in to disable auth (unsafe on shared networks). |
| `SERVER_PORT` | `8000` | Host port mapped to container port `8000`. |
| `DATA_DIR` | `/app/data` | Persistent storage directory for SQLite and images. |
| `MAX_UPLOAD_MB` | `50` | Maximum allowed size per uploaded JPEG. |
| `KEEP_WHITE_BORDER` | `false` | `false` strips white print borders; `true` keeps them. |
| `AUTO_ROTATE` | `true` | Automatically rotate sideways/upside-down prints. |
| `JPEG_QUALITY` | `95` | Output JPEG quality (`50`–`100`). |
| `MIN_CROP_CONFIDENCE` | `0.55` | Threshold below which captures are flagged `needs_review`. |
| `MAX_WHITE_BORDER_FRACTION` | `0.10` | Max edge fraction eligible for automatic white-border trimming. |
| `WORKER_CONCURRENCY` | `2` | Parallel background worker threads (`1`–`8`). |
| `WORKER_POLL_SECONDS` | `1.0` | Poll interval when queue is idle. |
| `ENABLE_CALIBRATION` | `true` | Apply flat-field and color correction using calibration shots. |
| `STRICT_LOCAL_ONLY` | `true` | Block outbound connections to non-local/public hosts. |
| `IMMICH_URL` | *(empty)* | Immich 4.0.0 base URL (empty disables upload). |
| `IMMICH_API_KEY` | *(empty)* | Immich API key. |
| `IMMICH_DATE_UNKNOWN_ALBUM` | `Date unknown` | Album for undated scans (empty skips album assignment). |
| `IMMICH_MULTI_SHOT_MODE` | `best_only` | Upload only the winning capture per `media_id` (latest retake, else sharpest). |
| `IMMICH_TIMEOUT_SECONDS` | `60` | HTTP timeout for Immich requests. |

## Verification & Stand Tuning Checklist

Use the live **Debug Overlay** on the phone to tune thresholds in Settings against your lighting and mat:

- `matΔ`: empty mat stays well below `matPresenceThreshold` (`10`); placing a print jumps well above it.
- `motion`: moving hands exceed `motionStillThreshold` (`3.5`); still print sits around `0.5–1.5`.
- `sharp`: focused print comfortably clears `minPreviewSharpness` (`65`).
- `edge`: resting print stays near `0.000`; hand/arm entering from the edge spikes above `0.030`.
- `hand`: waving a hand resets the settle bar.
- Leave 1 print on the mat for 5 minutes: confirm it captures exactly once.
- Disable Wi-Fi, capture 10 prints, force-close and reboot the phone, reconnect: confirm all 10 arrive exactly once.
- Restart Docker mid-processing (`docker compose restart`): confirm queued and in-flight jobs resume without loss.
- Temporarily set an unreachable `IMMICH_URL`: confirm processed files stay queued and upload once restored.

## Repository Layout

```text
android/            Kotlin + Compose + CameraX + OpenCV + MediaPipe app & README
server/             FastAPI receiver, worker pool, processing pipeline, Web UI, Dockerfile & README
docs/
  api.md            REST API contract shared by Android and server
  STAND_SETUP.md    Overhead stand, mat, and glare-free lighting guide
.github/workflows/
  server.yml        Runs pytest and builds/pushes multi-arch image to GHCR
  android.yml       Runs unit tests and builds signed APK artifact
docker-compose.yml  Compose setup with ./data volume and container hardening
.env.example        Environment variable template (copy to .env)
```

## Security Notes

- **Network transport**: Tailscale encrypts traffic end-to-end with WireGuard even when the inner URL uses `http://`. Android's `network_security_config.xml` cannot express CIDR blocks (`100.64.0.0/10`), so `cleartextTrafficPermitted="true"` is enabled to support dynamic server IPs. Do not point the app at untrusted networks or public HTTP endpoints.
- **Local-only guard**: `STRICT_LOCAL_ONLY=true` on both server and Android permits only loopback, RFC 1918 LAN, Tailscale (`100.64.0.0/10`), IPv6 link-local/ULA, single-label Docker/LAN hostnames, and `*.local`/`*.lan`/`*.home`/`*.internal`/`*.ts.net`.
- **Fail-closed auth & validation**: Bearer token comparison is constant-time, empty `API_TOKEN` returns `503` by default, uploads require valid JPEG SOI magic bytes and matching SHA-256, stored DB paths are checked for containment inside `DATA_DIR`, and ExifTool inputs are sanitized with `--` option termination.
- **Secrets**: keep `.env`, `data/`, and Android signing keystores out of version control (all ignored in `.gitignore`).

## Documentation

- [`docs/api.md`](docs/api.md) — API endpoints, request/response schemas, and error codes
- [`docs/STAND_SETUP.md`](docs/STAND_SETUP.md) — Physical stand and lighting setup
- [`server/README.md`](server/README.md) — Server development, tests, Docker, and Immich 4.0.0 details
- [`android/README.md`](android/README.md) — Android build, MediaPipe model setup, and APK signing
