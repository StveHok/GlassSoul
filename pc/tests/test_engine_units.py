from __future__ import annotations

import json
from pathlib import Path
from unittest.mock import AsyncMock, MagicMock, patch

import pytest

from app.config import Settings, ensure_env_file, save_settings_to_env
from app.services.engines.agy_engine import (
    AgyEngine,
    parse_agy_json_output,
    parse_need_photo_marker,
)
from app.services.engines.base import EngineTurnResult, LLMEngine
from app.services.tts.base import clean_text_for_voice
from app.services.tts.local_stubs import (
    GpuLocalTTSProvider,
    SherpaOnnxTTSProvider,
    create_tts_provider,
)
from tests.conftest import make_jpeg_bytes


def test_parse_agy_json_real_schema():
    sample = (
        '{"conversation_id":"e621480c-c1cf-48e4-97a1-ba24dc2b49dc",'
        '"status":"SUCCESS","response":"你好！请问有什么我可以帮您的？\\n",'
        '"duration_seconds":2.6749989,"num_turns":1,'
        '"usage":{"input_tokens":16752,"output_tokens":31,"total_tokens":16783}}'
    )
    parsed = parse_agy_json_output(sample)
    assert parsed["conversation_id"] == "e621480c-c1cf-48e4-97a1-ba24dc2b49dc"
    assert parsed["status"] == "SUCCESS"
    assert "你好" in parsed["response"]

    # Also tolerates non-JSON warning line before JSON
    noisy = "Warning: some cli notice\n" + sample
    assert parse_agy_json_output(noisy)["conversation_id"] == "e621480c-c1cf-48e4-97a1-ba24dc2b49dc"


def test_parse_need_photo_marker():
    ok, q = parse_need_photo_marker("[NEED_PHOTO] 查看面前屏幕上的报错", "fallback")
    assert ok is True
    assert q == "查看面前屏幕上的报错"

    ok2, q2 = parse_need_photo_marker("  [need_photo]  ", "fallback")
    assert ok2 is True
    assert q2 == "fallback"

    ok3, _ = parse_need_photo_marker("今天天气晴朗。", "fallback")
    assert ok3 is False


def test_clean_text_for_voice():
    raw = "## 标题\n**高通** `AR1` 见 [官网](https://example.com) https://foo.bar\n```python\nprint(1)\n```\n- 第一点\n* 第二点"
    cleaned = clean_text_for_voice(raw)
    assert "**" not in cleaned
    assert "`" not in cleaned
    assert "https://" not in cleaned
    assert "print(1)" not in cleaned
    assert "高通" in cleaned
    assert "官网" in cleaned


@pytest.mark.asyncio
async def test_agy_engine_subprocess_and_conversation_continuity(tmp_path: Path):
    settings = Settings(
        _env_file=None,
        agy_transport="cli",
        agy_model="gemini-4-hydrogen-low",
        agy_effort="low",
    )
    engine = AgyEngine(settings)
    assert engine.supports_vision is True
    assert engine.supports_tool_calling is False

    recorded_cmds: list[tuple[str, ...]] = []

    def _make_proc(payload: dict, rc: int = 0):
        proc = MagicMock()
        proc.returncode = rc
        proc.communicate = AsyncMock(return_value=(json.dumps(payload).encode("utf-8"), b""))
        proc.kill = MagicMock()
        return proc

    responses = [
        _make_proc({"conversation_id": "conv-111", "status": "SUCCESS", "response": "**你好**，我是助手。"}),
        _make_proc({"conversation_id": "conv-111", "status": "SUCCESS", "response": "这张图里有黄色背景。"}),
    ]

    async def fake_exec(*cmd, **kwargs):
        recorded_cmds.append(cmd)
        return responses.pop(0)

    with patch("asyncio.create_subprocess_exec", side_effect=fake_exec):
        r1 = await engine.run_text_turn("sess-1", "你好", system_prompt="你是大肥鱼。")
        assert r1.answer == "你好，我是助手。"
        assert r1.need_photo is False
        assert r1.tool_calls_trace == []
        assert r1.pending_confirmation_id == ""
        assert r1.visual_memory_saved is False
        assert engine.get_conversation_id("sess-1") == "conv-111"
        assert "--model" in recorded_cmds[0]
        assert "gemini-4-hydrogen-low" in recorded_cmds[0]
        assert "--disable-slash-commands" in recorded_cmds[0]
        assert "--conversation" not in recorded_cmds[0]

        img_path = tmp_path / "snap.jpg"
        img_bytes = make_jpeg_bytes()
        img_path.write_bytes(img_bytes)

        r2 = await engine.run_photo_turn(
            "sess-1",
            "看看这是什么",
            "看看物体",
            image_path=img_path,
            image_bytes=img_bytes,
        )
        assert "黄色背景" in r2.answer
        assert "--conversation" in recorded_cmds[1]
        assert "conv-111" in recorded_cmds[1]
        assert "--dangerously-skip-permissions" in recorded_cmds[1]
        assert "--add-dir" in recorded_cmds[1]


@pytest.mark.asyncio
async def test_local_tts_stubs_and_factory():
    s_edge = Settings(_env_file=None, tts_provider="edge")
    assert create_tts_provider(s_edge).provider_name == "edge"

    s_sherpa = Settings(_env_file=None, tts_provider="sherpa_onnx")
    sherpa = create_tts_provider(s_sherpa)
    assert isinstance(sherpa, SherpaOnnxTTSProvider)
    with pytest.raises(NotImplementedError):
        await sherpa.synthesize("hello")

    s_gpu = Settings(_env_file=None, tts_provider="gpu_local")
    gpu = create_tts_provider(s_gpu)
    assert isinstance(gpu, GpuLocalTTSProvider)
    with pytest.raises(NotImplementedError):
        await gpu.synthesize("hello")
    await gpu.close()


def test_phase1_config_and_engine_contracts(tmp_path: Path):
    s = Settings(_env_file=None)
    assert s.active_engine == "agy"
    assert s.active_model == "gemini-4-hydrogen-low"
    assert s.openai_base_url == "https://api.deepseek.com/v1"
    assert s.openai_model == "deepseek-chat"
    assert s.openai_supports_vision is False
    assert s.vision_fallback_engine == "agy"
    assert s.vision_fallback_mode == "direct_persona"
    assert s.breezeblue_voice_id == ""
    assert s.breezeblue_model_id == "breeze-tts-2"
    assert s.custom_tts_format == "openai_speech"
    assert s.active_persona_id == "dafeiyu"
    assert s.memory_enabled is True
    assert s.memory_auto_extract is True
    assert s.pc_agent_enabled is True
    assert s.pc_agent_allow_public is False
    assert s.host == "127.0.0.1"
    assert s.pc_agent_confirm_ttl_s == 120

    s_oai = Settings(
        _env_file=None,
        active_engine="openai_compat",
        openai_model="qwen-plus",
        tts_provider="breezeblue",
        breezeblue_voice_id="voice_demo",
    )
    assert s_oai.active_model == "qwen-plus"
    assert s_oai.active_tts_detail == "voice_demo (breeze-tts-2)"

    s_custom = Settings(_env_file=None, tts_provider="custom_http", custom_tts_voice="myvoice")
    assert s_custom.active_tts_detail == "openai_speech:myvoice"

    env_file = tmp_path / ".env"
    ensure_env_file(env_file)
    created = env_file.read_text(encoding="utf-8")
    assert "ACTIVE_ENGINE=agy" in created
    assert "OPENAI_MODEL=deepseek-chat" in created
    assert "BREEZEBLUE_VOICE_ID=" in created.splitlines()
    assert "ACTIVE_PERSONA_ID=dafeiyu" in created
    assert "GEMINI_API_KEY" not in created
    assert "TFT_MODE_ENABLED" not in created

    s_oai.pc_agent_allow_public = False
    s_oai.weather_default_city = "Shanghai"
    save_settings_to_env(s_oai, env_file)
    saved = env_file.read_text(encoding="utf-8")
    assert "ACTIVE_ENGINE=openai_compat" in saved
    assert "OPENAI_MODEL=qwen-plus" in saved
    assert "TTS_PROVIDER=breezeblue" in saved
    assert "PC_AGENT_ALLOW_PUBLIC=false" in saved
    assert "WEATHER_DEFAULT_CITY=Shanghai" in saved

    # EngineTurnResult optional fields default cleanly and do not share mutable lists
    r1 = EngineTurnResult(transcript="hi", answer="hello")
    r2 = EngineTurnResult(transcript="hi2", answer="hello2")
    r1.tool_calls_trace.append({"name": "get_weather"})
    assert r2.tool_calls_trace == []
    assert r1.pending_confirmation_id == ""
    assert r1.visual_memory_saved is False


@pytest.mark.asyncio
async def test_llm_engine_stream_bridge_backward_compatible(tmp_path: Path):
    """A minimal subclass omitting new optional kwargs still works with run_*_turn_stream."""

    class LegacyMinimalEngine(LLMEngine):
        engine_name = "legacy"

        @property
        def active_model(self) -> str:
            return "legacy-1"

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
        ) -> EngineTurnResult:
            return EngineTurnResult(transcript=transcript, answer="收到。")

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
        ) -> EngineTurnResult:
            return EngineTurnResult(transcript=transcript, answer="看图收到。")

    eng = LegacyMinimalEngine()
    assert eng.supports_vision is True
    assert eng.supports_tool_calling is False
    chunks: list[str] = []
    res = await eng.run_text_turn_stream("s1", "你好", on_text_chunk=chunks.append)
    assert res.answer == "收到。"
    assert chunks == ["收到。"]
