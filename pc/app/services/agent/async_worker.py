from __future__ import annotations

import asyncio
import contextlib
import inspect
import json
import logging
import os
import secrets
import shutil
import sqlite3
import threading
from collections.abc import Awaitable, Callable
from datetime import datetime
from pathlib import Path
from typing import Any

from app.config import BASE_DIR, Settings
from app.services.agent.guardrails import PathSandbox, _is_symlink_or_junction
from app.services.agent.registry import ToolSpec
from app.services.agent.tools_notes_todos import ToastFn, send_windows_toast

logger = logging.getLogger(__name__)

ProcessLauncher = Callable[[list[str], Path], Awaitable[Any]]

_SNAPSHOT_MAX_FILES = 1000


def _fmt_dt(dt: datetime) -> str:
    return dt.strftime("%Y-%m-%d %H:%M:%S")


def _parse_worker_output(stdout_text: str) -> str:
    """Extract clean summary text from `agy -p ... --output-format json` stdout."""
    text = (stdout_text or "").strip()
    if not text:
        return ""
    candidates: list[str] = [text]
    for line in reversed(text.splitlines()):
        stripped = line.strip()
        if stripped.startswith("{") and stripped not in candidates:
            candidates.append(stripped)

    for cand in candidates:
        try:
            obj = json.loads(cand)
        except json.JSONDecodeError:
            continue
        if isinstance(obj, dict):
            for key in ("response", "summary", "output", "result", "message"):
                val = obj.get(key)
                if isinstance(val, str) and val.strip():
                    return val.strip()[:2000]
            return json.dumps(obj, ensure_ascii=False)[:2000]
    return text[:2000]


def _snapshot_workdir(workdir: Path) -> dict[str, int]:
    """Capture lightweight {relative_path: mtime_ns} snapshot to detect created/changed files."""
    snap: dict[str, int] = {}
    if not workdir.exists() or not workdir.is_dir():
        return snap
    count = 0
    for dirpath, dirnames, filenames in os.walk(workdir, followlinks=False):
        cur = Path(dirpath)
        dirnames[:] = [d for d in dirnames if not _is_symlink_or_junction(cur / d)]
        for fname in filenames:
            count += 1
            if count > _SNAPSHOT_MAX_FILES:
                return snap
            fpath = cur / fname
            try:
                st = fpath.stat()
                rel = str(fpath.relative_to(workdir))
                snap[rel] = st.st_mtime_ns
            except OSError:
                continue
    return snap


async def _default_process_launcher(cmd: list[str], cwd: Path) -> asyncio.subprocess.Process:
    return await asyncio.create_subprocess_exec(
        *cmd,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
        cwd=str(cwd),
    )


async def _terminate_process_tree(proc: Any) -> None:
    """Safely terminate a worker subprocess (killing Windows child tree when applicable)."""
    pid = getattr(proc, "pid", None)
    if os.name == "nt" and isinstance(pid, int) and pid > 0 and isinstance(proc, asyncio.subprocess.Process):
        try:
            tk = await asyncio.create_subprocess_exec(
                "taskkill",
                "/PID",
                str(pid),
                "/T",
                "/F",
                stdout=asyncio.subprocess.DEVNULL,
                stderr=asyncio.subprocess.DEVNULL,
            )
            with contextlib.suppress(asyncio.TimeoutError):
                await asyncio.wait_for(tk.wait(), timeout=5.0)
            return
        except Exception:
            pass
    kill_fn = getattr(proc, "kill", None)
    if callable(kill_fn):
        with contextlib.suppress(Exception):
            res = kill_fn()
            if inspect.isawaitable(res):
                await res


class AsyncAgentWorkerManager:
    """Slow-track background heavy-task executor running isolated `agy` subprocesses."""

    def __init__(
        self,
        settings: Settings | None = None,
        *,
        sandbox: PathSandbox,
        db_path: Path | None = None,
        timeout_s: float = 300.0,
        process_launcher: ProcessLauncher | None = None,
        toast_fn: ToastFn | None = None,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        self._settings = settings
        self.sandbox = sandbox
        self.timeout_s = max(0.05, float(timeout_s))
        self._launcher: ProcessLauncher = process_launcher or _default_process_launcher
        self._toast_fn: ToastFn = toast_fn or send_windows_toast
        self._now_fn = now_fn or datetime.now

        resolved_db = (
            Path(db_path)
            if db_path is not None
            else (
                (settings.data_path / "assistant.db")
                if settings is not None
                else (BASE_DIR / "data" / "assistant.db")
            )
        )
        self.db_path = resolved_db
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._db_lock = threading.Lock()
        self._init_db()

        self._queue: asyncio.Queue[str] | None = None
        self._worker_task: asyncio.Task[None] | None = None
        self._active_job_id: str | None = None
        self._active_proc: Any = None
        self._active_comm_task: asyncio.Task[Any] | None = None
        self._cancelled_ids: set[str] = set()
        self._idle_event: asyncio.Event | None = None

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=5.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA busy_timeout=5000;")
        return conn

    def _init_db(self) -> None:
        with self._db_lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    conn.execute(
                        """
                        CREATE TABLE IF NOT EXISTS background_jobs (
                            job_id TEXT PRIMARY KEY,
                            title TEXT NOT NULL,
                            instruction TEXT NOT NULL,
                            workdir TEXT NOT NULL,
                            status TEXT NOT NULL,
                            created_at TEXT NOT NULL,
                            started_at TEXT,
                            finished_at TEXT,
                            output_summary TEXT NOT NULL DEFAULT '',
                            output_files_json TEXT NOT NULL DEFAULT '[]',
                            error TEXT NOT NULL DEFAULT '',
                            exit_code INTEGER,
                            notified_voice INTEGER NOT NULL DEFAULT 0,
                            session_id TEXT NOT NULL DEFAULT ''
                        )
                        """
                    )
                    conn.execute(
                        "CREATE INDEX IF NOT EXISTS idx_bg_jobs_created "
                        "ON background_jobs(created_at DESC)"
                    )

    def _resolve_agy_bin(self) -> str:
        raw_bin = self._settings.agy_bin if self._settings is not None else "agy"
        return shutil.which(raw_bin) or raw_bin

    def _build_scoped_prompt(self, title: str, instruction: str, workdir: Path) -> str:
        return (
            f"你正在执行用户的后台个人电脑任务「{title}」。\n"
            f"允许操作的工作目录严格限定在：{workdir}\n"
            "安全约束：\n"
            "1. 绝对不要访问、修改或删除允许目录之外的任何文件或系统目录。\n"
            "2. 禁止执行永久硬删除命令（如 rm -rf / Remove-Item 永久删除），如需清理请移入目录内的 `_trash_review` 文件夹或跳过。\n"
            "3. 任务完成后，用简洁中文总结执行结果与产出文件列表。\n\n"
            f"具体任务要求：\n{instruction}"
        )

    def _build_command(self, title: str, instruction: str, workdir: Path) -> list[str]:
        agy_bin = self._resolve_agy_bin()
        scoped_prompt = self._build_scoped_prompt(title, instruction, workdir)
        return [
            agy_bin,
            "-p",
            scoped_prompt,
            "--mode", "plan",
            "--add-dir",
            str(workdir),
            "--output-format",
            "json",
        ]

    # --- DB helpers ---

    def _row_to_dict(self, row: sqlite3.Row) -> dict[str, Any]:
        try:
            files = json.loads(row["output_files_json"]) if row["output_files_json"] else []
        except json.JSONDecodeError:
            files = []
        return {
            "job_id": row["job_id"],
            "title": row["title"],
            "instruction": row["instruction"],
            "workdir": row["workdir"],
            "status": row["status"],
            "created_at": row["created_at"],
            "started_at": row["started_at"],
            "finished_at": row["finished_at"],
            "output_summary": row["output_summary"],
            "output_files": files,
            "error": row["error"],
            "exit_code": row["exit_code"],
            "notified_voice": bool(row["notified_voice"]),
            "session_id": row["session_id"],
        }

    def _insert_job_sync(
        self,
        *,
        job_id: str,
        title: str,
        instruction: str,
        workdir: str,
        session_id: str,
    ) -> dict[str, Any]:
        created_at = _fmt_dt(self._now_fn())
        with self._db_lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    conn.execute(
                        """
                        INSERT INTO background_jobs (
                            job_id, title, instruction, workdir, status,
                            created_at, output_summary, output_files_json,
                            error, notified_voice, session_id
                        ) VALUES (?, ?, ?, ?, 'queued', ?, '', '[]', '', 0, ?)
                        """,
                        (job_id, title, instruction, workdir, created_at, session_id),
                    )
                row = conn.execute(
                    "SELECT * FROM background_jobs WHERE job_id = ?", (job_id,)
                ).fetchone()
        return self._row_to_dict(row)

    def _update_job_sync(self, job_id: str, **fields: Any) -> None:
        if not fields:
            return
        cols = []
        vals = []
        for k, v in fields.items():
            if k == "output_files":
                cols.append("output_files_json = ?")
                vals.append(json.dumps(v, ensure_ascii=False))
            else:
                cols.append(f"{k} = ?")
                vals.append(v)
        vals.append(job_id)
        with self._db_lock:
            with contextlib.closing(self._connect()) as conn:
                with conn:
                    conn.execute(
                        f"UPDATE background_jobs SET {', '.join(cols)} WHERE job_id = ?",
                        vals,
                    )

    def get_job(self, job_id: str) -> dict[str, Any] | None:
        with self._db_lock:
            with contextlib.closing(self._connect()) as conn:
                row = conn.execute(
                    "SELECT * FROM background_jobs WHERE job_id = ?", (job_id,)
                ).fetchone()
        return self._row_to_dict(row) if row is not None else None

    def list_jobs(self, limit: int = 20, status: str | None = None) -> list[dict[str, Any]]:
        clamped = max(1, min(int(limit), 100))
        with self._db_lock:
            with contextlib.closing(self._connect()) as conn:
                if status:
                    rows = conn.execute(
                        "SELECT * FROM background_jobs WHERE status = ? ORDER BY rowid DESC LIMIT ?",
                        (status, clamped),
                    ).fetchall()
                else:
                    rows = conn.execute(
                        "SELECT * FROM background_jobs ORDER BY rowid DESC LIMIT ?",
                        (clamped,),
                    ).fetchall()
        return [self._row_to_dict(r) for r in rows]

    def pop_finished_voice_notices(self) -> list[dict[str, Any]]:
        """Atomically fetch and mark un-spoken finished jobs for the next glasses turn."""
        with self._db_lock:
            with contextlib.closing(self._connect()) as conn:
                rows = conn.execute(
                    """
                    SELECT job_id, title, status, output_summary, error, finished_at
                    FROM background_jobs
                    WHERE status IN ('completed', 'failed', 'timeout') AND notified_voice = 0
                    ORDER BY rowid ASC
                    """
                ).fetchall()
                if not rows:
                    return []
                ids = [str(r["job_id"]) for r in rows]
                with conn:
                    conn.executemany(
                        "UPDATE background_jobs SET notified_voice = 1 WHERE job_id = ?",
                        [(jid,) for jid in ids],
                    )
        return [dict(r) for r in rows]

    # --- Queue & Worker Lifecycle ---

    def _ensure_loop_started(self) -> None:
        if self._queue is None:
            self._queue = asyncio.Queue()
        if self._idle_event is None:
            self._idle_event = asyncio.Event()
            self._idle_event.set()
        if self._worker_task is None or self._worker_task.done():
            self._worker_task = asyncio.create_task(self._worker_loop(), name="pc-agent-bg-worker")

    def start(self) -> asyncio.Task[None]:
        self._ensure_loop_started()
        assert self._worker_task is not None
        return self._worker_task

    async def stop(self) -> None:
        if self._active_proc is not None:
            await _terminate_process_tree(self._active_proc)
            self._active_proc = None
        if self._worker_task is not None:
            self._worker_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._worker_task
            self._worker_task = None

    async def wait_for_idle(self, timeout: float = 10.0) -> None:
        if self._idle_event is None:
            return
        await asyncio.wait_for(self._idle_event.wait(), timeout=timeout)

    async def _fire_toast_safe(self, title: str, body: str) -> bool:
        try:
            res = self._toast_fn(title, body)
            if inspect.isawaitable(res):
                return bool(await res)
            return bool(res)
        except Exception as exc:
            logger.debug("Worker toast failed (ignored): %s", exc)
            return False

    async def _worker_loop(self) -> None:
        assert self._queue is not None
        assert self._idle_event is not None
        while True:
            job_id = await self._queue.get()
            self._idle_event.clear()
            try:
                await self._run_single_job(job_id)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.exception("Unexpected error running background job %s: %s", job_id, exc)
            finally:
                self._active_job_id = None
                self._active_proc = None
                self._queue.task_done()
                if self._queue.empty():
                    self._idle_event.set()

    async def _run_single_job(self, job_id: str) -> None:
        if job_id in self._cancelled_ids:
            self._cancelled_ids.discard(job_id)
            return

        job = await asyncio.to_thread(self.get_job, job_id)
        if job is None or job["status"] != "queued":
            return

        try:
            workdir = self.sandbox.resolve_path(job["workdir"], must_exist=False, allow_dir=True)
            await asyncio.to_thread(workdir.mkdir, parents=True, exist_ok=True)
            before_snap = await asyncio.to_thread(_snapshot_workdir, workdir)
        except Exception as exc:
            finished_at = _fmt_dt(self._now_fn())
            err_msg = f"准备工作目录失败：{exc}"
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="failed",
                finished_at=finished_at,
                error=err_msg,
                notified_voice=0,
            )
            await self._fire_toast_safe(f"后台任务失败：{job['title']}", err_msg[:160])
            return

        if job_id in self._cancelled_ids:
            self._cancelled_ids.discard(job_id)
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="cancelled",
                finished_at=_fmt_dt(self._now_fn()),
                notified_voice=1,
            )
            return

        started_at = _fmt_dt(self._now_fn())
        await asyncio.to_thread(
            self._update_job_sync,
            job_id,
            status="running",
            started_at=started_at,
        )
        self._active_job_id = job_id

        cmd = self._build_command(job["title"], job["instruction"], workdir)
        try:
            proc = await self._launcher(cmd, workdir)
            self._active_proc = proc
        except Exception as exc:
            finished_at = _fmt_dt(self._now_fn())
            err_msg = f"无法启动后台 agy 进程：{exc}"
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="failed",
                finished_at=finished_at,
                error=err_msg,
                notified_voice=0,
            )
            await self._fire_toast_safe(f"后台任务失败：{job['title']}", err_msg)
            return

        # Re-check cancellation right after launcher resolves (catches cancel while launch was in-flight)
        if job_id in self._cancelled_ids:
            self._cancelled_ids.discard(job_id)
            await _terminate_process_tree(proc)
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="cancelled",
                finished_at=_fmt_dt(self._now_fn()),
                notified_voice=1,
            )
            return

        comm_task = asyncio.create_task(proc.communicate())
        self._active_comm_task = comm_task
        try:
            stdout_bytes, stderr_bytes = await asyncio.wait_for(
                comm_task,
                timeout=self.timeout_s,
            )
        except asyncio.TimeoutError:
            comm_task.cancel()
            await _terminate_process_tree(proc)
            with contextlib.suppress(BaseException):
                await comm_task
            finished_at = _fmt_dt(self._now_fn())
            err_msg = f"后台任务执行超时（超过 {self.timeout_s:g} 秒）"
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="timeout",
                finished_at=finished_at,
                error=err_msg,
                notified_voice=0,
            )
            await self._fire_toast_safe(f"后台任务超时：{job['title']}", err_msg)
            return
        except asyncio.CancelledError:
            comm_task.cancel()
            await _terminate_process_tree(proc)
            with contextlib.suppress(BaseException):
                await comm_task
            if job_id in self._cancelled_ids:
                self._cancelled_ids.discard(job_id)
                await asyncio.to_thread(
                    self._update_job_sync,
                    job_id,
                    status="cancelled",
                    finished_at=_fmt_dt(self._now_fn()),
                    notified_voice=1,
                )
                return
            raise
        finally:
            self._active_comm_task = None

        # Check if user cancelled while process was running
        if job_id in self._cancelled_ids:
            self._cancelled_ids.discard(job_id)
            finished_at = _fmt_dt(self._now_fn())
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="cancelled",
                finished_at=finished_at,
                notified_voice=1,
            )
            return

        stdout_text = (
            stdout_bytes.decode("utf-8", errors="replace")
            if isinstance(stdout_bytes, (bytes, bytearray))
            else str(stdout_bytes or "")
        )
        stderr_text = (
            stderr_bytes.decode("utf-8", errors="replace")
            if isinstance(stderr_bytes, (bytes, bytearray))
            else str(stderr_bytes or "")
        )
        rc = getattr(proc, "returncode", 0)
        exit_code = int(rc) if rc is not None else 0

        after_snap = await asyncio.to_thread(_snapshot_workdir, workdir)
        changed_files = sorted(
            rel
            for rel, mtime in after_snap.items()
            if rel not in before_snap or before_snap[rel] != mtime
        )[:100]

        finished_at = _fmt_dt(self._now_fn())
        if exit_code == 0:
            summary = _parse_worker_output(stdout_text) or "后台任务已完成。"
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="completed",
                finished_at=finished_at,
                output_summary=summary,
                output_files=changed_files,
                exit_code=exit_code,
                notified_voice=0,
            )
            await self._fire_toast_safe(f"后台任务完成：{job['title']}", summary[:160])
        else:
            err_msg = (stderr_text.strip() or stdout_text.strip() or f"进程退出码 {exit_code}")[:1000]
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="failed",
                finished_at=finished_at,
                error=err_msg,
                output_files=changed_files,
                exit_code=exit_code,
                notified_voice=0,
            )
            await self._fire_toast_safe(f"后台任务失败：{job['title']}", err_msg[:160])

    async def enqueue_job(
        self,
        *,
        title: str,
        instruction: str,
        workdir: str = "desktop",
        session_id: str = "",
    ) -> dict[str, Any]:
        resolved_dir = self.sandbox.resolve_folder(workdir)
        job_id = f"job_{secrets.token_hex(6)}"
        job = await asyncio.to_thread(
            self._insert_job_sync,
            job_id=job_id,
            title=title.strip(),
            instruction=instruction.strip(),
            workdir=str(resolved_dir),
            session_id=session_id,
        )
        self._ensure_loop_started()
        assert self._queue is not None
        assert self._idle_event is not None
        self._idle_event.clear()
        await self._queue.put(job_id)
        return job

    async def cancel_job(self, job_id: str) -> dict[str, Any]:
        job = await asyncio.to_thread(self.get_job, job_id)
        if job is None:
            return {"status": "error", "error": f"未找到后台任务：{job_id}"}
        if job["status"] in ("completed", "failed", "cancelled", "timeout"):
            return {
                "status": "ok",
                "job_id": job_id,
                "job_status": job["status"],
                "message": f"任务已处于终态（{job['status']}），无需取消。",
            }

        self._cancelled_ids.add(job_id)
        if job["status"] == "queued":
            await asyncio.to_thread(
                self._update_job_sync,
                job_id,
                status="cancelled",
                finished_at=_fmt_dt(self._now_fn()),
                notified_voice=1,
            )
            return {
                "status": "ok",
                "job_id": job_id,
                "job_status": "cancelled",
                "message": f"已取消排队中的后台任务「{job['title']}」。",
            }

        # Currently running
        if self._active_job_id == job_id:
            if self._active_proc is not None:
                await _terminate_process_tree(self._active_proc)
            if self._active_comm_task is not None and not self._active_comm_task.done():
                self._active_comm_task.cancel()
        await asyncio.to_thread(
            self._update_job_sync,
            job_id,
            status="cancelled",
            finished_at=_fmt_dt(self._now_fn()),
            notified_voice=1,
        )
        return {
            "status": "ok",
            "job_id": job_id,
            "job_status": "cancelled",
            "message": f"已终止正在运行的后台任务「{job['title']}」。",
        }

    # --- Tool Handlers & Spec Registration ---

    def _validate_submit_args(self, arguments: dict[str, Any]) -> None:
        title = str(arguments.get("title") or "").strip()
        instruction = str(arguments.get("instruction") or "").strip()
        workdir = str(arguments.get("workdir") or "desktop").strip()
        if not title:
            raise ValueError("后台任务标题不能为空。")
        if not instruction:
            raise ValueError("后台任务具体要求不能为空。")
        # Enforce strict sandbox validation BEFORE creating any PendingAction
        self.sandbox.resolve_folder(workdir)

    def _build_submit_summary(self, arguments: dict[str, Any]) -> str:
        title = str(arguments.get("title") or "").strip()
        instruction = str(arguments.get("instruction") or "").strip()
        workdir = self.sandbox.resolve_folder(str(arguments.get("workdir") or "desktop"))
        brief = instruction[:80] + ("…" if len(instruction) > 80 else "")
        return f"启动后台异步任务「{title}」，工作目录限定在 {workdir}，内容：{brief}"

    async def submit_background_task(
        self,
        title: str,
        instruction: str,
        workdir: str = "desktop",
        *,
        _confirmed: bool = False,
        _session_id: str = "",
    ) -> dict[str, Any]:
        if not _confirmed:
            return {
                "status": "denied",
                "reason": "confirmation_required",
                "error": "启动后台异步任务属于高风险操作，必须先经用户确认。",
            }
        self._validate_submit_args(
            {"title": title, "instruction": instruction, "workdir": workdir}
        )
        job = await self.enqueue_job(
            title=title,
            instruction=instruction,
            workdir=workdir,
            session_id=_session_id,
        )
        return {
            "status": "queued",
            "job_id": job["job_id"],
            "title": job["title"],
            "workdir": job["workdir"],
            "message": f"后台任务「{job['title']}」已提交执行，完成后我会第一时间通知你。",
        }

    async def check_background_tasks(
        self,
        job_id: str = "",
        limit: int = 10,
    ) -> dict[str, Any]:
        jid = (job_id or "").strip()
        if jid:
            job = await asyncio.to_thread(self.get_job, jid)
            if job is None:
                return {"status": "error", "error": f"未找到编号为 {jid} 的后台任务。"}
            return {"status": "ok", "job": job}

        jobs = await asyncio.to_thread(self.list_jobs, limit)
        counts = {
            "queued": sum(1 for j in jobs if j["status"] == "queued"),
            "running": sum(1 for j in jobs if j["status"] == "running"),
            "completed": sum(1 for j in jobs if j["status"] == "completed"),
            "failed": sum(1 for j in jobs if j["status"] in ("failed", "timeout")),
        }
        return {
            "status": "ok",
            "count": len(jobs),
            "summary_counts": counts,
            "jobs": jobs,
        }

    def build_tool_specs(self) -> list[ToolSpec]:
        return [
            ToolSpec(
                name="submit_background_task",
                description="派发复杂多步本地电脑任务给后台异步 Worker 执行（高风险操作，必须经用户确认；工作目录严格限定在白名单内）。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "title": {
                            "type": "string",
                            "description": "简短任务名称，如“整理桌面周报表格”。",
                        },
                        "instruction": {
                            "type": "string",
                            "description": "详细的任务执行指令。",
                        },
                        "workdir": {
                            "type": "string",
                            "description": "工作目录别名（desktop/downloads/workspace）或白名单内路径，默认 desktop。",
                            "default": "desktop",
                        },
                    },
                    "required": ["title", "instruction"],
                },
                risk="high_risk",
                handler=self.submit_background_task,
                summary_builder=self._build_submit_summary,
                validator=self._validate_submit_args,
                category="worker",
            ),
            ToolSpec(
                name="check_background_tasks",
                description="查询后台异步任务的执行进度、完成状态与结果摘要。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "job_id": {
                            "type": "string",
                            "description": "可选任务编号；留空则返回最近任务列表。",
                            "default": "",
                        },
                        "limit": {
                            "type": "integer",
                            "description": "返回最近任务条数，默认 10。",
                            "default": 10,
                        },
                    },
                },
                risk="read_only",
                handler=self.check_background_tasks,
                category="worker",
            ),
        ]
