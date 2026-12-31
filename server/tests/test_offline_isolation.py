from __future__ import annotations

from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.immich import ImmichClient
from app.main import create_app
from app.net_guard import ExternalHostBlockedError, is_owned_url


def test_is_owned_url_allows_only_owned_networks():
    assert is_owned_url("http://127.0.0.1:2283")
    assert is_owned_url("http://localhost:2283")
    assert is_owned_url("http://192.168.1.40:2283")
    assert is_owned_url("http://10.0.0.5:2283")
    assert is_owned_url("http://172.16.10.2:2283")
    assert is_owned_url("http://100.64.0.10:2283")
    assert is_owned_url("http://100.127.255.1:2283")
    assert is_owned_url("http://immich:2283")
    assert is_owned_url("http://nas.local:2283")
    assert is_owned_url("http://server.ts.net:2283")
    assert is_owned_url("http://[fd7a:115c:a1e0::1]:2283")

    assert not is_owned_url("https://example.com")
    assert not is_owned_url("https://api.openai.com")
    assert not is_owned_url("http://8.8.8.8:2283")
    assert not is_owned_url("http://100.63.255.255:2283")
    assert not is_owned_url("http://100.128.0.1:2283")
    assert not is_owned_url("ftp://192.168.1.10/photo.jpg")


def test_immich_client_blocks_external_url_by_default():
    with pytest.raises(ExternalHostBlockedError):
        ImmichClient("https://example.com", "key", strict_local_only=True)


def test_cdn_docs_disabled_and_strict_csp_enabled(tmp_path: Path):
    settings = Settings(data_dir=tmp_path / "data", enable_worker=False)
    app = create_app(settings)
    with TestClient(app) as client:
        # CDN-backed Swagger/ReDoc must be disabled (zero external jsDelivr/Google Fonts requests).
        assert client.get("/docs").status_code == 404
        assert client.get("/redoc").status_code == 404

        ui = client.get("/")
        assert ui.status_code == 200
        csp = ui.headers.get("content-security-policy", "")
        assert "default-src 'self'" in csp
        assert "connect-src 'self'" in csp
        assert ui.headers.get("referrer-policy") == "no-referrer"
        assert "cdn." not in ui.text.lower()
        assert "http://" not in ui.text.lower()
        assert "https://" not in ui.text.lower()
