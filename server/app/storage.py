from __future__ import annotations

import os
import uuid
import hashlib
from pathlib import Path
from typing import BinaryIO

from app.config import Settings

CHUNK_SIZE = 1024 * 1024  # 1 MiB


class UploadTooLargeError(Exception):
    pass


class Sha256MismatchError(Exception):
    def __init__(self, expected: str, actual: str) -> None:
        super().__init__(f"SHA-256 mismatch: expected {expected}, got {actual}")
        self.expected = expected
        self.actual = actual


class InvalidImageError(Exception):
    pass


JPEG_SOI_MAGIC = b"\xff\xd8\xff"


def resolve_safe_data_path(settings: Settings, candidate: str | Path) -> Path:
    """Ensure a stored DB path resolves strictly inside settings.data_dir."""
    root = settings.data_dir.resolve()
    resolved = Path(candidate).resolve()
    if not resolved.is_relative_to(root):
        raise ValueError(f"Path escapes data_dir: {candidate}")
    return resolved


def ensure_directories(settings: Settings) -> None:
    for directory in (settings.data_dir, settings.raw_dir, settings.processed_dir, settings.temp_dir):
        directory.mkdir(parents=True, exist_ok=True)


def fsync_directory(directory: Path) -> None:
    """Flush directory entry metadata to disk when supported by OS."""
    try:
        fd = os.open(str(directory), os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
    except OSError:
        # Windows / some virtual filesystems do not support fsync on directories.
        pass


def raw_file_path(settings: Settings, media_id: str, capture_id: str) -> Path:
    return settings.raw_dir / media_id / f"{capture_id}.jpg"


def processed_file_path(settings: Settings, media_id: str, capture_id: str) -> Path:
    return settings.processed_dir / media_id / f"{capture_id}.jpg"


def store_raw_capture(
    settings: Settings,
    source_stream: BinaryIO,
    *,
    media_id: str,
    capture_id: str,
    expected_sha256: str,
) -> tuple[Path, int, str]:
    """Stream upload to data/temp/, verify SHA-256, fsync, and atomically move to raw/.

    Never leaves partial files in data/upload/raw/.
    """
    ensure_directories(settings)
    temp_path = settings.temp_dir / f".upload-{capture_id}-{uuid.uuid4().hex}.tmp"
    dest_path = raw_file_path(settings, media_id, capture_id)
    dest_path.parent.mkdir(parents=True, exist_ok=True)

    hasher = hashlib.sha256()
    total_bytes = 0
    header_buf = bytearray()

    try:
        with open(temp_path, "wb") as out:
            while True:
                chunk = source_stream.read(CHUNK_SIZE)
                if not chunk:
                    break
                if len(header_buf) < len(JPEG_SOI_MAGIC):
                    need = len(JPEG_SOI_MAGIC) - len(header_buf)
                    header_buf.extend(chunk[:need])
                    if len(header_buf) == len(JPEG_SOI_MAGIC) and bytes(header_buf) != JPEG_SOI_MAGIC:
                        raise InvalidImageError("Uploaded file is not a valid JPEG (missing SOI magic bytes)")
                total_bytes += len(chunk)
                if total_bytes > settings.max_upload_bytes:
                    raise UploadTooLargeError(
                        f"Upload exceeds limit of {settings.max_upload_mb} MB"
                    )
                hasher.update(chunk)
                out.write(chunk)
            out.flush()
            os.fsync(out.fileno())

        if bytes(header_buf) != JPEG_SOI_MAGIC:
            raise InvalidImageError("Uploaded file is too short or not a valid JPEG")

        actual_sha = hasher.hexdigest().lower()
        expected_sha = expected_sha256.lower()
        if actual_sha != expected_sha:
            raise Sha256MismatchError(expected=expected_sha, actual=actual_sha)

        os.replace(temp_path, dest_path)
        fsync_directory(dest_path.parent)
        return dest_path, total_bytes, actual_sha
    except Exception:
        temp_path.unlink(missing_ok=True)
        raise


def atomic_write_bytes(dest_path: Path, temp_dir: Path, data: bytes) -> None:
    """Write bytes atomically via temp_dir + fsync + os.replace."""
    temp_dir.mkdir(parents=True, exist_ok=True)
    dest_path.parent.mkdir(parents=True, exist_ok=True)
    temp_path = temp_dir / f".tmp-{uuid.uuid4().hex}{dest_path.suffix}"
    try:
        with open(temp_path, "wb") as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        os.replace(temp_path, dest_path)
        fsync_directory(dest_path.parent)
    except Exception:
        temp_path.unlink(missing_ok=True)
        raise
