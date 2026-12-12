from __future__ import annotations

import contextlib
import ctypes
import json
import logging
import os
import re
import secrets
import sqlite3
import tempfile
import threading
import time
import uuid
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Literal

from app.config import BASE_DIR, Settings

logger = logging.getLogger(__name__)

RiskLevel = Literal["read_only", "safe_write", "high_risk"]
ConfirmationStatus = Literal[
    "pending", "approved", "executing", "rejected", "expired", "executed", "failed"
]

PUBLIC_LOCK_MESSAGE_ZH = "当前处于公网安全锁定模式，本地电脑操作仅限局域网或在面板开启。"
AGENT_DISABLED_MESSAGE_ZH = "本地 PC Agent 功能当前已关闭，请在 Web 控制台开启后再试。"

# Windows Known Folder GUIDs
_FOLDERID_DESKTOP = "{B4BFCC3A-DB2C-424C-B029-7FE99A87C641}"
_FOLDERID_DOWNLOADS = "{374DE290-123F-4565-9164-39C4925E467B}"

_SENSITIVE_DIR_NAMES: frozenset[str] = frozenset(
    {
        "windows",
        "program files",
        "program files (x86)",
        "programdata",
        "system32",
        "syswow64",
        "appdata",
        ".ssh",
        ".gnupg",
        ".aws",
        ".kube",
        "$recycle.bin",
        "system volume information",
    }
)

_SENSITIVE_ARG_KEYS: tuple[str, ...] = (
    "api_key",
    "apikey",
    "token",
    "secret",
    "password",
    "passwd",
    "authorization",
    "auth",
    "cookie",
)

_PUNCT_STRIP_RE = re.compile(r"[，。！？、,.!?；;：:…~～\s]+")

_WIN_RESERVED_DEVICE_NAMES: frozenset[str] = frozenset(
    {
        "con",
        "prn",
        "aux",
        "nul",
        *(f"com{i}" for i in range(1, 10)),
        *(f"lpt{i}" for i in range(1, 10)),
    }
)

_CONFIRM_CORE = (
    r"(?:确认执行|确认一下执行|确认删除|确认|执行吧|好的执行|好执行|执行|批准执行|批准|"
    r"同意执行|同意|确定执行|确定|就这样执行|开始执行|删吧|移入回收站|可以删|可以执行|准了)"
)
_CONFIRM_ZH_RE = re.compile(
    rf"^(?:嗯|恩|啊|哦|噢|好|好的|好嘞|好吧|行|行吧|可以|没问题|那|那就)*"
    rf"{_CONFIRM_CORE}(?:{_CONFIRM_CORE})?"
    r"(?:吧|啦|呀|啊|哦|呢|了|好的|谢谢)*$"
)
_CONFIRM_EN_RE = re.compile(
    r"^(?:(?:ok|okay|yes|yeah|yep|sure|alright)\s+)*"
    r"(?:confirm|confirmed|confirm\s+it|approve|approved|proceed|go\s+ahead|do\s+it|execute(?:\s+it)?)"
    r"(?:\s+(?:please|now))?$",
    re.IGNORECASE,
)

_CANCEL_CORE = (
    r"(?:取消执行|取消吧|取消|算了吧|算了|不要了|不要删了|不要删|不要执行|不要|"
    r"不用了|不用|别删了|别删|别执行|别动|别管了|停止执行|停止|放弃|拒绝|撤销|不做了|不执行了|还是算了)"
)
_CANCEL_ZH_RE = re.compile(
    rf"^(?:嗯|恩|啊|哦|噢|不|不了|先|还是|那|那就)*"
    rf"{_CANCEL_CORE}(?:{_CANCEL_CORE})?"
    r"(?:吧|啦|呀|啊|哦|呢|了|谢谢)*$"
)
_CANCEL_EN_RE = re.compile(
    r"^(?:(?:no|nope|nah|wait|stop)\s+)*"
    r"(?:cancel|abort|reject|stop|never\s*mind|don'?t(?:\s+(?:do\s+it|delete|execute))?|no)"
    r"(?:\s+(?:please|thanks|now))?$",
    re.IGNORECASE,
)


class PathSecurityError(PermissionError):
    """Raised when a path escapes the allowed sandbox or hits a protected location."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


def is_confirm_reply(text: str | None) -> bool:
    """Return True if *text* is a clean spoken confirmation for a pending high-risk action.

    Only meaningful when a session has an active PendingAction.
    """
    raw = (text or "").strip()
    if not raw or "?" in raw or "？" in raw:
        return False
    normalized = _PUNCT_STRIP_RE.sub(" ", raw).strip()
    if not normalized:
        return False
    compact = normalized.replace(" ", "")
    # Reject explicit negations / cancel words even if combined with "确认"/"执行".
    if any(neg in compact for neg in ("不要", "别", "取消", "算了", "拒绝", "不确认", "不执行")):
        return False
    if _CONFIRM_ZH_RE.match(compact):
        return True
    if _CONFIRM_EN_RE.match(normalized):
        return True
    return False


def is_cancel_reply(text: str | None) -> bool:
    """Return True if *text* is a clean spoken cancellation for a pending high-risk action.

    Only meaningful when a session has an active PendingAction.
    """
    raw = (text or "").strip()
    if not raw or "?" in raw or "？" in raw:
        return False
    normalized = _PUNCT_STRIP_RE.sub(" ", raw).strip()
    if not normalized:
        return False
    compact = normalized.replace(" ", "")
    if _CANCEL_ZH_RE.match(compact):
        return True
    if _CANCEL_EN_RE.match(normalized):
        return True
    return False


def check_public_allowed(
    is_public: bool,
    settings: Settings | None = None,
    *,
    pc_agent_enabled: bool | None = None,
    pc_agent_allow_public: bool | None = None,
) -> tuple[bool, str]:
    """Check whether PC Agent execution is permitted for the request origin.

    Returns ``(allowed, message)``. When blocked, *message* is a spoken-friendly
    Chinese refusal string.
    """
    enabled = (
        pc_agent_enabled
        if pc_agent_enabled is not None
        else (settings.pc_agent_enabled if settings is not None else True)
    )
    if not enabled:
        return False, AGENT_DISABLED_MESSAGE_ZH

    allow_pub = (
        pc_agent_allow_public
        if pc_agent_allow_public is not None
        else (settings.pc_agent_allow_public if settings is not None else True)
    )
    if is_public and not allow_pub:
        return False, PUBLIC_LOCK_MESSAGE_ZH

    return True, ""


def redact_sensitive_data(obj: Any) -> Any:
    """Recursively redact secret-like keys before writing arguments to audit logs."""
    if isinstance(obj, dict):
        cleaned: dict[str, Any] = {}
        for k, v in obj.items():
            key_lower = str(k).lower()
            if any(tok in key_lower for tok in _SENSITIVE_ARG_KEYS):
                cleaned[str(k)] = "***REDACTED***"
            else:
                cleaned[str(k)] = redact_sensitive_data(v)
        return cleaned
    if isinstance(obj, list):
        return [redact_sensitive_data(item) for item in obj]
    return obj


# ---------------------------------------------------------------------------
# Windows Known Folder discovery (Desktop / Downloads incl. OneDrive redirect)
# ---------------------------------------------------------------------------


class _GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", ctypes.c_uint32),
        ("Data2", ctypes.c_uint16),
        ("Data3", ctypes.c_uint16),
        ("Data4", ctypes.c_ubyte * 8),
    ]

    @classmethod
    def from_uuid(cls, value: uuid.UUID) -> _GUID:
        d4 = (ctypes.c_ubyte * 8)(*value.bytes[8:])
        return cls(
            value.time_low,
            value.time_mid,
            value.time_hi_version,
            d4,
        )


def _get_windows_known_folder(guid_str: str) -> Path | None:
    """Resolve a Windows Known Folder via SHGetKnownFolderPath (supports OneDrive redirect)."""
    if os.name != "nt":
        return None
    try:
        guid = _GUID.from_uuid(uuid.UUID(guid_str))
        shell32 = ctypes.windll.shell32  # type: ignore[attr-defined]
        ole32 = ctypes.windll.ole32  # type: ignore[attr-defined]
        shell32.SHGetKnownFolderPath.argtypes = [
            ctypes.POINTER(_GUID),
            ctypes.c_uint32,
            ctypes.c_void_p,
            ctypes.POINTER(ctypes.c_void_p),
        ]
        shell32.SHGetKnownFolderPath.restype = ctypes.c_long
        ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]
        ole32.CoTaskMemFree.restype = None

        ptr = ctypes.c_void_p()
        hr = shell32.SHGetKnownFolderPath(ctypes.byref(guid), 0, None, ctypes.byref(ptr))
        if hr == 0 and ptr.value:
            try:
                folder_str = ctypes.wstring_at(ptr.value)
                if folder_str:
                    return Path(folder_str)
            finally:
                ole32.CoTaskMemFree(ptr)
    except Exception:
        return None
    return None


def _get_windows_registry_folder(value_name: str) -> Path | None:
    """Fallback lookup via HKCU User Shell Folders registry key."""
    if os.name != "nt":
        return None
    try:
        import winreg  # type: ignore[import-not-found]

        subkey = r"Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders"
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, subkey) as key:
            raw, _ = winreg.QueryValueEx(key, value_name)
        if isinstance(raw, str) and raw.strip():
            expanded = os.path.expandvars(raw.strip())
            return Path(expanded)
    except Exception:
        return None
    return None


def discover_default_user_folders(data_path: Path | None = None) -> dict[str, Path]:
    """Discover the current user's Desktop (incl. OneDrive), Downloads, and agent workspace."""
    home = Path.home()

    # Desktop: Known Folder API -> Registry -> OneDrive/Desktop -> ~/Desktop
    desktop = (
        _get_windows_known_folder(_FOLDERID_DESKTOP)
        or _get_windows_registry_folder("Desktop")
    )
    if desktop is None:
        onedrive_desktop = home / "OneDrive" / "Desktop"
        if onedrive_desktop.exists() and not (home / "Desktop").exists():
            desktop = onedrive_desktop
        else:
            desktop = home / "Desktop"

    # Downloads: Known Folder API -> Registry -> ~/Downloads
    downloads = (
        _get_windows_known_folder(_FOLDERID_DOWNLOADS)
        or _get_windows_registry_folder(_FOLDERID_DOWNLOADS)
        or (home / "Downloads")
    )

    workspace = (data_path or (BASE_DIR / "data")) / "agent_workspace"
    return {
        "desktop": desktop,
        "downloads": downloads,
        "workspace": workspace,
    }


def _parse_extra_dirs(raw: str | list[Path | str] | None) -> list[Path]:
    if not raw:
        return []
    if isinstance(raw, list):
        items = [str(p).strip().strip('"').strip("'") for p in raw]
    else:
        items = [
            seg.strip().strip('"').strip("'")
            for seg in re.split(r"[;\r\n,]+", str(raw))
        ]
    out: list[Path] = []
    for item in items:
        if not item:
            continue
        out.append(Path(os.path.expandvars(item)).expanduser())
    return out


def _is_temp_sandbox_path(path: Path) -> bool:
    """Return True if *path* lives strictly beneath the OS temp directory.

    Allows pytest ``tmp_path`` fixtures (which reside under ``AppData\\Local\\Temp`` on Windows)
    to function as explicit test sandboxes without weakening protection on ``AppData`` itself.
    """
    try:
        temp_root = Path(tempfile.gettempdir()).resolve()
        resolved = path.resolve(strict=False)
        return resolved != temp_root and resolved.is_relative_to(temp_root)
    except Exception:
        return False


def _is_sensitive_root(path: Path) -> bool:
    """Return True if *path* must never be registered as an allowed sandbox root."""
    try:
        resolved = path.resolve(strict=False)
    except Exception:
        return True
    # Reject filesystem roots (e.g. C:\ or /)
    if resolved == resolved.parent:
        return True

    in_temp = _is_temp_sandbox_path(resolved)
    temp_root = Path(tempfile.gettempdir()).resolve() if in_temp else None
    parts_to_check = (
        resolved.relative_to(temp_root).parts if (in_temp and temp_root is not None) else resolved.parts
    )
    for part in parts_to_check:
        if part.lower() in _SENSITIVE_DIR_NAMES:
            return True
    return False


def _has_ntfs_ads(raw_str: str) -> bool:
    """Detect NTFS Alternate Data Streams (e.g. file.txt:secret) while permitting drive C:\\."""
    cleaned = raw_str.replace("/", "\\")
    # Strip leading drive letter prefix like C:
    if len(cleaned) >= 2 and cleaned[0].isalpha() and cleaned[1] == ":":
        rest = cleaned[2:]
    else:
        rest = cleaned
    return ":" in rest


def _normalize_win_link_target(raw_target: str) -> Path:
    """Normalize Windows \\\\?\\ or \\??\\ drive prefixes returned by os.readlink on junctions."""
    s = raw_target
    for prefix in ("\\\\?\\", "\\??\\", "//?/"):
        if s.startswith(prefix):
            rest = s[len(prefix) :]
            if len(rest) >= 2 and rest[0].isalpha() and rest[1] == ":":
                s = rest
                break
    return Path(s)


def _has_windows_reserved_device_name(path: Path) -> bool:
    for part in path.parts:
        # Skip drive/root anchor (e.g. 'C:\\' or '/')
        if not part or part.endswith(":") or part.endswith("\\") or part.endswith("/"):
            continue
        stem = part.split(".", 1)[0].strip().lower()
        if stem in _WIN_RESERVED_DEVICE_NAMES:
            return True
    return False


def _is_symlink_or_junction(path: Path) -> bool:
    try:
        if path.is_symlink():
            return True
    except OSError:
        pass
    is_junction = getattr(os.path, "isjunction", None)
    if callable(is_junction):
        try:
            if is_junction(path):
                return True
        except OSError:
            pass
    return False


class PathSandbox:
    """Strict whitelist path validator with traversal, symlink, and sensitive-dir defenses."""

    _ALIAS_MAP: dict[str, str] = {
        "desktop": "desktop",
        "桌面": "desktop",
        "downloads": "downloads",
        "download": "downloads",
        "下载": "downloads",
        "下载目录": "downloads",
        "workspace": "workspace",
        "agent_workspace": "workspace",
        "工作区": "workspace",
    }

    def __init__(
        self,
        settings: Settings | None = None,
        *,
        allowed_roots: list[Path | str] | None = None,
        folder_aliases: dict[str, Path | str] | None = None,
        data_path: Path | None = None,
        extra_allowed_dirs: str | list[Path | str] | None = None,
        create_workspace: bool = True,
    ) -> None:
        self._settings = settings
        self._data_path = data_path or (settings.data_path if settings is not None else BASE_DIR / "data")
        self._explicit_roots_mode = allowed_roots is not None or folder_aliases is not None
        self._extra_allowed_dirs = extra_allowed_dirs
        self._base_aliases: dict[str, Path] = {}
        self._base_roots: list[Path] = []

        if self._explicit_roots_mode:
            if folder_aliases:
                for alias, raw_dir in folder_aliases.items():
                    resolved = Path(raw_dir).expanduser().resolve(strict=False)
                    if _is_sensitive_root(resolved):
                        logger.warning("Ignoring sensitive alias root: %s", resolved)
                        continue
                    self._base_aliases[alias.strip().lower()] = resolved
                    if resolved not in self._base_roots:
                        self._base_roots.append(resolved)
            if allowed_roots:
                for raw_dir in allowed_roots:
                    resolved = Path(raw_dir).expanduser().resolve(strict=False)
                    if _is_sensitive_root(resolved):
                        logger.warning("Ignoring sensitive allowed root: %s", resolved)
                        continue
                    if resolved not in self._base_roots:
                        self._base_roots.append(resolved)
            if "workspace" not in self._base_aliases and self._base_roots:
                self._base_aliases["workspace"] = self._base_roots[0]
            if "desktop" not in self._base_aliases and self._base_roots:
                self._base_aliases["desktop"] = self._base_roots[0]
        else:
            discovered = discover_default_user_folders(self._data_path)
            if create_workspace:
                try:
                    discovered["workspace"].mkdir(parents=True, exist_ok=True)
                except OSError as exc:
                    logger.warning("Could not create agent workspace dir: %s", exc)
            for alias, raw_dir in discovered.items():
                resolved = raw_dir.expanduser().resolve(strict=False)
                if _is_sensitive_root(resolved):
                    logger.warning("Ignoring sensitive discovered root: %s", resolved)
                    continue
                self._base_aliases[alias] = resolved
                if resolved not in self._base_roots:
                    self._base_roots.append(resolved)
            # Also allow local ~/Desktop if OneDrive redirected Desktop differs and ~/Desktop exists
            local_desktop = (Path.home() / "Desktop").resolve(strict=False)
            if (
                local_desktop.exists()
                and local_desktop not in self._base_roots
                and not _is_sensitive_root(local_desktop)
            ):
                self._base_roots.append(local_desktop)

    def get_all_roots(self) -> list[Path]:
        """Return all currently allowed resolved root directories (including dynamic settings)."""
        roots: list[Path] = list(self._base_roots)
        extra_sources: list[Path] = []
        if self._extra_allowed_dirs is not None:
            extra_sources.extend(_parse_extra_dirs(self._extra_allowed_dirs))
        elif self._settings is not None and self._settings.pc_agent_allowed_dirs:
            extra_sources.extend(_parse_extra_dirs(self._settings.pc_agent_allowed_dirs))

        for candidate in extra_sources:
            resolved = candidate.resolve(strict=False)
            if _is_sensitive_root(resolved):
                logger.warning("Refused sensitive PC_AGENT_ALLOWED_DIRS entry: %s", resolved)
                continue
            if resolved not in roots:
                roots.append(resolved)
        return roots

    def get_folder_aliases(self) -> dict[str, Path]:
        return dict(self._base_aliases)

    def describe_roots(self) -> dict[str, Any]:
        return {
            "aliases": {k: str(v) for k, v in self._base_aliases.items()},
            "allowed_roots": [str(r) for r in self.get_all_roots()],
        }

    def _find_matching_root(self, resolved: Path, roots: list[Path]) -> Path | None:
        for root in roots:
            try:
                if resolved.is_relative_to(root):
                    return root
            except ValueError:
                continue
        return None

    def _check_sensitive_relative(self, resolved: Path, matched_root: Path) -> None:
        # Check every relative path segment beneath the allowed root
        try:
            rel_parts = resolved.relative_to(matched_root).parts
        except ValueError as exc:
            raise PathSecurityError("path_escape", "路径超出允许的白名单目录范围。") from exc

        for part in rel_parts:
            if part.lower() in _SENSITIVE_DIR_NAMES:
                raise PathSecurityError(
                    "sensitive_path",
                    f"禁止访问系统或敏感目录：{part}",
                )

        # Also check absolute parts unless the root itself is an OS temp sandbox
        in_temp = _is_temp_sandbox_path(matched_root)
        temp_root = Path(tempfile.gettempdir()).resolve() if in_temp else None
        abs_parts = (
            resolved.relative_to(temp_root).parts
            if (in_temp and temp_root is not None and resolved.is_relative_to(temp_root))
            else resolved.parts
        )
        for part in abs_parts:
            if part.lower() in _SENSITIVE_DIR_NAMES:
                raise PathSecurityError(
                    "sensitive_path",
                    f"禁止访问系统或敏感目录：{part}",
                )

    def _check_symlinks_in_chain(self, candidate: Path, roots: list[Path]) -> None:
        """Inspect candidate and existing parents for symlinks/junctions escaping the sandbox."""
        # Collect candidate and its parents down to the deepest allowed root
        to_inspect: list[Path] = [candidate]
        for parent in candidate.parents:
            to_inspect.append(parent)
            if parent in roots:
                break

        for node in to_inspect:
            if not _is_symlink_or_junction(node):
                continue
            # Check both resolved target AND raw readlink (catches dangling symlinks & junctions)
            try:
                raw_link = _normalize_win_link_target(os.readlink(node))
                if not raw_link.is_absolute():
                    link_target = (node.parent / raw_link).resolve(strict=False)
                else:
                    link_target = raw_link.resolve(strict=False)
            except OSError:
                link_target = node.resolve(strict=False)

            matched = self._find_matching_root(link_target, roots)
            if matched is None:
                raise PathSecurityError(
                    "symlink_escape",
                    "检测到符号链接或目录联接指向白名单目录之外，已拦截操作。",
                )
            self._check_sensitive_relative(link_target, matched)

    def resolve_folder(self, folder: str = "desktop") -> Path:
        """Resolve a named folder alias ('desktop', 'downloads', 'workspace') or sandboxed dir path."""
        key = (folder or "desktop").strip()
        canonical = self._ALIAS_MAP.get(key.lower())
        if canonical and canonical in self._base_aliases:
            target = self._base_aliases[canonical]
            return self.resolve_path(target, must_exist=False, allow_dir=True)
        return self.resolve_path(key, must_exist=False, allow_dir=True)

    def resolve_path(
        self,
        raw_path: str | Path,
        *,
        base_folder: str | None = None,
        must_exist: bool = False,
        allow_dir: bool = True,
    ) -> Path:
        """Resolve and strictly validate *raw_path* against the whitelist sandbox."""
        if raw_path is None:
            raise PathSecurityError("invalid_path", "路径不能为空。")

        raw_str = str(raw_path).strip()
        if not raw_str:
            raise PathSecurityError("invalid_path", "路径不能为空。")
        if "\x00" in raw_str:
            raise PathSecurityError("invalid_path", "路径包含非法空字符。")
        if raw_str.startswith("\\\\") or raw_str.startswith("//"):
            raise PathSecurityError("path_escape", "禁止访问网络共享或 Windows 设备路径。")
        if _has_ntfs_ads(raw_str):
            raise PathSecurityError("invalid_path", "禁止访问 NTFS 备用数据流路径。")

        roots = self.get_all_roots()
        if not roots:
            raise PathSecurityError("path_escape", "当前没有配置任何允许访问的白名单目录。")

        # Direct alias match (e.g. "desktop", "桌面")
        canonical = self._ALIAS_MAP.get(raw_str.lower())
        if canonical and canonical in self._base_aliases:
            candidate = self._base_aliases[canonical]
        else:
            # Check alias prefix like "desktop/report.pdf" or "桌面\\a.txt"
            norm_slashes = raw_str.replace("\\", "/")
            first_seg, sep, rest = norm_slashes.partition("/")
            prefix_alias = self._ALIAS_MAP.get(first_seg.lower()) if sep else None
            if prefix_alias and prefix_alias in self._base_aliases:
                candidate = self._base_aliases[prefix_alias] / rest
            else:
                p = Path(os.path.expandvars(raw_str)).expanduser()
                if not p.is_absolute():
                    if base_folder:
                        base_dir = self.resolve_folder(base_folder)
                    else:
                        base_dir = self._base_aliases.get("workspace") or roots[0]
                    candidate = base_dir / p
                else:
                    candidate = p

        # Explicitly catch Windows drive-relative paths like "C:foo" (has drive but not absolute)
        if candidate.drive and not candidate.is_absolute():
            raise PathSecurityError("invalid_path", "禁止使用驱动器相对路径。")
        if _has_windows_reserved_device_name(candidate):
            raise PathSecurityError("invalid_path", "禁止使用 Windows 系统保留设备名作为路径。")

        # Inspect symlink / junction chain BEFORE final resolve
        self._check_symlinks_in_chain(candidate, roots)

        try:
            resolved = candidate.resolve(strict=False)
        except OSError as exc:
            raise PathSecurityError("invalid_path", f"无法解析路径：{exc}") from exc

        # Detect raw '..' traversal escape specifically for clearer error code
        matched_root = self._find_matching_root(resolved, roots)
        if matched_root is None:
            # Check if the rejected path hits a known sensitive system dir for a clear message
            in_temp = _is_temp_sandbox_path(resolved)
            temp_root = Path(tempfile.gettempdir()).resolve() if in_temp else None
            parts_to_check = (
                resolved.relative_to(temp_root).parts
                if (in_temp and temp_root is not None)
                else resolved.parts
            )
            for part in parts_to_check:
                if part.lower() in _SENSITIVE_DIR_NAMES:
                    raise PathSecurityError(
                        "sensitive_path",
                        f"禁止访问系统或敏感目录：{part}",
                    )
            raise PathSecurityError(
                "path_escape",
                "路径超出允许的白名单目录范围（仅允许访问桌面、下载、工作区及配置白名单目录）。",
            )

        self._check_sensitive_relative(resolved, matched_root)

        if must_exist and not resolved.exists():
            raise FileNotFoundError(f"找不到指定文件或目录：{resolved.name}")
        if not allow_dir and resolved.exists() and resolved.is_dir():
            raise IsADirectoryError(f"指定路径是目录而非文件：{resolved.name}")

        return resolved

    def is_path_allowed(self, raw_path: str | Path, *, base_folder: str | None = None) -> bool:
        try:
            self.resolve_path(raw_path, base_folder=base_folder, must_exist=False, allow_dir=True)
            return True
        except (PathSecurityError, OSError):
            return False


# ---------------------------------------------------------------------------
# SQLite Audit Log (data/assistant.db -> agent_audit_log)
# ---------------------------------------------------------------------------


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")


class AgentAuditLogger:
    """Thread-safe SQLite audit logger storing all PC Agent operations in data/assistant.db."""

    def __init__(self, db_path: Path) -> None:
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=5.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA busy_timeout=5000;")
        return conn

    def _init_db(self) -> None:
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    conn.execute(
                        """
                        CREATE TABLE IF NOT EXISTS agent_audit_log (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            created_at TEXT NOT NULL,
                            session_id TEXT NOT NULL,
                            tool_name TEXT NOT NULL,
                            risk TEXT NOT NULL,
                            status TEXT NOT NULL,
                            is_public INTEGER NOT NULL DEFAULT 0,
                            confirmation_id TEXT NOT NULL DEFAULT '',
                            arguments_json TEXT NOT NULL DEFAULT '{}',
                            summary TEXT NOT NULL DEFAULT '',
                            undo_json TEXT NOT NULL DEFAULT '',
                            error TEXT NOT NULL DEFAULT ''
                        )
                        """
                    )
                    conn.execute(
                        "CREATE INDEX IF NOT EXISTS idx_agent_audit_created_at "
                        "ON agent_audit_log(created_at DESC)"
                    )

    def log(
        self,
        *,
        session_id: str,
        tool_name: str,
        risk: str,
        status: str,
        is_public: bool = False,
        confirmation_id: str = "",
        arguments: dict[str, Any] | None = None,
        summary: str = "",
        undo_info: Any = None,
        error: str = "",
    ) -> int:
        args_json = json.dumps(redact_sensitive_data(arguments or {}), ensure_ascii=False)
        undo_json = json.dumps(undo_info, ensure_ascii=False) if undo_info else ""
        created_at = _utc_now_iso()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    cur = conn.execute(
                        """
                        INSERT INTO agent_audit_log (
                            created_at, session_id, tool_name, risk, status,
                            is_public, confirmation_id, arguments_json, summary, undo_json, error
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        (
                            created_at,
                            session_id,
                            tool_name,
                            risk,
                            status,
                            1 if is_public else 0,
                            confirmation_id,
                            args_json,
                            summary,
                            undo_json,
                            error,
                        ),
                    )
                    return int(cur.lastrowid or 0)

    def list_recent(
        self,
        limit: int = 50,
        *,
        tool_name: str | None = None,
        status: str | None = None,
    ) -> list[dict[str, Any]]:
        clamped = max(1, min(int(limit), 500))
        clauses: list[str] = []
        params: list[Any] = []
        if tool_name:
            clauses.append("tool_name = ?")
            params.append(tool_name)
        if status:
            clauses.append("status = ?")
            params.append(status)
        where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
        params.append(clamped)

        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                rows = conn.execute(
                    f"""
                    SELECT id, created_at, session_id, tool_name, risk, status,
                           is_public, confirmation_id, arguments_json, summary, undo_json, error
                    FROM agent_audit_log
                    {where}
                    ORDER BY id DESC
                    LIMIT ?
                    """,
                    params,
                ).fetchall()

        results: list[dict[str, Any]] = []
        for row in rows:
            try:
                parsed_args = json.loads(row["arguments_json"]) if row["arguments_json"] else {}
            except json.JSONDecodeError:
                parsed_args = {}
            try:
                parsed_undo = json.loads(row["undo_json"]) if row["undo_json"] else None
            except json.JSONDecodeError:
                parsed_undo = None
            results.append(
                {
                    "id": row["id"],
                    "created_at": row["created_at"],
                    "session_id": row["session_id"],
                    "tool_name": row["tool_name"],
                    "risk": row["risk"],
                    "status": row["status"],
                    "is_public": bool(row["is_public"]),
                    "confirmation_id": row["confirmation_id"],
                    "arguments": parsed_args,
                    "summary": row["summary"],
                    "undo_info": parsed_undo,
                    "error": row["error"],
                }
            )
        return results


# ---------------------------------------------------------------------------
# High-Risk Pending Action Queue & ConfirmationManager
# ---------------------------------------------------------------------------


@dataclass
class PendingAction:
    action_id: str
    session_id: str
    tool_name: str
    arguments: dict[str, Any]
    summary_zh: str
    created_at: float
    status: ConfirmationStatus = "pending"
    expires_at: float = 0.0
    resolved_at: float | None = None
    resolution_note: str = ""
    is_public: bool = False
    extra: dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return {
            "action_id": self.action_id,
            "session_id": self.session_id,
            "tool_name": self.tool_name,
            "arguments": redact_sensitive_data(self.arguments),
            "summary_zh": self.summary_zh,
            "created_at": self.created_at,
            "expires_at": self.expires_at,
            "status": self.status,
            "resolved_at": self.resolved_at,
            "resolution_note": self.resolution_note,
            "is_public": self.is_public,
        }


class ConfirmationManager:
    """Manages TTL-bounded pending high-risk actions awaiting voice or Web UI approval."""

    def __init__(
        self,
        settings: Settings | None = None,
        *,
        ttl_s: int | None = None,
        db_path: Path | None = None,
        audit_logger: AgentAuditLogger | None = None,
        now_fn: Callable[[], float] | None = None,
    ) -> None:
        self._settings = settings
        self._ttl_override = ttl_s
        self._now_fn = now_fn or time.time
        self._lock = threading.Lock()
        self._actions: dict[str, PendingAction] = {}

        if audit_logger is not None:
            self.audit_logger = audit_logger
        elif db_path is not None:
            self.audit_logger = AgentAuditLogger(db_path)
        elif settings is not None:
            self.audit_logger = AgentAuditLogger(settings.data_path / "assistant.db")
        else:
            self.audit_logger = None

    @property
    def ttl_s(self) -> int:
        if self._ttl_override is not None:
            return max(1, int(self._ttl_override))
        if self._settings is not None:
            return max(1, int(self._settings.pc_agent_confirm_ttl_s))
        return 120

    def check_public_allowed(self, is_public: bool) -> tuple[bool, str]:
        return check_public_allowed(is_public, self._settings)

    def create(
        self,
        session_id: str,
        tool_name: str,
        arguments: dict[str, Any],
        summary_zh: str,
        *,
        is_public: bool = False,
    ) -> PendingAction:
        now = self._now_fn()
        self.expire(now=now)
        action_id = f"act_{secrets.token_hex(6)}"
        action = PendingAction(
            action_id=action_id,
            session_id=session_id,
            tool_name=tool_name,
            arguments=dict(arguments),
            summary_zh=summary_zh,
            created_at=now,
            expires_at=now + self.ttl_s,
            status="pending",
            is_public=is_public,
        )
        with self._lock:
            self._actions[action_id] = action
        if self.audit_logger is not None:
            self.audit_logger.log(
                session_id=session_id,
                tool_name=tool_name,
                risk="high_risk",
                status="pending_confirmation",
                is_public=is_public,
                confirmation_id=action_id,
                arguments=arguments,
                summary=summary_zh,
            )
        return action

    def _expire_locked(self, ts: float) -> list[PendingAction]:
        expired_now: list[PendingAction] = []
        for action in self._actions.values():
            if action.status == "pending" and ts >= action.expires_at:
                action.status = "expired"
                action.resolved_at = ts
                action.resolution_note = "ttl_expired"
                expired_now.append(action)
        return expired_now

    def _audit_expired(self, expired_now: list[PendingAction]) -> None:
        if self.audit_logger is None or not expired_now:
            return
        for action in expired_now:
            self.audit_logger.log(
                session_id=action.session_id,
                tool_name=action.tool_name,
                risk="high_risk",
                status="expired",
                is_public=action.is_public,
                confirmation_id=action.action_id,
                arguments=action.arguments,
                summary=action.summary_zh,
            )

    def expire(self, now: float | None = None) -> list[PendingAction]:
        ts = self._now_fn() if now is None else now
        with self._lock:
            expired_now = self._expire_locked(ts)
        self._audit_expired(expired_now)
        return expired_now

    def get(self, action_id: str) -> PendingAction | None:
        self.expire()
        with self._lock:
            return self._actions.get(action_id)

    def get_pending_for_session(self, session_id: str) -> PendingAction | None:
        self.expire()
        with self._lock:
            matches = [
                a
                for a in self._actions.values()
                if a.session_id == session_id and a.status == "pending"
            ]
        if not matches:
            return None
        matches.sort(key=lambda a: a.created_at, reverse=True)
        return matches[0]

    def list_pending(self, session_id: str | None = None) -> list[PendingAction]:
        self.expire()
        with self._lock:
            items = [
                a
                for a in self._actions.values()
                if a.status == "pending" and (session_id is None or a.session_id == session_id)
            ]
        items.sort(key=lambda a: a.created_at, reverse=True)
        return items

    def approve(self, action_id: str, *, note: str = "") -> PendingAction:
        now = self._now_fn()
        self.expire(now=now)
        with self._lock:
            action = self._actions.get(action_id)
            if action is None:
                raise KeyError(f"Unknown confirmation action_id: {action_id}")
            if action.status != "pending":
                raise ValueError(
                    f"Action {action_id} cannot be approved in status '{action.status}'"
                )
            action.status = "approved"
            action.resolved_at = now
            action.resolution_note = note or "approved"
        if self.audit_logger is not None:
            self.audit_logger.log(
                session_id=action.session_id,
                tool_name=action.tool_name,
                risk="high_risk",
                status="approved",
                is_public=action.is_public,
                confirmation_id=action.action_id,
                arguments=action.arguments,
                summary=action.summary_zh,
            )
        return action

    def reject(self, action_id: str, *, reason: str = "") -> PendingAction:
        now = self._now_fn()
        self.expire(now=now)
        with self._lock:
            action = self._actions.get(action_id)
            if action is None:
                raise KeyError(f"Unknown confirmation action_id: {action_id}")
            if action.status != "pending":
                raise ValueError(
                    f"Action {action_id} cannot be rejected in status '{action.status}'"
                )
            action.status = "rejected"
            action.resolved_at = now
            action.resolution_note = reason or "rejected"
        if self.audit_logger is not None:
            self.audit_logger.log(
                session_id=action.session_id,
                tool_name=action.tool_name,
                risk="high_risk",
                status="rejected",
                is_public=action.is_public,
                confirmation_id=action.action_id,
                arguments=action.arguments,
                summary=action.summary_zh,
            )
        return action

    def claim_for_execution(
        self,
        action_id: str,
        *,
        note: str = "",
    ) -> tuple[PendingAction | None, str]:
        """Atomically transition a pending/approved action into 'executing' under lock.

        Prevents double-execution races when voice + Web UI or double-clicks confirm concurrently.
        Returns ``(action, status_code)`` where ``status_code`` is one of:
        ``"ok"``, ``"not_found"``, ``"expired"``, ``"rejected"``,
        ``"already_executing"``, ``"already_resolved"``.
        """
        now = self._now_fn()
        was_pending = False
        with self._lock:
            expired_now = self._expire_locked(now)
            action = self._actions.get(action_id)
            if action is None:
                status_code = "not_found"
            elif action.status == "expired":
                status_code = "expired"
            elif action.status == "rejected":
                status_code = "rejected"
            elif action.status == "executing":
                status_code = "already_executing"
            elif action.status in ("executed", "failed"):
                status_code = "already_resolved"
            else:
                was_pending = action.status == "pending"
                action.status = "executing"
                action.resolved_at = now
                action.resolution_note = note or "executing"
                status_code = "ok"

        self._audit_expired(expired_now)
        if status_code == "ok" and was_pending and action is not None and self.audit_logger is not None:
            self.audit_logger.log(
                session_id=action.session_id,
                tool_name=action.tool_name,
                risk="high_risk",
                status="approved",
                is_public=action.is_public,
                confirmation_id=action.action_id,
                arguments=action.arguments,
                summary=action.summary_zh,
            )
        return action, status_code

    def mark_executed(
        self,
        action_id: str,
        *,
        ok: bool = True,
        note: str = "",
    ) -> PendingAction | None:
        now = self._now_fn()
        with self._lock:
            action = self._actions.get(action_id)
            if action is None:
                return None
            action.status = "executed" if ok else "failed"
            action.resolved_at = now
            if note:
                action.resolution_note = note
            return action
