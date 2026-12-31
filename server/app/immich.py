from __future__ import annotations

import hashlib
import logging
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

import httpx

from app.net_guard import assert_owned_url

logger = logging.getLogger(__name__)


def sha1_hex(file_path: Path) -> str:
    h = hashlib.sha1()
    with open(file_path, "rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


@dataclass
class ImmichUploadResult:
    asset_id: str
    duplicate: bool
    album_added: bool = False


class ImmichClient:
    """Immich 4.0.0 REST API client.

    Follows strict OpenAPI 3.1 contracts:
    - Uses x-api-key header.
    - Does NOT send removed v3/v4 fields (deviceId / deviceAssetId).
    - Pre-checks duplicates via POST /api/assets/bulk-upload-check (SHA-1).
    - Uploads via POST /api/assets (treats 200 duplicate & 201 created as success).
    - Adds undated assets to a deduplicated album via GET/POST /api/albums + PUT /api/albums/{id}/assets.
    """

    def __init__(
        self,
        base_url: str,
        api_key: str,
        *,
        timeout_seconds: float = 60.0,
        strict_local_only: bool = True,
        client: Optional[httpx.Client] = None,
    ) -> None:
        if strict_local_only:
            assert_owned_url(base_url, label="IMMICH_URL", resolve_dns=False)
        self.base_url = base_url.rstrip("/")
        if self.base_url.endswith("/api"):
            self.api_base = self.base_url
        else:
            self.api_base = f"{self.base_url}/api"
        self.api_key = api_key
        # Disable system HTTP proxy env inheritance and external redirects.
        self._client = client or httpx.Client(
            timeout=timeout_seconds,
            trust_env=False,
            follow_redirects=False,
        )
        self._owns_client = client is None
        self._album_id_cache: dict[str, str] = {}
        self._album_lock = threading.Lock()

    @property
    def _headers(self) -> dict[str, str]:
        return {"x-api-key": self.api_key, "Accept": "application/json"}

    def close(self) -> None:
        if self._owns_client:
            self._client.close()

    def check_duplicate(self, tracking_id: str, checksum_sha1: str) -> Optional[str]:
        """Return existing asset ID if Immich reports a SHA-1 duplicate, else None."""
        resp = self._client.post(
            f"{self.api_base}/assets/bulk-upload-check",
            headers=self._headers,
            json={"assets": [{"id": tracking_id, "checksum": checksum_sha1}]},
        )
        resp.raise_for_status()
        results = resp.json().get("results", [])
        for item in results:
            if item.get("id") == tracking_id and item.get("action") == "reject":
                return item.get("assetId")
        return None

    def ensure_album(self, album_name: str) -> str:
        with self._album_lock:
            cached = self._album_id_cache.get(album_name)
            if cached:
                return cached

            resp = self._client.get(f"{self.api_base}/albums", headers=self._headers)
            resp.raise_for_status()
            for album in resp.json():
                if album.get("albumName") == album_name and album.get("id"):
                    album_id = str(album["id"])
                    self._album_id_cache[album_name] = album_id
                    return album_id

            create_resp = self._client.post(
                f"{self.api_base}/albums",
                headers=self._headers,
                json={"albumName": album_name},
            )
            create_resp.raise_for_status()
            album_id = str(create_resp.json()["id"])
            self._album_id_cache[album_name] = album_id
            return album_id

    def add_asset_to_album(self, album_name: str, asset_id: str) -> bool:
        if not album_name.strip():
            return False
        album_id = self.ensure_album(album_name)
        # Deduplicated list prevents Immich album unique-constraint 500 errors.
        resp = self._client.put(
            f"{self.api_base}/albums/{album_id}/assets",
            headers=self._headers,
            json={"ids": [asset_id]},
        )
        resp.raise_for_status()
        return True

    def upload_asset(
        self,
        file_path: Path,
        *,
        tracking_id: str,
        file_created_at: str,
        file_modified_at: Optional[str] = None,
        date_unknown_album: Optional[str] = None,
        upload_filename: Optional[str] = None,
    ) -> ImmichUploadResult:
        checksum = sha1_hex(file_path)
        existing_id = self.check_duplicate(tracking_id, checksum)
        if existing_id:
            album_added = False
            if date_unknown_album:
                album_added = self.add_asset_to_album(date_unknown_album, existing_id)
            return ImmichUploadResult(asset_id=existing_id, duplicate=True, album_added=album_added)

        modified_at = file_modified_at or file_created_at
        fname = upload_filename or file_path.name
        with open(file_path, "rb") as fh:
            resp = self._client.post(
                f"{self.api_base}/assets",
                headers=self._headers,
                files={"assetData": (fname, fh, "image/jpeg")},
                data={
                    "fileCreatedAt": file_created_at,
                    "fileModifiedAt": modified_at,
                    "filename": fname,
                },
            )

        if resp.status_code not in (200, 201):
            resp.raise_for_status()

        body = resp.json()
        asset_id = str(body["id"])
        is_duplicate = resp.status_code == 200 or body.get("status") == "duplicate"
        album_added = False
        if date_unknown_album:
            album_added = self.add_asset_to_album(date_unknown_album, asset_id)

        return ImmichUploadResult(asset_id=asset_id, duplicate=is_duplicate, album_added=album_added)
