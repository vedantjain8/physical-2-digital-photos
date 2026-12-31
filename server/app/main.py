from __future__ import annotations

import json
import logging
import math
import re
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Optional

import cv2
from fastapi import Depends, FastAPI, File, Form, HTTPException, Query, Request, UploadFile, status
from fastapi.responses import FileResponse, JSONResponse, Response
from fastapi.staticfiles import StaticFiles

from app import __version__
from app.auth import get_settings, require_auth
from app.config import Settings
from app.db import Database, format_scan_label, utc_now_iso
from app.models import (
    CalibrationKind,
    CaptureAckResponse,
    CaptureDetailResponse,
    CaptureType,
    HealthResponse,
    ReprocessRequest,
)
from app.storage import (
    InvalidImageError,
    Sha256MismatchError,
    UploadTooLargeError,
    ensure_directories,
    resolve_safe_data_path,
    store_raw_capture,
)

logger = logging.getLogger(__name__)
SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
CONTROL_CHARS_RE = re.compile(r"[\x00-\x1f\x7f]+")
VALID_CALIBRATION_KINDS = {"empty_mat", "white_sheet", "grey_card"}
STATIC_DIR = Path(__file__).parent / "static"


def _clean_text(value: Optional[str], default: str, max_len: int = 64) -> str:
    cleaned = CONTROL_CHARS_RE.sub(" ", value or "").strip()[:max_len]
    return cleaned or default


def _validate_uuid(value: str, field_name: str) -> str:
    try:
        return str(uuid.UUID(value))
    except ValueError as exc:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail={"detail": f"Invalid UUID for {field_name}", "code": "INVALID_UUID"},
        ) from exc


def _error_response(status_code: int, code: str, detail: str) -> JSONResponse:
    return JSONResponse(status_code=status_code, content={"detail": detail, "code": code})


def _row_to_detail(row: dict) -> CaptureDetailResponse:
    scan_num = row.get("scan_number")
    detected_quad = json.loads(row["detected_quad_json"]) if row.get("detected_quad_json") else None
    manual_quad = json.loads(row["manual_quad_json"]) if row.get("manual_quad_json") else None
    kwb = row.get("keep_white_border_override")
    return CaptureDetailResponse(
        capture_id=row["capture_id"],
        media_id=row["media_id"],
        scan_number=scan_num,
        scan_label=format_scan_label(scan_num),
        session_id=row.get("session_id", "default"),
        device_id=row.get("device_id", "default"),
        device_name=row.get("device_name", "Unknown device"),
        type=row["type"],
        calibration_kind=row["calibration_kind"],
        sha256=row["sha256"],
        size_bytes=row["size_bytes"],
        status=row["status"],
        is_retake=bool(row.get("is_retake", 0)),
        duplicate_warning=bool(row.get("duplicate_warning", 0)),
        needs_review=bool(row["needs_review"]),
        review_reason=row["review_reason"],
        crop_confidence=row.get("crop_confidence"),
        white_border_trimmed=bool(row.get("white_border_trimmed", 0)),
        rotation_deg=int(row.get("rotation_deg") or 0),
        manual_rotation_deg=row.get("manual_rotation_deg"),
        orientation_method=row.get("orientation_method"),
        orientation_confidence=row.get("orientation_confidence"),
        keep_white_border_override=bool(kwb) if kwb is not None else None,
        manual_quad=manual_quad,
        detected_quad=detected_quad,
        sharpness_score=row.get("sharpness_score"),
        immich_asset_id=row["immich_asset_id"],
        error=row["error"],
        captured_at=row.get("captured_at", ""),
        received_at=row["received_at"],
        updated_at=row["updated_at"],
    )


def _render_thumbnail(image_path: Path, max_dim: int = 420) -> Optional[bytes]:
    img = cv2.imread(str(image_path), cv2.IMREAD_COLOR)
    if img is None:
        return None
    h, w = img.shape[:2]
    scale = min(1.0, max_dim / max(h, w))
    if scale < 0.99:
        img = cv2.resize(img, (max(1, int(w * scale)), max(1, int(h * scale))), interpolation=cv2.INTER_AREA)
    ok, buf = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 82])
    return buf.tobytes() if ok else None


def create_app(settings: Optional[Settings] = None) -> FastAPI:
    cfg = settings or Settings()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        ensure_directories(cfg)
        db = Database(cfg.db_path)
        recovered = db.reset_in_flight_jobs()
        if recovered:
            logger.info("Recovered %d interrupted job(s) on startup", recovered)

        app.state.settings = cfg
        app.state.db = db
        worker = None

        if cfg.enable_worker:
            from app.worker import ProcessingWorker

            worker = ProcessingWorker(cfg, db)
            worker.start()
            app.state.worker = worker
        else:
            app.state.worker = None

        try:
            yield
        finally:
            if worker is not None:
                worker.stop()
            db.close()

    app = FastAPI(
        title="Photo Digitizer Server",
        version=__version__,
        lifespan=lifespan,
        # Disable CDN-backed Swagger/ReDoc UIs so zero requests ever hit jsDelivr/Google Fonts.
        docs_url=None,
        redoc_url=None,
        openapi_url="/api/v1/openapi.json",
    )

    @app.middleware("http")
    async def offline_security_headers(request: Request, call_next):
        response = await call_next(request)
        response.headers["Content-Security-Policy"] = (
            "default-src 'self'; "
            "img-src 'self' blob: data:; "
            "connect-src 'self'; "
            "style-src 'self'; "
            "script-src 'self'; "
            "base-uri 'none'; "
            "form-action 'self'; "
            "frame-ancestors 'none'"
        )
        response.headers["Referrer-Policy"] = "no-referrer"
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["X-Frame-Options"] = "DENY"
        response.headers["Permissions-Policy"] = "camera=(), microphone=(), geolocation=()"
        return response

    if STATIC_DIR.is_dir():
        app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")

    @app.exception_handler(HTTPException)
    async def http_exception_handler(request: Request, exc: HTTPException):
        if isinstance(exc.detail, dict) and "code" in exc.detail and "detail" in exc.detail:
            return JSONResponse(status_code=exc.status_code, content=exc.detail)
        return JSONResponse(
            status_code=exc.status_code,
            content={"detail": str(exc.detail), "code": "HTTP_ERROR"},
        )

    @app.get("/", include_in_schema=False)
    def serve_ui():
        index = STATIC_DIR / "index.html"
        if not index.is_file():
            return JSONResponse({"status": "ok", "message": "Web UI static files not installed"})
        return FileResponse(str(index))

    @app.get("/api/v1/health", response_model=HealthResponse)
    def health(request: Request, settings: Settings = Depends(get_settings)) -> HealthResponse:
        db: Database = request.app.state.db
        counts = db.counts()
        return HealthResponse(
            status="ok",
            version=__version__,
            auth_configured=bool(settings.api_token.strip()),
            immich_configured=settings.immich_configured,
            immich_version_target=settings.immich_version_target,
            date_reading_enabled=settings.date_reading_enabled,
            worker_concurrency=settings.worker_concurrency,
            auto_rotate_enabled=settings.auto_rotate,
            pending_jobs=counts["pending_jobs"],
            needs_review_count=counts["needs_review_count"],
            total_scans=counts["total_scans"],
        )

    @app.post(
        "/api/v1/captures",
        response_model=CaptureAckResponse,
        dependencies=[Depends(require_auth)],
    )
    def upload_capture(
        request: Request,
        file: UploadFile = File(...),
        capture_id: str = Form(...),
        media_id: str = Form(...),
        captured_at: str = Form(...),
        sha256: str = Form(...),
        type: CaptureType = Form(...),
        calibration_kind: Optional[str] = Form(default=None),
        session_id: str = Form(default="default"),
        device_id: str = Form(default="default"),
        device_name: str = Form(default="Unknown device"),
        is_retake: bool = Form(default=False),
        duplicate_warning: bool = Form(default=False),
        settings: Settings = Depends(get_settings),
    ):
        db: Database = request.app.state.db

        norm_capture_id = _validate_uuid(capture_id, "capture_id")
        norm_media_id = _validate_uuid(media_id, "media_id")
        clean_session_id = _clean_text(session_id, "default", 64)
        clean_device_id = _clean_text(device_id, "default", 64)
        clean_device_name = _clean_text(device_name, "Unknown device", 64)
        clean_captured_at = _clean_text(captured_at, utc_now_iso(), 64)

        norm_sha = sha256.strip().lower()
        if not SHA256_RE.match(norm_sha):
            return _error_response(
                status.HTTP_400_BAD_REQUEST,
                "INVALID_SHA256",
                "sha256 must be a 64-character hex digest",
            )

        norm_cal_kind: Optional[CalibrationKind] = None
        if type == "calibration":
            if not calibration_kind or calibration_kind not in VALID_CALIBRATION_KINDS:
                return _error_response(
                    status.HTTP_400_BAD_REQUEST,
                    "INVALID_CALIBRATION_KIND",
                    "calibration_kind must be one of: empty_mat, white_sheet, grey_card",
                )
            norm_cal_kind = calibration_kind  # type: ignore[assignment]

        # Idempotency check BEFORE touching disk.
        existing = db.get_capture(norm_capture_id)
        if existing is not None:
            if existing["sha256"].lower() != norm_sha:
                return _error_response(
                    status.HTTP_409_CONFLICT,
                    "CAPTURE_ID_CONFLICT",
                    "capture_id already exists with a different sha256",
                )
            return JSONResponse(
                status_code=status.HTTP_200_OK,
                content=CaptureAckResponse(
                    capture_id=existing["capture_id"],
                    media_id=existing["media_id"],
                    scan_number=existing.get("scan_number"),
                    scan_label=format_scan_label(existing.get("scan_number")),
                    device_id=existing.get("device_id", clean_device_id),
                    device_name=existing.get("device_name", clean_device_name),
                    type=existing["type"],
                    calibration_kind=existing["calibration_kind"],
                    sha256=existing["sha256"],
                    size_bytes=existing["size_bytes"],
                    status=existing["status"],
                    duplicate=True,
                    received_at=existing["received_at"],
                ).model_dump(),
            )

        try:
            dest_path, size_bytes, actual_sha = store_raw_capture(
                settings,
                file.file,
                media_id=norm_media_id,
                capture_id=norm_capture_id,
                expected_sha256=norm_sha,
            )
        except UploadTooLargeError as exc:
            return _error_response(status.HTTP_413_REQUEST_ENTITY_TOO_LARGE, "FILE_TOO_LARGE", str(exc))
        except InvalidImageError as exc:
            return _error_response(415, "UNSUPPORTED_MEDIA_TYPE", str(exc))
        except Sha256MismatchError as exc:
            return _error_response(422, "SHA256_MISMATCH", str(exc))
        except OSError as exc:
            logger.exception("Failed to persist capture %s", norm_capture_id)
            return _error_response(
                status.HTTP_500_INTERNAL_SERVER_ERROR,
                "STORAGE_ERROR",
                f"Failed to store file on disk: {exc}",
            )

        now = utc_now_iso()
        initial_status = "registered" if type == "calibration" else "queued"
        record = {
            "capture_id": norm_capture_id,
            "media_id": norm_media_id,
            "session_id": clean_session_id,
            "device_id": clean_device_id,
            "device_name": clean_device_name,
            "type": type,
            "calibration_kind": norm_cal_kind,
            "captured_at": clean_captured_at,
            "received_at": now,
            "updated_at": now,
            "sha256": actual_sha,
            "size_bytes": size_bytes,
            "raw_path": str(dest_path),
            "is_retake": 1 if is_retake else 0,
            "duplicate_warning": 1 if duplicate_warning else 0,
            "status": initial_status,
        }
        try:
            scan_number = db.insert_capture_with_scan_number(record)
        except Exception:
            existing = db.get_capture(norm_capture_id)
            if existing is not None and existing["sha256"].lower() == actual_sha:
                return JSONResponse(
                    status_code=status.HTTP_200_OK,
                    content=CaptureAckResponse(
                        capture_id=existing["capture_id"],
                        media_id=existing["media_id"],
                        scan_number=existing.get("scan_number"),
                        scan_label=format_scan_label(existing.get("scan_number")),
                        device_id=existing.get("device_id", clean_device_id),
                        device_name=existing.get("device_name", clean_device_name),
                        type=existing["type"],
                        calibration_kind=existing["calibration_kind"],
                        sha256=existing["sha256"],
                        size_bytes=existing["size_bytes"],
                        status=existing["status"],
                        duplicate=True,
                        received_at=existing["received_at"],
                    ).model_dump(),
                )
            raise

        return JSONResponse(
            status_code=status.HTTP_201_CREATED,
            content=CaptureAckResponse(
                capture_id=norm_capture_id,
                media_id=norm_media_id,
                scan_number=scan_number,
                scan_label=format_scan_label(scan_number),
                device_id=clean_device_id,
                device_name=clean_device_name,
                type=type,
                calibration_kind=norm_cal_kind,
                sha256=actual_sha,
                size_bytes=size_bytes,
                status=initial_status,
                duplicate=False,
                received_at=now,
            ).model_dump(),
        )

    @app.get(
        "/api/v1/captures",
        dependencies=[Depends(require_auth)],
    )
    def list_captures(
        request: Request,
        status_filter: Optional[str] = Query(default=None, alias="status"),
        search: Optional[str] = Query(default=None),
        device_id: Optional[str] = Query(default=None),
        include_calibration: bool = Query(default=False),
        limit: int = Query(default=100, ge=1, le=500),
        offset: int = Query(default=0, ge=0),
    ):
        db: Database = request.app.state.db
        rows, total = db.list_captures(
            status_filter=status_filter,
            search=search,
            device_id=device_id,
            include_calibration=include_calibration,
            limit=limit,
            offset=offset,
        )
        return {
            "total": total,
            "items": [_row_to_detail(r).model_dump() for r in rows],
        }

    @app.get(
        "/api/v1/ui/stats",
        dependencies=[Depends(require_auth)],
    )
    def ui_stats(request: Request, settings: Settings = Depends(get_settings)):
        db: Database = request.app.state.db
        worker = request.app.state.worker
        return {
            "version": __version__,
            "counts": db.counts(),
            "throughput_per_min": db.throughput_per_minute(300),
            "devices": db.device_stats(),
            "recent_errors": db.recent_errors(10),
            "worker_concurrency": settings.worker_concurrency,
            "active_workers": worker.active_thread_count if worker else 0,
            "immich_configured": settings.immich_configured,
            "auto_rotate_enabled": settings.auto_rotate,
            "keep_white_border_default": settings.keep_white_border,
        }

    @app.get(
        "/api/v1/captures/{capture_id}",
        response_model=CaptureDetailResponse,
        dependencies=[Depends(require_auth)],
    )
    def get_capture(capture_id: str, request: Request) -> CaptureDetailResponse:
        norm_id = _validate_uuid(capture_id, "capture_id")
        db: Database = request.app.state.db
        row = db.get_capture(norm_id)
        if row is None:
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail={"detail": "Capture not found", "code": "NOT_FOUND"},
            )
        return _row_to_detail(row)

    @app.get(
        "/api/v1/captures/{capture_id}/image/{kind}",
        dependencies=[Depends(require_auth)],
    )
    def get_capture_image(capture_id: str, kind: str, request: Request):
        norm_id = _validate_uuid(capture_id, "capture_id")
        if kind not in {"raw", "processed", "thumb"}:
            return _error_response(400, "INVALID_KIND", "kind must be raw, processed, or thumb")

        db: Database = request.app.state.db
        row = db.get_capture(norm_id)
        if row is None:
            return _error_response(404, "NOT_FOUND", "Capture not found")

        try:
            if kind == "raw":
                path = resolve_safe_data_path(request.app.state.settings, row["raw_path"])
            else:
                proc = row.get("processed_path")
                candidate = proc if proc and Path(proc).is_file() else row["raw_path"]
                path = resolve_safe_data_path(request.app.state.settings, candidate)
        except ValueError:
            logger.error("Blocked path traversal attempt in DB record %s", norm_id)
            return _error_response(403, "INVALID_PATH", "Stored file path is outside data directory")

        if not path.is_file():
            return _error_response(404, "FILE_MISSING", "Image file not found on disk")

        if kind == "thumb":
            thumb = _render_thumbnail(path, max_dim=420)
            if thumb is None:
                return _error_response(500, "IMAGE_ERROR", "Failed to render thumbnail")
            return Response(
                content=thumb,
                media_type="image/jpeg",
                headers={"Cache-Control": "no-store"},
            )

        return FileResponse(
            str(path),
            media_type="image/jpeg",
            headers={"Cache-Control": "no-store"},
        )

    @app.post(
        "/api/v1/captures/{capture_id}/reprocess",
        response_model=CaptureDetailResponse,
        dependencies=[Depends(require_auth)],
    )
    def reprocess_capture(capture_id: str, payload: ReprocessRequest, request: Request):
        norm_id = _validate_uuid(capture_id, "capture_id")
        db: Database = request.app.state.db
        row = db.get_capture(norm_id)
        if row is None:
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail={"detail": "Capture not found", "code": "NOT_FOUND"},
            )
        if row["type"] != "photo":
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail={"detail": "Only photo captures can be reprocessed", "code": "INVALID_TYPE"},
            )

        fields: dict = {"next_retry_at": 0.0, "error": None}

        if payload.manual_quad is not None:
            if len(payload.manual_quad) != 4 or any(len(p) != 2 for p in payload.manual_quad):
                raise HTTPException(
                    status_code=status.HTTP_400_BAD_REQUEST,
                    detail={"detail": "manual_quad must contain 4 [x, y] points", "code": "INVALID_QUAD"},
                )
            clamped = []
            for p in payload.manual_quad:
                px, py = float(p[0]), float(p[1])
                if not (math.isfinite(px) and math.isfinite(py)):
                    raise HTTPException(
                        status_code=status.HTTP_400_BAD_REQUEST,
                        detail={"detail": "manual_quad coordinates must be finite numbers", "code": "INVALID_QUAD"},
                    )
                clamped.append([max(0.0, min(1.0, px)), max(0.0, min(1.0, py))])
            fields["manual_quad_json"] = json.dumps(clamped)

        if payload.manual_rotation_deg is not None:
            if payload.manual_rotation_deg % 90 != 0:
                raise HTTPException(
                    status_code=status.HTTP_400_BAD_REQUEST,
                    detail={"detail": "manual_rotation_deg must be 0, 90, 180, or 270", "code": "INVALID_ROTATION"},
                )
            fields["manual_rotation_deg"] = int(payload.manual_rotation_deg) % 360

        if payload.keep_white_border is not None:
            fields["keep_white_border_override"] = 1 if payload.keep_white_border else 0

        if payload.clear_review:
            fields["needs_review"] = 0
            fields["review_reason"] = None

        if payload.force_reupload:
            fields["immich_asset_id"] = None
            fields["immich_album_added"] = 0

        fields["status"] = "queued"
        db.update_capture(norm_id, **fields)
        updated = db.get_capture(norm_id)
        return _row_to_detail(updated)  # type: ignore[arg-type]

    @app.post(
        "/api/v1/captures/{capture_id}/retry-upload",
        response_model=CaptureDetailResponse,
        dependencies=[Depends(require_auth)],
    )
    def retry_upload(capture_id: str, request: Request):
        norm_id = _validate_uuid(capture_id, "capture_id")
        db: Database = request.app.state.db
        row = db.get_capture(norm_id)
        if row is None:
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail={"detail": "Capture not found", "code": "NOT_FOUND"},
            )
        db.update_capture(
            norm_id,
            status="processed",
            needs_review=0,
            review_reason=None,
            next_retry_at=0.0,
            error=None,
        )
        return _row_to_detail(db.get_capture(norm_id))  # type: ignore[arg-type]

    return app


app = create_app()
