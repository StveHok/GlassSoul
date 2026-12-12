from __future__ import annotations

import time

import edge_tts

from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice


class EdgeTTSProvider(TTSProvider):
    """Microsoft Edge neural TTS provider returning compact MP3 audio bytes."""

    provider_name = "edge"

    def __init__(
        self,
        voice: str = "zh-CN-XiaoxiaoNeural",
        rate: str = "+5%",
        proxy: str = "",
    ) -> None:
        self.voice = voice
        self.rate = rate
        self.proxy = proxy.strip()

    async def synthesize(self, text: str) -> TTSResult:
        t0 = time.perf_counter()
        spoken = clean_text_for_voice(text)
        if not spoken:
            spoken = "好的。"

        kwargs: dict[str, str] = {
            "text": spoken,
            "voice": self.voice,
            "rate": self.rate,
        }
        if self.proxy:
            kwargs["proxy"] = self.proxy

        communicate = edge_tts.Communicate(**kwargs)
        chunks: list[bytes] = []
        async for chunk in communicate.stream():
            if chunk.get("type") == "audio" and chunk.get("data"):
                chunks.append(chunk["data"])

        audio_bytes = b"".join(chunks)
        if not audio_bytes:
            raise RuntimeError("edge-tts returned empty audio stream")

        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return TTSResult(
            audio_bytes=audio_bytes,
            mime_type="audio/mpeg",
            latency_ms=elapsed_ms,
            provider=self.provider_name,
        )
