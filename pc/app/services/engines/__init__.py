"""Pluggable LLM engine abstractions and implementations (agy ACP/CLI, OpenAI-compatible, vision fallback, external bridges)."""

from app.services.engines.agy_engine import (
    AgyEngine,
    format_tools_for_agy_prompt,
    parse_need_photo_marker,
    parse_tool_call_marker,
)
from app.services.engines.base import (
    EngineTurnResult,
    LLMEngine,
    TextChunkCallback,
    ToolExecutorFn,
    invoke_text_chunk,
)
from app.services.engines.external_bridge import (
    ExternalBrainBridge,
    ExternalBridgeConfig,
    ExternalBridgeHealth,
    ExternalMemorySyncItem,
    ExternalTurnRequest,
    ExternalTurnResponse,
)
from app.services.engines.openai_compat_engine import OpenAICompatibleEngine
from app.services.engines.vision_fallback import (
    VisionFallbackCoordinator,
    parse_visual_memory_caption,
)

__all__ = [
    "EngineTurnResult",
    "LLMEngine",
    "AgyEngine",
    "OpenAICompatibleEngine",
    "VisionFallbackCoordinator",
    "ExternalBrainBridge",
    "ExternalBridgeConfig",
    "ExternalBridgeHealth",
    "ExternalMemorySyncItem",
    "ExternalTurnRequest",
    "ExternalTurnResponse",
    "TextChunkCallback",
    "ToolExecutorFn",
    "invoke_text_chunk",
    "parse_need_photo_marker",
    "parse_tool_call_marker",
    "format_tools_for_agy_prompt",
    "parse_visual_memory_caption",
]
