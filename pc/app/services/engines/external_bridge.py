from __future__ import annotations

from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from typing import Any

from app.services.engines.base import EngineTurnResult, TextChunkCallback

"""External framework bridge contracts (Phase 2 extension reservation).

This module intentionally introduces ZERO third-party runtime dependencies.
XiaoLink Assistant runs self-contained locally in Phase 1 (AgyEngine /
OpenAICompatibleEngine + TieredMemoryStore + local PC Agent). In Phase 2,
external orchestration frameworks can be connected cleanly behind
`ExternalBrainBridge` without altering the Xiaomi AI glasses HTTP routes
(`/v1/health`, `/v1/power`, `/v1/turn`, `/v1/turn/{turn_id}/photo`) or
Android client contracts.

Planned Phase 2 adapters
------------------------
1. **AstrBot HTTP/WebSocket Bridge**:
   - `send_turn()` forwards the glasses user turn (transcript, optional JPEG
     photo, active persona metadata, and recalled memory digest) to an AstrBot
     adapter endpoint (REST or persistent WS) and streams spoken chunks back
     via `on_text_chunk`.
   - `sync_memory()` pushes new local visual/text memories or pulls AstrBot
     plugin knowledge snapshots.
   - `health_check()` probes the AstrBot gateway heartbeat and active plugin
     list.

2. **DeepSeek Harness Bridge**:
   - `send_turn()` delegates long-horizon reasoning or multi-step harness turns
     while preserving the glasses low-latency voice envelope and confirmation
     gates (`pending_confirmation_id`).
   - `sync_memory()` mirrors append-only `events.jsonl` entries and curated
     Markdown profile summaries (`user_profile.md`, `persona_notes.md`) to and
     from a remote DeepSeek Harness state store.
   - `health_check()` verifies harness session connectivity and quota state.
"""


@dataclass(frozen=True)
class ExternalBridgeConfig:
    """Generic connection descriptor for a future external brain adapter."""

    bridge_name: str
    endpoint: str
    api_key: str = ""
    timeout_s: float = 30.0
    extra: dict[str, Any] = field(default_factory=dict)


@dataclass
class ExternalTurnRequest:
    """Normalized turn payload passed from the gateway to an external brain."""

    session_id: str
    transcript: str
    image_bytes: bytes | None = None
    image_mime_type: str = "image/jpeg"
    language: str | None = None
    persona_id: str = ""
    system_prompt: str | None = None
    memory_context: str = ""
    allow_need_photo: bool = True
    metadata: dict[str, Any] = field(default_factory=dict)


@dataclass
class ExternalTurnResponse:
    """Normalized turn response returned by an external brain adapter."""

    answer: str = ""
    need_photo: bool = False
    photo_question: str = ""
    pending_confirmation_id: str = ""
    end_conversation: bool = False
    tool_calls_trace: list[dict[str, Any]] = field(default_factory=list)
    latency_ms: int = 0
    model_name: str = ""
    raw_meta: dict[str, Any] = field(default_factory=dict)

    def to_engine_turn_result(
        self,
        *,
        transcript: str,
        engine_name: str = "external_bridge",
    ) -> EngineTurnResult:
        """Convert into the gateway's unified `EngineTurnResult` dataclass."""
        return EngineTurnResult(
            transcript=transcript,
            answer=self.answer,
            need_photo=self.need_photo,
            photo_question=self.photo_question,
            engine_name=engine_name,
            model_name=self.model_name,
            llm_latency_ms=self.latency_ms,
            end_conversation=self.end_conversation,
            raw_meta=dict(self.raw_meta),
            tool_calls_trace=list(self.tool_calls_trace),
            pending_confirmation_id=self.pending_confirmation_id,
        )


@dataclass(frozen=True)
class ExternalMemorySyncItem:
    """Single memory or event record exchanged via `sync_memory()`."""

    item_id: str
    kind: str  # e.g. "fact" | "preference" | "episode" | "visual" | "event"
    content: str
    tags: tuple[str, ...] = ()
    created_at: str = ""
    metadata: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True)
class ExternalBridgeHealth:
    """Structured health check result returned by `health_check()`."""

    ok: bool
    bridge_name: str
    latency_ms: int = 0
    detail: str = ""
    capabilities: dict[str, Any] = field(default_factory=dict)


class ExternalBrainBridge(ABC):
    """Abstract base contract for bridging external agent frameworks.

    Implementations (such as future AstrBot or DeepSeek Harness connectors)
    must implement `send_turn`, `sync_memory`, and `health_check` using async
    I/O so the FastAPI event loop is never blocked.
    """

    bridge_name: str = "external"

    @abstractmethod
    async def send_turn(
        self,
        request: ExternalTurnRequest,
        *,
        on_text_chunk: TextChunkCallback | None = None,
    ) -> ExternalTurnResponse:
        """Forward a conversational turn to the external brain and return its reply."""

    @abstractmethod
    async def sync_memory(
        self,
        items: list[ExternalMemorySyncItem],
        *,
        direction: str = "push",
        cursor: str = "",
    ) -> dict[str, Any]:
        """Synchronize long-term memories or event-log entries with the external brain.

        `direction` is typically `"push"`, `"pull"`, or `"bidirectional"`.
        """

    @abstractmethod
    async def health_check(self) -> ExternalBridgeHealth:
        """Probe external brain reachability and capabilities."""

    async def close(self) -> None:
        """Release any persistent network connections held by the bridge."""
        return None
