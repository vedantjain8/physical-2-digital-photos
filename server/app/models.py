from __future__ import annotations

from typing import Literal, Optional

from pydantic import BaseModel

CaptureType = Literal["photo", "calibration"]
CalibrationKind = Literal["empty_mat", "white_sheet", "grey_card"]


class HealthResponse(BaseModel):
    status: str = "ok"
    version: str
    auth_configured: bool
    immich_configured: bool
    immich_version_target: str
    date_reading_enabled: bool
    worker_concurrency: int
    auto_rotate_enabled: bool
    pending_jobs: int
    needs_review_count: int
    total_scans: int


class CaptureAckResponse(BaseModel):
    capture_id: str
    media_id: str
    scan_number: Optional[int] = None
    scan_label: Optional[str] = None
    device_id: str = "default"
    device_name: str = "Unknown device"
    type: CaptureType
    calibration_kind: Optional[CalibrationKind] = None
    sha256: str
    size_bytes: int
    status: str
    duplicate: bool
    received_at: str


class CaptureDetailResponse(BaseModel):
    capture_id: str
    media_id: str
    scan_number: Optional[int] = None
    scan_label: Optional[str] = None
    session_id: str = "default"
    device_id: str = "default"
    device_name: str = "Unknown device"
    type: CaptureType
    calibration_kind: Optional[CalibrationKind] = None
    sha256: str
    size_bytes: int
    status: str
    is_retake: bool = False
    duplicate_warning: bool = False
    needs_review: bool
    review_reason: Optional[str] = None
    crop_confidence: Optional[float] = None
    white_border_trimmed: bool = False
    rotation_deg: int = 0
    manual_rotation_deg: Optional[int] = None
    orientation_method: Optional[str] = None
    orientation_confidence: Optional[float] = None
    keep_white_border_override: Optional[bool] = None
    manual_quad: Optional[list[list[float]]] = None
    detected_quad: Optional[list[list[float]]] = None
    sharpness_score: Optional[float] = None
    immich_asset_id: Optional[str] = None
    error: Optional[str] = None
    captured_at: str = ""
    received_at: str
    updated_at: str


class ReprocessRequest(BaseModel):
    manual_quad: Optional[list[list[float]]] = None  # 4 normalized [x, y] points (0..1)
    manual_rotation_deg: Optional[int] = None  # 0, 90, 180, 270
    keep_white_border: Optional[bool] = None
    clear_review: bool = False
    force_reupload: bool = False
