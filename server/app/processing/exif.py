from __future__ import annotations

import logging
import re
import shutil
import subprocess
from pathlib import Path
from typing import Optional

logger = logging.getLogger(__name__)
_EXIF_DATE_RE = re.compile(r"^\d{4}:\d{2}:\d{2} \d{2}:\d{2}:\d{2}$")
_CONTROL_CHARS_RE = re.compile(r"[\x00-\x1f\x7f]+")


def _clean_tag_value(value: str, max_len: int = 128) -> str:
    return _CONTROL_CHARS_RE.sub(" ", value).strip()[:max_len]


def exiftool_available() -> bool:
    return shutil.which("exiftool") is not None


def write_exif_metadata(
    image_path: Path,
    *,
    date_time_original: Optional[str] = None,
    media_id: Optional[str] = None,
    capture_id: Optional[str] = None,
    scan_number: Optional[int] = None,
    device_name: Optional[str] = None,
    needs_review: bool = False,
) -> bool:
    """Tag sRGB metadata, chronological scan number, and DateTimeOriginal ONLY when confirmed.

    Sanitizes all tag values and terminates options with `--` before the file path.
    Leaves DateTimeOriginal unset when date_time_original is None.
    Operates ONLY on processed files (never called on raw captures).
    """
    if not exiftool_available():
        logger.warning("exiftool not found on PATH; skipping EXIF metadata pass for %s", image_path)
        return False

    cmd = [
        "exiftool",
        "-overwrite_original",
        "-q",
        "-ColorSpace=sRGB",
        "-Orientation=Horizontal (normal)",
        "-XMP:CreatorTool=photo-digitizer",
    ]

    if date_time_original and _EXIF_DATE_RE.match(date_time_original.strip()):
        cmd.append(f"-DateTimeOriginal={date_time_original.strip()}")
    if scan_number is not None:
        label = f"Scan #{int(scan_number):04d}"
        clean_dev = _clean_tag_value(device_name, 64) if device_name else ""
        desc = f"{label} (device: {clean_dev})" if clean_dev else label
        cmd.append(f"-XMP:Title={label}")
        cmd.append(f"-XMP:Description={desc}")
        cmd.append(f"-XMP:Identifier={int(scan_number):04d}")
    if media_id:
        cmd.append(f"-XMP:DocumentID={_clean_tag_value(media_id, 64)}")
    if capture_id:
        cmd.append(f"-XMP:InstanceID={_clean_tag_value(capture_id, 64)}")
    if needs_review:
        cmd.append("-XMP:Label=needs_review")

    cmd.extend(["--", str(image_path)])

    try:
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=20, check=False)
        if res.returncode != 0:
            logger.warning("exiftool exited %d for %s: %s", res.returncode, image_path, res.stderr.strip())
            return False
        return True
    except (OSError, subprocess.TimeoutExpired) as exc:
        logger.warning("exiftool failed for %s: %s", image_path, exc)
        return False
