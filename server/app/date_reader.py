from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Optional, Protocol


@dataclass(frozen=True)
class DateReadingResult:
    found: bool = False
    date: Optional[str] = None  # EXIF format YYYY:MM:DD HH:MM:SS when confirmed
    precision: Optional[str] = None  # "day" | "month" | "year"
    raw_text: Optional[str] = None
    confidence: float = 0.0
    needs_review: bool = False


class DateReader(Protocol):
    def read_date(self, image_path: Path) -> DateReadingResult: ...


class NoOpDateReader:
    """v1 stub — date reading is intentionally disabled per user request."""

    def read_date(self, image_path: Path) -> DateReadingResult:
        return DateReadingResult(found=False)
