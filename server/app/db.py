from __future__ import annotations

import sqlite3
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Optional


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def format_scan_label(scan_number: Optional[int]) -> Optional[str]:
    if scan_number is None:
        return None
    return f"#{int(scan_number):04d}"


SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS captures (
    capture_id TEXT PRIMARY KEY,
    media_id TEXT NOT NULL,
    scan_number INTEGER,
    session_id TEXT NOT NULL DEFAULT 'default',
    device_id TEXT NOT NULL DEFAULT 'default',
    device_name TEXT NOT NULL DEFAULT 'Unknown device',
    type TEXT NOT NULL CHECK(type IN ('photo', 'calibration')),
    calibration_kind TEXT CHECK(calibration_kind IN ('empty_mat', 'white_sheet', 'grey_card') OR calibration_kind IS NULL),
    captured_at TEXT NOT NULL,
    received_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    raw_path TEXT NOT NULL,
    processed_path TEXT,
    processed_sha1 TEXT,
    is_retake INTEGER NOT NULL DEFAULT 0,
    duplicate_warning INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL,
    needs_review INTEGER NOT NULL DEFAULT 0,
    review_reason TEXT,
    crop_confidence REAL,
    white_border_trimmed INTEGER NOT NULL DEFAULT 0,
    detected_quad_json TEXT,
    manual_quad_json TEXT,
    keep_white_border_override INTEGER,
    rotation_deg INTEGER NOT NULL DEFAULT 0,
    manual_rotation_deg INTEGER,
    orientation_method TEXT,
    orientation_confidence REAL,
    sharpness_score REAL,
    immich_asset_id TEXT,
    immich_album_added INTEGER NOT NULL DEFAULT 0,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_retry_at REAL NOT NULL DEFAULT 0,
    error TEXT
);

CREATE INDEX IF NOT EXISTS idx_captures_media_id ON captures(media_id);
CREATE INDEX IF NOT EXISTS idx_captures_scan_number ON captures(scan_number);
CREATE INDEX IF NOT EXISTS idx_captures_status ON captures(status);
CREATE INDEX IF NOT EXISTS idx_captures_device ON captures(device_id, received_at);
CREATE INDEX IF NOT EXISTS idx_captures_calibration ON captures(type, calibration_kind, session_id, device_id, received_at);

CREATE TABLE IF NOT EXISTS metadata (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS counters (
    name TEXT PRIMARY KEY,
    value INTEGER NOT NULL DEFAULT 0
);

INSERT OR IGNORE INTO counters(name, value) VALUES ('scan_number', 0);
"""

# Safe additive migrations for databases created before v0.2.
_MIGRATION_COLUMNS: list[tuple[str, str]] = [
    ("scan_number", "INTEGER"),
    ("device_id", "TEXT NOT NULL DEFAULT 'default'"),
    ("device_name", "TEXT NOT NULL DEFAULT 'Unknown device'"),
    ("detected_quad_json", "TEXT"),
    ("manual_quad_json", "TEXT"),
    ("keep_white_border_override", "INTEGER"),
    ("rotation_deg", "INTEGER NOT NULL DEFAULT 0"),
    ("manual_rotation_deg", "INTEGER"),
    ("orientation_method", "TEXT"),
    ("orientation_confidence", "REAL"),
]


class Database:
    """Thread-safe SQLite wrapper (WAL mode) safe for multi-phone concurrent ingestion & worker pools."""

    def __init__(self, db_path: Path) -> None:
        self.db_path = db_path
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(str(db_path), check_same_thread=False, timeout=30.0)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL;")
            self._conn.execute("PRAGMA synchronous=FULL;")
            self._conn.execute("PRAGMA foreign_keys=ON;")
            self._conn.execute("PRAGMA busy_timeout=30000;")
            self._conn.executescript(SCHEMA_SQL)
            self._migrate_columns()
            self._conn.commit()

    def _migrate_columns(self) -> None:
        existing = {
            row[1]
            for row in self._conn.execute("PRAGMA table_info(captures)").fetchall()
        }
        for col, ddl in _MIGRATION_COLUMNS:
            if col not in existing:
                self._conn.execute(f"ALTER TABLE captures ADD COLUMN {col} {ddl}")
        self._conn.execute("INSERT OR IGNORE INTO counters(name, value) VALUES ('scan_number', 0)")

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def get_capture(self, capture_id: str) -> Optional[dict[str, Any]]:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM captures WHERE capture_id = ?", (capture_id,)
            ).fetchone()
            return dict(row) if row else None

    def insert_capture_with_scan_number(self, record: dict[str, Any]) -> int | None:
        """Atomically assign chronological scan_number per unique media_id (photos only) and insert row.

        Retakes sharing an existing media_id reuse the same physical print's scan_number.
        Calibration captures receive scan_number = None.
        """
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                scan_number: Optional[int] = None
                if record.get("type") == "photo":
                    existing = self._conn.execute(
                        "SELECT scan_number FROM captures WHERE media_id = ? AND scan_number IS NOT NULL LIMIT 1",
                        (record["media_id"],),
                    ).fetchone()
                    if existing and existing[0] is not None:
                        scan_number = int(existing[0])
                    else:
                        self._conn.execute(
                            "UPDATE counters SET value = value + 1 WHERE name = 'scan_number'"
                        )
                        scan_number = int(
                            self._conn.execute(
                                "SELECT value FROM counters WHERE name = 'scan_number'"
                            ).fetchone()[0]
                        )
                record = dict(record)
                record["scan_number"] = scan_number

                columns = ", ".join(record.keys())
                placeholders = ", ".join("?" for _ in record)
                self._conn.execute(
                    f"INSERT INTO captures ({columns}) VALUES ({placeholders})",
                    tuple(record.values()),
                )
                self._conn.commit()
                return scan_number
            except Exception:
                self._conn.rollback()
                raise

    def insert_capture(self, record: dict[str, Any]) -> None:
        """Backward-compatible insert helper."""
        if "scan_number" not in record and record.get("type") == "photo":
            self.insert_capture_with_scan_number(record)
            return
        columns = ", ".join(record.keys())
        placeholders = ", ".join("?" for _ in record)
        with self._lock:
            self._conn.execute(
                f"INSERT INTO captures ({columns}) VALUES ({placeholders})",
                tuple(record.values()),
            )
            self._conn.commit()

    def update_capture(self, capture_id: str, **fields: Any) -> None:
        if not fields:
            return
        fields["updated_at"] = utc_now_iso()
        assignments = ", ".join(f"{k} = ?" for k in fields)
        values = list(fields.values()) + [capture_id]
        with self._lock:
            self._conn.execute(
                f"UPDATE captures SET {assignments} WHERE capture_id = ?",
                values,
            )
            self._conn.commit()

    def reset_in_flight_jobs(self) -> int:
        """Reset work interrupted by a server restart so nothing is lost."""
        with self._lock:
            cur1 = self._conn.execute(
                "UPDATE captures SET status = 'queued', updated_at = ? WHERE status = 'processing'",
                (utc_now_iso(),),
            )
            cur2 = self._conn.execute(
                "UPDATE captures SET status = 'processed', updated_at = ? WHERE status = 'uploading'",
                (utc_now_iso(),),
            )
            self._conn.commit()
            return (cur1.rowcount or 0) + (cur2.rowcount or 0)

    def claim_next_to_process(self, now_ts: float) -> Optional[dict[str, Any]]:
        """Atomically claim one queued photo so concurrent worker threads never double-process."""
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                row = self._conn.execute(
                    """
                    SELECT * FROM captures
                    WHERE type = 'photo'
                      AND status = 'queued'
                      AND next_retry_at <= ?
                    ORDER BY received_at ASC
                    LIMIT 1
                    """,
                    (now_ts,),
                ).fetchone()
                if not row:
                    self._conn.commit()
                    return None
                self._conn.execute(
                    "UPDATE captures SET status = 'processing', error = NULL, updated_at = ? WHERE capture_id = ?",
                    (utc_now_iso(), row["capture_id"]),
                )
                self._conn.commit()
                result = dict(row)
                result["status"] = "processing"
                return result
            except Exception:
                self._conn.rollback()
                raise

    def claim_next_to_upload(self, now_ts: float) -> Optional[dict[str, Any]]:
        """Atomically claim one processed/failed photo for Immich upload."""
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                row = self._conn.execute(
                    """
                    SELECT * FROM captures
                    WHERE type = 'photo'
                      AND status IN ('processed', 'failed')
                      AND processed_path IS NOT NULL
                      AND immich_asset_id IS NULL
                      AND next_retry_at <= ?
                    ORDER BY scan_number ASC, received_at ASC
                    LIMIT 1
                    """,
                    (now_ts,),
                ).fetchone()
                if not row:
                    self._conn.commit()
                    return None
                self._conn.execute(
                    "UPDATE captures SET status = 'uploading', error = NULL, updated_at = ? WHERE capture_id = ?",
                    (utc_now_iso(), row["capture_id"]),
                )
                self._conn.commit()
                result = dict(row)
                result["status"] = "uploading"
                return result
            except Exception:
                self._conn.rollback()
                raise

    def fetch_latest_calibration(
        self,
        kind: str,
        session_id: str = "default",
        device_id: Optional[str] = None,
    ) -> Optional[dict[str, Any]]:
        """Resolve calibration reference with strict multi-phone scoping:
        1) exact (session_id, device_id)
        2) same session_id
        3) latest global fallback
        """
        with self._lock:
            if device_id:
                row = self._conn.execute(
                    """
                    SELECT * FROM captures
                    WHERE type = 'calibration' AND calibration_kind = ? AND session_id = ? AND device_id = ?
                    ORDER BY received_at DESC
                    LIMIT 1
                    """,
                    (kind, session_id, device_id),
                ).fetchone()
                if row:
                    return dict(row)

            row = self._conn.execute(
                """
                SELECT * FROM captures
                WHERE type = 'calibration' AND calibration_kind = ? AND session_id = ?
                ORDER BY received_at DESC
                LIMIT 1
                """,
                (kind, session_id),
            ).fetchone()
            if row:
                return dict(row)

            row = self._conn.execute(
                """
                SELECT * FROM captures
                WHERE type = 'calibration' AND calibration_kind = ?
                ORDER BY received_at DESC
                LIMIT 1
                """,
                (kind,),
            ).fetchone()
            return dict(row) if row else None

    def get_media_captures(self, media_id: str) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM captures WHERE media_id = ? AND type = 'photo' ORDER BY received_at ASC",
                (media_id,),
            ).fetchall()
            return [dict(r) for r in rows]

    def list_captures(
        self,
        *,
        status_filter: Optional[str] = None,
        search: Optional[str] = None,
        device_id: Optional[str] = None,
        include_calibration: bool = False,
        limit: int = 100,
        offset: int = 0,
    ) -> tuple[list[dict[str, Any]], int]:
        where: list[str] = []
        params: list[Any] = []

        if not include_calibration:
            where.append("type = 'photo'")

        if status_filter and status_filter != "all":
            if status_filter == "active":
                where.append("status IN ('queued', 'processing', 'processed', 'uploading')")
            else:
                where.append("status = ?")
                params.append(status_filter)

        if device_id:
            where.append("device_id = ?")
            params.append(device_id)

        if search and search.strip():
            q = search.strip().lstrip("#")
            if q.isdigit():
                where.append("(scan_number = ? OR media_id LIKE ? OR capture_id LIKE ?)")
                params.extend([int(q), f"%{q}%", f"%{q}%"])
            else:
                like = f"%{q}%"
                where.append(
                    "(media_id LIKE ? OR capture_id LIKE ? OR device_name LIKE ? OR device_id LIKE ? OR COALESCE(review_reason, '') LIKE ?)"
                )
                params.extend([like, like, like, like, like])

        where_sql = f"WHERE {' AND '.join(where)}" if where else ""
        with self._lock:
            total = int(
                self._conn.execute(f"SELECT COUNT(*) FROM captures {where_sql}", params).fetchone()[0]
            )
            rows = self._conn.execute(
                f"""
                SELECT * FROM captures
                {where_sql}
                ORDER BY COALESCE(scan_number, 0) DESC, received_at DESC
                LIMIT ? OFFSET ?
                """,
                params + [limit, offset],
            ).fetchall()
            return [dict(r) for r in rows], total

    def counts(self) -> dict[str, int]:
        with self._lock:
            row = self._conn.execute(
                """
                SELECT
                    COUNT(CASE WHEN type = 'photo' THEN 1 END) AS total_scans,
                    COUNT(CASE WHEN type = 'photo' AND status = 'queued' THEN 1 END) AS queued,
                    COUNT(CASE WHEN type = 'photo' AND status = 'processing' THEN 1 END) AS processing,
                    COUNT(CASE WHEN type = 'photo' AND status = 'processed' THEN 1 END) AS processed,
                    COUNT(CASE WHEN type = 'photo' AND status = 'uploading' THEN 1 END) AS uploading,
                    COUNT(CASE WHEN type = 'photo' AND status = 'uploaded' THEN 1 END) AS uploaded,
                    COUNT(CASE WHEN type = 'photo' AND status = 'failed' THEN 1 END) AS failed,
                    COUNT(CASE WHEN type = 'photo' AND needs_review = 1 THEN 1 END) AS needs_review_count,
                    COUNT(CASE WHEN type = 'calibration' THEN 1 END) AS calibrations,
                    COUNT(CASE WHEN type = 'photo' AND duplicate_warning = 1 THEN 1 END) AS duplicates
                FROM captures
                """
            ).fetchone()
            data = {k: int(row[k] or 0) for k in row.keys()}
            data["pending_jobs"] = data["queued"] + data["processing"] + data["processed"] + data["uploading"] + data["failed"]
            return data

    def device_stats(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT
                    device_id,
                    MAX(device_name) AS device_name,
                    MAX(received_at) AS last_seen,
                    COUNT(CASE WHEN type = 'photo' THEN 1 END) AS photos,
                    COUNT(CASE WHEN type = 'calibration' THEN 1 END) AS calibrations,
                    COUNT(CASE WHEN type = 'photo' AND status IN ('queued', 'processing', 'processed', 'uploading') THEN 1 END) AS pending,
                    COUNT(CASE WHEN type = 'photo' AND status = 'uploaded' THEN 1 END) AS uploaded,
                    COUNT(CASE WHEN type = 'photo' AND needs_review = 1 THEN 1 END) AS needs_review,
                    COUNT(CASE WHEN type = 'photo' AND status = 'failed' THEN 1 END) AS failed
                FROM captures
                GROUP BY device_id
                ORDER BY last_seen DESC
                """
            ).fetchall()
            return [dict(r) for r in rows]

    def throughput_per_minute(self, window_seconds: int = 300) -> float:
        cutoff = datetime.fromtimestamp(time.time() - window_seconds, tz=timezone.utc).isoformat().replace("+00:00", "Z")
        with self._lock:
            count = int(
                self._conn.execute(
                    "SELECT COUNT(*) FROM captures WHERE type = 'photo' AND received_at >= ?",
                    (cutoff,),
                ).fetchone()[0]
            )
        return round(count / (window_seconds / 60.0), 2)

    def recent_errors(self, limit: int = 10) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT capture_id, scan_number, device_name, status, error, updated_at
                FROM captures
                WHERE error IS NOT NULL AND error != '' AND error != 'superseded_by_better_shot'
                ORDER BY updated_at DESC
                LIMIT ?
                """,
                (limit,),
            ).fetchall()
            return [dict(r) for r in rows]

    def get_meta(self, key: str) -> Optional[str]:
        with self._lock:
            row = self._conn.execute(
                "SELECT value FROM metadata WHERE key = ?", (key,)
            ).fetchone()
            return row[0] if row else None

    def set_meta(self, key: str, value: str) -> None:
        with self._lock:
            self._conn.execute(
                "INSERT INTO metadata(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                (key, value),
            )
            self._conn.commit()
