from __future__ import annotations

import json
from pathlib import Path

import httpx
import pytest

from app.config import Settings
from app.services.tts.breezeblue_provider import BreezeBlueTTSProvider
from app.services.tts.cached_tts import CachedTTSProvider
from app.services.tts.custom_http_provider import CustomHttpTTSProvider, detect_audio_mime_type
from app.services.tts.local_stubs import (
    build_tts_cache_salt,
    create_tts_provider,
    resolve_persona_tts_settings,
    wrap_with_tts_cache,
)


# ---------------------------------------------------------------------------
# 1. BreezeBlueTTSProvider tests
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_breezeblue_request_protocol_pooling_and_retry():
    captured: list[httpx.Request] = []
    call_count = 0

    def _handler(request: httpx.Request) -> httpx.Response:
        nonlocal call_count
        call_count += 1
        captured.append(request)
        if call_count == 1:
            raise httpx.RemoteProtocolError("stale connection")
        return httpx.Response(
            200,
            headers={"content-type": "audio/mpeg; charset=binary"},
            content=b"ID3breezeblue-mp3-data",
        )

    provider = BreezeBlueTTSProvider(
        api_key="bb-secret-api-key",
        voice_id="voice_demo/zh sample",
        model_id="breeze-tts-2",
        language_code="zh",
        instructions="语气轻快略带傲娇",
        transport=httpx.MockTransport(_handler),
    )
    try:
        res1 = await provider.synthesize("**你好**呀，今天想干嘛？")
        res2 = await provider.synthesize("第二句话。")
    finally:
        await provider.close()

    # Attempt 1 retried -> call 2 succeeded; call 3 reused persistent client
    assert call_count == 3
    assert res1.provider == "breezeblue"
    assert res1.mime_type == "audio/mpeg"
    assert res1.audio_bytes == b"ID3breezeblue-mp3-data"
    assert res2.audio_bytes == b"ID3breezeblue-mp3-data"

    req = captured[-1]
    assert req.method == "POST"
    assert (
        str(req.url)
        == "https://api.breeze.blue/v1/text-to-speech/voice_demo%2Fzh%20sample?output_format=mp3"
    )
    assert req.headers["xi-api-key"] == "bb-secret-api-key"
    assert req.headers["content-type"] == "application/json"

    body1 = json.loads(captured[1].content.decode("utf-8"))
    assert body1 == {
        "text": "你好呀，今天想干嘛？",
        "model_id": "breeze-tts-2",
        "language_code": "zh",
        "instructions": "语气轻快略带傲娇",
    }

    # Verify instructions key is omitted when empty
    seen_no_instr: list[dict] = []
    p_no_instr = BreezeBlueTTSProvider(
        api_key="bb-key",
        voice_id="voice_demo",
        instructions="",
        transport=httpx.MockTransport(
            lambda r: (
                seen_no_instr.append(json.loads(r.content.decode("utf-8"))),
                httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=b"ID3ok"),
            )[1]
        ),
    )
    try:
        await p_no_instr.synthesize("测试无指令")
    finally:
        await p_no_instr.close()
    assert "instructions" not in seen_no_instr[0]


@pytest.mark.asyncio
async def test_breezeblue_errors_validate_content_type_and_never_leak_key():
    secret = "bb-top-secret-key-987654"

    # Missing key
    p_no_key = BreezeBlueTTSProvider(api_key="", voice_id="voc_1")
    with pytest.raises(RuntimeError, match="BREEZEBLUE_API_KEY"):
        await p_no_key.synthesize("你好")

    # Missing voice_id
    p_no_voice = BreezeBlueTTSProvider(api_key=secret, voice_id="")
    with pytest.raises(RuntimeError, match="BREEZEBLUE_VOICE_ID"):
        await p_no_voice.synthesize("你好")

    # 401 auth failure
    p_401 = BreezeBlueTTSProvider(
        api_key=secret,
        voice_id="voc_1",
        transport=httpx.MockTransport(lambda req: httpx.Response(401, text=f"Invalid {secret}")),
    )
    try:
        with pytest.raises(RuntimeError, match="HTTP 401") as exc_401:
            await p_401.synthesize("你好")
        assert secret not in str(exc_401.value)
    finally:
        await p_401.close()

    # 429 rate limit
    p_429 = BreezeBlueTTSProvider(
        api_key=secret,
        voice_id="voc_1",
        transport=httpx.MockTransport(lambda req: httpx.Response(429, text="rate limited")),
    )
    try:
        with pytest.raises(RuntimeError, match="HTTP 429"):
            await p_429.synthesize("你好")
    finally:
        await p_429.close()

    # Non-audio content-type rejected cleanly (even if status is 200)
    p_json = BreezeBlueTTSProvider(
        api_key=secret,
        voice_id="voc_1",
        transport=httpx.MockTransport(
            lambda req: httpx.Response(
                200,
                headers={"content-type": "application/json"},
                text=f'{{"error":"bad voice {secret}"}}',
            )
        ),
    )
    try:
        with pytest.raises(RuntimeError, match="non-audio content-type") as exc_ct:
            await p_json.synthesize("你好")
        assert secret not in str(exc_ct.value)
    finally:
        await p_json.close()

    # Empty audio payload rejected
    p_empty = BreezeBlueTTSProvider(
        api_key=secret,
        voice_id="voc_1",
        transport=httpx.MockTransport(
            lambda req: httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=b"")
        ),
    )
    try:
        with pytest.raises(RuntimeError, match="empty audio"):
            await p_empty.synthesize("你好")
    finally:
        await p_empty.close()


# ---------------------------------------------------------------------------
# 2. CustomHttpTTSProvider tests (openai_speech, gptsovits, fish_speech, generic_json)
# ---------------------------------------------------------------------------


def test_detect_audio_mime_type_headers_and_magic_bytes():
    assert detect_audio_mime_type("audio/mpeg; charset=binary", b"abc") == "audio/mpeg"
    assert detect_audio_mime_type("audio/x-wav", b"abc") == "audio/wav"
    assert detect_audio_mime_type("audio/ogg", b"abc") == "audio/ogg"
    assert detect_audio_mime_type("application/octet-stream", b"RIFF1234WAVEfmt ") == "audio/wav"
    assert detect_audio_mime_type("", b"OggS\x00\x02") == "audio/ogg"
    assert detect_audio_mime_type("", b"fLaC\x00\x00") == "audio/flac"
    assert detect_audio_mime_type("application/octet-stream", b"ID3\x03\x00") == "audio/mpeg"
    assert detect_audio_mime_type("", b"\xff\xfb\x90\x00") == "audio/mpeg"


@pytest.mark.asyncio
async def test_custom_http_tts_all_four_formats_and_mime_autodetect():
    # 1) openai_speech with /v1 auto-append & Bearer auth
    seen_oai: list[httpx.Request] = []
    p_oai = CustomHttpTTSProvider(
        url="http://127.0.0.1:9880/v1",
        fmt="openai_speech",
        api_key="local-tts-secret",
        model="kokoro-v1",
        voice="af_bella",
        extra_json='{"speed": 1.1}',
        transport=httpx.MockTransport(
            lambda r: (
                seen_oai.append(r),
                httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=b"ID3oai-mp3"),
            )[1]
        ),
    )
    try:
        r_oai = await p_oai.synthesize("**你好**世界")
    finally:
        await p_oai.close()

    assert str(seen_oai[0].url) == "http://127.0.0.1:9880/v1/audio/speech"
    assert seen_oai[0].headers["authorization"] == "Bearer local-tts-secret"
    assert json.loads(seen_oai[0].content.decode("utf-8")) == {
        "model": "kokoro-v1",
        "voice": "af_bella",
        "input": "你好世界",
        "response_format": "mp3",
        "speed": 1.1,
    }
    assert r_oai.mime_type == "audio/mpeg"
    assert r_oai.provider == "custom_http"

    # 2) gptsovits returning octet-stream WAV detected via RIFF/WAVE magic bytes
    seen_gsv: list[dict] = []
    p_gsv = CustomHttpTTSProvider(
        url="http://127.0.0.1:9880/tts",
        fmt="gptsovits",
        ref_audio="C:/Example/voice.wav",
        extra_json='{"prompt_text": "你好呀", "media_type": "wav"}',
        transport=httpx.MockTransport(
            lambda r: (
                seen_gsv.append(json.loads(r.content.decode("utf-8"))),
                httpx.Response(
                    200,
                    headers={"content-type": "application/octet-stream"},
                    content=b"RIFF\x24\x00\x00\x00WAVEfmt ",
                ),
            )[1]
        ),
    )
    try:
        r_gsv = await p_gsv.synthesize("测试克隆声线")
    finally:
        await p_gsv.close()

    assert seen_gsv[0] == {
        "text": "测试克隆声线",
        "text_lang": "zh",
        "ref_audio_path": "C:/Example/voice.wav",
        "prompt_text": "你好呀",
        "prompt_lang": "zh",
        "media_type": "wav",
    }
    assert r_gsv.mime_type == "audio/wav"

    # 3) fish_speech returning OGG
    seen_fish: list[dict] = []
    p_fish = CustomHttpTTSProvider(
        url="http://127.0.0.1:8080/v1/tts",
        fmt="fish_speech",
        voice="whale_voice",
        ref_audio="ref.wav",
        extra_json='{"format": "ogg"}',
        transport=httpx.MockTransport(
            lambda r: (
                seen_fish.append(json.loads(r.content.decode("utf-8"))),
                httpx.Response(200, headers={"content-type": "audio/ogg"}, content=b"OggS1234"),
            )[1]
        ),
    )
    try:
        r_fish = await p_fish.synthesize("鱼语测试")
    finally:
        await p_fish.close()

    assert seen_fish[0] == {
        "text": "鱼语测试",
        "format": "ogg",
        "reference_id": "whale_voice",
        "reference_audio": "ref.wav",
    }
    assert r_fish.mime_type == "audio/ogg"

    # 4) generic_json merging arbitrary extra_json
    seen_gen: list[dict] = []
    p_gen = CustomHttpTTSProvider(
        url="http://127.0.0.1:9000/speak",
        fmt="generic_json",
        voice="custom_v",
        model="cosyvoice2",
        extra_json='{"emotion": "happy", "sample_rate": 24000}',
        transport=httpx.MockTransport(
            lambda r: (
                seen_gen.append(json.loads(r.content.decode("utf-8"))),
                httpx.Response(200, headers={"content-type": "audio/wav"}, content=b"RIFF0000WAVE"),
            )[1]
        ),
    )
    try:
        r_gen = await p_gen.synthesize("自定义接口测试")
    finally:
        await p_gen.close()

    assert seen_gen[0]["text"] == "自定义接口测试"
    assert seen_gen[0]["emotion"] == "happy"
    assert seen_gen[0]["sample_rate"] == 24000
    assert r_gen.mime_type == "audio/wav"


@pytest.mark.asyncio
async def test_custom_http_tts_error_handling():
    # Invalid URL
    p_bad_url = CustomHttpTTSProvider(url="")
    with pytest.raises(RuntimeError, match="CUSTOM_TTS_URL"):
        await p_bad_url.synthesize("hi")

    # Invalid extra_json
    p_bad_json = CustomHttpTTSProvider(
        url="http://127.0.0.1:9880/tts",
        extra_json="{not-json",
        transport=httpx.MockTransport(lambda req: httpx.Response(200)),
    )
    with pytest.raises(RuntimeError, match="CUSTOM_TTS_EXTRA_JSON"):
        await p_bad_json.synthesize("hi")

    # JSON error body with status 200 rejected
    p_json_resp = CustomHttpTTSProvider(
        url="http://127.0.0.1:9880/tts",
        transport=httpx.MockTransport(
            lambda req: httpx.Response(200, headers={"content-type": "application/json"}, text='{"err":"bad"}')
        ),
    )
    try:
        with pytest.raises(RuntimeError, match="non-audio content-type"):
            await p_json_resp.synthesize("hi")
    finally:
        await p_json_resp.close()

    # HTTP 500 scrubs api_key
    secret = "custom-secret-token-777"
    p_500 = CustomHttpTTSProvider(
        url="http://127.0.0.1:9880/tts",
        api_key=secret,
        transport=httpx.MockTransport(lambda req: httpx.Response(500, text=f"fail {secret}")),
    )
    try:
        with pytest.raises(RuntimeError, match="HTTP 500") as exc:
            await p_500.synthesize("hi")
        assert secret not in str(exc.value)
    finally:
        await p_500.close()


# ---------------------------------------------------------------------------
# 3. Factory registration, cache salt isolation, & persona TTS overrides
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_factory_persona_override_and_cache_salt_isolation(tmp_path: Path):
    base = Settings(
        _env_file=None,
        gateway_token="keep-me-safe",
        tts_provider="edge",
        tts_cache_enabled=True,
        edge_tts_voice="zh-CN-XiaoxiaoNeural",
        breezeblue_api_key="bb-key-1",
        breezeblue_voice_id="voc_base",
        breezeblue_model_id="breeze-tts-2",
        breezeblue_language="zh",
        custom_tts_url="http://127.0.0.1:9880/v1/audio/speech",
        data_dir=str(tmp_path / "data"),
    )

    # Factory builds BreezeBlue & CustomHttp
    s_bb = resolve_persona_tts_settings(
        base,
        {
            "provider": "breezeblue",
            "voice_id": "voc_dafeiyu",
            "instructions": "活泼可爱",
            "gateway_token": "HACKED",  # Must be ignored!
        },
    )
    assert base.tts_provider == "edge"  # Original Settings never mutated!
    assert s_bb.gateway_token == "keep-me-safe"  # Non-TTS field protected!
    assert s_bb.tts_provider == "breezeblue"
    assert s_bb.breezeblue_voice_id == "voc_dafeiyu"
    assert s_bb.breezeblue_instructions == "活泼可爱"

    prov_bb = create_tts_provider(s_bb)
    assert isinstance(prov_bb, BreezeBlueTTSProvider)
    assert prov_bb.voice_id == "voc_dafeiyu"
    assert prov_bb.instructions == "活泼可爱"

    s_custom = resolve_persona_tts_settings(
        base,
        {
            "provider": "custom_http",
            "format": "gptsovits",
            "voice": "whale",
            "ref_audio": "whale.wav",
            "extra_json": {"prompt_text": "你好"},
        },
    )
    prov_custom = create_tts_provider(s_custom)
    assert isinstance(prov_custom, CustomHttpTTSProvider)
    assert prov_custom.fmt == "gptsovits"
    assert prov_custom.ref_audio == "whale.wav"
    assert json.loads(prov_custom.extra_json) == {"prompt_text": "你好"}

    # None override returns safe copy
    s_none = resolve_persona_tts_settings(base, None)
    assert s_none is not base
    assert s_none.tts_provider == "edge"

    # Cache salt differs across BreezeBlue voice_id / instructions and CustomHttp voice
    s_bb_alt = resolve_persona_tts_settings(
        base,
        {"provider": "breezeblue", "voice_id": "voc_dafeiyu", "instructions": "冷静客观"},
    )
    salt1 = build_tts_cache_salt(create_tts_provider(s_bb), s_bb)
    salt2 = build_tts_cache_salt(create_tts_provider(s_bb_alt), s_bb_alt)
    salt3 = build_tts_cache_salt(prov_custom, s_custom)
    assert len({salt1, salt2, salt3}) == 3

    # Real CachedTTSProvider isolation sharing one cache_dir across two persona voices
    calls_a = 0
    calls_b = 0

    def _handler_a(req: httpx.Request) -> httpx.Response:
        nonlocal calls_a
        calls_a += 1
        return httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=b"ID3VOICE_A")

    def _handler_b(req: httpx.Request) -> httpx.Response:
        nonlocal calls_b
        calls_b += 1
        return httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=b"ID3VOICE_B")

    p_a = BreezeBlueTTSProvider(
        api_key="k",
        voice_id="voc_persona_a",
        instructions="俏皮",
        transport=httpx.MockTransport(_handler_a),
    )
    p_b = BreezeBlueTTSProvider(
        api_key="k",
        voice_id="voc_persona_b",
        instructions="干练",
        transport=httpx.MockTransport(_handler_b),
    )
    cached_a = wrap_with_tts_cache(p_a, s_bb)
    cached_b = wrap_with_tts_cache(p_b, s_bb_alt)
    assert isinstance(cached_a, CachedTTSProvider)
    assert isinstance(cached_b, CachedTTSProvider)

    try:
        out_a1 = await cached_a.synthesize("早上好！")
        out_b1 = await cached_b.synthesize("早上好！")
        out_a2 = await cached_a.synthesize("早上好！")
        out_b2 = await cached_b.synthesize("早上好！")
    finally:
        await cached_a.close()
        await cached_b.close()

    assert out_a1.audio_bytes == b"ID3VOICE_A"
    assert out_b1.audio_bytes == b"ID3VOICE_B"
    assert out_a2.audio_bytes == b"ID3VOICE_A" and out_a2.latency_ms == 0
    assert out_b2.audio_bytes == b"ID3VOICE_B" and out_b2.latency_ms == 0
    assert calls_a == 1
    assert calls_b == 1
