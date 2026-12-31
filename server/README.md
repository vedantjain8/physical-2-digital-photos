# Server (`server/`)

FastAPI receiver, crash-safe SQLite WAL worker pool, OpenCV image processor, auto-rotation, ExifTool metadata tagger, built-in monitoring/edit Web UI, and Immich 4.0.0 uploader.

Implements [`docs/api.md`](../docs/api.md).

## Features

- Idempotent `POST /api/v1/captures` with streaming SHA-256 verification, JPEG magic-byte check, `fsync`, and atomic move into `data/upload/raw/`.
- Atomic chronological scan numbering (`#0001`, `#0002`, ...) shared across concurrent multi-phone uploads; retakes reuse the same print's scan number.
- Configurable multi-threaded worker pool (`WORKER_CONCURRENCY`, default `2`) using SQLite `BEGIN IMMEDIATE` atomic claims so jobs are never double-processed or lost on restart.
- Per-device and per-session calibration lookup (`session_id + device_id` -> `session_id` -> latest global fallback).
- Perspective quad cropping, conservative white-border removal, flat-field illumination correction, and optional grey-card color balance (fidelity only, no auto-enhance).
- Automatic orientation correction (`0°`/`90°`/`180°`/`270°`) using OpenCV's bundled frontal-face cascade plus a conservative sky-up `180°` check.
- Offline zero-build Web UI at `/` with live stats, connected phones, error log, searchable gallery, draggable 4-corner crop editor, rotation controls, reprocess, and retry-upload.
- Immich 4.0.0 uploader with SHA-1 duplicate pre-check, strict OpenAPI payloads, thread-safe album creation, and retry backoff.
- Zero external runtime calls: `STRICT_LOCAL_ONLY=true` blocks non-local hosts, CDN-backed `/docs` and `/redoc` are disabled, and strict CSP headers are enforced.

## Prerequisites

- **Docker mode**: Docker and Docker Compose (`linux/amd64` or `linux/arm64`).
- **Local mode**: Python **3.11+** (3.12 recommended), `exiftool` on `PATH`, and `uv` or `pip`.

## Storage Layout

Mounted at `./data:/app/data` in Docker:

```text
data/
  state.db                                      # SQLite WAL job index & scan counter
  upload/raw/<media_id>/<capture_id>.jpg        # Immutable original captures
  upload/processed/<media_id>/<capture_id>.jpg  # Processed sRGB JPEGs
  temp/                                         # Atomic staging for uploads & outputs
```

## Docker Setup

From the repository root (after configuring `.env` from `.env.example`):

```bash
docker compose up -d --build
```

Multi-architecture image build (`linux/amd64` and `linux/arm64`):

```bash
docker buildx build \
  --platform linux/amd64,linux/arm64 \
  -t photo-digitizer-server:local \
  ./server
```

On pushes to `main` touching `server/`, `.github/workflows/server.yml` runs `pytest`, builds both `linux/amd64` and `linux/arm64`, and pushes the image to GHCR.

## Local Development & Tests

```bash
cd server
uv venv .venv --python 3.12
uv pip install --python .venv/bin/python -e ".[dev]"
.venv/bin/pytest -v
```

Run locally without Docker:

```bash
DATA_DIR=./data API_TOKEN=dev-token .venv/bin/uvicorn app.main:app --host 0.0.0.0 --port 8000
```

Note on concurrency: keep Uvicorn at a single worker process (`--workers 1`, default) and scale background processing via `WORKER_CONCURRENCY`, since SQLite and the worker pool coordinate inside one process.

## Immich 4.0.0 Integration

- Authenticates with `x-api-key`.
- Does not send removed fields (`deviceId`, `deviceAssetId`).
- Runs `POST /api/assets/bulk-upload-check` with SHA-1 before uploading binary data.
- Sends strictly documented `POST /api/assets` fields (`assetData`, `fileCreatedAt`, `fileModifiedAt`, `filename`, formatted as `<scan_number>_<media_id_prefix>.jpg`).
- Treats HTTP `200` (duplicate) and `201` (created) as success.
- Ensures `IMMICH_DATE_UNKNOWN_ALBUM` (default `"Date unknown"`) exists with thread-safe locking and calls `PUT /api/albums/{id}/assets` with deduplicated asset IDs.
- `IMMICH_MULTI_SHOT_MODE=best_only` uploads only the winning capture per `media_id` (latest retake, else sharpest); all raw and processed files stay on disk.

## Security Defaults

- Empty `API_TOKEN` fails closed with `503 AUTH_NOT_CONFIGURED` unless `ALLOW_UNAUTHENTICATED=true`.
- `STRICT_LOCAL_ONLY=true` validates `IMMICH_URL` against loopback, private LAN, Tailscale (`100.64.0.0/10`), single-label hostnames, and local suffixes; `trust_env=False` and `follow_redirects=False` are set on the HTTP client.
- Uploaded files must start with JPEG SOI magic bytes (`0xFF 0xD8 0xFF`) and match the supplied SHA-256.
- All stored file paths are verified to stay inside `DATA_DIR`.
- All ExifTool arguments are sanitized and terminated with `--` before the path.

## Extending Date Reading

`app/date_reader.py` defines a `DateReader` protocol and defaults to `NoOpDateReader` (`DATE_READING_ENABLED=false`). A local vision implementation can plug into `ProcessingWorker` without changing the upload queue or API contract.
