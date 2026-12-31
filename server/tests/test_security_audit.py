from __future__ import annotations

import hashlib
import uuid
from pathlib import Path

import cv2
import numpy as np
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app


def _valid_jpeg() -> bytes:
    ok, buf = cv2.imencode(".jpg", np.full((32, 32, 3), 120, dtype=np.uint8))
    assert ok
    return buf.tobytes()


def test_auth_fails_closed_when_api_token_unset(tmp_path: Path):
    settings = Settings(api_token="", allow_unauthenticated=False, data_dir=tmp_path / "data", enable_worker=False)
    with TestClient(create_app(settings)) as client:
        # Health stays reachable so operator sees auth_configured=False.
        h = client.get("/api/v1/health")
        assert h.status_code == 200
        assert h.json()["auth_configured"] is False

        # Protected endpoints fail closed with 503.
        assert client.get("/api/v1/ui/stats").status_code == 503
        assert client.get("/api/v1/captures").status_code == 503


def test_upload_rejects_non_jpeg_payload(tmp_path: Path):
    settings = Settings(api_token="tok", data_dir=tmp_path / "data", enable_worker=False)
    evil = b"<html><script>alert(1)</script></html>"
    digest = hashlib.sha256(evil).hexdigest()
    with TestClient(create_app(settings)) as client:
        r = client.post(
            "/api/v1/captures",
            headers={"Authorization": "Bearer tok"},
            files={"file": ("evil.jpg", evil, "image/jpeg")},
            data={
                "capture_id": str(uuid.uuid4()),
                "media_id": str(uuid.uuid4()),
                "captured_at": "2026-12-31T12:00:00Z",
                "sha256": digest,
                "type": "photo",
            },
        )
        assert r.status_code == 415
        assert r.json()["code"] == "UNSUPPORTED_MEDIA_TYPE"
        assert list(settings.temp_dir.iterdir()) == []


def test_image_endpoint_blocks_path_traversal_in_db(tmp_path: Path):
    settings = Settings(api_token="tok", data_dir=tmp_path / "data", enable_worker=False)
    secret_file = tmp_path / "secret.txt"
    secret_file.write_text("do-not-leak")
    jpg = _valid_jpeg()
    cid = str(uuid.uuid4())
    mid = str(uuid.uuid4())

    with TestClient(create_app(settings)) as client:
        r = client.post(
            "/api/v1/captures",
            headers={"Authorization": "Bearer tok"},
            files={"file": ("ok.jpg", jpg, "image/jpeg")},
            data={
                "capture_id": cid,
                "media_id": mid,
                "captured_at": "2026-12-31T12:00:00Z",
                "sha256": hashlib.sha256(jpg).hexdigest(),
                "type": "photo",
            },
        )
        assert r.status_code == 201

        # Simulate DB tampering pointing raw_path outside data_dir.
        client.app.state.db.update_capture(cid, raw_path=str(secret_file))
        resp = client.get(f"/api/v1/captures/{cid}/image/raw", headers={"Authorization": "Bearer tok"})
        assert resp.status_code == 403
        assert resp.json()["code"] == "INVALID_PATH"


def test_reprocess_rejects_nan_quad_and_security_headers_present(tmp_path: Path):
    settings = Settings(api_token="tok", data_dir=tmp_path / "data", enable_worker=False)
    jpg = _valid_jpeg()
    cid = str(uuid.uuid4())
    mid = str(uuid.uuid4())
    with TestClient(create_app(settings)) as client:
        r = client.post(
            "/api/v1/captures",
            headers={"Authorization": "Bearer tok"},
            files={"file": ("ok.jpg", jpg, "image/jpeg")},
            data={
                "capture_id": cid,
                "media_id": mid,
                "captured_at": "2026-12-31T12:00:00Z",
                "sha256": hashlib.sha256(jpg).hexdigest(),
                "type": "photo",
            },
        )
        assert r.status_code == 201
        assert r.headers.get("x-frame-options") == "DENY"
        assert "camera=()" in r.headers.get("permissions-policy", "")

        bad = client.post(
            f"/api/v1/captures/{cid}/reprocess",
            headers={"Authorization": "Bearer tok", "Content-Type": "application/json"},
            content='{"manual_quad": [[NaN, 0.1], [0.9, 0.1], [0.9, 0.9], [0.1, 0.9]]}',
        )
        assert bad.status_code in (400, 422)
