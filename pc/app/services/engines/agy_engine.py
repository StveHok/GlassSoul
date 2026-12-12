from __future__ import annotations

import asyncio
import base64
import inspect
import json
import logging
import os
import re
import shutil
import time
from collections import OrderedDict
from contextlib import suppress
from pathlib import Path
from typing import Any

from app.config import BASE_DIR, Settings
from app.services.asr import normalize_quiet_wav_bytes, normalize_whisper_language
from app.services.engines.base import (
    EngineTurnResult,
    LLMEngine,
    TextChunkCallback,
    ToolExecutorFn,
    invoke_text_chunk,
)
from app.services.streaming import IncrementalAnswerExtractor
from app.services.tts.base import clean_text_for_voice
from app.services.vision_router import detect_visual_intent
from app.services.voice_commands import (
    detect_end_conversation_command,
    detect_voice_model_command,
    resolve_control_action,
)

logger = logging.getLogger(__name__)

_NEED_PHOTO_RE = re.compile(r"^\s*\[NEED_PHOTO\]\s*(.*)$", re.IGNORECASE | re.DOTALL)
_TOOL_CALL_PREFIX_RE = re.compile(r"^\s*\[TOOL_CALL\]\s*", re.IGNORECASE)
_ACP_STREAM_LIMIT = 4 * 1024 * 1024  # 4 MiB line buffer for JSON-RPC messages
_MAX_ACP_SESSIONS = 16
_AGY_MAX_TOOL_ROUNDS = 3


class AcpProcessError(RuntimeError):
    """Raised when the persistent `agy acp` subprocess exits, EOFs, or breaks its pipe."""


class AcpRpcError(RuntimeError):
    """Raised when `agy acp` returns a JSON-RPC error response."""


def parse_agy_json_output(stdout: str) -> dict[str, Any]:
    """Parse JSON emitted by legacy `agy -p ... --output-format json`.

    Real schema verified against local agy.exe:
    {
      "conversation_id": "<uuid>",
      "status": "SUCCESS",
      "response": "<text>",
      "duration_seconds": <float>,
      "num_turns": <int>,
      "usage": {...}
    }
    """
    text = (stdout or "").strip()
    if not text:
        raise ValueError("agy CLI returned empty stdout")

    try:
        parsed = json.loads(text)
        if isinstance(parsed, dict):
            return parsed
    except json.JSONDecodeError:
        pass

    # Fallback: scan lines from bottom in case CLI emitted non-JSON log lines first.
    for line in reversed(text.splitlines()):
        candidate = line.strip()
        if not candidate.startswith("{"):
            continue
        try:
            parsed = json.loads(candidate)
            if isinstance(parsed, dict) and ("response" in parsed or "conversation_id" in parsed):
                return parsed
        except json.JSONDecodeError:
            continue

    raise ValueError(f"Could not parse JSON from agy output: {text[:300]}")


def parse_need_photo_marker(response_text: str, fallback_question: str) -> tuple[bool, str]:
    """Check if agy emitted the `[NEED_PHOTO]` protocol marker."""
    m = _NEED_PHOTO_RE.match((response_text or "").strip())
    if not m:
        return False, ""
    detail = m.group(1).strip()
    first_line = detail.splitlines()[0].strip() if detail else ""
    return True, first_line or fallback_question


def parse_tool_call_marker(response_text: str) -> tuple[str, dict[str, Any]] | None:
    """Parse a gateway-side `[TOOL_CALL]{"name": ..., "arguments": {...}}` line."""
    raw = (response_text or "").strip()
    if not raw:
        return None
    if raw.startswith("```"):
        lines = raw.splitlines()
        if lines and lines[0].strip().startswith("```"):
            lines = lines[1:]
        if lines and lines[-1].strip() == "```":
            lines = lines[:-1]
        raw = "\n".join(lines).strip()

    candidates: list[str] = []
    if _TOOL_CALL_PREFIX_RE.match(raw):
        candidates.append(_TOOL_CALL_PREFIX_RE.sub("", raw, count=1).strip())
    for line in raw.splitlines():
        s = line.strip()
        if _TOOL_CALL_PREFIX_RE.match(s):
            candidates.append(_TOOL_CALL_PREFIX_RE.sub("", s, count=1).strip())

    decoder = json.JSONDecoder()
    for cand in candidates:
        brace_idx = cand.find("{")
        if brace_idx == -1:
            continue
        try:
            obj, _ = decoder.raw_decode(cand, brace_idx)
        except json.JSONDecodeError:
            continue
        if not isinstance(obj, dict):
            continue
        name = str(obj.get("name") or "").strip()
        if not name:
            continue
        raw_args = obj.get("arguments")
        if isinstance(raw_args, dict):
            args = raw_args
        elif isinstance(raw_args, str) and raw_args.strip():
            try:
                decoded_args = json.loads(raw_args)
                args = decoded_args if isinstance(decoded_args, dict) else {}
            except json.JSONDecodeError:
                args = {}
        else:
            args = {}
        return name, args
    return None


def format_tools_for_agy_prompt(tools: list[dict[str, Any]]) -> str:
    """Format OpenAI-style tool specs into a compact text protocol for readonly `agy`."""
    if not tools:
        return ""
    lines = [
        "【可用网关工具（由网关在安全白名单内执行）】",
        '当需要调用工具完成用户请求时，请严格只输出一行（不要附加其他解释）：[TOOL_CALL]{"name":"工具名","arguments":{参数JSON}}',
        "不要凭空编造未调用工具或未返回的结果。可用工具列表：",
    ]
    for spec in tools:
        if not isinstance(spec, dict):
            continue
        fn = spec.get("function") if isinstance(spec.get("function"), dict) else spec
        name = str(fn.get("name") or "").strip()
        if not name:
            continue
        desc = str(fn.get("description") or "").strip()
        params = fn.get("parameters") if isinstance(fn.get("parameters"), dict) else {}
        props = params.get("properties") if isinstance(params.get("properties"), dict) else {}
        required = set(params.get("required") or []) if isinstance(params.get("required"), list) else set()
        param_parts: list[str] = []
        for pname, pinfo in props.items():
            ptype = str(pinfo.get("type") or "any") if isinstance(pinfo, dict) else "any"
            req_mark = "*" if pname in required else ""
            pdesc = str(pinfo.get("description") or "").strip() if isinstance(pinfo, dict) else ""
            if pdesc:
                param_parts.append(f"{pname}{req_mark}:{ptype}({pdesc[:40]})")
            else:
                param_parts.append(f"{pname}{req_mark}:{ptype}")
        sig = ", ".join(param_parts)
        lines.append(f"- {name}({sig}): {desc}")
    return "\n".join(lines)


def _build_agy_confirmation_fallback(summary: str) -> str:
    clean = (summary or "").strip()
    if clean:
        return f"这个操作需要你确认一下：{clean}。如果没问题请说确认执行，不需要请说取消。"
    return "这个操作需要你确认一下。如果没问题请说确认执行，不需要请说取消。"


class _PrefixSuppressingStreamFilter:
    """Lightweight incremental filter suppressing `[NEED_PHOTO]` and/or `[TOOL_CALL]`.

    Handles:
    - `[NEED_PHOTO]` at stream start (when `suppress_need_photo=True`),
    - `[TOOL_CALL]` at stream start, inside a Markdown code fence (```` ```...\\n[TOOL_CALL] ````),
      or at the start of any subsequent line (when `suppress_tool_call=True`).
    """

    _ST_LINE_START = "line_start"
    _ST_LINE_BODY = "line_body"
    _ST_PASSTHROUGH = "passthrough"
    _ST_SUPPRESSED = "suppressed"

    def __init__(
        self,
        *,
        suppress_need_photo: bool = False,
        suppress_tool_call: bool = False,
    ) -> None:
        self._suppress_need_photo = bool(suppress_need_photo)
        self._suppress_tool_call = bool(suppress_tool_call)
        self._state: str = (
            self._ST_LINE_START
            if (self._suppress_need_photo or self._suppress_tool_call)
            else self._ST_PASSTHROUGH
        )
        self._at_stream_start: bool = True
        self._line_buf: str = ""
        self._held_fence: str = ""
        self._emitted_any: bool = False

    @property
    def emitted_any(self) -> bool:
        return self._emitted_any

    def _active_markers(self) -> tuple[str, ...]:
        markers: list[str] = []
        if self._suppress_need_photo and self._at_stream_start:
            markers.append("[need_photo]")
        if self._suppress_tool_call:
            markers.append("[tool_call]")
        return tuple(markers)

    def feed(self, chunk: str) -> str:
        if not chunk or self._state == self._ST_SUPPRESSED:
            return ""
        if self._state == self._ST_PASSTHROUGH:
            self._emitted_any = True
            return chunk

        out: list[str] = []
        i = 0
        n = len(chunk)
        while i < n:
            if self._state == self._ST_SUPPRESSED:
                break
            if self._state == self._ST_PASSTHROUGH:
                rest = chunk[i:]
                if rest:
                    out.append(rest)
                    self._emitted_any = True
                break
            if self._state == self._ST_LINE_BODY:
                nl_idx = chunk.find("\n", i)
                if nl_idx == -1:
                    rest = chunk[i:]
                    if rest:
                        out.append(rest)
                        self._emitted_any = True
                    break
                piece = chunk[i : nl_idx + 1]
                out.append(piece)
                self._emitted_any = True
                i = nl_idx + 1
                self._at_stream_start = False
                self._state = self._ST_LINE_START
                continue

            # _ST_LINE_START
            ch = chunk[i]
            i += 1
            self._line_buf += ch

            stripped = self._line_buf.lstrip(" \t\r")
            if not stripped:
                continue

            # Hold opening code-fence header line (e.g. ``` or ```json\n) when tool-call suppression is active
            if self._suppress_tool_call and not self._held_fence:
                if "```".startswith(stripped):
                    continue
                if stripped.startswith("```"):
                    if ch == "\n":
                        self._held_fence = self._line_buf
                        self._line_buf = ""
                        continue
                    if len(stripped) <= 24:
                        continue
                    # Unexpectedly long non-newline fence line -> treat as normal text

            # Blank line right after held fence or at stream start
            if stripped == "\n":
                if self._held_fence:
                    self._held_fence += self._line_buf
                    self._line_buf = ""
                    continue
                if self._at_stream_start:
                    out.append(self._line_buf)
                    self._line_buf = ""
                    self._emitted_any = True
                    continue

            lower = stripped.lower()
            markers = self._active_markers()

            if any(lower.startswith(m) for m in markers):
                self._state = self._ST_SUPPRESSED
                self._line_buf = ""
                self._held_fence = ""
                break

            if any(m.startswith(lower) for m in markers):
                continue

            # Diverged from all suppressed markers (and code fence) -> flush and continue
            emitted = self._held_fence + self._line_buf
            self._held_fence = ""
            self._line_buf = ""
            self._at_stream_start = False
            if emitted:
                out.append(emitted)
                self._emitted_any = True
            if self._suppress_tool_call:
                self._state = self._ST_LINE_START if ch == "\n" else self._ST_LINE_BODY
            else:
                self._state = self._ST_PASSTHROUGH

        return "".join(out)

    def flush(self) -> str:
        if self._state == self._ST_SUPPRESSED:
            self._line_buf = ""
            self._held_fence = ""
            return ""
        pending = self._held_fence + self._line_buf
        self._held_fence = ""
        self._line_buf = ""
        if not pending:
            return ""
        lower = pending.lstrip().lower()
        for m in self._active_markers():
            if lower.startswith(m):
                self._state = self._ST_SUPPRESSED
                return ""
        self._emitted_any = True
        return pending


def parse_acp_structured_turn(
    raw_text: str,
    *,
    fallback_transcript: str = "",
) -> tuple[dict[str, Any], bool]:
    """Robustly parse structured JSON from a native-audio ACP turn.

    Returns `(parsed_dict, was_structured_json)` and gracefully degrades to plain text
    + `[NEED_PHOTO]` detection if the model ever drifts from strict JSON formatting.
    """
    cleaned = (raw_text or "").strip()
    if cleaned.startswith("```"):
        lines = cleaned.splitlines()
        if lines and lines[0].strip().startswith("```"):
            lines = lines[1:]
        if lines and lines[-1].strip() == "```":
            lines = lines[:-1]
        cleaned = "\n".join(lines).strip()

    candidates: list[str] = [cleaned]
    first_brace = cleaned.find("{")
    last_brace = cleaned.rfind("}")
    if first_brace != -1 and last_brace > first_brace:
        extracted = cleaned[first_brace : last_brace + 1]
        if extracted != cleaned:
            candidates.append(extracted)

    for cand in candidates:
        if not cand:
            continue
        try:
            obj = json.loads(cand)
        except json.JSONDecodeError:
            continue
        if isinstance(obj, dict) and any(
            k in obj
            for k in (
                "transcript",
                "answer",
                "need_photo",
                "photo_question",
                "control_action",
                "end_conversation",
            )
        ):
            obj["end_conversation"] = bool(obj.get("end_conversation", False))
            return obj, True

    # Graceful fallback: model returned plain text or `[NEED_PHOTO]` marker.
    need_photo, photo_q = parse_need_photo_marker(cleaned, fallback_transcript)
    if need_photo:
        return {
            "transcript": fallback_transcript or "[语音提问]",
            "need_photo": True,
            "photo_question": photo_q,
            "control_action": "",
            "end_conversation": False,
            "answer": "",
        }, False

    return {
        "transcript": fallback_transcript or "[语音提问]",
        "need_photo": False,
        "photo_question": "",
        "control_action": "",
        "end_conversation": False,
        "answer": cleaned,
    }, False


def _extract_cached_tokens(usage: dict[str, Any] | None) -> int:
    if not isinstance(usage, dict):
        return 0
    for key in ("cachedReadTokens", "cacheReadTokens", "cached_read_tokens", "cache_read_tokens"):
        val = usage.get(key)
        if isinstance(val, (int, float)):
            return int(val)
    return 0


class AgyAcpClient:
    """Persistent async JSON-RPC 2.0 client managing a long-lived `agy acp` subprocess.

    Features:
    - Single long-lived `agy acp --dangerously-skip-permissions` daemon with `asyncio.Lock`.
    - 1-slot pre-warmed session pool (`_warm_pool_sid`): startup pre-warm populates the ~16K
      prompt cache so the user's very first glasses turn hits cached tokens (~2.2s instead of ~12s).
    - Multi-session isolation (`session_id -> acp_session_id`).
    - Instant model hot-switching via `session/set_model` without restarting the process.
    - Automatic crash/EOF/timeout recovery with transparent one-shot respawn & retry.
    """

    def __init__(
        self,
        settings: Settings,
        *,
        cwd: Path | None = None,
        on_security_denial: Any = None,
    ) -> None:
        self._settings = settings
        self._cwd = cwd or BASE_DIR
        self._on_security_denial = on_security_denial
        self._lock = asyncio.Lock()
        self._proc: asyncio.subprocess.Process | None = None
        self._stderr_task: asyncio.Task[None] | None = None
        self._req_id: int = 0
        self._initialized: bool = False
        self._prompt_capabilities: dict[str, Any] = {}

        self._session_map: OrderedDict[str, str] = OrderedDict()
        self._session_models: dict[str, str] = {}
        self._warm_pool_sid: str | None = None

        # Lock-free readable status fields
        self._warmed: bool = False
        self._warming: bool = False
        self._busy: bool = False
        self._active_model: str = settings.agy_model
        self._last_cached_tokens: int = 0
        self._last_error: str = ""
        self._denied_requests_count: int = 0

    def _effective_cwd(self) -> Path:
        if self._settings.agy_sandbox_readonly:
            sandbox_dir = self._settings.data_path / "acp_sandbox"
            sandbox_dir.mkdir(parents=True, exist_ok=True)
            return sandbox_dir
        return self._cwd

    def _resolve_agy_bin(self) -> str:
        return shutil.which(self._settings.agy_bin) or self._settings.agy_bin

    @property
    def is_ready(self) -> bool:
        return (
            self._proc is not None
            and self._proc.returncode is None
            and self._initialized
        )

    @property
    def is_busy(self) -> bool:
        return self._busy

    def status(self) -> dict[str, Any]:
        ready = self.is_ready
        return {
            "ready": ready,
            "warmed": self._warmed and ready,
            "warming": self._warming,
            "busy": self._busy,
            "model": self._active_model or self._settings.agy_model,
            "last_cached_tokens": self._last_cached_tokens,
            "last_error": self._last_error,
            "sandbox_readonly": self._settings.agy_sandbox_readonly,
            "denied_tool_requests": self._denied_requests_count,
            "capabilities": dict(self._prompt_capabilities),
        }

    async def _drain_stderr(self, stream: asyncio.StreamReader | None) -> None:
        if stream is None:
            return
        try:
            while True:
                line = await stream.readline()
                if not line:
                    break
                text = line.decode("utf-8", errors="replace").strip()
                if text:
                    logger.debug("[agy-acp stderr] %s", text[:300])
        except asyncio.CancelledError:
            raise
        except Exception:
            return

    async def _kill_proc_locked(self) -> None:
        proc = self._proc
        self._proc = None
        self._initialized = False
        self._warmed = False
        self._warm_pool_sid = None
        self._session_map.clear()
        self._session_models.clear()
        self._prompt_capabilities = {}

        stderr_task = self._stderr_task
        self._stderr_task = None

        if proc is not None:
            with suppress(Exception):
                if proc.stdin is not None and not proc.stdin.is_closing():
                    proc.stdin.close()
            if proc.returncode is None:
                pid = getattr(proc, "pid", None)
                if os.name == "nt" and isinstance(pid, int) and pid > 0:
                    # Kill the full Windows process tree (agy.exe + child node.exe / python.exe MCP servers)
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
                        with suppress(asyncio.TimeoutError, Exception):
                            await asyncio.wait_for(tk.wait(), timeout=5.0)
                    except Exception as exc:
                        logger.debug("taskkill /PID %s /T /F failed: %s", pid, exc)
                    with suppress(asyncio.TimeoutError, Exception):
                        await asyncio.wait_for(proc.wait(), timeout=2.0)

            if proc.returncode is None:
                with suppress(ProcessLookupError, OSError):
                    proc.terminate()
                try:
                    await asyncio.wait_for(proc.wait(), timeout=2.0)
                except asyncio.TimeoutError:
                    with suppress(ProcessLookupError, OSError):
                        proc.kill()
                    with suppress(Exception):
                        await asyncio.wait_for(proc.wait(), timeout=3.0)

        if stderr_task is not None and not stderr_task.done():
            stderr_task.cancel()
            with suppress(asyncio.CancelledError, Exception):
                await stderr_task

    async def _send_json_locked(self, payload: dict[str, Any]) -> None:
        proc = self._proc
        if proc is None or proc.returncode is not None or proc.stdin is None:
            raise AcpProcessError("agy acp process is not running")
        line = (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8")
        try:
            proc.stdin.write(line)
            await proc.stdin.drain()
        except (BrokenPipeError, ConnectionResetError, OSError) as exc:
            raise AcpProcessError(f"Failed writing to agy acp stdin: {exc}") from exc

    async def _handle_server_request_locked(self, msg: dict[str, Any]) -> None:
        """Hard-deny every agent->client permission/fs/terminal request in readonly sandbox mode."""
        req_id = msg.get("id")
        method = str(msg.get("method") or "")

        if self._settings.agy_sandbox_readonly:
            self._denied_requests_count += 1
            logger.warning(
                "SECURITY [sandbox_denied] Denied agy acp server request method=%s id=%s",
                method,
                req_id,
            )
            if callable(self._on_security_denial):
                with suppress(Exception):
                    self._on_security_denial(method)

            if method == "session/request_permission":
                await self._send_json_locked(
                    {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": {"outcome": {"outcome": "cancelled"}},
                    }
                )
                return

            await self._send_json_locked(
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "error": {
                        "code": -32000,
                        "message": "Denied by readonly glasses sandbox",
                    },
                }
            )
            return

        if method == "session/request_permission":
            options = (msg.get("params") or {}).get("options") or []
            chosen_id = None
            for opt in options:
                if isinstance(opt, dict) and str(opt.get("kind", "")).startswith("allow"):
                    chosen_id = opt.get("optionId")
                    break
            if chosen_id is None and options and isinstance(options[0], dict):
                chosen_id = options[0].get("optionId")
            result: dict[str, Any] = (
                {"outcome": {"outcome": "selected", "optionId": chosen_id}}
                if chosen_id is not None
                else {"outcome": {"outcome": "cancelled"}}
            )
            await self._send_json_locked({"jsonrpc": "2.0", "id": req_id, "result": result})
            return

        await self._send_json_locked(
            {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32601, "message": f"Unsupported client method: {method}"},
            }
        )

    async def _rpc_locked(
        self,
        method: str,
        params: dict[str, Any],
        *,
        timeout_s: float,
        collect_chunks: bool = False,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> tuple[dict[str, Any], str]:
        proc = self._proc
        if proc is None or proc.returncode is not None or proc.stdout is None:
            raise AcpProcessError("agy acp process is not running")

        self._req_id += 1
        req_id = self._req_id
        await self._send_json_locked(
            {
                "jsonrpc": "2.0",
                "id": req_id,
                "method": method,
                "params": params,
            }
        )

        chunks: list[str] = []
        deadline = time.monotonic() + timeout_s

        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError(f"agy acp RPC '{method}' timed out after {timeout_s:.1f}s")

            try:
                raw_line = await asyncio.wait_for(proc.stdout.readline(), timeout=remaining)
            except asyncio.TimeoutError as exc:
                raise TimeoutError(
                    f"agy acp RPC '{method}' timed out after {timeout_s:.1f}s"
                ) from exc

            if not raw_line:
                rc = proc.returncode
                raise AcpProcessError(f"agy acp stdout closed unexpectedly (EOF, returncode={rc})")

            text = raw_line.decode("utf-8", errors="replace").strip()
            if not text:
                continue

            try:
                msg = json.loads(text)
            except json.JSONDecodeError:
                logger.debug("[agy-acp non-json stdout] %s", text[:200])
                continue

            if not isinstance(msg, dict):
                continue

            # Matching RPC response for our request
            if "id" in msg and msg["id"] == req_id and "method" not in msg:
                if "error" in msg and msg["error"] is not None:
                    raise AcpRpcError(f"agy acp RPC '{method}' error: {msg['error']}")
                result = msg.get("result")
                return (result if isinstance(result, dict) else {}), "".join(chunks)

            # Server-to-client request (has both id and method)
            if "id" in msg and "method" in msg:
                await self._handle_server_request_locked(msg)
                continue

            # Notification (no id)
            if collect_chunks and msg.get("method") == "session/update":
                update = (msg.get("params") or {}).get("update") or {}
                if isinstance(update, dict) and update.get("sessionUpdate") == "agent_message_chunk":
                    content = update.get("content") or {}
                    if isinstance(content, dict) and content.get("type") == "text":
                        chunk_text = content.get("text")
                        if isinstance(chunk_text, str) and chunk_text:
                            chunks.append(chunk_text)
                            if on_text_chunk is not None:
                                await invoke_text_chunk(on_text_chunk, chunk_text)

    async def _ensure_started_locked(self) -> None:
        if self.is_ready:
            return

        await self._kill_proc_locked()
        agy_bin = self._resolve_agy_bin()
        eff_cwd = self._effective_cwd()
        if self._settings.agy_sandbox_readonly:
            cmd = [agy_bin, "acp"]
        else:
            cmd = [agy_bin, "acp", "--dangerously-skip-permissions"]
        logger.info(
            "Starting persistent agy acp subprocess (sandbox_readonly=%s, cwd=%s): %s",
            self._settings.agy_sandbox_readonly,
            eff_cwd,
            " ".join(cmd),
        )

        self._proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            cwd=str(eff_cwd),
            limit=_ACP_STREAM_LIMIT,
        )
        self._stderr_task = asyncio.create_task(self._drain_stderr(self._proc.stderr))

        init_result, _ = await self._rpc_locked(
            "initialize",
            {
                "protocolVersion": 1,
                "clientCapabilities": {},
                "clientInfo": {"name": "xiaolink-gateway", "version": "1.0"},
            },
            timeout_s=min(float(self._settings.agy_timeout_s), 30.0),
        )
        agent_caps = init_result.get("agentCapabilities") or {}
        self._prompt_capabilities = dict(agent_caps.get("promptCapabilities") or {})
        self._initialized = True
        self._active_model = self._settings.agy_model
        self._last_error = ""

    async def _create_acp_session_locked(self, model_id: str) -> str:
        eff_cwd = self._effective_cwd()
        res, _ = await self._rpc_locked(
            "session/new",
            {"cwd": str(eff_cwd), "mcpServers": []},
            timeout_s=min(float(self._settings.agy_timeout_s), 25.0),
        )
        sid = str(res.get("sessionId") or "").strip()
        if not sid:
            raise AcpRpcError(f"agy acp session/new did not return sessionId: {res}")

        await self._rpc_locked(
            "session/set_model",
            {"sessionId": sid, "modelId": model_id},
            timeout_s=15.0,
        )
        self._session_models[sid] = model_id
        self._active_model = model_id
        return sid

    async def _ensure_session_model_locked(self, acp_sid: str, model_id: str) -> None:
        if self._session_models.get(acp_sid) == model_id:
            return
        await self._rpc_locked(
            "session/set_model",
            {"sessionId": acp_sid, "modelId": model_id},
            timeout_s=15.0,
        )
        self._session_models[acp_sid] = model_id
        self._active_model = model_id

    async def _get_or_bind_session_locked(self, session_id: str, model_id: str) -> str:
        existing = self._session_map.get(session_id)
        if existing:
            self._session_map.move_to_end(session_id)
            await self._ensure_session_model_locked(existing, model_id)
            return existing

        # Bind the pre-warmed 1-slot session directly to the first incoming session_id
        # so the very first glasses turn hits the ~16K prompt cache!
        if self._warm_pool_sid is not None:
            acp_sid = self._warm_pool_sid
            self._warm_pool_sid = None
            await self._ensure_session_model_locked(acp_sid, model_id)
        else:
            acp_sid = await self._create_acp_session_locked(model_id)

        self._session_map[session_id] = acp_sid
        while len(self._session_map) > _MAX_ACP_SESSIONS:
            _, evicted_sid = self._session_map.popitem(last=False)
            self._session_models.pop(evicted_sid, None)
        return acp_sid

    async def start(self) -> None:
        async with self._lock:
            await self._ensure_started_locked()

    async def prewarm(self, *, force: bool = False) -> dict[str, Any]:
        """Ensure ACP daemon is alive and warm a 1-slot ACP session to populate the ~16K cache."""
        t0 = time.perf_counter()
        self._warming = True
        try:
            async with self._lock:
                await self._ensure_started_locked()
                model_id = self._settings.agy_model

                if not force and self._warmed and self._warm_pool_sid is not None:
                    await self._ensure_session_model_locked(self._warm_pool_sid, model_id)
                    elapsed_ms = int((time.perf_counter() - t0) * 1000)
                    return {
                        "warmed": True,
                        "already_warmed": True,
                        "model": model_id,
                        "latency_ms": elapsed_ms,
                        "cached_read_tokens": self._last_cached_tokens,
                    }

                sid = await self._create_acp_session_locked(model_id)
                result, _ = await self._rpc_locked(
                    "session/prompt",
                    {
                        "sessionId": sid,
                        "prompt": [
                            {
                                "type": "text",
                                "text": (
                                    "你是运行在小米AI眼镜上的实时语音视觉助手。"
                                    "后续对话请严格按每轮指令直接回答，不要调用任何工具。"
                                    "收到请只回复两个字母：OK"
                                ),
                            }
                        ],
                    },
                    timeout_s=float(self._settings.agy_timeout_s),
                    collect_chunks=True,
                )
                usage = result.get("usage") if isinstance(result, dict) else {}
                cached = _extract_cached_tokens(usage)
                if cached > 0:
                    self._last_cached_tokens = cached
                self._warm_pool_sid = sid
                self._warmed = True
                self._last_error = ""
                elapsed_ms = int((time.perf_counter() - t0) * 1000)
                logger.info(
                    "agy acp prewarmed model=%s sid=%s in %dms (usage=%s)",
                    model_id,
                    sid,
                    elapsed_ms,
                    usage,
                )
                return {
                    "warmed": True,
                    "already_warmed": False,
                    "model": model_id,
                    "latency_ms": elapsed_ms,
                    "usage": usage or {},
                    "cached_read_tokens": self._last_cached_tokens,
                }
        except Exception as exc:
            self._last_error = str(exc)
            logger.warning("agy acp prewarm failed: %s", exc)
            async with self._lock:
                if not self.is_ready:
                    await self._kill_proc_locked()
            raise
        finally:
            self._warming = False

    async def set_model(self, model_id: str) -> None:
        """Hot-switch model on all live warm ACP sessions without restarting the daemon."""
        target = model_id.strip()
        if not target:
            return
        self._active_model = target
        async with self._lock:
            if not self.is_ready:
                return
            live_sids: list[str] = []
            if self._warm_pool_sid:
                live_sids.append(self._warm_pool_sid)
            for sid in self._session_map.values():
                if sid not in live_sids:
                    live_sids.append(sid)

            try:
                for sid in live_sids:
                    await self._ensure_session_model_locked(sid, target)
            except (AcpProcessError, TimeoutError, BrokenPipeError, ConnectionResetError, OSError) as exc:
                logger.warning("agy acp died during set_model(%s); resetting daemon: %s", target, exc)
                self._last_error = str(exc)
                await self._kill_proc_locked()

    async def prompt_session(
        self,
        session_id: str,
        blocks: list[dict[str, Any]],
        *,
        timeout_s: float | None = None,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> tuple[str, dict[str, Any], int]:
        """Send multimodal content blocks to an ACP session with automatic crash/EOF recovery."""
        effective_timeout = float(timeout_s or self._settings.agy_timeout_s)
        model_id = self._settings.agy_model
        t0 = time.perf_counter()

        self._busy = True
        try:
            async with self._lock:
                last_exc: Exception | None = None
                for attempt in range(2):
                    emitted_any = False

                    async def _forward_chunk(text: str) -> None:
                        nonlocal emitted_any
                        emitted_any = True
                        await invoke_text_chunk(on_text_chunk, text)

                    chunk_cb = _forward_chunk if on_text_chunk is not None else None
                    try:
                        await self._ensure_started_locked()
                        acp_sid = await self._get_or_bind_session_locked(session_id, model_id)
                        result, reply_text = await self._rpc_locked(
                            "session/prompt",
                            {"sessionId": acp_sid, "prompt": blocks},
                            timeout_s=effective_timeout,
                            collect_chunks=True,
                            on_text_chunk=chunk_cb,
                        )
                        elapsed_ms = int((time.perf_counter() - t0) * 1000)
                        usage = result.get("usage") if isinstance(result, dict) else {}
                        cached = _extract_cached_tokens(usage)
                        self._last_cached_tokens = cached
                        self._warmed = True
                        self._last_error = ""
                        meta = {
                            "transport": "acp",
                            "acp_session_id": acp_sid,
                            "model": model_id,
                            "stop_reason": result.get("stopReason", "") if isinstance(result, dict) else "",
                            "usage": usage or {},
                            "cached_read_tokens": cached,
                            "recovered": attempt > 0,
                        }
                        return reply_text, meta, elapsed_ms
                    except (AcpProcessError, TimeoutError, BrokenPipeError, ConnectionResetError, OSError) as exc:
                        last_exc = exc
                        self._last_error = str(exc)
                        logger.warning(
                            "agy acp prompt attempt %d failed (%s); respawning daemon",
                            attempt + 1,
                            exc,
                        )
                        await self._kill_proc_locked()
                        if attempt == 0 and not emitted_any:
                            continue
                        raise

                assert last_exc is not None
                raise last_exc
        finally:
            self._busy = False

    def reset_session(self, session_id: str) -> None:
        sid = self._session_map.pop(session_id, None)
        if sid:
            self._session_models.pop(sid, None)

    async def sleep(self) -> None:
        """Terminate persistent `agy acp` and its child process tree for ultra-light standby."""
        async with self._lock:
            await self._kill_proc_locked()

    async def close(self) -> None:
        async with self._lock:
            await self._kill_proc_locked()


class AgyEngine(LLMEngine):
    """LLM Engine backed by persistent `agy acp` (native audio + vision) with legacy `agy -p` CLI fallback."""

    engine_name = "agy"

    def __init__(self, settings: Settings, *, on_security_denial: Any = None) -> None:
        self._settings = settings
        self._session_conversations: dict[str, str] = {}
        self._acp = AgyAcpClient(settings, on_security_denial=on_security_denial)

    def status(self) -> dict[str, Any]:
        return self._acp.status()

    @property
    def supports_native_audio(self) -> bool:
        return self._settings.agy_transport == "acp" and self._settings.agy_native_audio

    @property
    def supports_vision(self) -> bool:
        return True

    @property
    def supports_tool_calling(self) -> bool:
        return False

    @property
    def active_model(self) -> str:
        return self._settings.agy_model

    @property
    def is_busy(self) -> bool:
        return self._acp.is_busy

    def reset_session(self, session_id: str) -> None:
        self._session_conversations.pop(session_id, None)
        self._acp.reset_session(session_id)

    def get_conversation_id(self, session_id: str) -> str | None:
        return self._session_conversations.get(session_id)

    def get_acp_status(self) -> dict[str, Any]:
        st = self._acp.status()
        return {
            "agy_transport": self._settings.agy_transport,
            "agy_native_audio": self._settings.agy_native_audio,
            "agy_sandbox_readonly": st["sandbox_readonly"],
            "agy_sandbox_denied_requests": st["denied_tool_requests"],
            "agy_acp_ready": st["ready"],
            "agy_acp_warmed": st["warmed"],
            "agy_acp_warming": st["warming"],
            "agy_acp_model": st["model"],
            "agy_acp_last_cached_tokens": st["last_cached_tokens"],
        }

    async def ensure_prewarmed(self, *, force: bool = False) -> dict[str, Any]:
        if self._settings.agy_transport != "acp":
            return {"warmed": False, "skipped": True, "reason": "agy_transport is not 'acp'"}
        return await self._acp.prewarm(force=force)

    async def set_model(self, model_id: str) -> None:
        target = model_id.strip()
        if not target:
            return
        self._settings.agy_model = target
        if self._settings.agy_transport == "acp":
            await self._acp.set_model(target)

    async def sleep(self) -> None:
        """Terminate persistent `agy acp` and its entire child tree for ultra-light standby."""
        await self._acp.sleep()

    async def close(self) -> None:
        await self._acp.close()

    def _resolve_agy_bin(self) -> str:
        return shutil.which(self._settings.agy_bin) or self._settings.agy_bin

    def _language_instruction(self, language: str | None) -> str:
        lang = (language or self._settings.default_language or "zh").strip()
        lang_lower = lang.lower()
        lang_code = normalize_whisper_language(lang)
        if lang_lower in ("", "auto", "自动", "自动检测"):
            return "与用户说话的语言保持一致，简短自然口语回复。"
        if lang_code == "en" or lang_lower.startswith("en"):
            return "Respond in concise, natural spoken English (1-2 sentences, no Markdown)."
        if lang_code in ("zh", "yue") or lang_lower in (
            "chinese",
            "中文",
            "普通话",
            "mandarin",
            "cantonese",
            "粤语",
        ):
            return "使用自然简洁的中文口语（1到2句话，不要Markdown、星号或列表；如用户明显说英文则用英文回答）。"
        return f"Respond concisely in natural spoken {lang} (1-2 sentences, no Markdown)."

    def _build_acp_audio_instruction(
        self,
        *,
        has_image: bool,
        language: str | None,
        instructions: str | None,
        allow_need_photo: bool,
        system_prompt: str | None = None,
    ) -> str:
        extra_instr = (instructions or self._settings.default_instructions or "").strip()
        sys_head = (system_prompt or "").strip()
        lines = [
            sys_head
            if sys_head
            else "你是运行在小米 AI 眼镜上的实时语音视觉助手。不要调用任何工具、不要读写文件或执行命令。",
            self._language_instruction(language),
        ]
        if sys_head:
            lines.append("安全约束：不要直接调用底层文件系统或终端命令。")
        if extra_instr:
            lines.append(f"用户附加要求：{extra_instr}")

        if has_image:
            lines.append(
                "请听附带的用户语音并直接观察附带的图片，严格按字段顺序只输出一个合法 JSON 对象（不要代码块、不要额外解释，metadata字段必须在answer之前）："
                '{"transcript":"逐字转写用户语音","need_photo":false,"photo_question":"","control_action":"","end_conversation":false,"answer":"1到2句简洁口语回答"}'
            )
        elif allow_need_photo:
            lines.append(
                "请听附带的用户语音，严格按字段顺序只输出一个合法 JSON 对象（不要代码块、不要额外解释，metadata字段必须在answer之前）："
                '{"transcript":"逐字转写用户语音","need_photo":false,"photo_question":"","control_action":"","end_conversation":false,"answer":"1到2句简洁口语回答"}。'
                "规则1：只有当回答必须看到用户眼前画面、实物、屏幕或文字时，才将 need_photo 设为 true、"
                "photo_question 写简短查看重点、answer 留空字符串；否则 need_photo 设为 false 并直接给出简洁口语 answer。"
                '规则2：只有当用户明确要求切换AI模式/模型时填写 control_action：切到深度/高阶/Neon填 "switch_neon_high"，'
                '切到极速/日常/Hydrogen填 "switch_hydrogen_low"，其余所有情况必须留空字符串 ""。'
                '规则3：当用户表达结束对话意图（如“好了/没事了/不用聊了/退下/拜拜/先这样/谢谢不用了”且没有新问题）时，'
                '将 end_conversation 设为 true、need_photo 设为 false、answer 留空字符串 ""；其余情况 end_conversation 必须为 false。'
            )
        else:
            lines.append(
                "请听附带的用户语音，严格按字段顺序只输出一个合法 JSON 对象（不要代码块、不要额外解释，metadata字段必须在answer之前）："
                '{"transcript":"逐字转写用户语音","need_photo":false,"photo_question":"","control_action":"","end_conversation":false,"answer":"1到2句简洁口语回答"}。'
                '规则1：仅当用户明确要求切换AI模式/模型时填 control_action ("switch_neon_high" 或 "switch_hydrogen_low")，否则为 ""。'
                '规则2：当用户表达结束对话意图（如“好了/没事了/不用聊了/退下/拜拜/先这样/谢谢不用了”且没有新问题）时，'
                '将 end_conversation 设为 true、answer 留空字符串 ""；其余情况 end_conversation 必须为 false。'
            )
        return "\n".join(lines)

    def _build_acp_text_or_photo_instruction(
        self,
        transcript: str,
        *,
        has_image: bool,
        photo_question: str,
        language: str | None,
        instructions: str | None,
        allow_need_photo: bool,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
    ) -> str:
        extra_instr = (instructions or self._settings.default_instructions or "").strip()
        sys_head = (system_prompt or "").strip()
        has_tools = bool(tools)
        default_head = (
            "你是运行在小米 AI 眼镜上的实时语音视觉助手。不要直接调用底层文件系统或终端命令，只能通过下方网关工具协议请求操作。"
            if has_tools
            else "你是运行在小米 AI 眼镜上的实时语音视觉助手。不要调用任何工具、不要读写文件或执行命令。"
        )
        lines = [
            sys_head if sys_head else default_head,
            self._language_instruction(language),
        ]
        if sys_head:
            if has_tools:
                lines.append("安全约束：不要直接调用底层文件系统或终端命令，只能通过下方网关工具协议调用工具。")
            else:
                lines.append("安全约束：不要直接调用底层文件系统或终端命令。")
        if extra_instr:
            lines.append(f"用户附加要求：{extra_instr}")
        if has_tools and tools:
            lines.append(format_tools_for_agy_prompt(tools))

        if has_image:
            question = (photo_question or transcript).strip() or "请描述眼前看到的画面。"
            lines.append("请直接观察附带的眼镜拍摄图片，用1到2句简洁自然的口语回答用户问题，不要使用Markdown符号。")
            if transcript and photo_question and transcript != photo_question:
                lines.append(f"用户原话：{transcript}")
                lines.append(f"查看重点：{photo_question}")
            else:
                lines.append(f"用户问题：{question}")
        else:
            if allow_need_photo:
                lines.append(
                    "如果用户的问题必须看到当前画面、物体、屏幕或文字才能回答，切勿编造，请严格只输出一行："
                    "[NEED_PHOTO] <简短说明需要拍什么>"
                )
            lines.append(f"用户说：{transcript}")
        return "\n".join(lines)

    async def _execute_gateway_tool(
        self,
        tool_executor: ToolExecutorFn,
        name: str,
        arguments: dict[str, Any],
    ) -> dict[str, Any]:
        try:
            res = tool_executor(name, arguments)
            if inspect.isawaitable(res):
                res = await res
            if isinstance(res, dict):
                return res
            return {"status": "ok", "result": res}
        except Exception as exc:
            logger.warning("agy gateway tool '%s' execution failed: %s", name, exc)
            return {"status": "error", "error": str(exc)}

    def _build_tool_followup_prompt(
        self,
        *,
        tool_name: str,
        tool_result: dict[str, Any],
        transcript: str,
        is_pending_confirmation: bool,
        allow_more_tools: bool,
    ) -> str:
        serialized = json.dumps(tool_result, ensure_ascii=False)
        if is_pending_confirmation:
            return (
                f"[TOOL_RESULT] 工具 {tool_name} 需要用户确认，尚未执行：\n"
                f"{serialized}\n"
                "请立即用自然简洁的1到2句口语向用户复述操作计划，并提醒用户说“确认执行”或“取消”。"
                "不要声称操作已完成，也不要再输出 [TOOL_CALL]。"
            )
        if allow_more_tools:
            return (
                f"[TOOL_RESULT] 工具 {tool_name} 返回结果：\n"
                f"{serialized}\n"
                f"请根据以上真实工具结果继续回答用户问题（{transcript}）。"
                '如果还需要调用其他工具请严格只输出一行 [TOOL_CALL]{"name":"工具名","arguments":{参数JSON}}，'
                "否则直接用简洁自然口语作答，切勿编造未返回的内容。"
            )
        return (
            f"[TOOL_RESULT] 工具 {tool_name} 返回结果：\n"
            f"{serialized}\n"
            "本轮工具调用次数已达上限，请不要再输出 [TOOL_CALL]。"
            f"请直接根据已有真实工具结果用简洁自然口语回答用户问题（{transcript}）。"
        )

    async def _run_audio_turn_impl(
        self,
        session_id: str,
        audio_bytes: bytes,
        *,
        image_path: Path | None = None,
        image_bytes: bytes | None = None,
        language: str | None = None,
        instructions: str | None = None,
        allow_need_photo: bool = True,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> EngineTurnResult:
        _ = (tools, tool_executor)
        if not self.supports_native_audio:
            raise NotImplementedError("agy native audio requires AGY_TRANSPORT=acp and AGY_NATIVE_AUDIO=true")

        if image_bytes is None and image_path is not None:
            if await asyncio.to_thread(image_path.exists):
                image_bytes = await asyncio.to_thread(image_path.read_bytes)

        has_image = bool(image_bytes)
        normalized_audio = normalize_quiet_wav_bytes(audio_bytes)

        blocks: list[dict[str, Any]] = [
            {
                "type": "audio",
                "mimeType": "audio/wav",
                "data": base64.b64encode(normalized_audio).decode("ascii"),
            }
        ]
        if has_image and image_bytes is not None:
            blocks.append(
                {
                    "type": "image",
                    "mimeType": "image/jpeg",
                    "data": base64.b64encode(image_bytes).decode("ascii"),
                }
            )
        blocks.append(
            {
                "type": "text",
                "text": self._build_acp_audio_instruction(
                    has_image=has_image,
                    language=language,
                    instructions=instructions,
                    allow_need_photo=allow_need_photo,
                    system_prompt=system_prompt,
                ),
            }
        )

        extractor: IncrementalAnswerExtractor | None = None
        raw_chunk_cb: TextChunkCallback | None = None
        if on_text_chunk is not None:
            extractor = IncrementalAnswerExtractor(
                expect_json=True,
                suppress_need_photo_marker=True,
                suppress_transcript_fn=lambda t: (
                    detect_voice_model_command(t) is not None
                    or detect_end_conversation_command(t)
                ),
            )

            async def _on_raw_chunk(raw_chunk: str) -> None:
                delta = extractor.feed(raw_chunk)
                if delta:
                    await invoke_text_chunk(on_text_chunk, delta)

            raw_chunk_cb = _on_raw_chunk

        raw_reply, meta, elapsed_ms = await self._acp.prompt_session(
            session_id,
            blocks,
            timeout_s=float(self._settings.agy_timeout_s),
            on_text_chunk=raw_chunk_cb,
        )
        if extractor is not None and on_text_chunk is not None:
            tail = extractor.flush()
            if tail:
                await invoke_text_chunk(on_text_chunk, tail)

        parsed, was_json = parse_acp_structured_turn(raw_reply)

        transcript = str(parsed.get("transcript") or "").strip()
        need_photo = bool(parsed.get("need_photo", False)) and allow_need_photo and not has_image
        photo_question = str(parsed.get("photo_question") or "").strip()
        answer = clean_text_for_voice(str(parsed.get("answer") or ""))

        raw_action = str(parsed.get("control_action") or "").strip()
        resolved_cmd = resolve_control_action(raw_action)
        if resolved_cmd is None and transcript:
            resolved_cmd = detect_voice_model_command(transcript)
        control_action = resolved_cmd.action if resolved_cmd is not None else ""

        if control_action and resolved_cmd is not None:
            return EngineTurnResult(
                transcript=transcript or "[语音口令]",
                answer=resolved_cmd.confirmation_text,
                need_photo=False,
                photo_question="",
                engine_name=self.engine_name,
                model_name=resolved_cmd.target_model,
                llm_latency_ms=elapsed_ms,
                control_action=control_action,
                end_conversation=False,
                raw_meta=meta,
            )

        end_conversation = bool(parsed.get("end_conversation", False))
        if not end_conversation and not need_photo and transcript:
            if detect_end_conversation_command(transcript):
                end_conversation = True

        if end_conversation:
            return EngineTurnResult(
                transcript=transcript or "[结束对话]",
                answer="",
                need_photo=False,
                photo_question="",
                engine_name=self.engine_name,
                model_name=self.active_model,
                llm_latency_ms=elapsed_ms,
                control_action="",
                end_conversation=True,
                raw_meta=meta,
            )

        # Backup visual keyword check if model returned degraded plain text without explicit JSON `need_photo`
        if not was_json and not need_photo and allow_need_photo and not has_image and transcript:
            route = detect_visual_intent(transcript)
            if route.need_photo:
                need_photo = True
                photo_question = route.photo_question

        if need_photo:
            return EngineTurnResult(
                transcript=transcript,
                answer="",
                need_photo=True,
                photo_question=photo_question or transcript,
                engine_name=self.engine_name,
                model_name=self.active_model,
                llm_latency_ms=elapsed_ms,
                control_action="",
                end_conversation=False,
                raw_meta=meta,
            )

        if not answer:
            answer = "好的。"
        return EngineTurnResult(
            transcript=transcript or "[语音提问]",
            answer=answer,
            need_photo=False,
            photo_question="",
            engine_name=self.engine_name,
            model_name=self.active_model,
            llm_latency_ms=elapsed_ms,
            control_action="",
            end_conversation=False,
            raw_meta=meta,
        )

    async def run_audio_turn(
        self,
        session_id: str,
        audio_bytes: bytes,
        *,
        image_path: Path | None = None,
        image_bytes: bytes | None = None,
        language: str | None = None,
        instructions: str | None = None,
        allow_need_photo: bool = True,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
    ) -> EngineTurnResult:
        return await self._run_audio_turn_impl(
            session_id,
            audio_bytes,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            allow_need_photo=allow_need_photo,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=None,
        )

    async def run_audio_turn_stream(
        self,
        session_id: str,
        audio_bytes: bytes,
        *,
        image_path: Path | None = None,
        image_bytes: bytes | None = None,
        language: str | None = None,
        instructions: str | None = None,
        allow_need_photo: bool = True,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> EngineTurnResult:
        return await self._run_audio_turn_impl(
            session_id,
            audio_bytes,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            allow_need_photo=allow_need_photo,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=on_text_chunk,
        )

    # ---- Legacy CLI fallback helpers (used when agy_transport == "cli") ----

    def _build_prompt(
        self,
        transcript: str,
        *,
        image_path: Path | None,
        photo_question: str,
        language: str | None,
        instructions: str | None,
        allow_need_photo: bool,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
    ) -> str:
        lang_hint = (language or self._settings.default_language or "zh").strip()
        extra_instr = (instructions or self._settings.default_instructions or "").strip()
        sys_head = (system_prompt or "").strip()
        has_tools = bool(tools)

        parts: list[str] = [
            sys_head if sys_head else "你是运行在小米 AI 眼镜上的实时语音视觉助手。",
            "回复将直接通过蓝牙耳机朗读：请用简洁、自然、口语化的1到3句话回答，不要使用Markdown格式、星号、编号列表、代码块或链接。",
        ]
        if lang_hint.lower().startswith("en"):
            parts.append("Respond in concise, natural spoken English (1-3 sentences, no Markdown).")
        elif lang_hint:
            parts.append(f"优先使用语言：{lang_hint}（如用户明显使用英文提问则用英文回答）。")
        if extra_instr:
            parts.append(f"用户附加要求：{extra_instr}")
        if has_tools and tools:
            parts.append("安全约束：不要直接调用底层文件系统或终端命令，只能通过下方网关工具协议请求操作。")
            parts.append(format_tools_for_agy_prompt(tools))

        if image_path is not None:
            abs_img = str(image_path.resolve())
            question = (photo_question or transcript).strip() or "请描述眼前看到的画面。"
            parts.append(
                f"请直接读取本地图片文件 `{abs_img}`，结合画面内容用简洁口语直接回答用户问题，不要提及文件路径。"
            )
            parts.append(f"用户问题：{question}")
        else:
            if not has_tools:
                parts.append("本轮没有图片，请勿调用文件或命令工具，直接回答。")
            if allow_need_photo:
                parts.append(
                    "如果用户的问题必须看到当前画面、物体、屏幕或文字才能回答，切勿编造，请严格只输出一行："
                    "[NEED_PHOTO] <简短说明需要拍什么>"
                )
            parts.append(f"用户说：{transcript}")

        return "\n".join(parts)

    async def _invoke_agy(
        self,
        prompt: str,
        *,
        conversation_id: str | None,
        image_path: Path | None,
    ) -> tuple[dict[str, Any], int]:
        agy_bin = self._resolve_agy_bin()
        cmd = [
            agy_bin,
            "-p",
            prompt,
            "--model",
            self._settings.agy_model,
            "--effort",
            self._settings.agy_effort,
            "--output-format",
            "json",
            "--disable-slash-commands",
        ]
        if conversation_id:
            cmd.extend(["--conversation", conversation_id])
        if image_path is not None:
            cmd.append("--dangerously-skip-permissions")
            cmd.extend(["--add-dir", str(image_path.resolve().parent)])

        t0 = time.perf_counter()
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            cwd=str(BASE_DIR),
        )
        try:
            stdout_bytes, stderr_bytes = await asyncio.wait_for(
                proc.communicate(),
                timeout=float(self._settings.agy_timeout_s),
            )
        except asyncio.TimeoutError as exc:
            proc.kill()
            await proc.communicate()
            raise TimeoutError(
                f"agy CLI timed out after {self._settings.agy_timeout_s}s"
            ) from exc

        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        stdout = stdout_bytes.decode("utf-8", errors="replace")
        stderr = stderr_bytes.decode("utf-8", errors="replace")

        if proc.returncode != 0:
            raise RuntimeError(
                f"agy CLI exited with code {proc.returncode}: {stderr.strip() or stdout.strip()[:300]}"
            )

        payload = parse_agy_json_output(stdout)
        status = str(payload.get("status", "")).upper()
        if status and status != "SUCCESS":
            raise RuntimeError(f"agy CLI returned non-success status: {status} ({payload})")

        return payload, elapsed_ms

    async def _run_with_retry(
        self,
        session_id: str,
        prompt: str,
        *,
        image_path: Path | None,
    ) -> tuple[dict[str, Any], int]:
        conv_id = self._session_conversations.get(session_id)
        try:
            payload, elapsed_ms = await self._invoke_agy(
                prompt,
                conversation_id=conv_id,
                image_path=image_path,
            )
        except RuntimeError:
            if not conv_id:
                raise
            self._session_conversations.pop(session_id, None)
            payload, elapsed_ms = await self._invoke_agy(
                prompt,
                conversation_id=None,
                image_path=image_path,
            )

        new_conv_id = payload.get("conversation_id")
        if isinstance(new_conv_id, str) and new_conv_id.strip():
            self._session_conversations[session_id] = new_conv_id.strip()
        return payload, elapsed_ms

    async def _run_acp_prompt_with_tools(
        self,
        session_id: str,
        initial_blocks: list[dict[str, Any]],
        *,
        transcript: str,
        allow_need_photo: bool,
        active_tools: list[dict[str, Any]] | None,
        tool_executor: ToolExecutorFn | None,
        on_text_chunk: TextChunkCallback | None,
    ) -> tuple[str, dict[str, Any], int, list[dict[str, Any]], str]:
        """Run an ACP prompt session with optional gateway-side `[TOOL_CALL]` loop (max 3 rounds)."""
        tool_calls_trace: list[dict[str, Any]] = []
        pending_confirmation_id = ""
        total_elapsed_ms = 0
        current_blocks = initial_blocks
        max_rounds = _AGY_MAX_TOOL_ROUNDS if (active_tools and tool_executor is not None) else 0
        raw_response = ""
        meta: dict[str, Any] = {}
        last_round_emitted = False

        for round_idx in range(max_rounds + 1):
            last_round_emitted = False
            stream_filter: _PrefixSuppressingStreamFilter | None = None
            raw_chunk_cb: TextChunkCallback | None = None
            if on_text_chunk is not None:
                stream_filter = _PrefixSuppressingStreamFilter(
                    suppress_need_photo=(allow_need_photo and round_idx == 0),
                    suppress_tool_call=bool(active_tools),
                )

                async def _on_raw_chunk(
                    raw_chunk: str,
                    _flt: _PrefixSuppressingStreamFilter = stream_filter,
                ) -> None:
                    delta = _flt.feed(raw_chunk)
                    if delta:
                        await invoke_text_chunk(on_text_chunk, delta)

                raw_chunk_cb = _on_raw_chunk

            raw_response, meta, round_ms = await self._acp.prompt_session(
                session_id,
                current_blocks,
                timeout_s=float(self._settings.agy_timeout_s),
                on_text_chunk=raw_chunk_cb,
            )
            total_elapsed_ms += round_ms
            if stream_filter is not None and on_text_chunk is not None:
                tail = stream_filter.flush()
                if tail:
                    await invoke_text_chunk(on_text_chunk, tail)
                last_round_emitted = stream_filter.emitted_any

            raw_response = raw_response.strip()
            if not (active_tools and tool_executor is not None and round_idx < max_rounds):
                break

            parsed_call = parse_tool_call_marker(raw_response)
            if parsed_call is None:
                break

            tool_name, tool_args = parsed_call
            tool_result = await self._execute_gateway_tool(tool_executor, tool_name, tool_args)
            tool_calls_trace.append(
                {
                    "round": round_idx + 1,
                    "name": tool_name,
                    "arguments": tool_args,
                    "result": tool_result,
                }
            )

            if isinstance(tool_result, dict) and tool_result.get("status") == "pending_confirmation":
                pending_confirmation_id = str(tool_result.get("confirmation_id") or "")
                pending_summary = str(tool_result.get("summary") or "")
                followup = self._build_tool_followup_prompt(
                    tool_name=tool_name,
                    tool_result=tool_result,
                    transcript=transcript,
                    is_pending_confirmation=True,
                    allow_more_tools=False,
                )
                confirm_emitted = False
                confirm_filter: _PrefixSuppressingStreamFilter | None = None
                confirm_cb: TextChunkCallback | None = None
                if on_text_chunk is not None:
                    confirm_filter = _PrefixSuppressingStreamFilter(
                        suppress_need_photo=False,
                        suppress_tool_call=True,
                    )

                    async def _on_confirm_chunk(
                        raw_chunk: str,
                        _flt: _PrefixSuppressingStreamFilter = confirm_filter,
                    ) -> None:
                        delta = _flt.feed(raw_chunk)
                        if delta:
                            await invoke_text_chunk(on_text_chunk, delta)

                    confirm_cb = _on_confirm_chunk
                try:
                    raw_response, meta, confirm_ms = await self._acp.prompt_session(
                        session_id,
                        [{"type": "text", "text": followup}],
                        timeout_s=float(self._settings.agy_timeout_s),
                        on_text_chunk=confirm_cb,
                    )
                    total_elapsed_ms += confirm_ms
                    if confirm_filter is not None and on_text_chunk is not None:
                        tail = confirm_filter.flush()
                        if tail:
                            await invoke_text_chunk(on_text_chunk, tail)
                        confirm_emitted = confirm_filter.emitted_any
                    raw_response = raw_response.strip()
                except Exception as exc:
                    logger.warning("agy confirmation follow-up failed; using fallback: %s", exc)
                    raw_response = ""

                last_round_emitted = confirm_emitted
                if not raw_response or parse_tool_call_marker(raw_response) is not None:
                    raw_response = _build_agy_confirmation_fallback(pending_summary)
                    if on_text_chunk is not None and not confirm_emitted:
                        await invoke_text_chunk(on_text_chunk, raw_response)
                        last_round_emitted = True
                break

            followup = self._build_tool_followup_prompt(
                tool_name=tool_name,
                tool_result=tool_result,
                transcript=transcript,
                is_pending_confirmation=False,
                allow_more_tools=(round_idx + 1 < max_rounds),
            )
            current_blocks = [{"type": "text", "text": followup}]

        # Guard against emitting raw [TOOL_CALL] text if model ignored round cap
        if active_tools and parse_tool_call_marker(raw_response) is not None:
            raw_response = "我已经获取了相关工具信息，请再告诉我具体想了解哪一项。"
            if on_text_chunk is not None and not last_round_emitted:
                await invoke_text_chunk(on_text_chunk, raw_response)

        if tool_calls_trace:
            meta = dict(meta)
            meta["tool_rounds"] = len(tool_calls_trace)

        return raw_response, meta, total_elapsed_ms, tool_calls_trace, pending_confirmation_id

    async def _run_cli_prompt_with_tools(
        self,
        session_id: str,
        initial_prompt: str,
        *,
        image_path: Path | None,
        transcript: str,
        active_tools: list[dict[str, Any]] | None,
        tool_executor: ToolExecutorFn | None,
    ) -> tuple[str, dict[str, Any], int, list[dict[str, Any]], str]:
        """Run legacy CLI `agy -p` with optional gateway-side `[TOOL_CALL]` loop (max 3 rounds)."""
        tool_calls_trace: list[dict[str, Any]] = []
        pending_confirmation_id = ""
        total_elapsed_ms = 0
        current_prompt = initial_prompt
        current_image = image_path
        max_rounds = _AGY_MAX_TOOL_ROUNDS if (active_tools and tool_executor is not None) else 0
        raw_response = ""
        last_payload: dict[str, Any] = {}

        for round_idx in range(max_rounds + 1):
            last_payload, round_ms = await self._run_with_retry(
                session_id,
                current_prompt,
                image_path=current_image,
            )
            current_image = None  # Only pass image path on the initial turn
            total_elapsed_ms += round_ms
            raw_response = str(last_payload.get("response") or "").strip()

            if not (active_tools and tool_executor is not None and round_idx < max_rounds):
                break

            parsed_call = parse_tool_call_marker(raw_response)
            if parsed_call is None:
                break

            tool_name, tool_args = parsed_call
            tool_result = await self._execute_gateway_tool(tool_executor, tool_name, tool_args)
            tool_calls_trace.append(
                {
                    "round": round_idx + 1,
                    "name": tool_name,
                    "arguments": tool_args,
                    "result": tool_result,
                }
            )

            if isinstance(tool_result, dict) and tool_result.get("status") == "pending_confirmation":
                pending_confirmation_id = str(tool_result.get("confirmation_id") or "")
                pending_summary = str(tool_result.get("summary") or "")
                followup = self._build_tool_followup_prompt(
                    tool_name=tool_name,
                    tool_result=tool_result,
                    transcript=transcript,
                    is_pending_confirmation=True,
                    allow_more_tools=False,
                )
                try:
                    last_payload, confirm_ms = await self._run_with_retry(
                        session_id,
                        followup,
                        image_path=None,
                    )
                    total_elapsed_ms += confirm_ms
                    raw_response = str(last_payload.get("response") or "").strip()
                except Exception as exc:
                    logger.warning("agy CLI confirmation follow-up failed; using fallback: %s", exc)
                    raw_response = ""
                if not raw_response or parse_tool_call_marker(raw_response) is not None:
                    raw_response = _build_agy_confirmation_fallback(pending_summary)
                break

            current_prompt = self._build_tool_followup_prompt(
                tool_name=tool_name,
                tool_result=tool_result,
                transcript=transcript,
                is_pending_confirmation=False,
                allow_more_tools=(round_idx + 1 < max_rounds),
            )

        if active_tools and parse_tool_call_marker(raw_response) is not None:
            raw_response = "我已经获取了相关工具信息，请再告诉我具体想了解哪一项。"

        meta: dict[str, Any] = {
            "transport": "cli",
            "conversation_id": last_payload.get("conversation_id", ""),
            "usage": last_payload.get("usage", {}),
        }
        if tool_calls_trace:
            meta["tool_rounds"] = len(tool_calls_trace)
        return raw_response, meta, total_elapsed_ms, tool_calls_trace, pending_confirmation_id

    async def _run_text_turn_impl(
        self,
        session_id: str,
        transcript: str,
        *,
        image_path: Path | None = None,
        image_bytes: bytes | None = None,
        language: str | None = None,
        instructions: str | None = None,
        allow_need_photo: bool = True,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> EngineTurnResult:
        active_tools = list(tools) if (tools and tool_executor is not None) else None
        if self._settings.agy_transport == "acp":
            if image_bytes is None and image_path is not None:
                if await asyncio.to_thread(image_path.exists):
                    image_bytes = await asyncio.to_thread(image_path.read_bytes)
            has_image = bool(image_bytes)
            blocks: list[dict[str, Any]] = []
            if has_image and image_bytes is not None:
                blocks.append(
                    {
                        "type": "image",
                        "mimeType": "image/jpeg",
                        "data": base64.b64encode(image_bytes).decode("ascii"),
                    }
                )
            blocks.append(
                {
                    "type": "text",
                    "text": self._build_acp_text_or_photo_instruction(
                        transcript,
                        has_image=has_image,
                        photo_question=transcript,
                        language=language,
                        instructions=instructions,
                        allow_need_photo=allow_need_photo and not has_image,
                        system_prompt=system_prompt,
                        tools=active_tools,
                    ),
                }
            )
            (
                raw_response,
                meta,
                elapsed_ms,
                tool_calls_trace,
                pending_confirmation_id,
            ) = await self._run_acp_prompt_with_tools(
                session_id,
                blocks,
                transcript=transcript,
                allow_need_photo=allow_need_photo and not has_image,
                active_tools=active_tools,
                tool_executor=tool_executor,
                on_text_chunk=on_text_chunk,
            )

            if allow_need_photo and not has_image and not pending_confirmation_id:
                need_photo, photo_q = parse_need_photo_marker(raw_response, transcript)
                if need_photo:
                    return EngineTurnResult(
                        transcript=transcript,
                        answer="",
                        need_photo=True,
                        photo_question=photo_q,
                        engine_name=self.engine_name,
                        model_name=self.active_model,
                        llm_latency_ms=elapsed_ms,
                        raw_meta=meta,
                        tool_calls_trace=tool_calls_trace,
                    )

            spoken_answer = clean_text_for_voice(raw_response) or "好的。"
            return EngineTurnResult(
                transcript=transcript,
                answer=spoken_answer,
                need_photo=False,
                photo_question="",
                engine_name=self.engine_name,
                model_name=self.active_model,
                llm_latency_ms=elapsed_ms,
                raw_meta=meta,
                tool_calls_trace=tool_calls_trace,
                pending_confirmation_id=pending_confirmation_id,
            )

        # Legacy CLI transport
        prompt = self._build_prompt(
            transcript,
            image_path=image_path,
            photo_question=transcript,
            language=language,
            instructions=instructions,
            allow_need_photo=allow_need_photo and (image_path is None),
            system_prompt=system_prompt,
            tools=active_tools,
        )
        (
            raw_response,
            meta,
            elapsed_ms,
            tool_calls_trace,
            pending_confirmation_id,
        ) = await self._run_cli_prompt_with_tools(
            session_id,
            prompt,
            image_path=image_path,
            transcript=transcript,
            active_tools=active_tools,
            tool_executor=tool_executor,
        )

        if allow_need_photo and image_path is None and not pending_confirmation_id:
            need_photo, photo_q = parse_need_photo_marker(raw_response, transcript)
            if need_photo:
                return EngineTurnResult(
                    transcript=transcript,
                    answer="",
                    need_photo=True,
                    photo_question=photo_q,
                    engine_name=self.engine_name,
                    model_name=self.active_model,
                    llm_latency_ms=elapsed_ms,
                    raw_meta=meta,
                    tool_calls_trace=tool_calls_trace,
                )

        spoken_answer = clean_text_for_voice(raw_response) or "好的。"
        if on_text_chunk is not None and spoken_answer:
            await invoke_text_chunk(on_text_chunk, spoken_answer)
        return EngineTurnResult(
            transcript=transcript,
            answer=spoken_answer,
            need_photo=False,
            photo_question="",
            engine_name=self.engine_name,
            model_name=self.active_model,
            llm_latency_ms=elapsed_ms,
            raw_meta=meta,
            tool_calls_trace=tool_calls_trace,
            pending_confirmation_id=pending_confirmation_id,
        )

    async def run_text_turn(
        self,
        session_id: str,
        transcript: str,
        *,
        image_path: Path | None = None,
        image_bytes: bytes | None = None,
        language: str | None = None,
        instructions: str | None = None,
        allow_need_photo: bool = True,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
    ) -> EngineTurnResult:
        return await self._run_text_turn_impl(
            session_id,
            transcript,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            allow_need_photo=allow_need_photo,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=None,
        )

    async def run_text_turn_stream(
        self,
        session_id: str,
        transcript: str,
        *,
        image_path: Path | None = None,
        image_bytes: bytes | None = None,
        language: str | None = None,
        instructions: str | None = None,
        allow_need_photo: bool = True,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> EngineTurnResult:
        return await self._run_text_turn_impl(
            session_id,
            transcript,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            allow_need_photo=allow_need_photo,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=on_text_chunk,
        )

    async def _run_photo_turn_impl(
        self,
        session_id: str,
        transcript: str,
        photo_question: str,
        *,
        image_path: Path,
        image_bytes: bytes,
        language: str | None = None,
        instructions: str | None = None,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> EngineTurnResult:
        active_tools = list(tools) if (tools and tool_executor is not None) else None
        if self._settings.agy_transport == "acp":
            raw_img = image_bytes
            if not raw_img and await asyncio.to_thread(image_path.exists):
                raw_img = await asyncio.to_thread(image_path.read_bytes)
            if not raw_img:
                raise ValueError("Empty image bytes for photo turn")

            blocks: list[dict[str, Any]] = [
                {
                    "type": "image",
                    "mimeType": "image/jpeg",
                    "data": base64.b64encode(raw_img).decode("ascii"),
                },
                {
                    "type": "text",
                    "text": self._build_acp_text_or_photo_instruction(
                        transcript,
                        has_image=True,
                        photo_question=photo_question,
                        language=language,
                        instructions=instructions,
                        allow_need_photo=False,
                        system_prompt=system_prompt,
                        tools=active_tools,
                    ),
                },
            ]
            (
                raw_response,
                meta,
                elapsed_ms,
                tool_calls_trace,
                pending_confirmation_id,
            ) = await self._run_acp_prompt_with_tools(
                session_id,
                blocks,
                transcript=transcript or photo_question,
                allow_need_photo=False,
                active_tools=active_tools,
                tool_executor=tool_executor,
                on_text_chunk=on_text_chunk,
            )
            raw_trimmed = raw_response.strip()
            meta = dict(meta)
            meta["raw_response"] = raw_trimmed
            spoken_answer = clean_text_for_voice(raw_trimmed) or "我看到了这张照片，请再具体问我一下。"
            return EngineTurnResult(
                transcript=transcript,
                answer=spoken_answer,
                need_photo=False,
                photo_question="",
                engine_name=self.engine_name,
                model_name=self.active_model,
                llm_latency_ms=elapsed_ms,
                raw_meta=meta,
                tool_calls_trace=tool_calls_trace,
                pending_confirmation_id=pending_confirmation_id,
            )

        # Legacy CLI transport
        prompt = self._build_prompt(
            transcript,
            image_path=image_path,
            photo_question=photo_question,
            language=language,
            instructions=instructions,
            allow_need_photo=False,
            system_prompt=system_prompt,
            tools=active_tools,
        )
        (
            raw_response,
            meta,
            elapsed_ms,
            tool_calls_trace,
            pending_confirmation_id,
        ) = await self._run_cli_prompt_with_tools(
            session_id,
            prompt,
            image_path=image_path,
            transcript=transcript or photo_question,
            active_tools=active_tools,
            tool_executor=tool_executor,
        )
        raw_trimmed = raw_response.strip()
        meta = dict(meta)
        meta["raw_response"] = raw_trimmed
        spoken_answer = clean_text_for_voice(raw_trimmed) or "我看到了这张照片，请再具体问我一下。"
        if on_text_chunk is not None and spoken_answer:
            await invoke_text_chunk(on_text_chunk, spoken_answer)
        return EngineTurnResult(
            transcript=transcript,
            answer=spoken_answer,
            need_photo=False,
            photo_question="",
            engine_name=self.engine_name,
            model_name=self.active_model,
            llm_latency_ms=elapsed_ms,
            raw_meta=meta,
            tool_calls_trace=tool_calls_trace,
            pending_confirmation_id=pending_confirmation_id,
        )

    async def run_photo_turn(
        self,
        session_id: str,
        transcript: str,
        photo_question: str,
        *,
        image_path: Path,
        image_bytes: bytes,
        language: str | None = None,
        instructions: str | None = None,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
    ) -> EngineTurnResult:
        return await self._run_photo_turn_impl(
            session_id,
            transcript,
            photo_question,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=None,
        )

    async def run_photo_turn_stream(
        self,
        session_id: str,
        transcript: str,
        photo_question: str,
        *,
        image_path: Path,
        image_bytes: bytes,
        language: str | None = None,
        instructions: str | None = None,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> EngineTurnResult:
        return await self._run_photo_turn_impl(
            session_id,
            transcript,
            photo_question,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=on_text_chunk,
        )
