from __future__ import annotations

import io
import json
import logging
import re
import socket
from collections.abc import Callable
from typing import Any
from urllib.parse import urlparse

import segno

from app.config import Settings, get_lan_ips

logger = logging.getLogger(__name__)

MDNS_SERVICE_TYPE = "_glasssoul._tcp.local."
PAIRING_APP_ID = "glasssoul"
PAIRING_PROTOCOL_VERSION = 1
PLUGIN_VERSION = "1.0"

_MDNS_LABEL_SAFE_RE = re.compile(r"[^a-zA-Z0-9-]+")


def validate_pairing_url(url: str) -> str:
    """Validate and normalize an http(s) pairing URL."""
    cleaned = (url or "").strip().rstrip("/")
    if not cleaned:
        raise ValueError("Pairing URL must not be empty")
    parsed = urlparse(cleaned)
    if parsed.scheme not in ("http", "https") or not parsed.netloc or not parsed.hostname:
        raise ValueError(f"Invalid pairing URL (must be http:// or https://): {url!r}")
    return cleaned


def build_pairing_payload(url: str, token: str, name: str) -> str:
    """Build the compact JSON pairing payload scanned by GlassSoul Android."""
    clean_url = validate_pairing_url(url)
    clean_name = (name or "").strip() or socket.gethostname() or "GlassSoul-PC"
    payload = {
        "app": PAIRING_APP_ID,
        "v": PAIRING_PROTOCOL_VERSION,
        "url": clean_url,
        "token": str(token or ""),
        "name": clean_name,
    }
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def render_qr_svg(payload: str) -> str:
    """Render a crisp inline SVG QR code for the pairing payload via segno."""
    qr = segno.make(payload, error="m")
    buf = io.BytesIO()
    qr.save(
        buf,
        kind="svg",
        scale=5,
        border=2,
        xmldecl=False,
        dark="#0f172a",
        light="#ffffff",
    )
    return buf.getvalue().decode("utf-8")


def render_qr_terminal(payload: str) -> str:
    """Render a compact Unicode terminal QR code for the pairing payload via segno."""
    qr = segno.make(payload, error="m")
    buf = io.StringIO()
    try:
        qr.terminal(out=buf, compact=True)
    except Exception:
        buf = io.StringIO()
        qr.terminal(out=buf, compact=False)
    return buf.getvalue()


def _sanitize_mdns_label(raw: str) -> str:
    cleaned = _MDNS_LABEL_SAFE_RE.sub("-", (raw or "").strip()).strip("-")
    return (cleaned or "glasssoul-pc")[:48]


class PairingManager:
    """Manages GlassSoul LAN mDNS service advertisement (`_glasssoul._tcp.local.`) and QR pairing."""

    def __init__(
        self,
        settings: Settings,
        *,
        device_name: str | None = None,
        zeroconf_factory: Callable[[], Any] | None = None,
    ) -> None:
        self._settings = settings
        self.device_name: str = (device_name or socket.gethostname() or "GlassSoul-PC").strip()
        self._zeroconf_factory = zeroconf_factory
        self._async_zc: Any = None
        self._service_info: Any = None
        self._running: bool = False
        self._last_error: str = ""

    @property
    def service_type(self) -> str:
        return MDNS_SERVICE_TYPE

    @property
    def is_running(self) -> bool:
        return self._running

    @property
    def last_error(self) -> str:
        return self._last_error

    @property
    def service_name(self) -> str:
        if self._service_info is not None:
            return str(getattr(self._service_info, "name", "") or "")
        return f"{_sanitize_mdns_label(self.device_name)}.{MDNS_SERVICE_TYPE}"

    def build_mdns_properties(self) -> dict[str, str]:
        """Build non-secret mDNS TXT properties (NEVER includes gateway_token!)."""
        return {
            "name": self.device_name,
            "port": str(self._settings.port),
            "version": PLUGIN_VERSION,
            "plugin": "1",
        }

    def candidate_urls(self) -> list[str]:
        """Return candidate URLs for phone pairing (LAN IPv4s + optional configured public domain)."""
        urls: list[str] = []
        port = int(self._settings.port)
        for ip in get_lan_ips():
            u = f"http://{ip}:{port}"
            if u not in urls:
                urls.append(u)

        pub_domain = (self._settings.public_domain or "").strip()
        if pub_domain:
            pub_port = int(self._settings.public_https_port or 443)
            pub_url = (
                f"https://{pub_domain}"
                if pub_port == 443
                else f"https://{pub_domain}:{pub_port}"
            )
            if pub_url not in urls:
                urls.append(pub_url)

        if not urls:
            urls.append(f"http://127.0.0.1:{port}")
        return urls

    def build_pairing_payload(self, url: str | None = None, *, token: str | None = None) -> str:
        chosen_url = (url or "").strip() or self.candidate_urls()[0]
        tok = self._settings.gateway_token if token is None else token
        return build_pairing_payload(chosen_url, tok, self.device_name)

    def render_qr_svg(self, url: str | None = None, *, token: str | None = None) -> tuple[str, str]:
        chosen_url = validate_pairing_url((url or "").strip() or self.candidate_urls()[0])
        payload = self.build_pairing_payload(chosen_url, token=token)
        return chosen_url, render_qr_svg(payload)

    def render_qr_terminal(self, url: str | None = None, *, token: str | None = None) -> tuple[str, str]:
        chosen_url = validate_pairing_url((url or "").strip() or self.candidate_urls()[0])
        payload = self.build_pairing_payload(chosen_url, token=token)
        return chosen_url, render_qr_terminal(payload)

    async def start(self) -> bool:
        """Start async mDNS advertisement for `_glasssoul._tcp.local.` with graceful degradation."""
        if not self._settings.mdns_enabled:
            self._running = False
            self._last_error = ""
            return False
        if self._running and self._async_zc is not None:
            return True

        try:
            from zeroconf import ServiceInfo
            from zeroconf.asyncio import AsyncZeroconf

            ips = get_lan_ips() or ["127.0.0.1"]
            packed_addrs = []
            for ip in ips:
                try:
                    packed_addrs.append(socket.inet_aton(ip))
                except OSError:
                    continue
            if not packed_addrs:
                packed_addrs.append(socket.inet_aton("127.0.0.1"))

            label = _sanitize_mdns_label(self.device_name)
            info = ServiceInfo(
                type_=MDNS_SERVICE_TYPE,
                name=f"{label}.{MDNS_SERVICE_TYPE}",
                addresses=packed_addrs,
                port=int(self._settings.port),
                properties=self.build_mdns_properties(),
                server=f"{label}.local.",
            )

            az = self._zeroconf_factory() if self._zeroconf_factory is not None else AsyncZeroconf()
            try:
                await az.async_register_service(info, allow_name_change=True)
            except Exception:
                try:
                    await az.async_close()
                except Exception:
                    pass
                raise

            self._async_zc = az
            self._service_info = info
            self._running = True
            self._last_error = ""
            logger.info(
                "mDNS advertiser started: %s on port %d (%s)",
                info.name,
                self._settings.port,
                ", ".join(ips),
            )
            return True
        except Exception as exc:
            self._async_zc = None
            self._service_info = None
            self._running = False
            self._last_error = str(exc)
            logger.warning("mDNS advertiser unavailable (continuing without mDNS): %s", exc)
            return False

    async def stop(self) -> None:
        """Unregister mDNS service and close zeroconf cleanly."""
        az = self._async_zc
        info = self._service_info
        self._async_zc = None
        self._service_info = None
        self._running = False
        if az is None:
            return
        try:
            if info is not None:
                try:
                    await az.async_unregister_service(info)
                except Exception as exc:
                    logger.debug("mDNS unregister warning (ignored): %s", exc)
            await az.async_close()
        except Exception as exc:
            logger.debug("mDNS close warning (ignored): %s", exc)
