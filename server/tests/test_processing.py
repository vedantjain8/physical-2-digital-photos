from __future__ import annotations

import hashlib
import uuid
from pathlib import Path

import cv2
import numpy as np

from app.config import Settings
from app.db import Database, utc_now_iso
from app.processing.color import apply_calibration
from app.processing.crop import crop_and_straighten
from app.worker import ProcessingWorker


def _make_scene(
    *,
    with_white_border: bool = False,
    off_center: bool = True,
    mat_bgr: tuple[int, int, int] = (35, 35, 35),
) -> tuple[np.ndarray, np.ndarray]:
    """Build synthetic empty mat + tilted/off-center rectangular print."""
    h, w = 800, 1000
    empty = np.full((h, w, 3), mat_bgr, dtype=np.uint8)
    scene = empty.copy()

    # Colorful print interior (landscape gradient + blocks so it's never mistaken for white border)
    pw, ph = 360, 260
    photo = np.zeros((ph, pw, 3), dtype=np.uint8)
    for y in range(ph):
        photo[y, :, 0] = int(60 + 140 * y / ph)
        photo[y, :, 1] = int(120 + 60 * (1 - y / ph))
        photo[y, :, 2] = 90
    cv2.rectangle(photo, (40, 40), (160, 180), (40, 80, 210), -1)
    cv2.circle(photo, (260, 130), 60, (20, 180, 120), -1)

    if with_white_border:
        b = 18
        canvas = np.full((ph + 2 * b, pw + 2 * b, 3), 248, dtype=np.uint8)
        canvas[b : b + ph, b : b + pw] = photo
        photo = canvas

    fh, fw = photo.shape[:2]
    src = np.array([[0, 0], [fw - 1, 0], [fw - 1, fh - 1], [0, fh - 1]], dtype=np.float32)
    if off_center:
        dst = np.array([[520, 140], [880, 165], [860, 445], [500, 420]], dtype=np.float32)
    else:
        dst = np.array([[300, 250], [700, 250], [700, 550], [300, 550]], dtype=np.float32)

    m = cv2.getPerspectiveTransform(src, dst)
    warped_patch = cv2.warpPerspective(photo, m, (w, h))
    mask = cv2.warpPerspective(np.full((fh, fw), 255, dtype=np.uint8), m, (w, h))
    scene[mask > 0] = warped_patch[mask > 0]
    return empty, scene


def test_off_center_print_is_cropped_and_straightened():
    empty, scene = _make_scene(with_white_border=False, off_center=True)
    res = crop_and_straighten(scene, empty_mat_bgr=empty, keep_white_border=False)
    assert res.quad_found is True
    assert res.needs_review is False
    assert res.confidence >= 0.70
    # Output should be roughly the print size (360x260), not full 1000x800 frame.
    assert 300 <= res.image.shape[1] <= 420
    assert 200 <= res.image.shape[0] <= 320


def test_white_border_trimmed_when_setting_false():
    empty, scene = _make_scene(with_white_border=True, off_center=True)
    stripped = crop_and_straighten(scene, empty_mat_bgr=empty, keep_white_border=False)
    kept = crop_and_straighten(scene, empty_mat_bgr=empty, keep_white_border=True)

    assert stripped.quad_found is True
    assert stripped.white_border_trimmed is True
    assert stripped.needs_review is False
    assert kept.white_border_trimmed is False
    assert stripped.image.shape[0] < kept.image.shape[0]
    assert stripped.image.shape[1] < kept.image.shape[1]


def test_low_contrast_blank_scene_marks_needs_review():
    blank = np.full((600, 800, 3), 120, dtype=np.uint8)
    res = crop_and_straighten(blank, empty_mat_bgr=blank, keep_white_border=False)
    assert res.needs_review is True
    assert res.quad_found is False


def test_calibration_corrects_color_cast_and_vignetting():
    h, w = 240, 320
    # Simulate warm yellow-cast uneven white sheet (brighter center, darker edges).
    yy, xx = np.mgrid[0:h, 0:w]
    dist = np.sqrt(((xx - w / 2) / (w / 2)) ** 2 + ((yy - h / 2) / (h / 2)) ** 2)
    illum = np.clip(1.0 - 0.25 * dist, 0.65, 1.0)
    white_sheet = np.zeros((h, w, 3), dtype=np.uint8)
    white_sheet[:, :, 0] = (170 * illum).astype(np.uint8)  # blue weaker
    white_sheet[:, :, 1] = (205 * illum).astype(np.uint8)
    white_sheet[:, :, 2] = (225 * illum).astype(np.uint8)  # red stronger

    # Neutral gray print shot under the same cast.
    raw = (white_sheet.astype(np.float32) * 0.6).astype(np.uint8)
    corrected = apply_calibration(raw, white_sheet_bgr=white_sheet, grey_card_bgr=None)

    center = corrected[h // 2 - 20 : h // 2 + 20, w // 2 - 20 : w // 2 + 20].mean(axis=(0, 1))
    corner = corrected[10:40, 10:40].mean(axis=(0, 1))
    # Channels should now be much closer to neutral & center/corner brightness closer together.
    assert float(center.max() - center.min()) < 10.0
    assert abs(float(center.mean() - corner.mean())) < 18.0


def test_worker_resumes_interrupted_job_and_never_modifies_raw(tmp_path: Path):
    settings = Settings(
        data_dir=tmp_path / "data",
        enable_worker=False,
        keep_white_border=False,
    )
    settings.raw_dir.mkdir(parents=True, exist_ok=True)
    db = Database(settings.db_path)

    empty, scene = _make_scene(with_white_border=False, off_center=True)
    media_id = str(uuid.uuid4())
    capture_id = str(uuid.uuid4())
    cal_id = str(uuid.uuid4())
    raw_dir = settings.raw_dir / media_id
    raw_dir.mkdir(parents=True, exist_ok=True)
    raw_path = raw_dir / f"{capture_id}.jpg"
    cal_path = raw_dir / f"{cal_id}.jpg"
    cv2.imwrite(str(raw_path), scene)
    cv2.imwrite(str(cal_path), empty)
    original_sha = hashlib.sha256(raw_path.read_bytes()).hexdigest()
    now = utc_now_iso()

    db.insert_capture({
        "capture_id": cal_id,
        "media_id": media_id,
        "session_id": "s1",
        "type": "calibration",
        "calibration_kind": "empty_mat",
        "captured_at": now,
        "received_at": now,
        "updated_at": now,
        "sha256": hashlib.sha256(cal_path.read_bytes()).hexdigest(),
        "size_bytes": cal_path.stat().st_size,
        "raw_path": str(cal_path),
        "status": "registered",
    })
    db.insert_capture({
        "capture_id": capture_id,
        "media_id": media_id,
        "session_id": "s1",
        "type": "photo",
        "calibration_kind": None,
        "captured_at": now,
        "received_at": now,
        "updated_at": now,
        "sha256": original_sha,
        "size_bytes": raw_path.stat().st_size,
        "raw_path": str(raw_path),
        "status": "processing",  # simulate crash mid-processing!
    })

    # Startup recovery resets processing -> queued.
    assert db.reset_in_flight_jobs() == 1
    worker = ProcessingWorker(settings, db)
    assert worker.run_once() is True

    updated = db.get_capture(capture_id)
    assert updated is not None
    assert updated["status"] == "processed"
    assert Path(updated["processed_path"]).is_file()
    # Raw file must remain byte-for-byte untouched.
    assert hashlib.sha256(raw_path.read_bytes()).hexdigest() == original_sha
    db.close()
