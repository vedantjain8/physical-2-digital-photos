from __future__ import annotations

import ipaddress
import socket
from urllib.parse import urlparse

_TAILSCALE_CGNAT = ipaddress.ip_network("100.64.0.0/10")
_ALLOWED_LOCAL_SUFFIXES = (".local", ".lan", ".home", ".internal", ".ts.net", ".localhost")


class ExternalHostBlockedError(ValueError):
    """Raised when strict_local_only blocks a non-owned/public destination."""


def _is_owned_ip(ip: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    if ip.is_loopback or ip.is_private or ip.is_link_local:
        return True
    if isinstance(ip, ipaddress.IPv4Address) and ip in _TAILSCALE_CGNAT:
        return True
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        return _is_owned_ip(ip.ipv4_mapped)
    return False


def is_owned_url(url: str, *, resolve_dns: bool = False) -> bool:
    """Return True if URL targets a loopback, private LAN, Tailscale, or local hostname."""
    parsed = urlparse(url.strip())
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        return False

    host = parsed.hostname.strip().lower().rstrip(".")
    if host == "localhost" or host.endswith(_ALLOWED_LOCAL_SUFFIXES):
        return True

    # Single-label hostname (e.g. Docker service "immich" or LAN host "nas").
    if "." not in host and ":" not in host:
        return True

    try:
        ip = ipaddress.ip_address(host)
        return _is_owned_ip(ip)
    except ValueError:
        pass

    if not resolve_dns:
        return False

    try:
        infos = socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)
    except OSError:
        return False
    if not infos:
        return False
    for info in infos:
        addr_str = info[4][0]
        try:
            if not _is_owned_ip(ipaddress.ip_address(addr_str)):
                return False
        except ValueError:
            return False
    return True


def assert_owned_url(url: str, *, label: str = "URL", resolve_dns: bool = False) -> None:
    if not is_owned_url(url, resolve_dns=resolve_dns):
        raise ExternalHostBlockedError(
            f"Blocked non-local {label} '{url}' because STRICT_LOCAL_ONLY=true. "
            "Only loopback, private LAN, Tailscale (100.64.0.0/10), Docker service names, "
            "and *.local/*.lan/*.home/*.internal/*.ts.net hosts are permitted."
        )
