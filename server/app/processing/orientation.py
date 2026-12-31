from __future__ import annotations

from dataclasses import dataclass
from typing import Optional

import cv2
import numpy as np


@dataclass(frozen=True)
class OrientationResult:
    rotation_deg: int  # 0, 90, 180, 270 (clockwise degrees applied to upright image)
    confidence: float
    method: str  # "auto_face" | "auto_sky" | "none" | "manual"


def rotate_image_cw(bgr: np.ndarray, degrees: int) -> np.ndarray:
    """Rotate image clockwise by 0, 90, 180, or 270 degrees."""
    deg = degrees % 360
    if deg == 0:
        return bgr
    if deg == 90:
        return cv2.rotate(bgr, cv2.ROTATE_90_CLOCKWISE)
    if deg == 180:
        return cv2.rotate(bgr, cv2.ROTATE_180)
    if deg == 270:
        return cv2.rotate(bgr, cv2.ROTATE_90_COUNTERCLOCKWISE)
    raise ValueError(f"Unsupported rotation angle: {degrees}")


def _load_face_cascade() -> Optional[cv2.CascadeClassifier]:
    try:
        path = cv2.data.haarcascades + "haarcascade_frontalface_default.xml"
        clf = cv2.CascadeClassifier(path)
        return None if clf.empty() else clf
    except Exception:
        return None


_FACE_CASCADE: Optional[cv2.CascadeClassifier] = _load_face_cascade()


def _face_score(gray: np.ndarray) -> float:
    """Count upright frontal faces using OpenCV's bundled Haar cascade."""
    if _FACE_CASCADE is None:
        return 0.0
    h, w = gray.shape[:2]
    min_size = max(24, min(h, w) // 14)
    faces = _FACE_CASCADE.detectMultiScale(
        gray,
        scaleFactor=1.15,
        minNeighbors=6,
        minSize=(min_size, min_size),
    )
    if len(faces) == 0:
        return 0.0
    # Weight by count and normalized face area so larger clear faces beat tiny noise.
    total_area = sum(float(fw * fh) for _, _, fw, fh in faces)
    return float(len(faces) + min(1.5, total_area / max(1.0, float(h * w)) * 10.0))


def _sky_up_bias(bgr: np.ndarray) -> float:
    """Return positive score when top looks brighter/bluer (sky) than bottom."""
    h = bgr.shape[0]
    band = max(4, h // 5)
    top = bgr[:band].astype(np.float32)
    bot = bgr[h - band :].astype(np.float32)

    top_luma = float((0.114 * top[:, :, 0] + 0.587 * top[:, :, 1] + 0.299 * top[:, :, 2]).mean())
    bot_luma = float((0.114 * bot[:, :, 0] + 0.587 * bot[:, :, 1] + 0.299 * bot[:, :, 2]).mean())

    # Blue dominance relative to red helps distinguish sky from sunlit floor/snow.
    top_blue_dom = float((top[:, :, 0] - top[:, :, 2]).mean())
    bot_blue_dom = float((bot[:, :, 0] - bot[:, :, 2]).mean())

    return (top_luma - bot_luma) * 0.7 + (top_blue_dom - bot_blue_dom) * 1.1


def detect_orientation(bgr: np.ndarray) -> OrientationResult:
    """Detect whether a cropped print is sideways (90/270) or upside down (180).

    Uses zero external model downloads:
    1. OpenCV bundled frontal face cascade across all 4 right-angle rotations.
    2. Conservative sky-up luminance/blue-dominance check ONLY for 0 vs 180
       when no faces are found (never flips landscape photos sideways blindly).
    """
    h, w = bgr.shape[:2]
    max_dim = 640
    scale = min(1.0, max_dim / max(h, w))
    small = (
        cv2.resize(bgr, (max(1, int(w * scale)), max(1, int(h * scale))), interpolation=cv2.INTER_AREA)
        if scale < 1.0
        else bgr
    )

    # 1. Face orientation voting across 0, 90, 180, 270 clockwise.
    if _FACE_CASCADE is not None:
        scores: dict[int, float] = {}
        for deg in (0, 90, 180, 270):
            rot = rotate_image_cw(small, deg)
            gray = cv2.cvtColor(rot, cv2.COLOR_BGR2GRAY)
            scores[deg] = _face_score(gray)

        ranked = sorted(scores.items(), key=lambda kv: kv[1], reverse=True)
        best_deg, best_score = ranked[0]
        second_score = ranked[1][1]
        if best_score >= 1.0 and (best_score - second_score) >= 0.75:
            conf = float(min(0.99, 0.55 + (best_score - second_score) * 0.25))
            return OrientationResult(rotation_deg=best_deg, confidence=conf, method="auto_face")

    # 2. Conservative 180-degree check using clear sky-at-bottom signal only.
    bias = _sky_up_bias(small)
    if bias < -55.0:
        conf = float(min(0.75, 0.45 + abs(bias + 55.0) / 140.0))
        return OrientationResult(rotation_deg=180, confidence=conf, method="auto_sky")

    return OrientationResult(rotation_deg=0, confidence=0.0, method="none")
