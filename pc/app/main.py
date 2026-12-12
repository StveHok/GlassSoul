from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import logging
import os
import re
import sys
import time
import uuid
from collections import OrderedDict, deque
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Literal

from fastapi import FastAPI, File, Form, Header, HTTPException, Query, Request, UploadFile
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

from app.config import (
    BASE_DIR,
    Settings,
    ensure_env_file,
    get_lan_ips,
    save_settings_to_env,
)
from app.services.agent import (
    AgentToolbox,
    create_agent_toolbox,
)
from app.services.asr import FasterWhisperASR
from app.services.engines.agy_engine import AgyEngine
from app.services.engines.base import EngineTurnResult, LLMEngine
from app.services.engines.openai_compat_engine import (
    OpenAICompatibleEngine,
    _is_loopback_url,
)
from app.services.engines.vision_fallback import VisionFallbackCoordinator
from app.services.memory.context_builder import AssistantPromptBuilder
from app.services.memory.extractor import AsyncMemoryExtractor, LlmJsonFn
from app.services.memory.store import MemoryKind, TieredMemoryStore, validate_visual_id
from app.services.pairing import PLUGIN_VERSION, PairingManager, validate_pairing_url
from app.services.persona import (
    PersonaManager,
    PersonaProfile,
    _slugify_persona_id,
    extract_and_normalize_tts_override,
)
from app.services.security import (
    IpSecurityGuard,
    extract_client_ip,
    is_loopback_host,
    is_public_allowed_route,
    is_public_edge_request,
    verify_bearer_token,
)
from app.services.streaming import OrderedStreamingTTS, SentenceBuffer
from app.services.sync import SyncCoordinator
from app.services.tts.azure_tts_provider import normalize_azure_region
from app.services.tts.base import TTSProvider, TTSResult
from app.services.tts.local_stubs import (
    create_tts_provider,
    resolve_persona_tts_settings,
    wrap_with_tts_cache,
)
from app.services.vision_router import VisionIntent, detect_visual_intent
from app.services.voice_commands import (
    VoiceModelCommand,
    detect_end_conversation_command,
    detect_pending_confirmation_reply,
    detect_voice_model_command,
    resolve_control_action,
)

STATIC_DIR = Path(__file__).resolve().parent / "static"
_SAFE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{4,64}$")
_MAX_PERSONA_TTS_CACHE = 8
PC_PLUGIN_TOOL_NAMES: tuple[str, ...] = (
    "list_workspace_files",
    "search_workspace_files",
    "read_document_summary",
    "organize_folder",
    "move_or_rename_file",
    "trash_files",
    "submit_background_task",
    "check_background_tasks",
)
PC_PLUGIN_TOOL_SET: frozenset[str] = frozenset(PC_PLUGIN_TOOL_NAMES)
logger = logging.getLogger(__name__)


class _PayloadTooLargeError(Exception):
    """Internal exception raised when streamed request body exceeds max_upload_bytes."""


@dataclass
class PendingTurn:
    turn_id: str
    session_id: str
    transcript: str
    photo_question: str
    engine_name: str
    language: str | None
    instructions: str | None
    asr_ms: int
    turn1_llm_ms: int
    turn1_total_ms: int
    created_at: float
    fast_path_keyword: str = ""
    vision_intent: VisionIntent = "inspect"
    carried_notice_sections: list[str] = field(default_factory=list)


@dataclass
class TurnHistoryEntry:
    turn_id: str
    session_id: str
    timestamp: str
    engine: str
    model: str
    transcript: str
    answer: str
    had_photo: bool
    photo_url: str
    fast_path_keyword: str
    latency_ms: dict[str, int] = field(default_factory=dict)
    persona: str = ""
    pending_confirmation_id: str = ""
    visual_memory_saved: bool = False
    tool_calls_count: int = 0

    def to_dict(self) -> dict[str, Any]:
        return {
            "turn_id": self.turn_id,
            "session_id": self.session_id,
            "timestamp": self.timestamp,
            "engine": self.engine,
            "model": self.model,
            "transcript": self.transcript,
            "answer": self.answer,
            "had_photo": self.had_photo,
            "photo_url": self.photo_url,
            "fast_path_keyword": self.fast_path_keyword,
            "latency_ms": self.latency_ms,
            "persona": self.persona,
            "pending_confirmation_id": self.pending_confirmation_id,
            "visual_memory_saved": self.visual_memory_saved,
            "tool_calls_count": self.tool_calls_count,
        }


class EngineConfigUpdate(BaseModel):
    active_engine: Literal["agy", "openai_compat"] | None = None
    agy_transport: Literal["acp", "cli"] | None = None
    agy_native_audio: bool | None = None
    agy_prewarm_on_startup: bool | None = None
    agy_on_demand_standby: bool | None = None
    agy_idle_sleep_s: int | None = None
    agy_model: str | None = None
    agy_effort: Literal["low", "medium", "high", "xhigh", "max"] | None = None
    openai_base_url: str | None = None
    openai_api_key: str | None = None
    openai_model: str | None = None
    openai_supports_vision: bool | None = None
    openai_proxy: str | None = None
    openai_timeout_s: int | None = None
    openai_presets_json: str | None = None
    vision_fallback_engine: Literal["agy", "openai_vision"] | None = None
    vision_fallback_mode: Literal["direct_persona", "describe_then_persona"] | None = None
    vision_openai_base_url: str | None = None
    vision_openai_api_key: str | None = None
    vision_openai_model: str | None = None
    tts_provider: Literal[
        "edge", "azure", "mimo", "breezeblue", "custom_http", "sherpa_onnx", "gpu_local"
    ] | None = None
    sherpa_tts_dir: str | None = None
    edge_tts_voice: str | None = None
    edge_tts_rate: str | None = None
    edge_tts_proxy: str | None = None
    azure_speech_key: str | None = None
    azure_speech_region: str | None = None
    azure_tts_voice: str | None = None
    azure_tts_rate: str | None = None
    azure_tts_format: str | None = None
    azure_tts_proxy: str | None = None
    mimo_api_key: str | None = None
    mimo_model: str | None = None
    mimo_voice: str | None = None
    mimo_voice_design_prompt: str | None = None
    mimo_style_instructions: str | None = None
    breezeblue_api_key: str | None = None
    breezeblue_voice_id: str | None = None
    breezeblue_model_id: str | None = None
    breezeblue_language: str | None = None
    breezeblue_instructions: str | None = None
    breezeblue_proxy: str | None = None
    custom_tts_url: str | None = None
    custom_tts_format: Literal[
        "openai_speech", "gptsovits", "fish_speech", "generic_json"
    ] | None = None
    custom_tts_api_key: str | None = None
    custom_tts_model: str | None = None
    custom_tts_voice: str | None = None
    custom_tts_ref_audio: str | None = None
    custom_tts_extra_json: str | None = None
    tts_cache_enabled: bool | None = None
    active_persona_id: str | None = None
    memory_enabled: bool | None = None
    memory_auto_extract: bool | None = None
    pc_agent_enabled: bool | None = None
    pc_agent_allow_public: bool | None = None
    pc_agent_allowed_dirs: str | None = None
    pc_agent_confirm_ttl_s: int | None = None
    weather_default_city: str | None = None
    web_search_tavily_key: str | None = None
    save: bool = False


class PrewarmRequest(BaseModel):
    force: bool = False


class PowerRequest(BaseModel):
    action: Literal["wake", "sleep", "status"]


class TestTtsRequest(BaseModel):
    text: str = "你好，我是运行在你电脑上的智能语音助手，很高兴为你服务。"
    tts_provider: Literal[
        "edge", "azure", "mimo", "breezeblue", "custom_http", "sherpa_onnx", "gpu_local"
    ] | None = None
    persona_id: str | None = None
    sherpa_tts_dir: str | None = None
    edge_tts_voice: str | None = None
    edge_tts_rate: str | None = None
    edge_tts_proxy: str | None = None
    azure_speech_key: str | None = None
    azure_speech_region: str | None = None
    azure_tts_voice: str | None = None
    azure_tts_rate: str | None = None
    azure_tts_format: str | None = None
    azure_tts_proxy: str | None = None
    mimo_api_key: str | None = None
    mimo_model: str | None = None
    mimo_voice: str | None = None
    mimo_voice_design_prompt: str | None = None
    mimo_style_instructions: str | None = None
    breezeblue_api_key: str | None = None
    breezeblue_voice_id: str | None = None
    breezeblue_model_id: str | None = None
    breezeblue_language: str | None = None
    breezeblue_instructions: str | None = None
    breezeblue_proxy: str | None = None
    custom_tts_url: str | None = None
    custom_tts_format: Literal[
        "openai_speech", "gptsovits", "fish_speech", "generic_json"
    ] | None = None
    custom_tts_api_key: str | None = None
    custom_tts_model: str | None = None
    custom_tts_voice: str | None = None
    custom_tts_ref_audio: str | None = None
    custom_tts_extra_json: str | None = None


class PersonaUpsertRequest(BaseModel):
    id: str | None = None
    name: str
    aliases: list[str] = Field(default_factory=list)
    system_prompt: str = ""
    speaking_style: str = ""
    tts_override: dict[str, Any] | None = None
    tts_provider: str | None = None
    tts_voice_id: str | None = None
    tts_rate: str | None = None
    tts_instructions: str | None = None
    mood_enabled: bool = True
    description: str = ""


class PersonaActivateRequest(BaseModel):
    save: bool = False


class PersonaImportRequest(BaseModel):
    name: str
    text: str
    id: str | None = None
    aliases: list[str] | None = None
    speaking_style: str = ""
    tts_override: dict[str, Any] | None = None
    tts_provider: str | None = None
    tts_voice_id: str | None = None
    tts_rate: str | None = None
    tts_instructions: str | None = None
    mood_enabled: bool = True
    description: str = ""


class MemoryFileUpdateRequest(BaseModel):
    content: str


class MemoryItemCreateRequest(BaseModel):
    content: str
    kind: MemoryKind = "fact"
    tags: list[str] | str = Field(default_factory=list)
    importance: float = 0.7


class TodoCreateRequest(BaseModel):
    title: str
    due_at: str = ""
    priority: str = "normal"


class FlashNoteCreateRequest(BaseModel):
    content: str
    tags: str | list[str] = ""


class ReminderCreateRequest(BaseModel):
    message: str
    time_expr: str


class ConfirmationRejectRequest(BaseModel):
    reason: str = "rejected_via_web"


class PluginToolExecuteRequest(BaseModel):
    tool_name: str
    arguments: dict[str, Any] = Field(default_factory=dict)
    session_id: str = "glasssoul-phone"


class SyncDeltaRequest(BaseModel):
    since_ms: int = Field(default=0, ge=0)
    device_id: str = Field(default="unknown", max_length=128)
    changes: dict[str, Any] = Field(default_factory=dict)


def _hash_secret(value: str) -> str:
    if not value:
        return ""
    return hashlib.sha256(value.encode("utf-8")).hexdigest()[:16]


def _tts_settings_signature(s: Settings) -> tuple[Any, ...]:
    """Deterministic non-secret cache signature for a resolved Settings TTS configuration."""
    return (
        s.tts_provider,
        bool(s.tts_cache_enabled),
        s.sherpa_tts_dir,
        s.edge_tts_voice,
        s.edge_tts_rate,
        s.edge_tts_proxy,
        _hash_secret(s.azure_speech_key),
        s.azure_speech_region,
        s.azure_tts_voice,
        s.azure_tts_rate,
        s.azure_tts_format,
        s.azure_tts_proxy,
        _hash_secret(s.mimo_api_key),
        s.mimo_model,
        s.mimo_voice,
        s.mimo_voice_design_prompt,
        s.mimo_style_instructions,
        _hash_secret(s.breezeblue_api_key),
        s.breezeblue_voice_id,
        s.breezeblue_model_id,
        s.breezeblue_language,
        s.breezeblue_instructions,
        s.breezeblue_proxy,
        s.custom_tts_url,
        s.custom_tts_format,
        _hash_secret(s.custom_tts_api_key),
        s.custom_tts_model,
        s.custom_tts_voice,
        s.custom_tts_ref_audio,
        s.custom_tts_extra_json,
    )


class _DynamicTTSProxy(TTSProvider):
    """Delegating TTS wrapper so streaming turns always use the active persona's effective TTS."""

    def __init__(self, state: GatewayState) -> None:
        self._state = state

    @property
    def provider_name(self) -> str:  # type: ignore[override]
        return self._state.get_effective_tts_provider().provider_name

    async def synthesize(self, text: str) -> TTSResult:
        return await self._state.get_effective_tts_provider().synthesize(text)

    async def prewarm(self) -> None:
        await self._state.get_effective_tts_provider().prewarm()

    async def close(self) -> None:
        return None


async def _cancel_background_task(task: asyncio.Task[Any] | None) -> None:
    if task is not None and not task.done():
        task.cancel()
        with suppress(asyncio.CancelledError, Exception):
            await task


class GatewayState:
    def __init__(
        self,
        settings: Settings,
        *,
        asr: FasterWhisperASR | None = None,
        agy_engine: LLMEngine | None = None,
        openai_engine: LLMEngine | None = None,
        tts_provider: TTSProvider | None = None,
        security: IpSecurityGuard | None = None,
        persona_manager: PersonaManager | None = None,
        memory_store: TieredMemoryStore | None = None,
        memory_llm_fn: LlmJsonFn | None = None,
        agent_toolbox: AgentToolbox | None = None,
        vision_fallback: VisionFallbackCoordinator | None = None,
        sync_coordinator: SyncCoordinator | None = None,
        pairing_manager: PairingManager | None = None,
    ) -> None:
        self.settings = settings
        self.security = security or IpSecurityGuard()
        self.asr = asr or FasterWhisperASR(settings)

        resolved_agy = agy_engine or AgyEngine(
            settings,
            on_security_denial=lambda method: self.security.record_event(
                "sandbox_denied",
                "agy-acp",
                method,
                "Denied server request in readonly sandbox",
            ),
        )
        resolved_openai = openai_engine or OpenAICompatibleEngine(settings)
        self.engines: dict[str, LLMEngine] = {
            "agy": resolved_agy,
            "openai_compat": resolved_openai,
        }
        self.vision_fallback: VisionFallbackCoordinator = vision_fallback or VisionFallbackCoordinator(
            settings,
            agy_engine=resolved_agy,
        )

        # Persona, tiered long-term memory, prompt builder & guarded PC agent toolbox
        self.persona_manager: PersonaManager = persona_manager or PersonaManager(settings=settings)
        self.memory_store: TieredMemoryStore = memory_store or TieredMemoryStore(
            settings.data_path / "memory"
        )
        self.memory_extractor: AsyncMemoryExtractor = AsyncMemoryExtractor(
            self.memory_store,
            llm_json_fn=memory_llm_fn or self._default_memory_extract_json,
            enabled=settings.memory_enabled,
            auto_extract=settings.memory_auto_extract,
        )
        self.prompt_builder: AssistantPromptBuilder = AssistantPromptBuilder(
            self.memory_store,
            memory_enabled=settings.memory_enabled,
        )
        self.agent: AgentToolbox = agent_toolbox or create_agent_toolbox(settings)
        self.sync_coordinator: SyncCoordinator = sync_coordinator or SyncCoordinator(
            memory_store=self.memory_store,
            persona_manager=self.persona_manager,
            notes_store=self.agent.notes_store,
        )
        self.pairing_manager: PairingManager = pairing_manager or PairingManager(settings)

        self._custom_tts = tts_provider is not None
        self._base_tts_sig: tuple[Any, ...] = _tts_settings_signature(settings)
        self._persona_tts_cache: OrderedDict[tuple[Any, ...], TTSProvider] = OrderedDict()
        if tts_provider is not None:
            self.tts_provider: TTSProvider = tts_provider
        else:
            self.tts_provider = wrap_with_tts_cache(create_tts_provider(settings), settings)

        self.pending_turns: dict[str, PendingTurn] = {}
        self._deferred_notice_sections: list[str] = []
        self.history: deque[TurnHistoryEntry] = deque(maxlen=settings.max_history_items)
        self.photos_dir: Path = settings.data_path / "photos"
        self.photos_dir.mkdir(parents=True, exist_ok=True)
        self.last_activity_at: float = time.monotonic()
        self.last_turn_at: datetime | None = None
        self.in_flight_turns: int = 0
        self._prewarm_task: asyncio.Task[Any] | None = None
        self._asr_prewarm_task: asyncio.Task[None] | None = None
        self._tts_prewarm_task: asyncio.Task[None] | None = None
        self._idle_sleep_task: asyncio.Task[Any] | None = None
        self._ddns_task: asyncio.Task[Any] | None = None

    async def _default_memory_extract_json(self, prompt: str) -> dict[str, Any] | str | None:
        """Best-effort post-reply memory extraction using OpenAI-compatible HTTP when configured.

        Never blocks `agy acp`'s single daemon lock and safely returns None if no non-blocking
        extraction endpoint is configured.
        """
        openai_eng = self.engines.get("openai_compat")
        if not isinstance(openai_eng, OpenAICompatibleEngine):
            return None

        base_url = openai_eng._effective_base_url()
        api_key = openai_eng._effective_api_key()
        has_transport = getattr(openai_eng, "_transport", None) is not None
        if not base_url or (not api_key and not _is_loopback_url(base_url) and not has_transport):
            return None

        ephemeral_sid = f"__mem_extract_{uuid.uuid4().hex[:10]}"
        try:
            res = await openai_eng.run_text_turn(
                ephemeral_sid,
                prompt,
                allow_need_photo=False,
                system_prompt=(
                    "你是严谨的长期记忆提炼器，严格只输出一个合法 JSON 对象，"
                    "不要 Markdown 代码块、不要多余说明文字。"
                ),
            )
            return str((res.raw_meta or {}).get("raw_response") or res.answer)
        finally:
            with suppress(Exception):
                openai_eng.reset_session(ephemeral_sid)

    def sync_runtime_flags(self) -> None:
        """Keep memory extractor & prompt builder flags aligned with mutable `settings`."""
        self.memory_extractor.enabled = bool(self.settings.memory_enabled)
        self.memory_extractor.auto_extract = bool(self.settings.memory_auto_extract)
        self.prompt_builder.memory_enabled = bool(self.settings.memory_enabled)

    def get_effective_tts_provider(self, persona: PersonaProfile | None = None) -> TTSProvider:
        """Resolve the active TTS provider honoring per-persona `tts_override`.

        Always returns the injected `self.tts_provider` when `self._custom_tts` is True (tests).
        """
        if self._custom_tts:
            return self.tts_provider

        active = persona or self.persona_manager.get_active()
        override = active.tts_override
        if not override:
            return self.tts_provider

        try:
            eff_settings = resolve_persona_tts_settings(self.settings, override)
        except ValueError as exc:
            logger.warning(
                "Invalid tts_override on persona '%s', falling back to global TTS: %s",
                active.id,
                exc,
            )
            return self.tts_provider

        sig = _tts_settings_signature(eff_settings)
        if sig == self._base_tts_sig:
            return self.tts_provider

        cached = self._persona_tts_cache.get(sig)
        if cached is not None:
            self._persona_tts_cache.move_to_end(sig)
            return cached

        try:
            provider = wrap_with_tts_cache(create_tts_provider(eff_settings), eff_settings)
        except Exception as exc:
            logger.warning(
                "Failed constructing persona TTS provider for '%s', falling back to global TTS: %s",
                active.id,
                exc,
            )
            return self.tts_provider

        self._persona_tts_cache[sig] = provider
        while len(self._persona_tts_cache) > _MAX_PERSONA_TTS_CACHE:
            _, evicted = self._persona_tts_cache.popitem(last=False)
            try:
                loop = asyncio.get_running_loop()
                loop.create_task(self._close_provider_quiet(evicted))
            except RuntimeError:
                pass
        return provider

    @staticmethod
    async def _close_provider_quiet(provider: TTSProvider) -> None:
        with suppress(Exception):
            await provider.close()

    async def _close_persona_tts_cache(self) -> None:
        providers = list(self._persona_tts_cache.values())
        self._persona_tts_cache.clear()
        for prov in providers:
            with suppress(Exception):
                await prov.close()

    def touch_activity(self) -> None:
        self.last_activity_at = time.monotonic()

    @property
    def power_mode(self) -> Literal["active", "warming", "standby"]:
        st = self.get_agy_acp_status()
        if st["agy_acp_ready"]:
            return "active"
        if st["agy_acp_warming"] or (
            self._prewarm_task is not None and not self._prewarm_task.done()
        ):
            return "warming"
        return "standby"

    def get_power_status(self) -> dict[str, Any]:
        st = self.get_agy_acp_status()
        ready = bool(st["agy_acp_ready"])
        warmed = bool(st["agy_acp_warmed"])
        warming = bool(
            st["agy_acp_warming"]
            or (self._prewarm_task is not None and not self._prewarm_task.done())
        )
        if ready:
            mode: Literal["active", "warming", "standby"] = "active"
        elif warming:
            mode = "warming"
        else:
            mode = "standby"
        return {
            "ok": True,
            "mode": mode,
            "agy_acp_ready": ready,
            "agy_acp_warmed": warmed,
            "agy_acp_warming": warming,
            "idle_sleep_s": self.settings.agy_idle_sleep_s,
            "asr_loaded": bool(getattr(self.asr, "is_loaded", False)),
        }

    async def _safe_prewarm_asr(self) -> None:
        with suppress(Exception):
            await self.asr.warmup()

    async def _safe_prewarm_tts(self) -> None:
        with suppress(Exception):
            await self.get_effective_tts_provider().prewarm()

    async def _wait_for_asr_prewarm(self) -> None:
        if self._asr_prewarm_task is not None:
            # Cancelling the await would not stop Whisper's worker thread.
            await asyncio.shield(self._asr_prewarm_task)

    def trigger_wake(self, *, force: bool = False) -> dict[str, Any]:
        """Schedule resource prewarms and return the current power status."""
        self.touch_activity()
        if (not self.settings.agy_native_audio) and (
            self._asr_prewarm_task is None or self._asr_prewarm_task.done()
        ):
            self._asr_prewarm_task = asyncio.create_task(self._safe_prewarm_asr())
        if self._tts_prewarm_task is None or self._tts_prewarm_task.done():
            self._tts_prewarm_task = asyncio.create_task(self._safe_prewarm_tts())
        agy_eng = self.engines.get("agy")
        prewarm_fn = getattr(agy_eng, "ensure_prewarmed", None)
        if self.settings.agy_transport == "acp" and callable(prewarm_fn):
            st = self.get_agy_acp_status()
            already_running = self._prewarm_task is not None and not self._prewarm_task.done()
            if not already_running and (force or not (st["agy_acp_ready"] and st["agy_acp_warmed"])):
                async def _bg_prewarm() -> None:
                    try:
                        await prewarm_fn(force=force)
                        self.touch_activity()
                    except asyncio.CancelledError:
                        raise
                    except Exception as exc:
                        logger.warning("Background agy acp prewarm failed: %s", exc)

                self._prewarm_task = asyncio.create_task(_bg_prewarm())
        return self.get_power_status()

    async def trigger_sleep(self) -> dict[str, Any]:
        """Stop ACP and release idle speech resources."""
        await _cancel_background_task(self._prewarm_task)
        await _cancel_background_task(self._tts_prewarm_task)

        try:
            agy_eng = self.engines.get("agy")
            sleep_fn = getattr(agy_eng, "sleep", None)
            if callable(sleep_fn):
                await sleep_fn()
            else:
                close_fn = getattr(agy_eng, "close", None)
                if callable(close_fn):
                    await close_fn()
        finally:
            try:
                await self._wait_for_asr_prewarm()
                if hasattr(self.asr, "unload"):
                    await asyncio.to_thread(self.asr.unload)
            finally:
                with suppress(Exception):
                    await self.tts_provider.close()
                await self._close_persona_tts_cache()
        return self.get_power_status()

    async def maybe_idle_sleep(self, *, now: float | None = None) -> bool:
        """Release resources after the configured idle interval with no turn in flight."""
        idle_limit = self.settings.agy_idle_sleep_s
        if idle_limit <= 0:
            return False
        if self.in_flight_turns > 0:
            return False
        agy_eng = self.engines.get("agy")
        if getattr(agy_eng, "is_busy", False):
            return False
        st = self.get_agy_acp_status()
        prewarm_running = any(
            task is not None and not task.done()
            for task in (self._prewarm_task, self._asr_prewarm_task)
        )
        if not (
            st["agy_acp_ready"]
            or st["agy_acp_warming"]
            or prewarm_running
            or getattr(self.asr, "is_loaded", False)
        ):
            return False
        current = time.monotonic() if now is None else now
        if (current - self.last_activity_at) < float(idle_limit):
            return False
        logger.info(
            "Auto-sleeping gateway after %.0fs idle (limit=%ds)",
            current - self.last_activity_at,
            idle_limit,
        )
        await self.trigger_sleep()
        return True

    def active_engine(self) -> LLMEngine:
        eng = self.engines.get(self.settings.active_engine)
        if eng is None:
            raise ValueError(
                f"Active engine '{self.settings.active_engine}' is not initialized in this runtime"
            )
        return eng

    def get_engine(self, name: str) -> LLMEngine:
        if name in self.engines:
            return self.engines[name]
        return self.active_engine()

    def get_agy_acp_status(self) -> dict[str, Any]:
        agy_eng = self.engines.get("agy")
        status_fn = getattr(agy_eng, "get_acp_status", None)
        if callable(status_fn):
            return dict(status_fn())
        return {
            "agy_transport": self.settings.agy_transport,
            "agy_native_audio": self.settings.agy_native_audio,
            "agy_sandbox_readonly": self.settings.agy_sandbox_readonly,
            "agy_sandbox_denied_requests": 0,
            "agy_acp_ready": False,
            "agy_acp_warmed": False,
            "agy_acp_warming": False,
            "agy_acp_model": self.settings.agy_model,
            "agy_acp_last_cached_tokens": 0,
        }

    async def rebuild_tts_if_managed(self) -> None:
        if not self._custom_tts:
            old_provider = self.tts_provider
            self.tts_provider = wrap_with_tts_cache(
                create_tts_provider(self.settings), self.settings
            )
            self._base_tts_sig = _tts_settings_signature(self.settings)
            with suppress(Exception):
                await old_provider.close()
            await self._close_persona_tts_cache()

    def get_tts_cache_stats(self) -> dict[str, int]:
        providers = [self.tts_provider, *self._persona_tts_cache.values()]
        hits = sum(int(getattr(p, "cache_hits", 0) or 0) for p in providers)
        misses = sum(int(getattr(p, "cache_misses", 0) or 0) for p in providers)
        return {"hits": hits, "misses": misses}

    def pop_deferred_notice_sections(self) -> list[str]:
        if not self._deferred_notice_sections:
            return []
        out = list(self._deferred_notice_sections)
        self._deferred_notice_sections.clear()
        return out

    def requeue_notice_sections(self, sections: list[str] | None) -> None:
        if not sections:
            return
        for sec in sections:
            if sec and sec not in self._deferred_notice_sections:
                self._deferred_notice_sections.append(sec)

    def prune_pending_turns(self) -> None:
        now = time.monotonic()
        ttl = float(self.settings.pending_turn_ttl_s)
        expired = [
            tid
            for tid, item in self.pending_turns.items()
            if (now - item.created_at) > ttl
        ]
        for tid in expired:
            removed = self.pending_turns.pop(tid, None)
            if removed is not None and removed.carried_notice_sections:
                self.requeue_notice_sections(removed.carried_notice_sections)

    def save_photo(self, turn_id: str, image_bytes: bytes) -> Path:
        self.photos_dir.mkdir(parents=True, exist_ok=True)
        path = self.photos_dir / f"{turn_id}.jpg"
        path.write_bytes(image_bytes)
        return path

    def record_history(
        self,
        *,
        turn_id: str,
        session_id: str,
        engine: str,
        model: str,
        transcript: str,
        answer: str,
        had_photo: bool,
        fast_path_keyword: str,
        latency_ms: dict[str, int],
        persona: str = "",
        pending_confirmation_id: str = "",
        visual_memory_saved: bool = False,
        tool_calls_count: int = 0,
    ) -> None:
        entry = TurnHistoryEntry(
            turn_id=turn_id,
            session_id=session_id,
            timestamp=datetime.now(timezone.utc).astimezone().strftime("%H:%M:%S"),
            engine=engine,
            model=model,
            transcript=transcript,
            answer=answer,
            had_photo=had_photo,
            photo_url=f"/v1/photos/{turn_id}.jpg" if had_photo else "",
            fast_path_keyword=fast_path_keyword,
            latency_ms=latency_ms,
            persona=persona or self.persona_manager.active_persona_id,
            pending_confirmation_id=pending_confirmation_id,
            visual_memory_saved=visual_memory_saved,
            tool_calls_count=tool_calls_count,
        )
        self.history.appendleft(entry)

    def compute_engine_stats(self) -> dict[str, dict[str, Any]]:
        buckets: dict[str, list[TurnHistoryEntry]] = {}
        for item in self.history:
            buckets.setdefault(item.engine, []).append(item)

        stats: dict[str, dict[str, Any]] = {}
        for eng_name, items in buckets.items():
            n = len(items)
            stats[eng_name] = {
                "count": n,
                "avg_asr_ms": round(sum(i.latency_ms.get("asr", 0) for i in items) / n),
                "avg_llm_ms": round(sum(i.latency_ms.get("llm", 0) for i in items) / n),
                "avg_tts_ms": round(sum(i.latency_ms.get("tts", 0) for i in items) / n),
                "avg_total_ms": round(sum(i.latency_ms.get("total", 0) for i in items) / n),
            }
        return stats


def _extract_bearer_token(authorization: str | None) -> str | None:
    if not authorization:
        return None
    parts = authorization.strip().split(None, 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return None
    return parts[1].strip()


def _is_token_valid(expected_token: str, authorization: str | None) -> bool:
    expected = (expected_token or "").strip()
    if not expected:
        return True
    provided = _extract_bearer_token(authorization)
    return verify_bearer_token(provided, expected)


def _is_loopback_request(request: Request) -> bool:
    host = request.client.host if request.client else ""
    return is_loopback_host(host) and not is_public_edge_request(request)


def _require_bearer(
    settings: Settings,
    authorization: str | None,
    *,
    request: Request | None = None,
    security: IpSecurityGuard | None = None,
) -> None:
    if security is not None and request is not None:
        client_ip = extract_client_ip(request)
        banned, retry_after = security.is_banned(client_ip)
        if banned:
            raise HTTPException(
                status_code=429,
                detail="Too many failed authentication attempts; IP temporarily banned",
                headers={"Retry-After": str(retry_after)},
            )

    if not _is_token_valid(settings.gateway_token, authorization):
        if security is not None and request is not None:
            client_ip = extract_client_ip(request)
            security.record_auth_failure(client_ip, request.url.path)
        raise HTTPException(
            status_code=401,
            detail="Invalid or missing Bearer token",
            headers={"WWW-Authenticate": "Bearer"},
        )

    if security is not None and request is not None:
        security.record_auth_success(extract_client_ip(request))


def _require_bearer_or_localhost(
    request: Request,
    settings: Settings,
    authorization: str | None,
    *,
    security: IpSecurityGuard | None = None,
) -> None:
    if _is_loopback_request(request):
        return
    _require_bearer(settings, authorization, request=request, security=security)


class SecurityHardeningMiddleware:
    """ASGI middleware enforcing public-edge 4-route 404 whitelist and max request body size (413)."""

    def __init__(self, app: Any, state: GatewayState) -> None:
        self.app = app
        self.state = state

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return

        req = Request(scope)
        method = req.method
        path = req.url.path
        client_ip = extract_client_ip(req)

        # 1. Public-edge strict route whitelist (defense-in-depth behind Caddy)
        if self.state.settings.public_hardening and is_public_edge_request(req):
            if not is_public_allowed_route(method, path):
                self.state.security.record_event(
                    "public_blocked",
                    client_ip,
                    path,
                    f"{method} blocked on public edge",
                )
                resp = JSONResponse(status_code=404, content={"detail": "Not Found"})
                await resp(scope, receive, send)
                return

        # 2. Max request body size check (fast Content-Length reject + streaming byte cap)
        max_bytes = self.state.settings.max_upload_bytes
        if max_bytes > 0 and method.upper() in ("POST", "PUT", "PATCH"):
            cl_raw = req.headers.get("content-length")
            if cl_raw is not None:
                try:
                    if int(cl_raw) > max_bytes:
                        self.state.security.record_event(
                            "payload_too_large",
                            client_ip,
                            path,
                            f"Content-Length {cl_raw} exceeds {max_bytes} bytes",
                        )
                        resp = JSONResponse(
                            status_code=413,
                            content={"detail": "Request body too large"},
                        )
                        await resp(scope, receive, send)
                        return
                except ValueError:
                    pass

            received_bytes = 0
            response_started = False

            async def limited_receive() -> dict[str, Any]:
                nonlocal received_bytes
                message = await receive()
                if message.get("type") == "http.request":
                    body_chunk = message.get("body") or b""
                    received_bytes += len(body_chunk)
                    if received_bytes > max_bytes:
                        self.state.security.record_event(
                            "payload_too_large",
                            client_ip,
                            path,
                            f"Streamed body {received_bytes} exceeds {max_bytes} bytes",
                        )
                        raise _PayloadTooLargeError()
                return message

            async def tracking_send(message: dict[str, Any]) -> None:
                nonlocal response_started
                if message.get("type") == "http.response.start":
                    response_started = True
                await send(message)

            try:
                await self.app(scope, limited_receive, tracking_send)
            except _PayloadTooLargeError:
                if not response_started:
                    resp = JSONResponse(
                        status_code=413,
                        content={"detail": "Request body too large"},
                    )
                    await resp(scope, receive, send)
            return

        await self.app(scope, receive, send)


def _normalize_tags_input(raw_tags: list[str] | str | None) -> list[str]:
    if raw_tags is None:
        return []
    if isinstance(raw_tags, list):
        return [str(t).strip() for t in raw_tags if str(t).strip()]
    return [t.strip() for t in re.split(r"[,，\s]+", str(raw_tags)) if t.strip()]


def _serialize_config_fields(state: GatewayState) -> dict[str, Any]:
    s = state.settings
    active_persona = state.persona_manager.get_active()
    cache_stats = state.get_tts_cache_stats()
    return {
        "engine": s.active_engine,
        "model": s.active_model,
        "agy_model": s.agy_model,
        "agy_effort": s.agy_effort,
        "agy_prewarm_on_startup": s.agy_prewarm_on_startup,
        "agy_on_demand_standby": s.agy_on_demand_standby,
        "agy_idle_sleep_s": s.agy_idle_sleep_s,
        "power_mode": state.power_mode,
        "openai_base_url": s.openai_base_url,
        "openai_model": s.openai_model,
        "openai_supports_vision": s.openai_supports_vision,
        "openai_proxy": s.openai_proxy,
        "openai_timeout_s": s.openai_timeout_s,
        "openai_presets_json": s.openai_presets_json,
        "has_openai_api_key": bool(s.openai_api_key),
        "vision_fallback_engine": s.vision_fallback_engine,
        "vision_fallback_mode": s.vision_fallback_mode,
        "vision_openai_base_url": s.vision_openai_base_url,
        "vision_openai_model": s.vision_openai_model,
        "has_vision_openai_api_key": bool(s.vision_openai_api_key),
        "tts": s.tts_provider,
        "tts_cache_enabled": s.tts_cache_enabled,
        "tts_cache_hits": cache_stats["hits"],
        "sherpa_tts_dir": s.sherpa_tts_dir,
        "edge_tts_voice": s.edge_tts_voice,
        "edge_tts_rate": s.edge_tts_rate,
        "edge_tts_proxy": s.edge_tts_proxy,
        "has_azure_speech_key": bool(s.azure_speech_key),
        "azure_speech_region": s.azure_speech_region,
        "azure_tts_voice": s.azure_tts_voice,
        "azure_tts_rate": s.azure_tts_rate,
        "azure_tts_format": s.azure_tts_format,
        "azure_tts_proxy": s.azure_tts_proxy,
        "has_mimo_api_key": bool(s.mimo_api_key),
        "mimo_model": s.mimo_model,
        "mimo_voice": s.mimo_voice,
        "mimo_voice_design_prompt": s.mimo_voice_design_prompt,
        "mimo_style_instructions": s.mimo_style_instructions,
        "has_breezeblue_api_key": bool(s.breezeblue_api_key),
        "breezeblue_voice_id": s.breezeblue_voice_id,
        "breezeblue_model_id": s.breezeblue_model_id,
        "breezeblue_language": s.breezeblue_language,
        "breezeblue_instructions": s.breezeblue_instructions,
        "breezeblue_proxy": s.breezeblue_proxy,
        "custom_tts_url": s.custom_tts_url,
        "custom_tts_format": s.custom_tts_format,
        "has_custom_tts_api_key": bool(s.custom_tts_api_key),
        "custom_tts_model": s.custom_tts_model,
        "custom_tts_voice": s.custom_tts_voice,
        "custom_tts_ref_audio": s.custom_tts_ref_audio,
        "custom_tts_extra_json": s.custom_tts_extra_json,
        "active_persona_id": active_persona.id,
        "active_persona_name": active_persona.name,
        "memory_enabled": s.memory_enabled,
        "memory_auto_extract": s.memory_auto_extract,
        "pc_agent_enabled": s.pc_agent_enabled,
        "pc_agent_allow_public": s.pc_agent_allow_public,
        "pc_agent_allowed_dirs": s.pc_agent_allowed_dirs,
        "pc_agent_resolved_roots": [str(r) for r in state.agent.sandbox.get_all_roots()],
        "pc_agent_confirm_ttl_s": s.pc_agent_confirm_ttl_s,
        "weather_default_city": s.weather_default_city,
        "has_web_search_tavily_key": bool(s.web_search_tavily_key),
        **state.get_agy_acp_status(),
    }


def create_app(
    settings: Settings | None = None,
    *,
    asr: FasterWhisperASR | None = None,
    agy_engine: LLMEngine | None = None,
    openai_engine: LLMEngine | None = None,
    tts_provider: TTSProvider | None = None,
    security: IpSecurityGuard | None = None,
    persona_manager: PersonaManager | None = None,
    memory_store: TieredMemoryStore | None = None,
    memory_llm_fn: LlmJsonFn | None = None,
    agent_toolbox: AgentToolbox | None = None,
    vision_fallback: VisionFallbackCoordinator | None = None,
    sync_coordinator: SyncCoordinator | None = None,
    pairing_manager: PairingManager | None = None,
    env_path: Path | None = None,
) -> FastAPI:
    if settings is None:
        ensure_env_file(env_path)
        settings = Settings()

    state = GatewayState(
        settings,
        asr=asr,
        agy_engine=agy_engine,
        openai_engine=openai_engine,
        tts_provider=tts_provider,
        security=security,
        persona_manager=persona_manager,
        memory_store=memory_store,
        memory_llm_fn=memory_llm_fn,
        agent_toolbox=agent_toolbox,
        vision_fallback=vision_fallback,
        sync_coordinator=sync_coordinator,
        pairing_manager=pairing_manager,
    )

    def _is_stream_requested(flag: str | None) -> bool:
        return (flag or "").strip().lower() in ("1", "true", "yes", "on")

    def _ndjson_line(payload: dict[str, Any]) -> str:
        return json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n"

    async def _embedded_ddns_loop() -> None:
        scripts_dir = str(BASE_DIR / "scripts")
        if scripts_dir not in sys.path:
            sys.path.insert(0, scripts_dir)
        try:
            import alidns_ddns as ddns  # type: ignore[import-not-found]
        except Exception as exc:
            logger.warning("Embedded DDNS disabled: failed importing alidns_ddns: %s", exc)
            return

        cfg = ddns.DdnsConfig(
            public_domain=state.settings.public_domain,
            aliyun_access_key_id=state.settings.aliyun_access_key_id,
            aliyun_access_key_secret=state.settings.aliyun_access_key_secret,
            ddns_interval_s=max(30, int(state.settings.ddns_interval_s)),
            env_path=env_path,
        )
        if not cfg.has_credentials:
            logger.info("Embedded DDNS skipped: Aliyun RAM credentials not configured")
            return

        last_synced_ipv6: str | None = os.environ.get("XIAOLINK_DDNS_INITIAL_IPV6") or None
        interval_s = max(30, int(cfg.ddns_interval_s))
        client = ddns.AlidnsClient(cfg.aliyun_access_key_id, cfg.aliyun_access_key_secret)
        logger.info(
            "Embedded asyncio DDNS loop started for %s (interval=%ds)",
            cfg.public_domain,
            interval_s,
        )

        # If launcher already synced before uvicorn started, sleep one interval first
        if last_synced_ipv6:
            await asyncio.sleep(interval_s)

        while True:
            try:
                _, last_synced_ipv6 = await asyncio.to_thread(
                    ddns.sync_once,
                    cfg,
                    last_synced_ipv6=last_synced_ipv6,
                    client=client,
                )
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning("Embedded DDNS cycle error: %s", exc)
            await asyncio.sleep(interval_s)

    async def _idle_sleep_loop() -> None:
        while True:
            idle_s = state.settings.agy_idle_sleep_s
            sleep_step = min(60.0, max(0.2, float(idle_s) / 2.0)) if idle_s > 0 else 60.0
            await asyncio.sleep(sleep_step)
            try:
                await state.maybe_idle_sleep()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning("Idle auto-sleep watcher error: %s", exc)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        agy_eng = state.engines.get("agy")
        if (
            state.settings.agy_transport == "acp"
            and state.settings.agy_prewarm_on_startup
            and not state.settings.agy_on_demand_standby
            and isinstance(agy_eng, AgyEngine)
        ):
            state.trigger_wake(force=False)

        state._idle_sleep_task = asyncio.create_task(_idle_sleep_loop())
        if state.settings.embedded_ddns_enabled:
            state._ddns_task = asyncio.create_task(_embedded_ddns_loop())
        state.agent.start_background_services()
        if state.settings.mdns_enabled:
            await state.pairing_manager.start()

        try:
            yield
        finally:
            with suppress(Exception):
                await state.pairing_manager.stop()
            for bg_task in (
                state._idle_sleep_task,
                state._ddns_task,
                state._prewarm_task,
                state._tts_prewarm_task,
            ):
                await _cancel_background_task(bg_task)
            state._idle_sleep_task = None
            state._ddns_task = None
            state._prewarm_task = None
            state._tts_prewarm_task = None

            with suppress(asyncio.TimeoutError, Exception):
                await asyncio.wait_for(state.memory_extractor.drain(), timeout=5.0)
            with suppress(Exception):
                await state.agent.close()
            with suppress(Exception):
                await state.vision_fallback.close()
            for eng in state.engines.values():
                close_fn = getattr(eng, "close", None)
                if callable(close_fn):
                    with suppress(Exception):
                        await close_fn()
            with suppress(Exception):
                await state.tts_provider.close()
            await state._close_persona_tts_cache()
            await state._wait_for_asr_prewarm()
            state._asr_prewarm_task = None
            close_asr = getattr(state.asr, "close", None)
            if callable(close_asr):
                with suppress(Exception):
                    await close_asr()
            with suppress(Exception):
                state.memory_store.close()

    app = FastAPI(
        title="XiaoLink Assistant Gateway",
        version="0.5.0",
        lifespan=lifespan,
        docs_url=None if settings.public_hardening else "/docs",
        redoc_url=None if settings.public_hardening else "/redoc",
        openapi_url=None if settings.public_hardening else "/openapi.json",
    )
    app.state.gateway = state
    app.add_middleware(SecurityHardeningMiddleware, state=state)

    @app.exception_handler(_PayloadTooLargeError)
    async def _payload_too_large_handler(_req: Request, _exc: _PayloadTooLargeError) -> JSONResponse:
        return JSONResponse(status_code=413, content={"detail": "Request body too large"})

    async def _apply_voice_model_command(cmd: VoiceModelCommand) -> None:
        state.settings.active_engine = "agy"
        state.settings.agy_model = cmd.target_model
        agy_eng = state.engines.get("agy")
        set_model_fn = getattr(agy_eng, "set_model", None)
        if callable(set_model_fn):
            await set_model_fn(cmd.target_model)

    def _voice_cmd_engine_and_model(cmd: VoiceModelCommand) -> tuple[str, str]:
        return "agy", cmd.target_model

    def _effective_vision_intent(raw_intent: VisionIntent) -> VisionIntent:
        if raw_intent == "visual_memory":
            return "visual_memory" if state.settings.memory_enabled else "inspect"
        return raw_intent if raw_intent != "none" else "inspect"

    async def _try_handle_pending_confirmation_voice(
        session_id: str,
        transcript: str,
        *,
        is_public: bool,
    ) -> EngineTurnResult | None:
        if not state.settings.pc_agent_enabled:
            return None
        pending_act = await asyncio.to_thread(
            state.agent.confirmations.get_pending_for_session, session_id
        )
        if pending_act is None:
            return None
        decision = detect_pending_confirmation_reply(transcript, has_pending_action=True)
        if decision is None:
            return None

        if decision == "confirm":
            res = await state.agent.registry.run_confirmed(
                pending_act.action_id,
                is_public=is_public,
            )
            status_val = str(res.get("status") or "ok")
            if status_val in ("ok", "queued"):
                spoken = str(res.get("message") or f"好的，已经执行：{pending_act.summary_zh}。")
            else:
                spoken = str(
                    res.get("message")
                    or res.get("error")
                    or "该操作未能完成，请查看控制台记录。"
                )
            return EngineTurnResult(
                transcript=transcript,
                answer=spoken,
                need_photo=False,
                engine_name="pc_agent",
                model_name=pending_act.tool_name,
                llm_latency_ms=0,
                control_action="confirm_agent_action",
                tool_calls_trace=[
                    {
                        "name": pending_act.tool_name,
                        "confirmation_id": pending_act.action_id,
                        "status": status_val,
                        "result": res,
                    }
                ],
            )

        with suppress(KeyError, ValueError):
            await asyncio.to_thread(
                state.agent.confirmations.reject,
                pending_act.action_id,
                reason="voice_cancelled",
            )
        return EngineTurnResult(
            transcript=transcript,
            answer="好的，已取消刚才的操作。",
            need_photo=False,
            engine_name="pc_agent",
            model_name=pending_act.tool_name,
            llm_latency_ms=0,
            control_action="cancel_agent_action",
        )

    async def _try_handle_persona_switch(transcript: str) -> EngineTurnResult | None:
        target_id = state.persona_manager.match_alias(transcript)
        if not target_id:
            return None
        try:
            persona = await asyncio.to_thread(state.persona_manager.activate, target_id)
        except (KeyError, ValueError):
            return None
        state.settings.active_persona_id = persona.id
        # Touch effective TTS resolver so the confirmation itself speaks in the new voice
        _ = state.get_effective_tts_provider(persona)
        if persona.id == "dafeiyu":
            reply = "哼，大肥鱼回来啦，有什么事直说吧。"
        else:
            reply = f"已切换到{persona.name}。"
        return EngineTurnResult(
            transcript=transcript,
            answer=reply,
            need_photo=False,
            engine_name="persona",
            model_name=persona.id,
            llm_latency_ms=0,
            control_action=f"switch_persona:{persona.id}",
        )

    async def _build_turn_context(
        session_id: str,
        transcript: str,
        *,
        include_tools: bool,
        is_public: bool,
        pop_notices: bool = True,
        carried_notice_sections: list[str] | None = None,
    ) -> tuple[PersonaProfile, str, list[dict[str, Any]] | None, Any, list[str]]:
        persona = state.persona_manager.get_active()
        active_notice_sections: list[str] = []
        for sec in carried_notice_sections or []:
            if sec and sec not in active_notice_sections:
                active_notice_sections.append(sec)

        if pop_notices:
            for sec in state.pop_deferred_notice_sections():
                if sec and sec not in active_notice_sections:
                    active_notice_sections.append(sec)

            due_rems = await asyncio.to_thread(state.agent.reminder_watcher.pop_due_voice_notices)
            if due_rems:
                rem_lines = [
                    f"- {r.get('message', '')}（计划时间：{r.get('remind_at', '')}）"
                    for r in due_rems
                ]
                active_notice_sections.append(
                    "【到期提醒（请在回复开头自然顺带提醒用户）】\n" + "\n".join(rem_lines)
                )

            done_jobs = await asyncio.to_thread(state.agent.worker_manager.pop_finished_voice_notices)
            if done_jobs:
                job_lines = []
                for j in done_jobs:
                    st = str(j.get("status") or "")
                    detail = str(j.get("output_summary") or j.get("error") or st)[:240]
                    job_lines.append(f"- 后台任务「{j.get('title', '')}」（{st}）：{detail}")
                active_notice_sections.append(
                    "【刚完成的后台电脑任务（请自然简洁地向用户汇报结果）】\n" + "\n".join(job_lines)
                )

        extra_sections: list[str] = list(active_notice_sections)

        if state.settings.pc_agent_enabled:
            pending_act = await asyncio.to_thread(
                state.agent.confirmations.get_pending_for_session, session_id
            )
            if pending_act is not None:
                extra_sections.append(
                    f"【待确认高风险操作】当前会话存在待确认操作：{pending_act.summary_zh}（用户说“确认执行”或“取消”即可生效）。"
                )

        system_prompt = await asyncio.to_thread(
            state.prompt_builder.build,
            persona,
            transcript,
            session_id,
            last_interaction_at=state.last_turn_at,
            recent_turns=len(state.history),
            extra_sections=extra_sections,
            memory_enabled=state.settings.memory_enabled,
        )

        if include_tools and state.settings.pc_agent_enabled:
            tools = state.agent.registry.openai_tools()
            tool_executor = state.agent.registry.make_tool_executor(
                session_id=session_id,
                is_public=is_public,
            )
        else:
            tools = None
            tool_executor = None

        return persona, system_prompt, tools, tool_executor, active_notice_sections

    async def _handle_visual_memory_capture(
        *,
        session_id: str,
        transcript: str,
        image_path: Path,
        image_bytes: bytes,
    ) -> EngineTurnResult:
        t0 = time.perf_counter()
        caption = await state.vision_fallback.extract_visual_memory_caption(
            image_bytes,
            user_hint=transcript,
            image_path=image_path,
        )
        vis_item = await asyncio.to_thread(
            state.memory_store.add_visual_memory,
            image_bytes,
            caption,
            source_session=session_id,
        )
        elapsed_ms = int((time.perf_counter() - t0) * 1000)

        active_persona = state.persona_manager.get_active()
        detail = (vis_item.summary or vis_item.title or "眼前这个画面").strip().rstrip("。！")
        if vis_item.location_hint and vis_item.location_hint not in detail:
            detail = f"{detail}，位置在{vis_item.location_hint}"
        if active_persona.id == "dafeiyu":
            spoken = f"好啦，已经帮你记在视觉相册里了：{detail}。"
        else:
            spoken = f"已保存视觉记忆：{detail}。"

        vis_engine_name = "vision_memory"
        vis_model_name = state.settings.active_model
        with suppress(Exception):
            ve = state.vision_fallback.get_vision_engine()
            vis_engine_name = ve.engine_name
            vis_model_name = ve.active_model

        return EngineTurnResult(
            transcript=transcript,
            answer=spoken,
            need_photo=False,
            photo_question="",
            engine_name=vis_engine_name,
            model_name=vis_model_name,
            llm_latency_ms=elapsed_ms,
            visual_memory_saved=True,
            raw_meta={"visual_memory": vis_item.to_dict()},
        )

    async def _record_post_turn_memory(
        *,
        session_id: str,
        turn_id: str,
        engine_result: EngineTurnResult,
        had_photo: bool,
    ) -> None:
        if engine_result.need_photo or engine_result.end_conversation:
            return
        state.last_turn_at = datetime.now().astimezone()
        with suppress(Exception):
            await asyncio.to_thread(
                state.memory_store.append_event,
                {
                    "turn_id": turn_id,
                    "session_id": session_id,
                    "persona": state.persona_manager.active_persona_id,
                    "engine": engine_result.engine_name or state.settings.active_engine,
                    "model": engine_result.model_name or state.settings.active_model,
                    "transcript": engine_result.transcript,
                    "answer": engine_result.answer,
                    "had_photo": had_photo,
                    "visual_memory_saved": bool(engine_result.visual_memory_saved),
                    "control_action": engine_result.control_action or "",
                    "tool_calls_count": len(engine_result.tool_calls_trace),
                },
            )
        state.sync_runtime_flags()
        if (
            state.settings.memory_enabled
            and state.settings.memory_auto_extract
            and not engine_result.control_action
            and not engine_result.visual_memory_saved
            and engine_result.transcript
            and engine_result.answer
        ):
            state.memory_extractor.schedule_extraction(
                session_id,
                engine_result.transcript,
                engine_result.answer,
            )

    @app.get("/", response_class=HTMLResponse)
    async def index() -> HTMLResponse:
        html_path = STATIC_DIR / "index.html"
        if not html_path.exists():
            return HTMLResponse("<h1>XiaoLink Assistant</h1><p>Dashboard missing.</p>")
        html_text = await asyncio.to_thread(html_path.read_text, encoding="utf-8")
        return HTMLResponse(html_text)

    @app.get("/v1/health")
    async def health(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        client_ip = extract_client_ip(request)
        allowed, retry_after = state.security.check_rate_limit(client_ip, "health", "/v1/health")
        if not allowed:
            raise HTTPException(
                status_code=429,
                detail="Rate limit exceeded or IP temporarily banned",
                headers={"Retry-After": str(retry_after)},
            )

        auth_ok = _is_token_valid(state.settings.gateway_token, authorization)
        if authorization and not auth_ok:
            state.security.record_auth_failure(client_ip, "/v1/health")
        elif authorization and auth_ok:
            state.security.record_auth_success(client_ip)

        if state.settings.public_hardening and is_public_edge_request(request) and not auth_ok:
            return {
                "ok": True,
                "auth_ok": False,
            }

        power_st = state.get_power_status()
        return {
            "ok": True,
            "auth_ok": auth_ok,
            "engine": state.settings.active_engine,
            "model": state.settings.active_model,
            "tts": state.settings.tts_provider,
            "persona": state.persona_manager.active_persona_id,
            "lan_ips": get_lan_ips(),
            "public_hardening": state.settings.public_hardening,
            "power_mode": power_st["mode"],
            "agy_idle_sleep_s": state.settings.agy_idle_sleep_s,
            **state.get_agy_acp_status(),
        }

    @app.post("/v1/power")
    async def power_control(
        body: PowerRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        """Remote wake / sleep / status power control for on-demand `agy acp` standby."""
        _require_bearer(
            state.settings,
            authorization,
            request=request,
            security=state.security,
        )
        client_ip = extract_client_ip(request)
        allowed, retry_after = state.security.check_rate_limit(client_ip, "power", "/v1/power")
        if not allowed:
            raise HTTPException(
                status_code=429,
                detail="Rate limit exceeded on /v1/power",
                headers={"Retry-After": str(retry_after)},
            )

        if body.action == "wake":
            return state.trigger_wake(force=False)
        if body.action == "sleep":
            return await state.trigger_sleep()
        return state.get_power_status()

    async def _finalize_done_response(
        *,
        turn_id: str,
        session_id: str,
        engine_result: EngineTurnResult,
        asr_ms: int,
        llm_ms: int,
        t_step_start: float,
        prior_total_ms: int = 0,
        had_photo: bool = False,
        fast_path_keyword: str = "",
    ) -> dict[str, Any]:
        if engine_result.end_conversation:
            tts_ms = 0
            audio_mime = "audio/mpeg"
            audio_b64 = ""
        else:
            tts_provider_eff = state.get_effective_tts_provider()
            tts_res = await tts_provider_eff.synthesize(engine_result.answer)
            tts_ms = tts_res.latency_ms
            audio_mime = tts_res.mime_type
            audio_b64 = base64.b64encode(tts_res.audio_bytes).decode("ascii")

        step_total_ms = int((time.perf_counter() - t_step_start) * 1000)
        total_ms = prior_total_ms + step_total_ms
        latency_ms = {
            "asr": asr_ms,
            "llm": llm_ms,
            "tts": tts_ms,
            "total": total_ms,
        }
        state.record_history(
            turn_id=turn_id,
            session_id=session_id,
            engine=engine_result.engine_name or state.settings.active_engine,
            model=engine_result.model_name or state.settings.active_model,
            transcript=engine_result.transcript,
            answer=engine_result.answer,
            had_photo=had_photo,
            fast_path_keyword=fast_path_keyword,
            latency_ms=latency_ms,
            persona=state.persona_manager.active_persona_id,
            pending_confirmation_id=engine_result.pending_confirmation_id or "",
            visual_memory_saved=bool(engine_result.visual_memory_saved),
            tool_calls_count=len(engine_result.tool_calls_trace),
        )
        await _record_post_turn_memory(
            session_id=session_id,
            turn_id=turn_id,
            engine_result=engine_result,
            had_photo=had_photo,
        )
        return {
            "status": "done",
            "turn_id": turn_id,
            "transcript": engine_result.transcript,
            "answer": engine_result.answer,
            "engine": engine_result.engine_name or state.settings.active_engine,
            "persona": state.persona_manager.active_persona_id,
            "audio_mime": audio_mime,
            "audio_base64": audio_b64,
            "end_conversation": bool(engine_result.end_conversation),
            "control_action": engine_result.control_action or "",
            "pending_confirmation_id": engine_result.pending_confirmation_id or "",
            "visual_memory_saved": bool(engine_result.visual_memory_saved),
            "tool_calls_count": len(engine_result.tool_calls_trace),
            "latency_ms": latency_ms,
        }

    @app.post("/v1/turn", response_model=None)
    async def turn(
        request: Request,
        audio: UploadFile = File(...),
        session_id: str = Form(...),
        image: UploadFile | None = File(default=None),
        language: str | None = Form(default=None),
        instructions: str | None = Form(default=None),
        stream: str | None = Form(default=None),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any] | StreamingResponse:
        _require_bearer(
            state.settings,
            authorization,
            request=request,
            security=state.security,
        )
        client_ip = extract_client_ip(request)
        allowed, retry_after = state.security.check_rate_limit(client_ip, "turn", "/v1/turn")
        if not allowed:
            raise HTTPException(
                status_code=429,
                detail="Rate limit exceeded on /v1/turn",
                headers={"Retry-After": str(retry_after)},
            )
        state.prune_pending_turns()
        state.touch_activity()
        is_public = is_public_edge_request(request)

        t_start = time.perf_counter()
        audio_bytes = await audio.read()
        if not audio_bytes:
            raise HTTPException(status_code=400, detail="Empty audio upload")

        image_bytes: bytes | None = None
        if image is not None:
            raw_img = await image.read()
            if raw_img:
                image_bytes = raw_img

        turn_id = str(uuid.uuid4())
        saved_image_path: Path | None = None
        if image_bytes is not None:
            saved_image_path = await asyncio.to_thread(state.save_photo, turn_id, image_bytes)

        try:
            engine = state.active_engine()
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

        if _is_stream_requested(stream):
            async def _stream_turn_events() -> AsyncIterator[str]:
                state.in_flight_turns += 1
                state.touch_activity()
                sentence_buf = SentenceBuffer()
                tts_pipe = OrderedStreamingTTS(_DynamicTTSProxy(state), max_concurrency=2)

                def _on_answer_delta(delta: str) -> None:
                    for sent in sentence_buf.push(delta):
                        tts_pipe.submit(sent)

                async def _produce() -> tuple[EngineTurnResult, int, str, VisionIntent, list[str]]:
                    fast_path_kw = ""
                    vision_intent: VisionIntent = "inspect"
                    active_notices: list[str] = []
                    try:
                        if engine.supports_native_audio:
                            asr_ms = 0
                            has_pending_confirm = False
                            if state.settings.pc_agent_enabled:
                                has_pending_confirm = (
                                    await asyncio.to_thread(
                                        state.agent.confirmations.get_pending_for_session,
                                        session_id,
                                    )
                                    is not None
                                )
                            _, sys_prompt, _, _, active_notices = await _build_turn_context(
                                session_id,
                                "",
                                include_tools=False,
                                is_public=is_public,
                                pop_notices=True,
                            )
                            eng_res = await engine.run_audio_turn_stream(
                                session_id,
                                audio_bytes,
                                image_path=saved_image_path,
                                image_bytes=image_bytes,
                                language=language,
                                instructions=instructions,
                                allow_need_photo=(image_bytes is None),
                                system_prompt=sys_prompt,
                                on_text_chunk=None if has_pending_confirm else _on_answer_delta,
                            )

                            confirm_res = await _try_handle_pending_confirmation_voice(
                                session_id, eng_res.transcript, is_public=is_public
                            )
                            if confirm_res is not None:
                                state.requeue_notice_sections(active_notices)
                                active_notices = []
                                if confirm_res.answer:
                                    tts_pipe.submit(confirm_res.answer)
                                return confirm_res, asr_ms, fast_path_kw, vision_intent, []

                            voice_cmd = (
                                resolve_control_action(eng_res.control_action)
                                or detect_voice_model_command(eng_res.transcript)
                            )
                            if voice_cmd is not None:
                                state.requeue_notice_sections(active_notices)
                                active_notices = []
                                await _apply_voice_model_command(voice_cmd)
                                cmd_eng, cmd_model = _voice_cmd_engine_and_model(voice_cmd)
                                eng_res.need_photo = False
                                eng_res.photo_question = ""
                                eng_res.end_conversation = False
                                eng_res.answer = voice_cmd.confirmation_text
                                eng_res.engine_name = cmd_eng
                                eng_res.model_name = cmd_model
                                eng_res.control_action = voice_cmd.action
                                if voice_cmd.confirmation_text:
                                    tts_pipe.submit(voice_cmd.confirmation_text)
                                return eng_res, asr_ms, fast_path_kw, vision_intent, []

                            persona_res = await _try_handle_persona_switch(eng_res.transcript)
                            if persona_res is not None:
                                state.requeue_notice_sections(active_notices)
                                active_notices = []
                                if persona_res.answer:
                                    tts_pipe.submit(persona_res.answer)
                                return persona_res, asr_ms, fast_path_kw, vision_intent, []

                            if eng_res.end_conversation or (
                                not eng_res.need_photo
                                and detect_end_conversation_command(eng_res.transcript)
                            ):
                                state.requeue_notice_sections(active_notices)
                                active_notices = []
                                eng_res.end_conversation = True
                                eng_res.need_photo = False
                                eng_res.photo_question = ""
                                eng_res.answer = ""
                                return eng_res, asr_ms, fast_path_kw, vision_intent, []

                            if eng_res.need_photo and image_bytes is None:
                                vr = detect_visual_intent(eng_res.transcript)
                                vision_intent = _effective_vision_intent(vr.intent)
                                carried = list(active_notices)
                                active_notices = []
                                return eng_res, asr_ms, fast_path_kw, vision_intent, carried

                            for tail_sent in sentence_buf.flush():
                                tts_pipe.submit(tail_sent)
                            if tts_pipe.submitted_count == 0 and eng_res.answer:
                                tts_pipe.submit(eng_res.answer)
                            spoken_notices = list(active_notices)
                            active_notices = []
                            return eng_res, asr_ms, fast_path_kw, vision_intent, spoken_notices

                        asr_res = await state.asr.transcribe(audio_bytes, language=language)
                        asr_ms = asr_res.latency_ms
                        transcript = asr_res.text.strip()

                        if not transcript:
                            fallback_res = EngineTurnResult(
                                transcript="",
                                answer="我没听清楚，请再说一遍。",
                                need_photo=False,
                                engine_name=engine.engine_name,
                                model_name=engine.active_model,
                                llm_latency_ms=0,
                            )
                            tts_pipe.submit(fallback_res.answer)
                            return fallback_res, asr_ms, fast_path_kw, vision_intent, []

                        # 1. Pending high-risk confirmation reply (only when session has pending action)
                        confirm_res = await _try_handle_pending_confirmation_voice(
                            session_id, transcript, is_public=is_public
                        )
                        if confirm_res is not None:
                            tts_pipe.submit(confirm_res.answer)
                            return confirm_res, asr_ms, fast_path_kw, vision_intent, []

                        # 2. Voice model hot-switch or persona switch
                        voice_cmd = detect_voice_model_command(transcript)
                        if voice_cmd is not None:
                            await _apply_voice_model_command(voice_cmd)
                            cmd_eng, cmd_model = _voice_cmd_engine_and_model(voice_cmd)
                            cmd_res = EngineTurnResult(
                                transcript=transcript,
                                answer=voice_cmd.confirmation_text,
                                need_photo=False,
                                engine_name=cmd_eng,
                                model_name=cmd_model,
                                llm_latency_ms=0,
                                control_action=voice_cmd.action,
                            )
                            tts_pipe.submit(cmd_res.answer)
                            return cmd_res, asr_ms, fast_path_kw, vision_intent, []

                        persona_res = await _try_handle_persona_switch(transcript)
                        if persona_res is not None:
                            tts_pipe.submit(persona_res.answer)
                            return persona_res, asr_ms, fast_path_kw, vision_intent, []

                        # 3. End conversation fast path
                        if detect_end_conversation_command(transcript):
                            end_res = EngineTurnResult(
                                transcript=transcript,
                                answer="",
                                need_photo=False,
                                engine_name=engine.engine_name,
                                model_name=engine.active_model,
                                llm_latency_ms=0,
                                end_conversation=True,
                            )
                            return end_res, asr_ms, fast_path_kw, vision_intent, []

                        # 4. Visual intent routing (inspect vs visual_memory gated by memory_enabled)
                        vision_route = detect_visual_intent(transcript)
                        if image_bytes is None and vision_route.need_photo:
                            fast_path_kw = vision_route.matched_keyword
                            vision_intent = _effective_vision_intent(vision_route.intent)
                            vis_res = EngineTurnResult(
                                transcript=transcript,
                                answer="",
                                need_photo=True,
                                photo_question=vision_route.photo_question,
                                engine_name=engine.engine_name,
                                model_name=engine.active_model,
                                llm_latency_ms=0,
                            )
                            return vis_res, asr_ms, fast_path_kw, vision_intent, []

                        # 5. Inline visual-memory capture (only when memory_enabled is True)
                        if (
                            image_bytes is not None
                            and saved_image_path is not None
                            and state.settings.memory_enabled
                            and vision_route.intent == "visual_memory"
                        ):
                            vmem_res = await _handle_visual_memory_capture(
                                session_id=session_id,
                                transcript=transcript,
                                image_path=saved_image_path,
                                image_bytes=image_bytes,
                            )
                            tts_pipe.submit(vmem_res.answer)
                            return vmem_res, asr_ms, vision_route.matched_keyword, "visual_memory", []

                        # 6. Explicit memory remember/forget fast path
                        state.sync_runtime_flags()
                        if state.settings.memory_enabled and image_bytes is None:
                            mem_cmd = await asyncio.to_thread(
                                state.memory_extractor.try_handle_explicit_command,
                                transcript,
                                session_id=session_id,
                                skip_if_visual=True,
                            )
                            if mem_cmd is not None:
                                mem_res = EngineTurnResult(
                                    transcript=transcript,
                                    answer=mem_cmd.spoken_reply,
                                    need_photo=False,
                                    engine_name="memory",
                                    model_name=mem_cmd.action,
                                    llm_latency_ms=0,
                                    control_action=f"memory_{mem_cmd.action}",
                                )
                                tts_pipe.submit(mem_res.answer)
                                return mem_res, asr_ms, fast_path_kw, vision_intent, []

                        # 7. Build full persona + memory + reminders/jobs context & tools
                        _, sys_prompt, tools, tool_executor, active_notices = await _build_turn_context(
                            session_id,
                            transcript,
                            include_tools=True,
                            is_public=is_public,
                            pop_notices=True,
                        )

                        # 8. Inline image on text-only engine -> route through VisionFallbackCoordinator
                        if (
                            image_bytes is not None
                            and saved_image_path is not None
                            and not engine.supports_vision
                        ):
                            eng_res = await state.vision_fallback.run_photo_turn_stream(
                                engine,
                                session_id,
                                transcript,
                                transcript,
                                image_path=saved_image_path,
                                image_bytes=image_bytes,
                                language=language,
                                instructions=instructions,
                                system_prompt=sys_prompt,
                                tools=tools,
                                tool_executor=tool_executor,
                                on_text_chunk=_on_answer_delta,
                            )
                        else:
                            eng_res = await engine.run_text_turn_stream(
                                session_id,
                                transcript,
                                image_path=saved_image_path,
                                image_bytes=image_bytes,
                                language=language,
                                instructions=instructions,
                                allow_need_photo=(image_bytes is None),
                                system_prompt=sys_prompt,
                                tools=tools,
                                tool_executor=tool_executor,
                                on_text_chunk=_on_answer_delta,
                            )

                        if eng_res.need_photo and image_bytes is None:
                            carried = list(active_notices)
                            active_notices = []
                            return eng_res, asr_ms, fast_path_kw, vision_intent, carried
                        if eng_res.end_conversation:
                            state.requeue_notice_sections(active_notices)
                            active_notices = []
                            eng_res.answer = ""
                            return eng_res, asr_ms, fast_path_kw, vision_intent, []

                        for tail_sent in sentence_buf.flush():
                            tts_pipe.submit(tail_sent)
                        if tts_pipe.submitted_count == 0 and eng_res.answer:
                            tts_pipe.submit(eng_res.answer)
                        spoken_notices = list(active_notices)
                        active_notices = []
                        return eng_res, asr_ms, fast_path_kw, vision_intent, spoken_notices
                    except BaseException:
                        state.requeue_notice_sections(active_notices)
                        active_notices = []
                        raise
                    finally:
                        tts_pipe.finish()

                tts_prewarm_task = asyncio.create_task(state._safe_prewarm_tts())
                producer_task = asyncio.create_task(_produce())
                tts_total_ms = 0
                first_audio_ms = 0
                try:
                    try:
                        async for seq, sent_text, tts_res in tts_pipe:
                            tts_total_ms += tts_res.latency_ms
                            if first_audio_ms == 0:
                                first_audio_ms = int((time.perf_counter() - t_start) * 1000)
                            yield _ndjson_line(
                                {
                                    "event": "audio_chunk",
                                    "turn_id": turn_id,
                                    "seq": seq,
                                    "text": sent_text,
                                    "audio_mime": tts_res.mime_type,
                                    "audio_base64": base64.b64encode(tts_res.audio_bytes).decode("ascii"),
                                }
                            )
                    except Exception as exc:
                        if not producer_task.done():
                            producer_task.cancel()
                        with suppress(asyncio.CancelledError, Exception):
                            _, _, _, _, prod_notices = await producer_task
                            state.requeue_notice_sections(prod_notices)
                        yield _ndjson_line({"event": "error", "detail": f"TTS error: {exc}"})
                        return

                    try:
                        eng_res, asr_ms, fast_path_kw, vision_intent, carried_notices = await producer_task
                    except Exception as exc:
                        yield _ndjson_line({"event": "error", "detail": f"Engine error: {exc}"})
                        return

                    if eng_res.need_photo and image_bytes is None:
                        total_ms = int((time.perf_counter() - t_start) * 1000)
                        photo_question = eng_res.photo_question or eng_res.transcript
                        state.pending_turns[turn_id] = PendingTurn(
                            turn_id=turn_id,
                            session_id=session_id,
                            transcript=eng_res.transcript,
                            photo_question=photo_question,
                            engine_name=eng_res.engine_name or engine.engine_name,
                            language=language,
                            instructions=instructions,
                            asr_ms=asr_ms,
                            turn1_llm_ms=eng_res.llm_latency_ms,
                            turn1_total_ms=total_ms,
                            created_at=time.monotonic(),
                            fast_path_keyword=fast_path_kw,
                            vision_intent=vision_intent,
                            carried_notice_sections=carried_notices,
                        )
                        yield _ndjson_line(
                            {
                                "event": "need_photo",
                                "turn_id": turn_id,
                                "transcript": eng_res.transcript,
                                "photo_question": photo_question,
                                "vision_intent": vision_intent,
                                "engine": eng_res.engine_name or engine.engine_name,
                                "latency_ms": {
                                    "asr": asr_ms,
                                    "llm": eng_res.llm_latency_ms,
                                    "tts": 0,
                                    "total": total_ms,
                                },
                            }
                        )
                        return

                    total_ms = int((time.perf_counter() - t_start) * 1000)
                    latency_ms = {
                        "asr": asr_ms,
                        "llm": eng_res.llm_latency_ms,
                        "tts": tts_total_ms,
                        "first_audio": first_audio_ms,
                        "total": total_ms,
                    }
                    state.record_history(
                        turn_id=turn_id,
                        session_id=session_id,
                        engine=eng_res.engine_name or state.settings.active_engine,
                        model=eng_res.model_name or state.settings.active_model,
                        transcript=eng_res.transcript,
                        answer=eng_res.answer,
                        had_photo=(image_bytes is not None),
                        fast_path_keyword=fast_path_kw,
                        latency_ms=latency_ms,
                        persona=state.persona_manager.active_persona_id,
                        pending_confirmation_id=eng_res.pending_confirmation_id or "",
                        visual_memory_saved=bool(eng_res.visual_memory_saved),
                        tool_calls_count=len(eng_res.tool_calls_trace),
                    )
                    await _record_post_turn_memory(
                        session_id=session_id,
                        turn_id=turn_id,
                        engine_result=eng_res,
                        had_photo=(image_bytes is not None),
                    )
                    yield _ndjson_line(
                        {
                            "event": "done",
                            "turn_id": turn_id,
                            "transcript": eng_res.transcript,
                            "answer": eng_res.answer,
                            "engine": eng_res.engine_name or state.settings.active_engine,
                            "persona": state.persona_manager.active_persona_id,
                            "end_conversation": bool(eng_res.end_conversation),
                            "control_action": eng_res.control_action or "",
                            "pending_confirmation_id": eng_res.pending_confirmation_id or "",
                            "visual_memory_saved": bool(eng_res.visual_memory_saved),
                            "tool_calls_count": len(eng_res.tool_calls_trace),
                            "latency_ms": latency_ms,
                        }
                    )
                finally:
                    await _cancel_background_task(tts_prewarm_task)
                    if not producer_task.done():
                        producer_task.cancel()
                        with suppress(asyncio.CancelledError, Exception):
                            await producer_task
                    await tts_pipe.cancel()
                    state.in_flight_turns = max(0, state.in_flight_turns - 1)
                    state.touch_activity()

            return StreamingResponse(
                _stream_turn_events(),
                media_type="application/x-ndjson; charset=utf-8",
                headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
            )

        fast_path_keyword = ""
        vision_intent: VisionIntent = "inspect"
        active_notices: list[str] = []
        state.in_flight_turns += 1
        tts_prewarm_task = asyncio.create_task(state._safe_prewarm_tts())
        try:
            try:
                if engine.supports_native_audio:
                    asr_ms = 0
                    _, sys_prompt, _, _, active_notices = await _build_turn_context(
                        session_id,
                        "",
                        include_tools=False,
                        is_public=is_public,
                        pop_notices=True,
                    )
                    eng_res = await engine.run_audio_turn(
                        session_id,
                        audio_bytes,
                        image_path=saved_image_path,
                        image_bytes=image_bytes,
                        language=language,
                        instructions=instructions,
                        allow_need_photo=(image_bytes is None),
                        system_prompt=sys_prompt,
                    )
                    confirm_res = await _try_handle_pending_confirmation_voice(
                        session_id, eng_res.transcript, is_public=is_public
                    )
                    if confirm_res is not None:
                        state.requeue_notice_sections(active_notices)
                        active_notices = []
                        eng_res = confirm_res
                    else:
                        voice_cmd = (
                            resolve_control_action(eng_res.control_action)
                            or detect_voice_model_command(eng_res.transcript)
                        )
                        if voice_cmd is not None:
                            state.requeue_notice_sections(active_notices)
                            active_notices = []
                            await _apply_voice_model_command(voice_cmd)
                            cmd_eng, cmd_model = _voice_cmd_engine_and_model(voice_cmd)
                            eng_res.need_photo = False
                            eng_res.photo_question = ""
                            eng_res.end_conversation = False
                            eng_res.answer = voice_cmd.confirmation_text
                            eng_res.engine_name = cmd_eng
                            eng_res.model_name = cmd_model
                            eng_res.control_action = voice_cmd.action
                        else:
                            persona_res = await _try_handle_persona_switch(eng_res.transcript)
                            if persona_res is not None:
                                state.requeue_notice_sections(active_notices)
                                active_notices = []
                                eng_res = persona_res
                            elif eng_res.end_conversation or (
                                not eng_res.need_photo
                                and detect_end_conversation_command(eng_res.transcript)
                            ):
                                state.requeue_notice_sections(active_notices)
                                active_notices = []
                                eng_res.end_conversation = True
                                eng_res.need_photo = False
                                eng_res.photo_question = ""
                                eng_res.answer = ""
                            elif eng_res.need_photo and image_bytes is None:
                                vr = detect_visual_intent(eng_res.transcript)
                                vision_intent = _effective_vision_intent(vr.intent)
                else:
                    asr_res = await state.asr.transcribe(audio_bytes, language=language)
                    asr_ms = asr_res.latency_ms
                    transcript = asr_res.text.strip()

                    if not transcript:
                        fallback_res = EngineTurnResult(
                            transcript="",
                            answer="我没听清楚，请再说一遍。",
                            need_photo=False,
                            engine_name=engine.engine_name,
                            model_name=engine.active_model,
                            llm_latency_ms=0,
                        )
                        return await _finalize_done_response(
                            turn_id=turn_id,
                            session_id=session_id,
                            engine_result=fallback_res,
                            asr_ms=asr_ms,
                            llm_ms=0,
                            t_step_start=t_start,
                            had_photo=(image_bytes is not None),
                        )

                    # 1. Pending high-risk confirmation reply
                    confirm_res = await _try_handle_pending_confirmation_voice(
                        session_id, transcript, is_public=is_public
                    )
                    if confirm_res is not None:
                        return await _finalize_done_response(
                            turn_id=turn_id,
                            session_id=session_id,
                            engine_result=confirm_res,
                            asr_ms=asr_ms,
                            llm_ms=0,
                            t_step_start=t_start,
                            had_photo=(image_bytes is not None),
                        )

                    # 2. Voice model command & persona switch
                    voice_cmd = detect_voice_model_command(transcript)
                    if voice_cmd is not None:
                        await _apply_voice_model_command(voice_cmd)
                        cmd_eng, cmd_model = _voice_cmd_engine_and_model(voice_cmd)
                        cmd_res = EngineTurnResult(
                            transcript=transcript,
                            answer=voice_cmd.confirmation_text,
                            need_photo=False,
                            engine_name=cmd_eng,
                            model_name=cmd_model,
                            llm_latency_ms=0,
                            control_action=voice_cmd.action,
                        )
                        return await _finalize_done_response(
                            turn_id=turn_id,
                            session_id=session_id,
                            engine_result=cmd_res,
                            asr_ms=asr_ms,
                            llm_ms=0,
                            t_step_start=t_start,
                            had_photo=(image_bytes is not None),
                        )

                    persona_res = await _try_handle_persona_switch(transcript)
                    if persona_res is not None:
                        return await _finalize_done_response(
                            turn_id=turn_id,
                            session_id=session_id,
                            engine_result=persona_res,
                            asr_ms=asr_ms,
                            llm_ms=0,
                            t_step_start=t_start,
                            had_photo=(image_bytes is not None),
                        )

                    # 3. End conversation fast path
                    if detect_end_conversation_command(transcript):
                        end_res = EngineTurnResult(
                            transcript=transcript,
                            answer="",
                            need_photo=False,
                            engine_name=engine.engine_name,
                            model_name=engine.active_model,
                            llm_latency_ms=0,
                            end_conversation=True,
                        )
                        return await _finalize_done_response(
                            turn_id=turn_id,
                            session_id=session_id,
                            engine_result=end_res,
                            asr_ms=asr_ms,
                            llm_ms=0,
                            t_step_start=t_start,
                            had_photo=(image_bytes is not None),
                        )

                    # 4. Visual intent fast-path (inspect vs visual_memory gated by memory_enabled)
                    vision_route = detect_visual_intent(transcript)
                    if image_bytes is None and vision_route.need_photo:
                        fast_path_keyword = vision_route.matched_keyword
                        vision_intent = _effective_vision_intent(vision_route.intent)
                        total_ms = int((time.perf_counter() - t_start) * 1000)
                        state.pending_turns[turn_id] = PendingTurn(
                            turn_id=turn_id,
                            session_id=session_id,
                            transcript=transcript,
                            photo_question=vision_route.photo_question,
                            engine_name=engine.engine_name,
                            language=language,
                            instructions=instructions,
                            asr_ms=asr_ms,
                            turn1_llm_ms=0,
                            turn1_total_ms=total_ms,
                            created_at=time.monotonic(),
                            fast_path_keyword=fast_path_keyword,
                            vision_intent=vision_intent,
                        )
                        return {
                            "status": "need_photo",
                            "turn_id": turn_id,
                            "transcript": transcript,
                            "photo_question": vision_route.photo_question,
                            "vision_intent": vision_intent,
                            "engine": engine.engine_name,
                            "latency_ms": {
                                "asr": asr_ms,
                                "llm": 0,
                                "tts": 0,
                                "total": total_ms,
                            },
                        }

                    # 5. Inline visual-memory capture (only when memory_enabled is True)
                    if (
                        image_bytes is not None
                        and saved_image_path is not None
                        and state.settings.memory_enabled
                        and vision_route.intent == "visual_memory"
                    ):
                        vmem_res = await _handle_visual_memory_capture(
                            session_id=session_id,
                            transcript=transcript,
                            image_path=saved_image_path,
                            image_bytes=image_bytes,
                        )
                        return await _finalize_done_response(
                            turn_id=turn_id,
                            session_id=session_id,
                            engine_result=vmem_res,
                            asr_ms=asr_ms,
                            llm_ms=vmem_res.llm_latency_ms,
                            t_step_start=t_start,
                            had_photo=True,
                            fast_path_keyword=vision_route.matched_keyword,
                        )

                    # 6. Explicit memory remember/forget fast path
                    state.sync_runtime_flags()
                    if state.settings.memory_enabled and image_bytes is None:
                        mem_cmd = await asyncio.to_thread(
                            state.memory_extractor.try_handle_explicit_command,
                            transcript,
                            session_id=session_id,
                            skip_if_visual=True,
                        )
                        if mem_cmd is not None:
                            mem_res = EngineTurnResult(
                                transcript=transcript,
                                answer=mem_cmd.spoken_reply,
                                need_photo=False,
                                engine_name="memory",
                                model_name=mem_cmd.action,
                                llm_latency_ms=0,
                                control_action=f"memory_{mem_cmd.action}",
                            )
                            return await _finalize_done_response(
                                turn_id=turn_id,
                                session_id=session_id,
                                engine_result=mem_res,
                                asr_ms=asr_ms,
                                llm_ms=0,
                                t_step_start=t_start,
                                had_photo=False,
                            )

                    # 7. Build context + tools
                    _, sys_prompt, tools, tool_executor, active_notices = await _build_turn_context(
                        session_id,
                        transcript,
                        include_tools=True,
                        is_public=is_public,
                        pop_notices=True,
                    )

                    # 8. Run engine (with vision fallback if inline image on text-only engine)
                    if (
                        image_bytes is not None
                        and saved_image_path is not None
                        and not engine.supports_vision
                    ):
                        eng_res = await state.vision_fallback.run_photo_turn(
                            engine,
                            session_id,
                            transcript,
                            transcript,
                            image_path=saved_image_path,
                            image_bytes=image_bytes,
                            language=language,
                            instructions=instructions,
                            system_prompt=sys_prompt,
                            tools=tools,
                            tool_executor=tool_executor,
                        )
                    else:
                        eng_res = await engine.run_text_turn(
                            session_id,
                            transcript,
                            image_path=saved_image_path,
                            image_bytes=image_bytes,
                            language=language,
                            instructions=instructions,
                            allow_need_photo=(image_bytes is None),
                            system_prompt=sys_prompt,
                            tools=tools,
                            tool_executor=tool_executor,
                        )
            except ValueError as exc:
                state.requeue_notice_sections(active_notices)
                active_notices = []
                raise HTTPException(status_code=400, detail=str(exc)) from exc
            except TimeoutError as exc:
                state.requeue_notice_sections(active_notices)
                active_notices = []
                raise HTTPException(status_code=504, detail=str(exc)) from exc
            except Exception as exc:
                state.requeue_notice_sections(active_notices)
                active_notices = []
                raise HTTPException(status_code=502, detail=f"Engine error: {exc}") from exc

            if eng_res.need_photo and image_bytes is None:
                total_ms = int((time.perf_counter() - t_start) * 1000)
                photo_question = eng_res.photo_question or eng_res.transcript
                carried = list(active_notices)
                active_notices = []
                state.pending_turns[turn_id] = PendingTurn(
                    turn_id=turn_id,
                    session_id=session_id,
                    transcript=eng_res.transcript,
                    photo_question=photo_question,
                    engine_name=eng_res.engine_name or engine.engine_name,
                    language=language,
                    instructions=instructions,
                    asr_ms=asr_ms,
                    turn1_llm_ms=eng_res.llm_latency_ms,
                    turn1_total_ms=total_ms,
                    created_at=time.monotonic(),
                    fast_path_keyword="",
                    vision_intent=vision_intent,
                    carried_notice_sections=carried,
                )
                return {
                    "status": "need_photo",
                    "turn_id": turn_id,
                    "transcript": eng_res.transcript,
                    "photo_question": photo_question,
                    "vision_intent": vision_intent,
                    "engine": eng_res.engine_name or engine.engine_name,
                    "latency_ms": {
                        "asr": asr_ms,
                        "llm": eng_res.llm_latency_ms,
                        "tts": 0,
                        "total": total_ms,
                    },
                }

            if eng_res.end_conversation:
                state.requeue_notice_sections(active_notices)
                active_notices = []

            try:
                return await _finalize_done_response(
                    turn_id=turn_id,
                    session_id=session_id,
                    engine_result=eng_res,
                    asr_ms=asr_ms,
                    llm_ms=eng_res.llm_latency_ms,
                    t_step_start=t_start,
                    had_photo=(image_bytes is not None),
                    fast_path_keyword=fast_path_keyword,
                )
            except Exception as exc:
                state.requeue_notice_sections(active_notices)
                active_notices = []
                raise HTTPException(status_code=502, detail=f"TTS error: {exc}") from exc
        finally:
            await _cancel_background_task(tts_prewarm_task)
            state.in_flight_turns = max(0, state.in_flight_turns - 1)
            state.touch_activity()

    @app.post("/v1/turn/{turn_id}/photo", response_model=None)
    async def turn_photo(
        request: Request,
        turn_id: str,
        image: UploadFile = File(...),
        stream: str | None = Form(default=None),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any] | StreamingResponse:
        _require_bearer(
            state.settings,
            authorization,
            request=request,
            security=state.security,
        )
        client_ip = extract_client_ip(request)
        allowed, retry_after = state.security.check_rate_limit(
            client_ip, "turn", f"/v1/turn/{turn_id}/photo"
        )
        if not allowed:
            raise HTTPException(
                status_code=429,
                detail="Rate limit exceeded on /v1/turn/{turn_id}/photo",
                headers={"Retry-After": str(retry_after)},
            )
        state.prune_pending_turns()
        state.touch_activity()
        is_public = is_public_edge_request(request)

        pending = state.pending_turns.get(turn_id)
        if pending is None:
            raise HTTPException(status_code=404, detail="Pending turn not found or expired")

        t_start = time.perf_counter()
        image_bytes = await image.read()
        if not image_bytes:
            raise HTTPException(status_code=400, detail="Empty image upload")

        saved_image_path = await asyncio.to_thread(state.save_photo, turn_id, image_bytes)
        engine = state.get_engine(pending.engine_name)

        if _is_stream_requested(stream):
            async def _stream_photo_events() -> AsyncIterator[str]:
                state.in_flight_turns += 1
                state.touch_activity()
                sentence_buf = SentenceBuffer()
                tts_pipe = OrderedStreamingTTS(_DynamicTTSProxy(state), max_concurrency=2)

                def _on_answer_delta(delta: str) -> None:
                    for sent in sentence_buf.push(delta):
                        tts_pipe.submit(sent)

                async def _produce() -> tuple[EngineTurnResult, list[str]]:
                    active_notices: list[str] = list(pending.carried_notice_sections)
                    try:
                        if pending.vision_intent == "visual_memory" and state.settings.memory_enabled:
                            state.requeue_notice_sections(active_notices)
                            active_notices = []
                            eng_res = await _handle_visual_memory_capture(
                                session_id=pending.session_id,
                                transcript=pending.transcript,
                                image_path=saved_image_path,
                                image_bytes=image_bytes,
                            )
                            if eng_res.answer:
                                tts_pipe.submit(eng_res.answer)
                            return eng_res, []

                        _, sys_prompt, tools, tool_executor, active_notices = await _build_turn_context(
                            pending.session_id,
                            pending.transcript,
                            include_tools=True,
                            is_public=is_public,
                            pop_notices=True,
                            carried_notice_sections=pending.carried_notice_sections,
                        )
                        eng_res = await state.vision_fallback.run_photo_turn_stream(
                            engine,
                            pending.session_id,
                            pending.transcript,
                            pending.photo_question,
                            image_path=saved_image_path,
                            image_bytes=image_bytes,
                            language=pending.language,
                            instructions=pending.instructions,
                            system_prompt=sys_prompt,
                            tools=tools,
                            tool_executor=tool_executor,
                            on_text_chunk=_on_answer_delta,
                        )
                        for tail_sent in sentence_buf.flush():
                            tts_pipe.submit(tail_sent)
                        if tts_pipe.submitted_count == 0 and eng_res.answer:
                            tts_pipe.submit(eng_res.answer)
                        spoken_notices = list(active_notices)
                        active_notices = []
                        return eng_res, spoken_notices
                    except BaseException:
                        state.requeue_notice_sections(active_notices)
                        active_notices = []
                        raise
                    finally:
                        tts_pipe.finish()

                tts_prewarm_task = asyncio.create_task(state._safe_prewarm_tts())
                producer_task = asyncio.create_task(_produce())
                tts_total_ms = 0
                first_audio_ms = 0
                try:
                    try:
                        async for seq, sent_text, tts_res in tts_pipe:
                            tts_total_ms += tts_res.latency_ms
                            if first_audio_ms == 0:
                                first_audio_ms = int((time.perf_counter() - t_start) * 1000)
                            yield _ndjson_line(
                                {
                                    "event": "audio_chunk",
                                    "turn_id": turn_id,
                                    "seq": seq,
                                    "text": sent_text,
                                    "audio_mime": tts_res.mime_type,
                                    "audio_base64": base64.b64encode(tts_res.audio_bytes).decode("ascii"),
                                }
                            )
                    except Exception as exc:
                        if not producer_task.done():
                            producer_task.cancel()
                        with suppress(asyncio.CancelledError, Exception):
                            _, prod_notices = await producer_task
                            state.requeue_notice_sections(prod_notices)
                        yield _ndjson_line({"event": "error", "detail": f"TTS error: {exc}"})
                        return

                    try:
                        eng_res, _ = await producer_task
                    except Exception as exc:
                        yield _ndjson_line({"event": "error", "detail": f"Engine photo error: {exc}"})
                        return

                    state.pending_turns.pop(turn_id, None)
                    step_total_ms = int((time.perf_counter() - t_start) * 1000)
                    total_ms = pending.turn1_total_ms + step_total_ms
                    llm_ms = pending.turn1_llm_ms + eng_res.llm_latency_ms
                    latency_ms = {
                        "asr": pending.asr_ms,
                        "llm": llm_ms,
                        "tts": tts_total_ms,
                        "first_audio": first_audio_ms,
                        "total": total_ms,
                    }
                    state.record_history(
                        turn_id=turn_id,
                        session_id=pending.session_id,
                        engine=eng_res.engine_name or state.settings.active_engine,
                        model=eng_res.model_name or state.settings.active_model,
                        transcript=eng_res.transcript,
                        answer=eng_res.answer,
                        had_photo=True,
                        fast_path_keyword=pending.fast_path_keyword,
                        latency_ms=latency_ms,
                        persona=state.persona_manager.active_persona_id,
                        pending_confirmation_id=eng_res.pending_confirmation_id or "",
                        visual_memory_saved=bool(eng_res.visual_memory_saved),
                        tool_calls_count=len(eng_res.tool_calls_trace),
                    )
                    await _record_post_turn_memory(
                        session_id=pending.session_id,
                        turn_id=turn_id,
                        engine_result=eng_res,
                        had_photo=True,
                    )
                    yield _ndjson_line(
                        {
                            "event": "done",
                            "turn_id": turn_id,
                            "transcript": eng_res.transcript,
                            "answer": eng_res.answer,
                            "engine": eng_res.engine_name or state.settings.active_engine,
                            "persona": state.persona_manager.active_persona_id,
                            "end_conversation": bool(eng_res.end_conversation),
                            "control_action": eng_res.control_action or "",
                            "pending_confirmation_id": eng_res.pending_confirmation_id or "",
                            "visual_memory_saved": bool(eng_res.visual_memory_saved),
                            "tool_calls_count": len(eng_res.tool_calls_trace),
                            "latency_ms": latency_ms,
                        }
                    )
                finally:
                    await _cancel_background_task(tts_prewarm_task)
                    if not producer_task.done():
                        producer_task.cancel()
                        with suppress(asyncio.CancelledError, Exception):
                            await producer_task
                    await tts_pipe.cancel()
                    state.in_flight_turns = max(0, state.in_flight_turns - 1)
                    state.touch_activity()

            return StreamingResponse(
                _stream_photo_events(),
                media_type="application/x-ndjson; charset=utf-8",
                headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
            )

        state.in_flight_turns += 1
        tts_prewarm_task = asyncio.create_task(state._safe_prewarm_tts())
        active_notices: list[str] = list(pending.carried_notice_sections)
        try:
            try:
                if pending.vision_intent == "visual_memory" and state.settings.memory_enabled:
                    state.requeue_notice_sections(active_notices)
                    active_notices = []
                    eng_res = await _handle_visual_memory_capture(
                        session_id=pending.session_id,
                        transcript=pending.transcript,
                        image_path=saved_image_path,
                        image_bytes=image_bytes,
                    )
                else:
                    _, sys_prompt, tools, tool_executor, active_notices = await _build_turn_context(
                        pending.session_id,
                        pending.transcript,
                        include_tools=True,
                        is_public=is_public,
                        pop_notices=True,
                        carried_notice_sections=pending.carried_notice_sections,
                    )
                    eng_res = await state.vision_fallback.run_photo_turn(
                        engine,
                        pending.session_id,
                        pending.transcript,
                        pending.photo_question,
                        image_path=saved_image_path,
                        image_bytes=image_bytes,
                        language=pending.language,
                        instructions=pending.instructions,
                        system_prompt=sys_prompt,
                        tools=tools,
                        tool_executor=tool_executor,
                    )
            except ValueError as exc:
                state.requeue_notice_sections(active_notices)
                active_notices = []
                raise HTTPException(status_code=400, detail=str(exc)) from exc
            except TimeoutError as exc:
                state.requeue_notice_sections(active_notices)
                active_notices = []
                raise HTTPException(status_code=504, detail=str(exc)) from exc
            except Exception as exc:
                state.requeue_notice_sections(active_notices)
                active_notices = []
                raise HTTPException(status_code=502, detail=f"Engine photo error: {exc}") from exc

            state.pending_turns.pop(turn_id, None)

            try:
                return await _finalize_done_response(
                    turn_id=turn_id,
                    session_id=pending.session_id,
                    engine_result=eng_res,
                    asr_ms=pending.asr_ms,
                    llm_ms=pending.turn1_llm_ms + eng_res.llm_latency_ms,
                    t_step_start=t_start,
                    prior_total_ms=pending.turn1_total_ms,
                    had_photo=True,
                    fast_path_keyword=pending.fast_path_keyword,
                )
            except Exception as exc:
                state.requeue_notice_sections(active_notices)
                active_notices = []
                raise HTTPException(status_code=502, detail=f"TTS error: {exc}") from exc
        finally:
            await _cancel_background_task(tts_prewarm_task)
            state.in_flight_turns = max(0, state.in_flight_turns - 1)
            state.touch_activity()

    # ------------------------------------------------------------------
    # Engine, TTS & Global Config Endpoints (Localhost / Bearer Only)
    # ------------------------------------------------------------------

    @app.post("/v1/config/engine")
    async def update_engine_config(
        body: EngineConfigUpdate,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)

        tts_changed = False
        prev_transport = state.settings.agy_transport
        agy_model_requested = False

        if body.active_engine is not None:
            state.settings.active_engine = body.active_engine
        if body.agy_transport is not None:
            state.settings.agy_transport = body.agy_transport
        if body.agy_native_audio is not None:
            state.settings.agy_native_audio = body.agy_native_audio
        if body.agy_prewarm_on_startup is not None:
            state.settings.agy_prewarm_on_startup = body.agy_prewarm_on_startup
        if body.agy_on_demand_standby is not None:
            state.settings.agy_on_demand_standby = body.agy_on_demand_standby
        if body.agy_idle_sleep_s is not None and body.agy_idle_sleep_s >= 0:
            state.settings.agy_idle_sleep_s = body.agy_idle_sleep_s
        if body.agy_model is not None and body.agy_model.strip():
            state.settings.agy_model = body.agy_model.strip()
            agy_model_requested = True
        if body.agy_effort is not None:
            state.settings.agy_effort = body.agy_effort
        if body.openai_base_url is not None and body.openai_base_url.strip():
            state.settings.openai_base_url = body.openai_base_url.strip()
        if body.openai_api_key is not None:
            state.settings.openai_api_key = body.openai_api_key.strip()
        if body.openai_model is not None and body.openai_model.strip():
            state.settings.openai_model = body.openai_model.strip()
        if body.openai_supports_vision is not None:
            state.settings.openai_supports_vision = bool(body.openai_supports_vision)
        if body.openai_proxy is not None:
            state.settings.openai_proxy = body.openai_proxy.strip()
        if body.openai_timeout_s is not None and body.openai_timeout_s > 0:
            state.settings.openai_timeout_s = int(body.openai_timeout_s)
        if body.openai_presets_json is not None:
            state.settings.openai_presets_json = body.openai_presets_json.strip()
        if body.vision_fallback_engine is not None:
            state.settings.vision_fallback_engine = body.vision_fallback_engine
        if body.vision_fallback_mode is not None:
            state.settings.vision_fallback_mode = body.vision_fallback_mode
        if body.vision_openai_base_url is not None:
            state.settings.vision_openai_base_url = body.vision_openai_base_url.strip()
        if body.vision_openai_api_key is not None:
            state.settings.vision_openai_api_key = body.vision_openai_api_key.strip()
        if body.vision_openai_model is not None:
            state.settings.vision_openai_model = body.vision_openai_model.strip()
        if body.tts_provider is not None:
            state.settings.tts_provider = body.tts_provider
            tts_changed = True
        if body.sherpa_tts_dir is not None and body.sherpa_tts_dir.strip():
            state.settings.sherpa_tts_dir = body.sherpa_tts_dir.strip()
            tts_changed = True
        if body.edge_tts_voice is not None and body.edge_tts_voice.strip():
            state.settings.edge_tts_voice = body.edge_tts_voice.strip()
            tts_changed = True
        if body.edge_tts_rate is not None and body.edge_tts_rate.strip():
            state.settings.edge_tts_rate = body.edge_tts_rate.strip()
            tts_changed = True
        if body.edge_tts_proxy is not None:
            state.settings.edge_tts_proxy = body.edge_tts_proxy.strip()
            tts_changed = True
        if body.azure_speech_key is not None:
            state.settings.azure_speech_key = body.azure_speech_key.strip()
            tts_changed = True
        if body.azure_speech_region is not None and body.azure_speech_region.strip():
            try:
                state.settings.azure_speech_region = normalize_azure_region(body.azure_speech_region)
            except ValueError as exc:
                raise HTTPException(status_code=400, detail=str(exc)) from exc
            tts_changed = True
        if body.azure_tts_voice is not None and body.azure_tts_voice.strip():
            state.settings.azure_tts_voice = body.azure_tts_voice.strip()
            tts_changed = True
        if body.azure_tts_rate is not None and body.azure_tts_rate.strip():
            state.settings.azure_tts_rate = body.azure_tts_rate.strip()
            tts_changed = True
        if body.azure_tts_format is not None and body.azure_tts_format.strip():
            state.settings.azure_tts_format = body.azure_tts_format.strip()
            tts_changed = True
        if body.azure_tts_proxy is not None:
            state.settings.azure_tts_proxy = body.azure_tts_proxy.strip()
            tts_changed = True
        if body.mimo_api_key is not None:
            state.settings.mimo_api_key = body.mimo_api_key.strip()
            tts_changed = True
        if body.mimo_model is not None and body.mimo_model.strip():
            state.settings.mimo_model = body.mimo_model.strip()
            tts_changed = True
        if body.mimo_voice is not None and body.mimo_voice.strip():
            state.settings.mimo_voice = body.mimo_voice.strip()
            tts_changed = True
        if body.mimo_voice_design_prompt is not None:
            state.settings.mimo_voice_design_prompt = body.mimo_voice_design_prompt.strip()
            tts_changed = True
        if body.mimo_style_instructions is not None:
            state.settings.mimo_style_instructions = body.mimo_style_instructions.strip()
            tts_changed = True
        if body.breezeblue_api_key is not None:
            state.settings.breezeblue_api_key = body.breezeblue_api_key.strip()
            tts_changed = True
        if body.breezeblue_voice_id is not None and body.breezeblue_voice_id.strip():
            state.settings.breezeblue_voice_id = body.breezeblue_voice_id.strip()
            tts_changed = True
        if body.breezeblue_model_id is not None and body.breezeblue_model_id.strip():
            state.settings.breezeblue_model_id = body.breezeblue_model_id.strip()
            tts_changed = True
        if body.breezeblue_language is not None and body.breezeblue_language.strip():
            state.settings.breezeblue_language = body.breezeblue_language.strip()
            tts_changed = True
        if body.breezeblue_instructions is not None:
            state.settings.breezeblue_instructions = body.breezeblue_instructions.strip()
            tts_changed = True
        if body.breezeblue_proxy is not None:
            state.settings.breezeblue_proxy = body.breezeblue_proxy.strip()
            tts_changed = True
        if body.custom_tts_url is not None:
            state.settings.custom_tts_url = body.custom_tts_url.strip()
            tts_changed = True
        if body.custom_tts_format is not None:
            state.settings.custom_tts_format = body.custom_tts_format
            tts_changed = True
        if body.custom_tts_api_key is not None:
            state.settings.custom_tts_api_key = body.custom_tts_api_key.strip()
            tts_changed = True
        if body.custom_tts_model is not None and body.custom_tts_model.strip():
            state.settings.custom_tts_model = body.custom_tts_model.strip()
            tts_changed = True
        if body.custom_tts_voice is not None and body.custom_tts_voice.strip():
            state.settings.custom_tts_voice = body.custom_tts_voice.strip()
            tts_changed = True
        if body.custom_tts_ref_audio is not None:
            state.settings.custom_tts_ref_audio = body.custom_tts_ref_audio.strip()
            tts_changed = True
        if body.custom_tts_extra_json is not None:
            state.settings.custom_tts_extra_json = body.custom_tts_extra_json.strip()
            tts_changed = True
        if body.tts_cache_enabled is not None:
            state.settings.tts_cache_enabled = bool(body.tts_cache_enabled)
            tts_changed = True
        if body.active_persona_id is not None and body.active_persona_id.strip():
            try:
                activated = await asyncio.to_thread(
                    state.persona_manager.activate, body.active_persona_id.strip()
                )
                state.settings.active_persona_id = activated.id
            except KeyError as exc:
                raise HTTPException(status_code=404, detail=str(exc)) from exc
            except ValueError as exc:
                raise HTTPException(status_code=400, detail=str(exc)) from exc
        if body.memory_enabled is not None:
            state.settings.memory_enabled = bool(body.memory_enabled)
        if body.memory_auto_extract is not None:
            state.settings.memory_auto_extract = bool(body.memory_auto_extract)
        if body.pc_agent_enabled is not None:
            state.settings.pc_agent_enabled = bool(body.pc_agent_enabled)
        if body.pc_agent_allow_public is not None:
            state.settings.pc_agent_allow_public = bool(body.pc_agent_allow_public)
        if body.pc_agent_allowed_dirs is not None:
            state.settings.pc_agent_allowed_dirs = body.pc_agent_allowed_dirs.strip()
        if body.pc_agent_confirm_ttl_s is not None and body.pc_agent_confirm_ttl_s > 0:
            state.settings.pc_agent_confirm_ttl_s = int(body.pc_agent_confirm_ttl_s)
        if body.weather_default_city is not None:
            state.settings.weather_default_city = body.weather_default_city.strip()
        if body.web_search_tavily_key is not None:
            state.settings.web_search_tavily_key = body.web_search_tavily_key.strip()

        state.sync_runtime_flags()

        agy_eng = state.engines.get("agy")
        if prev_transport == "acp" and state.settings.agy_transport == "cli":
            close_fn = getattr(agy_eng, "close", None)
            if callable(close_fn):
                await close_fn()
        elif agy_model_requested and state.settings.agy_transport == "acp":
            set_model_fn = getattr(agy_eng, "set_model", None)
            if callable(set_model_fn):
                await set_model_fn(state.settings.agy_model)

        if tts_changed:
            await state.rebuild_tts_if_managed()

        saved = False
        if body.save:
            await asyncio.to_thread(save_settings_to_env, state.settings, env_path=env_path)
            saved = True

        return {
            "ok": True,
            "saved": saved,
            **_serialize_config_fields(state),
        }

    @app.post("/v1/agy/prewarm")
    async def prewarm_agy_acp(
        request: Request,
        body: PrewarmRequest | None = None,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        """Trigger or refresh persistent `agy acp` 16K prompt-cache pre-warming on demand."""
        _require_bearer_or_localhost(request, state.settings, authorization)
        if state.settings.agy_transport != "acp":
            raise HTTPException(
                status_code=400,
                detail="AGY_TRANSPORT must be 'acp' to prewarm ACP session",
            )
        force = bool(body.force) if body is not None else False
        agy_eng = state.engines.get("agy")
        prewarm_fn = getattr(agy_eng, "ensure_prewarmed", None)
        if not callable(prewarm_fn):
            return {"ok": True, "warmed": False, **state.get_agy_acp_status()}
        try:
            res = await prewarm_fn(force=force)
        except TimeoutError as exc:
            raise HTTPException(status_code=504, detail=str(exc)) from exc
        except Exception as exc:
            raise HTTPException(status_code=502, detail=f"ACP prewarm error: {exc}") from exc
        return {
            "ok": True,
            **res,
            **state.get_agy_acp_status(),
        }

    @app.get("/v1/dashboard/state")
    async def dashboard_state(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        is_local = _is_loopback_request(request)
        lan_ips = get_lan_ips()
        pending_confirmations = await asyncio.to_thread(
            state.agent.confirmations.list_pending
        )
        recent_jobs = await asyncio.to_thread(state.agent.worker_manager.list_jobs, 50)
        running_jobs_count = sum(
            1 for j in recent_jobs if j.get("status") in ("queued", "running")
        )
        open_todos_res = await asyncio.to_thread(
            state.agent.notes_store.list_todos_sync, "open", 100
        )
        open_todos_count = int(open_todos_res.get("count", 0))

        return {
            "ok": True,
            "is_localhost": is_local,
            "device_name": state.pairing_manager.device_name,
            "mdns_running": state.pairing_manager.is_running,
            "mdns_service_type": state.pairing_manager.service_type,
            "host": state.settings.host,
            "port": state.settings.port,
            "lan_ips": lan_ips,
            "lan_urls": [f"http://{ip}:{state.settings.port}" for ip in lan_ips],
            "gateway_token": state.settings.gateway_token if is_local else "",
            **_serialize_config_fields(state),
            "whisper_model": state.settings.whisper_model,
            "whisper_device": state.settings.whisper_device,
            "whisper_loaded": state.asr.is_loaded,
            "pending_turn_count": len(state.pending_turns),
            "pending_confirmations_count": len(pending_confirmations),
            "running_jobs_count": running_jobs_count,
            "open_todos_count": open_todos_count,
            "engine_stats": state.compute_engine_stats(),
            "history": [entry.to_dict() for entry in state.history],
            "security": {
                "public_hardening": state.settings.public_hardening,
                "agy_sandbox_readonly": state.settings.agy_sandbox_readonly,
                "pc_agent_allow_public": state.settings.pc_agent_allow_public,
                "max_upload_bytes": state.settings.max_upload_bytes,
                "public_domain": state.settings.public_domain,
                "public_https_port": state.settings.public_https_port,
                **state.security.stats(),
                "recent_events": state.security.recent_events(25),
            },
        }

    @app.post("/v1/dashboard/test-text")
    async def dashboard_test_text(
        request: Request,
        text: str = Form(...),
        session_id: str = Form(default="web-dashboard"),
        image: UploadFile | None = File(default=None),
        language: str | None = Form(default=None),
        instructions: str | None = Form(default=None),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        """Browser test endpoint allowing text + optional image testing without glasses."""
        _require_bearer_or_localhost(request, state.settings, authorization)
        state.prune_pending_turns()
        is_public = is_public_edge_request(request)

        transcript = text.strip()
        if not transcript:
            raise HTTPException(status_code=400, detail="Text cannot be empty")

        t_start = time.perf_counter()
        image_bytes: bytes | None = None
        if image is not None:
            raw = await image.read()
            if raw:
                image_bytes = raw

        turn_id = str(uuid.uuid4())
        saved_image_path: Path | None = None
        if image_bytes is not None:
            saved_image_path = await asyncio.to_thread(state.save_photo, turn_id, image_bytes)

        try:
            engine = state.active_engine()
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        fast_path_keyword = ""

        # 1. Pending confirmation reply
        confirm_res = await _try_handle_pending_confirmation_voice(
            session_id, transcript, is_public=is_public
        )
        if confirm_res is not None:
            return await _finalize_done_response(
                turn_id=turn_id,
                session_id=session_id,
                engine_result=confirm_res,
                asr_ms=0,
                llm_ms=0,
                t_step_start=t_start,
                had_photo=(image_bytes is not None),
            )

        # 2. Voice model command & persona switch
        voice_cmd = detect_voice_model_command(transcript)
        if voice_cmd is not None:
            await _apply_voice_model_command(voice_cmd)
            cmd_eng, cmd_model = _voice_cmd_engine_and_model(voice_cmd)
            cmd_res = EngineTurnResult(
                transcript=transcript,
                answer=voice_cmd.confirmation_text,
                need_photo=False,
                engine_name=cmd_eng,
                model_name=cmd_model,
                llm_latency_ms=0,
                control_action=voice_cmd.action,
            )
            return await _finalize_done_response(
                turn_id=turn_id,
                session_id=session_id,
                engine_result=cmd_res,
                asr_ms=0,
                llm_ms=0,
                t_step_start=t_start,
                had_photo=(image_bytes is not None),
            )

        persona_res = await _try_handle_persona_switch(transcript)
        if persona_res is not None:
            return await _finalize_done_response(
                turn_id=turn_id,
                session_id=session_id,
                engine_result=persona_res,
                asr_ms=0,
                llm_ms=0,
                t_step_start=t_start,
                had_photo=(image_bytes is not None),
            )

        # 3. End conversation fast path
        if detect_end_conversation_command(transcript):
            end_res = EngineTurnResult(
                transcript=transcript,
                answer="",
                need_photo=False,
                engine_name=engine.engine_name,
                model_name=engine.active_model,
                llm_latency_ms=0,
                end_conversation=True,
            )
            return await _finalize_done_response(
                turn_id=turn_id,
                session_id=session_id,
                engine_result=end_res,
                asr_ms=0,
                llm_ms=0,
                t_step_start=t_start,
                had_photo=(image_bytes is not None),
            )

        # 4. Visual intent fast-path (inspect vs visual_memory gated by memory_enabled)
        vision_route = detect_visual_intent(transcript)
        if image_bytes is None and vision_route.need_photo:
            fast_path_keyword = vision_route.matched_keyword
            vision_intent = _effective_vision_intent(vision_route.intent)
            total_ms = int((time.perf_counter() - t_start) * 1000)
            state.pending_turns[turn_id] = PendingTurn(
                turn_id=turn_id,
                session_id=session_id,
                transcript=transcript,
                photo_question=vision_route.photo_question,
                engine_name=engine.engine_name,
                language=language,
                instructions=instructions,
                asr_ms=0,
                turn1_llm_ms=0,
                turn1_total_ms=total_ms,
                created_at=time.monotonic(),
                fast_path_keyword=fast_path_keyword,
                vision_intent=vision_intent,
            )
            return {
                "status": "need_photo",
                "turn_id": turn_id,
                "transcript": transcript,
                "photo_question": vision_route.photo_question,
                "vision_intent": vision_intent,
                "engine": engine.engine_name,
                "latency_ms": {"asr": 0, "llm": 0, "tts": 0, "total": total_ms},
            }

        # 5. Inline visual-memory capture (only when memory_enabled is True)
        if (
            image_bytes is not None
            and saved_image_path is not None
            and state.settings.memory_enabled
            and vision_route.intent == "visual_memory"
        ):
            try:
                vmem_res = await _handle_visual_memory_capture(
                    session_id=session_id,
                    transcript=transcript,
                    image_path=saved_image_path,
                    image_bytes=image_bytes,
                )
            except Exception as exc:
                raise HTTPException(status_code=502, detail=f"Visual memory error: {exc}") from exc
            return await _finalize_done_response(
                turn_id=turn_id,
                session_id=session_id,
                engine_result=vmem_res,
                asr_ms=0,
                llm_ms=vmem_res.llm_latency_ms,
                t_step_start=t_start,
                had_photo=True,
                fast_path_keyword=vision_route.matched_keyword,
            )

        # 6. Explicit memory remember/forget fast path
        state.sync_runtime_flags()
        if state.settings.memory_enabled and image_bytes is None:
            mem_cmd = await asyncio.to_thread(
                state.memory_extractor.try_handle_explicit_command,
                transcript,
                session_id=session_id,
                skip_if_visual=True,
            )
            if mem_cmd is not None:
                mem_res = EngineTurnResult(
                    transcript=transcript,
                    answer=mem_cmd.spoken_reply,
                    need_photo=False,
                    engine_name="memory",
                    model_name=mem_cmd.action,
                    llm_latency_ms=0,
                    control_action=f"memory_{mem_cmd.action}",
                )
                return await _finalize_done_response(
                    turn_id=turn_id,
                    session_id=session_id,
                    engine_result=mem_res,
                    asr_ms=0,
                    llm_ms=0,
                    t_step_start=t_start,
                    had_photo=False,
                )

        # 7. Build context + tools and execute
        _, sys_prompt, tools, tool_executor, active_notices = await _build_turn_context(
            session_id,
            transcript,
            include_tools=True,
            is_public=is_public,
            pop_notices=True,
        )

        try:
            if (
                image_bytes is not None
                and saved_image_path is not None
                and not engine.supports_vision
            ):
                eng_res = await state.vision_fallback.run_photo_turn(
                    engine,
                    session_id,
                    transcript,
                    transcript,
                    image_path=saved_image_path,
                    image_bytes=image_bytes,
                    language=language,
                    instructions=instructions,
                    system_prompt=sys_prompt,
                    tools=tools,
                    tool_executor=tool_executor,
                )
            else:
                eng_res = await engine.run_text_turn(
                    session_id,
                    transcript,
                    image_path=saved_image_path,
                    image_bytes=image_bytes,
                    language=language,
                    instructions=instructions,
                    allow_need_photo=(image_bytes is None),
                    system_prompt=sys_prompt,
                    tools=tools,
                    tool_executor=tool_executor,
                )
        except ValueError as exc:
            state.requeue_notice_sections(active_notices)
            active_notices = []
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except TimeoutError as exc:
            state.requeue_notice_sections(active_notices)
            active_notices = []
            raise HTTPException(status_code=504, detail=str(exc)) from exc
        except Exception as exc:
            state.requeue_notice_sections(active_notices)
            active_notices = []
            raise HTTPException(status_code=502, detail=f"Engine error: {exc}") from exc

        if eng_res.need_photo and image_bytes is None:
            total_ms = int((time.perf_counter() - t_start) * 1000)
            photo_question = eng_res.photo_question or transcript
            carried = list(active_notices)
            active_notices = []
            state.pending_turns[turn_id] = PendingTurn(
                turn_id=turn_id,
                session_id=session_id,
                transcript=transcript,
                photo_question=photo_question,
                engine_name=eng_res.engine_name or engine.engine_name,
                language=language,
                instructions=instructions,
                asr_ms=0,
                turn1_llm_ms=eng_res.llm_latency_ms,
                turn1_total_ms=total_ms,
                created_at=time.monotonic(),
                fast_path_keyword="",
                vision_intent="inspect",
                carried_notice_sections=carried,
            )
            return {
                "status": "need_photo",
                "turn_id": turn_id,
                "transcript": transcript,
                "photo_question": photo_question,
                "vision_intent": "inspect",
                "engine": eng_res.engine_name or engine.engine_name,
                "latency_ms": {
                    "asr": 0,
                    "llm": eng_res.llm_latency_ms,
                    "tts": 0,
                    "total": total_ms,
                },
            }

        if eng_res.end_conversation:
            state.requeue_notice_sections(active_notices)
            active_notices = []

        try:
            return await _finalize_done_response(
                turn_id=turn_id,
                session_id=session_id,
                engine_result=eng_res,
                asr_ms=0,
                llm_ms=eng_res.llm_latency_ms,
                t_step_start=t_start,
                had_photo=(image_bytes is not None),
                fast_path_keyword=fast_path_keyword,
            )
        except Exception as exc:
            state.requeue_notice_sections(active_notices)
            active_notices = []
            raise HTTPException(status_code=502, detail=f"TTS error: {exc}") from exc

    @app.get("/v1/dashboard/pairing-qr")
    async def dashboard_pairing_qr(
        request: Request,
        url: str = Query(default=""),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        """Generate a GlassSoul pairing QR SVG for local/Bearer-authenticated consoles (404 on public edge)."""
        _require_bearer_or_localhost(
            request,
            state.settings,
            authorization,
            security=state.security,
        )
        candidates = state.pairing_manager.candidate_urls()
        requested = (url or "").strip()
        try:
            chosen = validate_pairing_url(requested) if requested else candidates[0]
            chosen_url, svg = state.pairing_manager.render_qr_svg(chosen)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

        return {
            "ok": True,
            "url": chosen_url,
            "svg": svg,
            "mdns_running": state.pairing_manager.is_running,
            "service_type": state.pairing_manager.service_type,
            "device_name": state.pairing_manager.device_name,
            "candidate_urls": candidates,
        }

    @app.post("/v1/dashboard/warmup-asr")
    async def warmup_asr(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        load_ms = await state.asr.warmup()
        return {"ok": True, "whisper_loaded": state.asr.is_loaded, "load_ms": load_ms}

    @app.post("/v1/dashboard/test-tts")
    async def dashboard_test_tts(
        body: TestTtsRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        """Synthesize a sample clip in browser to preview Edge/Azure/MiMo/BreezeBlue/CustomHTTP/Sherpa TTS."""
        _require_bearer_or_localhost(request, state.settings, authorization)
        text = body.text.strip()
        if not text:
            raise HTTPException(status_code=400, detail="Text cannot be empty")
        try:
            if state._custom_tts:
                tts_res = await state.tts_provider.synthesize(text)
            else:
                base_settings = state.settings
                if body.persona_id and body.persona_id.strip():
                    p = state.persona_manager.get(body.persona_id.strip())
                    if p is not None and p.tts_override:
                        base_settings = resolve_persona_tts_settings(state.settings, p.tts_override)

                preview_provider_name = body.tts_provider or base_settings.tts_provider
                if preview_provider_name not in (
                    "edge",
                    "azure",
                    "mimo",
                    "breezeblue",
                    "custom_http",
                    "sherpa_onnx",
                ):
                    raise HTTPException(
                        status_code=400,
                        detail=f"Unsupported TTS preview provider: {preview_provider_name}",
                    )

                azure_region = base_settings.azure_speech_region
                if body.azure_speech_region and body.azure_speech_region.strip():
                    try:
                        azure_region = normalize_azure_region(body.azure_speech_region)
                    except ValueError as exc:
                        raise HTTPException(status_code=400, detail=str(exc)) from exc

                temp_settings = base_settings.model_copy(
                    update={
                        "tts_provider": preview_provider_name,
                        "sherpa_tts_dir": (
                            body.sherpa_tts_dir.strip()
                            if body.sherpa_tts_dir and body.sherpa_tts_dir.strip()
                            else base_settings.sherpa_tts_dir
                        ),
                        "edge_tts_voice": (body.edge_tts_voice or base_settings.edge_tts_voice).strip(),
                        "edge_tts_rate": (body.edge_tts_rate or base_settings.edge_tts_rate).strip(),
                        "edge_tts_proxy": (
                            base_settings.edge_tts_proxy
                            if body.edge_tts_proxy is None
                            else body.edge_tts_proxy.strip()
                        ),
                        "azure_speech_key": (
                            body.azure_speech_key.strip()
                            if body.azure_speech_key and body.azure_speech_key.strip()
                            else base_settings.azure_speech_key
                        ),
                        "azure_speech_region": azure_region,
                        "azure_tts_voice": (body.azure_tts_voice or base_settings.azure_tts_voice).strip(),
                        "azure_tts_rate": (body.azure_tts_rate or base_settings.azure_tts_rate).strip(),
                        "azure_tts_format": (
                            body.azure_tts_format.strip()
                            if body.azure_tts_format and body.azure_tts_format.strip()
                            else base_settings.azure_tts_format
                        ),
                        "azure_tts_proxy": (
                            base_settings.azure_tts_proxy
                            if body.azure_tts_proxy is None
                            else body.azure_tts_proxy.strip()
                        ),
                        "mimo_api_key": (
                            body.mimo_api_key.strip()
                            if body.mimo_api_key and body.mimo_api_key.strip()
                            else base_settings.mimo_api_key
                        ),
                        "mimo_model": (
                            body.mimo_model.strip()
                            if body.mimo_model and body.mimo_model.strip()
                            else base_settings.mimo_model
                        ),
                        "mimo_voice": (
                            body.mimo_voice.strip()
                            if body.mimo_voice and body.mimo_voice.strip()
                            else base_settings.mimo_voice
                        ),
                        "mimo_voice_design_prompt": (
                            base_settings.mimo_voice_design_prompt
                            if body.mimo_voice_design_prompt is None
                            else body.mimo_voice_design_prompt.strip()
                        ),
                        "mimo_style_instructions": (
                            base_settings.mimo_style_instructions
                            if body.mimo_style_instructions is None
                            else body.mimo_style_instructions.strip()
                        ),
                        "breezeblue_api_key": (
                            body.breezeblue_api_key.strip()
                            if body.breezeblue_api_key and body.breezeblue_api_key.strip()
                            else base_settings.breezeblue_api_key
                        ),
                        "breezeblue_voice_id": (
                            body.breezeblue_voice_id or base_settings.breezeblue_voice_id
                        ).strip(),
                        "breezeblue_model_id": (
                            body.breezeblue_model_id or base_settings.breezeblue_model_id
                        ).strip(),
                        "breezeblue_language": (
                            body.breezeblue_language or base_settings.breezeblue_language
                        ).strip(),
                        "breezeblue_instructions": (
                            base_settings.breezeblue_instructions
                            if body.breezeblue_instructions is None
                            else body.breezeblue_instructions.strip()
                        ),
                        "breezeblue_proxy": (
                            base_settings.breezeblue_proxy
                            if body.breezeblue_proxy is None
                            else body.breezeblue_proxy.strip()
                        ),
                        "custom_tts_url": (
                            base_settings.custom_tts_url
                            if body.custom_tts_url is None
                            else body.custom_tts_url.strip()
                        ),
                        "custom_tts_format": (
                            body.custom_tts_format or base_settings.custom_tts_format
                        ),
                        "custom_tts_api_key": (
                            body.custom_tts_api_key.strip()
                            if body.custom_tts_api_key and body.custom_tts_api_key.strip()
                            else base_settings.custom_tts_api_key
                        ),
                        "custom_tts_model": (
                            body.custom_tts_model or base_settings.custom_tts_model
                        ).strip(),
                        "custom_tts_voice": (
                            body.custom_tts_voice or base_settings.custom_tts_voice
                        ).strip(),
                        "custom_tts_ref_audio": (
                            base_settings.custom_tts_ref_audio
                            if body.custom_tts_ref_audio is None
                            else body.custom_tts_ref_audio.strip()
                        ),
                        "custom_tts_extra_json": (
                            base_settings.custom_tts_extra_json
                            if body.custom_tts_extra_json is None
                            else body.custom_tts_extra_json.strip()
                        ),
                    }
                )
                provider = create_tts_provider(temp_settings)
                try:
                    tts_res = await provider.synthesize(text)
                finally:
                    with suppress(Exception):
                        await provider.close()
        except HTTPException:
            raise
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            raise HTTPException(status_code=502, detail=f"TTS preview error: {exc}") from exc

        return {
            "ok": True,
            "provider": tts_res.provider,
            "audio_mime": tts_res.mime_type,
            "audio_base64": base64.b64encode(tts_res.audio_bytes).decode("ascii"),
            "latency_ms": tts_res.latency_ms,
        }

    @app.delete("/v1/dashboard/history")
    async def clear_history(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        state.history.clear()
        state.pending_turns.clear()
        for eng in state.engines.values():
            eng.reset_session("web-dashboard")
        return {"ok": True}

    # ------------------------------------------------------------------
    # Persona Management Endpoints (Localhost / Bearer Only -> 404 Public)
    # ------------------------------------------------------------------

    @app.get("/v1/personas")
    async def list_personas(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        personas = state.persona_manager.list()
        return {
            "ok": True,
            "active_persona_id": state.persona_manager.active_persona_id,
            "personas": [p.to_dict() for p in personas],
        }

    @app.post("/v1/personas")
    async def upsert_persona(
        body: PersonaUpsertRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        name = (body.name or "").strip()
        if not name:
            raise HTTPException(status_code=400, detail="Persona name cannot be empty")
        try:
            normalized_tts = extract_and_normalize_tts_override(
                {
                    "tts_override": body.tts_override,
                    "tts_provider": body.tts_provider,
                    "tts_voice_id": body.tts_voice_id,
                    "tts_rate": body.tts_rate,
                    "tts_instructions": body.tts_instructions,
                },
                strict=True,
            )
            if normalized_tts:
                resolve_persona_tts_settings(state.settings, normalized_tts)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        try:
            existing_ids = {p.id for p in state.persona_manager.list()}
            pid = (
                body.id.strip()
                if (body.id and body.id.strip())
                else _slugify_persona_id(name, existing_ids)
            )
            profile = PersonaProfile(
                id=pid,
                name=name,
                aliases=list(body.aliases or []),
                system_prompt=body.system_prompt,
                speaking_style=body.speaking_style,
                tts_override=normalized_tts,
                mood_enabled=body.mood_enabled,
                description=body.description,
            )
            saved = await asyncio.to_thread(state.persona_manager.upsert, profile)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        return {
            "ok": True,
            "persona": saved.to_dict(),
            "active_persona_id": state.persona_manager.active_persona_id,
        }

    @app.post("/v1/personas/import")
    async def import_persona(
        body: PersonaImportRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        try:
            normalized_tts = extract_and_normalize_tts_override(
                {
                    "tts_override": body.tts_override,
                    "tts_provider": body.tts_provider,
                    "tts_voice_id": body.tts_voice_id,
                    "tts_rate": body.tts_rate,
                    "tts_instructions": body.tts_instructions,
                },
                strict=True,
            )
            if normalized_tts:
                resolve_persona_tts_settings(state.settings, normalized_tts)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        try:
            created = await asyncio.to_thread(
                state.persona_manager.import_from_text,
                body.name,
                body.text,
                persona_id=body.id,
                aliases=body.aliases,
                speaking_style=body.speaking_style,
                tts_override=normalized_tts,
                mood_enabled=body.mood_enabled,
                description=body.description,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        return {
            "ok": True,
            "persona": created.to_dict(),
            "active_persona_id": state.persona_manager.active_persona_id,
        }

    @app.post("/v1/personas/{persona_id}/activate")
    async def activate_persona(
        persona_id: str,
        request: Request,
        body: PersonaActivateRequest | None = None,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        try:
            persona = await asyncio.to_thread(state.persona_manager.activate, persona_id)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        state.settings.active_persona_id = persona.id
        saved = False
        if body is not None and body.save:
            await asyncio.to_thread(save_settings_to_env, state.settings, env_path=env_path)
            saved = True
        return {
            "ok": True,
            "saved": saved,
            "active_persona_id": persona.id,
            "persona": persona.to_dict(),
        }

    @app.delete("/v1/personas/{persona_id}")
    async def delete_persona(
        persona_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        try:
            deleted = await asyncio.to_thread(state.persona_manager.delete, persona_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        if not deleted:
            raise HTTPException(status_code=404, detail=f"Persona not found: {persona_id}")
        state.settings.active_persona_id = state.persona_manager.active_persona_id
        return {
            "ok": True,
            "deleted": True,
            "active_persona_id": state.persona_manager.active_persona_id,
        }

    # ------------------------------------------------------------------
    # Tiered Memory & Visual Memory Album Endpoints (Localhost / Bearer)
    # ------------------------------------------------------------------

    @app.get("/v1/memory/files")
    async def get_memory_files(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        user_profile = await asyncio.to_thread(
            state.memory_store.get_markdown_file, "user_profile.md"
        )
        persona_notes = await asyncio.to_thread(
            state.memory_store.get_markdown_file, "persona_notes.md"
        )
        return {
            "ok": True,
            "files": {
                "user_profile.md": user_profile,
                "persona_notes.md": persona_notes,
            },
        }

    @app.put("/v1/memory/files/{filename}")
    async def put_memory_file(
        filename: str,
        body: MemoryFileUpdateRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        try:
            await asyncio.to_thread(
                state.memory_store.put_markdown_file, filename, body.content
            )
            saved = await asyncio.to_thread(state.memory_store.get_markdown_file, filename)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        return {"ok": True, "filename": filename, "content": saved}

    @app.get("/v1/memory/items")
    async def list_memory_items(
        request: Request,
        q: str = Query(default=""),
        kind: str = Query(default=""),
        limit: int = Query(default=50, ge=1, le=200),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        items = await asyncio.to_thread(
            state.memory_store.list_memories,
            kind=kind.strip() or None,
            query=q.strip() or None,
            limit=limit,
        )
        serialized = [m.to_dict() for m in items]
        return {"ok": True, "count": len(serialized), "items": serialized}

    @app.post("/v1/memory/items")
    async def create_memory_item(
        body: MemoryItemCreateRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        tags = _normalize_tags_input(body.tags)
        try:
            item = await asyncio.to_thread(
                state.memory_store.add_memory,
                body.content,
                kind=body.kind,
                tags=tags,
                source_session="web-dashboard",
                importance=body.importance,
                dedupe=False,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        return {"ok": True, "item": item.to_dict()}

    @app.delete("/v1/memory/items/{memory_id}")
    async def delete_memory_item(
        memory_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        deleted = await asyncio.to_thread(state.memory_store.delete_memory, memory_id)
        if not deleted:
            raise HTTPException(status_code=404, detail=f"Memory item not found: {memory_id}")
        return {"ok": True, "deleted": True, "id": memory_id}

    @app.get("/v1/memory/visuals")
    async def list_visual_memories(
        request: Request,
        q: str = Query(default=""),
        limit: int = Query(default=30, ge=1, le=200),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        query = q.strip()
        if not query:
            visuals = await asyncio.to_thread(
                state.memory_store.list_visual_memories, limit=limit
            )
        else:
            recalled = await asyncio.to_thread(
                state.memory_store.recall, query, top_k=limit, kinds=["visual"]
            )
            all_visuals = await asyncio.to_thread(
                state.memory_store.list_visual_memories, limit=max(200, limit)
            )
            by_id = {v.id: v for v in all_visuals}
            matched = [by_id[m.visual_id] for m in recalled if m.visual_id in by_id]
            if not matched:
                low = query.lower()
                matched = [
                    v
                    for v in all_visuals
                    if low in v.title.lower()
                    or low in v.summary.lower()
                    or low in v.location_hint.lower()
                    or any(low in obj.lower() for obj in v.objects)
                ][:limit]
            visuals = matched

        serialized = []
        for v in visuals:
            d = v.to_dict()
            d["photo_url"] = f"/v1/memory/visuals/{v.id}.jpg"
            serialized.append(d)
        return {"ok": True, "count": len(serialized), "visuals": serialized, "items": serialized}

    @app.get("/v1/memory/visuals/{visual_id}.jpg")
    async def get_visual_memory_photo(
        visual_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> FileResponse:
        _require_bearer_or_localhost(request, state.settings, authorization)
        if not _SAFE_ID_RE.match(visual_id):
            raise HTTPException(status_code=400, detail="Invalid visual memory id")
        photo_path = await asyncio.to_thread(
            state.memory_store.get_visual_photo_path, visual_id
        )
        if photo_path is None or not photo_path.is_file():
            raise HTTPException(status_code=404, detail="Visual memory photo not found")
        return FileResponse(photo_path, media_type="image/jpeg")

    @app.delete("/v1/memory/visuals/{visual_id}")
    async def delete_visual_memory(
        visual_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        if not _SAFE_ID_RE.match(visual_id):
            raise HTTPException(status_code=400, detail="Invalid visual memory id")
        deleted = await asyncio.to_thread(
            state.memory_store.delete_visual_memory, visual_id
        )
        if not deleted:
            raise HTTPException(status_code=404, detail=f"Visual memory not found: {visual_id}")
        return {"ok": True, "deleted": True, "id": visual_id}

    @app.get("/v1/memory/diaries")
    async def list_diary_entries(
        request: Request,
        limit: int = Query(default=30, ge=1, le=200),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        entries = await asyncio.to_thread(
            state.memory_store.list_diary_entries, limit=limit
        )
        serialized: list[dict[str, Any]] = []
        for entry in entries:
            d = entry.to_dict()
            photo_urls = []
            for pid in entry.photo_ids:
                try:
                    safe_pid = validate_visual_id(pid)
                except ValueError:
                    continue
                photo_urls.append(
                    {
                        "id": safe_pid,
                        "url": f"/v1/memory/visuals/{safe_pid}.jpg",
                        "has_photo": state.sync_coordinator.has_visual_photo(safe_pid),
                    }
                )
            d["photo_urls"] = photo_urls
            serialized.append(d)
        return {
            "ok": True,
            "count": len(serialized),
            "diaries": serialized,
            "items": serialized,
        }

    @app.delete("/v1/memory/diaries/{diary_id}")
    async def delete_diary_entry(
        diary_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        if not _SAFE_ID_RE.match(diary_id):
            raise HTTPException(status_code=400, detail="Invalid diary id")
        deleted = await asyncio.to_thread(
            state.memory_store.delete_diary_entry, diary_id
        )
        if not deleted:
            raise HTTPException(status_code=404, detail=f"Diary entry not found: {diary_id}")
        return {"ok": True, "deleted": True, "id": diary_id}

    # ------------------------------------------------------------------
    # Assistant Todos, Flash Notes & Reminders Endpoints (Local / Bearer)
    # ------------------------------------------------------------------

    @app.get("/v1/assistant/todos")
    async def list_todos(
        request: Request,
        status: str = Query(default="all"),
        limit: int = Query(default=50, ge=1, le=100),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await asyncio.to_thread(state.agent.notes_store.list_todos_sync, status, limit)
        items = res.get("todos", [])
        return {"ok": True, "count": len(items), "todos": items, "items": items}

    @app.post("/v1/assistant/todos")
    async def create_todo(
        body: TodoCreateRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await asyncio.to_thread(
            state.agent.notes_store.add_todo_sync,
            body.title,
            body.due_at,
            body.priority,
        )
        if res.get("status") == "error":
            raise HTTPException(status_code=400, detail=str(res.get("error") or "Invalid todo"))
        return {"ok": True, **res}

    @app.post("/v1/assistant/todos/{todo_id}/complete")
    async def complete_todo(
        todo_id: int,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await asyncio.to_thread(
            state.agent.notes_store.complete_todo_sync, todo_id=todo_id
        )
        if res.get("status") == "error":
            raise HTTPException(status_code=404, detail=str(res.get("error") or "Todo not found"))
        return {"ok": True, **res}

    @app.delete("/v1/assistant/todos/{todo_id}")
    async def delete_todo(
        todo_id: int,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        deleted = await asyncio.to_thread(state.agent.notes_store.delete_todo_sync, todo_id)
        if not deleted:
            raise HTTPException(status_code=404, detail=f"Todo not found: {todo_id}")
        return {"ok": True, "deleted": True, "id": todo_id}

    @app.get("/v1/assistant/notes")
    async def list_notes(
        request: Request,
        q: str = Query(default=""),
        limit: int = Query(default=50, ge=1, le=100),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await asyncio.to_thread(state.agent.notes_store.search_notes_sync, q, limit)
        items = res.get("notes", [])
        return {"ok": True, "count": len(items), "notes": items, "items": items}

    @app.post("/v1/assistant/notes")
    async def create_note(
        body: FlashNoteCreateRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await asyncio.to_thread(
            state.agent.notes_store.add_flash_note_sync, body.content, body.tags
        )
        if res.get("status") == "error":
            raise HTTPException(status_code=400, detail=str(res.get("error") or "Invalid note"))
        return {"ok": True, **res}

    @app.delete("/v1/assistant/notes/{note_id}")
    async def delete_note(
        note_id: int,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        deleted = await asyncio.to_thread(state.agent.notes_store.delete_note_sync, note_id)
        if not deleted:
            raise HTTPException(status_code=404, detail=f"Note not found: {note_id}")
        return {"ok": True, "deleted": True, "id": note_id}

    @app.get("/v1/assistant/reminders")
    async def list_reminders(
        request: Request,
        include_fired: bool = Query(default=True),
        limit: int = Query(default=50, ge=1, le=100),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await asyncio.to_thread(
            state.agent.notes_store.list_reminders_sync, include_fired, limit
        )
        items = res.get("reminders", [])
        return {"ok": True, "count": len(items), "reminders": items, "items": items}

    @app.post("/v1/assistant/reminders")
    async def create_reminder(
        body: ReminderCreateRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await asyncio.to_thread(
            state.agent.notes_store.set_reminder_sync, body.message, body.time_expr
        )
        if res.get("status") == "error":
            raise HTTPException(status_code=400, detail=str(res.get("error") or "Invalid reminder"))
        return {"ok": True, **res}

    @app.delete("/v1/assistant/reminders/{reminder_id}")
    async def delete_reminder(
        reminder_id: int,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        cancelled = await asyncio.to_thread(
            state.agent.notes_store.cancel_reminder_sync, reminder_id
        )
        if not cancelled:
            raise HTTPException(
                status_code=404,
                detail=f"Pending reminder not found: {reminder_id}",
            )
        return {"ok": True, "deleted": True, "id": reminder_id}

    # ------------------------------------------------------------------
    # PC Agent Confirmation Queue, Background Jobs & Audit Log Endpoints
    # ------------------------------------------------------------------

    @app.get("/v1/agent/confirmations")
    async def list_agent_confirmations(
        request: Request,
        session_id: str = Query(default=""),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        pending_actions = await asyncio.to_thread(
            state.agent.confirmations.list_pending,
            session_id=session_id.strip() or None,
        )
        items = [a.to_dict() for a in pending_actions]
        return {"ok": True, "count": len(items), "confirmations": items, "items": items}

    @app.post("/v1/agent/confirmations/{action_id}/approve")
    async def approve_agent_confirmation(
        action_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await state.agent.registry.run_confirmed(
            action_id,
            is_public=is_public_edge_request(request),
        )
        reason = str(res.get("reason") or "")
        status_val = str(res.get("status") or "")
        if reason == "not_found":
            raise HTTPException(status_code=404, detail=str(res.get("error") or "Action not found"))
        if status_val in ("expired", "rejected") or reason in (
            "already_executing",
            "already_resolved",
        ):
            raise HTTPException(status_code=409, detail=str(res.get("error") or "Action not pending"))
        return {
            "ok": status_val not in ("error", "denied", "blocked"),
            "action_id": action_id,
            "result": res,
        }

    @app.post("/v1/agent/confirmations/{action_id}/reject")
    async def reject_agent_confirmation(
        action_id: str,
        request: Request,
        body: ConfirmationRejectRequest | None = None,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        reason = body.reason if body is not None else "rejected_via_web"
        try:
            action = await asyncio.to_thread(
                state.agent.confirmations.reject, action_id, reason=reason
            )
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        return {"ok": True, "action_id": action_id, "action": action.to_dict()}

    @app.get("/v1/agent/jobs")
    async def list_agent_jobs(
        request: Request,
        status: str = Query(default=""),
        limit: int = Query(default=20, ge=1, le=100),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        jobs = await asyncio.to_thread(
            state.agent.worker_manager.list_jobs,
            limit,
            status.strip() or None,
        )
        return {"ok": True, "count": len(jobs), "jobs": jobs, "items": jobs}

    @app.post("/v1/agent/jobs/{job_id}/cancel")
    async def cancel_agent_job(
        job_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        res = await state.agent.worker_manager.cancel_job(job_id)
        if res.get("status") == "error":
            raise HTTPException(status_code=404, detail=str(res.get("error") or "Job not found"))
        return {"ok": True, **res}

    @app.get("/v1/agent/audit")
    async def list_agent_audit(
        request: Request,
        limit: int = Query(default=50, ge=1, le=500),
        tool_name: str = Query(default=""),
        status: str = Query(default=""),
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_bearer_or_localhost(request, state.settings, authorization)
        events = await asyncio.to_thread(
            state.agent.audit_logger.list_recent,
            limit,
            tool_name=tool_name.strip() or None,
            status=status.strip() or None,
        )
        return {"ok": True, "count": len(events), "events": events, "items": events}

    @app.get("/v1/photos/{turn_id}.jpg")
    async def get_photo(turn_id: str) -> FileResponse:
        if not _SAFE_ID_RE.match(turn_id):
            raise HTTPException(status_code=400, detail="Invalid photo id")
        photo_path = (state.photos_dir / f"{turn_id}.jpg").resolve()
        if photo_path.parent != state.photos_dir.resolve() or not photo_path.exists():
            raise HTTPException(status_code=404, detail="Photo not found")
        return FileResponse(photo_path, media_type="image/jpeg")

    # ------------------------------------------------------------------
    # GlassSoul PC Plugin & Bidirectional Sync Endpoints (Strict Bearer)
    # ------------------------------------------------------------------

    def _require_plugin_or_sync_auth(
        request: Request,
        authorization: str | None,
        bucket: Literal["plugin", "sync"],
    ) -> None:
        _require_bearer(
            state.settings,
            authorization,
            request=request,
            security=state.security,
        )
        client_ip = extract_client_ip(request)
        allowed, retry_after = state.security.check_rate_limit(
            client_ip, bucket, request.url.path
        )
        if not allowed:
            raise HTTPException(
                status_code=429,
                detail=f"Rate limit exceeded on {request.url.path}",
                headers={"Retry-After": str(retry_after)},
            )

    @app.get("/v1/plugin/capabilities")
    async def plugin_capabilities(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_plugin_or_sync_auth(request, authorization, "plugin")
        is_public = is_public_edge_request(request)
        allowed, _ = state.agent.registry.check_public_allowed(is_public)
        unavailable_reason = ""
        if not allowed:
            unavailable_reason = (
                "pc_agent_disabled"
                if not state.settings.pc_agent_enabled
                else "public_edge_locked"
            )

        tools: list[dict[str, Any]] = []
        if allowed:
            for name in PC_PLUGIN_TOOL_NAMES:
                spec = state.agent.registry.get(name)
                if spec is not None:
                    tools.append(spec.to_openai_tool())

        return {
            "ok": True,
            "plugin_version": PLUGIN_VERSION,
            "device_name": state.pairing_manager.device_name,
            "pc_agent_enabled": bool(state.settings.pc_agent_enabled),
            "pc_agent_allow_public": bool(state.settings.pc_agent_allow_public),
            "pc_tools_available": bool(allowed),
            "unavailable_reason": unavailable_reason,
            "allowed_roots": [str(r) for r in state.agent.sandbox.get_all_roots()],
            "tools": tools,
        }

    @app.post("/v1/plugin/tools/execute")
    async def plugin_execute_tool(
        body: PluginToolExecuteRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_plugin_or_sync_auth(request, authorization, "plugin")
        tool_name = (body.tool_name or "").strip()
        if tool_name not in PC_PLUGIN_TOOL_SET:
            raise HTTPException(
                status_code=403,
                detail=f"Tool '{tool_name}' is not exposed via PC plugin API",
            )
        is_public = is_public_edge_request(request)
        session_id = (body.session_id or "").strip() or "glasssoul-phone"
        res = await state.agent.registry.execute(
            tool_name,
            dict(body.arguments or {}),
            session_id=session_id,
            is_public=is_public,
        )
        out = dict(res)
        out.setdefault("tool_name", tool_name)
        out["ok"] = out.get("status") not in ("error", "denied", "blocked")
        return out

    @app.post("/v1/plugin/confirmations/{action_id}/approve")
    async def plugin_approve_confirmation(
        action_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> Any:
        _require_plugin_or_sync_auth(request, authorization, "plugin")
        is_public = is_public_edge_request(request)
        allowed, refusal_msg = state.agent.registry.check_public_allowed(is_public)
        if not allowed:
            reason = (
                "pc_agent_disabled"
                if not state.settings.pc_agent_enabled
                else "public_edge_locked"
            )
            await state.agent.registry._audit(
                session_id="",
                tool_name="plugin_approve_confirmation",
                risk="high_risk",
                status="blocked",
                is_public=is_public,
                confirmation_id=action_id,
                summary=refusal_msg,
                error=reason,
            )
            return JSONResponse(
                status_code=403,
                content={
                    "ok": False,
                    "status": "blocked",
                    "reason": reason,
                    "action_id": action_id,
                    "detail": refusal_msg,
                    "message": refusal_msg,
                },
            )

        existing = await asyncio.to_thread(state.agent.confirmations.get, action_id)
        if existing is not None and existing.tool_name not in PC_PLUGIN_TOOL_SET:
            raise HTTPException(
                status_code=403,
                detail=f"Confirmation tool '{existing.tool_name}' is not exposed via PC plugin API",
            )

        res = await state.agent.registry.run_confirmed(
            action_id,
            is_public=is_public,
        )
        reason = str(res.get("reason") or "")
        status_val = str(res.get("status") or "")
        if reason == "not_found":
            raise HTTPException(status_code=404, detail=str(res.get("error") or "Action not found"))
        if status_val == "blocked":
            return JSONResponse(
                status_code=403,
                content={
                    "ok": False,
                    "status": "blocked",
                    "reason": reason,
                    "action_id": action_id,
                    "detail": str(res.get("message") or "Action blocked"),
                    "result": res,
                },
            )
        if status_val in ("expired", "rejected") or reason in (
            "already_executing",
            "already_resolved",
        ):
            raise HTTPException(status_code=409, detail=str(res.get("error") or "Action not pending"))
        return {
            "ok": status_val not in ("error", "denied", "blocked"),
            "action_id": action_id,
            "status": status_val,
            "result": res,
        }

    @app.post("/v1/plugin/confirmations/{action_id}/reject")
    async def plugin_reject_confirmation(
        action_id: str,
        request: Request,
        body: ConfirmationRejectRequest | None = None,
        authorization: str | None = Header(default=None),
    ) -> Any:
        _require_plugin_or_sync_auth(request, authorization, "plugin")
        is_public = is_public_edge_request(request)
        allowed, refusal_msg = state.agent.registry.check_public_allowed(is_public)
        if not allowed:
            reason = (
                "pc_agent_disabled"
                if not state.settings.pc_agent_enabled
                else "public_edge_locked"
            )
            await state.agent.registry._audit(
                session_id="",
                tool_name="plugin_reject_confirmation",
                risk="high_risk",
                status="blocked",
                is_public=is_public,
                confirmation_id=action_id,
                summary=refusal_msg,
                error=reason,
            )
            return JSONResponse(
                status_code=403,
                content={
                    "ok": False,
                    "status": "blocked",
                    "reason": reason,
                    "action_id": action_id,
                    "detail": refusal_msg,
                    "message": refusal_msg,
                },
            )

        existing = await asyncio.to_thread(state.agent.confirmations.get, action_id)
        if existing is not None and existing.tool_name not in PC_PLUGIN_TOOL_SET:
            raise HTTPException(
                status_code=403,
                detail=f"Confirmation tool '{existing.tool_name}' is not exposed via PC plugin API",
            )

        reject_reason = (body.reason if body is not None else "rejected_via_plugin") or "rejected_via_plugin"
        try:
            action = await asyncio.to_thread(
                state.agent.confirmations.reject,
                action_id,
                reason=reject_reason,
            )
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        return {
            "ok": True,
            "action_id": action_id,
            "status": "rejected",
            "action": action.to_dict(),
        }

    @app.get("/v1/plugin/events/pending")
    async def plugin_pending_events(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_plugin_or_sync_auth(request, authorization, "plugin")
        done_jobs = await asyncio.to_thread(
            state.agent.worker_manager.pop_finished_voice_notices
        )
        events = [
            {
                "job_id": str(j.get("job_id") or ""),
                "title": str(j.get("title") or ""),
                "status": str(j.get("status") or ""),
                "summary": str(j.get("output_summary") or j.get("error") or j.get("status") or ""),
                "finished_at": str(j.get("finished_at") or ""),
            }
            for j in done_jobs
        ]
        return {"ok": True, "events": events}

    @app.post("/v1/sync/delta")
    async def sync_delta(
        body: SyncDeltaRequest,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_plugin_or_sync_auth(request, authorization, "sync")
        return await asyncio.to_thread(
            state.sync_coordinator.apply_and_collect_delta,
            body.since_ms,
            body.device_id,
            body.changes,
        )

    @app.get("/v1/sync/visuals/{visual_id}/photo")
    async def sync_get_visual_photo(
        visual_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> FileResponse:
        _require_plugin_or_sync_auth(request, authorization, "sync")
        try:
            safe_id = validate_visual_id(visual_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        photo_path = await asyncio.to_thread(
            state.sync_coordinator.get_visual_photo_path, safe_id
        )
        if photo_path is None or not photo_path.is_file():
            raise HTTPException(status_code=404, detail="Visual memory photo not found")
        return FileResponse(photo_path, media_type="image/jpeg")

    @app.post("/v1/sync/visuals/{visual_id}/photo")
    async def sync_upload_visual_photo(
        visual_id: str,
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> dict[str, Any]:
        _require_plugin_or_sync_auth(request, authorization, "sync")
        try:
            safe_id = validate_visual_id(visual_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

        content_type = (request.headers.get("content-type") or "").lower()
        photo_bytes = b""
        if "multipart/form-data" in content_type:
            form = await request.form()
            try:
                upload = form.get("image") or form.get("file")
                if upload is None or not hasattr(upload, "read"):
                    raise HTTPException(status_code=400, detail="Missing 'image' file field in multipart upload")
                photo_bytes = await upload.read()  # type: ignore[union-attr]
            finally:
                await form.close()
        else:
            photo_bytes = await request.body()

        if not photo_bytes:
            raise HTTPException(status_code=400, detail="Uploaded photo payload is empty")
        max_bytes = int(state.settings.max_upload_bytes or 0)
        if max_bytes > 0 and len(photo_bytes) > max_bytes:
            raise HTTPException(status_code=413, detail="Uploaded photo exceeds max_upload_bytes")

        try:
            await asyncio.to_thread(
                state.sync_coordinator.save_visual_photo, safe_id, photo_bytes
            )
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

        return {"ok": True, "visual_id": safe_id, "bytes": len(photo_bytes)}

    return app


app = create_app()
