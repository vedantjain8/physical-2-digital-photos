# Server (`server/`)

FastAPI receiver, crash-safe SQLite background worker, OpenCV processor, ExifTool tagger, and Immich 4.0.0 uploader.

Implements [`docs/api.md`](../docs/api.md).

## Storage Layout

Mounted at `./data:/app/data` in Docker:

```text
data/
  state.db                                 # SQLite WAL job & capture index
  upload/raw/<media_id>/<capture_id>.jpg   # Immutable originals (never modified/deleted)
  upload/processed/<media_id>/<capture_id>.jpg
  temp/                                    # Atomic staging for uploads & outputs
```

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

## Multi-Arch Docker Build (amd64 + arm64)

```bash
docker buildx build \
  --platform linux/amd64,linux/arm64 \
  -t photo-digitizer-server:local \
  ./server
```

On pushes to `main` touching `server/`, `.github/workflows/server.yml` runs `pytest`, builds both `linux/amd64` and `linux/arm64`, and pushes to GHCR.

## Immich 4.0.0 Notes

- Sends `x-api-key` authentication.
- Does **not** send removed fields (`deviceId`, `deviceAssetId`).
- Runs `POST /api/assets/bulk-upload-check` with SHA-1 before uploading binary payloads.
- Uploads strictly documented `POST /api/assets` fields (`assetData`, `fileCreatedAt`, `fileModifiedAt`, `filename`).
- Treats HTTP `200` (duplicate) and `201` (created) as success.
- Creates/reuses `IMMICH_DATE_UNKNOWN_ALBUM` (default `"Date unknown"`) and calls `PUT /api/albums/{id}/assets` with deduplicated IDs.
- `IMMICH_MULTI_SHOT_MODE=best_only` uploads only the winning capture per `media_id` (latest retake, else sharpest); all raw & processed shots remain on disk.

## Future Date Reading

`app/date_reader.py` exposes a `DateReader` protocol and defaults to `NoOpDateReader` (`DATE_READING_ENABLED=false`). An Ollama vision implementation (`qwen3-vl:2b` / `minicpm-v:8b`) can plug straight into `ProcessingWorker` without changing the queue or API contract.
