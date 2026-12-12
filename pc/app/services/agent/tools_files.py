from __future__ import annotations

import asyncio
import csv
import fnmatch
import io
import json
import logging
import os
import shutil
from collections.abc import Callable
from datetime import datetime
from pathlib import Path
from typing import Any

from send2trash import send2trash as _default_send2trash

from app.services.agent.guardrails import (
    PathSandbox,
    PathSecurityError,
    RiskLevel,
    _is_symlink_or_junction,
)
from app.services.agent.registry import ToolSpec

logger = logging.getLogger(__name__)

# Module-level alias so tests can monkeypatch `app.services.agent.tools_files.send2trash`.
send2trash = _default_send2trash

_MAX_TEXT_READ_BYTES = 2 * 1024 * 1024  # 2 MiB guard against huge text logs
_MAX_SEARCH_ENTRIES = 5000
_MAX_SEARCH_DEPTH = 5

_ORGANIZE_SKIP_EXTS: frozenset[str] = frozenset({".lnk", ".url", ".ini", ".tmp", ".crdownload", ".part"})
_ORGANIZE_SKIP_NAMES: frozenset[str] = frozenset({"desktop.ini", "thumbs.db", ".ds_store"})

_TYPE_CATEGORIES: dict[str, frozenset[str]] = {
    "文档": frozenset({".pdf", ".doc", ".docx", ".txt", ".md", ".markdown", ".rtf", ".odt", ".ppt", ".pptx", ".wps"}),
    "表格": frozenset({".xls", ".xlsx", ".csv", ".tsv", ".ods"}),
    "图片": frozenset({".jpg", ".jpeg", ".png", ".gif", ".bmp", ".webp", ".svg", ".heic", ".ico", ".tif", ".tiff"}),
    "音视频": frozenset({".mp3", ".wav", ".flac", ".aac", ".m4a", ".ogg", ".mp4", ".mkv", ".avi", ".mov", ".wmv", ".webm"}),
    "压缩包": frozenset({".zip", ".rar", ".7z", ".tar", ".gz", ".bz2", ".xz", ".tgz"}),
    "安装包": frozenset({".exe", ".msi", ".msix", ".dmg", ".pkg", ".apk", ".deb", ".rpm", ".iso"}),
    "代码与数据": frozenset({".py", ".js", ".ts", ".tsx", ".jsx", ".json", ".yaml", ".yml", ".xml", ".sql", ".html", ".css", ".ipynb"}),
}

_PLAIN_TEXT_EXTS: frozenset[str] = frozenset(
    {
        ".txt",
        ".md",
        ".markdown",
        ".log",
        ".ini",
        ".cfg",
        ".yaml",
        ".yml",
        ".xml",
        ".py",
        ".js",
        ".ts",
        ".html",
        ".css",
        ".sql",
    }
)

_BLOCKED_SECRET_FILENAMES: frozenset[str] = frozenset(
    {".env", "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "credentials", "secrets.json"}
)
_BLOCKED_SECRET_EXTS: frozenset[str] = frozenset({".env", ".pem", ".key", ".p12", ".pfx", ".kdbx"})


def _format_mtime(ts: float) -> str:
    return datetime.fromtimestamp(ts).strftime("%Y-%m-%d %H:%M:%S")


def _classify_extension(ext: str) -> str:
    lower = ext.lower()
    for category, exts in _TYPE_CATEGORIES.items():
        if lower in exts:
            return category
    return "其他"


def _match_name(name: str, pattern: str) -> bool:
    pat = (pattern or "").strip()
    if not pat:
        return True
    name_low = name.lower()
    pat_low = pat.lower()
    if any(ch in pat_low for ch in ("*", "?", "[")):
        return fnmatch.fnmatch(name_low, pat_low)
    return pat_low in name_low


def _decode_bytes_safely(raw: bytes) -> str:
    for enc in ("utf-8-sig", "utf-8", "gb18030", "latin-1"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def _read_document_sync(resolved: Path, max_chars: int) -> dict[str, Any]:
    name_low = resolved.name.lower()
    ext = resolved.suffix.lower()
    if (
        name_low in _BLOCKED_SECRET_FILENAMES
        or name_low.startswith(".env.")
        or ext in _BLOCKED_SECRET_EXTS
    ):
        raise PathSecurityError("sensitive_path", f"安全限制：禁止读取可能包含密钥的敏感文件（{resolved.name}）。")
    truncated = False
    extra: dict[str, Any] = {}

    if ext in _PLAIN_TEXT_EXTS:
        with resolved.open("rb") as fh:
            raw = fh.read(_MAX_TEXT_READ_BYTES + 1)
        if len(raw) > _MAX_TEXT_READ_BYTES:
            raw = raw[:_MAX_TEXT_READ_BYTES]
            truncated = True
        text = _decode_bytes_safely(raw)
        if len(text) > max_chars:
            text = text[:max_chars]
            truncated = True

    elif ext == ".json":
        with resolved.open("rb") as fh:
            raw = fh.read(_MAX_TEXT_READ_BYTES + 1)
        if len(raw) > _MAX_TEXT_READ_BYTES:
            raw = raw[:_MAX_TEXT_READ_BYTES]
            truncated = True
        decoded = _decode_bytes_safely(raw)
        try:
            parsed = json.loads(decoded)
            text = json.dumps(parsed, ensure_ascii=False, indent=2)
        except json.JSONDecodeError:
            text = decoded
        if len(text) > max_chars:
            text = text[:max_chars]
            truncated = True

    elif ext == ".csv":
        with resolved.open("rb") as fh:
            raw = fh.read(_MAX_TEXT_READ_BYTES + 1)
        if len(raw) > _MAX_TEXT_READ_BYTES:
            raw = raw[:_MAX_TEXT_READ_BYTES]
            truncated = True
        decoded = _decode_bytes_safely(raw)
        reader = csv.reader(io.StringIO(decoded))
        lines: list[str] = []
        total_len = 0
        row_count = 0
        for row in reader:
            row_count += 1
            line = " | ".join(cell.strip() for cell in row)
            if total_len + len(line) + 1 > max_chars:
                remaining = max(0, max_chars - total_len)
                if remaining > 0:
                    lines.append(line[:remaining])
                truncated = True
                break
            lines.append(line)
            total_len += len(line) + 1
        text = "\n".join(lines)
        extra["rows_read"] = row_count

    elif ext == ".pdf":
        from pypdf import PdfReader

        reader = PdfReader(str(resolved))
        chunks: list[str] = []
        total_len = 0
        page_count = len(reader.pages)
        for idx, page in enumerate(reader.pages, start=1):
            page_text = (page.extract_text() or "").strip()
            if not page_text:
                continue
            header = f"[第{idx}页]\n"
            piece = header + page_text
            if total_len + len(piece) > max_chars:
                remaining = max(0, max_chars - total_len)
                if remaining > 0:
                    chunks.append(piece[:remaining])
                truncated = True
                break
            chunks.append(piece)
            total_len += len(piece) + 1
        text = "\n".join(chunks)
        extra["page_count"] = page_count

    elif ext == ".docx":
        from docx import Document

        doc = Document(str(resolved))
        chunks = []
        total_len = 0
        for para in doc.paragraphs:
            line = para.text.strip()
            if not line:
                continue
            if total_len + len(line) + 1 > max_chars:
                remaining = max(0, max_chars - total_len)
                if remaining > 0:
                    chunks.append(line[:remaining])
                truncated = True
                break
            chunks.append(line)
            total_len += len(line) + 1
        if not truncated:
            for table in doc.tables:
                for row in table.rows:
                    line = " | ".join(cell.text.strip() for cell in row.cells if cell.text.strip())
                    if not line:
                        continue
                    if total_len + len(line) + 1 > max_chars:
                        remaining = max(0, max_chars - total_len)
                        if remaining > 0:
                            chunks.append(line[:remaining])
                        truncated = True
                        break
                    chunks.append(line)
                    total_len += len(line) + 1
                if truncated:
                    break
        text = "\n".join(chunks)

    else:
        return {
            "status": "error",
            "path": str(resolved),
            "error": f"暂不支持读取该文件格式：{ext or '(无扩展名)'}。支持 txt/md/csv/json/pdf/docx。",
        }

    return {
        "status": "ok",
        "path": str(resolved),
        "name": resolved.name,
        "file_type": ext,
        "char_count": len(text),
        "truncated": truncated,
        "content": text,
        **extra,
    }


def _unique_destination(dst_dir: Path, filename: str, reserved: set[Path]) -> Path:
    """Compute a non-colliding destination path without ever overwriting an existing file."""
    base = dst_dir / filename
    stem = base.stem
    suffix = base.suffix
    candidate = base
    counter = 1
    while candidate.exists() or candidate in reserved:
        candidate = dst_dir / f"{stem}_{counter}{suffix}"
        counter += 1
    reserved.add(candidate)
    return candidate


class FileTools:
    """Sandboxed local PC file operations (read-only, safe-write with undo, and trash-only)."""

    def __init__(
        self,
        sandbox: PathSandbox,
        *,
        trash_fn: Callable[[str], None] | None = None,
    ) -> None:
        self.sandbox = sandbox
        self._trash_fn = trash_fn

    def _do_trash(self, target: Path) -> None:
        fn = self._trash_fn if self._trash_fn is not None else send2trash
        fn(str(target))

    def _resolve_move_pair(self, src_path: str, dst_path: str) -> tuple[Path, Path]:
        src = self.sandbox.resolve_path(src_path, must_exist=True, allow_dir=True)
        roots = self.sandbox.get_all_roots()
        if src in roots:
            raise PathSecurityError("sensitive_path", "不允许移动或重命名白名单根目录本身。")

        raw_dst = (dst_path or "").strip()
        if not raw_dst:
            raise PathSecurityError("invalid_path", "目标路径不能为空。")

        # Support convenient bare filename rename in the same directory
        has_sep = ("/" in raw_dst) or ("\\" in raw_dst)
        is_alias = raw_dst.lower() in PathSandbox._ALIAS_MAP
        if not has_sep and not is_alias and not Path(raw_dst).drive:
            dst_candidate = src.parent / raw_dst
            dst = self.sandbox.resolve_path(dst_candidate, must_exist=False, allow_dir=True)
        else:
            dst = self.sandbox.resolve_path(raw_dst, must_exist=False, allow_dir=True)

        # If destination is an existing directory, move both files AND directories inside it
        # (never replace an entire target directory or sandbox root).
        if dst.exists() and dst.is_dir() and dst != src:
            if src.is_dir() and dst.is_relative_to(src):
                raise PathSecurityError("invalid_path", "不能将目录移动到其自身或子目录中。")
            dst = self.sandbox.resolve_path(dst / src.name, must_exist=False, allow_dir=True)

        if dst in roots:
            raise PathSecurityError("sensitive_path", "不允许覆盖或替换白名单根目录本身。")
        if src.is_dir() and dst != src and dst.is_relative_to(src):
            raise PathSecurityError("invalid_path", "不能将目录移动到其自身或子目录中。")
        return src, dst

    async def list_workspace_files(
        self,
        folder: str = "desktop",
        pattern: str = "",
        limit: int = 30,
    ) -> dict[str, Any]:
        target = self.sandbox.resolve_folder(folder)
        clamped_limit = max(1, min(int(limit), 200))

        def _scan() -> dict[str, Any]:
            if not target.exists():
                return {
                    "status": "ok",
                    "folder": str(target),
                    "total": 0,
                    "returned": 0,
                    "files": [],
                    "message": f"目录不存在：{target}",
                }
            if not target.is_dir():
                return {
                    "status": "error",
                    "error": f"指定路径不是目录：{target.name}",
                }

            entries: list[tuple[float, dict[str, Any]]] = []
            for child in target.iterdir():
                if not _match_name(child.name, pattern):
                    continue
                if not self.sandbox.is_path_allowed(child):
                    continue
                try:
                    stat = child.stat()
                except OSError:
                    continue
                entries.append(
                    (
                        stat.st_mtime,
                        {
                            "name": child.name,
                            "path": str(child.resolve(strict=False)),
                            "is_dir": child.is_dir(),
                            "size_bytes": 0 if child.is_dir() else stat.st_size,
                            "modified_at": _format_mtime(stat.st_mtime),
                        },
                    )
                )
            entries.sort(key=lambda pair: pair[0], reverse=True)
            total = len(entries)
            items = [item for _, item in entries[:clamped_limit]]
            return {
                "status": "ok",
                "folder": str(target),
                "pattern": pattern,
                "total": total,
                "returned": len(items),
                "files": items,
            }

        return await asyncio.to_thread(_scan)

    async def search_workspace_files(
        self,
        query: str,
        folder: str = "all",
        limit: int = 30,
    ) -> dict[str, Any]:
        q = (query or "").strip()
        if not q:
            return {"status": "error", "error": "搜索关键词不能为空。"}
        clamped_limit = max(1, min(int(limit), 100))

        if (folder or "all").strip().lower() in ("all", "全部", "*"):
            roots = self.sandbox.get_all_roots()
        else:
            roots = [self.sandbox.resolve_folder(folder)]

        def _search() -> dict[str, Any]:
            matches: list[tuple[float, dict[str, Any]]] = []
            scanned = 0
            truncated_scan = False
            seen_paths: set[Path] = set()

            for root in roots:
                if not root.exists() or not root.is_dir():
                    continue
                base_depth = len(root.parts)
                for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
                    cur_dir = Path(dirpath)
                    depth = len(cur_dir.parts) - base_depth
                    if depth >= _MAX_SEARCH_DEPTH:
                        dirnames[:] = []
                    else:
                        # Prune symlinks, junctions & forbidden subdirectories
                        dirnames[:] = [
                            d
                            for d in dirnames
                            if not _is_symlink_or_junction(cur_dir / d)
                            and self.sandbox.is_path_allowed(cur_dir / d)
                        ]

                    for fname in filenames:
                        scanned += 1
                        if scanned > _MAX_SEARCH_ENTRIES:
                            truncated_scan = True
                            break
                        if not _match_name(fname, q):
                            continue
                        fpath = cur_dir / fname
                        if not self.sandbox.is_path_allowed(fpath):
                            continue
                        resolved = fpath.resolve(strict=False)
                        if resolved in seen_paths:
                            continue
                        seen_paths.add(resolved)
                        try:
                            st = resolved.stat()
                        except OSError:
                            continue
                        matches.append(
                            (
                                st.st_mtime,
                                {
                                    "name": resolved.name,
                                    "path": str(resolved),
                                    "size_bytes": st.st_size,
                                    "modified_at": _format_mtime(st.st_mtime),
                                },
                            )
                        )
                    if truncated_scan:
                        break
                if truncated_scan:
                    break

            matches.sort(key=lambda pair: pair[0], reverse=True)
            items = [item for _, item in matches[:clamped_limit]]
            return {
                "status": "ok",
                "query": q,
                "folder": folder,
                "count": len(items),
                "total_found": len(matches),
                "scan_truncated": truncated_scan,
                "matches": items,
            }

        return await asyncio.to_thread(_search)

    async def read_document_summary(
        self,
        path: str,
        max_chars: int = 4000,
    ) -> dict[str, Any]:
        resolved = self.sandbox.resolve_path(path, must_exist=True, allow_dir=False)
        clamped_chars = max(100, min(int(max_chars), 20000))
        return await asyncio.to_thread(_read_document_sync, resolved, clamped_chars)

    async def organize_folder(
        self,
        folder: str = "desktop",
        strategy: str = "by_type",
        dry_run: bool = False,
    ) -> dict[str, Any]:
        strat = (strategy or "by_type").strip().lower()
        if strat not in ("by_type", "by_month"):
            return {
                "status": "error",
                "error": f"不支持的整理策略：{strategy}，仅支持 by_type 或 by_month。",
            }
        target_dir = self.sandbox.resolve_folder(folder)

        def _organize() -> dict[str, Any]:
            if not target_dir.exists() or not target_dir.is_dir():
                return {"status": "error", "error": f"目标目录不存在或不是目录：{target_dir}"}

            moves: list[dict[str, str]] = []
            undo_map: dict[str, str] = {}
            skipped: list[dict[str, str]] = []
            reserved: set[Path] = set()

            for entry in sorted(target_dir.iterdir(), key=lambda p: p.name.lower()):
                if _is_symlink_or_junction(entry):
                    skipped.append({"name": entry.name, "reason": "symlink"})
                    continue
                if entry.is_dir():
                    continue
                name_low = entry.name.lower()
                ext_low = entry.suffix.lower()
                if (
                    name_low in _ORGANIZE_SKIP_NAMES
                    or ext_low in _ORGANIZE_SKIP_EXTS
                    or entry.name.startswith(".")
                    or entry.name.startswith("~$")
                ):
                    skipped.append({"name": entry.name, "reason": "protected_or_shortcut"})
                    continue

                if not self.sandbox.is_path_allowed(entry):
                    skipped.append({"name": entry.name, "reason": "outside_sandbox"})
                    continue

                try:
                    st = entry.stat()
                except OSError:
                    skipped.append({"name": entry.name, "reason": "unreadable"})
                    continue

                if strat == "by_type":
                    bucket = _classify_extension(ext_low)
                else:
                    bucket = datetime.fromtimestamp(st.st_mtime).strftime("%Y-%m")

                dst_dir = self.sandbox.resolve_path(target_dir / bucket, must_exist=False, allow_dir=True)
                dst_path = _unique_destination(dst_dir, entry.name, reserved)
                dst_path = self.sandbox.resolve_path(dst_path, must_exist=False, allow_dir=False)

                if not dry_run:
                    dst_dir.mkdir(parents=True, exist_ok=True)
                    shutil.move(str(entry), str(dst_path))

                moves.append(
                    {
                        "src": str(entry),
                        "dst": str(dst_path),
                        "category": bucket,
                    }
                )
                undo_map[str(dst_path)] = str(entry)

            return {
                "status": "ok",
                "folder": str(target_dir),
                "strategy": strat,
                "dry_run": bool(dry_run),
                "moved_count": len(moves),
                "skipped_count": len(skipped),
                "moves": moves,
                "undo_map": undo_map,
                "skipped": skipped[:50],
                "message": (
                    f"{'预览' if dry_run else '已'}整理 {len(moves)} 个文件，跳过 {len(skipped)} 个快捷方式或系统项。"
                ),
            }

        return await asyncio.to_thread(_organize)

    def _validate_move_args(self, arguments: dict[str, Any]) -> None:
        self._resolve_move_pair(
            str(arguments.get("src_path", "")),
            str(arguments.get("dst_path", "")),
        )

    def _resolve_move_risk(self, arguments: dict[str, Any]) -> RiskLevel:
        src, dst = self._resolve_move_pair(
            str(arguments.get("src_path", "")),
            str(arguments.get("dst_path", "")),
        )
        if dst.exists() and dst != src:
            return "high_risk"
        return "safe_write"

    def _build_move_summary(self, arguments: dict[str, Any]) -> str:
        src, dst = self._resolve_move_pair(
            str(arguments.get("src_path", "")),
            str(arguments.get("dst_path", "")),
        )
        return (
            f"覆盖移动文件：将「{src.name}」移动到「{dst.name}」"
            f"（目标文件已存在，旧目标文件将先移入回收站）"
        )

    async def move_or_rename_file(
        self,
        src_path: str,
        dst_path: str,
        *,
        _confirmed: bool = False,
    ) -> dict[str, Any]:
        src, dst = self._resolve_move_pair(src_path, dst_path)
        if src == dst:
            return {
                "status": "ok",
                "src": str(src),
                "dst": str(dst),
                "overwrote": False,
                "undo_map": {},
                "message": "源路径与目标路径相同，无需移动。",
            }

        def _move() -> dict[str, Any]:
            overwrote = False
            if dst.exists():
                if dst in self.sandbox.get_all_roots():
                    raise PathSecurityError("sensitive_path", "不允许覆盖或删除白名单根目录。")
                if not _confirmed:
                    return {
                        "status": "denied",
                        "reason": "destination_exists",
                        "error": f"目标路径已存在（{dst.name}），不允许静默覆盖，需要高风险确认。",
                    }
                # Even on confirmed overwrite, move existing target to Recycle Bin (never hard delete!)
                self._do_trash(dst)
                overwrote = True

            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(src), str(dst))
            return {
                "status": "ok",
                "src": str(src),
                "dst": str(dst),
                "overwrote": overwrote,
                "undo_map": {str(dst): str(src)},
                "message": f"已将「{src.name}」移动到「{dst.name}」。",
            }

        return await asyncio.to_thread(_move)

    def _normalize_trash_paths(self, arguments: dict[str, Any]) -> list[Path]:
        raw = arguments.get("paths")
        if isinstance(raw, str):
            raw_list = [raw]
        elif isinstance(raw, list):
            raw_list = [str(item) for item in raw if str(item).strip()]
        else:
            raw_list = []

        if not raw_list:
            raise ValueError("请提供至少一个要移入回收站的文件路径。")

        roots = self.sandbox.get_all_roots()
        resolved_list: list[Path] = []
        for item in raw_list:
            resolved = self.sandbox.resolve_path(item, must_exist=True, allow_dir=True)
            if resolved in roots:
                raise PathSecurityError("sensitive_path", "禁止删除整个白名单根目录。")
            if resolved not in resolved_list:
                resolved_list.append(resolved)
        return resolved_list

    def _validate_trash_args(self, arguments: dict[str, Any]) -> None:
        self._normalize_trash_paths(arguments)

    def _build_trash_summary(self, arguments: dict[str, Any]) -> str:
        paths = self._normalize_trash_paths(arguments)
        names = "、".join(p.name for p in paths[:5])
        if len(paths) > 5:
            names += f" 等共 {len(paths)} 项"
        return f"将以下文件移入回收站（可从回收站恢复）：{names}"

    async def trash_files(
        self,
        paths: list[str] | str,
        *,
        _confirmed: bool = False,
    ) -> dict[str, Any]:
        if not _confirmed:
            return {
                "status": "denied",
                "reason": "confirmation_required",
                "error": "移入回收站属于高风险操作，必须先经用户确认。",
            }

        resolved_list = self._normalize_trash_paths({"paths": paths})

        def _trash() -> dict[str, Any]:
            trashed: list[str] = []
            for p in resolved_list:
                self._do_trash(p)
                trashed.append(str(p))
            return {
                "status": "ok",
                "trashed_count": len(trashed),
                "trashed": trashed,
                "message": f"已将 {len(trashed)} 个项目安全移入回收站。",
            }

        return await asyncio.to_thread(_trash)

    def build_tool_specs(self) -> list[ToolSpec]:
        return [
            ToolSpec(
                name="list_workspace_files",
                description="列出桌面、下载目录、工作区或白名单目录中的文件列表（含大小和修改时间）。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "folder": {
                            "type": "string",
                            "description": "目录别名（desktop/downloads/workspace）或白名单内路径，默认 desktop。",
                            "default": "desktop",
                        },
                        "pattern": {
                            "type": "string",
                            "description": "可选文件名筛选关键词或通配符（如 *.pdf 或 报告）。",
                            "default": "",
                        },
                        "limit": {
                            "type": "integer",
                            "description": "最多返回文件数（1-200），默认 30。",
                            "default": 30,
                        },
                    },
                },
                risk="read_only",
                handler=self.list_workspace_files,
                category="files",
            ),
            ToolSpec(
                name="search_workspace_files",
                description="在白名单目录（桌面/下载/工作区等）中按文件名关键词快速搜索文件。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "query": {
                            "type": "string",
                            "description": "要搜索的文件名关键词或通配符。",
                        },
                        "folder": {
                            "type": "string",
                            "description": "搜索范围：all（全部白名单目录）或 desktop/downloads/workspace。",
                            "default": "all",
                        },
                        "limit": {
                            "type": "integer",
                            "description": "最多返回条数，默认 30。",
                            "default": 30,
                        },
                    },
                    "required": ["query"],
                },
                risk="read_only",
                handler=self.search_workspace_files,
                category="files",
            ),
            ToolSpec(
                name="read_document_summary",
                description="安全读取白名单内的 txt/md/csv/json/pdf/docx 文档文本内容，便于口语总结。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "path": {
                            "type": "string",
                            "description": "文件路径（可使用 desktop/xxx.pdf 等相对别名路径或完整白名单路径）。",
                        },
                        "max_chars": {
                            "type": "integer",
                            "description": "最大读取字符数上限，默认 4000。",
                            "default": 4000,
                        },
                    },
                    "required": ["path"],
                },
                risk="read_only",
                handler=self.read_document_summary,
                category="files",
            ),
            ToolSpec(
                name="organize_folder",
                description="按文件类型（by_type）或年月（by_month）整理白名单目录，自动跳过 .lnk/.url 快捷方式，不覆盖文件并返回可撤销清单。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "folder": {
                            "type": "string",
                            "description": "要整理的目录（默认 desktop）。",
                            "default": "desktop",
                        },
                        "strategy": {
                            "type": "string",
                            "enum": ["by_type", "by_month"],
                            "description": "整理方式：by_type（按类型）或 by_month（按年月）。",
                            "default": "by_type",
                        },
                        "dry_run": {
                            "type": "boolean",
                            "description": "为 true 时仅预览计划不实际移动文件。",
                            "default": False,
                        },
                    },
                },
                risk="safe_write",
                handler=self.organize_folder,
                category="files",
            ),
            ToolSpec(
                name="move_or_rename_file",
                description="在白名单目录内移动或重命名文件；若目标文件已存在会自动升级为高风险确认。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "src_path": {
                            "type": "string",
                            "description": "源文件路径。",
                        },
                        "dst_path": {
                            "type": "string",
                            "description": "目标文件路径或新文件名。",
                        },
                    },
                    "required": ["src_path", "dst_path"],
                },
                risk="safe_write",
                handler=self.move_or_rename_file,
                risk_resolver=self._resolve_move_risk,
                summary_builder=self._build_move_summary,
                validator=self._validate_move_args,
                category="files",
            ),
            ToolSpec(
                name="trash_files",
                description="将白名单内的指定文件移入系统回收站（高风险操作，必须经用户确认；永不硬删除）。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "paths": {
                            "type": "array",
                            "items": {"type": "string"},
                            "description": "要移入回收站的文件路径列表。",
                        },
                    },
                    "required": ["paths"],
                },
                risk="high_risk",
                handler=self.trash_files,
                summary_builder=self._build_trash_summary,
                validator=self._validate_trash_args,
                category="files",
            ),
        ]
