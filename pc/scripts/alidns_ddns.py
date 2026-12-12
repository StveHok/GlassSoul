#!/usr/bin/env python3
"""Aliyun DNS (Alidns) IPv6 AAAA DDNS client for XiaoLink Gateway.

Pure Python implementation using httpx + standard Aliyun RPC HMAC-SHA1 signing
(API version 2015-01-09, direct connection without VPN/proxy).

Features:
- Windows stable IPv6 selector prioritizing DHCPv6 > Manual > stable SLAAC
  over temporary privacy addresses, while ignoring link-local/ULA/deprecated.
- CLI modes:
    --once        Sync AAAA record once and exit
    --check-only  Inspect local IPv6, config, and DNS/clientHold status (read-only)
    --daemon      Monitor local IPv6 every DDNS_INTERVAL_S and call Aliyun API
                  only on startup (or retry after failure) and when IPv6 changes.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import ipaddress
import json
import os
import re
import signal
import socket
import subprocess
import sys
import time
import urllib.parse
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

import httpx
from dotenv import dotenv_values

ALIDNS_ENDPOINT = "https://alidns.aliyuncs.com/"
ALIDNS_API_VERSION = "2015-01-09"
DEFAULT_TTL = 600  # Minimum TTL allowed by Aliyun Free DNS
DEFAULT_INTERVAL_S = 300
DEFAULT_PUBLIC_DOMAIN = "your-domain.example.com"

GLOBAL_UNICAST_NET = ipaddress.IPv6Network("2000::/3")
EXCLUDED_SPECIAL_NETS = (
    ipaddress.IPv6Network("2001:0000::/32"),  # Teredo
    ipaddress.IPv6Network("2001:2::/48"),     # Benchmarking
    ipaddress.IPv6Network("2001:10::/28"),    # ORCHID
    ipaddress.IPv6Network("2001:20::/28"),    # ORCHIDv2
    ipaddress.IPv6Network("2001:db8::/32"),   # Documentation
    ipaddress.IPv6Network("2002::/16"),       # 6to4
)

# Windows MSFT_NetIPAddress enum integer -> string mappings (PowerShell 5.1 ConvertTo-Json)
PREFIX_ORIGIN_INT_MAP = {
    0: "Other",
    1: "Manual",
    2: "WellKnown",
    3: "Dhcp",
    4: "RouterAdvertisement",
}
SUFFIX_ORIGIN_INT_MAP = {
    0: "Other",
    1: "Manual",
    2: "WellKnown",
    3: "Dhcp",
    4: "Link",
    5: "Random",
}
ADDRESS_STATE_INT_MAP = {
    0: "Invalid",
    1: "Tentative",
    2: "Duplicate",
    3: "Deprecated",
    4: "Preferred",
}

VIRTUAL_IFACE_PATTERN = re.compile(
    r"(vethernet|wsl|docker|hyper-v|wintun|tailscale|clash|mihomo|utun|wireguard|"
    r"vmware|virtualbox|loopback|bluetooth|teredo|isatap|6to4|tap-windows|蓝牙)",
    re.IGNORECASE,
)

TWO_PART_PUBLIC_SUFFIXES = {
    "com.cn",
    "net.cn",
    "org.cn",
    "gov.cn",
    "edu.cn",
    "ac.cn",
    "co.uk",
    "org.uk",
    "ac.uk",
    "com.hk",
    "com.tw",
    "com.au",
    "co.jp",
    "co.kr",
    "com.sg",
}

PLACEHOLDER_VALUES = {
    "",
    "your-access-key-id",
    "your-access-key-secret",
    "changeme",
    "change-me",
    "replace-me",
}


class AlidnsError(RuntimeError):
    """Structured error from Aliyun DNS API or transport."""

    def __init__(
        self,
        message: str,
        *,
        code: str = "",
        request_id: str = "",
        status_code: int | None = None,
    ) -> None:
        super().__init__(message)
        self.code = code
        self.request_id = request_id
        self.status_code = status_code

    def chinese_hint(self, domain: str = "") -> str:
        code_lower = self.code.lower()
        target = domain or "example.com"
        if any(k in code_lower for k in ("domainnotexist", "invaliddomainname.noexist")):
            return (
                f"阿里云 DNS 中未找到域名 {target}，或域名仍处于 clientHold（实名认证未通过）。\n"
                "  建议操作：\n"
                "  1. 登录阿里云「域名控制台」确认域名已完成实名认证且状态为「正常」（非 clientHold）。\n"
                "  2. 确认域名解析已托管在当前阿里云账号的云解析 DNS 中。"
            )
        if any(k in code_lower for k in ("forbidden", "nopermission", "unauthorized")):
            return (
                f"RAM 子账号权限不足（错误码：{self.code}）。\n"
                "  建议操作：请检查 RAM 自定义策略是否已授权 acs:alidns:*:*:domain/example.com "
                "的 DescribeSubDomainRecords / AddDomainRecord / UpdateDomainRecord 权限（参见 docs/ALIYUN_RAM_SETUP.md）。"
            )
        if any(k in code_lower for k in ("invalidaccesskeyid", "signaturedoesnotmatch", "incomplete")):
            return (
                f"阿里云 AccessKey ID 或 Secret 无效（错误码：{self.code}）。\n"
                "  建议操作：检查 .env 中的 ALIYUN_ACCESS_KEY_ID 和 ALIYUN_ACCESS_KEY_SECRET 是否有多余空格或复制错误。"
            )
        if "throttling" in code_lower:
            return "阿里云 API 调用频率受限（Throttling），将自动等待下一轮重试。"
        if "network" in code_lower or "timeout" in code_lower:
            return (
                f"连接阿里云 DNS API 失败（{self}）。\n"
                "  建议操作：本脚本默认直连 alidns.aliyuncs.com（不走代理），请检查本机网络连通性。"
            )
        return f"阿里云 DNS API 返回错误（{self.code or 'Unknown'}）：{self}"


@dataclass(frozen=True)
class IPv6Candidate:
    """Normalized local IPv6 address candidate with ranking metadata."""

    address: str
    interface_alias: str = ""
    prefix_origin: str = ""
    suffix_origin: str = ""
    address_state: str = "Preferred"
    prefix_length: int = 64
    skip_as_source: bool = False
    priority_tier: int = 2
    tier_label: str = "stable-slaac"


@dataclass(frozen=True)
class DdnsConfig:
    """Runtime settings loaded from .env + process environment."""

    public_domain: str = DEFAULT_PUBLIC_DOMAIN
    aliyun_access_key_id: str = ""
    aliyun_access_key_secret: str = ""
    ddns_interval_s: int = DEFAULT_INTERVAL_S
    ttl: int = DEFAULT_TTL
    base_domain: str = ""
    env_path: Path | None = None

    @property
    def has_credentials(self) -> bool:
        return (
            self.aliyun_access_key_id.strip().lower() not in PLACEHOLDER_VALUES
            and self.aliyun_access_key_secret.strip().lower() not in PLACEHOLDER_VALUES
        )


@dataclass(frozen=True)
class SyncResult:
    """Result of one DDNS synchronization attempt."""

    action: str  # "added" | "updated" | "noop"
    domain: str
    ipv6: str
    record_id: str = ""
    previous_ipv6: str = ""


def _normalize_enum(value: Any, int_map: dict[int, str]) -> str:
    if value is None:
        return ""
    if isinstance(value, bool):
        return ""
    if isinstance(value, int):
        return int_map.get(value, str(value))
    text = str(value).strip()
    if text.isdigit():
        return int_map.get(int(text), text)
    return text


def is_usable_global_ipv6(raw_address: str) -> ipaddress.IPv6Address | None:
    """Return parsed IPv6Address if it is a usable global unicast (2000::/3) address."""
    if not raw_address:
        return None
    cleaned = raw_address.strip().split("%", 1)[0]
    try:
        ip = ipaddress.IPv6Address(cleaned)
    except ValueError:
        return None

    if ip not in GLOBAL_UNICAST_NET:
        return None
    if (
        ip.is_link_local
        or ip.is_loopback
        or ip.is_multicast
        or ip.is_unspecified
        or ip.is_private
        or ip.is_reserved
        or not ip.is_global
    ):
        return None
    for net in EXCLUDED_SPECIAL_NETS:
        if ip in net:
            return None
    return ip


def rank_ipv6_candidates(entries: list[dict[str, Any]]) -> list[IPv6Candidate]:
    """Filter and sort Windows/generic IPv6 entries by stability priority.

    Priority order:
        0: Stable DHCPv6 (PrefixOrigin == Dhcp and SuffixOrigin != Random)
        1: Stable Manual (PrefixOrigin == Manual and SuffixOrigin != Random)
        2: Stable non-temporary SLAAC (SuffixOrigin != Random)
        3: Temporary privacy address (SuffixOrigin == Random)
    """
    candidates: list[IPv6Candidate] = []
    seen: set[str] = set()

    for item in entries:
        if not isinstance(item, dict):
            continue
        raw_ip = str(item.get("IPAddress") or item.get("ip") or "").strip()
        parsed_ip = is_usable_global_ipv6(raw_ip)
        if parsed_ip is None:
            continue

        state = _normalize_enum(item.get("AddressState"), ADDRESS_STATE_INT_MAP)
        # If AddressState is provided, strictly accept only Preferred.
        if state and state.lower() != "preferred":
            continue

        prefix_origin = _normalize_enum(item.get("PrefixOrigin"), PREFIX_ORIGIN_INT_MAP)
        suffix_origin = _normalize_enum(item.get("SuffixOrigin"), SUFFIX_ORIGIN_INT_MAP)
        iface = str(item.get("InterfaceAlias") or item.get("interface") or "").strip()
        skip_as_source = bool(item.get("SkipAsSource", False))
        try:
            prefix_length = int(item.get("PrefixLength") or 64)
        except (TypeError, ValueError):
            prefix_length = 64

        po_low = prefix_origin.lower()
        so_low = suffix_origin.lower()

        if so_low == "random":
            tier = 3
            label = "temporary-random"
        elif po_low == "dhcp":
            tier = 0
            label = "dhcpv6"
        elif po_low == "manual":
            tier = 1
            label = "manual"
        else:
            tier = 2
            label = "stable-slaac"

        canonical = str(parsed_ip)
        if canonical in seen:
            continue
        seen.add(canonical)

        candidates.append(
            IPv6Candidate(
                address=canonical,
                interface_alias=iface,
                prefix_origin=prefix_origin or "Unknown",
                suffix_origin=suffix_origin or "Unknown",
                address_state=state or "Preferred",
                prefix_length=prefix_length,
                skip_as_source=skip_as_source,
                priority_tier=tier,
                tier_label=label,
            )
        )

    candidates.sort(
        key=lambda c: (
            c.priority_tier,
            1 if c.skip_as_source else 0,
            1 if VIRTUAL_IFACE_PATTERN.search(c.interface_alias) else 0,
            c.address,
        )
    )
    return candidates


def select_best_ipv6(entries: list[dict[str, Any]]) -> IPv6Candidate | None:
    """Return the highest-priority stable global unicast IPv6 candidate, or None."""
    ranked = rank_ipv6_candidates(entries)
    return ranked[0] if ranked else None


def query_windows_ipv6_entries(timeout_s: float = 10.0) -> list[dict[str, Any]]:
    """Query local IPv6 addresses via PowerShell Get-NetIPAddress on Windows."""
    ps_cmd = (
        "Get-NetIPAddress -AddressFamily IPv6 -ErrorAction SilentlyContinue | "
        "Select-Object IPAddress, InterfaceAlias, "
        "@{N='PrefixOrigin';E={$_.PrefixOrigin.ToString()}}, "
        "@{N='SuffixOrigin';E={$_.SuffixOrigin.ToString()}}, "
        "@{N='AddressState';E={$_.AddressState.ToString()}}, "
        "PrefixLength, SkipAsSource | ConvertTo-Json -Compress"
    )
    completed = subprocess.run(
        ["powershell", "-NoProfile", "-NonInteractive", "-Command", ps_cmd],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout_s,
        check=False,
    )
    if completed.returncode != 0:
        return []
    raw = (completed.stdout or "").strip()
    if not raw:
        return []
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError:
        return []
    if isinstance(parsed, dict):
        return [parsed]
    if isinstance(parsed, list):
        return [item for item in parsed if isinstance(item, dict)]
    return []


def detect_ipv6_via_socket() -> list[dict[str, Any]]:
    """Fallback IPv6 detector using UDP route probe and getaddrinfo."""
    entries: list[dict[str, Any]] = []
    seen: set[str] = set()

    for probe_target in ("2400:3200::1", "2001:4860:4860::8888"):
        try:
            with socket.socket(socket.AF_INET6, socket.SOCK_DGRAM) as sock:
                sock.settimeout(2.0)
                sock.connect((probe_target, 53))
                local_ip = sock.getsockname()[0]
                if local_ip and local_ip not in seen:
                    seen.add(local_ip)
                    entries.append(
                        {
                            "IPAddress": local_ip,
                            "InterfaceAlias": "socket-route",
                            "PrefixOrigin": "Other",
                            "SuffixOrigin": "Other",
                            "AddressState": "Preferred",
                        }
                    )
                break
        except OSError:
            continue

    try:
        infos = socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET6)
        for info in infos:
            addr = info[4][0]
            if addr and addr not in seen:
                seen.add(addr)
                entries.append(
                    {
                        "IPAddress": addr,
                        "InterfaceAlias": "socket-host",
                        "PrefixOrigin": "Other",
                        "SuffixOrigin": "Other",
                        "AddressState": "Preferred",
                    }
                )
    except OSError:
        pass

    return entries


def detect_local_ipv6_candidates() -> list[IPv6Candidate]:
    """Detect and rank all usable local global unicast IPv6 addresses."""
    entries: list[dict[str, Any]] = []
    if os.name == "nt":
        try:
            entries = query_windows_ipv6_entries()
        except (OSError, subprocess.SubprocessError):
            entries = []
    ranked = rank_ipv6_candidates(entries)
    if ranked:
        return ranked
    return rank_ipv6_candidates(detect_ipv6_via_socket())


def detect_local_ipv6() -> IPv6Candidate | None:
    """Return the single best local global unicast IPv6 candidate."""
    candidates = detect_local_ipv6_candidates()
    return candidates[0] if candidates else None


def percent_encode(value: Any) -> str:
    """Encode a string according to Aliyun RPC (RFC 3986) percent-encoding rules.

    Unreserved characters A-Z, a-z, 0-9, '-', '_', '.', '~' are never encoded.
    Space becomes '%20' (not '+'), '*' becomes '%2A', hex digits are uppercase.
    """
    return urllib.parse.quote(str(value), safe="-_.~")


def build_canonical_query(params: dict[str, Any]) -> str:
    """Build sorted, Aliyun-percent-encoded canonical query string (excluding Signature)."""
    items = sorted(
        ((str(k), str(v)) for k, v in params.items() if k != "Signature" and v is not None),
        key=lambda kv: kv[0],
    )
    return "&".join(f"{percent_encode(k)}={percent_encode(v)}" for k, v in items)


def sign_aliyun_rpc(
    params: dict[str, Any],
    access_key_secret: str,
    http_method: str = "GET",
) -> tuple[str, str]:
    """Compute Aliyun RPC HMAC-SHA1 signature and return (signature, canonical_query)."""
    canonical_query = build_canonical_query(params)
    string_to_sign = (
        f"{http_method.upper()}&{percent_encode('/')}&{percent_encode(canonical_query)}"
    )
    signing_key = f"{access_key_secret}&".encode("utf-8")
    digest = hmac.new(signing_key, string_to_sign.encode("utf-8"), hashlib.sha1).digest()
    signature = base64.b64encode(digest).decode("ascii")
    return signature, canonical_query


def split_domain(fqdn: str, base_domain: str = "") -> tuple[str, str]:
    """Split a full domain name into (rr, apex_domain).

    Examples:
        'glasses.example.com' -> ('glasses', 'example.com')
        'a.b.example.com'     -> ('a.b', 'example.com')
        'example.com'         -> ('@', 'example.com')
        'sub.example.com.cn'  -> ('sub', 'example.com.cn')
    """
    clean_fqdn = fqdn.strip().rstrip(".").lower()
    if not clean_fqdn or "." not in clean_fqdn:
        raise ValueError(f"Invalid FQDN: {fqdn!r}")

    clean_base = base_domain.strip().rstrip(".").lower()
    if clean_base:
        if clean_fqdn == clean_base:
            return "@", clean_base
        suffix = "." + clean_base
        if clean_fqdn.endswith(suffix):
            return clean_fqdn[: -len(suffix)], clean_base
        raise ValueError(f"FQDN {clean_fqdn!r} does not belong to base domain {clean_base!r}")

    parts = clean_fqdn.split(".")
    if len(parts) >= 3 and ".".join(parts[-2:]) in TWO_PART_PUBLIC_SUFFIXES:
        apex_len = 3
    else:
        apex_len = 2

    if len(parts) <= apex_len:
        return "@", clean_fqdn
    rr = ".".join(parts[:-apex_len])
    apex = ".".join(parts[-apex_len:])
    return rr, apex


class AlidnsClient:
    """Minimal pure-Python Aliyun DNS RPC client using httpx (direct connection)."""

    def __init__(
        self,
        access_key_id: str,
        access_key_secret: str,
        *,
        endpoint: str = ALIDNS_ENDPOINT,
        timeout_s: float = 15.0,
        http_client: httpx.Client | None = None,
        timestamp_fn: Callable[[], str] | None = None,
        nonce_fn: Callable[[], str] | None = None,
    ) -> None:
        self.access_key_id = access_key_id.strip()
        self.access_key_secret = access_key_secret.strip()
        self.endpoint = endpoint.rstrip("/") + "/"
        self.timeout_s = timeout_s
        self._external_client = http_client
        self._timestamp_fn = timestamp_fn or (
            lambda: datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        )
        self._nonce_fn = nonce_fn or (lambda: uuid.uuid4().hex)

    def _build_signed_url(self, action: str, extra_params: dict[str, Any]) -> str:
        params: dict[str, Any] = {
            "Action": action,
            "Format": "JSON",
            "Version": ALIDNS_API_VERSION,
            "AccessKeyId": self.access_key_id,
            "SignatureMethod": "HMAC-SHA1",
            "Timestamp": self._timestamp_fn(),
            "SignatureVersion": "1.0",
            "SignatureNonce": self._nonce_fn(),
        }
        params.update(extra_params)
        signature, canonical_query = sign_aliyun_rpc(params, self.access_key_secret, "GET")
        return f"{self.endpoint}?{canonical_query}&Signature={percent_encode(signature)}"

    def _call(self, action: str, extra_params: dict[str, Any]) -> dict[str, Any]:
        url = self._build_signed_url(action, extra_params)
        try:
            if self._external_client is not None:
                resp = self._external_client.get(url)
            else:
                # Direct domestic API call: never depend on VPN/system proxy env vars.
                with httpx.Client(timeout=self.timeout_s, trust_env=False) as client:
                    resp = client.get(url)
        except httpx.TimeoutException as exc:
            raise AlidnsError(f"Request timed out calling {action}: {exc}", code="Timeout") from exc
        except httpx.HTTPError as exc:
            raise AlidnsError(f"HTTP transport error calling {action}: {exc}", code="NetworkError") from exc

        try:
            payload = resp.json()
        except ValueError as exc:
            raise AlidnsError(
                f"Invalid JSON from Aliyun DNS (HTTP {resp.status_code}): {resp.text[:200]}",
                code="InvalidResponse",
                status_code=resp.status_code,
            ) from exc

        if resp.status_code >= 400 or "Code" in payload:
            code = str(payload.get("Code") or f"HTTP_{resp.status_code}")
            msg = str(payload.get("Message") or resp.text[:200])
            req_id = str(payload.get("RequestId") or "")
            raise AlidnsError(
                msg,
                code=code,
                request_id=req_id,
                status_code=resp.status_code,
            )

        return payload

    def describe_subdomain_records(
        self,
        sub_domain: str,
        record_type: str = "AAAA",
    ) -> list[dict[str, Any]]:
        payload = self._call(
            "DescribeSubDomainRecords",
            {"SubDomain": sub_domain.strip().rstrip("."), "Type": record_type},
        )
        records = payload.get("DomainRecords", {}).get("Record", [])
        return records if isinstance(records, list) else []

    def add_domain_record(
        self,
        domain_name: str,
        rr: str,
        value: str,
        *,
        record_type: str = "AAAA",
        ttl: int = DEFAULT_TTL,
    ) -> str:
        payload = self._call(
            "AddDomainRecord",
            {
                "DomainName": domain_name,
                "RR": rr,
                "Type": record_type,
                "Value": value,
                "TTL": str(ttl),
            },
        )
        return str(payload.get("RecordId") or "")

    def update_domain_record(
        self,
        record_id: str,
        rr: str,
        value: str,
        *,
        record_type: str = "AAAA",
        ttl: int = DEFAULT_TTL,
    ) -> str:
        payload = self._call(
            "UpdateDomainRecord",
            {
                "RecordId": record_id,
                "RR": rr,
                "Type": record_type,
                "Value": value,
                "TTL": str(ttl),
            },
        )
        return str(payload.get("RecordId") or record_id)


def sync_aaaa_record(
    client: AlidnsClient,
    public_domain: str,
    local_ipv6: str,
    *,
    ttl: int = DEFAULT_TTL,
    base_domain: str = "",
) -> SyncResult:
    """Ensure Aliyun DNS AAAA record for public_domain matches local_ipv6."""
    parsed = is_usable_global_ipv6(local_ipv6)
    if parsed is None:
        raise ValueError(f"Refusing to publish non-global IPv6 address: {local_ipv6!r}")
    canonical_ipv6 = str(parsed)

    rr, apex_domain = split_domain(public_domain, base_domain=base_domain)
    existing = client.describe_subdomain_records(public_domain, record_type="AAAA")

    if not existing:
        record_id = client.add_domain_record(
            domain_name=apex_domain,
            rr=rr,
            value=canonical_ipv6,
            record_type="AAAA",
            ttl=ttl,
        )
        return SyncResult(
            action="added",
            domain=public_domain,
            ipv6=canonical_ipv6,
            record_id=record_id,
        )

    primary = existing[0]
    record_id = str(primary.get("RecordId") or "")
    current_raw = str(primary.get("Value") or "").strip()
    record_rr = str(primary.get("RR") or rr)

    current_canonical = current_raw
    try:
        current_canonical = str(ipaddress.IPv6Address(current_raw))
    except ValueError:
        pass

    if current_canonical == canonical_ipv6:
        return SyncResult(
            action="noop",
            domain=public_domain,
            ipv6=canonical_ipv6,
            record_id=record_id,
            previous_ipv6=current_canonical,
        )

    updated_id = client.update_domain_record(
        record_id=record_id,
        rr=record_rr,
        value=canonical_ipv6,
        record_type="AAAA",
        ttl=ttl,
    )
    return SyncResult(
        action="updated",
        domain=public_domain,
        ipv6=canonical_ipv6,
        record_id=updated_id,
        previous_ipv6=current_canonical,
    )


def check_public_dns_aaaa(domain: str) -> dict[str, Any]:
    """Resolve AAAA records for domain using system DNS."""
    result: dict[str, Any] = {
        "domain": domain,
        "resolved": False,
        "aaaa_records": [],
        "error": "",
    }
    try:
        infos = socket.getaddrinfo(domain, None, socket.AF_INET6, socket.SOCK_STREAM)
        records: list[str] = []
        for info in infos:
            ip_str = str(ipaddress.IPv6Address(info[4][0]))
            if ip_str not in records:
                records.append(ip_str)
        result["aaaa_records"] = records
        result["resolved"] = len(records) > 0
    except socket.gaierror as exc:
        result["error"] = str(exc)
    except OSError as exc:
        result["error"] = str(exc)
    return result


def load_ddns_config(env_file: Path | None = None) -> DdnsConfig:
    """Load DDNS settings from .env file (overridden by OS environment variables)."""
    if env_file is None:
        env_file = Path(__file__).resolve().parent.parent / ".env"

    file_values: dict[str, str] = {}
    if env_file.exists():
        raw_vals = dotenv_values(env_file)
        file_values = {k: v for k, v in raw_vals.items() if v is not None}

    def _get(key: str, default: str = "") -> str:
        env_val = os.environ.get(key)
        if env_val is not None and env_val != "":
            return env_val.strip()
        return str(file_values.get(key, default)).strip()

    raw_interval = _get("DDNS_INTERVAL_S", str(DEFAULT_INTERVAL_S))
    try:
        interval_s = max(30, int(raw_interval))
    except ValueError:
        interval_s = DEFAULT_INTERVAL_S

    raw_ttl = _get("DDNS_TTL", str(DEFAULT_TTL))
    try:
        ttl = max(600, int(raw_ttl))
    except ValueError:
        ttl = DEFAULT_TTL

    return DdnsConfig(
        public_domain=_get("PUBLIC_DOMAIN", DEFAULT_PUBLIC_DOMAIN) or DEFAULT_PUBLIC_DOMAIN,
        aliyun_access_key_id=_get("ALIYUN_ACCESS_KEY_ID", ""),
        aliyun_access_key_secret=_get("ALIYUN_ACCESS_KEY_SECRET", ""),
        ddns_interval_s=interval_s,
        ttl=ttl,
        base_domain=_get("PUBLIC_BASE_DOMAIN", ""),
        env_path=env_file,
    )


def _mask_key(key: str) -> str:
    if len(key) <= 8:
        return "****" if key else "(未配置)"
    return f"{key[:4]}****{key[-4:]}"


def _log(msg: str) -> None:
    ts = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{ts}] [DDNS] {msg}", flush=True)


def run_check_only(cfg: DdnsConfig, *, as_json: bool = False) -> int:
    """Inspect local IPv6, credentials, and DNS/clientHold status without mutating DNS."""
    candidates = detect_local_ipv6_candidates()
    best = candidates[0] if candidates else None
    dns_status = check_public_dns_aaaa(cfg.public_domain)

    alidns_records: list[str] | None = None
    alidns_error_code = ""
    alidns_hint = ""

    if cfg.has_credentials:
        client = AlidnsClient(cfg.aliyun_access_key_id, cfg.aliyun_access_key_secret)
        try:
            records = client.describe_subdomain_records(cfg.public_domain, record_type="AAAA")
            alidns_records = [str(r.get("Value", "")) for r in records if r.get("Value")]
        except AlidnsError as exc:
            alidns_error_code = exc.code
            alidns_hint = exc.chinese_hint(cfg.public_domain)

    report = {
        "public_domain": cfg.public_domain,
        "ddns_interval_s": cfg.ddns_interval_s,
        "has_credentials": cfg.has_credentials,
        "access_key_masked": _mask_key(cfg.aliyun_access_key_id),
        "local_ipv6": best.address if best else "",
        "local_ipv6_detail": {
            "interface": best.interface_alias,
            "prefix_origin": best.prefix_origin,
            "suffix_origin": best.suffix_origin,
            "tier_label": best.tier_label,
        }
        if best
        else None,
        "all_global_ipv6": [c.address for c in candidates],
        "dns_resolved": dns_status["resolved"],
        "dns_aaaa_records": dns_status["aaaa_records"],
        "dns_error": dns_status["error"],
        "alidns_records": alidns_records,
        "alidns_error_code": alidns_error_code,
        "ready_for_public_https": bool(
            best and cfg.has_credentials and dns_status["resolved"] and not alidns_error_code
        ),
    }

    if as_json:
        print(json.dumps(report, ensure_ascii=False, indent=2), flush=True)
        return 0 if best else 1

    print("=" * 64)
    print("XiaoLink 阿里云 IPv6 DDNS 状态检查 (--check-only)")
    print(f"目标域名     : {cfg.public_domain}")
    print(f"轮询间隔     : {cfg.ddns_interval_s} 秒")
    print(f"RAM Key 状态 : {'已配置 (' + _mask_key(cfg.aliyun_access_key_id) + ')' if cfg.has_credentials else '未配置（需填入 .env）'}")

    if best:
        print(
            f"选中本机IPv6 : {best.address} "
            f"[{best.tier_label}, 网卡={best.interface_alias}, "
            f"Prefix={best.prefix_origin}, Suffix={best.suffix_origin}]"
        )
        if len(candidates) > 1:
            others = ", ".join(f"{c.address}({c.tier_label})" for c in candidates[1:4])
            print(f"其他候选IPv6 : {others}")
    else:
        print("选中本机IPv6 : [未检测到可用公网 IPv6（2000::/3 Preferred）]")

    if dns_status["resolved"]:
        print(f"公网DNS解析  : 正常 -> {', '.join(dns_status['aaaa_records'])}")
        if best and best.address not in dns_status["aaaa_records"]:
            print("  [提示] 公网 AAAA 记录与本机当前 IPv6 不一致，运行 --once 即可自动更新。")
    else:
        print(f"公网DNS解析  : 未解析（NXDOMAIN / clientHold） [{dns_status['error']}]")
        print(
            "  [中文提示] 若域名刚注册且处于 clientHold（暂停解析），请先在阿里云「域名控制台」\n"
            "  完成个人实名认证；审核通过且在 .env 填入 RAM 子账号 Key 后，本脚本将自动写入 AAAA 记录。\n"
            "  配置说明见：docs/ALIYUN_RAM_SETUP.md"
        )

    if cfg.has_credentials:
        if alidns_error_code:
            print(f"阿里云API检测: 失败 ({alidns_error_code})")
            print(f"  {alidns_hint}")
        else:
            rec_text = ", ".join(alidns_records) if alidns_records else "(尚无 AAAA 记录，首次 --once 将自动创建)"
            print(f"阿里云API检测: 连通正常 -> 云端记录: {rec_text}")
    else:
        print("阿里云API检测: 跳过（尚未在 .env 配置 ALIYUN_ACCESS_KEY_ID / ALIYUN_ACCESS_KEY_SECRET）")
        print("  配置说明见：docs/ALIYUN_RAM_SETUP.md")

    print("=" * 64, flush=True)
    return 0 if best else 1


def sync_once(
    cfg: DdnsConfig,
    *,
    last_synced_ipv6: str | None = None,
    client: AlidnsClient | None = None,
) -> tuple[SyncResult | None, str | None]:
    """Check local IPv6 once and sync to Aliyun DNS only if changed (or not yet synced).

    Returns `(sync_result_or_none, updated_last_synced_ipv6)`. Never raises on transient errors.
    """
    if not cfg.has_credentials:
        return None, last_synced_ipv6

    best = detect_local_ipv6()
    if best is None:
        _log("[警告] 暂未检测到可用公网 IPv6（2000::/3 Preferred），将在下一周期重试。")
        return None, last_synced_ipv6

    if best.address == last_synced_ipv6:
        return None, last_synced_ipv6

    api = client or AlidnsClient(cfg.aliyun_access_key_id, cfg.aliyun_access_key_secret)
    try:
        res = sync_aaaa_record(
            api,
            cfg.public_domain,
            best.address,
            ttl=cfg.ttl,
            base_domain=cfg.base_domain,
        )
    except AlidnsError as exc:
        _log(f"[警告] 阿里云同步失败（将在下个周期重试）：{exc.chinese_hint(cfg.public_domain)}")
        return None, last_synced_ipv6
    except Exception as exc:
        _log(f"[警告] 意外错误（将在下个周期重试）：{exc}")
        return None, last_synced_ipv6

    if res.action == "added":
        _log(f"[成功] 已新建 AAAA 记录：{res.domain} -> {res.ipv6} ({best.tier_label})")
    elif res.action == "updated":
        _log(
            f"[成功] 已更新 AAAA 记录：{res.domain} {res.previous_ipv6} -> {res.ipv6} "
            f"({best.tier_label})"
        )
    else:
        _log(f"[已对齐] {res.domain} -> {res.ipv6} ({best.tier_label})")
    return res, res.ipv6


def run_once(cfg: DdnsConfig) -> int:
    """Perform a single DDNS sync cycle."""
    best = detect_local_ipv6()
    if best is None:
        _log("[错误] 未检测到可用的本机公网 IPv6 地址（2000::/3 Preferred），请检查校园网 IPv6 连接。")
        return 1

    if not cfg.has_credentials:
        _log(
            "[错误] .env 中未配置 ALIYUN_ACCESS_KEY_ID / ALIYUN_ACCESS_KEY_SECRET。\n"
            "  请按 docs/ALIYUN_RAM_SETUP.md 创建仅限 DNS 权限的阿里云 RAM 子账号并填入 .env。"
        )
        return 2

    client = AlidnsClient(cfg.aliyun_access_key_id, cfg.aliyun_access_key_secret)
    try:
        res = sync_aaaa_record(
            client,
            cfg.public_domain,
            best.address,
            ttl=cfg.ttl,
            base_domain=cfg.base_domain,
        )
    except AlidnsError as exc:
        _log(f"[错误] DDNS 同步失败：{exc.chinese_hint(cfg.public_domain)}")
        return 3
    except ValueError as exc:
        _log(f"[错误] 参数校验失败：{exc}")
        return 4

    if res.action == "added":
        _log(f"[成功] 已新建 AAAA 记录：{res.domain} -> {res.ipv6} (RecordId={res.record_id}, {best.tier_label})")
    elif res.action == "updated":
        _log(
            f"[成功] 已更新 AAAA 记录：{res.domain} {res.previous_ipv6} -> {res.ipv6} "
            f"(RecordId={res.record_id}, {best.tier_label})"
        )
    else:
        _log(f"[无需变更] {res.domain} 当前 AAAA 已为 {res.ipv6} ({best.tier_label})")
    return 0


def run_daemon(cfg: DdnsConfig) -> int:
    """Continuously watch local IPv6 and call Aliyun API only on startup or IPv6 change."""
    if not cfg.has_credentials:
        _log(
            "[错误] .env 中未配置 ALIYUN_ACCESS_KEY_ID / ALIYUN_ACCESS_KEY_SECRET，无法启动 DDNS 守护进程。\n"
            "  请按 docs/ALIYUN_RAM_SETUP.md 配置 RAM 子账号 Key 后重试。"
        )
        return 2

    stop_requested = False

    def _handle_stop(signum: int, _frame: Any) -> None:
        nonlocal stop_requested
        stop_requested = True
        _log(f"收到退出信号 ({signum})，正在优雅停止 DDNS 守护进程...")

    signal.signal(signal.SIGINT, _handle_stop)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, _handle_stop)

    client = AlidnsClient(cfg.aliyun_access_key_id, cfg.aliyun_access_key_secret)
    last_synced_ipv6: str | None = None

    _log(
        f"DDNS 守护进程已启动：域名={cfg.public_domain}，检测间隔={cfg.ddns_interval_s}s"
        "（仅启动时及本机 IPv6 变化时调用阿里云 API）"
    )

    while not stop_requested:
        best = detect_local_ipv6()
        if best is None:
            _log("[警告] 暂未检测到可用公网 IPv6（2000::/3 Preferred），将在下一周期重试。")
        elif best.address == last_synced_ipv6:
            # IPv6 unchanged since last successful sync: skip Aliyun API call.
            pass
        else:
            try:
                res = sync_aaaa_record(
                    client,
                    cfg.public_domain,
                    best.address,
                    ttl=cfg.ttl,
                    base_domain=cfg.base_domain,
                )
                last_synced_ipv6 = res.ipv6
                if res.action == "added":
                    _log(f"[成功] 已新建 AAAA 记录：{res.domain} -> {res.ipv6} ({best.tier_label})")
                elif res.action == "updated":
                    _log(
                        f"[成功] 已更新 AAAA 记录：{res.domain} {res.previous_ipv6} -> {res.ipv6} "
                        f"({best.tier_label})"
                    )
                else:
                    _log(f"[已对齐] {res.domain} -> {res.ipv6} ({best.tier_label})")
            except AlidnsError as exc:
                _log(f"[警告] 阿里云同步失败（将在下个周期重试）：{exc.chinese_hint(cfg.public_domain)}")
            except Exception as exc:
                _log(f"[警告] 意外错误（将在下个周期重试）：{exc}")

        # Interruptible sleep so Ctrl+C / stop signal exits cleanly within 0.5s
        deadline = time.monotonic() + cfg.ddns_interval_s
        while not stop_requested and time.monotonic() < deadline:
            remaining = deadline - time.monotonic()
            time.sleep(min(0.5, max(0.05, remaining)))

    _log("DDNS 守护进程已退出。")
    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Aliyun DNS IPv6 AAAA DDNS updater for XiaoLink Gateway"
    )
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--once", action="store_true", help="Sync AAAA record once and exit")
    mode.add_argument(
        "--check-only",
        action="store_true",
        help="Check local IPv6, credentials, and DNS/clientHold status without modifying DNS",
    )
    mode.add_argument(
        "--daemon",
        action="store_true",
        help="Continuously monitor IPv6 and update Aliyun DNS on startup or IPv6 change",
    )
    parser.add_argument("--env-file", type=Path, default=None, help="Path to .env file")
    parser.add_argument("--domain", type=str, default="", help="Override PUBLIC_DOMAIN")
    parser.add_argument("--interval", type=int, default=0, help="Override DDNS_INTERVAL_S")
    parser.add_argument("--json", action="store_true", help="Output JSON (for --check-only)")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    cfg = load_ddns_config(args.env_file)

    if args.domain or args.interval > 0:
        cfg = DdnsConfig(
            public_domain=args.domain.strip() or cfg.public_domain,
            aliyun_access_key_id=cfg.aliyun_access_key_id,
            aliyun_access_key_secret=cfg.aliyun_access_key_secret,
            ddns_interval_s=max(30, args.interval) if args.interval > 0 else cfg.ddns_interval_s,
            ttl=cfg.ttl,
            base_domain=cfg.base_domain,
            env_path=cfg.env_path,
        )

    if args.check_only:
        return run_check_only(cfg, as_json=args.json)
    if args.once:
        return run_once(cfg)
    return run_daemon(cfg)


if __name__ == "__main__":
    raise SystemExit(main())
