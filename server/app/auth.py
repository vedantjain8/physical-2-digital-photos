from __future__ import annotations

import logging
import secrets
from typing import Optional

from fastapi import Depends, Header, HTTPException, Request, status

from app.config import Settings

logger = logging.getLogger(__name__)


def get_settings(request: Request) -> Settings:
    return request.app.state.settings


def require_auth(
    authorization: Optional[str] = Header(default=None),
    settings: Settings = Depends(get_settings),
) -> None:
    """Validate Bearer token using constant-time comparison.

    Fails closed (503) if API_TOKEN is unset unless ALLOW_UNAUTHENTICATED=true
    is explicitly opted into.
    """
    expected = settings.api_token.strip()
    if not expected:
        if settings.allow_unauthenticated:
            return
        logger.warning("Protected endpoint rejected: API_TOKEN is not configured")
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail={
                "detail": "Server API_TOKEN is not configured. Set API_TOKEN in .env.",
                "code": "AUTH_NOT_CONFIGURED",
            },
        )

    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail={"detail": "Missing Bearer token", "code": "UNAUTHORIZED"},
        )

    provided = authorization[len("Bearer ") :].strip()
    if not secrets.compare_digest(provided, expected):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail={"detail": "Invalid Bearer token", "code": "UNAUTHORIZED"},
        )
