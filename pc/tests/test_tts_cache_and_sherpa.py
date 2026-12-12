from __future__ import annotations

import io
import json
import math
import struct
import sys
import types
import wave
from dataclasses import dataclass
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import pytest

from app.config import Settings
from app.services.tts.azure_tts_provider import AzureTTSProvider
from app.services.tts.base import TTSProvider, TTSResult
from app.services.tts.cached_tts import CachedTTSProvider
from app.services.tts.edge_tts_provider import EdgeTTSProvider
from app.services.tts.local_stubs import (
    SherpaModelNotFoundError,
    SherpaOnnxTTSProvider,
    build_tts_cache_salt,
    create_tts_provider,
    wrap_with_tts_cache,
)


class _RecordingTTSProvider(TTSProvider):
    def __init__(
        self,
        name: str = "edge",
        *,
        mime_type: str = "audio/mpeg",
        latency_ms: int = 123,
        payload_prefix: bytes = b"AUDIO:",
        payload_pad: int = 0,
    ) -> None:
        self.provider_name = name
        self.mime_type = mime_type
        self.latency_ms = latency_ms
        self.payload_prefix = payload_prefix
        self.payload_pad = payload_pad
        self.calls: list[str] = []
        self.prewarm_count: int = 0
        self.close_count: int = 0

    async def synthesize(self, text: str) -> TTSResult:
        self.calls.append(text)
        body = self.payload_prefix + text.encode("utf-8") + (b"x" * self.payload_pad)
        return TTSResult(
            audio_bytes=body,
            mime_type=self.mime_type,
            latency_ms=self.latency_ms,
            provider=self.provider_name,
        )

    async def prewarm(self) -> None:
        self.prewarm_count += 1

    async def close(self) -> None:
        self.close_count += 1


@pytest.mark.asyncio
async def test_cached_tts_miss_then_hit_and_markdown_normalization(tmp_path: Path):
    inner = _RecordingTTSProvider("edge", latency_ms=240)
    cached = CachedTTSProvider(
        inner=inner,
        cache_dir=tmp_path / "tts_cache",
        cache_key_salt="zh-CN-XiaoxiaoNeural|+5%",
    )
    assert cached.inner is inner
    assert cached.provider_name == "edge"
    assert cached.cache_hits == 0
    assert cached.cache_misses == 0

    # First call: miss -> delegates to inner
    res1 = await cached.synthesize("梅尔三神装是蓝霸符、法爆、纳什。")
    assert len(inner.calls) == 1
    assert res1.latency_ms == 240
    assert res1.provider == "edge"
    assert res1.mime_type == "audio/mpeg"
    assert cached.cache_misses == 1
    assert cached.cache_hits == 0

    # Second call with identical text: hit in 0 ms, inner NOT called again
    res2 = await cached.synthesize("梅尔三神装是蓝霸符、法爆、纳什。")
    assert len(inner.calls) == 1
    assert res2.latency_ms == 0
    assert res2.provider == "edge"
    assert res2.mime_type == "audio/mpeg"
    assert res2.audio_bytes == res1.audio_bytes
    assert cached.cache_misses == 1
    assert cached.cache_hits == 1

    # Third call with Markdown decorations that normalize to the exact same spoken text -> hit!
    res3 = await cached.synthesize("**梅尔**三神装是`蓝霸符`、法爆、纳什。")
    assert len(inner.calls) == 1
    assert res3.latency_ms == 0
    assert res3.audio_bytes == res1.audio_bytes
    assert cached.cache_hits == 2


@pytest.mark.asyncio
async def test_cached_tts_salt_and_voice_invalidation(tmp_path: Path):
    cache_dir = tmp_path / "tts_cache"
    inner_a = _RecordingTTSProvider("edge", payload_prefix=b"VOICE_A:")
    cached_a = CachedTTSProvider(inner_a, cache_dir=cache_dir, cache_key_salt="edge|Xiaoxiao|+5%")

    res_a = await cached_a.synthesize("魔蕴最强。")
    assert len(inner_a.calls) == 1
    assert res_a.audio_bytes.startswith(b"VOICE_A:")

    # Different salt (e.g. switched voice or rate) sharing the same cache_dir MUST miss
    inner_b = _RecordingTTSProvider("edge", payload_prefix=b"VOICE_B:")
    cached_b = CachedTTSProvider(inner_b, cache_dir=cache_dir, cache_key_salt="edge|Yunxi|+5%")

    res_b = await cached_b.synthesize("魔蕴最强。")
    assert len(inner_b.calls) == 1
    assert res_b.audio_bytes.startswith(b"VOICE_B:")
    assert cached_b.cache_misses == 1
    assert cached_b.cache_hits == 0

    # Switching back to salt A still hits A's cached audio in 0 ms
    res_a2 = await cached_a.synthesize("魔蕴最强。")
    assert len(inner_a.calls) == 1
    assert res_a2.latency_ms == 0
    assert res_a2.audio_bytes.startswith(b"VOICE_A:")


@pytest.mark.asyncio
async def test_cached_tts_long_and_empty_text_bypass(tmp_path: Path):
    cache_dir = tmp_path / "tts_cache"
    inner = _RecordingTTSProvider("edge", latency_ms=99)
    cached = CachedTTSProvider(inner, cache_dir=cache_dir, max_text_len=160)

    long_text = "云" * 161
    r1 = await cached.synthesize(long_text)
    r2 = await cached.synthesize(long_text)
    assert len(inner.calls) == 2
    assert r1.latency_ms == 99
    assert r2.latency_ms == 99
    assert cached.cache_hits == 0
    assert cached.cache_misses == 0

    # Empty / whitespace-only text also bypasses cache cleanly
    await cached.synthesize("   ")
    await cached.synthesize("")
    assert len(inner.calls) == 4
    assert cached.current_cache_bytes() == 0

    # Exact boundary (160 chars) IS cached
    boundary_text = "顶" * 160
    b1 = await cached.synthesize(boundary_text)
    b2 = await cached.synthesize(boundary_text)
    assert len(inner.calls) == 5
    assert b1.latency_ms == 99
    assert b2.latency_ms == 0
    assert cached.cache_hits == 1


@pytest.mark.asyncio
async def test_cached_tts_corrupt_entries_self_heal(tmp_path: Path):
    cache_dir = tmp_path / "tts_cache"
    inner = _RecordingTTSProvider("edge", latency_ms=77)
    cached = CachedTTSProvider(inner, cache_dir=cache_dir, cache_key_salt="v1")

    text = "已切换到极速模式。"
    key = cached.cache_key_for(text)
    assert key is not None
    bin_path = cache_dir / f"{key}.bin"
    meta_path = cache_dir / f"{key}.json"

    # Seed valid entry
    first = await cached.synthesize(text)
    assert len(inner.calls) == 1
    assert bin_path.is_file() and meta_path.is_file()

    # Case 1: corrupt JSON metadata
    meta_path.write_text("{broken-json", encoding="utf-8")
    healed1 = await cached.synthesize(text)
    assert len(inner.calls) == 2
    assert healed1.audio_bytes == first.audio_bytes
    assert json.loads(meta_path.read_text(encoding="utf-8"))["mime_type"] == "audio/mpeg"
    # Verify healed entry hits immediately on next call
    hit1 = await cached.synthesize(text)
    assert len(inner.calls) == 2
    assert hit1.latency_ms == 0

    # Case 2: empty/truncated binary payload
    bin_path.write_bytes(b"")
    healed2 = await cached.synthesize(text)
    assert len(inner.calls) == 3
    assert healed2.audio_bytes == first.audio_bytes

    # Case 3: truncated binary (size mismatch vs metadata)
    bin_path.write_bytes(b"SHORT")
    healed3 = await cached.synthesize(text)
    assert len(inner.calls) == 4
    assert healed3.audio_bytes == first.audio_bytes

    # Case 4: orphaned metadata with missing .bin
    bin_path.unlink()
    healed4 = await cached.synthesize(text)
    assert len(inner.calls) == 5
    assert healed4.audio_bytes == first.audio_bytes
    assert (await cached.synthesize(text)).latency_ms == 0


@pytest.mark.asyncio
async def test_cached_tts_lru_eviction_by_mtime(tmp_path: Path):
    cache_dir = tmp_path / "tts_cache"
    # Each entry: ~200 B audio + ~65 B json ~= 265 B. Cap at 600 B -> holds 2 entries, evicts 3rd.
    inner = _RecordingTTSProvider("edge", latency_ms=50, payload_pad=190)
    cached = CachedTTSProvider(inner, cache_dir=cache_dir, max_bytes=600)

    await cached.synthesize("条目A")
    await cached.synthesize("条目B")
    assert len(inner.calls) == 2
    assert cached.current_cache_bytes() <= 600

    # Access 条目A so A becomes MRU and 条目B becomes LRU
    hit_a = await cached.synthesize("条目A")
    assert hit_a.latency_ms == 0
    assert len(inner.calls) == 2

    # Insert 条目C -> must evict 条目B (oldest mtime), keeping 条目A and 条目C
    await cached.synthesize("条目C")
    assert len(inner.calls) == 3
    assert cached.current_cache_bytes() <= 600

    key_a = cached.cache_key_for("条目A")
    key_b = cached.cache_key_for("条目B")
    key_c = cached.cache_key_for("条目C")
    assert key_a and key_b and key_c
    assert (cache_dir / f"{key_a}.bin").is_file()
    assert not (cache_dir / f"{key_b}.bin").exists()
    assert not (cache_dir / f"{key_b}.json").exists()
    assert (cache_dir / f"{key_c}.bin").is_file()

    # A and C still hit in 0 ms
    assert (await cached.synthesize("条目A")).latency_ms == 0
    assert (await cached.synthesize("条目C")).latency_ms == 0
    assert len(inner.calls) == 3

    # B must recompute via inner
    recomputed_b = await cached.synthesize("条目B")
    assert recomputed_b.latency_ms == 50
    assert len(inner.calls) == 4


@pytest.mark.asyncio
async def test_cached_tts_prewarm_and_close_delegation(tmp_path: Path):
    inner = _RecordingTTSProvider("azure", mime_type="audio/mpeg")
    cached = CachedTTSProvider(inner, cache_dir=tmp_path / "tts_cache")

    await cached.prewarm()
    await cached.close()
    assert inner.prewarm_count == 1
    assert inner.close_count == 1


def test_wrap_with_tts_cache_and_salt_invalidation(tmp_path: Path):
    settings_off = SimpleNamespace(
        tts_cache_enabled=False,
        data_path=tmp_path / "data",
        edge_tts_voice="zh-CN-XiaoxiaoNeural",
        edge_tts_rate="+5%",
        azure_tts_voice="zh-CN-XiaoxiaoNeural",
        azure_tts_rate="+5%",
        azure_tts_format="audio-24khz-48kbitrate-mono-mp3",
    )
    edge = EdgeTTSProvider(voice="zh-CN-XiaoxiaoNeural", rate="+5%")
    assert wrap_with_tts_cache(edge, settings_off) is edge  # type: ignore[arg-type]

    settings_on = SimpleNamespace(**{**settings_off.__dict__, "tts_cache_enabled": True})
    wrapped = wrap_with_tts_cache(edge, settings_on)  # type: ignore[arg-type]
    assert isinstance(wrapped, CachedTTSProvider)
    assert wrapped.inner is edge
    assert wrapped.cache_dir == tmp_path / "data" / "tts_cache"
    # Idempotent: wrapping an already-wrapped provider returns the same instance
    assert wrap_with_tts_cache(wrapped, settings_on) is wrapped  # type: ignore[arg-type]

    # Voice / rate / format changes produce distinct salts
    edge_v2 = EdgeTTSProvider(voice="zh-CN-YunxiNeural", rate="+5%")
    edge_r2 = EdgeTTSProvider(voice="zh-CN-XiaoxiaoNeural", rate="+15%")
    s_edge1 = build_tts_cache_salt(edge, settings_on)  # type: ignore[arg-type]
    s_edge2 = build_tts_cache_salt(edge_v2, settings_on)  # type: ignore[arg-type]
    s_edge3 = build_tts_cache_salt(edge_r2, settings_on)  # type: ignore[arg-type]
    assert len({s_edge1, s_edge2, s_edge3}) == 3

    az1 = AzureTTSProvider(
        api_key="k",
        region="eastasia",
        voice="zh-CN-XiaoxiaoNeural",
        rate="+5%",
        output_format="audio-24khz-48kbitrate-mono-mp3",
    )
    az2 = AzureTTSProvider(
        api_key="k",
        region="eastasia",
        voice="zh-CN-XiaoxiaoNeural",
        rate="+5%",
        output_format="riff-24khz-16bit-mono-pcm",
    )
    assert build_tts_cache_salt(az1, settings_on) != build_tts_cache_salt(az2, settings_on)  # type: ignore[arg-type]

    # create_tts_provider keeps backward compatibility returning unwrapped instances by default
    base_settings = Settings(_env_file=None, tts_provider="edge", data_dir=str(tmp_path / "data"))
    assert isinstance(create_tts_provider(base_settings), EdgeTTSProvider)


@pytest.mark.asyncio
async def test_sherpa_onnx_missing_model_raises_clear_error(tmp_path: Path):
    # Case 1: non-existent directory
    p_missing = SherpaOnnxTTSProvider(model_dir=tmp_path / "does_not_exist")
    assert p_missing.is_loaded is False
    # prewarm is a safe no-op when model files are not yet installed
    await p_missing.prewarm()
    assert p_missing.is_loaded is False

    with pytest.raises(FileNotFoundError, match=r"Sherpa-ONNX TTS model files not found") as exc_info:
        await p_missing.synthesize("你好")
    assert isinstance(exc_info.value, SherpaModelNotFoundError)
    assert isinstance(exc_info.value, RuntimeError)
    assert isinstance(exc_info.value, NotImplementedError)

    # Case 2: empty directory (no .onnx / tokens.txt)
    empty_dir = tmp_path / "empty_sherpa"
    empty_dir.mkdir()
    p_empty = SherpaOnnxTTSProvider(model_dir=empty_dir)
    with pytest.raises((FileNotFoundError, RuntimeError), match="TTS_PROVIDER=edge"):
        await p_empty.synthesize("你好")


def _install_fake_sherpa_onnx(
    monkeypatch: pytest.MonkeyPatch,
    *,
    sample_rate: int = 22050,
    samples: list[float] | None = None,
) -> dict[str, Any]:
    """Install a lightweight mocked `sherpa_onnx` module capturing OfflineTts configs."""
    recorded: dict[str, Any] = {"configs": [], "generate_calls": []}

    @dataclass
    class _FakeAudio:
        samples: list[float]
        sample_rate: int

    class _FakeCfg:
        def __init__(self, **kwargs: Any) -> None:
            for k, v in kwargs.items():
                setattr(self, k, v)
            self._kwargs = kwargs

        def validate(self) -> bool:
            return True

    class _FakeOfflineTts:
        def __init__(self, config: Any) -> None:
            recorded["configs"].append(config)

        def generate(self, text: str, sid: int = 0, speed: float = 1.0) -> _FakeAudio:
            recorded["generate_calls"].append({"text": text, "sid": sid, "speed": speed})
            if samples is not None:
                out = samples
            else:
                out = [
                    0.5 * math.sin(2.0 * math.pi * 440.0 * i / sample_rate)
                    for i in range(sample_rate // 10)
                ]
            return _FakeAudio(samples=out, sample_rate=sample_rate)

    fake_mod = types.ModuleType("sherpa_onnx")
    fake_mod.OfflineTts = _FakeOfflineTts  # type: ignore[attr-defined]
    fake_mod.OfflineTtsConfig = _FakeCfg  # type: ignore[attr-defined]
    fake_mod.OfflineTtsModelConfig = _FakeCfg  # type: ignore[attr-defined]
    fake_mod.OfflineTtsMatchaModelConfig = _FakeCfg  # type: ignore[attr-defined]
    fake_mod.OfflineTtsVitsModelConfig = _FakeCfg  # type: ignore[attr-defined]
    fake_mod.OfflineTtsKokoroModelConfig = _FakeCfg  # type: ignore[attr-defined]
    monkeypatch.setitem(sys.modules, "sherpa_onnx", fake_mod)
    return recorded


def _assert_valid_pcm16_wav(wav_bytes: bytes, *, expected_sr: int, expected_frames: int) -> None:
    assert wav_bytes[:4] == b"RIFF"
    with wave.open(io.BytesIO(wav_bytes), "rb") as wf:
        assert wf.getnchannels() == 1
        assert wf.getsampwidth() == 2
        assert wf.getframerate() == expected_sr
        assert wf.getnframes() == expected_frames
        raw = wf.readframes(expected_frames)
        unpacked = struct.unpack(f"<{expected_frames}h", raw)
        assert any(abs(v) > 1000 for v in unpacked)


@pytest.mark.asyncio
async def test_sherpa_onnx_matcha_vocos_autodetect_and_wav_output(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    # Nested directory layout: model_dir/matcha-icefall-zh-baker/ + sibling vocos in model_dir
    base = tmp_path / "sherpa-matcha"
    sub = base / "matcha-icefall-zh-baker"
    sub.mkdir(parents=True)
    (sub / "model-steps-3.onnx").write_bytes(b"onnx")
    (sub / "tokens.txt").write_text("a 0\n", encoding="utf-8")
    (sub / "lexicon.txt").write_text("你好 n i3 h ao3\n", encoding="utf-8")
    (sub / "phone.fst").write_bytes(b"fst")
    (sub / "date.fst").write_bytes(b"fst")
    (sub / "number.fst").write_bytes(b"fst")
    (base / "vocos-22khz-univ.onnx").write_bytes(b"vocos")

    recorded = _install_fake_sherpa_onnx(monkeypatch, sample_rate=22050)
    provider = SherpaOnnxTTSProvider(model_dir=base, num_threads=3, speaker_id=1, speed=1.1)

    res = await provider.synthesize("**梅尔**三神装。")
    assert provider.is_loaded is True
    assert provider.model_kind == "matcha"
    assert res.provider == "sherpa_onnx"
    assert res.mime_type == "audio/wav"
    assert res.latency_ms >= 0
    _assert_valid_pcm16_wav(res.audio_bytes, expected_sr=22050, expected_frames=2205)

    # Engine is cached lazily (only initialized once across calls)
    await provider.synthesize("第二句。")
    assert len(recorded["configs"]) == 1
    cfg = recorded["configs"][0]
    assert cfg.model.provider == "cpu"
    assert cfg.model.num_threads == 3
    assert cfg.model.matcha.acoustic_model.endswith("model-steps-3.onnx")
    assert cfg.model.matcha.vocoder.endswith("vocos-22khz-univ.onnx")
    assert "phone.fst" in cfg.rule_fsts
    assert recorded["generate_calls"][0] == {"text": "梅尔三神装。", "sid": 1, "speed": 1.1}

    await provider.close()
    assert provider.is_loaded is False


@pytest.mark.asyncio
async def test_sherpa_onnx_vits_and_kokoro_autodetect(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    # 1. VITS layout
    vits_dir = tmp_path / "sherpa-vits"
    vits_dir.mkdir()
    (vits_dir / "vits-zh.onnx").write_bytes(b"onnx")
    (vits_dir / "tokens.txt").write_text("a 0\n", encoding="utf-8")

    rec_vits = _install_fake_sherpa_onnx(monkeypatch, sample_rate=16000)
    p_vits = SherpaOnnxTTSProvider(model_dir=vits_dir)
    await p_vits.prewarm()
    assert p_vits.is_loaded is True
    assert p_vits.model_kind == "vits"
    res_vits = await p_vits.synthesize("测试VITS。")
    _assert_valid_pcm16_wav(res_vits.audio_bytes, expected_sr=16000, expected_frames=1600)
    assert rec_vits["configs"][0].model.vits.model.endswith("vits-zh.onnx")
    await p_vits.close()

    # 2. Kokoro layout
    kokoro_dir = tmp_path / "sherpa-kokoro"
    kokoro_dir.mkdir()
    (kokoro_dir / "model.onnx").write_bytes(b"onnx")
    (kokoro_dir / "voices.bin").write_bytes(b"voices")
    (kokoro_dir / "tokens.txt").write_text("a 0\n", encoding="utf-8")
    (kokoro_dir / "lexicon-zh.txt").write_text("x y\n", encoding="utf-8")
    (kokoro_dir / "lexicon-us-en.txt").write_text("a b\n", encoding="utf-8")

    rec_kokoro = _install_fake_sherpa_onnx(monkeypatch, sample_rate=24000)
    p_kokoro = SherpaOnnxTTSProvider(model_dir=kokoro_dir)
    res_kokoro = await p_kokoro.synthesize("测试Kokoro。")
    assert p_kokoro.model_kind == "kokoro"
    _assert_valid_pcm16_wav(res_kokoro.audio_bytes, expected_sr=24000, expected_frames=2400)
    kokoro_cfg = rec_kokoro["configs"][0].model.kokoro
    assert kokoro_cfg.model.endswith("model.onnx")
    assert kokoro_cfg.voices.endswith("voices.bin")
    assert "lexicon-zh.txt" in kokoro_cfg.lexicon and "lexicon-us-en.txt" in kokoro_cfg.lexicon
    await p_kokoro.close()


@pytest.mark.asyncio
async def test_sherpa_onnx_empty_audio_raises_runtime_error(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    vits_dir = tmp_path / "sherpa-empty-out"
    vits_dir.mkdir()
    (vits_dir / "model.onnx").write_bytes(b"onnx")
    (vits_dir / "tokens.txt").write_text("a 0\n", encoding="utf-8")

    _install_fake_sherpa_onnx(monkeypatch, sample_rate=22050, samples=[])
    provider = SherpaOnnxTTSProvider(model_dir=vits_dir)
    with pytest.raises(RuntimeError, match="empty audio"):
        await provider.synthesize("空音频测试")
