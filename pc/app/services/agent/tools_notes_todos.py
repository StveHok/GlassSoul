from __future__ import annotations

import asyncio
import contextlib
import inspect
import logging
import os
import re
import sqlite3
import threading
import time
import uuid
from collections.abc import Awaitable, Callable
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

from app.services.agent.registry import ToolSpec

logger = logging.getLogger(__name__)

ToastFn = Callable[[str, str], Awaitable[bool] | bool]

# Safe PowerShell Windows Toast script: reads title/body ONLY from environment variables
# and XML-escapes them via SecurityElement.Escape to eliminate command/XML injection.
_WIN_TOAST_PS_SCRIPT = r"""
$ErrorActionPreference = 'Stop'
$title = [System.Security.SecurityElement]::Escape($env:XIAOLINK_TOAST_TITLE)
$body = [System.Security.SecurityElement]::Escape($env:XIAOLINK_TOAST_BODY)
[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null
[Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] | Out-Null
$xml = New-Object Windows.Data.Xml.Dom.XmlDocument
$xml.LoadXml("<toast><visual><binding template='ToastText02'><text id='1'>$title</text><text id='2'>$body</text></binding></visual></toast>")
$toast = New-Object Windows.UI.Notifications.ToastNotification $xml
$notifier = [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('XiaoLink Assistant')
$notifier.Show($toast)
"""


async def send_windows_toast(title: str, message: str, *, timeout_s: float = 5.0) -> bool:
    """Fire a best-effort Windows desktop toast notification without blocking or crashing."""
    if os.name != "nt":
        return False
    env = dict(os.environ)
    env["XIAOLINK_TOAST_TITLE"] = (title or "小灵助手")[:120]
    env["XIAOLINK_TOAST_BODY"] = (message or "")[:400]
    try:
        proc = await asyncio.create_subprocess_exec(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-WindowStyle",
            "Hidden",
            "-Command",
            _WIN_TOAST_PS_SCRIPT,
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.DEVNULL,
            env=env,
        )
        try:
            await asyncio.wait_for(proc.wait(), timeout=timeout_s)
        except asyncio.TimeoutError:
            with contextlib.suppress(Exception):
                proc.kill()
            return False
        return proc.returncode == 0
    except Exception as exc:
        logger.debug("Windows toast unavailable (non-fatal): %s", exc)
        return False


# ---------------------------------------------------------------------------
# Chinese natural-language relative & absolute time parser
# ---------------------------------------------------------------------------

_CN_DIGITS: dict[str, int] = {
    "零": 0,
    "〇": 0,
    "一": 1,
    "二": 2,
    "两": 2,
    "俩": 2,
    "三": 3,
    "四": 4,
    "五": 5,
    "六": 6,
    "七": 7,
    "八": 8,
    "九": 9,
}

_WEEKDAY_MAP: dict[str, int] = {
    "一": 0,
    "二": 1,
    "三": 2,
    "四": 3,
    "五": 4,
    "六": 5,
    "日": 6,
    "天": 6,
}

_NUM_TOKEN = r"(?:\d+(?:\.\d+)?|[零〇一二两俩三四五六七八九十]+)"


def parse_cn_number(token: str) -> float | None:
    """Parse an Arabic or simple Chinese numeral (0..99, plus decimals) to float."""
    s = (token or "").strip()
    if not s:
        return None
    if s == "半":
        return 0.5
    try:
        return float(s)
    except ValueError:
        pass

    if s == "十":
        return 10.0
    if "十" in s:
        left, _, right = s.partition("十")
        tens = 1 if left == "" else _CN_DIGITS.get(left)
        if tens is None:
            return None
        ones = 0 if right == "" else _CN_DIGITS.get(right)
        if ones is None:
            return None
        return float(tens * 10 + ones)

    if len(s) == 1 and s in _CN_DIGITS:
        return float(_CN_DIGITS[s])
    return None


def _apply_period_to_hour(hour: int, period: str) -> int:
    p = (period or "").strip()
    if not p:
        return hour
    if p in ("下午", "傍晚", "晚上", "今晚", "明晚", "后晚", "夜里", "夜间"):
        if 1 <= hour <= 11:
            return hour + 12
        return hour
    if p == "中午":
        if 1 <= hour <= 5:
            return hour + 12
        return hour
    if p == "凌晨":
        if hour == 12:
            return 0
        return hour
    # 早上 / 早晨 / 上午 / 今早 / 明早
    return hour


def parse_chinese_time(expr: str, *, now: datetime | None = None) -> datetime:
    """Parse Chinese relative ('20分钟后/半小时后/两小时后') & absolute ('明天上午9点/今天下午3点半/12月20日10点') time strings."""
    ref = now or datetime.now()
    raw = (expr or "").strip()
    if not raw:
        raise ValueError("提醒时间不能为空。")

    # Normalize full-width colons & spaces
    text = raw.replace("：", ":").strip()

    # 1. Direct ISO-8601 / YYYY-MM-DD HH:MM(:SS)
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%dT%H:%M:%S", "%Y-%m-%dT%H:%M"):
        try:
            parsed_iso = datetime.strptime(text, fmt)
            if ref.tzinfo is not None and parsed_iso.tzinfo is None:
                parsed_iso = parsed_iso.replace(tzinfo=ref.tzinfo)
            return parsed_iso
        except ValueError:
            pass

    compact = re.sub(r"\s+", "", text)

    # 2. Relative Chinese time expressions
    if re.search(r"半个?小时(?:以?后|之后|后)", compact):
        return ref + timedelta(minutes=30)
    if re.search(r"一刻钟(?:以?后|之后|后)", compact):
        return ref + timedelta(minutes=15)

    # e.g. "1小时30分钟后" / "两小时二十分钟后" / "1个半小时后"
    m_hr_half = re.search(rf"({_NUM_TOKEN})个?半小时(?:以?后|之后|后)?", compact)
    if m_hr_half:
        hrs = parse_cn_number(m_hr_half.group(1))
        if hrs is not None:
            return ref + timedelta(minutes=int(round((hrs + 0.5) * 60)))

    m_hr_min = re.search(
        rf"(?:过)?({_NUM_TOKEN})个?小时(?:零)?({_NUM_TOKEN})分(?:钟)?(?:以?后|之后|后)?",
        compact,
    )
    if m_hr_min:
        hrs = parse_cn_number(m_hr_min.group(1))
        mins = parse_cn_number(m_hr_min.group(2))
        if hrs is not None and mins is not None:
            return ref + timedelta(hours=hrs, minutes=mins)

    m_hr_suffix_half = re.search(rf"(?:过)?({_NUM_TOKEN})个?小时半(?:以?后|之后|后)?", compact)
    if m_hr_suffix_half:
        hrs = parse_cn_number(m_hr_suffix_half.group(1))
        if hrs is not None:
            return ref + timedelta(minutes=int(round((hrs + 0.5) * 60)))

    m_rel = re.search(
        rf"(?:过)?({_NUM_TOKEN})(?:个)?(天|日|小时|钟头|分钟|分|秒钟|秒)(?:以?后|之后|后)",
        compact,
    )
    if not m_rel and compact.startswith("过"):
        m_rel = re.search(
            rf"^过({_NUM_TOKEN})(?:个)?(天|日|小时|钟头|分钟|分|秒钟|秒)$",
            compact,
        )
    if m_rel:
        val = parse_cn_number(m_rel.group(1))
        unit = m_rel.group(2)
        if val is not None:
            if unit in ("秒", "秒钟"):
                return ref + timedelta(seconds=val)
            if unit in ("分", "分钟"):
                return ref + timedelta(minutes=val)
            if unit in ("小时", "钟头"):
                return ref + timedelta(hours=val)
            if unit in ("天", "日"):
                return ref + timedelta(days=val)

    # English relative fallback ("in 20 minutes", "20m", "2h")
    m_en_rel = re.match(
        r"^(?:in\s+)?(\d+(?:\.\d+)?)\s*(s|sec|secs|seconds?|m|min|mins|minutes?|h|hr|hrs|hours?|d|days?)$",
        text,
        re.IGNORECASE,
    )
    if m_en_rel:
        val = float(m_en_rel.group(1))
        unit = m_en_rel.group(2).lower()
        if unit.startswith("s"):
            return ref + timedelta(seconds=val)
        if unit.startswith("m"):
            return ref + timedelta(minutes=val)
        if unit.startswith("h"):
            return ref + timedelta(hours=val)
        if unit.startswith("d"):
            return ref + timedelta(days=val)

    # 3. Absolute Chinese date/time expressions
    target_date = ref.date()
    explicit_date = False
    explicit_year = False
    implicit_period = ""
    rest = compact

    # Date prefix: YYYY年M月D日/号 or M月D日/号
    m_ymd = re.match(r"^(?:(\d{4})年)?(\d{1,2})月(\d{1,2})[日号](.*)$", rest)
    if m_ymd:
        year_s, mon_s, day_s, tail = m_ymd.groups()
        year = int(year_s) if year_s else ref.year
        explicit_year = bool(year_s)
        explicit_date = True
        target_date = datetime(year, int(mon_s), int(day_s)).date()
        rest = tail
    else:
        # Relative day keywords
        for prefix, day_offset, period_hint in (
            ("大后天", 3, ""),
            ("后天", 2, ""),
            ("明天", 1, ""),
            ("明早", 1, "早上"),
            ("明晚", 1, "晚上"),
            ("今天", 0, ""),
            ("今早", 0, "早上"),
            ("今晚", 0, "晚上"),
        ):
            if rest.startswith(prefix):
                target_date = (ref + timedelta(days=day_offset)).date()
                explicit_date = True
                implicit_period = period_hint
                rest = rest[len(prefix) :]
                break
        else:
            m_wk = re.match(r"^(下下|下|本|这)?(?:周|星期)([一二三四五六日天])(.*)$", rest)
            if m_wk:
                wk_prefix, wk_day, tail = m_wk.groups()
                wd = _WEEKDAY_MAP[wk_day]
                delta_days = (wd - ref.weekday()) % 7
                if wk_prefix == "下":
                    # "下周一" means next week's Monday relative to current week
                    days_to_next_mon = 7 - ref.weekday()
                    delta_days = days_to_next_mon + wd
                elif wk_prefix == "下下":
                    days_to_next_mon = 14 - ref.weekday()
                    delta_days = days_to_next_mon + wd
                elif delta_days == 0 and wk_prefix is None:
                    delta_days = 7
                target_date = (ref + timedelta(days=delta_days)).date()
                explicit_date = True
                rest = tail

    # Period of day
    period = implicit_period
    for p_tok in ("凌晨", "早上", "早晨", "上午", "中午", "下午", "傍晚", "晚上", "夜里", "夜间"):
        if rest.startswith(p_tok):
            period = p_tok
            rest = rest[len(p_tok) :]
            break

    # Time of day
    hour: int | None = None
    minute: int = 0

    m_colon = re.match(r"^(\d{1,2}):(\d{1,2})$", rest)
    if m_colon:
        hour = int(m_colon.group(1))
        minute = int(m_colon.group(2))
    else:
        m_cn_time = re.match(
            rf"^({_NUM_TOKEN})[点时](?:(半|一刻|三刻)|(?:零)?({_NUM_TOKEN})分?|整)?$",
            rest,
        )
        if m_cn_time:
            h_val = parse_cn_number(m_cn_time.group(1))
            special_min = m_cn_time.group(2)
            m_tok = m_cn_time.group(3)
            if h_val is not None:
                hour = int(h_val)
                if special_min == "半":
                    minute = 30
                elif special_min == "一刻":
                    minute = 15
                elif special_min == "三刻":
                    minute = 45
                elif m_tok:
                    m_val = parse_cn_number(m_tok)
                    if m_val is None:
                        raise ValueError(f"无法解析分钟数：{expr}")
                    minute = int(m_val)

    if hour is None:
        if explicit_date and not rest:
            # Date only (e.g. "明天", "12月20日") -> default to 09:00
            hour = 9
            minute = 0
        else:
            raise ValueError(f"无法识别时间表达：「{expr}」。请说如“20分钟后”或“明天上午9点”。")

    hour = _apply_period_to_hour(hour, period)
    if not (0 <= hour <= 23 and 0 <= minute <= 59):
        raise ValueError(f"时间超出有效范围：{hour:02d}:{minute:02d}")

    candidate = datetime(
        target_date.year,
        target_date.month,
        target_date.day,
        hour,
        minute,
        0,
        tzinfo=ref.tzinfo,
    )

    # Roll forward if no explicit year / date and candidate is already in the past
    if not explicit_date and candidate <= ref:
        candidate = candidate + timedelta(days=1)
    elif explicit_date and not explicit_year and m_ymd and candidate <= ref:
        next_year = target_date.year + 1
        while True:
            try:
                candidate = datetime(
                    next_year,
                    target_date.month,
                    target_date.day,
                    hour,
                    minute,
                    0,
                    tzinfo=ref.tzinfo,
                )
                break
            except ValueError:
                next_year += 1

    return candidate


# ---------------------------------------------------------------------------
# SQLite Store for Todos, Flash Notes & Reminders (data/assistant.db)
# ---------------------------------------------------------------------------


def _fmt_dt(dt: datetime) -> str:
    return dt.strftime("%Y-%m-%d %H:%M:%S")


def _now_utc_ms() -> int:
    return int(time.time() * 1000)


def _dt_str_to_utc_ms(raw: str | None, fallback: int | None = None) -> int:
    text = (raw or "").strip()
    if text:
        for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M"):
            try:
                return int(datetime.strptime(text, fmt).astimezone().timestamp() * 1000)
            except ValueError:
                pass
        try:
            dt = datetime.fromisoformat(text.replace("Z", "+00:00"))
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone.utc)
            return int(dt.timestamp() * 1000)
        except ValueError:
            pass
    return int(fallback) if fallback is not None else _now_utc_ms()


def _lww_should_apply(
    local_ts: int,
    local_deleted: bool,
    incoming_ts: int,
    incoming_deleted: bool,
) -> bool:
    if incoming_ts > local_ts:
        return True
    if incoming_ts == local_ts:
        return bool(incoming_deleted) and not bool(local_deleted)
    return False


class NotesTodosStore:
    """Thread-safe SQLite store for todos, flash_notes, and reminders in data/assistant.db."""

    def __init__(
        self,
        db_path: Path,
        *,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._now_fn = now_fn or datetime.now
        self._lock = threading.Lock()
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=5.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA busy_timeout=5000;")
        return conn

    @staticmethod
    def _ensure_column(conn: sqlite3.Connection, table: str, column: str, ddl: str) -> None:
        cols = {str(r["name"]) for r in conn.execute(f"PRAGMA table_info({table})").fetchall()}
        if column not in cols:
            conn.execute(f"ALTER TABLE {table} ADD COLUMN {column} {ddl}")

    def _init_db(self) -> None:
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    conn.execute(
                        """
                        CREATE TABLE IF NOT EXISTS todos (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            sync_id TEXT NOT NULL DEFAULT '',
                            title TEXT NOT NULL,
                            due_at TEXT NOT NULL DEFAULT '',
                            priority TEXT NOT NULL DEFAULT 'normal',
                            status TEXT NOT NULL DEFAULT 'open',
                            created_at TEXT NOT NULL,
                            completed_at TEXT,
                            updated_at_ms INTEGER NOT NULL DEFAULT 0,
                            deleted INTEGER NOT NULL DEFAULT 0
                        )
                        """
                    )
                    conn.execute(
                        """
                        CREATE TABLE IF NOT EXISTS flash_notes (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            sync_id TEXT NOT NULL DEFAULT '',
                            content TEXT NOT NULL,
                            tags TEXT NOT NULL DEFAULT '',
                            created_at TEXT NOT NULL,
                            updated_at_ms INTEGER NOT NULL DEFAULT 0,
                            deleted INTEGER NOT NULL DEFAULT 0
                        )
                        """
                    )
                    conn.execute(
                        """
                        CREATE TABLE IF NOT EXISTS reminders (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            sync_id TEXT NOT NULL DEFAULT '',
                            message TEXT NOT NULL,
                            remind_at TEXT NOT NULL,
                            remind_at_ts REAL NOT NULL,
                            status TEXT NOT NULL DEFAULT 'pending',
                            repeat_rule TEXT NOT NULL DEFAULT '',
                            toast_sent INTEGER NOT NULL DEFAULT 0,
                            notified_voice INTEGER NOT NULL DEFAULT 0,
                            created_at TEXT NOT NULL,
                            fired_at TEXT,
                            updated_at_ms INTEGER NOT NULL DEFAULT 0,
                            deleted INTEGER NOT NULL DEFAULT 0
                        )
                        """
                    )

                    # Safe backward-compatible column migrations for pre-existing DBs
                    self._ensure_column(conn, "todos", "sync_id", "TEXT NOT NULL DEFAULT ''")
                    self._ensure_column(conn, "todos", "updated_at_ms", "INTEGER NOT NULL DEFAULT 0")
                    self._ensure_column(conn, "todos", "deleted", "INTEGER NOT NULL DEFAULT 0")

                    self._ensure_column(conn, "flash_notes", "sync_id", "TEXT NOT NULL DEFAULT ''")
                    self._ensure_column(conn, "flash_notes", "updated_at_ms", "INTEGER NOT NULL DEFAULT 0")
                    self._ensure_column(conn, "flash_notes", "deleted", "INTEGER NOT NULL DEFAULT 0")

                    self._ensure_column(conn, "reminders", "sync_id", "TEXT NOT NULL DEFAULT ''")
                    self._ensure_column(conn, "reminders", "repeat_rule", "TEXT NOT NULL DEFAULT ''")
                    self._ensure_column(conn, "reminders", "updated_at_ms", "INTEGER NOT NULL DEFAULT 0")
                    self._ensure_column(conn, "reminders", "deleted", "INTEGER NOT NULL DEFAULT 0")

                    # Backfill missing sync_id / updated_at_ms on legacy rows
                    fallback_ms = _now_utc_ms()
                    for row in conn.execute(
                        "SELECT id, sync_id, created_at, completed_at, updated_at_ms FROM todos WHERE sync_id = '' OR updated_at_ms = 0"
                    ).fetchall():
                        sid = str(row["sync_id"] or "").strip() or f"todo_{uuid.uuid4().hex[:12]}"
                        ms = int(row["updated_at_ms"] or 0) or _dt_str_to_utc_ms(
                            str(row["completed_at"] or row["created_at"] or ""),
                            fallback=fallback_ms,
                        )
                        conn.execute(
                            "UPDATE todos SET sync_id = ?, updated_at_ms = ? WHERE id = ?",
                            (sid, ms, row["id"]),
                        )

                    for row in conn.execute(
                        "SELECT id, sync_id, created_at, updated_at_ms FROM flash_notes WHERE sync_id = '' OR updated_at_ms = 0"
                    ).fetchall():
                        sid = str(row["sync_id"] or "").strip() or f"note_{uuid.uuid4().hex[:12]}"
                        ms = int(row["updated_at_ms"] or 0) or _dt_str_to_utc_ms(
                            str(row["created_at"] or ""),
                            fallback=fallback_ms,
                        )
                        conn.execute(
                            "UPDATE flash_notes SET sync_id = ?, updated_at_ms = ? WHERE id = ?",
                            (sid, ms, row["id"]),
                        )

                    for row in conn.execute(
                        "SELECT id, sync_id, created_at, fired_at, updated_at_ms FROM reminders WHERE sync_id = '' OR updated_at_ms = 0"
                    ).fetchall():
                        sid = str(row["sync_id"] or "").strip() or f"rem_{uuid.uuid4().hex[:12]}"
                        ms = int(row["updated_at_ms"] or 0) or _dt_str_to_utc_ms(
                            str(row["fired_at"] or row["created_at"] or ""),
                            fallback=fallback_ms,
                        )
                        conn.execute(
                            "UPDATE reminders SET sync_id = ?, updated_at_ms = ? WHERE id = ?",
                            (sid, ms, row["id"]),
                        )

                    conn.execute(
                        "CREATE INDEX IF NOT EXISTS idx_reminders_due "
                        "ON reminders(status, remind_at_ts)"
                    )
                    conn.execute(
                        "CREATE UNIQUE INDEX IF NOT EXISTS idx_todos_sync_id ON todos(sync_id)"
                    )
                    conn.execute(
                        "CREATE INDEX IF NOT EXISTS idx_todos_updated_ms ON todos(updated_at_ms)"
                    )
                    conn.execute(
                        "CREATE UNIQUE INDEX IF NOT EXISTS idx_notes_sync_id ON flash_notes(sync_id)"
                    )
                    conn.execute(
                        "CREATE INDEX IF NOT EXISTS idx_notes_updated_ms ON flash_notes(updated_at_ms)"
                    )
                    conn.execute(
                        "CREATE UNIQUE INDEX IF NOT EXISTS idx_reminders_sync_id ON reminders(sync_id)"
                    )
                    conn.execute(
                        "CREATE INDEX IF NOT EXISTS idx_reminders_updated_ms ON reminders(updated_at_ms)"
                    )

    # --- Todos ---

    def add_todo_sync(
        self,
        title: str,
        due_at: str = "",
        priority: str = "normal",
    ) -> dict[str, Any]:
        clean_title = (title or "").strip()
        if not clean_title:
            return {"status": "error", "error": "待办内容不能为空。"}
        prio = (priority or "normal").strip().lower()
        if prio not in ("low", "normal", "high"):
            prio = "normal"

        now = self._now_fn()
        resolved_due = (due_at or "").strip()
        if resolved_due:
            with contextlib.suppress(ValueError):
                resolved_due = _fmt_dt(parse_chinese_time(resolved_due, now=now))

        created_at = _fmt_dt(now)
        sync_id = f"todo_{uuid.uuid4().hex[:12]}"
        updated_at_ms = _now_utc_ms()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    cur = conn.execute(
                        """
                        INSERT INTO todos (sync_id, title, due_at, priority, status, created_at, updated_at_ms, deleted)
                        VALUES (?, ?, ?, ?, 'open', ?, ?, 0)
                        """,
                        (sync_id, clean_title, resolved_due, prio, created_at, updated_at_ms),
                    )
                    todo_id = int(cur.lastrowid or 0)
        return {
            "status": "ok",
            "todo": {
                "id": todo_id,
                "sync_id": sync_id,
                "title": clean_title,
                "due_at": resolved_due,
                "priority": prio,
                "status": "open",
                "created_at": created_at,
                "completed_at": None,
                "updated_at_ms": updated_at_ms,
                "deleted": False,
            },
            "message": f"已添加待办「{clean_title}」。",
        }

    def list_todos_sync(self, status: str = "open", limit: int = 20) -> dict[str, Any]:
        st = (status or "open").strip().lower()
        clamped = max(1, min(int(limit), 100))
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                if st in ("open", "done"):
                    rows = conn.execute(
                        "SELECT * FROM todos WHERE deleted = 0 AND status = ? ORDER BY id DESC LIMIT ?",
                        (st, clamped),
                    ).fetchall()
                else:
                    rows = conn.execute(
                        "SELECT * FROM todos WHERE deleted = 0 ORDER BY id DESC LIMIT ?",
                        (clamped,),
                    ).fetchall()
        items = [dict(r) for r in rows]
        return {"status": "ok", "filter": st, "count": len(items), "todos": items}

    def complete_todo_sync(
        self,
        todo_id: int | None = None,
        title_query: str = "",
    ) -> dict[str, Any]:
        now_s = _fmt_dt(self._now_fn())
        base_ms = _now_utc_ms()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                row = None
                if todo_id is not None:
                    row = conn.execute(
                        "SELECT * FROM todos WHERE id = ? AND deleted = 0",
                        (int(todo_id),),
                    ).fetchone()
                elif (title_query or "").strip():
                    q = f"%{title_query.strip()}%"
                    row = conn.execute(
                        "SELECT * FROM todos WHERE deleted = 0 AND status = 'open' AND title LIKE ? ORDER BY id DESC LIMIT 1",
                        (q,),
                    ).fetchone()
                if row is None:
                    return {"status": "error", "error": "未找到匹配的未完成待办事项。"}
                new_ms = max(base_ms, int(row["updated_at_ms"] or 0) + 1)
                with conn:
                    conn.execute(
                        "UPDATE todos SET status = 'done', completed_at = ?, updated_at_ms = ? WHERE id = ?",
                        (now_s, new_ms, row["id"]),
                    )
                updated = dict(row)
                updated["status"] = "done"
                updated["completed_at"] = now_s
                updated["updated_at_ms"] = new_ms
        return {
            "status": "ok",
            "todo": updated,
            "message": f"已将待办「{updated['title']}」标记为完成。",
        }

    def delete_todo_sync(self, todo_id: int) -> bool:
        base_ms = _now_utc_ms()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                row = conn.execute(
                    "SELECT updated_at_ms, deleted FROM todos WHERE id = ?",
                    (int(todo_id),),
                ).fetchone()
                if row is None or bool(row["deleted"]):
                    return False
                new_ms = max(base_ms, int(row["updated_at_ms"] or 0) + 1)
                with conn:
                    cur = conn.execute(
                        "UPDATE todos SET deleted = 1, updated_at_ms = ? WHERE id = ? AND deleted = 0",
                        (new_ms, int(todo_id)),
                    )
                    return cur.rowcount > 0

    # --- Flash Notes ---

    def add_flash_note_sync(self, content: str, tags: str | list[str] = "") -> dict[str, Any]:
        clean = (content or "").strip()
        if not clean:
            return {"status": "error", "error": "笔记内容不能为空。"}
        if isinstance(tags, list):
            tag_str = ",".join(str(t).strip() for t in tags if str(t).strip())
        else:
            tag_str = ",".join(t.strip() for t in re.split(r"[,，\s]+", str(tags or "")) if t.strip())
        created_at = _fmt_dt(self._now_fn())
        sync_id = f"note_{uuid.uuid4().hex[:12]}"
        updated_at_ms = _now_utc_ms()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    cur = conn.execute(
                        "INSERT INTO flash_notes (sync_id, content, tags, created_at, updated_at_ms, deleted) VALUES (?, ?, ?, ?, ?, 0)",
                        (sync_id, clean, tag_str, created_at, updated_at_ms),
                    )
                    note_id = int(cur.lastrowid or 0)
        return {
            "status": "ok",
            "note": {
                "id": note_id,
                "sync_id": sync_id,
                "content": clean,
                "tags": tag_str,
                "created_at": created_at,
                "updated_at_ms": updated_at_ms,
                "deleted": False,
            },
            "message": "已记下这条闪念笔记。",
        }

    def search_notes_sync(self, query: str = "", limit: int = 20) -> dict[str, Any]:
        q = (query or "").strip()
        clamped = max(1, min(int(limit), 100))
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                if q:
                    like = f"%{q}%"
                    rows = conn.execute(
                        """
                        SELECT * FROM flash_notes
                        WHERE deleted = 0 AND (content LIKE ? OR tags LIKE ?)
                        ORDER BY id DESC LIMIT ?
                        """,
                        (like, like, clamped),
                    ).fetchall()
                else:
                    rows = conn.execute(
                        "SELECT * FROM flash_notes WHERE deleted = 0 ORDER BY id DESC LIMIT ?",
                        (clamped,),
                    ).fetchall()
        items = [dict(r) for r in rows]
        return {"status": "ok", "query": q, "count": len(items), "notes": items}

    def delete_note_sync(self, note_id: int) -> bool:
        base_ms = _now_utc_ms()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                row = conn.execute(
                    "SELECT updated_at_ms, deleted FROM flash_notes WHERE id = ?",
                    (int(note_id),),
                ).fetchone()
                if row is None or bool(row["deleted"]):
                    return False
                new_ms = max(base_ms, int(row["updated_at_ms"] or 0) + 1)
                with conn:
                    cur = conn.execute(
                        "UPDATE flash_notes SET deleted = 1, updated_at_ms = ? WHERE id = ? AND deleted = 0",
                        (new_ms, int(note_id)),
                    )
                    return cur.rowcount > 0

    # --- Reminders ---

    def set_reminder_sync(
        self,
        message: str,
        time_expr: str,
        repeat_rule: str = "",
    ) -> dict[str, Any]:
        clean_msg = (message or "").strip()
        if not clean_msg:
            return {"status": "error", "error": "提醒内容不能为空。"}
        now = self._now_fn()
        try:
            target_dt = parse_chinese_time(time_expr, now=now)
        except ValueError as exc:
            return {"status": "error", "error": str(exc)}

        remind_at_str = _fmt_dt(target_dt)
        remind_at_ts = target_dt.timestamp()
        created_at = _fmt_dt(now)
        clean_repeat = (repeat_rule or "").strip()
        sync_id = f"rem_{uuid.uuid4().hex[:12]}"
        updated_at_ms = _now_utc_ms()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    cur = conn.execute(
                        """
                        INSERT INTO reminders (
                            sync_id, message, remind_at, remind_at_ts, status, repeat_rule,
                            toast_sent, notified_voice, created_at, updated_at_ms, deleted
                        ) VALUES (?, ?, ?, ?, 'pending', ?, 0, 0, ?, ?, 0)
                        """,
                        (
                            sync_id,
                            clean_msg,
                            remind_at_str,
                            remind_at_ts,
                            clean_repeat,
                            created_at,
                            updated_at_ms,
                        ),
                    )
                    rem_id = int(cur.lastrowid or 0)
        return {
            "status": "ok",
            "reminder": {
                "id": rem_id,
                "sync_id": sync_id,
                "message": clean_msg,
                "remind_at": remind_at_str,
                "remind_at_ts": remind_at_ts,
                "status": "pending",
                "repeat_rule": clean_repeat,
                "created_at": created_at,
                "updated_at_ms": updated_at_ms,
                "deleted": False,
            },
            "seconds_until": max(0, int(remind_at_ts - now.timestamp())),
            "message": f"已设好提醒：将在 {remind_at_str} 提醒你「{clean_msg}」。",
        }

    def list_reminders_sync(self, include_fired: bool = False, limit: int = 20) -> dict[str, Any]:
        clamped = max(1, min(int(limit), 100))
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                if include_fired:
                    rows = conn.execute(
                        "SELECT * FROM reminders WHERE deleted = 0 ORDER BY remind_at_ts ASC LIMIT ?",
                        (clamped,),
                    ).fetchall()
                else:
                    rows = conn.execute(
                        "SELECT * FROM reminders WHERE deleted = 0 AND status = 'pending' ORDER BY remind_at_ts ASC LIMIT ?",
                        (clamped,),
                    ).fetchall()
        items = [dict(r) for r in rows]
        return {"status": "ok", "count": len(items), "reminders": items}

    def cancel_reminder_sync(self, reminder_id: int) -> bool:
        base_ms = _now_utc_ms()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                row = conn.execute(
                    "SELECT updated_at_ms FROM reminders WHERE id = ? AND status = 'pending' AND deleted = 0",
                    (int(reminder_id),),
                ).fetchone()
                if row is None:
                    return False
                new_ms = max(base_ms, int(row["updated_at_ms"] or 0) + 1)
                with conn:
                    cur = conn.execute(
                        "UPDATE reminders SET status = 'cancelled', notified_voice = 1, updated_at_ms = ? WHERE id = ? AND status = 'pending' AND deleted = 0",
                        (new_ms, int(reminder_id)),
                    )
                    return cur.rowcount > 0

    def claim_due_reminders_sync(self, now: datetime | None = None) -> list[dict[str, Any]]:
        """Transition due pending reminders to 'fired' and return them."""
        ref = now or self._now_fn()
        now_ts = ref.timestamp()
        fired_at = _fmt_dt(ref)
        base_ms = _now_utc_ms()
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                rows = conn.execute(
                    """
                    SELECT * FROM reminders
                    WHERE status = 'pending' AND deleted = 0 AND remind_at_ts <= ?
                    ORDER BY remind_at_ts ASC
                    """,
                    (now_ts,),
                ).fetchall()
                if not rows:
                    return []
                updates = [
                    (fired_at, max(base_ms, int(r["updated_at_ms"] or 0) + 1), int(r["id"]))
                    for r in rows
                ]
                with conn:
                    conn.executemany(
                        "UPDATE reminders SET status = 'fired', fired_at = ?, updated_at_ms = ? WHERE id = ?",
                        updates,
                    )
        claimed = []
        for r, upd in zip(rows, updates):
            item = dict(r)
            item["status"] = "fired"
            item["fired_at"] = fired_at
            item["updated_at_ms"] = upd[1]
            claimed.append(item)
        return claimed

    def mark_reminder_toast_sent_sync(self, reminder_id: int) -> None:
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    conn.execute(
                        "UPDATE reminders SET toast_sent = 1 WHERE id = ?",
                        (int(reminder_id),),
                    )

    def pop_due_voice_notices_sync(self) -> list[dict[str, Any]]:
        """Atomically fetch and mark un-spoken fired reminders as voice-notified."""
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                rows = conn.execute(
                    """
                    SELECT id, message, remind_at, fired_at
                    FROM reminders
                    WHERE status = 'fired' AND notified_voice = 0 AND deleted = 0
                    ORDER BY remind_at_ts ASC
                    """
                ).fetchall()
                if not rows:
                    return []
                ids = [int(r["id"]) for r in rows]
                with conn:
                    conn.executemany(
                        "UPDATE reminders SET notified_voice = 1 WHERE id = ?",
                        [(rid,) for rid in ids],
                    )
        return [dict(r) for r in rows]

    # --- Bidirectional Incremental Sync Helpers (UUID-keyed via sync_id) ---

    def list_todos_since(self, since_ms: int) -> list[dict[str, Any]]:
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                rows = conn.execute(
                    """
                    SELECT sync_id, title, due_at, priority, status, created_at, completed_at, updated_at_ms, deleted
                    FROM todos
                    WHERE updated_at_ms > ?
                    ORDER BY updated_at_ms ASC, sync_id ASC
                    """,
                    (int(since_ms),),
                ).fetchall()
        return [
            {
                "id": str(r["sync_id"]),
                "title": str(r["title"]),
                "due_at": str(r["due_at"] or ""),
                "priority": str(r["priority"] or "normal"),
                "status": str(r["status"] or "open"),
                "created_at": str(r["created_at"] or ""),
                "completed_at": r["completed_at"],
                "updated_at_ms": int(r["updated_at_ms"] or 0),
                "deleted": bool(r["deleted"]),
            }
            for r in rows
        ]

    def list_notes_since(self, since_ms: int) -> list[dict[str, Any]]:
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                rows = conn.execute(
                    """
                    SELECT sync_id, content, tags, created_at, updated_at_ms, deleted
                    FROM flash_notes
                    WHERE updated_at_ms > ?
                    ORDER BY updated_at_ms ASC, sync_id ASC
                    """,
                    (int(since_ms),),
                ).fetchall()
        return [
            {
                "id": str(r["sync_id"]),
                "content": str(r["content"]),
                "tags": str(r["tags"] or ""),
                "created_at": str(r["created_at"] or ""),
                "updated_at_ms": int(r["updated_at_ms"] or 0),
                "deleted": bool(r["deleted"]),
            }
            for r in rows
        ]

    def list_reminders_since(self, since_ms: int) -> list[dict[str, Any]]:
        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                rows = conn.execute(
                    """
                    SELECT sync_id, message, remind_at, remind_at_ts, status, repeat_rule,
                           created_at, fired_at, updated_at_ms, deleted
                    FROM reminders
                    WHERE updated_at_ms > ?
                    ORDER BY updated_at_ms ASC, sync_id ASC
                    """,
                    (int(since_ms),),
                ).fetchall()
        return [
            {
                "id": str(r["sync_id"]),
                "message": str(r["message"]),
                "remind_at": str(r["remind_at"] or ""),
                "remind_at_ts": float(r["remind_at_ts"] or 0.0),
                "status": str(r["status"] or "pending"),
                "repeat_rule": str(r["repeat_rule"] or ""),
                "created_at": str(r["created_at"] or ""),
                "fired_at": r["fired_at"],
                "updated_at_ms": int(r["updated_at_ms"] or 0),
                "deleted": bool(r["deleted"]),
            }
            for r in rows
        ]

    def sync_upsert_todo(self, record: dict[str, Any]) -> bool:
        sync_id = str(record.get("id") or record.get("sync_id") or "").strip()
        if not sync_id or len(sync_id) > 128:
            return False
        incoming_deleted = bool(record.get("deleted", False))
        incoming_ts = int(record.get("updated_at_ms") or 0)
        if incoming_ts <= 0:
            incoming_ts = _dt_str_to_utc_ms(str(record.get("completed_at") or record.get("created_at") or ""))

        title = str(record.get("title") or "").strip()
        if not title and not incoming_deleted:
            return False
        due_at = str(record.get("due_at") or "").strip()
        prio = str(record.get("priority") or "normal").strip().lower()
        if prio not in ("low", "normal", "high"):
            prio = "normal"
        status = str(record.get("status") or "open").strip().lower()
        if status not in ("open", "done"):
            status = "open"
        created_at = str(record.get("created_at") or "").strip() or _fmt_dt(self._now_fn())
        completed_at = record.get("completed_at")

        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                existing = conn.execute(
                    "SELECT id, title, created_at, updated_at_ms, deleted FROM todos WHERE sync_id = ?",
                    (sync_id,),
                ).fetchone()
                if existing is not None:
                    if not _lww_should_apply(
                        int(existing["updated_at_ms"] or 0),
                        bool(existing["deleted"]),
                        incoming_ts,
                        incoming_deleted,
                    ):
                        return False
                    if not title:
                        title = str(existing["title"] or "")
                    if not record.get("created_at") and existing["created_at"]:
                        created_at = str(existing["created_at"])
                    with conn:
                        conn.execute(
                            """
                            UPDATE todos
                            SET title = ?, due_at = ?, priority = ?, status = ?,
                                created_at = ?, completed_at = ?, updated_at_ms = ?, deleted = ?
                            WHERE id = ?
                            """,
                            (
                                title,
                                due_at,
                                prio,
                                status,
                                created_at,
                                completed_at,
                                incoming_ts,
                                1 if incoming_deleted else 0,
                                existing["id"],
                            ),
                        )
                    return True

                with conn:
                    conn.execute(
                        """
                        INSERT INTO todos (
                            sync_id, title, due_at, priority, status,
                            created_at, completed_at, updated_at_ms, deleted
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        (
                            sync_id,
                            title,
                            due_at,
                            prio,
                            status,
                            created_at,
                            completed_at,
                            incoming_ts,
                            1 if incoming_deleted else 0,
                        ),
                    )
                return True

    def sync_upsert_note(self, record: dict[str, Any]) -> bool:
        sync_id = str(record.get("id") or record.get("sync_id") or "").strip()
        if not sync_id or len(sync_id) > 128:
            return False
        incoming_deleted = bool(record.get("deleted", False))
        incoming_ts = int(record.get("updated_at_ms") or 0)
        if incoming_ts <= 0:
            incoming_ts = _dt_str_to_utc_ms(str(record.get("created_at") or ""))

        content = str(record.get("content") or "").strip()
        if not content and not incoming_deleted:
            return False
        raw_tags = record.get("tags", "")
        if isinstance(raw_tags, list):
            tag_str = ",".join(str(t).strip() for t in raw_tags if str(t).strip())
        else:
            tag_str = ",".join(t.strip() for t in re.split(r"[,，\s]+", str(raw_tags or "")) if t.strip())
        created_at = str(record.get("created_at") or "").strip() or _fmt_dt(self._now_fn())

        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                existing = conn.execute(
                    "SELECT id, content, created_at, updated_at_ms, deleted FROM flash_notes WHERE sync_id = ?",
                    (sync_id,),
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
                        created_at = str(existing["created_at"])
                    with conn:
                        conn.execute(
                            """
                            UPDATE flash_notes
                            SET content = ?, tags = ?, created_at = ?, updated_at_ms = ?, deleted = ?
                            WHERE id = ?
                            """,
                            (
                                content,
                                tag_str,
                                created_at,
                                incoming_ts,
                                1 if incoming_deleted else 0,
                                existing["id"],
                            ),
                        )
                    return True

                with conn:
                    conn.execute(
                        """
                        INSERT INTO flash_notes (sync_id, content, tags, created_at, updated_at_ms, deleted)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """,
                        (
                            sync_id,
                            content,
                            tag_str,
                            created_at,
                            incoming_ts,
                            1 if incoming_deleted else 0,
                        ),
                    )
                return True

    def sync_upsert_reminder(self, record: dict[str, Any]) -> bool:
        sync_id = str(record.get("id") or record.get("sync_id") or "").strip()
        if not sync_id or len(sync_id) > 128:
            return False
        incoming_deleted = bool(record.get("deleted", False))
        incoming_ts = int(record.get("updated_at_ms") or 0)
        if incoming_ts <= 0:
            incoming_ts = _dt_str_to_utc_ms(str(record.get("fired_at") or record.get("created_at") or ""))

        message = str(record.get("message") or "").strip()
        if not message and not incoming_deleted:
            return False
        remind_at = str(record.get("remind_at") or "").strip()
        raw_ts = record.get("remind_at_ts")
        if raw_ts is not None and raw_ts != "":
            remind_at_ts = float(raw_ts)
        else:
            remind_at_ts = _dt_str_to_utc_ms(remind_at, fallback=incoming_ts) / 1000.0
        if not remind_at and remind_at_ts > 0:
            remind_at = _fmt_dt(datetime.fromtimestamp(remind_at_ts))
        status = str(record.get("status") or "pending").strip().lower()
        if status not in ("pending", "fired", "cancelled"):
            status = "pending"
        repeat_rule = str(record.get("repeat_rule") or "").strip()
        created_at = str(record.get("created_at") or "").strip() or _fmt_dt(self._now_fn())
        fired_at = record.get("fired_at")

        with self._lock:
            with contextlib.closing(self._connect()) as conn:
                existing = conn.execute(
                    "SELECT id, message, created_at, updated_at_ms, deleted FROM reminders WHERE sync_id = ?",
                    (sync_id,),
                ).fetchone()
                notified_flag = 1 if status != "pending" else 0
                if existing is not None:
                    if not _lww_should_apply(
                        int(existing["updated_at_ms"] or 0),
                        bool(existing["deleted"]),
                        incoming_ts,
                        incoming_deleted,
                    ):
                        return False
                    if not message:
                        message = str(existing["message"] or "")
                    if not record.get("created_at") and existing["created_at"]:
                        created_at = str(existing["created_at"])
                    with conn:
                        conn.execute(
                            """
                            UPDATE reminders
                            SET message = ?, remind_at = ?, remind_at_ts = ?, status = ?,
                                repeat_rule = ?, toast_sent = ?, notified_voice = ?,
                                created_at = ?, fired_at = ?, updated_at_ms = ?, deleted = ?
                            WHERE id = ?
                            """,
                            (
                                message,
                                remind_at,
                                remind_at_ts,
                                status,
                                repeat_rule,
                                notified_flag,
                                notified_flag,
                                created_at,
                                fired_at,
                                incoming_ts,
                                1 if incoming_deleted else 0,
                                existing["id"],
                            ),
                        )
                    return True

                with conn:
                    conn.execute(
                        """
                        INSERT INTO reminders (
                            sync_id, message, remind_at, remind_at_ts, status, repeat_rule,
                            toast_sent, notified_voice, created_at, fired_at, updated_at_ms, deleted
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        (
                            sync_id,
                            message,
                            remind_at,
                            remind_at_ts,
                            status,
                            repeat_rule,
                            notified_flag,
                            notified_flag,
                            created_at,
                            fired_at,
                            incoming_ts,
                            1 if incoming_deleted else 0,
                        ),
                    )
                return True

    # --- Async tool wrappers ---

    async def add_todo(self, title: str, due_at: str = "", priority: str = "normal") -> dict[str, Any]:
        return await asyncio.to_thread(self.add_todo_sync, title, due_at, priority)

    async def list_todos(self, status: str = "open", limit: int = 20) -> dict[str, Any]:
        return await asyncio.to_thread(self.list_todos_sync, status, limit)

    async def complete_todo(
        self,
        todo_id: int | None = None,
        title_query: str = "",
    ) -> dict[str, Any]:
        return await asyncio.to_thread(self.complete_todo_sync, todo_id, title_query)

    async def add_flash_note(self, content: str, tags: str = "") -> dict[str, Any]:
        return await asyncio.to_thread(self.add_flash_note_sync, content, tags)

    async def search_notes(self, query: str = "", limit: int = 20) -> dict[str, Any]:
        return await asyncio.to_thread(self.search_notes_sync, query, limit)

    async def set_reminder(
        self,
        message: str,
        time_expr: str,
        repeat_rule: str = "",
    ) -> dict[str, Any]:
        return await asyncio.to_thread(self.set_reminder_sync, message, time_expr, repeat_rule)

    async def list_reminders(self, include_fired: bool = False, limit: int = 20) -> dict[str, Any]:
        return await asyncio.to_thread(self.list_reminders_sync, include_fired, limit)

    def build_tool_specs(self) -> list[ToolSpec]:
        return [
            ToolSpec(
                name="add_todo",
                description="添加一条个人待办事项（可附带截止时间与优先级）。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "title": {"type": "string", "description": "待办事项标题。"},
                        "due_at": {
                            "type": "string",
                            "description": "可选截止时间，如“今天下午5点”或“明天上午9点”。",
                            "default": "",
                        },
                        "priority": {
                            "type": "string",
                            "enum": ["low", "normal", "high"],
                            "default": "normal",
                        },
                    },
                    "required": ["title"],
                },
                risk="safe_write",
                handler=self.add_todo,
                category="notes",
            ),
            ToolSpec(
                name="list_todos",
                description="查询个人待办事项列表。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "status": {
                            "type": "string",
                            "enum": ["open", "done", "all"],
                            "default": "open",
                        },
                        "limit": {"type": "integer", "default": 20},
                    },
                },
                risk="read_only",
                handler=self.list_todos,
                category="notes",
            ),
            ToolSpec(
                name="complete_todo",
                description="将指定 ID 或标题关键词匹配的待办标记为已完成。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "todo_id": {"type": "integer", "description": "待办编号（可选）。"},
                        "title_query": {
                            "type": "string",
                            "description": "待办标题关键词（当未知编号时使用）。",
                            "default": "",
                        },
                    },
                },
                risk="safe_write",
                handler=self.complete_todo,
                category="notes",
            ),
            ToolSpec(
                name="add_flash_note",
                description="快速记录一条闪念笔记或灵感。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "content": {"type": "string", "description": "笔记内容。"},
                        "tags": {
                            "type": "string",
                            "description": "可选标签，多个标签用逗号分隔。",
                            "default": "",
                        },
                    },
                    "required": ["content"],
                },
                risk="safe_write",
                handler=self.add_flash_note,
                category="notes",
            ),
            ToolSpec(
                name="search_notes",
                description="按关键词检索已记录的闪念笔记；关键词为空时返回最新笔记。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "query": {"type": "string", "default": ""},
                        "limit": {"type": "integer", "default": 20},
                    },
                },
                risk="read_only",
                handler=self.search_notes,
                category="notes",
            ),
            ToolSpec(
                name="set_reminder",
                description="设定本地倒计时或定时提醒（支持中文相对时间如“20分钟后/半小时后”与绝对时间如“明天上午9点/今天下午3点半”）。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "message": {"type": "string", "description": "提醒事项内容。"},
                        "time_expr": {
                            "type": "string",
                            "description": "提醒时间表达，如“20分钟后”、“半小时后”、“明天上午9点”、“12月20日10点”。",
                        },
                    },
                    "required": ["message", "time_expr"],
                },
                risk="safe_write",
                handler=self.set_reminder,
                category="notes",
            ),
            ToolSpec(
                name="list_reminders",
                description="查看当前尚未触发（或全部）的提醒列表。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "include_fired": {"type": "boolean", "default": False},
                        "limit": {"type": "integer", "default": 20},
                    },
                },
                risk="read_only",
                handler=self.list_reminders,
                category="notes",
            ),
        ]


class ReminderWatcher:
    """Background 15s watcher firing Windows toast notifications & queueing voice notices."""

    def __init__(
        self,
        store: NotesTodosStore,
        *,
        interval_s: float = 15.0,
        toast_fn: ToastFn | None = None,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        self.store = store
        self.interval_s = max(0.05, float(interval_s))
        self._toast_fn: ToastFn = toast_fn or send_windows_toast
        self._now_fn = now_fn
        self._task: asyncio.Task[None] | None = None
        self._stop_event = asyncio.Event()

    async def _fire_toast_safe(self, title: str, body: str) -> bool:
        try:
            res = self._toast_fn(title, body)
            if inspect.isawaitable(res):
                return bool(await res)
            return bool(res)
        except Exception as exc:
            logger.debug("Reminder toast failed (ignored): %s", exc)
            return False

    async def check_once(self) -> list[dict[str, Any]]:
        """Scan for due reminders, fire best-effort toasts, and leave them queued for voice."""
        now = self._now_fn() if self._now_fn is not None else None
        due = await asyncio.to_thread(self.store.claim_due_reminders_sync, now)
        for rem in due:
            ok = await self._fire_toast_safe("小灵定时提醒", rem["message"])
            if ok:
                await asyncio.to_thread(self.store.mark_reminder_toast_sent_sync, int(rem["id"]))
                rem["toast_sent"] = 1
        return due

    def pop_due_voice_notices(self) -> list[dict[str, Any]]:
        """Return and mark all un-spoken fired reminders for the next glasses turn."""
        return self.store.pop_due_voice_notices_sync()

    async def _loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                await self.check_once()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning("ReminderWatcher tick error: %s", exc)
            try:
                await asyncio.wait_for(self._stop_event.wait(), timeout=self.interval_s)
            except asyncio.TimeoutError:
                continue

    def start(self) -> asyncio.Task[None]:
        if self._task is not None and not self._task.done():
            return self._task
        self._stop_event.clear()
        self._task = asyncio.create_task(self._loop(), name="reminder-watcher")
        return self._task

    async def stop(self) -> None:
        self._stop_event.set()
        if self._task is not None:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._task
            self._task = None
