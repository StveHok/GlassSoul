from __future__ import annotations

import io
import os
import wave

import numpy as np
import pytest

from app.config import Settings
from app.services.asr import (
    FasterWhisperASR,
    decode_wav_to_float32_16k,
    normalize_whisper_language,
)
from app.services.tts.edge_tts_provider import EdgeTTSProvider
from tests.conftest import make_wav_bytes


def _mp3_to_wav_16k_mono(mp3_bytes: bytes) -> bytes:
    """Decode edge-tts MP3 into 16kHz mono s16le WAV via PyAV (bundled with faster-whisper)."""
    import av  # type: ignore

    container = av.open(io.BytesIO(mp3_bytes))
    resampler = av.audio.resampler.AudioResampler(format="s16", layout="mono", rate=16000)
    chunks: list[bytes] = []
    for frame in container.decode(audio=0):
        for out in resampler.resample(frame):
            chunks.append(out.to_ndarray().astype(np.int16).tobytes())
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(16000)
        wf.writeframes(b"".join(chunks))
    return buf.getvalue()


def test_decode_wav_to_float32_16k():
    wav_16k = make_wav_bytes(duration_s=0.5, sample_rate=16000)
    arr = decode_wav_to_float32_16k(wav_16k)
    assert arr is not None
    assert arr.dtype == np.float32
    assert arr.shape == (8000,)

    wav_48k = make_wav_bytes(duration_s=0.5, sample_rate=48000)
    arr_resampled = decode_wav_to_float32_16k(wav_48k)
    assert arr_resampled is not None
    assert abs(arr_resampled.shape[0] - 8000) <= 2


@pytest.mark.parametrize(
    ("raw", "expected"),
    [
        ("Chinese", "zh"),
        ("chinese", "zh"),
        ("中文", "zh"),
        ("普通话", "zh"),
        ("Mandarin", "zh"),
        ("zh_CN", "zh"),
        ("zh-CN", "zh"),
        ("zh-Hans", "zh"),
        ("Cantonese", "yue"),
        ("粤语", "yue"),
        ("English", "en"),
        ("英文", "en"),
        ("en_US", "en"),
        ("en-GB", "en"),
        ("German", "de"),
        ("德语", "de"),
        ("Japanese", "ja"),
        ("日语", "ja"),
        ("Korean", "ko"),
        ("French", "fr"),
        ("Spanish", "es"),
        ("auto", None),
        ("自动", None),
        ("", None),
        (None, None),
        ("Klingon", None),
        ("not-a-real-language-xyz", None),
    ],
)
def test_normalize_whisper_language(raw: str | None, expected: str | None):
    assert normalize_whisper_language(raw) == expected


@pytest.mark.skipif(
    os.getenv("GLASSSOUL_LIVE_TESTS") != "1",
    reason="Opt in to the external Edge TTS service and Whisper model download with GLASSSOUL_LIVE_TESTS=1",
)
@pytest.mark.asyncio
async def test_real_edge_tts_and_faster_whisper_smoke():
    """Real end-to-end smoke test: edge-tts -> 16kHz WAV -> faster-whisper (CPU int8 small)."""
    tts = EdgeTTSProvider(voice="zh-CN-XiaoxiaoNeural", rate="+0%")
    tts_res = await tts.synthesize("你好，小米眼镜。")

    assert tts_res.mime_type == "audio/mpeg"
    assert len(tts_res.audio_bytes) > 1000
    assert tts_res.latency_ms >= 0

    wav_bytes = _mp3_to_wav_16k_mono(tts_res.audio_bytes)
    assert len(wav_bytes) > 4000

    settings = Settings(
        _env_file=None,
        whisper_model="small",
        whisper_device="cpu",
        whisper_compute_type="int8",
    )
    asr = FasterWhisperASR(settings)
    assert asr.is_loaded is False

    # Pass free-text "Chinese" (matches Android AiSettings free-text input)
    asr_res = await asr.transcribe(wav_bytes, language="Chinese")
    assert asr.is_loaded is True
    assert asr_res.latency_ms >= 0
    assert len(asr_res.text) > 0
    # Verify real Chinese speech recognition accuracy on the synthesized prompt
    assert any(tok in asr_res.text for tok in ("你好", "小米", "眼镜"))

    # Unrecognized free-text language safely falls back to auto-detect without raising ValueError
    asr_auto = await asr.transcribe(wav_bytes, language="UnknownDialect")
    assert len(asr_auto.text) > 0


def test_normalize_quiet_audio():
    import numpy as np
    from app.services.asr import normalize_quiet_audio

    # Dead silence stays untouched
    silence = np.full(1600, 0.0002, dtype=np.float32)
    assert np.allclose(normalize_quiet_audio(silence), silence)

    # Quiet -45 dBFS glasses audio (peak ~0.015) gets boosted cleanly without clipping
    quiet = np.linspace(-0.015, 0.015, 1600, dtype=np.float32)
    boosted = normalize_quiet_audio(quiet)
    assert 0.40 <= float(np.max(np.abs(boosted))) <= 0.66

    # Already loud audio stays untouched
    loud = np.linspace(-0.8, 0.8, 1600, dtype=np.float32)
    assert np.allclose(normalize_quiet_audio(loud), loud)


@pytest.mark.parametrize(
    ("raw", "expected"),
    [
        ("eastasia", "eastasia"),
        ("East Asia", "eastasia"),
        ("https://eastasia.api.cognitive.microsoft.com/", "eastasia"),
        ("https://eastasia.tts.speech.microsoft.com/cognitiveservices/v1", "eastasia"),
        ("japaneast.api.cognitive.microsoft.com", "japaneast"),
        ("", "eastasia"),
    ],
)
def test_normalize_azure_region_valid(raw: str, expected: str):
    from app.services.tts.azure_tts_provider import normalize_azure_region

    assert normalize_azure_region(raw) == expected


@pytest.mark.parametrize(
    "bad",
    [
        "https://evil.example.com/",
        "127.0.0.1:8765",
        "eastasia.evil.microsoft.com.attacker.tld",
        "east asia/../../admin",
    ],
)
def test_normalize_azure_region_rejects_ssrf(bad: str):
    from app.services.tts.azure_tts_provider import normalize_azure_region

    with pytest.raises(ValueError):
        normalize_azure_region(bad)


def test_build_azure_ssml_escapes_xml_and_sets_lang():
    from app.services.tts.azure_tts_provider import build_azure_ssml

    ssml = build_azure_ssml("1 < 2 & 3 > 0", voice="zh-CN-XiaoxiaoNeural", rate="+10%")
    assert 'xml:lang="zh-CN"' in ssml
    assert 'name="zh-CN-XiaoxiaoNeural"' in ssml
    assert '<prosody rate="+10%">1 &lt; 2 &amp; 3 &gt; 0</prosody>' in ssml

    ssml_default = build_azure_ssml("Hello world", voice="en-US-AvaNeural", rate="+0%")
    assert 'xml:lang="en-US"' in ssml_default
    assert "<prosody" not in ssml_default


@pytest.mark.asyncio
async def test_azure_tts_provider_request_headers_and_retry():
    import httpx
    from app.services.tts.azure_tts_provider import AzureTTSProvider

    captured: list[httpx.Request] = []
    call_count = 0

    def _handler(request: httpx.Request) -> httpx.Response:
        nonlocal call_count
        call_count += 1
        captured.append(request)
        if call_count == 1:
            raise httpx.RemoteProtocolError("stale pooled socket")
        return httpx.Response(200, content=b"ID3fake-mp3-audio-bytes")

    provider = AzureTTSProvider(
        api_key="test-secret-azure-key",
        region="https://eastasia.api.cognitive.microsoft.com/",
        voice="zh-CN-XiaoxiaoNeural",
        rate="+5%",
        transport=httpx.MockTransport(_handler),
    )
    try:
        res = await provider.synthesize("**你好** & 欢迎！")
    finally:
        await provider.close()

    assert call_count == 2
    assert res.provider == "azure"
    assert res.mime_type == "audio/mpeg"
    assert res.audio_bytes == b"ID3fake-mp3-audio-bytes"
    assert str(captured[-1].url) == "https://eastasia.tts.speech.microsoft.com/cognitiveservices/v1"
    assert captured[-1].headers["Ocp-Apim-Subscription-Key"] == "test-secret-azure-key"
    assert captured[-1].headers["Content-Type"] == "application/ssml+xml"
    assert captured[-1].headers["X-Microsoft-OutputFormat"] == "audio-24khz-48kbitrate-mono-mp3"
    body_text = captured[-1].content.decode("utf-8")
    assert "你好 &amp; 欢迎！" in body_text
    assert "**" not in body_text


@pytest.mark.asyncio
async def test_azure_tts_provider_errors():
    import httpx
    from app.services.tts.azure_tts_provider import AzureTTSProvider

    # Missing key
    empty = AzureTTSProvider(api_key="", region="eastasia")
    with pytest.raises(RuntimeError, match="AZURE_SPEECH_KEY"):
        await empty.synthesize("hello")

    # 401 auth error
    unauth = AzureTTSProvider(
        api_key="bad-key",
        region="eastasia",
        transport=httpx.MockTransport(lambda req: httpx.Response(401, text="Unauthorized")),
    )
    try:
        with pytest.raises(RuntimeError, match="HTTP 401"):
            await unauth.synthesize("hello")
    finally:
        await unauth.close()

    # 429 rate limit
    rl = AzureTTSProvider(
        api_key="key",
        region="eastasia",
        transport=httpx.MockTransport(lambda req: httpx.Response(429, text="Too Many Requests")),
    )
    try:
        with pytest.raises(RuntimeError, match="HTTP 429"):
            await rl.synthesize("hello")
    finally:
        await rl.close()


def test_create_tts_provider_azure_and_config_redacts_key(tmp_path):
    from fastapi.testclient import TestClient

    from app.main import create_app
    from app.services.tts.azure_tts_provider import AzureTTSProvider
    from app.services.tts.local_stubs import create_tts_provider
    from tests.conftest import FakeASR, FakeEngine

    s_azure = Settings(
        _env_file=None,
        tts_provider="azure",
        azure_speech_key="secret-k",
        azure_speech_region="https://eastasia.api.cognitive.microsoft.com/",
    )
    prov = create_tts_provider(s_azure)
    assert isinstance(prov, AzureTTSProvider)
    assert prov.region == "eastasia"
    assert s_azure.active_tts_detail == "zh-CN-XiaoxiaoNeural (https://eastasia.api.cognitive.microsoft.com/)"

    env_file = tmp_path / ".env"
    app_settings = Settings(
        _env_file=None,
        gateway_token="tok-123",
        agy_prewarm_on_startup=False,
        data_dir=str(tmp_path / "data"),
    )
    app = create_app(
        app_settings,
        asr=FakeASR(),
        agy_engine=FakeEngine("agy", "gemini-4-hydrogen-low"),
        openai_engine=FakeEngine("openai_compat", "deepseek-chat"),
        env_path=env_file,
    )
    with TestClient(app) as client:
        r = client.post(
            "/v1/config/engine",
            headers={"Authorization": "Bearer tok-123"},
            json={
                "tts_provider": "azure",
                "azure_speech_key": "super-secret-azure-key-999",
                "azure_speech_region": "https://eastasia.api.cognitive.microsoft.com/",
                "azure_tts_voice": "zh-CN-XiaochenNeural",
                "azure_tts_rate": "+8%",
                "save": True,
            },
        )
        assert r.status_code == 200
        data = r.json()
        assert data["tts"] == "azure"
        assert data["has_azure_speech_key"] is True
        assert data["azure_speech_region"] == "eastasia"
        assert "super-secret-azure-key-999" not in r.text

        st = client.get("/v1/dashboard/state", headers={"Authorization": "Bearer tok-123"})
        assert st.status_code == 200
        st_data = st.json()
        assert st_data["has_azure_speech_key"] is True
        assert st_data["azure_speech_region"] == "eastasia"
        assert "super-secret-azure-key-999" not in st.text

        saved_env = env_file.read_text(encoding="utf-8")
        assert "TTS_PROVIDER=azure" in saved_env
        assert "AZURE_SPEECH_KEY=super-secret-azure-key-999" in saved_env
        assert "AZURE_SPEECH_REGION=eastasia" in saved_env
        assert "AZURE_TTS_VOICE=zh-CN-XiaochenNeural" in saved_env
