from __future__ import annotations

import hmac
import ipaddress
import logging
import re
import time
from collections import deque
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Literal

from starlette.requests import Request

logger = logging.getLogger(__name__)

_PUBLIC_PHOTO_PATH_RE = re.compile(r"^/v1/turn/[A-Za-z0-9_-]{4,64}/photo$")
_PUBLIC_PLUGIN_CONFIRM_RE = re.compile(
    r"^/v1/plugin/confirmations/[A-Za-z0-9_-]{4,64}/(?:approve|reject)$"
)
_PUBLIC_SYNC_VISUAL_PHOTO_RE = re.compile(
    r"^/v1/sync/visuals/[A-Za-z0-9][A-Za-z0-9_-]{2,63}/photo$"
)
_MAX_TRACKED_IPS = 2048


def verify_bearer_token(provided: str | None, expected: str) -> bool:
    """Constant-time Bearer token check using hmac.compare_digest."""
    exp = (expected or "").strip()
    if not exp:
        return True
    if not provided:
        return False
    prov = provided.strip()
    if not prov:
        return False
    return hmac.compare_digest(prov.encode("utf-8"), exp.encode("utf-8"))


def _parse_ip(host: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
    cleaned = (host or "").strip()
    if not cleaned:
        return None
    if cleaned.startswith("[") and cleaned.endswith("]"):
        cleaned = cleaned[1:-1]
    if "%" in cleaned:
        cleaned = cleaned.split("%", 1)[0]
    try:
        return ipaddress.ip_address(cleaned)
    except ValueError:
        return None


def is_loopback_host(host: str | None) -> bool:
    """Return True if host represents local loopback (127.0.0.1, ::1, localhost, ::ffff:127.0.0.1)."""
    cleaned = (host or "").strip().lower()
    if cleaned in ("127.0.0.1", "::1", "localhost"):
        return True
    addr = _parse_ip(cleaned)
    if addr is None:
        return False
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        return addr.ipv4_mapped.is_loopback
    return addr.is_loopback


def is_private_or_loopback_host(host: str | None) -> bool:
    """Return True for loopback, RFC1918 IPv4, IPv6 ULA/link-local, or in-process testclient."""
    cleaned = (host or "").strip().lower()
    if not cleaned or cleaned in ("localhost", "testclient"):
        return True
    addr = _parse_ip(cleaned)
    if addr is None:
        return False
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        mapped = addr.ipv4_mapped
        return mapped.is_loopback or mapped.is_private or mapped.is_link_local
    return addr.is_loopback or addr.is_private or addr.is_link_local


def is_trusted_proxy_peer(host: str | None) -> bool:
    """Only trust proxy headers (X-Real-IP / X-Forwarded-For / X-Public-Edge) from loopback Caddy or in-process TestClient."""
    cleaned = (host or "").strip().lower()
    return is_loopback_host(cleaned) or cleaned == "testclient"


def extract_client_ip(request: Request) -> str:
    """Resolve client IP safely; trust X-Real-IP / X-Forwarded-For ONLY when peer is loopback (Caddy) or testclient."""
    peer = (request.client.host if request.client else "") or "unknown"
    if is_trusted_proxy_peer(peer):
        real_ip = (request.headers.get("x-real-ip") or "").strip()
        if real_ip:
            return real_ip
        xff = (request.headers.get("x-forwarded-for") or "").strip()
        if xff:
            first = xff.split(",", 1)[0].strip()
            if first:
                return first
    return peer


def is_public_edge_request(request: Request) -> bool:
    """Return True if request arrived via public Caddy edge (X-Public-Edge: 1) or directly from a non-private public IP."""
    peer = (request.client.host if request.client else "") or ""
    if is_trusted_proxy_peer(peer) and (request.headers.get("x-public-edge") or "").strip() == "1":
        return True
    if peer and not is_private_or_loopback_host(peer):
        return True
    return False


def is_public_allowed_route(method: str, path: str) -> bool:
    """Strict API whitelist allowed from the public edge (all Bearer-authenticated except redacted health)."""
    m = method.upper()
    # Core glasses turn & power endpoints
    if m == "GET" and path == "/v1/health":
        return True
    if m == "POST" and path == "/v1/turn":
        return True
    if m == "POST" and _PUBLIC_PHOTO_PATH_RE.match(path):
        return True
    if m == "POST" and path == "/v1/power":
        return True
    # GlassSoul PC Plugin endpoints (strict Bearer auth + rate limit + public lock enforced in handler)
    if m == "GET" and path == "/v1/plugin/capabilities":
        return True
    if m == "POST" and path == "/v1/plugin/tools/execute":
        return True
    if m == "POST" and _PUBLIC_PLUGIN_CONFIRM_RE.match(path):
        return True
    if m == "GET" and path == "/v1/plugin/events/pending":
        return True
    # GlassSoul bidirectional sync endpoints (strict Bearer auth + rate limit)
    if m == "POST" and path == "/v1/sync/delta":
        return True
    if m in ("GET", "POST") and _PUBLIC_SYNC_VISUAL_PHOTO_RE.match(path):
        return True
    return False


@dataclass(frozen=True)
class SecurityEvent:
    timestamp: str
    kind: str
    ip: str
    path: str
    detail: str

    def to_dict(self) -> dict[str, str]:
        return {
            "timestamp": self.timestamp,
            "kind": self.kind,
            "ip": self.ip,
            "path": self.path,
            "detail": self.detail,
        }


class IpSecurityGuard:
    """Per-IP sliding-window brute-force lockout, rate limiter, and bounded audit ring buffer."""

    def __init__(
        self,
        *,
        auth_fail_threshold: int = 10,
        auth_fail_window_s: float = 300.0,
        ban_duration_s: float = 900.0,
        turn_rate_limit_per_min: int = 20,
        health_rate_limit_per_min: int = 30,
        power_rate_limit_per_min: int = 20,
        plugin_rate_limit_per_min: int = 60,
        sync_rate_limit_per_min: int = 60,
        audit_maxlen: int = 100,
    ) -> None:
        self.auth_fail_threshold = auth_fail_threshold
        self.auth_fail_window_s = auth_fail_window_s
        self.ban_duration_s = ban_duration_s
        self.turn_rate_limit_per_min = turn_rate_limit_per_min
        self.health_rate_limit_per_min = health_rate_limit_per_min
        self.power_rate_limit_per_min = power_rate_limit_per_min
        self.plugin_rate_limit_per_min = plugin_rate_limit_per_min
        self.sync_rate_limit_per_min = sync_rate_limit_per_min

        self._auth_failures: dict[str, deque[float]] = {}
        self._banned_until: dict[str, float] = {}
        self._rate_hits: dict[tuple[str, str], deque[float]] = {}
        self._events: deque[SecurityEvent] = deque(maxlen=audit_maxlen)
        self._total_blocked: int = 0

    def _prune_ip_maps(self, now: float) -> None:
        expired_bans = [ip for ip, until in self._banned_until.items() if until <= now]
        for ip in expired_bans:
            self._banned_until.pop(ip, None)

        if len(self._auth_failures) > _MAX_TRACKED_IPS:
            stale = [
                ip
                for ip, q in self._auth_failures.items()
                if not q or (now - q[-1]) > self.auth_fail_window_s
            ]
            for ip in stale:
                self._auth_failures.pop(ip, None)

        if len(self._rate_hits) > _MAX_TRACKED_IPS * 2:
            stale_keys = [
                k for k, q in self._rate_hits.items() if not q or (now - q[-1]) > 60.0
            ]
            for k in stale_keys:
                self._rate_hits.pop(k, None)

    def record_event(self, kind: str, ip: str, path: str, detail: str = "") -> None:
        if kind in ("auth_ban", "rate_limit", "public_blocked", "payload_too_large", "sandbox_denied"):
            self._total_blocked += 1
        evt = SecurityEvent(
            timestamp=datetime.now(timezone.utc).astimezone().strftime("%H:%M:%S"),
            kind=kind,
            ip=ip,
            path=path,
            detail=detail,
        )
        self._events.appendleft(evt)
        logger.warning("SECURITY [%s] ip=%s path=%s %s", kind, ip, path, detail)

    def is_banned(self, ip: str) -> tuple[bool, int]:
        now = time.monotonic()
        until = self._banned_until.get(ip)
        if until is None:
            return False, 0
        if now >= until:
            self._banned_until.pop(ip, None)
            return False, 0
        return True, max(1, int(until - now))

    def record_auth_failure(self, ip: str, path: str) -> tuple[bool, int]:
        """Record a failed Bearer token attempt; return (banned_now, retry_after_s)."""
        now = time.monotonic()
        self._prune_ip_maps(now)
        q = self._auth_failures.setdefault(ip, deque())
        cutoff = now - self.auth_fail_window_s
        while q and q[0] < cutoff:
            q.popleft()
        q.append(now)

        if len(q) >= self.auth_fail_threshold:
            self._banned_until[ip] = now + self.ban_duration_s
            q.clear()
            retry_after = int(self.ban_duration_s)
            self.record_event(
                "auth_ban",
                ip,
                path,
                f"Banned for {retry_after}s after {self.auth_fail_threshold} failed auth attempts",
            )
            return True, retry_after

        self.record_event(
            "auth_fail",
            ip,
            path,
            f"Failed auth ({len(q)}/{self.auth_fail_threshold} in {int(self.auth_fail_window_s)}s)",
        )
        return False, 0

    def record_auth_success(self, ip: str) -> None:
        self._auth_failures.pop(ip, None)

    def check_rate_limit(
        self,
        ip: str,
        bucket: Literal["turn", "health", "power", "plugin", "sync"],
        path: str,
    ) -> tuple[bool, int]:
        """Check IP ban + 60s sliding-window rate limit. Returns (allowed, retry_after_s)."""
        banned, retry_after = self.is_banned(ip)
        if banned:
            self._total_blocked += 1
            return False, retry_after

        now = time.monotonic()
        self._prune_ip_maps(now)
        if bucket == "turn":
            limit = self.turn_rate_limit_per_min
        elif bucket == "power":
            limit = self.power_rate_limit_per_min
        elif bucket == "plugin":
            limit = self.plugin_rate_limit_per_min
        elif bucket == "sync":
            limit = self.sync_rate_limit_per_min
        else:
            limit = self.health_rate_limit_per_min
        key = (ip, bucket)
        q = self._rate_hits.setdefault(key, deque())
        cutoff = now - 60.0
        while q and q[0] < cutoff:
            q.popleft()

        if len(q) >= limit:
            wait_s = max(1, int(60.0 - (now - q[0])) + 1)
            self.record_event(
                "rate_limit",
                ip,
                path,
                f"Exceeded {limit}/min limit on {bucket} bucket",
            )
            return False, wait_s

        q.append(now)
        return True, 0

    def recent_events(self, limit: int = 50) -> list[dict[str, str]]:
        return [e.to_dict() for e in list(self._events)[: max(0, limit)]]

    def stats(self) -> dict[str, Any]:
        now = time.monotonic()
        self._prune_ip_maps(now)
        return {
            "active_bans": len(self._banned_until),
            "blocked_count": self._total_blocked,
            "recent_event_count": len(self._events),
        }
