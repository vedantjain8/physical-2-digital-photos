from __future__ import annotations

from typing import Optional

import cv2
import numpy as np


def apply_calibration(
    bgr: np.ndarray,
    *,
    white_sheet_bgr: Optional[np.ndarray] = None,
    grey_card_bgr: Optional[np.ndarray] = None,
) -> np.ndarray:
    """Faithful lighting & colour correction from calibration shots.

    Strict fidelity policy:
    - No auto-enhance, no saturation boost, no contrast stretch, no sharpening.
    - Uses white_sheet for smooth flat-field illumination correction.
    - Uses grey_card (preferred) or center of white_sheet (fallback) for neutral white balance.
    """
    out = bgr.astype(np.float32)

    if white_sheet_bgr is not None:
        ws = cv2.resize(white_sheet_bgr, (bgr.shape[1], bgr.shape[0]), interpolation=cv2.INTER_AREA)
        # Convert to luminance illumination field with a very wide blur so paper grain vanishes.
        ws_gray = cv2.cvtColor(ws, cv2.COLOR_BGR2GRAY).astype(np.float32)
        sigma = max(15.0, min(ws_gray.shape) / 18.0)
        illum = cv2.GaussianBlur(ws_gray, (0, 0), sigmaX=sigma, sigmaY=sigma)
        # Normalize against 90th percentile so we flatten falloff without blowing out highlights.
        ref_level = float(np.percentile(illum, 90))
        if ref_level > 20.0:
            gain_map = ref_level / np.clip(illum, ref_level * 0.45, 255.0)
            gain_map = np.clip(gain_map, 0.75, 1.45)[:, :, np.newaxis]
            out *= gain_map

    wb_ref = grey_card_bgr if grey_card_bgr is not None else white_sheet_bgr
    if wb_ref is not None:
        h, w = wb_ref.shape[:2]
        # Sample central 30% region to avoid edges/shadows.
        y0, y1 = int(h * 0.35), int(h * 0.65)
        x0, x1 = int(w * 0.35), int(w * 0.65)
        patch = wb_ref[y0:y1, x0:x1].astype(np.float32)
        mean_bgr = patch.mean(axis=(0, 1))
        # Avoid wild gains if reference patch is clipped white or pitch black.
        if float(mean_bgr.min()) > 15.0 and float(mean_bgr.max()) < 252.0:
            target = float(mean_bgr.mean())
            gains = np.clip(target / mean_bgr, 0.75, 1.35)
            out *= gains.reshape(1, 1, 3)

    return np.clip(out, 0, 255).astype(np.uint8)
