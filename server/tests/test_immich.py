from __future__ import annotations

import json
from pathlib import Path

import httpx

from app.immich import ImmichClient


def test_immich_v4_upload_omits_removed_fields_and_adds_album(tmp_path: Path):
    seen_requests: list[tuple[str, str, bytes]] = []
    albums: list[dict] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen_requests.append((request.method, request.url.path, request.content))
        if request.url.path == "/api/assets/bulk-upload-check":
            payload = json.loads(request.content.decode())
            cid = payload["assets"][0]["id"]
            return httpx.Response(200, json={"results": [{"id": cid, "action": "accept"}]})
        if request.url.path == "/api/assets":
            body = request.content.decode(errors="ignore")
            assert "deviceId" not in body
            assert "deviceAssetId" not in body
            assert "fileCreatedAt" in body
            assert "fileModifiedAt" in body
            return httpx.Response(201, json={"id": "asset-uuid-1", "status": "created"})
        if request.method == "GET" and request.url.path == "/api/albums":
            return httpx.Response(200, json=albums)
        if request.method == "POST" and request.url.path == "/api/albums":
            name = json.loads(request.content.decode())["albumName"]
            alb = {"id": "album-uuid-1", "albumName": name}
            albums.append(alb)
            return httpx.Response(201, json=alb)
        if request.method == "PUT" and request.url.path == "/api/albums/album-uuid-1/assets":
            ids = json.loads(request.content.decode())["ids"]
            assert ids == ["asset-uuid-1"]
            return httpx.Response(200, json=[{"id": "asset-uuid-1", "success": True}])
        return httpx.Response(404)

    transport = httpx.MockTransport(handler)
    http = httpx.Client(transport=transport)
    client = ImmichClient("http://immich.local:2283", "secret-key", client=http)

    img = tmp_path / "shot.jpg"
    img.write_bytes(b"\xff\xd8\xff\xe0hello-immich")
    res = client.upload_asset(
        img,
        tracking_id="cap-1",
        file_created_at="2026-12-31T10:00:00Z",
        date_unknown_album="Date unknown",
    )
    assert res.asset_id == "asset-uuid-1"
    assert res.duplicate is False
    assert res.album_added is True


def test_immich_duplicate_is_treated_as_success(tmp_path: Path):
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/assets/bulk-upload-check":
            payload = json.loads(request.content.decode())
            cid = payload["assets"][0]["id"]
            return httpx.Response(
                200,
                json={"results": [{"id": cid, "action": "reject", "assetId": "existing-123"}]},
            )
        raise AssertionError(f"Should not re-upload duplicate; hit {request.url.path}")

    client = ImmichClient(
        "http://immich.local:2283",
        "secret-key",
        client=httpx.Client(transport=httpx.MockTransport(handler)),
    )
    img = tmp_path / "dup.jpg"
    img.write_bytes(b"\xff\xd8\xff\xe0already-there")
    res = client.upload_asset(
        img,
        tracking_id="cap-dup",
        file_created_at="2026-12-31T10:00:00Z",
    )
    assert res.asset_id == "existing-123"
    assert res.duplicate is True
