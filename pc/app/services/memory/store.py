from __future__ import annotations

import json
import math
import os
import re
import sqlite3
import threading
import time
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Literal, Protocol, runtime_checkable

MemoryKind = Literal["fact", "preference", "episode", "visual"]

ALLOWED_MARKDOWN_FILES: frozenset[str] = frozenset({"user_profile.md", "persona_notes.md"})
AUTO_SECTION_HEADING = "## 自动沉淀"

_DEFAULT_USER_PROFILE = (
    "# 用户画像\n\n"
    "- 称呼：\n"
    "- 常用偏好：\n"
    "- 工作/学习领域：\n"
    "- 备注与禁忌：\n\n"
    f"{AUTO_SECTION_HEADING}\n"
)

_DEFAULT_PERSONA_NOTES = (
    "# 助手自我笔记\n\n"
    "- 与用户的约定：\n"
    "- 常用梗与互动风格：\n"
)

_VALID_KINDS: frozenset[str] = frozenset({"fact", "preference", "episode", "visual"})
_TOKEN_RUN_RE = re.compile(r"[\u4e00-\u9fff\u3400-\u4dbf]+|[a-z0-9]+")
_CJK_RUN_RE = re.compile(r"^[\u4e00-\u9fff\u3400-\u4dbf]+$")
_CJK_STOPWORDS: frozenset[str] = frozenset(
    "我你他她它的了吗呢啊呀吧哦嗯是在有这那哪么什啥帮请把给和与就都也还很太着得地个"
)
_EN_STOPWORDS: frozenset[str] = frozenset(
    {
        "a",
        "an",
        "the",
        "is",
        "am",
        "are",
        "was",
        "were",
        "be",
        "to",
        "of",
        "in",
        "on",
        "at",
        "for",
        "by",
        "with",
        "i",
        "me",
        "my",
        "you",
        "your",
        "it",
        "its",
        "this",
        "that",
        "what",
        "where",
        "when",
        "who",
        "did",
        "do",
        "does",
    }
)
_HEADING_AUTO_RE = re.compile(r"^##\s+自动沉淀\s*$", re.MULTILINE)
_NEXT_H2_RE = re.compile(r"^##\s+", re.MULTILINE)
_SAFE_VISUAL_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$")
_WINDOWS_RESERVED_NAMES: frozenset[str] = frozenset(
    {
        "con",
        "prn",
        "aux",
        "nul",
        *(f"com{i}" for i in range(1, 10)),
        *(f"lpt{i}" for i in range(1, 10)),
    }
)


def now_utc_ms() -> int:
    """Return current UTC Unix timestamp in integer milliseconds."""
    return int(time.time() * 1000)


def validate_visual_id(visual_id: str) -> str:
    """Validate a visual memory ID against strict path-safe characters."""
    cleaned = (visual_id or "").strip()
    if not cleaned or not _SAFE_VISUAL_ID_RE.match(cleaned):
        raise ValueError(f"Invalid visual_id: {visual_id!r}")
    if cleaned.lower() in _WINDOWS_RESERVED_NAMES:
        raise ValueError(f"Reserved visual_id: {visual_id!r}")
    return cleaned


def _now_iso(now: datetime | None = None) -> str:
    dt = now or datetime.now().astimezone()
    if dt.tzinfo is None:
        dt = dt.astimezone()
    return dt.isoformat(timespec="seconds")


def _parse_iso(ts: str | None) -> datetime | None:
    if not ts:
        return None
    try:
        dt = datetime.fromisoformat(ts.replace("Z", "+00:00"))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        return dt
    except ValueError:
        return None


def _iso_to_utc_ms(ts: str | None, fallback: int | None = None) -> int:
    dt = _parse_iso(ts)
    if dt is not None:
        return int(dt.timestamp() * 1000)
    return int(fallback) if fallback is not None else now_utc_ms()


def _ms_to_iso(ms: int) -> str:
    if ms <= 0:
        return _now_iso()
    try:
        return datetime.fromtimestamp(ms / 1000.0, tz=timezone.utc).astimezone().isoformat(timespec="seconds")
    except (OSError, OverflowError, ValueError):
        return _now_iso()


def _lww_should_apply(
    local_ts: int,
    local_deleted: bool,
    incoming_ts: int,
    incoming_deleted: bool,
) -> bool:
    """LWW conflict rule with tombstone tie-break: deleted wins on equal timestamps; stale never resurrects."""
    if incoming_ts > local_ts:
        return True
    if incoming_ts == local_ts:
        return bool(incoming_deleted) and not bool(local_deleted)
    return False


def _coerce_json_list(raw: Any) -> list[str]:
    if isinstance(raw, list):
        return [str(x).strip() for x in raw if str(x).strip()]
    if isinstance(raw, str) and raw.strip():
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, list):
                return [str(x).strip() for x in parsed if str(x).strip()]
        except json.JSONDecodeError:
            pass
    return []


def _coerce_json_dict(raw: Any) -> dict[str, Any]:
    if isinstance(raw, dict):
        return dict(raw)
    if isinstance(raw, str) and raw.strip():
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, dict):
                return parsed
        except json.JSONDecodeError:
            pass
    return {}


def _atomic_write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{threading.get_ident()}.tmp")
    try:
        tmp.write_bytes(normalized.encode("utf-8"))
        os.replace(tmp, path)
    except Exception:
        tmp.unlink(missing_ok=True)
        raise


def _atomic_write_bytes(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{threading.get_ident()}.tmp")
    try:
        tmp.write_bytes(data)
        os.replace(tmp, path)
    except Exception:
        tmp.unlink(missing_ok=True)
        raise


def _extract_tokens(text: str) -> tuple[list[str], list[str]]:
    """Extract (all_tokens, strong_tokens) from mixed Chinese/English text.

    - CJK runs produce unigrams + adjacent bigrams.
    - ASCII alphanumeric runs produce lowercased word tokens.
    - `strong_tokens` are CJK bigrams with both chars non-stopwords plus non-stopword ASCII words.
    """
    lowered = (text or "").lower()
    all_tokens: list[str] = []
    strong_tokens: list[str] = []

    for match in _TOKEN_RUN_RE.finditer(lowered):
        run = match.group(0)
        if _CJK_RUN_RE.match(run):
            n = len(run)
            for ch in run:
                all_tokens.append(ch)
            for i in range(n - 1):
                bg = run[i : i + 2]
                all_tokens.append(bg)
                if bg[0] not in _CJK_STOPWORDS and bg[1] not in _CJK_STOPWORDS:
                    strong_tokens.append(bg)
        else:
            all_tokens.append(run)
            if run not in _EN_STOPWORDS:
                strong_tokens.append(run)

    return all_tokens, strong_tokens


def tokenize_for_fts(text: str) -> str:
    """Pure-Python tokenizer for SQLite FTS5 indexing (CJK unigrams+bigrams + lowercased ASCII words)."""
    tokens, _ = _extract_tokens(text)
    return " ".join(tokens)


def _extract_query_terms(query: str) -> tuple[list[str], list[str]]:
    """Return (ordered_unique_query_terms, strong_terms) for FTS5 MATCH and overlap scoring."""
    all_tokens, strong_tokens = _extract_tokens(query)
    seen: set[str] = set()
    strong_unique: list[str] = []
    for tok in strong_tokens:
        if tok not in seen:
            seen.add(tok)
            strong_unique.append(tok)

    # Also keep non-stopword unigrams and mixed bigrams (at least one non-stopword char)
    fallback_unique: list[str] = []
    for tok in all_tokens:
        if tok in seen:
            continue
        if len(tok) == 1:
            if tok in _CJK_STOPWORDS or tok in _EN_STOPWORDS:
                continue
        elif _CJK_RUN_RE.match(tok):
            if tok[0] in _CJK_STOPWORDS and tok[1] in _CJK_STOPWORDS:
                continue
        elif tok in _EN_STOPWORDS:
            continue
        seen.add(tok)
        fallback_unique.append(tok)

    ordered = (strong_unique + fallback_unique)[:48]
    if not ordered and all_tokens:
        # Pure-stopword fallback (e.g. a single stopword search) so recall never errors.
        dedup: list[str] = []
        for tok in all_tokens:
            if tok not in dedup:
                dedup.append(tok)
        ordered = dedup[:16]

    return ordered, strong_unique


def build_fts_query(query: str) -> str:
    """Build a safe SQLite FTS5 OR query string with quoted tokens."""
    terms, _ = _extract_query_terms(query)
    if not terms:
        return ""
    escaped = ['"' + t.replace('"', '""') + '"' for t in terms if t]
    return " OR ".join(escaped)


@dataclass
class MemoryItem:
    id: str
    kind: MemoryKind
    content: str
    tags: list[str] = field(default_factory=list)
    source_session: str = ""
    importance: float = 0.5
    created_at: str = ""
    updated_at: str = ""
    archived: bool = False
    score: float = 0.0
    visual_id: str = ""
    captured_at: str = ""
    location_hint: str = ""
    updated_at_ms: int = 0
    deleted: bool = False
    access_count: int = 0
    last_accessed_ms: int = 0
    decay_score: float = 1.0

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "kind": self.kind,
            "content": self.content,
            "tags": list(self.tags),
            "source_session": self.source_session,
            "importance": self.importance,
            "created_at": self.created_at,
            "updated_at": self.updated_at,
            "archived": self.archived,
            "score": round(self.score, 4),
            "visual_id": self.visual_id,
            "captured_at": self.captured_at,
            "location_hint": self.location_hint,
            "updated_at_ms": int(self.updated_at_ms),
            "deleted": bool(self.deleted),
            "access_count": int(self.access_count),
            "last_accessed_ms": int(self.last_accessed_ms),
            "decay_score": float(self.decay_score),
        }

    def to_sync_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "kind": self.kind,
            "content": self.content,
            "tags": list(self.tags),
            "source_session": self.source_session,
            "importance": float(self.importance),
            "created_at": self.created_at,
            "updated_at": self.updated_at,
            "archived": bool(self.archived),
            "access_count": int(self.access_count),
            "last_accessed_ms": int(self.last_accessed_ms),
            "decay_score": float(self.decay_score),
            "updated_at_ms": int(self.updated_at_ms),
            "deleted": bool(self.deleted),
        }


@dataclass
class VisualMemoryItem:
    id: str
    memory_id: str
    photo_relpath: str
    title: str = ""
    summary: str = ""
    objects: list[str] = field(default_factory=list)
    location_hint: str = ""
    captured_at: str = ""
    updated_at_ms: int = 0
    deleted: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "memory_id": self.memory_id,
            "photo_relpath": self.photo_relpath,
            "title": self.title,
            "summary": self.summary,
            "objects": list(self.objects),
            "location_hint": self.location_hint,
            "captured_at": self.captured_at,
            "updated_at_ms": int(self.updated_at_ms),
            "deleted": bool(self.deleted),
        }


@dataclass
class DiaryEntry:
    id: str
    date_str: str = ""
    persona_id: str = ""
    title: str = ""
    body: str = ""
    dream_fragment: str = ""
    photo_ids: list[str] = field(default_factory=list)
    mood_snapshot: dict[str, Any] = field(default_factory=dict)
    stats: dict[str, Any] = field(default_factory=dict)
    created_at_ms: int = 0
    updated_at_ms: int = 0
    deleted: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "date_str": self.date_str,
            "persona_id": self.persona_id,
            "title": self.title,
            "body": self.body,
            "dream_fragment": self.dream_fragment,
            "photo_ids": list(self.photo_ids),
            "mood_snapshot": dict(self.mood_snapshot),
            "stats": dict(self.stats),
            "created_at_ms": int(self.created_at_ms),
            "updated_at_ms": int(self.updated_at_ms),
            "deleted": bool(self.deleted),
        }


@runtime_checkable
class MemoryBackend(Protocol):
    """Abstract tiered memory protocol (local SQLite+Markdown now; DSH/AstrBot pluggable later)."""

    def get_markdown_file(self, name: str) -> str: ...
    def put_markdown_file(self, name: str, content: str) -> None: ...
    def append_auto_profile_fact(self, fact: str, *, filename: str = "user_profile.md") -> bool: ...
    def append_event(self, event: dict[str, Any]) -> None: ...
    def add_memory(
        self,
        content: str,
        *,
        kind: MemoryKind = "fact",
        tags: list[str] | None = None,
        source_session: str = "",
        importance: float = 0.5,
        created_at: datetime | str | None = None,
        dedupe: bool = False,
    ) -> MemoryItem: ...
    def recall(
        self,
        query: str,
        *,
        top_k: int = 6,
        kinds: list[str] | None = None,
        now: datetime | None = None,
    ) -> list[MemoryItem]: ...
    def forget_by_query(self, query: str, *, limit: int = 5) -> list[MemoryItem]: ...
    def delete_memory(self, memory_id: str) -> bool: ...
    def list_memories(
        self,
        *,
        kind: str | None = None,
        query: str | None = None,
        include_archived: bool = False,
        limit: int = 50,
    ) -> list[MemoryItem]: ...
    def add_visual_memory(
        self,
        photo_bytes: bytes,
        caption: dict[str, Any],
        captured_at: datetime | str | None = None,
        *,
        source_session: str = "",
        importance: float = 0.75,
    ) -> VisualMemoryItem: ...
    def list_visual_memories(self, *, limit: int = 50) -> list[VisualMemoryItem]: ...
    def get_visual_photo_path(self, visual_id: str) -> Path | None: ...
    def delete_visual_memory(self, visual_id: str) -> bool: ...
    def close(self) -> None: ...


class TieredMemoryStore:
    """DeepSeek-Harness-style local tiered memory store (Markdown + events.jsonl + SQLite WAL FTS5)."""

    def __init__(self, base_dir: Path | str) -> None:
        self.base_dir = Path(base_dir)
        self.base_dir.mkdir(parents=True, exist_ok=True)
        self.visuals_dir = self.base_dir / "visuals"
        self.visuals_dir.mkdir(parents=True, exist_ok=True)
        self.db_path = self.base_dir / "memory.db"
        self.events_path = self.base_dir / "events.jsonl"

        self._lock = threading.RLock()
        self._ensure_markdown_defaults()

        self._conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._init_db()

    def __enter__(self) -> TieredMemoryStore:
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()

    def close(self) -> None:
        with self._lock:
            if self._conn is not None:
                try:
                    self._conn.close()
                finally:
                    self._conn = None  # type: ignore[assignment]

    def _ensure_open(self) -> sqlite3.Connection:
        if self._conn is None:
            self._conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
            self._conn.row_factory = sqlite3.Row
            self._init_db()
        return self._conn

    @staticmethod
    def _ensure_column(conn: sqlite3.Connection, table: str, column: str, ddl: str) -> None:
        cols = {str(r["name"]) for r in conn.execute(f"PRAGMA table_info({table})").fetchall()}
        if column not in cols:
            conn.execute(f"ALTER TABLE {table} ADD COLUMN {column} {ddl}")

    def _init_db(self) -> None:
        with self._lock:
            conn = self._conn
            conn.execute("PRAGMA journal_mode=WAL;")
            conn.execute("PRAGMA synchronous=NORMAL;")
            conn.execute("PRAGMA foreign_keys=ON;")
            conn.execute("PRAGMA busy_timeout=5000;")
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS memories (
                    id TEXT PRIMARY KEY,
                    kind TEXT NOT NULL CHECK(kind IN ('fact', 'preference', 'episode', 'visual')),
                    content TEXT NOT NULL,
                    tags TEXT NOT NULL DEFAULT '[]',
                    source_session TEXT NOT NULL DEFAULT '',
                    importance REAL NOT NULL DEFAULT 0.5,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    archived INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0,
                    deleted INTEGER NOT NULL DEFAULT 0,
                    access_count INTEGER NOT NULL DEFAULT 0,
                    last_accessed_ms INTEGER NOT NULL DEFAULT 0,
                    decay_score REAL NOT NULL DEFAULT 1.0
                );

                CREATE INDEX IF NOT EXISTS idx_memories_active_kind
                    ON memories(archived, kind, updated_at DESC);

                CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(
                    memory_id UNINDEXED,
                    tokens,
                    tags_tokens,
                    tokenize='unicode61 remove_diacritics 0'
                );

                CREATE TABLE IF NOT EXISTS visual_memories (
                    id TEXT PRIMARY KEY,
                    memory_id TEXT NOT NULL,
                    photo_relpath TEXT NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    summary TEXT NOT NULL DEFAULT '',
                    objects_json TEXT NOT NULL DEFAULT '[]',
                    location_hint TEXT NOT NULL DEFAULT '',
                    captured_at TEXT NOT NULL,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0,
                    deleted INTEGER NOT NULL DEFAULT 0,
                    FOREIGN KEY(memory_id) REFERENCES memories(id) ON DELETE CASCADE
                );

                CREATE INDEX IF NOT EXISTS idx_visual_memories_captured
                    ON visual_memories(captured_at DESC);

                CREATE INDEX IF NOT EXISTS idx_visual_memories_memory_id
                    ON visual_memories(memory_id);

                CREATE TABLE IF NOT EXISTS diary_entries (
                    id TEXT PRIMARY KEY,
                    date_str TEXT NOT NULL DEFAULT '',
                    persona_id TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '',
                    body TEXT NOT NULL DEFAULT '',
                    dream_fragment TEXT NOT NULL DEFAULT '',
                    photo_ids_json TEXT NOT NULL DEFAULT '[]',
                    mood_snapshot_json TEXT NOT NULL DEFAULT '{}',
                    stats_json TEXT NOT NULL DEFAULT '{}',
                    created_at_ms INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0,
                    deleted INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS markdown_meta (
                    filename TEXT PRIMARY KEY,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0
                );
                """
            )

            # Backward-compatible ALTER TABLE auto-migration for existing DBs
            self._ensure_column(conn, "memories", "updated_at_ms", "INTEGER NOT NULL DEFAULT 0")
            self._ensure_column(conn, "memories", "deleted", "INTEGER NOT NULL DEFAULT 0")
            self._ensure_column(conn, "memories", "access_count", "INTEGER NOT NULL DEFAULT 0")
            self._ensure_column(conn, "memories", "last_accessed_ms", "INTEGER NOT NULL DEFAULT 0")
            self._ensure_column(conn, "memories", "decay_score", "REAL NOT NULL DEFAULT 1.0")

            self._ensure_column(conn, "visual_memories", "updated_at_ms", "INTEGER NOT NULL DEFAULT 0")
            self._ensure_column(conn, "visual_memories", "deleted", "INTEGER NOT NULL DEFAULT 0")

            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_memories_updated_ms ON memories(updated_at_ms)"
            )
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_visual_memories_updated_ms ON visual_memories(updated_at_ms)"
            )
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_diary_entries_date "
                "ON diary_entries(deleted, date_str DESC, created_at_ms DESC)"
            )
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_diary_entries_updated_ms ON diary_entries(updated_at_ms)"
            )

            # Backfill legacy rows missing updated_at_ms
            fallback_ms = now_utc_ms()
            mem_missing = conn.execute(
                "SELECT id, updated_at, created_at FROM memories WHERE updated_at_ms = 0"
            ).fetchall()
            for r in mem_missing:
                ms = _iso_to_utc_ms(str(r["updated_at"] or r["created_at"] or ""), fallback=fallback_ms)
                conn.execute("UPDATE memories SET updated_at_ms = ? WHERE id = ?", (ms, r["id"]))

            vis_missing = conn.execute(
                "SELECT id, captured_at FROM visual_memories WHERE updated_at_ms = 0"
            ).fetchall()
            for r in vis_missing:
                ms = _iso_to_utc_ms(str(r["captured_at"] or ""), fallback=fallback_ms)
                conn.execute("UPDATE visual_memories SET updated_at_ms = ? WHERE id = ?", (ms, r["id"]))

            # Seed markdown_meta for existing files without clobbering untouched defaults (ts=0)
            defaults = {
                "user_profile.md": _DEFAULT_USER_PROFILE,
                "persona_notes.md": _DEFAULT_PERSONA_NOTES,
            }
            for filename, template in defaults.items():
                existing_meta = conn.execute(
                    "SELECT updated_at_ms FROM markdown_meta WHERE filename = ?",
                    (filename,),
                ).fetchone()
                if existing_meta is None:
                    path = self._resolve_markdown_path(filename)
                    init_ms = 0
                    if path.is_file():
                        try:
                            text = path.read_text(encoding="utf-8")
                            if text.replace("\r\n", "\n") != template.replace("\r\n", "\n"):
                                init_ms = int(path.stat().st_mtime * 1000)
                        except OSError:
                            init_ms = 0
                    conn.execute(
                        "INSERT INTO markdown_meta(filename, updated_at_ms) VALUES (?, ?)",
                        (filename, init_ms),
                    )
            conn.commit()

    def _resolve_markdown_path(self, name: str) -> Path:
        cleaned = (name or "").strip()
        if cleaned not in ALLOWED_MARKDOWN_FILES:
            raise ValueError(
                f"Unsupported markdown memory file {name!r}; allowed: {sorted(ALLOWED_MARKDOWN_FILES)}"
            )
        root = self.base_dir.resolve()
        candidate = (root / cleaned).resolve()
        if not candidate.is_relative_to(root):
            raise ValueError(f"Markdown path escapes memory directory: {name!r}")
        return candidate

    def _ensure_markdown_defaults(self) -> None:
        defaults = {
            "user_profile.md": _DEFAULT_USER_PROFILE,
            "persona_notes.md": _DEFAULT_PERSONA_NOTES,
        }
        for filename, template in defaults.items():
            path = self._resolve_markdown_path(filename)
            if not path.exists():
                _atomic_write_text(path, template)

    def get_markdown_file(self, name: str) -> str:
        path = self._resolve_markdown_path(name)
        with self._lock:
            if not path.exists():
                self._ensure_markdown_defaults()
            return path.read_text(encoding="utf-8")

    def get_markdown_updated_at_ms(self, name: str) -> int:
        cleaned = (name or "").strip()
        self._resolve_markdown_path(cleaned)
        with self._lock:
            conn = self._ensure_open()
            row = conn.execute(
                "SELECT updated_at_ms FROM markdown_meta WHERE filename = ?",
                (cleaned,),
            ).fetchone()
            return int(row["updated_at_ms"]) if row is not None else 0

    def get_markdown_with_meta(self, name: str) -> dict[str, Any]:
        cleaned = (name or "").strip()
        with self._lock:
            content = self.get_markdown_file(cleaned)
            updated_at_ms = self.get_markdown_updated_at_ms(cleaned)
        return {"content": content, "updated_at_ms": updated_at_ms}

    def _set_markdown_updated_at_ms_locked(
        self,
        name: str,
        updated_at_ms: int | None = None,
    ) -> int:
        conn = self._ensure_open()
        row = conn.execute(
            "SELECT updated_at_ms FROM markdown_meta WHERE filename = ?",
            (name,),
        ).fetchone()
        prev_ms = int(row["updated_at_ms"]) if row is not None else 0
        if updated_at_ms is None:
            new_ms = max(now_utc_ms(), prev_ms + 1)
        else:
            new_ms = max(0, int(updated_at_ms))
        conn.execute(
            """
            INSERT INTO markdown_meta(filename, updated_at_ms) VALUES (?, ?)
            ON CONFLICT(filename) DO UPDATE SET updated_at_ms = excluded.updated_at_ms
            """,
            (name, new_ms),
        )
        conn.commit()
        return new_ms

    def put_markdown_file(
        self,
        name: str,
        content: str,
        *,
        updated_at_ms: int | None = None,
    ) -> None:
        cleaned = (name or "").strip()
        path = self._resolve_markdown_path(cleaned)
        with self._lock:
            _atomic_write_text(path, content)
            self._set_markdown_updated_at_ms_locked(cleaned, updated_at_ms=updated_at_ms)

    def append_auto_profile_fact(self, fact: str, *, filename: str = "user_profile.md") -> bool:
        """Append an auto-learned fact under `## 自动沉淀` without ever overwriting user text."""
        cleaned = re.sub(r"\s+", " ", (fact or "").strip()).lstrip("-*• ").strip()
        if not cleaned:
            return False
        cleaned = cleaned[:240]
        norm_new = re.sub(r"[\s，。！？,.!?；;：:]+", "", cleaned).lower()

        clean_name = (filename or "").strip()
        path = self._resolve_markdown_path(clean_name)
        with self._lock:
            current = path.read_text(encoding="utf-8") if path.exists() else ""
            for existing_line in current.splitlines():
                stripped = existing_line.strip().lstrip("-*• ").strip()
                norm_existing = re.sub(r"[\s，。！？,.!?；;：:]+", "", stripped).lower()
                if norm_existing and norm_existing == norm_new:
                    return False

            bullet = f"- {cleaned}"
            match = _HEADING_AUTO_RE.search(current)
            if match is None:
                sep = "" if (not current or current.endswith("\n\n")) else ("\n" if current.endswith("\n") else "\n\n")
                updated = f"{current}{sep}{AUTO_SECTION_HEADING}\n{bullet}\n"
            else:
                after_heading_pos = match.end()
                next_h2 = _NEXT_H2_RE.search(current, pos=after_heading_pos)
                insert_pos = next_h2.start() if next_h2 is not None else len(current)
                prefix = current[:insert_pos].rstrip("\n")
                suffix = current[insert_pos:]
                if suffix:
                    updated = f"{prefix}\n{bullet}\n\n{suffix.lstrip(chr(10))}"
                else:
                    updated = f"{prefix}\n{bullet}\n"

            _atomic_write_text(path, updated)
            self._set_markdown_updated_at_ms_locked(clean_name)
            return True

    def append_event(self, event: dict[str, Any]) -> None:
        """Append a raw turn/system event line to append-only `events.jsonl`."""
        payload = dict(event)
        payload.setdefault("ts", _now_iso())
        line = json.dumps(payload, ensure_ascii=False) + "\n"
        with self._lock:
            self.events_path.parent.mkdir(parents=True, exist_ok=True)
            with self.events_path.open("a", encoding="utf-8") as fh:
                fh.write(line)

    def read_recent_events(self, limit: int = 20) -> list[dict[str, Any]]:
        if limit <= 0 or not self.events_path.is_file():
            return []
        with self._lock:
            lines = self.events_path.read_text(encoding="utf-8").splitlines()
        out: list[dict[str, Any]] = []
        for raw in lines[-limit:]:
            try:
                parsed = json.loads(raw)
                if isinstance(parsed, dict):
                    out.append(parsed)
            except json.JSONDecodeError:
                continue
        return out

    @staticmethod
    def _row_to_memory(row: sqlite3.Row, *, score: float = 0.0) -> MemoryItem:
        try:
            tags = json.loads(row["tags"] or "[]")
            if not isinstance(tags, list):
                tags = []
        except json.JSONDecodeError:
            tags = []
        keys = row.keys()
        return MemoryItem(
            id=str(row["id"]),
            kind=row["kind"],
            content=str(row["content"]),
            tags=[str(t) for t in tags],
            source_session=str(row["source_session"] or ""),
            importance=float(row["importance"]),
            created_at=str(row["created_at"]),
            updated_at=str(row["updated_at"]),
            archived=bool(row["archived"]),
            score=float(score),
            visual_id=str(row["visual_id"] or "") if "visual_id" in keys else "",
            captured_at=str(row["visual_captured_at"] or "") if "visual_captured_at" in keys else "",
            location_hint=str(row["visual_location_hint"] or "") if "visual_location_hint" in keys else "",
            updated_at_ms=int(row["updated_at_ms"]) if "updated_at_ms" in keys else 0,
            deleted=bool(row["deleted"]) if "deleted" in keys else False,
            access_count=int(row["access_count"]) if "access_count" in keys else 0,
            last_accessed_ms=int(row["last_accessed_ms"]) if "last_accessed_ms" in keys else 0,
            decay_score=float(row["decay_score"]) if "decay_score" in keys else 1.0,
        )

    @staticmethod
    def _row_to_visual(row: sqlite3.Row) -> VisualMemoryItem:
        try:
            objs = json.loads(row["objects_json"] or "[]")
            if not isinstance(objs, list):
                objs = []
        except json.JSONDecodeError:
            objs = []
        keys = row.keys()
        return VisualMemoryItem(
            id=str(row["id"]),
            memory_id=str(row["memory_id"]),
            photo_relpath=str(row["photo_relpath"]),
            title=str(row["title"] or ""),
            summary=str(row["summary"] or ""),
            objects=[str(o) for o in objs],
            location_hint=str(row["location_hint"] or ""),
            captured_at=str(row["captured_at"]),
            updated_at_ms=int(row["updated_at_ms"]) if "updated_at_ms" in keys else 0,
            deleted=bool(row["deleted"]) if "deleted" in keys else False,
        )

    @staticmethod
    def _row_to_diary(row: sqlite3.Row) -> DiaryEntry:
        return DiaryEntry(
            id=str(row["id"]),
            date_str=str(row["date_str"] or ""),
            persona_id=str(row["persona_id"] or ""),
            title=str(row["title"] or ""),
            body=str(row["body"] or ""),
            dream_fragment=str(row["dream_fragment"] or ""),
            photo_ids=_coerce_json_list(row["photo_ids_json"]),
            mood_snapshot=_coerce_json_dict(row["mood_snapshot_json"]),
            stats=_coerce_json_dict(row["stats_json"]),
            created_at_ms=int(row["created_at_ms"] or 0),
            updated_at_ms=int(row["updated_at_ms"] or 0),
            deleted=bool(row["deleted"]),
        )

    @staticmethod
    def _normalize_for_dedupe(text: str) -> str:
        return re.sub(r"[\s，。！？、,.!?；;：:\"'“”‘’]+", "", (text or "").strip()).lower()

    def find_similar_memory(
        self,
        content: str,
        *,
        kind: str | None = None,
        jaccard_threshold: float = 0.8,
    ) -> MemoryItem | None:
        """Find an existing non-archived memory with identical or near-identical content."""
        norm_target = self._normalize_for_dedupe(content)
        if not norm_target:
            return None
        _, target_strong = _extract_tokens(content)
        target_set = set(target_strong) if target_strong else set(tokenize_for_fts(content).split())

        candidates = self.recall(content, top_k=8, kinds=[kind] if kind else None)
        for cand in candidates:
            norm_cand = self._normalize_for_dedupe(cand.content)
            if norm_cand == norm_target:
                return cand
            _, cand_strong = _extract_tokens(cand.content)
            cand_set = set(cand_strong) if cand_strong else set(tokenize_for_fts(cand.content).split())
            if target_set and cand_set:
                inter = len(target_set & cand_set)
                union = len(target_set | cand_set)
                if union > 0 and (inter / union) >= jaccard_threshold:
                    return cand

        # Also check exact normalized equality in recent rows in case FTS had no strong tokens.
        with self._lock:
            conn = self._ensure_open()
            sql = "SELECT * FROM memories WHERE archived = 0 AND deleted = 0"
            params: list[Any] = []
            if kind:
                sql += " AND kind = ?"
                params.append(kind)
            sql += " ORDER BY updated_at DESC LIMIT 50"
            for row in conn.execute(sql, params):
                if self._normalize_for_dedupe(row["content"]) == norm_target:
                    return self._row_to_memory(row)
        return None

    def add_memory(
        self,
        content: str,
        *,
        kind: MemoryKind = "fact",
        tags: list[str] | None = None,
        source_session: str = "",
        importance: float = 0.5,
        created_at: datetime | str | None = None,
        dedupe: bool = False,
    ) -> MemoryItem:
        clean_content = (content or "").strip()
        if not clean_content:
            raise ValueError("Memory content must not be empty")
        if kind not in _VALID_KINDS:
            raise ValueError(f"Unsupported memory kind: {kind!r}")

        imp = min(1.0, max(0.0, float(importance)))
        clean_tags: list[str] = []
        seen_tags: set[str] = set()
        for t in tags or []:
            val = str(t).strip()
            if val and val.lower() not in seen_tags:
                seen_tags.add(val.lower())
                clean_tags.append(val)

        if created_at is None:
            ts = _now_iso()
            ts_ms = now_utc_ms()
        elif isinstance(created_at, datetime):
            ts = _now_iso(created_at)
            ts_ms = _iso_to_utc_ms(ts)
        else:
            ts = str(created_at).strip() or _now_iso()
            ts_ms = _iso_to_utc_ms(ts)

        with self._lock:
            if dedupe:
                existing = self.find_similar_memory(clean_content, kind=kind)
                if existing is not None:
                    merged_tags = list(existing.tags)
                    for t in clean_tags:
                        if t.lower() not in {x.lower() for x in merged_tags}:
                            merged_tags.append(t)
                    new_imp = max(existing.importance, imp)
                    now_ts = _now_iso()
                    new_ms = max(now_utc_ms(), int(existing.updated_at_ms) + 1)
                    conn = self._ensure_open()
                    conn.execute(
                        "UPDATE memories SET tags = ?, importance = ?, updated_at = ?, updated_at_ms = ? WHERE id = ?",
                        (json.dumps(merged_tags, ensure_ascii=False), new_imp, now_ts, new_ms, existing.id),
                    )
                    conn.execute("DELETE FROM memories_fts WHERE memory_id = ?", (existing.id,))
                    conn.execute(
                        "INSERT INTO memories_fts(memory_id, tokens, tags_tokens) VALUES (?, ?, ?)",
                        (
                            existing.id,
                            tokenize_for_fts(existing.content),
                            tokenize_for_fts(" ".join(merged_tags)),
                        ),
                    )
                    conn.commit()
                    existing.tags = merged_tags
                    existing.importance = new_imp
                    existing.updated_at = now_ts
                    existing.updated_at_ms = new_ms
                    return existing

            mem_id = f"mem_{uuid.uuid4().hex[:12]}"
            conn = self._ensure_open()
            conn.execute(
                """
                INSERT INTO memories(
                    id, kind, content, tags, source_session, importance,
                    created_at, updated_at, archived, updated_at_ms, deleted,
                    access_count, last_accessed_ms, decay_score
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 0, 0, 0, 1.0)
                """,
                (
                    mem_id,
                    kind,
                    clean_content,
                    json.dumps(clean_tags, ensure_ascii=False),
                    str(source_session or ""),
                    imp,
                    ts,
                    ts,
                    ts_ms,
                ),
            )
            conn.execute(
                "INSERT INTO memories_fts(memory_id, tokens, tags_tokens) VALUES (?, ?, ?)",
                (
                    mem_id,
                    tokenize_for_fts(clean_content),
                    tokenize_for_fts(" ".join(clean_tags)),
                ),
            )
            conn.commit()

        return MemoryItem(
            id=mem_id,
            kind=kind,
            content=clean_content,
            tags=clean_tags,
            source_session=str(source_session or ""),
            importance=imp,
            created_at=ts,
            updated_at=ts,
            archived=False,
            updated_at_ms=ts_ms,
            deleted=False,
            access_count=0,
            last_accessed_ms=0,
            decay_score=1.0,
        )

    def recall(
        self,
        query: str,
        *,
        top_k: int = 6,
        kinds: list[str] | None = None,
        now: datetime | None = None,
    ) -> list[MemoryItem]:
        """Recall active memories ranked by FTS5 BM25 + token overlap + recency decay + importance."""
        if top_k <= 0:
            return []
        fts_query = build_fts_query(query)
        if not fts_query:
            return []

        query_terms, strong_terms = _extract_query_terms(query)
        query_term_set = set(query_terms)
        strong_term_set = set(strong_terms)
        now_dt = now or datetime.now().astimezone()
        if now_dt.tzinfo is None:
            now_dt = now_dt.replace(tzinfo=timezone.utc)

        candidate_limit = max(24, top_k * 4)
        sql = """
            SELECT
                m.id, m.kind, m.content, m.tags, m.source_session,
                m.importance, m.created_at, m.updated_at, m.archived,
                m.updated_at_ms, m.deleted, m.access_count, m.last_accessed_ms, m.decay_score,
                bm25(memories_fts, 0.0, 1.0, 1.4) AS bm25_rank,
                v.id AS visual_id,
                v.captured_at AS visual_captured_at,
                v.location_hint AS visual_location_hint
            FROM memories_fts
            JOIN memories m ON m.id = memories_fts.memory_id
            LEFT JOIN visual_memories v ON v.memory_id = m.id AND v.deleted = 0
            WHERE memories_fts MATCH ?
              AND m.archived = 0
              AND m.deleted = 0
        """
        params: list[Any] = [fts_query]
        if kinds:
            valid_kinds = [k for k in kinds if k in _VALID_KINDS]
            if not valid_kinds:
                return []
            placeholders = ",".join("?" for _ in valid_kinds)
            sql += f" AND m.kind IN ({placeholders})"
            params.extend(valid_kinds)
        sql += " ORDER BY bm25_rank ASC LIMIT ?"
        params.append(candidate_limit)

        with self._lock:
            conn = self._ensure_open()
            try:
                rows = conn.execute(sql, params).fetchall()
            except sqlite3.OperationalError:
                return []

        scored: list[MemoryItem] = []
        for row in rows:
            item = self._row_to_memory(row)
            doc_text = f"{item.content} {' '.join(item.tags)}"
            doc_tokens = set(tokenize_for_fts(doc_text).split())

            strong_hits = len(strong_term_set & doc_tokens) if strong_term_set else 0
            all_hits = len(query_term_set & doc_tokens) if query_term_set else 0

            # Drop weak stray single-character matches when query contains concrete multi-char terms.
            if strong_term_set and strong_hits == 0 and all_hits <= 1:
                continue

            bm25_pos = max(0.0, -float(row["bm25_rank"]))
            bm25_norm = bm25_pos / (bm25_pos + 2.0) if bm25_pos > 0 else 0.0

            if strong_term_set:
                overlap_ratio = (
                    0.75 * (strong_hits / len(strong_term_set))
                    + 0.25 * (all_hits / max(1, len(query_term_set)))
                )
            else:
                overlap_ratio = all_hits / max(1, len(query_term_set))

            created_dt = _parse_iso(item.captured_at or item.updated_at or item.created_at)
            if created_dt is not None:
                age_days = max(0.0, (now_dt - created_dt).total_seconds() / 86400.0)
                recency = 0.15 + 0.85 * math.exp(-age_days / 30.0)
            else:
                recency = 0.5

            imp = min(1.0, max(0.0, item.importance))
            decay_mult = min(1.5, max(0.2, float(item.decay_score)))
            text_rel = 0.50 * bm25_norm + 0.50 * overlap_ratio
            final_score = text_rel * (0.60 + 0.20 * recency + 0.20 * imp) * decay_mult

            item.score = final_score
            scored.append(item)

        scored.sort(key=lambda m: (m.score, m.updated_at, m.id), reverse=True)
        top_items = scored[:top_k]
        if top_items:
            access_ms = int(now_dt.timestamp() * 1000)
            with self._lock:
                conn = self._ensure_open()
                conn.executemany(
                    "UPDATE memories SET access_count = access_count + 1, last_accessed_ms = ? WHERE id = ?",
                    [(access_ms, item.id) for item in top_items],
                )
                conn.commit()
            for item in top_items:
                item.access_count += 1
                item.last_accessed_ms = access_ms
        return top_items

    def forget_by_query(self, query: str, *, limit: int = 5) -> list[MemoryItem]:
        """Soft-archive memories matching `query` and return the archived items."""
        matches = self.recall(query, top_k=limit)
        if not matches:
            return []
        now_ts = _now_iso()
        base_ms = now_utc_ms()
        with self._lock:
            conn = self._ensure_open()
            for item in matches:
                new_ms = max(base_ms, int(item.updated_at_ms) + 1)
                conn.execute(
                    "UPDATE memories SET archived = 1, updated_at = ?, updated_at_ms = ? WHERE id = ? AND deleted = 0",
                    (now_ts, new_ms, item.id),
                )
                item.archived = True
                item.updated_at = now_ts
                item.updated_at_ms = new_ms
            conn.commit()
        return matches

    def delete_memory(self, memory_id: str) -> bool:
        """Tombstone-delete a memory row, purge its FTS entry, and remove any associated visual photo."""
        clean_id = (memory_id or "").strip()
        if not clean_id:
            return False
        photo_paths: list[Path] = []
        now_ts = _now_iso()
        base_ms = now_utc_ms()
        with self._lock:
            conn = self._ensure_open()
            row = conn.execute(
                "SELECT updated_at_ms, deleted FROM memories WHERE id = ?",
                (clean_id,),
            ).fetchone()
            if row is None or bool(row["deleted"]):
                return False

            new_ms = max(base_ms, int(row["updated_at_ms"] or 0) + 1)
            vis_rows = conn.execute(
                "SELECT id, photo_relpath, updated_at_ms FROM visual_memories WHERE memory_id = ?",
                (clean_id,),
            ).fetchall()
            for vr in vis_rows:
                resolved = self._safe_resolve_visual_relpath(str(vr["photo_relpath"]))
                if resolved is not None:
                    photo_paths.append(resolved)
                vis_ms = max(new_ms, int(vr["updated_at_ms"] or 0) + 1)
                conn.execute(
                    "UPDATE visual_memories SET deleted = 1, updated_at_ms = ? WHERE id = ?",
                    (vis_ms, vr["id"]),
                )

            conn.execute("DELETE FROM memories_fts WHERE memory_id = ?", (clean_id,))
            cur = conn.execute(
                "UPDATE memories SET deleted = 1, updated_at = ?, updated_at_ms = ? WHERE id = ? AND deleted = 0",
                (now_ts, new_ms, clean_id),
            )
            conn.commit()
            deleted = cur.rowcount > 0

        for path in photo_paths:
            try:
                if path.is_file():
                    path.unlink()
            except OSError:
                pass
        return deleted

    def list_memories(
        self,
        *,
        kind: str | None = None,
        query: str | None = None,
        include_archived: bool = False,
        limit: int = 50,
    ) -> list[MemoryItem]:
        if limit <= 0:
            return []
        if query and query.strip():
            return self.recall(
                query,
                top_k=limit,
                kinds=[kind] if kind else None,
            )

        sql = """
            SELECT
                m.id, m.kind, m.content, m.tags, m.source_session,
                m.importance, m.created_at, m.updated_at, m.archived,
                m.updated_at_ms, m.deleted, m.access_count, m.last_accessed_ms, m.decay_score,
                v.id AS visual_id,
                v.captured_at AS visual_captured_at,
                v.location_hint AS visual_location_hint
            FROM memories m
            LEFT JOIN visual_memories v ON v.memory_id = m.id AND v.deleted = 0
            WHERE m.deleted = 0
        """
        params: list[Any] = []
        if not include_archived:
            sql += " AND m.archived = 0"
        if kind:
            if kind not in _VALID_KINDS:
                return []
            sql += " AND m.kind = ?"
            params.append(kind)
        sql += " ORDER BY m.updated_at DESC, m.id DESC LIMIT ?"
        params.append(limit)

        with self._lock:
            conn = self._ensure_open()
            rows = conn.execute(sql, params).fetchall()
        return [self._row_to_memory(row) for row in rows]

    def _safe_resolve_visual_relpath(self, relpath: str) -> Path | None:
        if not relpath:
            return None
        root = self.visuals_dir.resolve()
        candidate = (self.base_dir / relpath).resolve()
        if not candidate.is_relative_to(root):
            return None
        return candidate

    def add_visual_memory(
        self,
        photo_bytes: bytes,
        caption: dict[str, Any],
        captured_at: datetime | str | None = None,
        *,
        source_session: str = "",
        importance: float = 0.75,
    ) -> VisualMemoryItem:
        if not photo_bytes:
            raise ValueError("photo_bytes must not be empty")

        if captured_at is None:
            cap_dt = datetime.now().astimezone()
            cap_iso = cap_dt.isoformat(timespec="seconds")
        elif isinstance(captured_at, datetime):
            cap_dt = captured_at if captured_at.tzinfo else captured_at.astimezone()
            cap_iso = cap_dt.isoformat(timespec="seconds")
        else:
            cap_iso = str(captured_at).strip() or _now_iso()
            cap_dt = _parse_iso(cap_iso) or datetime.now().astimezone()

        title = str(caption.get("title") or "").strip()
        summary = str(caption.get("summary") or "").strip()
        raw_objects = caption.get("objects") or []
        objects = [str(o).strip() for o in raw_objects if str(o).strip()]
        location_hint = str(caption.get("location_hint") or "").strip()

        parts: list[str] = []
        if title and (not summary or title not in summary):
            parts.append(title)
        if summary:
            parts.append(summary)
        if location_hint and location_hint not in " ".join(parts):
            parts.append(f"位置：{location_hint}")
        if objects:
            missing_objs = [o for o in objects if o not in " ".join(parts)]
            if missing_objs:
                parts.append(f"相关物品：{'、'.join(missing_objs)}")
        content = "；".join(parts) if parts else "第一视角视觉记忆照片"

        tags: list[str] = []
        for tag in [*objects, location_hint, title, "视觉记忆"]:
            clean_tag = str(tag).strip()
            if clean_tag and clean_tag not in tags:
                tags.append(clean_tag)

        visual_id = f"vis_{uuid.uuid4().hex[:12]}"
        mem_id = f"mem_{uuid.uuid4().hex[:12]}"
        stamp = cap_dt.strftime("%Y%m%d_%H%M%S")
        filename = f"{stamp}_{visual_id}.jpg"
        photo_relpath = f"visuals/{filename}"
        photo_abs = self._safe_resolve_visual_relpath(photo_relpath)
        if photo_abs is None:
            raise ValueError("Invalid visual memory path")

        _atomic_write_bytes(photo_abs, photo_bytes)
        imp = min(1.0, max(0.0, float(importance)))
        ts_ms = now_utc_ms() if captured_at is None else _iso_to_utc_ms(cap_iso)

        with self._lock:
            conn = self._ensure_open()
            try:
                conn.execute(
                    """
                    INSERT INTO memories(
                        id, kind, content, tags, source_session, importance,
                        created_at, updated_at, archived, updated_at_ms, deleted,
                        access_count, last_accessed_ms, decay_score
                    )
                    VALUES (?, 'visual', ?, ?, ?, ?, ?, ?, 0, ?, 0, 0, 0, 1.0)
                    """,
                    (
                        mem_id,
                        content,
                        json.dumps(tags, ensure_ascii=False),
                        str(source_session or ""),
                        imp,
                        cap_iso,
                        cap_iso,
                        ts_ms,
                    ),
                )
                conn.execute(
                    "INSERT INTO memories_fts(memory_id, tokens, tags_tokens) VALUES (?, ?, ?)",
                    (
                        mem_id,
                        tokenize_for_fts(content),
                        tokenize_for_fts(" ".join(tags)),
                    ),
                )
                conn.execute(
                    """
                    INSERT INTO visual_memories(
                        id, memory_id, photo_relpath, title, summary, objects_json,
                        location_hint, captured_at, updated_at_ms, deleted
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    """,
                    (
                        visual_id,
                        mem_id,
                        photo_relpath,
                        title,
                        summary,
                        json.dumps(objects, ensure_ascii=False),
                        location_hint,
                        cap_iso,
                        ts_ms,
                    ),
                )
                conn.commit()
            except Exception:
                conn.rollback()
                try:
                    photo_abs.unlink(missing_ok=True)
                except OSError:
                    pass
                raise

        return VisualMemoryItem(
            id=visual_id,
            memory_id=mem_id,
            photo_relpath=photo_relpath,
            title=title,
            summary=summary,
            objects=objects,
            location_hint=location_hint,
            captured_at=cap_iso,
            updated_at_ms=ts_ms,
            deleted=False,
        )

    def list_visual_memories(self, *, limit: int = 50) -> list[VisualMemoryItem]:
        if limit <= 0:
            return []
        with self._lock:
            conn = self._ensure_open()
            rows = conn.execute(
                """
                SELECT v.id, v.memory_id, v.photo_relpath, v.title, v.summary,
                       v.objects_json, v.location_hint, v.captured_at,
                       v.updated_at_ms, v.deleted
                FROM visual_memories v
                JOIN memories m ON m.id = v.memory_id
                WHERE m.archived = 0 AND m.deleted = 0 AND v.deleted = 0
                ORDER BY v.captured_at DESC, v.id DESC
                LIMIT ?
                """,
                (limit,),
            ).fetchall()

        return [self._row_to_visual(row) for row in rows]

    def get_visual_photo_path(self, visual_id: str) -> Path | None:
        clean_id = (visual_id or "").strip()
        if not clean_id:
            return None
        with self._lock:
            conn = self._ensure_open()
            row = conn.execute(
                "SELECT photo_relpath FROM visual_memories WHERE id = ? AND deleted = 0",
                (clean_id,),
            ).fetchone()
        if row is not None:
            resolved = self._safe_resolve_visual_relpath(str(row["photo_relpath"]))
            if resolved is not None and resolved.is_file():
                return resolved
        # Fallback check for synced file stored under visuals/{visual_id}.jpg
        try:
            safe_id = validate_visual_id(clean_id)
        except ValueError:
            return None
        if row is not None:
            fallback = self._safe_resolve_visual_relpath(f"visuals/{safe_id}.jpg")
            if fallback is not None and fallback.is_file():
                return fallback
        return None

    def delete_visual_memory(self, visual_id: str) -> bool:
        clean_id = (visual_id or "").strip()
        if not clean_id:
            return False
        with self._lock:
            conn = self._ensure_open()
            row = conn.execute(
                "SELECT memory_id, photo_relpath, updated_at_ms FROM visual_memories WHERE id = ? AND deleted = 0",
                (clean_id,),
            ).fetchone()
            if row is None:
                return False
            mem_id = str(row["memory_id"])
            vis_ms = max(now_utc_ms(), int(row["updated_at_ms"] or 0) + 1)
            photo_path = self._safe_resolve_visual_relpath(str(row["photo_relpath"]))
            # Tombstone the visual row directly first in case linked memory was already tombstoned
            conn.execute(
                "UPDATE visual_memories SET deleted = 1, updated_at_ms = ? WHERE id = ?",
                (vis_ms, clean_id),
            )
            conn.commit()
        if photo_path is not None:
            try:
                if photo_path.is_file():
                    photo_path.unlink()
            except OSError:
                pass
        self.delete_memory(mem_id)
        return True

    # ------------------------------------------------------------------
    # Diary Entries CRUD (《镜灵日记》)
    # ------------------------------------------------------------------

    def upsert_diary_entry(self, entry: DiaryEntry | dict[str, Any]) -> DiaryEntry:
        if isinstance(entry, DiaryEntry):
            data = entry.to_dict()
        else:
            data = dict(entry)

        diary_id = str(data.get("id") or "").strip() or f"diary_{uuid.uuid4().hex[:12]}"
        date_str = str(data.get("date_str") or "").strip()
        if not date_str:
            date_str = datetime.now().astimezone().strftime("%Y-%m-%d")
        persona_id = str(data.get("persona_id") or "").strip()
        title = str(data.get("title") or "").strip()
        body = str(data.get("body") or "").strip()
        dream_fragment = str(data.get("dream_fragment") or "").strip()
        photo_ids = _coerce_json_list(
            data.get("photo_ids") if "photo_ids" in data else data.get("photo_ids_json")
        )
        mood_snapshot = _coerce_json_dict(
            data.get("mood_snapshot") if "mood_snapshot" in data else data.get("mood_snapshot_json")
        )
        stats = _coerce_json_dict(
            data.get("stats") if "stats" in data else data.get("stats_json")
        )
        deleted = bool(data.get("deleted", False))

        base_ms = now_utc_ms()
        with self._lock:
            conn = self._ensure_open()
            existing = conn.execute(
                "SELECT created_at_ms, updated_at_ms FROM diary_entries WHERE id = ?",
                (diary_id,),
            ).fetchone()
            existing_created = int(existing["created_at_ms"]) if existing is not None else 0
            existing_updated = int(existing["updated_at_ms"]) if existing is not None else 0

            created_at_ms = int(data.get("created_at_ms") or 0) or existing_created or base_ms
            raw_updated = int(data.get("updated_at_ms") or 0)
            updated_at_ms = raw_updated if raw_updated > 0 else max(base_ms, existing_updated + 1)

            conn.execute(
                """
                INSERT INTO diary_entries(
                    id, date_str, persona_id, title, body, dream_fragment,
                    photo_ids_json, mood_snapshot_json, stats_json,
                    created_at_ms, updated_at_ms, deleted
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    date_str = excluded.date_str,
                    persona_id = excluded.persona_id,
                    title = excluded.title,
                    body = excluded.body,
                    dream_fragment = excluded.dream_fragment,
                    photo_ids_json = excluded.photo_ids_json,
                    mood_snapshot_json = excluded.mood_snapshot_json,
                    stats_json = excluded.stats_json,
                    created_at_ms = excluded.created_at_ms,
                    updated_at_ms = excluded.updated_at_ms,
                    deleted = excluded.deleted
                """,
                (
                    diary_id,
                    date_str,
                    persona_id,
                    title,
                    body,
                    dream_fragment,
                    json.dumps(photo_ids, ensure_ascii=False),
                    json.dumps(mood_snapshot, ensure_ascii=False),
                    json.dumps(stats, ensure_ascii=False),
                    created_at_ms,
                    updated_at_ms,
                    1 if deleted else 0,
                ),
            )
            conn.commit()

        return DiaryEntry(
            id=diary_id,
            date_str=date_str,
            persona_id=persona_id,
            title=title,
            body=body,
            dream_fragment=dream_fragment,
            photo_ids=photo_ids,
            mood_snapshot=mood_snapshot,
            stats=stats,
            created_at_ms=created_at_ms,
            updated_at_ms=updated_at_ms,
            deleted=deleted,
        )

    def get_diary_entry(
        self,
        diary_id: str,
        *,
        include_deleted: bool = False,
    ) -> DiaryEntry | None:
        clean_id = (diary_id or "").strip()
        if not clean_id:
            return None
        with self._lock:
            conn = self._ensure_open()
            sql = "SELECT * FROM diary_entries WHERE id = ?"
            if not include_deleted:
                sql += " AND deleted = 0"
            row = conn.execute(sql, (clean_id,)).fetchone()
        return self._row_to_diary(row) if row is not None else None

    def list_diary_entries(
        self,
        *,
        limit: int = 30,
        include_deleted: bool = False,
    ) -> list[DiaryEntry]:
        if limit <= 0:
            return []
        with self._lock:
            conn = self._ensure_open()
            where = "" if include_deleted else "WHERE deleted = 0"
            rows = conn.execute(
                f"""
                SELECT * FROM diary_entries
                {where}
                ORDER BY date_str DESC, created_at_ms DESC, id DESC
                LIMIT ?
                """,
                (limit,),
            ).fetchall()
        return [self._row_to_diary(r) for r in rows]

    def delete_diary_entry(self, diary_id: str) -> bool:
        clean_id = (diary_id or "").strip()
        if not clean_id:
            return False
        base_ms = now_utc_ms()
        with self._lock:
            conn = self._ensure_open()
            row = conn.execute(
                "SELECT updated_at_ms, deleted FROM diary_entries WHERE id = ?",
                (clean_id,),
            ).fetchone()
            if row is None or bool(row["deleted"]):
                return False
            new_ms = max(base_ms, int(row["updated_at_ms"] or 0) + 1)
            cur = conn.execute(
                "UPDATE diary_entries SET deleted = 1, updated_at_ms = ? WHERE id = ? AND deleted = 0",
                (new_ms, clean_id),
            )
            conn.commit()
            return cur.rowcount > 0

    # ------------------------------------------------------------------
    # Bidirectional Incremental Sync Helpers
    # ------------------------------------------------------------------

    def list_memories_since(self, since_ms: int) -> list[MemoryItem]:
        with self._lock:
            conn = self._ensure_open()
            rows = conn.execute(
                """
                SELECT id, kind, content, tags, source_session, importance,
                       created_at, updated_at, archived, updated_at_ms, deleted,
                       access_count, last_accessed_ms, decay_score
                FROM memories
                WHERE updated_at_ms > ?
                ORDER BY updated_at_ms ASC, id ASC
                """,
                (int(since_ms),),
            ).fetchall()
        return [self._row_to_memory(r) for r in rows]

    def list_visual_memories_since(self, since_ms: int) -> list[VisualMemoryItem]:
        with self._lock:
            conn = self._ensure_open()
            rows = conn.execute(
                """
                SELECT id, memory_id, photo_relpath, title, summary,
                       objects_json, location_hint, captured_at, updated_at_ms, deleted
                FROM visual_memories
                WHERE updated_at_ms > ?
                ORDER BY updated_at_ms ASC, id ASC
                """,
                (int(since_ms),),
            ).fetchall()
        return [self._row_to_visual(r) for r in rows]

    def list_diary_entries_since(self, since_ms: int) -> list[DiaryEntry]:
        with self._lock:
            conn = self._ensure_open()
            rows = conn.execute(
                """
                SELECT * FROM diary_entries
                WHERE updated_at_ms > ?
                ORDER BY updated_at_ms ASC, id ASC
                """,
                (int(since_ms),),
            ).fetchall()
        return [self._row_to_diary(r) for r in rows]

    def sync_upsert_memory(self, record: dict[str, Any]) -> bool:
        """Apply a single synced memory record using LWW + tombstone conflict resolution."""
        mem_id = str(record.get("id") or "").strip()
        if not mem_id or len(mem_id) > 128:
            return False
        kind = str(record.get("kind") or "fact").strip()
        if kind not in _VALID_KINDS:
            kind = "fact"
        incoming_deleted = bool(record.get("deleted", False))
        incoming_ts = int(record.get("updated_at_ms") or 0)
        if incoming_ts <= 0:
            incoming_ts = _iso_to_utc_ms(str(record.get("updated_at") or record.get("created_at") or ""))

        content = str(record.get("content") or "").strip()
        if not content and not incoming_deleted:
            return False
        tags = _coerce_json_list(record.get("tags"))
        source_session = str(record.get("source_session") or "")
        importance = min(1.0, max(0.0, float(record.get("importance", 0.5))))
        archived = bool(record.get("archived", False))
        access_count = max(0, int(record.get("access_count", 0) or 0))
        last_accessed_ms = max(0, int(record.get("last_accessed_ms", 0) or 0))
        decay_score = float(record.get("decay_score", 1.0) or 1.0)
        updated_at_iso = str(record.get("updated_at") or "").strip() or _ms_to_iso(incoming_ts)
        created_at_iso = str(record.get("created_at") or "").strip() or updated_at_iso

        photo_paths_to_unlink: list[Path] = []
        with self._lock:
            conn = self._ensure_open()
            existing = conn.execute(
                "SELECT updated_at_ms, deleted, content, created_at FROM memories WHERE id = ?",
                (mem_id,),
            ).fetchone()
            if existing is not None:
                if not _lww_should_apply(
                    int(existing["updated_at_ms"] or 0),
                    bool(existing["deleted"]),
                    incoming_ts,
                    incoming_deleted,
                ):
                    return False
                if not content:
                    content = str(existing["content"] or "")
                if not record.get("created_at") and existing["created_at"]:
                    created_at_iso = str(existing["created_at"])

            conn.execute(
                """
                INSERT INTO memories(
                    id, kind, content, tags, source_session, importance,
                    created_at, updated_at, archived, updated_at_ms, deleted,
                    access_count, last_accessed_ms, decay_score
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    kind = excluded.kind,
                    content = excluded.content,
                    tags = excluded.tags,
                    source_session = excluded.source_session,
                    importance = excluded.importance,
                    created_at = excluded.created_at,
                    updated_at = excluded.updated_at,
                    archived = excluded.archived,
                    updated_at_ms = excluded.updated_at_ms,
                    deleted = excluded.deleted,
                    access_count = MAX(memories.access_count, excluded.access_count),
                    last_accessed_ms = MAX(memories.last_accessed_ms, excluded.last_accessed_ms),
                    decay_score = excluded.decay_score
                """,
                (
                    mem_id,
                    kind,
                    content,
                    json.dumps(tags, ensure_ascii=False),
                    source_session,
                    importance,
                    created_at_iso,
                    updated_at_iso,
                    1 if archived else 0,
                    incoming_ts,
                    1 if incoming_deleted else 0,
                    access_count,
                    last_accessed_ms,
                    decay_score,
                ),
            )
            conn.execute("DELETE FROM memories_fts WHERE memory_id = ?", (mem_id,))
            if incoming_deleted:
                vis_rows = conn.execute(
                    "SELECT id, photo_relpath FROM visual_memories WHERE memory_id = ?",
                    (mem_id,),
                ).fetchall()
                for vr in vis_rows:
                    resolved = self._safe_resolve_visual_relpath(str(vr["photo_relpath"]))
                    if resolved is not None:
                        photo_paths_to_unlink.append(resolved)
            else:
                conn.execute(
                    "INSERT INTO memories_fts(memory_id, tokens, tags_tokens) VALUES (?, ?, ?)",
                    (
                        mem_id,
                        tokenize_for_fts(content),
                        tokenize_for_fts(" ".join(tags)),
                    ),
                )
            conn.commit()

        for p in photo_paths_to_unlink:
            try:
                if p.is_file():
                    p.unlink()
            except OSError:
                pass
        return True

    def sync_upsert_visual_memory(self, record: dict[str, Any]) -> bool:
        """Apply a single synced visual memory metadata record using LWW + tombstone resolution."""
        try:
            visual_id = validate_visual_id(str(record.get("id") or ""))
        except ValueError:
            return False

        incoming_deleted = bool(record.get("deleted", False))
        incoming_ts = int(record.get("updated_at_ms") or 0)
        captured_at = str(record.get("captured_at") or "").strip()
        if incoming_ts <= 0:
            incoming_ts = _iso_to_utc_ms(captured_at)
        if not captured_at:
            captured_at = _ms_to_iso(incoming_ts)

        memory_id = str(record.get("memory_id") or "").strip() or f"mem_vis_{visual_id}"
        title = str(record.get("title") or "").strip()
        summary = str(record.get("summary") or "").strip()
        objects = _coerce_json_list(
            record.get("objects") if "objects" in record else record.get("objects_json")
        )
        location_hint = str(record.get("location_hint") or "").strip()

        raw_relpath = str(record.get("photo_relpath") or "").strip().replace("\\", "/")
        if raw_relpath and self._safe_resolve_visual_relpath(raw_relpath) is not None:
            photo_relpath = raw_relpath
        else:
            photo_relpath = f"visuals/{visual_id}.jpg"

        unlink_path: Path | None = None
        with self._lock:
            conn = self._ensure_open()
            existing = conn.execute(
                "SELECT updated_at_ms, deleted, photo_relpath FROM visual_memories WHERE id = ?",
                (visual_id,),
            ).fetchone()
            if existing is not None:
                if not _lww_should_apply(
                    int(existing["updated_at_ms"] or 0),
                    bool(existing["deleted"]),
                    incoming_ts,
                    incoming_deleted,
                ):
                    return False
                # Preserve existing local photo_relpath if file already exists on disk
                existing_rel = str(existing["photo_relpath"] or "")
                existing_resolved = self._safe_resolve_visual_relpath(existing_rel)
                if existing_resolved is not None and existing_resolved.is_file():
                    photo_relpath = existing_rel

            # Ensure FK parent exists in memories
            parent = conn.execute("SELECT id FROM memories WHERE id = ?", (memory_id,)).fetchone()
            if parent is None:
                stub_content = "；".join(p for p in (title, summary) if p) or "第一视角视觉记忆照片"
                conn.execute(
                    """
                    INSERT INTO memories(
                        id, kind, content, tags, source_session, importance,
                        created_at, updated_at, archived, updated_at_ms, deleted,
                        access_count, last_accessed_ms, decay_score
                    ) VALUES (?, 'visual', ?, ?, 'sync', 0.75, ?, ?, 0, ?, ?, 0, 0, 1.0)
                    """,
                    (
                        memory_id,
                        stub_content,
                        json.dumps(objects, ensure_ascii=False),
                        captured_at,
                        captured_at,
                        incoming_ts,
                        1 if incoming_deleted else 0,
                    ),
                )
                if not incoming_deleted:
                    conn.execute(
                        "INSERT INTO memories_fts(memory_id, tokens, tags_tokens) VALUES (?, ?, ?)",
                        (
                            memory_id,
                            tokenize_for_fts(stub_content),
                            tokenize_for_fts(" ".join(objects)),
                        ),
                    )

            conn.execute(
                """
                INSERT INTO visual_memories(
                    id, memory_id, photo_relpath, title, summary, objects_json,
                    location_hint, captured_at, updated_at_ms, deleted
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    memory_id = excluded.memory_id,
                    photo_relpath = excluded.photo_relpath,
                    title = excluded.title,
                    summary = excluded.summary,
                    objects_json = excluded.objects_json,
                    location_hint = excluded.location_hint,
                    captured_at = excluded.captured_at,
                    updated_at_ms = excluded.updated_at_ms,
                    deleted = excluded.deleted
                """,
                (
                    visual_id,
                    memory_id,
                    photo_relpath,
                    title,
                    summary,
                    json.dumps(objects, ensure_ascii=False),
                    location_hint,
                    captured_at,
                    incoming_ts,
                    1 if incoming_deleted else 0,
                ),
            )
            conn.commit()
            if incoming_deleted:
                unlink_path = self._safe_resolve_visual_relpath(photo_relpath)

        if unlink_path is not None:
            try:
                if unlink_path.is_file():
                    unlink_path.unlink()
            except OSError:
                pass
        return True

    def sync_upsert_diary_entry(self, record: dict[str, Any]) -> bool:
        """Apply a single synced diary entry using LWW + tombstone conflict resolution."""
        diary_id = str(record.get("id") or "").strip()
        if not diary_id or len(diary_id) > 128:
            return False
        incoming_deleted = bool(record.get("deleted", False))
        incoming_ts = int(record.get("updated_at_ms") or 0)
        if incoming_ts <= 0:
            incoming_ts = int(record.get("created_at_ms") or 0) or now_utc_ms()

        with self._lock:
            conn = self._ensure_open()
            existing = conn.execute(
                "SELECT updated_at_ms, deleted FROM diary_entries WHERE id = ?",
                (diary_id,),
            ).fetchone()
            if existing is not None:
                if not _lww_should_apply(
                    int(existing["updated_at_ms"] or 0),
                    bool(existing["deleted"]),
                    incoming_ts,
                    incoming_deleted,
                ):
                    return False

            self.upsert_diary_entry(
                {
                    **record,
                    "id": diary_id,
                    "updated_at_ms": incoming_ts,
                    "deleted": incoming_deleted,
                }
            )
            return True

    def save_visual_photo_for_sync(self, visual_id: str, photo_bytes: bytes) -> Path:
        """Persist a synced JPEG photo under `memory/visuals/` for a validated visual_id."""
        safe_id = validate_visual_id(visual_id)
        if not photo_bytes:
            raise ValueError("photo_bytes must not be empty")

        with self._lock:
            conn = self._ensure_open()
            row = conn.execute(
                "SELECT photo_relpath, deleted FROM visual_memories WHERE id = ?",
                (safe_id,),
            ).fetchone()
            if row is not None and bool(row["deleted"]):
                raise KeyError(f"Visual memory {safe_id!r} is deleted")

            relpath = f"visuals/{safe_id}.jpg"
            if row is not None:
                cand = str(row["photo_relpath"] or "").strip()
                if cand and self._safe_resolve_visual_relpath(cand) is not None:
                    relpath = cand
                else:
                    conn.execute(
                        "UPDATE visual_memories SET photo_relpath = ? WHERE id = ?",
                        (relpath, safe_id),
                    )
                    conn.commit()

            dest = self._safe_resolve_visual_relpath(relpath)
            if dest is None:
                raise ValueError(f"Unsafe visual photo destination for {safe_id!r}")
            _atomic_write_bytes(dest, photo_bytes)
            return dest

    def list_missing_visual_photos(self) -> list[str]:
        """Return IDs of active (non-deleted) visual_memories whose local JPEG file is missing."""
        with self._lock:
            conn = self._ensure_open()
            rows = conn.execute(
                """
                SELECT v.id, v.photo_relpath
                FROM visual_memories v
                LEFT JOIN memories m ON m.id = v.memory_id
                WHERE v.deleted = 0 AND (m.deleted IS NULL OR m.deleted = 0)
                ORDER BY v.updated_at_ms ASC, v.id ASC
                """
            ).fetchall()
        missing: list[str] = []
        for row in rows:
            vid = str(row["id"])
            resolved = self._safe_resolve_visual_relpath(str(row["photo_relpath"]))
            if resolved is not None and resolved.is_file():
                continue
            try:
                safe_id = validate_visual_id(vid)
                fallback = self._safe_resolve_visual_relpath(f"visuals/{safe_id}.jpg")
                if fallback is not None and fallback.is_file():
                    continue
            except ValueError:
                continue
            missing.append(vid)
        return missing
