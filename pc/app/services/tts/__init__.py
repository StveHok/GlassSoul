"""TTS provider abstractions and implementations."""

from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice
from app.services.tts.edge_tts_provider import EdgeTTSProvider
from app.services.tts.local_stubs import (
    GpuLocalTTSProvider,
    SherpaOnnxTTSProvider,
    create_tts_provider,
)
from app.services.tts.mimo_provider import MiMoTTSProvider

__all__ = [
    "TTSProvider",
    "TTSResult",
    "clean_text_for_voice",
    "EdgeTTSProvider",
    "MiMoTTSProvider",
    "SherpaOnnxTTSProvider",
    "GpuLocalTTSProvider",
    "create_tts_provider",
]
