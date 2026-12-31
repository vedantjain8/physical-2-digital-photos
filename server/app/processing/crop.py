from __future__ import annotations

from dataclasses import dataclass
from typing import Optional

import cv2
import numpy as np


@dataclass
class CropResult:
    image: np.ndarray
    confidence: float
    quad_found: bool
    white_border_trimmed: bool
    needs_review: bool
    review_reason: Optional[str] = None
    sharpness: float = 0.0
    quad_points: Optional[list[tuple[float, float]]] = None


def order_quad(pts: np.ndarray) -> np.ndarray:
    """Return 4 corner points ordered [top-left, top-right, bottom-right, bottom-left]."""
    pts = pts.reshape(4, 2).astype(np.float32)
    s = pts.sum(axis=1)
    diff = np.diff(pts, axis=1).reshape(-1)
    tl = pts[np.argmin(s)]
    br = pts[np.argmax(s)]
    tr = pts[np.argmin(diff)]
    bl = pts[np.argmax(diff)]
    return np.array([tl, tr, br, bl], dtype=np.float32)


def _quad_rectangularity_score(quad: np.ndarray) -> float:
    """Score how close a 4-corner polygon is to a true rectangle (0..1)."""
    tl, tr, br, bl = quad
    sides = [
        np.linalg.norm(tr - tl),
        np.linalg.norm(br - tr),
        np.linalg.norm(bl - br),
        np.linalg.norm(tl - bl),
    ]
    if min(sides) < 10:
        return 0.0
    top_bot_ratio = min(sides[0], sides[2]) / max(sides[0], sides[2])
    left_right_ratio = min(sides[1], sides[3]) / max(sides[1], sides[3])

    # Interior angles close to 90 degrees
    cos_penalties = []
    for i in range(4):
        p_prev = quad[(i - 1) % 4]
        p_curr = quad[i]
        p_next = quad[(i + 1) % 4]
        v1 = p_prev - p_curr
        v2 = p_next - p_curr
        denom = np.linalg.norm(v1) * np.linalg.norm(v2)
        if denom < 1e-6:
            return 0.0
        cos_theta = abs(float(np.dot(v1, v2) / denom))
        cos_penalties.append(max(0.0, 1.0 - cos_theta * 2.0))

    angle_score = float(np.mean(cos_penalties))
    return float(0.45 * top_bot_ratio + 0.25 * left_right_ratio + 0.30 * angle_score)


def _extract_candidates(
    binary: np.ndarray,
    frame_area: float,
    scale_inv: float,
    source_weight: float,
) -> list[tuple[np.ndarray, float]]:
    contours, _ = cv2.findContours(binary, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    candidates: list[tuple[np.ndarray, float]] = []

    for cnt in contours:
        area = cv2.contourArea(cnt)
        frac = area / frame_area
        if frac < 0.05 or frac > 0.96:
            continue

        peri = cv2.arcLength(cnt, True)
        for eps in (0.015, 0.02, 0.03, 0.045):
            approx = cv2.approxPolyDP(cnt, eps * peri, True)
            if len(approx) == 4 and cv2.isContourConvex(approx):
                quad_small = order_quad(approx)
                rect_score = _quad_rectangularity_score(quad_small)
                # Prefer larger quads that are clean rectangles and not kissing all 4 edges.
                area_score = min(1.0, frac / 0.45)
                conf = float(min(1.0, source_weight * (0.65 * rect_score + 0.35 * area_score)))
                candidates.append((quad_small * scale_inv, conf))
                break

        # Fallback: minimum-area bounding rect when rounded/shadowed corners prevented 4-poly.
        if not candidates or cv2.arcLength(cnt, True) > 0:
            rect = cv2.minAreaRect(cnt)
            rw, rh = rect[1]
            if rw > 20 and rh > 20:
                box_area = rw * rh
                fill_ratio = area / max(box_area, 1.0)
                if fill_ratio >= 0.88:
                    box = order_quad(cv2.boxPoints(rect))
                    rect_score = _quad_rectangularity_score(box)
                    area_score = min(1.0, (box_area / frame_area) / 0.45)
                    conf = float(
                        min(0.95, source_weight * 0.90 * (0.45 * fill_ratio + 0.35 * rect_score + 0.20 * area_score))
                    )
                    candidates.append((box * scale_inv, conf))

    return candidates


def find_print_quad(
    bgr: np.ndarray,
    empty_mat_bgr: Optional[np.ndarray] = None,
) -> tuple[Optional[np.ndarray], float]:
    """Detect an off-center rectangular print quad anywhere in the frame."""
    h, w = bgr.shape[:2]
    max_dim = 1000
    scale = min(1.0, max_dim / max(h, w))
    small = cv2.resize(bgr, (int(w * scale), int(h * scale)), interpolation=cv2.INTER_AREA) if scale < 1.0 else bgr
    sh, sw = small.shape[:2]
    frame_area = float(sh * sw)
    scale_inv = 1.0 / scale

    candidates: list[tuple[np.ndarray, float]] = []

    # Path 1: empty-mat LAB background subtraction (handles borderless & low-contrast edges).
    if empty_mat_bgr is not None:
        ref_small = cv2.resize(empty_mat_bgr, (sw, sh), interpolation=cv2.INTER_AREA)
        lab_cur = cv2.GaussianBlur(cv2.cvtColor(small, cv2.COLOR_BGR2LAB), (5, 5), 0)
        lab_ref = cv2.GaussianBlur(cv2.cvtColor(ref_small, cv2.COLOR_BGR2LAB), (5, 5), 0)
        diff = cv2.absdiff(lab_cur, lab_ref)
        l_d, a_d, b_d = cv2.split(diff)
        # Slightly boost chroma difference to help separate white borders on light mats.
        combined = cv2.addWeighted(l_d, 0.7, cv2.addWeighted(a_d, 1.3, b_d, 1.3, 0), 0.7, 0)
        _, mask = cv2.threshold(combined, 12, 255, cv2.THRESH_BINARY)
        kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (9, 9))
        mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kernel)
        mask = cv2.morphologyEx(mask, cv2.MORPH_OPEN, kernel)
        candidates.extend(_extract_candidates(mask, frame_area, scale_inv, source_weight=1.0))

    # Path 2: Canny edge contours (works even without empty mat or with bright paper).
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
    blurred = cv2.GaussianBlur(gray, (5, 5), 0)
    edges = cv2.Canny(blurred, 35, 115)
    k = cv2.getStructuringElement(cv2.MORPH_RECT, (5, 5))
    edges = cv2.morphologyEx(cv2.dilate(edges, k, iterations=1), cv2.MORPH_CLOSE, k)
    candidates.extend(_extract_candidates(edges, frame_area, scale_inv, source_weight=0.92))

    # Path 3: Adaptive threshold fallback for crisp print edges under uneven lighting.
    adap = cv2.adaptiveThreshold(
        blurred, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY_INV, 25, 6
    )
    adap = cv2.morphologyEx(adap, cv2.MORPH_CLOSE, k)
    candidates.extend(_extract_candidates(adap, frame_area, scale_inv, source_weight=0.80))

    if not candidates:
        return None, 0.0

    best_quad, best_conf = max(candidates, key=lambda item: item[1])
    return best_quad, best_conf


def warp_perspective(bgr: np.ndarray, quad: np.ndarray) -> np.ndarray:
    tl, tr, br, bl = order_quad(quad)
    width_top = np.linalg.norm(tr - tl)
    width_bot = np.linalg.norm(br - bl)
    height_left = np.linalg.norm(bl - tl)
    height_right = np.linalg.norm(br - tr)

    max_w = max(1, int(round(max(width_top, width_bot))))
    max_h = max(1, int(round(max(height_left, height_right))))

    dst = np.array(
        [[0, 0], [max_w - 1, 0], [max_w - 1, max_h - 1], [0, max_h - 1]],
        dtype=np.float32,
    )
    matrix = cv2.getPerspectiveTransform(np.array([tl, tr, br, bl], dtype=np.float32), dst)
    return cv2.warpPerspective(bgr, matrix, (max_w, max_h), flags=cv2.INTER_CUBIC)


def _edge_border_thickness(strip_bgr: np.ndarray, max_px: int) -> tuple[int, bool]:
    """Measure how many leading rows are a uniform near-white border.

    Allows skipping a tiny dark matte sliver (up to a few pixels) produced by
    morphological contour expansion / perspective warp interpolation before the
    white print border begins. Conservative by design: stops at real image content.
    Returns (thickness_px, is_ambiguous).
    """
    if max_px <= 0 or strip_bgr.shape[0] < 4:
        return 0, False

    max_sliver = min(8, max(3, strip_bgr.shape[0] // 80))
    scan_limit = min(strip_bgr.shape[0], max_px + max_sliver)
    rows = strip_bgr[:scan_limit]
    f = rows.astype(np.float32)
    b, g, r = f[:, :, 0], f[:, :, 1], f[:, :, 2]
    luma = 0.114 * b + 0.587 * g + 0.299 * r
    chroma = np.max(f, axis=2) - np.min(f, axis=2)

    is_white_pixel = (luma >= 215.0) & (chroma <= 26.0)
    white_frac = is_white_pixel.mean(axis=1)
    row_std = luma.std(axis=1)
    row_is_white = (white_frac >= 0.90) & (row_std <= 18.0)

    # Find first white border row within the tiny leading matte-sliver allowance.
    start = None
    for i in range(min(max_sliver, scan_limit)):
        if row_is_white[i]:
            start = i
            break
    if start is None:
        return 0, False

    white_run = 0
    for i in range(start, min(scan_limit, start + max_px)):
        if row_is_white[i]:
            white_run += 1
        else:
            break

    if white_run < 3:
        return 0, False

    ambiguous = white_run >= max_px and max_px > 6
    return start + white_run, ambiguous


def trim_white_border(
    bgr: np.ndarray,
    *,
    max_fraction: float = 0.10,
) -> tuple[np.ndarray, bool, bool]:
    """Trim uniform near-white print borders on all 4 edges.

    Returns (result_image, trimmed_any, ambiguous).
    """
    h, w = bgr.shape[:2]
    if h < 40 or w < 40 or max_fraction <= 0.0:
        return bgr, False, False

    max_y = int(h * max_fraction)
    max_x = int(w * max_fraction)

    # Ignore extreme corners (5% each side) when checking border uniformity.
    pad_x = max(1, int(w * 0.05))
    pad_y = max(1, int(h * 0.05))

    top, amb_t = _edge_border_thickness(bgr[:, pad_x : w - pad_x], max_y)
    bot, amb_b = _edge_border_thickness(bgr[::-1, pad_x : w - pad_x], max_y)
    left, amb_l = _edge_border_thickness(np.transpose(bgr[pad_y : h - pad_y, :], (1, 0, 2)), max_x)
    right, amb_r = _edge_border_thickness(np.transpose(bgr[pad_y : h - pad_y, ::-1], (1, 0, 2)), max_x)

    ambiguous = amb_t or amb_b or amb_l or amb_r
    trimmed = any(v > 0 for v in (top, bot, left, right))
    if not trimmed:
        return bgr, False, False

    # Guard against wildly asymmetric trims suggesting a bright sky rather than a real print border.
    # A real border can be slightly thicker on one side (e.g. Polaroid), so only reject extreme single-side trims.
    non_zero = [v for v in (top, bot, left, right) if v > 0]
    if len(non_zero) == 1 and non_zero[0] > min(h, w) * 0.04:
        return bgr, False, True

    if ambiguous:
        # Don't destructively slice off real image content; keep image and mark for review.
        return bgr, False, True

    # Safety add 1px inward only when clearly white so no matte sliver remains.
    y0 = min(top, h // 4)
    y1 = max(y0 + 10, h - bot)
    x0 = min(left, w // 4)
    x1 = max(x0 + 10, w - right)
    return bgr[y0:y1, x0:x1], True, False


def measure_sharpness(bgr: np.ndarray) -> float:
    gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
    return float(cv2.Laplacian(gray, cv2.CV_64F).var())


def crop_and_straighten(
    bgr: np.ndarray,
    *,
    empty_mat_bgr: Optional[np.ndarray] = None,
    keep_white_border: bool = False,
    min_confidence: float = 0.55,
    max_white_border_fraction: float = 0.10,
    manual_quad_normalized: Optional[list[list[float]]] = None,
) -> CropResult:
    """Full crop stage: detect (or apply manual) quad -> perspective warp -> optional white-border trim."""
    h, w = bgr.shape[:2]
    if manual_quad_normalized is not None and len(manual_quad_normalized) == 4:
        pts = np.array(
            [[float(p[0]) * w, float(p[1]) * h] for p in manual_quad_normalized],
            dtype=np.float32,
        )
        quad = order_quad(pts)
        conf = 1.0
    else:
        quad, conf = find_print_quad(bgr, empty_mat_bgr=empty_mat_bgr)

    sharp = measure_sharpness(bgr)

    if quad is None or conf < min_confidence:
        reason = "no_quad_detected" if quad is None else f"low_crop_confidence:{conf:.2f}"
        return CropResult(
            image=bgr,
            confidence=conf,
            quad_found=quad is not None,
            white_border_trimmed=False,
            needs_review=True,
            review_reason=reason,
            sharpness=sharp,
            quad_points=[(float(x), float(y)) for x, y in quad] if quad is not None else None,
        )

    warped = warp_perspective(bgr, quad)
    trimmed = False
    ambiguous_border = False
    if not keep_white_border and manual_quad_normalized is None:
        warped, trimmed, ambiguous_border = trim_white_border(
            warped, max_fraction=max_white_border_fraction
        )

    return CropResult(
        image=warped,
        confidence=conf,
        quad_found=True,
        white_border_trimmed=trimmed,
        needs_review=ambiguous_border,
        review_reason="ambiguous_white_border" if ambiguous_border else None,
        sharpness=measure_sharpness(warped),
        quad_points=[(float(x), float(y)) for x, y in quad],
    )
