from __future__ import annotations

import io
import math
import struct
import wave
from pathlib import Path
from typing import Any

import pytest
from fastapi.testclient import TestClient
from PIL import Image

from app.config import Settings
from app.main import create_app
from app.services.asr import ASRResult
from app.services.engines.base import EngineTurnResult, LLMEngine, ToolExecutorFn
from app.services.tts.base import TTSProvider, TTSResult


def make_wav_bytes(duration_s: float = 0.5, sample_rate: int = 16000) -> bytes:
    n = int(duration_s * sample_rate)
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        samples = bytearray()
        for i in range(n):
            val = int(3000 * math.sin(2 * math.pi * 300 * (i / sample_rate)))
            samples.extend(struct.pack("<h", val))
        wf.writeframes(bytes(samples))
    return buf.getvalue()


def make_jpeg_bytes(width: int = 576, height: int = 432) -> bytes:
    img = Image.new("RGB", (width, height), color=(240, 180, 50))
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=80)
    return buf.getvalue()


class FakeASR:
    def __init__(self, transcript: str = "明天北京天气怎么样", latency_ms: int = 120) -> None:
        self.transcript = transcript
        self.latency_ms = latency_ms
        self.is_loaded = True
        self.calls: list[dict[str, Any]] = []

    async def warmup(self) -> int:
        self.is_loaded = True
        return 10

    async def transcribe(self, audio_bytes: bytes, language: str | None = None) -> ASRResult:
        self.calls.append({"size": len(audio_bytes), "language": language})
        return ASRResult(text=self.transcript, language=language or "zh", latency_ms=self.latency_ms)


class FakeEngine(LLMEngine):
    def __init__(
        self,
        engine_name: str,
        model_name: str,
        *,
        native_audio: bool = False,
        vision: bool = True,
        tool_calling: bool = False,
        answer: str = "这是一个测试回答。",
        need_photo: bool = False,
        photo_question: str = "请看一下眼前物体",
        transcript_for_audio: str = "这是原生音频识别结果",
        llm_latency_ms: int = 250,
    ) -> None:
        self.engine_name = engine_name
        self._model_name = model_name
        self._native_audio = native_audio
        self._vision = vision
        self._tool_calling = tool_calling
        self.answer = answer
        self.need_photo = need_photo
        self.photo_question = photo_question
        self.transcript_for_audio = transcript_for_audio
        self.llm_latency_ms = llm_latency_ms
        self.text_calls: list[dict[str, Any]] = []
        self.audio_calls: list[dict[str, Any]] = []
        self.photo_calls: list[dict[str, Any]] = []

    @property
    def supports_native_audio(self) -> bool:
        return self._native_audio

    @property
    def supports_vision(self) -> bool:
        return self._vision

    @property
    def supports_tool_calling(self) -> bool:
        return self._tool_calling

    @property
    def active_model(self) -> str:
        return self._model_name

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
        self.text_calls.append(
            {
                "session_id": session_id,
                "transcript": transcript,
                "image_path": image_path,
                "has_image": image_bytes is not None,
                "language": language,
                "instructions": instructions,
                "allow_need_photo": allow_need_photo,
                "system_prompt": system_prompt,
                "tools": tools,
            }
        )
        if self.need_photo and allow_need_photo and image_bytes is None:
            return EngineTurnResult(
                transcript=transcript,
                answer="",
                need_photo=True,
                photo_question=self.photo_question,
                engine_name=self.engine_name,
                model_name=self.active_model,
                llm_latency_ms=self.llm_latency_ms,
            )
        return EngineTurnResult(
            transcript=transcript,
            answer=self.answer,
            need_photo=False,
            engine_name=self.engine_name,
            model_name=self.active_model,
            llm_latency_ms=self.llm_latency_ms,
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
        self.audio_calls.append(
            {
                "session_id": session_id,
                "audio_len": len(audio_bytes),
                "has_image": image_bytes is not None,
                "language": language,
                "instructions": instructions,
            }
        )
        if self.need_photo and allow_need_photo and image_bytes is None:
            return EngineTurnResult(
                transcript=self.transcript_for_audio,
                answer="",
                need_photo=True,
                photo_question=self.photo_question,
                engine_name=self.engine_name,
                model_name=self.active_model,
                llm_latency_ms=self.llm_latency_ms,
            )
        return EngineTurnResult(
            transcript=self.transcript_for_audio,
            answer=self.answer,
            need_photo=False,
            engine_name=self.engine_name,
            model_name=self.active_model,
            llm_latency_ms=self.llm_latency_ms,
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
        self.photo_calls.append(
            {
                "session_id": session_id,
                "transcript": transcript,
                "photo_question": photo_question,
                "image_path": image_path,
                "image_len": len(image_bytes),
            }
        )
        return EngineTurnResult(
            transcript=transcript,
            answer=f"照片分析完成：{self.answer}",
            need_photo=False,
            engine_name=self.engine_name,
            model_name=self.active_model,
            llm_latency_ms=self.llm_latency_ms,
        )


class FakeTTSProvider(TTSProvider):
    provider_name = "edge"

    def __init__(self, latency_ms: int = 85) -> None:
        self.latency_ms = latency_ms
        self.calls: list[str] = []

    async def synthesize(self, text: str) -> TTSResult:
        self.calls.append(text)
        # Minimal MP3-like bytes for unit tests
        return TTSResult(
            audio_bytes=b"ID3\x03\x00\x00\x00\x00\x00\x00\xff\xfb\x90\x00FAKE_MP3_DATA",
            mime_type="audio/mpeg",
            latency_ms=self.latency_ms,
            provider=self.provider_name,
        )


@pytest.fixture
def make_test_app(tmp_path: Path):
    def _factory(
        *,
        token: str = "secret-test-token",
        active_engine: str = "agy",
        pending_turn_ttl_s: int = 120,
        asr: FakeASR | None = None,
        agy_engine: FakeEngine | None = None,
        openai_engine: FakeEngine | None = None,
        tts: FakeTTSProvider | None = None,
    ):
        settings = Settings(
            _env_file=None,
            gateway_token=token,
            active_engine=active_engine,  # type: ignore[arg-type]
            data_dir=str(tmp_path / "data"),
            pending_turn_ttl_s=pending_turn_ttl_s,
            mdns_enabled=False,
        )
        fake_asr = asr or FakeASR()
        fake_agy = agy_engine or FakeEngine("agy", "gemini-4-hydrogen-low", native_audio=False)
        fake_openai = openai_engine or FakeEngine(
            "openai_compat", "deepseek-chat", native_audio=False, vision=False, tool_calling=True
        )
        fake_tts = tts or FakeTTSProvider()
        app = create_app(
            settings=settings,
            asr=fake_asr,  # type: ignore[arg-type]
            agy_engine=fake_agy,
            openai_engine=fake_openai,
            tts_provider=fake_tts,
            env_path=tmp_path / ".env",
        )
        client = TestClient(app)
        return client, app, {
            "asr": fake_asr,
            "agy": fake_agy,
            "openai": fake_openai,
            "tts": fake_tts,
            "env_path": tmp_path / ".env",
        }

    return _factory
