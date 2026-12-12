from __future__ import annotations

import inspect
from abc import ABC, abstractmethod
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from app.services.voice_commands import (
    detect_end_conversation_command,
    detect_voice_model_command,
)

TextChunkCallback = Callable[[str], Awaitable[None] | None]
ToolExecutorFn = Callable[[str, dict[str, Any]], Awaitable[dict[str, Any]] | dict[str, Any]]


async def invoke_text_chunk(cb: TextChunkCallback | None, text: str) -> None:
    """Invoke a sync or async text-chunk callback if provided and text is non-empty."""
    if cb is None or not text:
        return
    res = cb(text)
    if inspect.isawaitable(res):
        await res


@dataclass
class EngineTurnResult:
    """Unified turn output across all LLM engines (agy, openai_compat, external bridges)."""

    transcript: str
    answer: str = ""
    need_photo: bool = False
    photo_question: str = ""
    engine_name: str = ""
    model_name: str = ""
    llm_latency_ms: int = 0
    control_action: str = ""
    end_conversation: bool = False
    raw_meta: dict[str, Any] = field(default_factory=dict)
    tool_calls_trace: list[dict[str, Any]] = field(default_factory=list)
    pending_confirmation_id: str = ""
    visual_memory_saved: bool = False


class LLMEngine(ABC):
    """Abstract interface for pluggable gateway LLM engines.

    Implementations (e.g. `AgyEngine`, `OpenAICompatibleEngine`, or external bridges)
    share this contract without changing HTTP routes or Android client contracts.
    """

    engine_name: str = "base"

    @property
    def supports_native_audio(self) -> bool:
        """Return True if this engine accepts raw WAV audio directly without local ASR."""
        return False

    @property
    def supports_vision(self) -> bool:
        """Return True if this engine natively accepts image inputs."""
        return True

    @property
    def supports_tool_calling(self) -> bool:
        """Return True if this engine natively supports structured function/tool calling."""
        return False

    @property
    @abstractmethod
    def active_model(self) -> str:
        """Currently configured model identifier."""

    @abstractmethod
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
        """Process a transcribed user turn, optionally accompanied by a captured photo."""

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
        """Streaming bridge for text turns; subclasses may override for real token streaming."""
        extra: dict[str, Any] = {}
        if system_prompt is not None:
            extra["system_prompt"] = system_prompt
        if tools is not None:
            extra["tools"] = tools
        if tool_executor is not None:
            extra["tool_executor"] = tool_executor
        res = await self.run_text_turn(
            session_id,
            transcript,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            allow_need_photo=allow_need_photo,
            **extra,
        )
        if (
            on_text_chunk is not None
            and not res.need_photo
            and not res.end_conversation
            and not res.control_action
            and not detect_end_conversation_command(res.transcript)
            and detect_voice_model_command(res.transcript) is None
            and res.answer
        ):
            await invoke_text_chunk(on_text_chunk, res.answer)
        return res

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
        """Process a raw WAV audio turn natively (only implemented when supports_native_audio=True)."""
        raise NotImplementedError(f"{self.engine_name} does not support native audio input")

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
        """Streaming bridge for native-audio turns; subclasses may override for real streaming."""
        extra: dict[str, Any] = {}
        if system_prompt is not None:
            extra["system_prompt"] = system_prompt
        if tools is not None:
            extra["tools"] = tools
        if tool_executor is not None:
            extra["tool_executor"] = tool_executor
        res = await self.run_audio_turn(
            session_id,
            audio_bytes,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            allow_need_photo=allow_need_photo,
            **extra,
        )
        if (
            on_text_chunk is not None
            and not res.need_photo
            and not res.end_conversation
            and not res.control_action
            and not detect_end_conversation_command(res.transcript)
            and detect_voice_model_command(res.transcript) is None
            and res.answer
        ):
            await invoke_text_chunk(on_text_chunk, res.answer)
        return res

    @abstractmethod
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
        """Complete a pending visual turn once the glasses Bluetooth photo arrives."""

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
        """Streaming bridge for photo turns; subclasses may override for real token streaming."""
        extra: dict[str, Any] = {}
        if system_prompt is not None:
            extra["system_prompt"] = system_prompt
        if tools is not None:
            extra["tools"] = tools
        if tool_executor is not None:
            extra["tool_executor"] = tool_executor
        res = await self.run_photo_turn(
            session_id,
            transcript,
            photo_question,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            **extra,
        )
        if on_text_chunk is not None and not res.need_photo and not res.end_conversation and res.answer:
            await invoke_text_chunk(on_text_chunk, res.answer)
        return res

    def reset_session(self, session_id: str) -> None:
        """Clear conversational state for a given session_id."""
        return None

    async def set_model(self, model_id: str) -> None:
        """Optional hook to hot-switch the active model on a persistent engine."""
        return None

    async def sleep(self) -> None:
        """Optional hook to release idle subprocess/model resources."""
        await self.close()

    async def close(self) -> None:
        """Optional lifecycle cleanup hook (e.g. terminate persistent daemon processes)."""
        return None
