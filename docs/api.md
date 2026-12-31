# Photo Digitizer API Contract (v1)

Both the Android app (`android/`) and FastAPI server (`server/`) implement this exact contract.

All examples use placeholder hosts (`<server-host>`). Never commit real IPs, Tailscale addresses, or tokens.

## Base URL & Authentication

- Base URL: `http://<server-host>:<port>` (configurable in Android Settings; recommended over Tailscale, which encrypts traffic at the WireGuard layer).
- Authentication: Shared secret Bearer token via the `Authorization` header:

```http
Authorization: Bearer <API_TOKEN>
```

| Endpoint | Auth required |
| --- | --- |
| `GET /api/v1/health` | **No** (allows fast reachability checks; returns `{ "auth_configured": bool }` without leaking secrets) |
| `POST /api/v1/captures` | **Yes** (`401` if invalid/missing; `503 AUTH_NOT_CONFIGURED` if `API_TOKEN` is unset and `ALLOW_UNAUTHENTICATED=false`) |
| `GET /api/v1/captures/{capture_id}` | **Yes** |

---

## `GET /api/v1/health`

Checks server liveness and readiness. Does **not** depend on Immich being reachable so phone uploads never stall.

### Response `200 OK`

```json
{
  "status": "ok",
  "version": "0.1.0",
  "auth_configured": true,
  "immich_configured": true,
  "immich_version_target": "4.0.0",
  "date_reading_enabled": false,
  "worker_concurrency": 2,
  "auto_rotate_enabled": true,
  "pending_jobs": 0,
  "needs_review_count": 0,
  "total_scans": 0
}
```

---

## `POST /api/v1/captures`

Uploads a single captured image (photo or calibration reference). The server **streams to `data/temp/`**, computes its SHA-256, verifies it matches the client-supplied `sha256`, `fsync`s the file, atomically moves it to:

```text
data/upload/raw/<media_id>/<capture_id>.jpg
```

records it in SQLite, enqueues background processing (for `type=photo`) or registers the calibration reference (for `type=calibration`), and replies **only after the file is safely persisted on disk**. The response **never waits** for cropping, color correction, or Immich upload.

### Request (`multipart/form-data`)

| Field | Type | Required | Constraints / Description |
| --- | --- | --- | --- |
| `file` | binary | Yes | JPEG image bytes (`image/jpeg`). Max size controlled by `MAX_UPLOAD_MB` (default `50`). |
| `capture_id` | string (UUID) | Yes | Client-generated unique ID for this specific shot. Used for idempotency. |
| `media_id` | string (UUID) | Yes | Logical print placement ID. Retakes/multiple shots of the same print share `media_id`. Calibration shots use a session UUID or calibration `media_id`. |
| `captured_at` | string (ISO-8601) | Yes | UTC timestamp when captured on the phone, e.g. `2026-12-31T10:45:12.345Z`. |
| `sha256` | string (hex) | Yes | Lowercase (case-insensitive accepted) 64-character SHA-256 digest of the uploaded `file` bytes. |
| `type` | string enum | Yes | `"photo"` or `"calibration"`. |
| `calibration_kind` | string enum | Conditional | Required when `type="calibration"`: `"empty_mat"`, `"white_sheet"`, or `"grey_card"`. Ignored/omitted for `photo`. |
| `session_id` | string | Optional | Session identifier grouping calibration references with photos (defaults to `"default"`). |
| `device_id` | string | Optional | Unique per-phone ID for multi-phone tracking & per-phone calibration scoping (defaults to `"default"`). |
| `device_name` | string | Optional | Human-readable phone label shown in Web UI & EXIF metadata (defaults to `"Unknown device"`). |
| `is_retake` | boolean | Optional | `true` if triggered by "Retake last" for the same `media_id` (default `false`). |
| `duplicate_warning` | boolean | Optional | `true` if the phone's perceptual hash matched an earlier shot in the session (default `false`). |

### Idempotency Semantics

- If `capture_id` is **new**: store file, insert DB row, return **`201 Created`**.
- If `capture_id` **already exists** in SQLite:
  - If the stored `sha256` matches the request `sha256`: **do not** create a copy or overwrite the raw file; return **`200 OK`** with `"duplicate": true` and the stored `sha256`.
  - If the `sha256` differs from the stored record: return **`409 Conflict`** (protects against corrupt retries reusing a `capture_id`).

### Response (`201 Created` or `200 OK`)

```json
{
  "capture_id": "2c8b4e3a-7f12-4a9b-8e21-1f5a7b9d0c11",
  "media_id": "8a1d3c2e-5f4b-4e8a-9c71-2b4d6e8f0a22",
  "scan_number": 42,
  "scan_label": "#0042",
  "device_id": "device-uuid",
  "device_name": "Galaxy S21 FE",
  "type": "photo",
  "calibration_kind": null,
  "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
  "size_bytes": 3841290,
  "status": "queued",
  "duplicate": false,
  "received_at": "2026-12-31T10:45:13.102Z"
}
```

Android **must delete its local copy only when**:
1. HTTP status is `200` or `201`, **and**
2. `response.capture_id == local.capture_id`, **and**
3. `response.sha256.lowercase() == local.sha256.lowercase()`.

### Error Responses

All errors return JSON:

```json
{
  "detail": "Human-readable error message",
  "code": "SHA256_MISMATCH"
}
```

| Status | `code` | Meaning / Client action |
| --- | --- | --- |
| `400` | `INVALID_SHA256` | Malformed `sha256` or UUID field |
| `400` | `INVALID_CALIBRATION_KIND` | Missing/invalid `calibration_kind` when `type=calibration` |
| `401` | `UNAUTHORIZED` | Missing or wrong Bearer token |
| `403` | `INVALID_PATH` | Stored file path failed `DATA_DIR` containment check |
| `409` | `CAPTURE_ID_CONFLICT` | Same `capture_id` already stored with a different `sha256` |
| `413` | `FILE_TOO_LARGE` | Upload exceeds `MAX_UPLOAD_MB` |
| `415` | `UNSUPPORTED_MEDIA_TYPE` | Payload is missing valid JPEG SOI magic bytes (`0xFF 0xD8 0xFF`) |
| `422` | `SHA256_MISMATCH` | Computed file SHA-256 did not match supplied `sha256` (client retries) |
| `422` | `VALIDATION_ERROR` | Missing required multipart fields |
| `500` | `STORAGE_ERROR` | Disk write/fsync failed (nothing acknowledged; client retries) |
| `503` | `AUTH_NOT_CONFIGURED` | `API_TOKEN` is unset and `ALLOW_UNAUTHENTICATED=false` |

---

## `GET /api/v1/captures/{capture_id}`

Returns the current server-side record and processing status for a capture.

### Response `200 OK`

```json
{
  "capture_id": "2c8b4e3a-7f12-4a9b-8e21-1f5a7b9d0c11",
  "media_id": "8a1d3c2e-5f4b-4e8a-9c71-2b4d6e8f0a22",
  "type": "photo",
  "calibration_kind": null,
  "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
  "size_bytes": 3841290,
  "status": "uploaded",
  "needs_review": false,
  "review_reason": null,
  "immich_asset_id": "f4c1a9d0-1b2c-4d3e-8f90-a1b2c3d4e5f6",
  "error": null,
  "received_at": "2026-12-31T10:45:13.102Z",
  "updated_at": "2026-12-31T10:45:18.910Z"
}
```

### Web UI & Edit Endpoints

| Endpoint | Method | Auth | Purpose |
| --- | --- | --- | --- |
| `/` | `GET` | No (shell) | Serves the offline-ready live monitoring & crop-edit Web UI |
| `/api/v1/ui/stats` | `GET` | Yes | Live counts, throughput/min, connected phones, worker pool, recent errors |
| `/api/v1/captures` | `GET` | Yes | Filter/search gallery (`status`, `search`, `device_id`, `limit`, `offset`) |
| `/api/v1/captures/{capture_id}/image/{kind}` | `GET` | Yes | Stream `raw`, `processed`, or `thumb` JPEG |
| `/api/v1/captures/{capture_id}/reprocess` | `POST` | Yes | Save `manual_quad`, `manual_rotation_deg` (0/90/180/270), `keep_white_border`, `clear_review`, `force_reupload` and re-queue |
| `/api/v1/captures/{capture_id}/retry-upload` | `POST` | Yes | Clear review flag and re-queue Immich upload immediately |

### Processing Status Values

- `registered` — calibration reference stored and ready for use
- `queued` — photo stored on disk, waiting for worker
- `processing` — cropping / colour correction / EXIF in progress
- `processed` — processed JPEG written; waiting for Immich upload (or Immich disabled)
- `needs_review` — low-confidence crop or ambiguous white-border trim; raw file preserved and marked for review
- `uploading` — currently uploading to Immich
- `uploaded` — accepted by Immich (including duplicate/"already exists")
- `failed` — retryable failure (error recorded in `error`; worker retries automatically with backoff)
