from __future__ import annotations

import hashlib
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import cv2
import numpy as np
from fastapi.testclient import TestClient

from app.config import Settings
from app.db import Database
from app.main import create_app
from app.processing.orientation import detect_orientation, rotate_image_cw
from app.worker import ProcessingWorker


def _jpeg_bytes(bgr: np.ndarray) -> bytes:
    ok, buf = cv2.imencode(".jpg", bgr, [cv2.IMWRITE_JPEG_QUALITY, 92])
    assert ok
    return buf.tobytes()


def _make_sample_photo() -> np.ndarray:
    img = np.full((360, 480, 3), (40, 40, 40), dtype=np.uint8)
    cv2.rectangle(img, (80, 60), (400, 300), (60, 140, 220), -1)
    cv2.circle(img, (240, 180), 55, (20, 200, 90), -1)
    return img


def test_orientation_flips_clear_upside_down_sky():
    # Bright blue sky at the bottom, dark ground at the top -> clearly upside down (180 deg).
    img = np.zeros((300, 400, 3), dtype=np.uint8)
    img[:150, :] = (25, 35, 25)      # dark ground at top
    img[150:, :] = (235, 195, 130)  # bright blue sky at bottom
    res = detect_orientation(img)
    assert res.rotation_deg == 180
    assert res.method == "auto_sky"

    upright = rotate_image_cw(img, res.rotation_deg)
    assert detect_orientation(upright).rotation_deg == 0


def test_concurrent_multi_phone_uploads_assign_unique_scan_numbers(tmp_path: Path):
    settings = Settings(
        api_token="tok",
        data_dir=tmp_path / "data",
        enable_worker=False,
        worker_concurrency=3,
    )
    app = create_app(settings)
    sample = _jpeg_bytes(_make_sample_photo())
    digest = hashlib.sha256(sample).hexdigest()
    headers = {"Authorization": "Bearer tok"}

    with TestClient(app) as client:
        def upload(idx: int) -> dict:
            phone = (idx % 3) + 1
            r = client.post(
                "/api/v1/captures",
                headers=headers,
                files={"file": (f"p{idx}.jpg", sample, "image/jpeg")},
                data={
                    "capture_id": str(uuid.uuid4()),
                    "media_id": str(uuid.uuid4()),
                    "captured_at": "2026-12-31T12:00:00Z",
                    "sha256": digest,
                    "type": "photo",
                    "device_id": f"phone-{phone}",
                    "device_name": f"Phone {phone}",
                },
            )
            assert r.status_code == 201, r.text
            return r.json()

        with ThreadPoolExecutor(max_workers=6) as pool:
            results = list(pool.map(upload, range(18)))

        scan_nums = sorted(r["scan_number"] for r in results)
        assert scan_nums == list(range(1, 19))

        stats = client.get("/api/v1/ui/stats", headers=headers)
        assert stats.status_code == 200
        body = stats.json()
        assert body["counts"]["total_scans"] == 18
        assert len(body["devices"]) == 3
        assert sum(d["photos"] for d in body["devices"]) == 18

        # Retake reusing an existing media_id keeps the SAME scan_number.
        existing_media = results[0]["media_id"]
        expected_num = results[0]["scan_number"]
        retake = client.post(
            "/api/v1/captures",
            headers=headers,
            files={"file": ("retake.jpg", sample, "image/jpeg")},
            data={
                "capture_id": str(uuid.uuid4()),
                "media_id": existing_media,
                "captured_at": "2026-12-31T12:01:00Z",
                "sha256": digest,
                "type": "photo",
                "device_id": "phone-1",
                "device_name": "Phone 1",
                "is_retake": "true",
            },
        )
        assert retake.status_code == 201
        assert retake.json()["scan_number"] == expected_num

        # Search by formatted scan label works.
        search = client.get(f"/api/v1/captures?search={expected_num:04d}", headers=headers)
        assert search.status_code == 200
        assert all(item["scan_number"] == expected_num for item in search.json()["items"])


def test_web_ui_manual_crop_rotate_and_worker_pool_claims(tmp_path: Path):
    settings = Settings(
        api_token="tok",
        data_dir=tmp_path / "data",
        enable_worker=False,
        worker_concurrency=2,
    )
    app = create_app(settings)
    sample = _jpeg_bytes(_make_sample_photo())
    digest = hashlib.sha256(sample).hexdigest()
    headers = {"Authorization": "Bearer tok"}
    cid = str(uuid.uuid4())
    mid = str(uuid.uuid4())

    with TestClient(app) as client:
        # Web UI HTML loads cleanly
        ui = client.get("/")
        assert ui.status_code == 200
        assert "Photo Digitizer" in ui.text

        r = client.post(
            "/api/v1/captures",
            headers=headers,
            files={"file": ("shot.jpg", sample, "image/jpeg")},
            data={
                "capture_id": cid,
                "media_id": mid,
                "captured_at": "2026-12-31T12:00:00Z",
                "sha256": digest,
                "type": "photo",
                "device_id": "dev-a",
                "device_name": "S21 FE",
            },
        )
        assert r.status_code == 201
        assert r.json()["scan_label"] == "#0001"

        # Atomic claim guarantees a second claim does not pick the same job.
        db: Database = app.state.db
        first_claim = db.claim_next_to_process(9e12)
        second_claim = db.claim_next_to_process(9e12)
        assert first_claim is not None and first_claim["capture_id"] == cid
        assert second_claim is None

        # User edits crop quad + rotates 90 deg CW via Web UI API.
        edit_resp = client.post(
            f"/api/v1/captures/{cid}/reprocess",
            headers=headers,
            json={
                "manual_quad": [[0.15, 0.15], [0.85, 0.15], [0.85, 0.85], [0.15, 0.85]],
                "manual_rotation_deg": 90,
                "keep_white_border": True,
                "clear_review": True,
            },
        )
        assert edit_resp.status_code == 200
        assert edit_resp.json()["status"] == "queued"

        worker = ProcessingWorker(settings, db)
        assert worker.run_once() is True

        detail = client.get(f"/api/v1/captures/{cid}", headers=headers).json()
        assert detail["status"] == "processed"
        assert detail["rotation_deg"] == 90
        assert detail["orientation_method"] == "manual"
        assert detail["manual_rotation_deg"] == 90

        # Thumbnail and processed image endpoints serve JPEGs.
        thumb = client.get(f"/api/v1/captures/{cid}/image/thumb", headers=headers)
        assert thumb.status_code == 200
        assert thumb.headers["content-type"] == "image/jpeg"

        # Verify rotated dimensions (originally wider than tall -> now taller than wide).
        proc_bytes = client.get(f"/api/v1/captures/{cid}/image/processed", headers=headers).content
        proc_img = cv2.imdecode(np.frombuffer(proc_bytes, np.uint8), cv2.IMREAD_COLOR)
        assert proc_img.shape[0] > proc_img.shape[1]
