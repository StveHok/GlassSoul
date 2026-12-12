from __future__ import annotations

import asyncio
import json
import logging
import os
import tempfile
import uuid
from contextlib import suppress
from pathlib import Path
from typing import Any

import httpx

from app.config import Settings
from app.services.engines.base import (
    EngineTurnResult,
    LLMEngine,
    TextChunkCallback,
    ToolExecutorFn,
)
from app.services.engines.openai_compat_engine import OpenAICompatibleEngine
from app.services.tts.base import clean_text_for_voice

logger = logging.getLogger(__name__)

_OBJECTIVE_VISION_PROMPT = (
    "你是客观的第一视角视觉描述器。"
    "请用简洁清晰的中文客观描述照片中的主要物体、文字内容、场景位置和关键细节（不超过150字）。"
    "不要寒暄，不要扮演角色，不要猜测看不清的内容。"
)

_VISUAL_MEMORY_CAPTION_SYSTEM_PROMPT = (
    "你是严谨的第一视角视觉记忆提炼器。"
    "请观察附带的眼镜拍摄图片并结合用户备注，严格只输出一个合法 JSON 对象，"
    "不要 Markdown 代码块、不要多余说明文字："
    '{"title":"不超过16字的简短标题",'
    '"summary":"1到2句客观画面摘要，突出物品及摆放位置",'
    '"objects":["主要物体1","主要物体2"],'
    '"location_hint":"具体摆放或场景位置线索，如玄关鞋柜上、书桌左上角"}'
)


def parse_visual_memory_caption(raw_text: str, user_hint: str = "") -> dict[str, Any]:
    """Robustly parse structured visual memory JSON from a vision model reply."""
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

    parsed: dict[str, Any] | None = None
    for cand in candidates:
        if not cand:
            continue
        try:
            obj = json.loads(cand)
        except json.JSONDecodeError:
            continue
        if isinstance(obj, dict):
            parsed = obj
            break

    hint_clean = (user_hint or "").strip()
    if parsed is not None:
        title = str(parsed.get("title") or "").strip()
        summary = str(parsed.get("summary") or "").strip()
        location_hint = str(parsed.get("location_hint") or "").strip()

        raw_objects = parsed.get("objects")
        objects: list[str] = []
        if isinstance(raw_objects, list):
            for item in raw_objects:
                s = str(item or "").strip()
                if s and s not in objects:
                    objects.append(s)
        elif isinstance(raw_objects, str):
            for part in raw_objects.replace("、", ",").replace("，", ",").split(","):
                s = part.strip()
                if s and s not in objects:
                    objects.append(s)

        if not title:
            title = (hint_clean[:16] if hint_clean else summary[:16]) or "视觉记忆"
        if not summary:
            summary = hint_clean or title
        return {
            "title": title,
            "summary": summary,
            "objects": objects,
            "location_hint": location_hint,
        }

    # Graceful plain-text fallback
    fallback_summary = clean_text_for_voice(cleaned) or hint_clean or "已记录当前眼前画面。"
    fallback_title = (hint_clean[:16] if hint_clean else fallback_summary[:16]) or "视觉记忆"
    return {
        "title": fallback_title,
        "summary": fallback_summary,
        "objects": [],
        "location_hint": "",
    }


def _write_temp_photo(image_bytes: bytes) -> Path:
    fd, path_str = tempfile.mkstemp(prefix="xiaolink_vmem_", suffix=".jpg")
    try:
        os.write(fd, image_bytes)
    finally:
        os.close(fd)
    return Path(path_str)


class VisionFallbackCoordinator:
    """Engine-agnostic coordinator for photo turns and visual memory extraction.

    When the active primary engine cannot process images natively (e.g. a
    text-only DeepSeek model via `OpenAICompatibleEngine`), routes photo turns
    through the configured vision fallback engine (`agy` or `openai_vision`) in
    one of two modes:
    - `direct_persona`: hands persona/memory `system_prompt` + image directly to
      the vision engine for single-hop low-latency streaming, and syncs the turn
      into the primary engine's short-term session history.
    - `describe_then_persona`: asks the vision engine for a concise objective
      scene description, then lets the primary engine deliver the final persona
      reply (preserving style consistency).
    """

    def __init__(
        self,
        settings: Settings,
        *,
        agy_engine: LLMEngine | None = None,
        vision_openai_engine: LLMEngine | None = None,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self._settings = settings
        self._agy_engine = agy_engine
        self._injected_vision_openai = vision_openai_engine
        self._lazy_vision_openai: OpenAICompatibleEngine | None = None
        self._lazy_vision_sig: tuple[str, str, str] | None = None
        self._stale_vision_engines: list[OpenAICompatibleEngine] = []
        self._transport = transport

    def needs_fallback(self, primary_engine: LLMEngine) -> bool:
        return not primary_engine.supports_vision

    def _get_or_create_vision_openai_engine(self) -> LLMEngine:
        if self._injected_vision_openai is not None:
            return self._injected_vision_openai

        base_url = (
            self._settings.vision_openai_base_url or self._settings.openai_base_url or ""
        ).strip()
        api_key = (
            self._settings.vision_openai_api_key or self._settings.openai_api_key or ""
        ).strip()
        model = (
            self._settings.vision_openai_model or self._settings.openai_model or ""
        ).strip()
        if not base_url or not model:
            raise RuntimeError(
                "OpenAI vision fallback requires VISION_OPENAI_BASE_URL and VISION_OPENAI_MODEL "
                "(or OPENAI_BASE_URL/OPENAI_MODEL) to be configured."
            )

        sig = (base_url, api_key, model)
        if self._lazy_vision_openai is None or self._lazy_vision_sig != sig:
            if self._lazy_vision_openai is not None:
                self._stale_vision_engines.append(self._lazy_vision_openai)
            self._lazy_vision_openai = OpenAICompatibleEngine(
                self._settings,
                base_url_override=base_url,
                api_key_override=api_key,
                model_override=model,
                supports_vision_override=True,
                transport=self._transport,
            )
            self._lazy_vision_sig = sig
        return self._lazy_vision_openai

    def get_vision_engine(self) -> LLMEngine:
        """Resolve the configured vision engine (`agy` or `openai_vision`)."""
        choice = (self._settings.vision_fallback_engine or "agy").strip().lower()
        if choice == "openai_vision":
            return self._get_or_create_vision_openai_engine()
        if self._agy_engine is not None:
            return self._agy_engine
        raise RuntimeError(
            "Vision fallback engine 'agy' is not configured/injected in VisionFallbackCoordinator."
        )

    async def run_photo_turn(
        self,
        primary_engine: LLMEngine,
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
        """Execute a photo turn on `primary_engine`, falling back cleanly if text-only."""
        if primary_engine.supports_vision:
            if on_text_chunk is not None:
                return await primary_engine.run_photo_turn_stream(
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
            return await primary_engine.run_photo_turn(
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
            )

        vision_engine = self.get_vision_engine()
        mode = (self._settings.vision_fallback_mode or "direct_persona").strip().lower()

        if mode == "describe_then_persona":
            return await self._run_describe_then_persona(
                primary_engine=primary_engine,
                vision_engine=vision_engine,
                session_id=session_id,
                transcript=transcript,
                photo_question=photo_question,
                image_path=image_path,
                image_bytes=image_bytes,
                language=language,
                instructions=instructions,
                system_prompt=system_prompt,
                tools=tools,
                tool_executor=tool_executor,
                on_text_chunk=on_text_chunk,
            )

        return await self._run_direct_persona(
            primary_engine=primary_engine,
            vision_engine=vision_engine,
            session_id=session_id,
            transcript=transcript,
            photo_question=photo_question,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
            on_text_chunk=on_text_chunk,
        )

    async def run_photo_turn_stream(
        self,
        primary_engine: LLMEngine,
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
        """Streaming alias for `run_photo_turn`."""
        return await self.run_photo_turn(
            primary_engine,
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

    async def _run_direct_persona(
        self,
        *,
        primary_engine: LLMEngine,
        vision_engine: LLMEngine,
        session_id: str,
        transcript: str,
        photo_question: str,
        image_path: Path,
        image_bytes: bytes,
        language: str | None,
        instructions: str | None,
        system_prompt: str | None,
        tools: list[dict[str, Any]] | None,
        tool_executor: ToolExecutorFn | None,
        on_text_chunk: TextChunkCallback | None,
    ) -> EngineTurnResult:
        if on_text_chunk is not None:
            res = await vision_engine.run_photo_turn_stream(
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
        else:
            res = await vision_engine.run_photo_turn(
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
            )

        # Keep multi-turn conversational continuity in the text-only primary engine
        record_fn = getattr(primary_engine, "record_exchange", None)
        if callable(record_fn) and res.answer:
            user_summary = f"[用户拍摄了眼前照片] {(transcript or photo_question or '看图').strip()}"
            record_fn(session_id, user_summary, res.answer)

        res.raw_meta = dict(res.raw_meta or {})
        res.raw_meta["vision_fallback"] = {
            "used": True,
            "mode": "direct_persona",
            "vision_engine": vision_engine.engine_name,
            "vision_model": vision_engine.active_model,
            "primary_engine": primary_engine.engine_name,
        }
        return res

    async def _run_describe_then_persona(
        self,
        *,
        primary_engine: LLMEngine,
        vision_engine: LLMEngine,
        session_id: str,
        transcript: str,
        photo_question: str,
        image_path: Path,
        image_bytes: bytes,
        language: str | None,
        instructions: str | None,
        system_prompt: str | None,
        tools: list[dict[str, Any]] | None,
        tool_executor: ToolExecutorFn | None,
        on_text_chunk: TextChunkCallback | None,
    ) -> EngineTurnResult:
        focus = (photo_question or transcript or "描述眼前画面").strip()
        desc_session = f"{session_id}__vdesc_{uuid.uuid4().hex[:8]}"
        desc_res = await vision_engine.run_photo_turn(
            desc_session,
            focus,
            f"请客观详细描述与该问题相关的画面信息：{focus}",
            image_path=image_path,
            image_bytes=image_bytes,
            language="zh",
            instructions=None,
            system_prompt=_OBJECTIVE_VISION_PROMPT,
        )
        with suppress(Exception):
            vision_engine.reset_session(desc_session)

        visual_description = (desc_res.answer or "").strip() or "照片内容不够清晰。"
        augmented_prompt = (
            f"用户刚刚通过眼镜拍了一张照片并问：{(transcript or photo_question or '看看这是什么').strip()}\n"
            f"[眼前画面客观描述]\n{visual_description}\n"
            "请结合以上画面内容，用你当前的人格和简洁自然口语直接回答用户"
            "（不要提及“根据描述”或暴露背后有视觉转述）。"
        )

        if on_text_chunk is not None:
            final_res = await primary_engine.run_text_turn_stream(
                session_id,
                augmented_prompt,
                language=language,
                instructions=instructions,
                allow_need_photo=False,
                system_prompt=system_prompt,
                tools=tools,
                tool_executor=tool_executor,
                on_text_chunk=on_text_chunk,
            )
        else:
            final_res = await primary_engine.run_text_turn(
                session_id,
                augmented_prompt,
                language=language,
                instructions=instructions,
                allow_need_photo=False,
                system_prompt=system_prompt,
                tools=tools,
                tool_executor=tool_executor,
            )

        final_res.transcript = transcript
        final_res.llm_latency_ms = int(desc_res.llm_latency_ms) + int(final_res.llm_latency_ms)
        final_res.raw_meta = dict(final_res.raw_meta or {})
        final_res.raw_meta["vision_fallback"] = {
            "used": True,
            "mode": "describe_then_persona",
            "vision_engine": vision_engine.engine_name,
            "vision_model": vision_engine.active_model,
            "primary_engine": primary_engine.engine_name,
            "visual_description": visual_description,
            "vision_latency_ms": desc_res.llm_latency_ms,
        }
        return final_res

    async def extract_visual_memory_caption(
        self,
        image_bytes: bytes,
        user_hint: str = "",
        *,
        image_path: Path | None = None,
    ) -> dict[str, Any]:
        """Extract structured `{title, summary, objects, location_hint}` from a photo.

        Uses the configured vision engine (`agy` by default, or `vision_openai_*`
        when `vision_fallback_engine == "openai_vision"`).
        """
        if not image_bytes:
            raise ValueError("image_bytes must not be empty")

        vision_engine = self.get_vision_engine()
        temp_path: Path | None = None
        effective_path = image_path
        if effective_path is None:
            temp_path = await asyncio.to_thread(_write_temp_photo, image_bytes)
            effective_path = temp_path

        hint = (user_hint or "").strip()
        question = (
            f"请提取这张照片的结构化视觉记忆 JSON。用户备注：{hint}"
            if hint
            else "请提取这张照片的结构化视觉记忆 JSON。"
        )
        ephemeral_sid = f"vmem_{uuid.uuid4().hex[:10]}"

        try:
            res = await vision_engine.run_photo_turn(
                ephemeral_sid,
                hint or "记录视觉记忆",
                question,
                image_path=effective_path,
                image_bytes=image_bytes,
                language="zh",
                instructions=None,
                system_prompt=_VISUAL_MEMORY_CAPTION_SYSTEM_PROMPT,
            )
            raw_caption = str((res.raw_meta or {}).get("raw_response") or res.answer)
            return parse_visual_memory_caption(raw_caption, user_hint=hint)
        finally:
            with suppress(Exception):
                vision_engine.reset_session(ephemeral_sid)
            if temp_path is not None:
                with suppress(OSError):
                    await asyncio.to_thread(temp_path.unlink, True)

    async def close(self) -> None:
        """Close any lazily-created internal OpenAI vision engines."""
        engines = list(self._stale_vision_engines)
        self._stale_vision_engines.clear()
        if self._lazy_vision_openai is not None:
            engines.append(self._lazy_vision_openai)
            self._lazy_vision_openai = None
            self._lazy_vision_sig = None
        for eng in engines:
            with suppress(Exception):
                await eng.close()
