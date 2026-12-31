from __future__ import annotations

import hashlib
import uuid
from pathlib import Path

from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app


def _make_client(tmp_path: Path, token: str = "test-secret") -> tuple[TestClient, Settings]:
    settings = Settings(
        api_token=token,
        data_dir=tmp_path / "data",
        enable_worker=False,
        max_upload_mb=5,
    )
    app = create_app(settings)
    return TestClient(app), settings


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def test_health_is_public(tmp_path: Path):
    client, _ = _make_client(tmp_path)
    with client:
        resp = client.get("/api/v1/health")
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "ok"
        assert body["auth_configured"] is True
        assert body["date_reading_enabled"] is False
        assert body["pending_jobs"] == 0


def test_upload_requires_bearer_token(tmp_path: Path):
    client, _ = _make_client(tmp_path)
    data = b"\xff\xd8\xff\xe0fakejpeg"
    with client:
        resp = client.post(
            "/api/v1/captures",
            files={"file": ("photo.jpg", data, "image/jpeg")},
            data={
                "capture_id": str(uuid.uuid4()),
                "media_id": str(uuid.uuid4()),
                "captured_at": "2026-12-31T10:00:00Z",
                "sha256": _sha256(data),
                "type": "photo",
            },
        )
        assert resp.status_code == 401


def test_upload_stores_raw_and_is_idempotent(tmp_path: Path):
    client, settings = _make_client(tmp_path)
    data = b"\xff\xd8\xff\xe0fake-jpeg-payload-1234"
    digest = _sha256(data)
    capture_id = str(uuid.uuid4())
    media_id = str(uuid.uuid4())
    headers = {"Authorization": "Bearer test-secret"}

    with client:
        r1 = client.post(
            "/api/v1/captures",
            headers=headers,
            files={"file": ("photo.jpg", data, "image/jpeg")},
            data={
                "capture_id": capture_id,
                "media_id": media_id,
                "captured_at": "2026-12-31T10:00:00Z",
                "sha256": digest,
                "type": "photo",
            },
        )
        assert r1.status_code == 201
        b1 = r1.json()
        assert b1["duplicate"] is False
        assert b1["sha256"] == digest
        assert b1["status"] == "queued"

        expected_path = settings.data_dir / "upload" / "raw" / media_id / f"{capture_id}.jpg"
        assert expected_path.read_bytes() == data
        assert list(settings.temp_dir.iterdir()) == []

        # Re-upload exact same capture_id + sha256 -> 200 duplicate=True
        r2 = client.post(
            "/api/v1/captures",
            headers=headers,
            files={"file": ("photo.jpg", data, "image/jpeg")},
            data={
                "capture_id": capture_id,
                "media_id": media_id,
                "captured_at": "2026-12-31T10:00:00Z",
                "sha256": digest.upper(),
                "type": "photo",
            },
        )
        assert r2.status_code == 200
        assert r2.json()["duplicate"] is True
        assert list(expected_path.parent.iterdir()) == [expected_path]

        # Same capture_id with DIFFERENT sha256 -> 409 Conflict
        other = b"\xff\xd8\xff\xe0different"
        r3 = client.post(
            "/api/v1/captures",
            headers=headers,
            files={"file": ("photo.jpg", other, "image/jpeg")},
            data={
                "capture_id": capture_id,
                "media_id": media_id,
                "captured_at": "2026-12-31T10:00:00Z",
                "sha256": _sha256(other),
                "type": "photo",
            },
        )
        assert r3.status_code == 409
        assert r3.json()["code"] == "CAPTURE_ID_CONFLICT"

        # Status lookup
        detail = client.get(f"/api/v1/captures/{capture_id}", headers=headers)
        assert detail.status_code == 200
        assert detail.json()["status"] == "queued"


def test_upload_rejects_sha256_mismatch_and_leaves_no_file(tmp_path: Path):
    client, settings = _make_client(tmp_path)
    data = b"\xff\xd8\xff\xe0payload"
    capture_id = str(uuid.uuid4())
    media_id = str(uuid.uuid4())
    with client:
        resp = client.post(
            "/api/v1/captures",
            headers={"Authorization": "Bearer test-secret"},
            files={"file": ("photo.jpg", data, "image/jpeg")},
            data={
                "capture_id": capture_id,
                "media_id": media_id,
                "captured_at": "2026-12-31T10:00:00Z",
                "sha256": "0" * 64,
                "type": "photo",
            },
        )
        assert resp.status_code == 422
        assert resp.json()["code"] == "SHA256_MISMATCH"
        assert not (settings.raw_dir / media_id / f"{capture_id}.jpg").exists()
        assert list(settings.temp_dir.iterdir()) == []


def test_calibration_requires_kind_and_registers(tmp_path: Path):
    client, _ = _make_client(tmp_path)
    data = b"\xff\xd8\xff\xe0white"
    headers = {"Authorization": "Bearer test-secret"}
    with client:
        bad = client.post(
            "/api/v1/captures",
            headers=headers,
            files={"file": ("white.jpg", data, "image/jpeg")},
            data={
                "capture_id": str(uuid.uuid4()),
                "media_id": str(uuid.uuid4()),
                "captured_at": "2026-12-31T10:00:00Z",
                "sha256": _sha256(data),
                "type": "calibration",
            },
        )
        assert bad.status_code == 400
        assert bad.json()["code"] == "INVALID_CALIBRATION_KIND"

        good = client.post(
            "/api/v1/captures",
            headers=headers,
            files={"file": ("white.jpg", data, "image/jpeg")},
            data={
                "capture_id": str(uuid.uuid4()),
                "media_id": str(uuid.uuid4()),
                "captured_at": "2026-12-31T10:00:00Z",
                "sha256": _sha256(data),
                "type": "calibration",
                "calibration_kind": "white_sheet",
                "session_id": "sess-1",
            },
        )
        assert good.status_code == 201
        assert good.json()["status"] == "registered"
        assert good.json()["calibration_kind"] == "white_sheet"
