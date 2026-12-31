from __future__ import annotations

import json
import logging
import threading
import time
from pathlib import Path
from typing import Optional

import cv2
import numpy as np

from app.config import Settings
from app.date_reader import DateReader, NoOpDateReader
from app.db import Database
from app.immich import ImmichClient, sha1_hex
from app.processing.color import apply_calibration
from app.processing.crop import crop_and_straighten
from app.processing.exif import write_exif_metadata
from app.processing.orientation import detect_orientation, rotate_image_cw
from app.storage import atomic_write_bytes, processed_file_path, resolve_safe_data_path

logger = logging.getLogger(__name__)


def _encode_srgb_jpeg(bgr: np.ndarray, quality: int) -> bytes:
    """Encode BGR image as high-quality JPEG (4:4:4 chroma subsampling when supported)."""
    params = [cv2.IMWRITE_JPEG_QUALITY, int(quality)]
    if hasattr(cv2, "IMWRITE_JPEG_SAMPLING_FACTOR") and hasattr(cv2, "IMWRITE_JPEG_SAMPLING_FACTOR_444"):
        params.extend([cv2.IMWRITE_JPEG_SAMPLING_FACTOR, cv2.IMWRITE_JPEG_SAMPLING_FACTOR_444])
    ok, buf = cv2.imencode(".jpg", bgr, params)
    if not ok:
        raise RuntimeError("OpenCV failed to encode JPEG")
    return buf.tobytes()


def _backoff_seconds(attempts: int) -> float:
    return float(min(300.0, 2.0 * (2 ** max(0, attempts - 1))))


def _normalized_quad_json(
    quad_points: Optional[list[tuple[float, float]]],
    width: int,
    height: int,
) -> Optional[str]:
    if not quad_points or len(quad_points) != 4 or width <= 0 or height <= 0:
        return None
    norm = [[round(x / width, 5), round(y / height, 5)] for x, y in quad_points]
    return json.dumps(norm)


def _upload_filename(row: dict) -> str:
    scan_num = row.get("scan_number")
    short_media = str(row.get("media_id", ""))[:8]
    if scan_num is not None:
        return f"{int(scan_num):04d}_{short_media}.jpg"
    return f"{short_media}_{row['capture_id'][:8]}.jpg"


class ProcessingWorker:
    """Multi-threaded background worker pool backed by SQLite atomic claims.

    Safe for concurrent multi-phone scanning and restart recovery.
    """

    def __init__(
        self,
        settings: Settings,
        db: Database,
        *,
        date_reader: Optional[DateReader] = None,
        immich_client: Optional[ImmichClient] = None,
    ) -> None:
        self.settings = settings
        self.db = db
        self.date_reader = date_reader or NoOpDateReader()
        self._immich_client = immich_client
        self._immich_lock = threading.Lock()
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []

    def _get_immich(self) -> Optional[ImmichClient]:
        with self._immich_lock:
            if self._immich_client is not None:
                return self._immich_client
            if self.settings.immich_configured:
                self._immich_client = ImmichClient(
                    self.settings.immich_url,
                    self.settings.immich_api_key,
                    timeout_seconds=self.settings.immich_timeout_seconds,
                    strict_local_only=self.settings.strict_local_only,
                )
                return self._immich_client
            return None

    @property
    def active_thread_count(self) -> int:
        return sum(1 for t in self._threads if t.is_alive())

    def start(self) -> None:
        self._stop.clear()
        self._threads = [t for t in self._threads if t.is_alive()]
        needed = max(1, int(self.settings.worker_concurrency)) - len(self._threads)
        for i in range(needed):
            t = threading.Thread(
                target=self._run_loop,
                name=f"photo-worker-{len(self._threads) + 1}",
                daemon=True,
            )
            self._threads.append(t)
            t.start()

    def stop(self, timeout: float = 5.0) -> None:
        self._stop.set()
        for t in self._threads:
            t.join(timeout=timeout)
        with self._immich_lock:
            if self._immich_client is not None:
                self._immich_client.close()
                self._immich_client = None

    def _run_loop(self) -> None:
        while not self._stop.is_set():
            did_work = self.run_once()
            if not did_work:
                self._stop.wait(timeout=self.settings.worker_poll_seconds)

    def run_once(self) -> bool:
        """Atomically claim at most one processing job and one upload job."""
        now = time.time()
        did_work = False

        to_process = self.db.claim_next_to_process(now)
        if to_process is not None:
            self.process_capture(to_process)
            did_work = True

        if self._get_immich() is not None:
            to_upload = self.db.claim_next_to_upload(now)
            if to_upload is not None:
                self.upload_capture(to_upload)
                did_work = True

        return did_work

    def _load_calibration_image(
        self, kind: str, session_id: str, device_id: str
    ) -> Optional[np.ndarray]:
        row = self.db.fetch_latest_calibration(kind, session_id=session_id, device_id=device_id)
        if not row:
            return None
        try:
            path = resolve_safe_data_path(self.settings, row["raw_path"])
        except ValueError:
            logger.error("Blocked unsafe calibration raw_path for %s", row.get("capture_id"))
            return None
        if not path.is_file():
            return None
        return cv2.imread(str(path), cv2.IMREAD_COLOR)

    def process_capture(self, row: dict) -> None:
        capture_id = row["capture_id"]
        media_id = row["media_id"]
        session_id = row.get("session_id", "default")
        device_id = row.get("device_id", "default")
        device_name = row.get("device_name", "Unknown device")
        scan_number = row.get("scan_number")

        try:
            raw_path = resolve_safe_data_path(self.settings, row["raw_path"])
            bgr = cv2.imread(str(raw_path), cv2.IMREAD_COLOR)
            if bgr is None:
                raise ValueError(f"Could not decode raw image at {raw_path}")
            raw_h, raw_w = bgr.shape[:2]

            empty_mat = self._load_calibration_image("empty_mat", session_id, device_id)
            white_sheet = (
                self._load_calibration_image("white_sheet", session_id, device_id)
                if self.settings.enable_calibration
                else None
            )
            grey_card = (
                self._load_calibration_image("grey_card", session_id, device_id)
                if self.settings.enable_calibration
                else None
            )

            manual_quad: Optional[list[list[float]]] = None
            if row.get("manual_quad_json"):
                manual_quad = json.loads(row["manual_quad_json"])

            keep_white_border = (
                bool(row["keep_white_border_override"])
                if row.get("keep_white_border_override") is not None
                else self.settings.keep_white_border
            )

            crop = crop_and_straighten(
                bgr,
                empty_mat_bgr=empty_mat,
                keep_white_border=keep_white_border,
                min_confidence=self.settings.min_crop_confidence,
                max_white_border_fraction=self.settings.max_white_border_fraction,
                manual_quad_normalized=manual_quad,
            )

            output_img = crop.image
            if self.settings.enable_calibration and (white_sheet is not None or grey_card is not None):
                output_img = apply_calibration(
                    output_img,
                    white_sheet_bgr=white_sheet,
                    grey_card_bgr=grey_card,
                )

            # Orientation correction: manual override wins, else automatic detection.
            manual_rot = row.get("manual_rotation_deg")
            if manual_rot is not None:
                rotation_deg = int(manual_rot) % 360
                orient_method = "manual"
                orient_conf = 1.0
            elif self.settings.auto_rotate and (crop.quad_found or not crop.needs_review):
                orient = detect_orientation(output_img)
                rotation_deg = orient.rotation_deg
                orient_method = orient.method
                orient_conf = orient.confidence
            else:
                rotation_deg = 0
                orient_method = "none"
                orient_conf = 0.0

            if rotation_deg != 0:
                output_img = rotate_image_cw(output_img, rotation_deg)

            dest_path = processed_file_path(self.settings, media_id, capture_id)
            if crop.needs_review and not crop.quad_found and manual_rot is None:
                # Preserve exact raw bytes when detection fails completely (never guess a crop).
                raw_bytes = raw_path.read_bytes()
                atomic_write_bytes(dest_path, self.settings.temp_dir, raw_bytes)
            else:
                jpeg_bytes = _encode_srgb_jpeg(output_img, self.settings.jpeg_quality)
                atomic_write_bytes(dest_path, self.settings.temp_dir, jpeg_bytes)

            # Date reading hook (NoOp in v1).
            date_res = self.date_reader.read_date(dest_path) if self.settings.date_reading_enabled else None
            confirmed_date = date_res.date if (date_res and date_res.found and not date_res.needs_review) else None

            write_exif_metadata(
                dest_path,
                date_time_original=confirmed_date,
                media_id=media_id,
                capture_id=capture_id,
                scan_number=scan_number,
                device_name=device_name,
                needs_review=crop.needs_review,
            )

            status = "needs_review" if crop.needs_review else "processed"
            detected_quad_json = _normalized_quad_json(crop.quad_points, raw_w, raw_h)
            self.db.update_capture(
                capture_id,
                status=status,
                processed_path=str(dest_path),
                processed_sha1=sha1_hex(dest_path),
                needs_review=1 if crop.needs_review else 0,
                review_reason=crop.review_reason,
                crop_confidence=crop.confidence,
                white_border_trimmed=1 if crop.white_border_trimmed else 0,
                detected_quad_json=detected_quad_json,
                rotation_deg=rotation_deg,
                orientation_method=orient_method,
                orientation_confidence=orient_conf,
                sharpness_score=crop.sharpness,
                error=None,
            )
        except Exception as exc:
            attempts = int(row.get("attempts", 0)) + 1
            logger.exception("Processing failed for %s (attempt %d)", capture_id, attempts)
            self.db.update_capture(
                capture_id,
                status="queued",
                attempts=attempts,
                next_retry_at=time.time() + _backoff_seconds(attempts),
                error=str(exc),
            )

    def _is_best_shot_for_media(self, row: dict) -> bool:
        if self.settings.immich_multi_shot_mode != "best_only":
            return True
        siblings = self.db.get_media_captures(row["media_id"])
        eligible = [s for s in siblings if s.get("processed_path") and not s.get("needs_review")]
        if not eligible:
            return True
        retakes = [s for s in eligible if s.get("is_retake")]
        winner = retakes[-1] if retakes else max(eligible, key=lambda s: float(s.get("sharpness_score") or 0.0))
        return winner["capture_id"] == row["capture_id"]

    def upload_capture(self, row: dict) -> None:
        capture_id = row["capture_id"]
        client = self._get_immich()
        if client is None:
            return

        if not self._is_best_shot_for_media(row):
            self.db.update_capture(capture_id, status="uploaded", error="superseded_by_better_shot")
            return

        try:
            processed_path = resolve_safe_data_path(self.settings, row["processed_path"])
        except ValueError:
            self.db.update_capture(capture_id, status="failed", error="invalid_processed_path")
            return
        if not processed_path.is_file():
            self.db.update_capture(capture_id, status="failed", error="processed_file_missing")
            return

        try:
            album = self.settings.immich_date_unknown_album.strip() or None
            result = client.upload_asset(
                processed_path,
                tracking_id=capture_id,
                file_created_at=row["captured_at"],
                file_modified_at=row["captured_at"],
                date_unknown_album=album,
                upload_filename=_upload_filename(row),
            )
            self.db.update_capture(
                capture_id,
                status="uploaded",
                immich_asset_id=result.asset_id,
                immich_album_added=1 if result.album_added else 0,
                error=None,
            )
        except Exception as exc:
            attempts = int(row.get("attempts", 0)) + 1
            logger.warning("Immich upload failed for %s (attempt %d): %s", capture_id, attempts, exc)
            self.db.update_capture(
                capture_id,
                status="failed",
                attempts=attempts,
                next_retry_at=time.time() + _backoff_seconds(attempts),
                error=str(exc),
            )
