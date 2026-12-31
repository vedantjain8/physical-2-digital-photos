# Hands-Free Physical Photo Digitizer

Digitize a stack of printed photos directly into **Immich 4.0.0**, hands-free:
**place a print → hear a beep → swap it → repeat.**

- **Phone (`android/`)**: Samsung Galaxy S21 FE (Android 16) — live preview state machine (`CALIBRATE → EMPTY → SETTLING → CAPTURING → WAIT_FOR_CHANGE`), burst capture, gated MediaPipe hand rejection, dHash repeat warnings, offline-safe Room + WorkManager upload queue.
- **Server (`server/`)**: Arch Linux laptop running Docker (`amd64` & `arm64`) — idempotent FastAPI receiver, SHA-256 verification, SQLite-backed crash-safe worker, off-center quad cropping, optional white-border trimming, flat-field/colour calibration, ExifTool tagging, Immich 4.0.0 upload.
- **Public-repo safe**: zero hardcoded IPs, tokens, API keys, or keystores. Everything dynamic lives in `.env` (server) and in-app Settings (Android).
- **100% offline / zero-egress**: zero third-party APIs, zero CDNs, zero Google/cloud services, zero analytics/telemetry. `STRICT_LOCAL_ONLY=true` on both server and Android blocks any outbound call to public internet hosts (allowing only loopback, private LAN, Tailscale `100.64.0.0/10`, Docker service names, and `*.local`/`*.lan`/`*.home`/`*.internal`/`*.ts.net`). FastAPI CDN-backed `/docs` and `/redoc` are disabled, the Web UI enforces `Content-Security-Policy: default-src 'self'; connect-src 'self'`, OkHttp uses `Proxy.NO_PROXY` + `followRedirects(false)`, and `UploadScheduler` triggers on offline Wi-Fi/Ethernet/VPN without requiring internet validation.

> **Date reading is intentionally skipped in v1** (clean `DateReader` hook kept in `server/app/date_reader.py`; strictly offline/local when added later).

## Repository Layout

```text
android/            Kotlin + Compose + CameraX + OpenCV + MediaPipe app & README
server/             FastAPI + OpenCV headless + ExifTool + SQLite + multi-arch Dockerfile
docs/
  api.md            Shared API contract (source of truth for phone & server)
  STAND_SETUP.md    Overhead stand, matte background & glare-free lighting guide
.github/workflows/
  server.yml        Tests + Buildx multi-arch image pushed to GHCR
  android.yml       Unit tests + signed APK artifact (via GitHub Secrets)
docker-compose.yml  Production server container with ./data volume
.env.example        Configuration template (copy to .env, never commit .env)
```

## Quick Start: Clone → First Scanned Photo

### 1. Build the physical stand
Read [`docs/STAND_SETUP.md`](docs/STAND_SETUP.md). **Strongly recommended before scanning all 300 prints:** replace plain white paper with a **matte dark charcoal/black sheet or cutting mat** so white-bordered prints have crisp edges.

### 2. Configure and start the server (Arch Linux laptop)

```bash
cp .env.example .env
```

Edit `.env` (never commit it):
- `API_TOKEN`: generate with `openssl rand -hex 32`
- `IMMICH_URL`: your Immich 4.0.0 base URL (e.g. over Tailscale)
- `IMMICH_API_KEY`: API key with `asset.upload`, `album.read`, `album.create`, `albumAsset.create`
- `KEEP_WHITE_BORDER=false` (default removes white borders; set `true` to keep them)

Start with Docker Compose:

```bash
docker compose up -d --build
```

Verify health from laptop or phone:

```bash
curl http://<your-tailscale-ip>:8000/api/v1/health
```

### 3. Install & configure the Android app

See [`android/README.md`](android/README.md) to either grab the signed APK artifact from GitHub Actions or build locally (including downloading `hand_landmarker.task`).

On the phone:
1. Open **Settings** (gear icon).
2. Enter your laptop's **Tailscale IP** (or LAN IP), port (`8000`), and the same **`API_TOKEN`** from `.env`.
3. Tap **Test connection** — confirm `Connected (ok)`.
4. Back on the scanner screen:
   - Place the **empty mat** → tap **Capture Empty mat**
   - Place a **plain white sheet** → tap **Capture White sheet**
   - *(Optional)* Place an **18% grey card** → tap **Capture Grey card**, or tap **Start Scanning** to skip for now
5. Camera locks AF/AE/AWB on the main 1× lens. Place prints one by one — no shutter button needed!

### 4. Tuning checklist on the real stand

Use the live **Debug Overlay** values (and Settings sliders) to tune against your real lights & mat:
- `matΔ`: empty mat should stay well below `matPresenceThreshold` (`10`); placing a print should jump well above it.
- `motion`: hands moving should exceed `motionStillThreshold` (`3.5`); still print should sit near `0.5–1.5`.
- `sharp`: confirm a well-focused print comfortably clears `minPreviewSharpness` (`65`).
- `edge`: verify a print resting on the mat keeps `edgeCrossingRatio` near `0.000`; placing a hand/arm from the side spikes it above `0.030`.
- `hand`: wave a hand over the mat and confirm `hand = true` resets the settle bar.
- Place 1 print and leave it for 5 minutes → verify it captures **once**.
- Turn Wi-Fi/Tailscale off, capture 10, force-close & reboot phone, reconnect → verify all 10 arrive **exactly once**.
- Restart Docker mid-processing (`docker compose restart`) → verify pending jobs resume cleanly.
- Point `IMMICH_URL` at an unreachable address temporarily → verify processed files remain queued and upload when restored.

## Security Notes

- Plain HTTP over **Tailscale** is encrypted end-to-end by WireGuard even though the inner URL uses `http://`.
- Android's `network_security_config.xml` cannot express CIDR blocks (like `100.64.0.0/10`), so `base-config cleartextTrafficPermitted="true"` is enabled to keep the server IP dynamic in this public repo. Do **not** point the app at untrusted public HTTP servers.
- Always keep `.env`, `data/`, and Android release keystores out of git.
