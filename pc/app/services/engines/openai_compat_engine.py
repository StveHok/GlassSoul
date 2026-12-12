from __future__ import annotations

import asyncio
import base64
import inspect
import json
import logging
import time
from collections import OrderedDict
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import httpx

from app.config import Settings
from app.services.engines.agy_engine import parse_need_photo_marker
from app.services.engines.base import (
    EngineTurnResult,
    LLMEngine,
    TextChunkCallback,
    ToolExecutorFn,
    invoke_text_chunk,
)
from app.services.streaming import IncrementalAnswerExtractor
from app.services.tts.base import clean_text_for_voice

logger = logging.getLogger(__name__)

_DEFAULT_GLASSES_SYSTEM_PROMPT = (
    "你是运行在小米 AI 眼镜上的实时语音视觉助手。"
    "回复将直接通过蓝牙耳机朗读：请用简洁、自然、口语化的1到3句话回答，"
    "不要使用Markdown格式、星号、编号列表、代码块或链接。"
)
_MAX_SESSIONS = 64
_LOCAL_HOSTS = frozenset({"localhost", "127.0.0.1", "::1"})


def _resolve_completions_url(base_url: str) -> str:
    raw = (base_url or "").strip().rstrip("/")
    if not raw:
        raise RuntimeError(
            "OpenAI-compatible base URL is not configured (set OPENAI_BASE_URL in .env or dashboard)"
        )
    if not raw.startswith(("http://", "https://")):
        raise RuntimeError(
            f"Invalid OpenAI-compatible base URL {raw!r}: must start with http:// or https://"
        )
    if raw.endswith("/chat/completions"):
        return raw
    return f"{raw}/chat/completions"


def _is_loopback_url(url: str) -> bool:
    try:
        host = (urlparse(url).hostname or "").strip().lower()
    except ValueError:
        return False
    return host in _LOCAL_HOSTS


def _detect_image_mime(image_bytes: bytes) -> str:
    if image_bytes.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if len(image_bytes) >= 12 and image_bytes[:4] == b"RIFF" and image_bytes[8:12] == b"WEBP":
        return "image/webp"
    if image_bytes.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    return "image/jpeg"


def _redact_secret(text: str, secret: str) -> str:
    if not text or not secret:
        return text
    return text.replace(secret, "***")


def _parse_tool_arguments(raw_args: Any) -> dict[str, Any]:
    if isinstance(raw_args, dict):
        return raw_args
    if not isinstance(raw_args, str):
        return {}
    stripped = raw_args.strip()
    if not stripped:
        return {}
    try:
        parsed = json.loads(stripped)
        if isinstance(parsed, dict):
            return parsed
        return {"value": parsed}
    except json.JSONDecodeError:
        return {"_raw_arguments": stripped}


def _build_confirmation_fallback(summary: str) -> str:
    clean = (summary or "").strip()
    if clean:
        return f"这个操作需要你确认一下：{clean}。如果没问题请说确认执行，不需要请说取消。"
    return "这个操作需要你确认一下。如果没问题请说确认执行，不需要请说取消。"


class OpenAICompatibleEngine(LLMEngine):
    """Generic OpenAI-compatible `/chat/completions` engine with SSE streaming & tool loop.

    Works with DeepSeek (`deepseek-chat` / `deepseek-reasoner`), Qwen, SiliconFlow,
    Kimi, OneAPI, Ollama, and any standard OpenAI-compatible API endpoint.
    Reads configuration live from the shared `Settings` instance so base URL,
    API key, model, proxy, timeout, and vision capability are hot-switchable.
    """

    engine_name = "openai_compat"

    def __init__(
        self,
        settings: Settings,
        *,
        base_url_override: str | None = None,
        api_key_override: str | None = None,
        model_override: str | None = None,
        supports_vision_override: bool | None = None,
        proxy_override: str | None = None,
        timeout_s_override: float | None = None,
        max_history_turns: int = 10,
        max_tool_rounds: int = 4,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self._settings = settings
        self._base_url_override = base_url_override
        self._api_key_override = api_key_override
        self._model_override = model_override
        self._supports_vision_override = supports_vision_override
        self._proxy_override = proxy_override
        self._timeout_s_override = timeout_s_override
        self._max_history_turns = max(1, int(max_history_turns))
        self._max_tool_rounds = max(1, int(max_tool_rounds))
        self._transport = transport

        self._client: httpx.AsyncClient | None = None
        self._client_proxy: str = ""
        self._sessions: OrderedDict[str, list[dict[str, Any]]] = OrderedDict()

    # ---- Live configuration accessors (hot-switchable) ----

    def _effective_base_url(self) -> str:
        val = (
            self._base_url_override
            if self._base_url_override is not None
            else self._settings.openai_base_url
        )
        return (val or "").strip()

    def _effective_api_key(self) -> str:
        val = (
            self._api_key_override
            if self._api_key_override is not None
            else self._settings.openai_api_key
        )
        return (val or "").strip()

    def _effective_model(self) -> str:
        val = (
            self._model_override
            if self._model_override is not None
            else self._settings.openai_model
        )
        return (val or "").strip()

    def _effective_proxy(self) -> str:
        val = (
            self._proxy_override
            if self._proxy_override is not None
            else self._settings.openai_proxy
        )
        return (val or "").strip()

    def _effective_timeout_s(self) -> float:
        val = (
            self._timeout_s_override
            if self._timeout_s_override is not None
            else self._settings.openai_timeout_s
        )
        return max(3.0, float(val or 45))

    @property
    def supports_native_audio(self) -> bool:
        return False

    @property
    def supports_vision(self) -> bool:
        if self._supports_vision_override is not None:
            return bool(self._supports_vision_override)
        return bool(self._settings.openai_supports_vision)

    @property
    def supports_tool_calling(self) -> bool:
        return True

    @property
    def active_model(self) -> str:
        return self._effective_model()

    async def set_model(self, model_id: str) -> None:
        target = (model_id or "").strip()
        if not target:
            return
        if self._model_override is not None:
            self._model_override = target
        else:
            self._settings.openai_model = target

    # ---- Session sliding-window history ----

    def get_session_history(self, session_id: str) -> list[dict[str, Any]]:
        history = self._sessions.get(session_id)
        if not history:
            return []
        self._sessions.move_to_end(session_id)
        return [dict(item) for item in history]

    def record_exchange(self, session_id: str, user_text: str, assistant_text: str) -> None:
        """Append one completed user/assistant exchange to the per-session sliding window."""
        sid = (session_id or "").strip()
        if not sid:
            return
        history = self._sessions.get(sid)
        if history is None:
            history = []
            self._sessions[sid] = history
        else:
            self._sessions.move_to_end(sid)

        u_text = (user_text or "").strip()
        a_text = (assistant_text or "").strip()
        if u_text:
            history.append({"role": "user", "content": u_text})
        if a_text:
            history.append({"role": "assistant", "content": a_text})

        max_msgs = self._max_history_turns * 2
        if len(history) > max_msgs:
            del history[:-max_msgs]

        while len(self._sessions) > _MAX_SESSIONS:
            self._sessions.popitem(last=False)

    def reset_session(self, session_id: str) -> None:
        self._sessions.pop(session_id, None)

    # ---- Persistent HTTP client management ----

    async def _get_client(self) -> httpx.AsyncClient:
        proxy = self._effective_proxy()
        if self._client is not None and not self._client.is_closed:
            if self._transport is not None or self._client_proxy == proxy:
                return self._client
            await self.close()

        timeout_s = self._effective_timeout_s()
        kwargs: dict[str, Any] = {
            "timeout": httpx.Timeout(timeout_s, connect=min(10.0, timeout_s)),
            "trust_env": False,
            "limits": httpx.Limits(
                max_keepalive_connections=6,
                max_connections=12,
                keepalive_expiry=300.0,
            ),
        }
        if self._transport is not None:
            kwargs["transport"] = self._transport
        elif proxy:
            kwargs["proxy"] = proxy

        self._client = httpx.AsyncClient(**kwargs)
        self._client_proxy = proxy
        return self._client

    async def close(self) -> None:
        client = self._client
        self._client = None
        self._client_proxy = ""
        if client is not None and not client.is_closed:
            await client.aclose()

    # ---- Prompt building ----

    def _language_hint(self, language: str | None) -> str:
        lang = (language or self._settings.default_language or "zh").strip()
        lower = lang.lower()
        if lower in ("", "auto", "自动", "自动检测"):
            return "与用户说话的语言保持一致，简短自然口语回复。"
        if lower.startswith("en") or lower in ("english", "英文", "英语"):
            return "Respond in concise, natural spoken English (1-3 sentences, no Markdown)."
        if lower.startswith("zh") or lower in ("chinese", "中文", "普通话", "mandarin", "粤语", "cantonese"):
            return "使用自然简洁的中文口语（1到3句话，不要Markdown、星号或列表；如用户明显说英文则用英文回答）。"
        return f"Respond concisely in natural spoken {lang} (1-3 sentences, no Markdown)."

    def _build_system_message(
        self,
        *,
        system_prompt: str | None,
        language: str | None,
        instructions: str | None,
        allow_need_photo: bool,
        has_image: bool,
    ) -> str:
        custom_sys = (system_prompt or "").strip()
        extra_instr = (instructions or self._settings.default_instructions or "").strip()
        parts: list[str] = []

        if custom_sys:
            parts.append(custom_sys)
        else:
            parts.append(_DEFAULT_GLASSES_SYSTEM_PROMPT)
            parts.append(self._language_hint(language))

        if extra_instr:
            parts.append(f"用户附加要求：{extra_instr}")

        if allow_need_photo and not has_image:
            parts.append(
                "如果用户的问题必须看到当前画面、物体、屏幕或文字才能回答，切勿编造，请严格只输出一行："
                "[NEED_PHOTO] <简短说明需要拍什么>"
            )

        return "\n".join(parts)

    def _build_user_content(
        self,
        text: str,
        *,
        image_bytes: bytes | None,
    ) -> str | list[dict[str, Any]]:
        if not image_bytes:
            return text
        mime = _detect_image_mime(image_bytes)
        b64 = base64.b64encode(image_bytes).decode("ascii")
        return [
            {"type": "text", "text": text},
            {
                "type": "image_url",
                "image_url": {"url": f"data:{mime};base64,{b64}"},
            },
        ]

    # ---- Streaming / completion HTTP call ----

    async def _call_chat_completions(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None,
        allow_need_photo: bool,
        on_text_chunk: TextChunkCallback | None,
    ) -> dict[str, Any]:
        url = _resolve_completions_url(self._effective_base_url())
        api_key = self._effective_api_key()
        model = self._effective_model()
        timeout_s = self._effective_timeout_s()

        if not model:
            raise RuntimeError(
                "OpenAI-compatible model is not configured (set OPENAI_MODEL in .env or dashboard)"
            )
        if not api_key and not _is_loopback_url(url):
            raise RuntimeError(
                "OpenAI-compatible API key is not configured (set OPENAI_API_KEY in .env or dashboard)"
            )

        headers: dict[str, str] = {
            "Content-Type": "application/json",
            "Accept": "text/event-stream, application/json",
        }
        if api_key:
            headers["Authorization"] = f"Bearer {api_key}"

        payload: dict[str, Any] = {
            "model": model,
            "messages": messages,
            "stream": True,
        }
        if tools:
            payload["tools"] = tools
            payload["tool_choice"] = "auto"

        client = await self._get_client()
        req_timeout = httpx.Timeout(timeout_s, connect=min(10.0, timeout_s))

        content_parts: list[str] = []
        reasoning_chars = 0
        tool_calls_by_idx: dict[int, dict[str, Any]] = {}
        finish_reason = ""
        usage: dict[str, Any] = {}
        emitted_any = False

        extractor: IncrementalAnswerExtractor | None = None
        if on_text_chunk is not None:
            extractor = IncrementalAnswerExtractor(
                expect_json=False,
                suppress_need_photo_marker=allow_need_photo,
            )

        async def _emit_delta(text_delta: str) -> None:
            nonlocal emitted_any
            if not text_delta or on_text_chunk is None:
                return
            if extractor is not None:
                unlocked = extractor.feed(text_delta)
                if unlocked:
                    emitted_any = True
                    await invoke_text_chunk(on_text_chunk, unlocked)
            else:
                emitted_any = True
                await invoke_text_chunk(on_text_chunk, text_delta)

        try:
            async with client.stream(
                "POST",
                url,
                headers=headers,
                json=payload,
                timeout=req_timeout,
            ) as resp:
                if resp.status_code in (401, 403):
                    raise RuntimeError(
                        f"OpenAI-compatible authentication failed (HTTP {resp.status_code}); "
                        f"verify OPENAI_API_KEY and model '{model}'."
                    )
                if resp.status_code == 429:
                    raise RuntimeError(
                        f"OpenAI-compatible rate/quota limit reached (HTTP 429) for model '{model}'."
                    )
                if resp.status_code != 200:
                    raw_err = (await resp.aread()).decode("utf-8", errors="replace")[:240].strip()
                    safe_err = _redact_secret(raw_err, api_key)
                    raise RuntimeError(
                        f"OpenAI-compatible HTTP {resp.status_code} ({model}): {safe_err or 'unknown error'}"
                    )

                content_type = (resp.headers.get("content-type") or "").split(";")[0].strip().lower()
                if content_type == "application/json":
                    body_bytes = await resp.aread()
                    data = json.loads(body_bytes.decode("utf-8", errors="replace"))
                    if isinstance(data.get("usage"), dict):
                        usage = data["usage"]
                    choices = data.get("choices") or []
                    if choices and isinstance(choices[0], dict):
                        c0 = choices[0]
                        finish_reason = str(c0.get("finish_reason") or "")
                        msg = c0.get("message") or {}
                        if isinstance(msg, dict):
                            r_text = msg.get("reasoning_content") or msg.get("reasoning") or ""
                            if isinstance(r_text, str):
                                reasoning_chars += len(r_text)
                            c_text = msg.get("content")
                            if isinstance(c_text, str) and c_text:
                                content_parts.append(c_text)
                                await _emit_delta(c_text)
                            raw_tcs = msg.get("tool_calls") or []
                            if isinstance(raw_tcs, list):
                                for idx, tc in enumerate(raw_tcs):
                                    if not isinstance(tc, dict):
                                        continue
                                    fn = tc.get("function") or {}
                                    tool_calls_by_idx[idx] = {
                                        "id": str(tc.get("id") or f"call_{idx}"),
                                        "type": str(tc.get("type") or "function"),
                                        "function": {
                                            "name": str(fn.get("name") or ""),
                                            "arguments": str(fn.get("arguments") or ""),
                                        },
                                    }
                else:
                    # Standard OpenAI SSE stream (`data: {...}\n\n` ... `data: [DONE]`)
                    async for raw_line in resp.aiter_lines():
                        line = raw_line.strip()
                        if not line or line.startswith(":"):
                            continue
                        if line.startswith("data:"):
                            data_str = line[5:].strip()
                        elif line.startswith("{"):
                            # Tolerate NDJSON streams without `data:` prefix
                            data_str = line
                        else:
                            continue

                        if not data_str or data_str == "[DONE]":
                            if data_str == "[DONE]":
                                break
                            continue

                        try:
                            chunk_obj = json.loads(data_str)
                        except json.JSONDecodeError:
                            logger.debug("Skipping non-JSON SSE chunk: %s", data_str[:120])
                            continue

                        if not isinstance(chunk_obj, dict):
                            continue
                        if isinstance(chunk_obj.get("usage"), dict):
                            usage = chunk_obj["usage"]

                        choices = chunk_obj.get("choices") or []
                        if not choices or not isinstance(choices[0], dict):
                            continue
                        c0 = choices[0]
                        if c0.get("finish_reason"):
                            finish_reason = str(c0["finish_reason"])

                        delta = c0.get("delta")
                        if not isinstance(delta, dict):
                            delta = c0.get("message") if isinstance(c0.get("message"), dict) else {}

                        # Filter reasoning_content (e.g. deepseek-reasoner): never speak it!
                        r_delta = delta.get("reasoning_content")
                        if r_delta is None:
                            r_delta = delta.get("reasoning")
                        if isinstance(r_delta, str) and r_delta:
                            reasoning_chars += len(r_delta)

                        # Final spoken content
                        c_delta = delta.get("content")
                        if isinstance(c_delta, str) and c_delta:
                            content_parts.append(c_delta)
                            await _emit_delta(c_delta)

                        # Tool call delta accumulation
                        tc_deltas = delta.get("tool_calls")
                        if isinstance(tc_deltas, list):
                            for fallback_idx, tc in enumerate(tc_deltas):
                                if not isinstance(tc, dict):
                                    continue
                                raw_idx = tc.get("index")
                                idx = fallback_idx if raw_idx is None else int(raw_idx)
                                entry = tool_calls_by_idx.setdefault(
                                    idx,
                                    {
                                        "id": "",
                                        "type": "function",
                                        "function": {"name": "", "arguments": ""},
                                    },
                                )
                                if tc.get("id"):
                                    entry["id"] = str(tc["id"])
                                if tc.get("type"):
                                    entry["type"] = str(tc["type"])
                                fn = tc.get("function")
                                if isinstance(fn, dict):
                                    if fn.get("name"):
                                        entry["function"]["name"] += str(fn["name"])
                                    if fn.get("arguments"):
                                        entry["function"]["arguments"] += str(fn["arguments"])
        except httpx.TimeoutException as exc:
            raise TimeoutError(
                f"OpenAI-compatible request timed out after {timeout_s:.1f}s ({model})"
            ) from exc
        except httpx.HTTPError as exc:
            safe_msg = _redact_secret(str(exc), api_key)
            raise RuntimeError(
                f"OpenAI-compatible transport error ({type(exc).__name__}): {safe_msg}"
            ) from exc

        if extractor is not None and on_text_chunk is not None:
            tail = extractor.flush()
            if tail:
                emitted_any = True
                await invoke_text_chunk(on_text_chunk, tail)

        ordered_tool_calls: list[dict[str, Any]] = []
        for idx in sorted(tool_calls_by_idx):
            entry = tool_calls_by_idx[idx]
            if not entry["id"]:
                entry["id"] = f"call_{idx}"
            if entry["function"]["name"]:
                ordered_tool_calls.append(entry)

        return {
            "content": "".join(content_parts),
            "tool_calls": ordered_tool_calls,
            "finish_reason": finish_reason,
            "usage": usage,
            "reasoning_chars": reasoning_chars,
            "emitted_any": emitted_any,
        }

    # ---- Core turn execution with tool loop ----

    async def _execute_tool(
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
            logger.warning("Tool '%s' execution failed: %s", name, exc)
            return {"status": "error", "error": str(exc)}

    async def _run_turn_impl(
        self,
        session_id: str,
        transcript: str,
        *,
        user_prompt_text: str,
        history_user_text: str,
        image_path: Path | None = None,
        image_bytes: bytes | None = None,
        language: str | None = None,
        instructions: str | None = None,
        allow_need_photo: bool = True,
        system_prompt: str | None = None,
        tools: list[dict[str, Any]] | None = None,
        tool_executor: ToolExecutorFn | None = None,
        on_text_chunk: TextChunkCallback | None = None,
        empty_answer_fallback: str = "好的。",
    ) -> EngineTurnResult:
        t0 = time.perf_counter()

        if image_bytes is None and image_path is not None:
            exists = await asyncio.to_thread(image_path.exists)
            if exists:
                image_bytes = await asyncio.to_thread(image_path.read_bytes)

        has_image = bool(image_bytes)
        if has_image and not self.supports_vision:
            raise RuntimeError(
                "OpenAI-compatible engine does not support vision "
                "(OPENAI_SUPPORTS_VISION=false); use VisionFallbackCoordinator or enable vision."
            )

        effective_allow_need_photo = bool(allow_need_photo and not has_image)
        sys_msg = self._build_system_message(
            system_prompt=system_prompt,
            language=language,
            instructions=instructions,
            allow_need_photo=effective_allow_need_photo,
            has_image=has_image,
        )

        messages: list[dict[str, Any]] = [{"role": "system", "content": sys_msg}]
        messages.extend(self.get_session_history(session_id))
        messages.append(
            {
                "role": "user",
                "content": self._build_user_content(user_prompt_text, image_bytes=image_bytes),
            }
        )

        active_tools = list(tools) if (tools and tool_executor is not None) else None
        tool_calls_trace: list[dict[str, Any]] = []
        pending_confirmation_id = ""
        total_reasoning_chars = 0
        last_usage: dict[str, Any] = {}
        last_finish_reason = ""
        final_raw_content = ""

        for round_idx in range(self._max_tool_rounds + 1):
            round_tools = active_tools if round_idx < self._max_tool_rounds else None
            round_res = await self._call_chat_completions(
                messages,
                tools=round_tools,
                allow_need_photo=(effective_allow_need_photo and round_idx == 0),
                on_text_chunk=on_text_chunk,
            )
            total_reasoning_chars += int(round_res["reasoning_chars"])
            if round_res["usage"]:
                last_usage = round_res["usage"]
            last_finish_reason = str(round_res["finish_reason"] or "")

            round_content = str(round_res["content"] or "")
            round_tool_calls: list[dict[str, Any]] = round_res["tool_calls"]

            if not round_tool_calls or tool_executor is None or round_tools is None:
                final_raw_content = round_content
                break

            # Append assistant message with requested tool_calls
            messages.append(
                {
                    "role": "assistant",
                    "content": round_content or None,
                    "tool_calls": round_tool_calls,
                }
            )

            pending_summary = ""
            triggered_pending = False

            for tc in round_tool_calls:
                call_id = str(tc.get("id") or "call_0")
                fn = tc.get("function") or {}
                tool_name = str(fn.get("name") or "")
                parsed_args = _parse_tool_arguments(fn.get("arguments", ""))

                if triggered_pending:
                    # Keep tool_call_id protocol valid without executing subsequent calls
                    skipped = {"status": "skipped", "reason": "awaiting_user_confirmation"}
                    messages.append(
                        {
                            "role": "tool",
                            "tool_call_id": call_id,
                            "content": json.dumps(skipped, ensure_ascii=False),
                        }
                    )
                    continue

                tool_result = await self._execute_tool(tool_executor, tool_name, parsed_args)
                tool_calls_trace.append(
                    {
                        "round": round_idx + 1,
                        "id": call_id,
                        "name": tool_name,
                        "arguments": parsed_args,
                        "result": tool_result,
                    }
                )

                is_pending = (
                    isinstance(tool_result, dict)
                    and tool_result.get("status") == "pending_confirmation"
                )
                if is_pending:
                    triggered_pending = True
                    pending_confirmation_id = str(tool_result.get("confirmation_id") or "")
                    pending_summary = str(tool_result.get("summary") or "")
                    # Embed confirmation phrasing guidance inside the tool payload rather than
                    # appending a mid-conversation system message (which strict OpenAI-compat
                    # backends such as Qwen/DashScope/vLLM/Ollama reject with HTTP 400).
                    tool_msg_payload = dict(tool_result)
                    tool_msg_payload["gateway_instruction"] = (
                        "上述高危操作已进入待确认状态，尚未执行。"
                        "请立即用自然简洁的1到2句口语向用户复述操作计划，并提醒用户说“确认执行”或“取消”。"
                        "不要声称操作已完成，也不要再调用工具。"
                    )
                else:
                    tool_msg_payload = tool_result

                messages.append(
                    {
                        "role": "tool",
                        "tool_call_id": call_id,
                        "content": json.dumps(tool_msg_payload, ensure_ascii=False),
                    }
                )

            if triggered_pending:
                # Stop the tool loop; ask the model (without tools) to speak the confirmation cleanly
                confirm_emitted = False
                try:
                    confirm_res = await self._call_chat_completions(
                        messages,
                        tools=None,
                        allow_need_photo=False,
                        on_text_chunk=on_text_chunk,
                    )
                    total_reasoning_chars += int(confirm_res["reasoning_chars"])
                    if confirm_res["usage"]:
                        last_usage = confirm_res["usage"]
                    last_finish_reason = str(confirm_res["finish_reason"] or "")
                    confirm_emitted = bool(confirm_res["emitted_any"])
                    final_raw_content = str(confirm_res["content"] or "").strip()
                except Exception as exc:
                    logger.warning(
                        "Follow-up confirmation phrasing failed; using fallback template: %s",
                        exc,
                    )
                    final_raw_content = ""

                if not final_raw_content:
                    final_raw_content = _build_confirmation_fallback(pending_summary)
                    if on_text_chunk is not None and not confirm_emitted:
                        await invoke_text_chunk(on_text_chunk, final_raw_content)
                break

        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        raw_trimmed = final_raw_content.strip()
        meta: dict[str, Any] = {
            "transport": "openai_http_sse",
            "model": self.active_model,
            "finish_reason": last_finish_reason,
            "usage": last_usage,
            "reasoning_chars_filtered": total_reasoning_chars,
            "tool_rounds": len({t["round"] for t in tool_calls_trace}),
            "raw_response": raw_trimmed,
        }

        if effective_allow_need_photo and not pending_confirmation_id:
            need_photo, photo_q = parse_need_photo_marker(raw_trimmed, transcript)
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

        spoken_answer = clean_text_for_voice(raw_trimmed) or empty_answer_fallback
        self.record_exchange(session_id, history_user_text, spoken_answer)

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

    # ---- Public LLMEngine methods ----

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
        return await self._run_turn_impl(
            session_id,
            transcript,
            user_prompt_text=transcript,
            history_user_text=transcript,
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
        return await self._run_turn_impl(
            session_id,
            transcript,
            user_prompt_text=transcript,
            history_user_text=transcript,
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

    def _format_photo_prompt(self, transcript: str, photo_question: str) -> str:
        t = (transcript or "").strip()
        q = (photo_question or "").strip()
        if t and q and t != q:
            return f"请观察附带的眼镜拍摄照片并回答。\n用户原话：{t}\n查看重点：{q}"
        question = q or t or "请描述眼前看到的画面。"
        return f"请观察附带的眼镜拍摄照片并回答：{question}"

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
        prompt_text = self._format_photo_prompt(transcript, photo_question)
        history_text = f"[眼镜拍照] {(transcript or photo_question or '看图').strip()}"
        return await self._run_turn_impl(
            session_id,
            transcript,
            user_prompt_text=prompt_text,
            history_user_text=history_text,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            allow_need_photo=False,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=None,
            empty_answer_fallback="我看到了这张照片，请再具体问我一下。",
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
        prompt_text = self._format_photo_prompt(transcript, photo_question)
        history_text = f"[眼镜拍照] {(transcript or photo_question or '看图').strip()}"
        return await self._run_turn_impl(
            session_id,
            transcript,
            user_prompt_text=prompt_text,
            history_user_text=history_text,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            allow_need_photo=False,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=on_text_chunk,
            empty_answer_fallback="我看到了这张照片，请再具体问我一下。",
        )
