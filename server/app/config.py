from __future__ import annotations

from pathlib import Path
from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    # Server
    api_token: str = Field(default="", description="Bearer token for protected endpoints")
    allow_unauthenticated: bool = Field(
        default=False,
        description="Explicit opt-in to run without API_TOKEN (unsafe on shared networks)",
    )
    server_host: str = "0.0.0.0"
    server_port: int = 8000
    data_dir: Path = Path("data")
    max_upload_mb: int = Field(default=50, ge=1, le=500)

    # Processing
    keep_white_border: bool = False
    auto_rotate: bool = True
    jpeg_quality: int = Field(default=95, ge=50, le=100)
    min_crop_confidence: float = Field(default=0.55, ge=0.0, le=1.0)
    max_white_border_fraction: float = Field(default=0.10, ge=0.0, le=0.25)
    worker_poll_seconds: float = Field(default=1.0, gt=0.05, le=60.0)
    worker_concurrency: int = Field(default=2, ge=1, le=8)
    enable_calibration: bool = True

    # Security / offline isolation
    # Blocks outbound connections to public internet hosts (permits loopback, RFC1918 LAN,
    # Tailscale 100.64.0.0/10, Docker service names, *.local/*.lan/*.home/*.internal/*.ts.net).
    strict_local_only: bool = True

    # Immich (v4.0.0+)
    immich_url: str = ""
    immich_api_key: str = ""
    immich_version_target: str = "4.0.0"
    immich_date_unknown_album: str = "Date unknown"
    immich_multi_shot_mode: str = "best_only"
    immich_timeout_seconds: float = Field(default=60.0, gt=1.0, le=600.0)

    # Date reading (disabled in v1; no external calls)
    date_reading_enabled: bool = False

    # Lifecycle helper (tests can disable automatic background loop)
    enable_worker: bool = True

    @property
    def max_upload_bytes(self) -> int:
        return self.max_upload_mb * 1024 * 1024

    @property
    def raw_dir(self) -> Path:
        return self.data_dir / "upload" / "raw"

    @property
    def processed_dir(self) -> Path:
        return self.data_dir / "upload" / "processed"

    @property
    def temp_dir(self) -> Path:
        return self.data_dir / "temp"

    @property
    def db_path(self) -> Path:
        return self.data_dir / "state.db"

    @property
    def immich_configured(self) -> bool:
        return bool(self.immich_url.strip() and self.immich_api_key.strip())
