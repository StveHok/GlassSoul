from __future__ import annotations

import asyncio
import json
import os
import time
from pathlib import Path
from typing import Any
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import Settings, ensure_env_file, save_settings_to_env
from app.main import GatewayState, create_app
from app.services.asr import FasterWhisperASR
from app.services.engines.agy_engine import AgyEngine
from app.services.security import IpSecurityGuard, is_public_allowed_route
from app.services.tts.azure_tts_provider import AzureTTSProvider
from app.services.tts.edge_tts_provider import EdgeTTSProvider
from app.services.voice_commands import detect_end_conversation_command
from tests.conftest import FakeASR, FakeEngine, FakeTTSProvider, make_jpeg_bytes, make_wav_bytes
from tests.test_agy_acp import MockAcpSubprocess

TOKEN = "power-lifecycle-strong-token-2026"
AUTH = {"Authorization": f"Bearer {TOKEN}"}


# ---------------------------------------------------------------------------
# 1. End-conversation regex fallback tests
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "utterance",
    [
        "好了",
        "好啦",
        "没事了",
        "不用聊了",
        "不用了",
        "退下",
        "退下吧",
        "你退下吧",
        "拜拜",
        "再见",
        "先这样",
        "先这样吧",
        "谢谢不用了",
        "谢谢，没事了",
        "那先这样吧，拜拜",
        "好了，谢谢",
        "停止对话",
        "结束对话",
        "bye",
        "bye bye",
        "goodbye",
        "thanks, that's all",
        "ok bye",
    ],
)
def test_detect_end_conversation_positive(utterance: str):
    assert detect_end_conversation_command(utterance) is True


@pytest.mark.parametrize(
    "utterance",
    [
        "好了，帮我查一下明天天气",
        "好了，顺便帮我查一下美元汇率",
        "谢谢，再帮我看看眼前这是什么",
        "没事了，请问现在几点了",
        "不用了，我再问最后一个问题",
        "今天天气好了吗",
        "再见用英文怎么说",
        "拜拜是什么意思",
        "好的",
        "你好",
        "可以了吗？",
        "okay, what is the weather tomorrow",
        "goodbye in French",
        "",
        "   ",
    ],
)
def test_detect_end_conversation_no_false_positives(utterance: str):
    assert detect_end_conversation_command(utterance) is False


# ---------------------------------------------------------------------------
# 2. Config persistence & prompt schema ordering
# ---------------------------------------------------------------------------


def test_config_standby_and_embedded_ddns_env_roundtrip(tmp_path: Path):
    env_file = tmp_path / ".env"
    ensure_env_file(env_file)
    text = env_file.read_text(encoding="utf-8")
    assert "AGY_NATIVE_AUDIO=false" in text
    assert "AGY_ON_DEMAND_STANDBY=true" in text
    assert "AGY_IDLE_SLEEP_S=900" in text
    assert "EMBEDDED_DDNS_ENABLED=false" in text

    s = Settings(
        _env_file=None,
        agy_on_demand_standby=False,
        agy_idle_sleep_s=600,
        embedded_ddns_enabled=True,
    )
    save_settings_to_env(s, env_file)
    updated = env_file.read_text(encoding="utf-8")
    assert "AGY_ON_DEMAND_STANDBY=false" in updated
    assert "AGY_IDLE_SLEEP_S=600" in updated
    assert "EMBEDDED_DDNS_ENABLED=true" in updated


def test_native_audio_default_is_disabled(monkeypatch):
    monkeypatch.delenv("AGY_NATIVE_AUDIO", raising=False)
    assert Settings(_env_file=None).agy_native_audio is False


@pytest.mark.asyncio
async def test_whisper_unload_and_close():
    asr = FasterWhisperASR(Settings(_env_file=None))
    asr._model = object()
    asr._loaded_spec = asr._current_spec()
    with patch("app.services.asr.gc.collect") as collect:
        assert asr.unload() is True
        assert asr.is_loaded is False
        assert asr._loaded_spec is None
        collect.assert_called_once_with()
        assert asr.unload() is False

    asr._model = object()
    await asr.close()
    assert asr.is_loaded is False


@pytest.mark.asyncio
@pytest.mark.parametrize("idle", [False, True], ids=["manual", "idle"])
async def test_sleep_releases_speech_resources_without_ready_acp(tmp_path, idle):
    settings = Settings(_env_file=None, data_dir=str(tmp_path), agy_idle_sleep_s=10)
    asr = FasterWhisperASR(settings)
    transport = httpx.MockTransport(lambda request: httpx.Response(200, content=b"mp3"))
    tts = AzureTTSProvider("test-key", transport=transport)
    state = GatewayState(settings, asr=asr, tts_provider=tts)
    asr._model = object()
    asr._loaded_spec = asr._current_spec()
    client = tts._get_client()
    assert state.get_power_status()["asr_loaded"] is True
    assert state.get_power_status()["agy_acp_ready"] is False

    if idle:
        assert await state.maybe_idle_sleep(now=state.last_activity_at + 11) is True
        assert await state.maybe_idle_sleep(now=state.last_activity_at + 11) is False
    else:
        assert (await state.trigger_sleep())["mode"] == "standby"

    assert state.get_power_status()["asr_loaded"] is False
    assert client.is_closed
    assert (await tts.synthesize("测试")).audio_bytes == b"mp3"
    assert tts._get_client() is not client
    await tts.close()


@pytest.mark.asyncio
async def test_wake_prewarms_speech_and_sleep_drains_whisper_load(tmp_path, monkeypatch):
    settings = Settings(_env_file=None, data_dir=str(tmp_path), agy_native_audio=False)
    asr = FasterWhisperASR(settings)
    tts = FakeTTSProvider()
    state = GatewayState(settings, asr=asr, tts_provider=tts, agy_engine=FakeEngine("agy", "mock"))
    asr_started = asyncio.Event()
    tts_started = asyncio.Event()
    finish_loading = asyncio.Event()

    async def warmup():
        asr_started.set()
        await finish_loading.wait()
        asr._model = object()

    async def prewarm():
        tts_started.set()
        raise RuntimeError("test TTS prewarm failure")

    monkeypatch.setattr(asr, "warmup", warmup)
    monkeypatch.setattr(tts, "prewarm", prewarm)
    assert state.trigger_wake()["ok"] is True
    await asyncio.wait_for(asyncio.gather(asr_started.wait(), tts_started.wait()), timeout=1)
    sleep_task = asyncio.create_task(state.trigger_sleep())
    await asyncio.sleep(0)
    assert not sleep_task.done()
    finish_loading.set()
    assert (await sleep_task)["asr_loaded"] is False


@pytest.mark.asyncio
async def test_edge_tts_can_synthesize_after_sleep(tmp_path, monkeypatch):
    instances = []

    class FakeCommunicate:
        def __init__(self, **kwargs):
            instances.append(self)

        async def stream(self):
            yield {"type": "audio", "data": b"mp3"}

    monkeypatch.setattr("app.services.tts.edge_tts_provider.edge_tts.Communicate", FakeCommunicate)
    tts = EdgeTTSProvider()
    settings = Settings(_env_file=None, data_dir=str(tmp_path))
    state = GatewayState(settings, tts_provider=tts, agy_engine=FakeEngine("agy", "mock"))

    assert (await tts.synthesize("测试")).audio_bytes == b"mp3"
    await state.trigger_sleep()
    assert (await tts.synthesize("测试")).audio_bytes == b"mp3"
    assert len(instances) == 2


@pytest.mark.asyncio
@pytest.mark.parametrize("timeout_s", [2.5, 15.0])
async def test_azure_prewarm_head_keepalive_and_errors(timeout_s):
    requests = []

    def handle(request):
        requests.append(request)
        if len(requests) == 2:
            raise httpx.ConnectError("test connection failure", request=request)
        return httpx.Response(405)

    tts = AzureTTSProvider("test-key", timeout_s=timeout_s, transport=httpx.MockTransport(handle))
    with patch("app.services.tts.azure_tts_provider.httpx.Limits", wraps=httpx.Limits) as limits:
        try:
            await tts.prewarm()
            await tts.prewarm()
        finally:
            await tts.close()
    assert limits.call_args.kwargs["keepalive_expiry"] == 300.0
    assert [request.method for request in requests] == ["HEAD", "HEAD"]
    assert all(str(request.url) == tts.endpoint and request.content == b"" for request in requests)
    assert all(request.extensions["timeout"]["connect"] == min(4.0, timeout_s) for request in requests)
    unconfigured = AzureTTSProvider("")
    await unconfigured.prewarm()
    assert unconfigured._client is None


@pytest.mark.asyncio
@pytest.mark.parametrize("stream", ["0", "1"], ids=["classic", "streaming"])
@pytest.mark.parametrize("native_audio", [False, True], ids=["whisper", "native"])
async def test_turn_and_photo_prewarm_tts_concurrently(tmp_path, monkeypatch, stream, native_audio):
    engine = FakeEngine("agy", "mock", native_audio=native_audio, need_photo=True)
    tts = FakeTTSProvider()
    prewarm_started = asyncio.Event()
    prewarm_cancelled = asyncio.Event()
    prewarm_calls = 0

    async def prewarm():
        nonlocal prewarm_calls
        prewarm_calls += 1
        prewarm_started.set()
        try:
            await asyncio.Future()
        finally:
            prewarm_cancelled.set()

    def check_overlap(run_turn):
        async def run(*args, **kwargs):
            await asyncio.wait_for(prewarm_started.wait(), timeout=1)
            assert not prewarm_cancelled.is_set()
            return await run_turn(*args, **kwargs)
        return run

    monkeypatch.setattr(tts, "prewarm", prewarm)
    for method in ("run_text_turn", "run_audio_turn", "run_photo_turn"):
        monkeypatch.setattr(engine, method, check_overlap(getattr(engine, method)))

    settings = Settings(_env_file=None, gateway_token=TOKEN, data_dir=str(tmp_path))
    app = create_app(settings=settings, asr=FakeASR(), agy_engine=engine, tts_provider=tts)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        turn = await asyncio.wait_for(client.post(
            "/v1/turn", headers=AUTH, data={"session_id": "prewarm", "stream": stream},
            files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
        ), timeout=3)
        assert turn.status_code == 200
        assert prewarm_cancelled.is_set()
        assert prewarm_calls == 1
        pending = turn.json()
        assert pending.get("event", pending.get("status")) == "need_photo"

        prewarm_started.clear()
        prewarm_cancelled.clear()
        photo = await asyncio.wait_for(client.post(
            f"/v1/turn/{pending['turn_id']}/photo", headers=AUTH, data={"stream": stream},
            files={"image": ("snap.jpg", make_jpeg_bytes(), "image/jpeg")},
        ), timeout=3)
        assert photo.status_code == 200
        assert prewarm_cancelled.is_set()
        assert prewarm_calls == 2
        result = json.loads(photo.text.splitlines()[-1])
        assert result.get("event", result.get("status")) == "done"


def test_acp_audio_instruction_schema_orders_metadata_before_answer():
    engine = AgyEngine(Settings(_env_file=None))
    prompt = engine._build_acp_audio_instruction(
        has_image=False,
        language="zh",
        instructions=None,
        allow_need_photo=True,
    )
    idx_transcript = prompt.find('"transcript"')
    idx_need_photo = prompt.find('"need_photo"')
    idx_control = prompt.find('"control_action"')
    idx_end = prompt.find('"end_conversation"')
    idx_answer = prompt.find('"answer"')
    assert 0 <= idx_transcript < idx_need_photo < idx_control < idx_end < idx_answer
    assert "end_conversation" in prompt


# ---------------------------------------------------------------------------
# 3. Public 4-route whitelist & POST /v1/power auth + rate limit
# ---------------------------------------------------------------------------


def test_public_4_route_whitelist_includes_power():
    assert is_public_allowed_route("GET", "/v1/health") is True
    assert is_public_allowed_route("POST", "/v1/turn") is True
    assert is_public_allowed_route("POST", "/v1/turn/abcd1234/photo") is True
    assert is_public_allowed_route("POST", "/v1/power") is True

    # Non-whitelisted methods/paths remain blocked
    assert is_public_allowed_route("GET", "/v1/power") is False
    assert is_public_allowed_route("GET", "/") is False
    assert is_public_allowed_route("GET", "/v1/dashboard/state") is False
    assert is_public_allowed_route("POST", "/v1/agy/prewarm") is False
    assert is_public_allowed_route("POST", "/v1/config/engine") is False


def test_power_endpoint_auth_public_edge_and_rate_limit(tmp_path: Path):
    guard = IpSecurityGuard(power_rate_limit_per_min=5)
    settings = Settings(
        _env_file=None,
        gateway_token=TOKEN,
        active_engine="agy",
        public_hardening=True,
        agy_on_demand_standby=True,
        agy_idle_sleep_s=900,
        data_dir=str(tmp_path / "data"),
    )
    app = create_app(
        settings=settings,
        asr=FakeASR(),  # type: ignore[arg-type]
        agy_engine=FakeEngine("agy", "gemini-4-hydrogen-low"),
        tts_provider=FakeTTSProvider(),
        security=guard,
        env_path=tmp_path / ".env",
    )
    client = TestClient(app, client=("127.0.0.1", 51111))
    pub_no_auth = {"X-Public-Edge": "1", "X-Real-IP": "2403:d400::p1"}
    pub_auth = {**pub_no_auth, **AUTH}

    # Missing Bearer token -> 401
    assert client.post("/v1/power", headers=pub_no_auth, json={"action": "status"}).status_code == 401

    # Valid Bearer token over public edge -> 200 with exact wire contract keys
    for _ in range(5):
        resp = client.post("/v1/power", headers=pub_auth, json={"action": "status"})
        assert resp.status_code == 200
        body = resp.json()
        assert body == {
            "ok": True,
            "mode": "standby",
            "agy_acp_ready": False,
            "agy_acp_warmed": False,
            "agy_acp_warming": False,
            "idle_sleep_s": 900,
            "asr_loaded": True,
        }

    # 6th call within 60s -> 429 rate-limited
    r6 = client.post("/v1/power", headers=pub_auth, json={"action": "status"})
    assert r6.status_code == 429
    assert int(r6.headers.get("retry-after", "0")) > 0


# ---------------------------------------------------------------------------
# 4. Standby startup, wake/sleep transitions, and Windows taskkill /T /F
# ---------------------------------------------------------------------------


class _PidMockAcp(MockAcpSubprocess):
    """Mock ACP process with an OS PID so Windows taskkill /PID <pid> /T /F path is exercised."""

    def __init__(self, *, pid: int, prompt_handlers: list[Any]) -> None:
        super().__init__(prompt_handlers=prompt_handlers)
        self.pid = pid


def test_power_wake_sleep_lifecycle_and_windows_tree_kill(tmp_path: Path):
    settings = Settings(
        _env_file=None,
        gateway_token=TOKEN,
        active_engine="agy",
        agy_transport="acp",
        agy_native_audio=True,
        agy_prewarm_on_startup=True,
        agy_on_demand_standby=True,
        agy_idle_sleep_s=900,
        data_dir=str(tmp_path / "data"),
    )
    real_agy = AgyEngine(settings)
    mock_proc = _PidMockAcp(
        pid=42424,
        prompt_handlers=[
            ("OK", {"inputTokens": 16400, "cachedReadTokens": 0, "totalTokens": 16405}),
        ],
    )
    agy_spawns: list[tuple[str, ...]] = []
    taskkill_cmds: list[tuple[str, ...]] = []

    class _FakeTaskkillProc:
        returncode = 0

        async def wait(self) -> int:
            mock_proc.returncode = 0
            mock_proc._emit_eof()
            return 0

    async def fake_spawn(*cmd, **kwargs):
        if cmd and str(cmd[0]).lower() == "taskkill":
            taskkill_cmds.append(tuple(str(c) for c in cmd))
            return _FakeTaskkillProc()
        agy_spawns.append(tuple(str(c) for c in cmd))
        return mock_proc

    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        app = create_app(
            settings=settings,
            asr=FakeASR(),  # type: ignore[arg-type]
            agy_engine=real_agy,
            tts_provider=FakeTTSProvider(),
            env_path=tmp_path / ".env",
        )
        with TestClient(app) as client:
            # 1. Standby at startup: 0 agy processes spawned despite agy_prewarm_on_startup=True!
            assert len(agy_spawns) == 0
            st0 = client.post("/v1/power", headers=AUTH, json={"action": "status"}).json()
            assert st0["mode"] == "standby"
            assert st0["agy_acp_ready"] is False
            assert st0["agy_acp_warmed"] is False

            # 2. Wake returns immediately without blocking and prewarms in background
            r_wake = client.post("/v1/power", headers=AUTH, json={"action": "wake"})
            assert r_wake.status_code == 200
            wake_body = r_wake.json()
            assert wake_body["ok"] is True
            assert wake_body["mode"] in ("warming", "active")

            # Wait briefly for background prewarm to finish
            deadline = time.monotonic() + 3.0
            st_active: dict[str, Any] = {}
            while time.monotonic() < deadline:
                st_active = client.post("/v1/power", headers=AUTH, json={"action": "status"}).json()
                if st_active["mode"] == "active" and st_active["agy_acp_warmed"]:
                    break
                time.sleep(0.02)

            assert len(agy_spawns) == 1
            assert "--dangerously-skip-permissions" not in agy_spawns[0]
            assert st_active["mode"] == "active"
            assert st_active["agy_acp_ready"] is True
            assert st_active["agy_acp_warmed"] is True
            assert st_active["agy_acp_warming"] is False

            # Authenticated /v1/health exposes power_mode & agy_idle_sleep_s
            h = client.get("/v1/health", headers=AUTH).json()
            assert h["power_mode"] == "active"
            assert h["agy_idle_sleep_s"] == 900

            # 3. Sleep terminates the full process tree via taskkill /PID 42424 /T /F on Windows
            r_sleep = client.post("/v1/power", headers=AUTH, json={"action": "sleep"})
            assert r_sleep.status_code == 200
            sleep_body = r_sleep.json()
            assert sleep_body["mode"] == "standby"
            assert sleep_body["agy_acp_ready"] is False
            assert sleep_body["agy_acp_warmed"] is False
            assert sleep_body["agy_acp_warming"] is False

            if os.name == "nt":
                assert ("taskkill", "/PID", "42424", "/T", "/F") in taskkill_cmds


# ---------------------------------------------------------------------------
# 5. Idle auto-sleep & in-flight turn protection
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_idle_auto_sleep_and_inflight_protection(tmp_path: Path):
    settings = Settings(
        _env_file=None,
        gateway_token=TOKEN,
        active_engine="agy",
        agy_transport="acp",
        agy_native_audio=True,
        agy_on_demand_standby=True,
        agy_idle_sleep_s=60,
        data_dir=str(tmp_path / "data"),
    )
    real_agy = AgyEngine(settings)
    mock_proc = MockAcpSubprocess(
        prompt_handlers=[("OK", {"inputTokens": 16000, "cachedReadTokens": 0, "totalTokens": 16005})]
    )

    async def fake_spawn(*cmd, **kwargs):
        return mock_proc

    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        app = create_app(
            settings=settings,
            asr=FakeASR(),  # type: ignore[arg-type]
            agy_engine=real_agy,
            tts_provider=FakeTTSProvider(),
            env_path=tmp_path / ".env",
        )
        state = app.state.gateway
        await real_agy.ensure_prewarmed()
        assert state.power_mode == "active"

        base_t = state.last_activity_at

        # Not yet idle long enough -> stays active
        assert await state.maybe_idle_sleep(now=base_t + 30.0) is False
        assert state.power_mode == "active"

        # Past idle threshold, BUT a turn is in flight -> MUST NOT kill!
        state.in_flight_turns = 1
        assert await state.maybe_idle_sleep(now=base_t + 120.0) is False
        assert state.power_mode == "active"
        state.in_flight_turns = 0

        # Past idle threshold, BUT agy ACP client is busy -> MUST NOT kill!
        real_agy._acp._busy = True
        assert await state.maybe_idle_sleep(now=base_t + 120.0) is False
        assert state.power_mode == "active"
        real_agy._acp._busy = False

        # Idle limit disabled (0) -> MUST NOT kill!
        settings.agy_idle_sleep_s = 0
        assert await state.maybe_idle_sleep(now=base_t + 9999.0) is False
        assert state.power_mode == "active"
        settings.agy_idle_sleep_s = 60

        # Idle >= 60s and idle -> auto-sleeps cleanly!
        assert await state.maybe_idle_sleep(now=base_t + 65.0) is True
        assert state.power_mode == "standby"
        assert mock_proc.terminated is True


# ---------------------------------------------------------------------------
# 6. Classic JSON end_conversation=true skips TTS & returns empty audio_base64
# ---------------------------------------------------------------------------


def test_classic_turn_end_conversation_skips_tts_acp_and_asr(tmp_path: Path):
    # A. Native-audio ACP returning end_conversation=true
    settings = Settings(
        _env_file=None,
        gateway_token=TOKEN,
        active_engine="agy",
        agy_transport="acp",
        agy_native_audio=True,
        agy_on_demand_standby=True,
        data_dir=str(tmp_path / "data_acp"),
    )
    real_agy = AgyEngine(settings)
    fake_tts = FakeTTSProvider()
    mock_proc = MockAcpSubprocess(
        prompt_handlers=[
            (
                json.dumps(
                    {
                        "transcript": "没事了，拜拜",
                        "need_photo": False,
                        "photo_question": "",
                        "control_action": "",
                        "end_conversation": True,
                        "answer": "",
                    },
                    ensure_ascii=False,
                ),
                {"cachedReadTokens": 16000},
            ),
            # Fallback regex case: model left end_conversation=false on pure farewell
            (
                json.dumps(
                    {
                        "transcript": "好了，谢谢",
                        "need_photo": False,
                        "photo_question": "",
                        "control_action": "",
                        "end_conversation": False,
                        "answer": "不客气！",
                    },
                    ensure_ascii=False,
                ),
                {"cachedReadTokens": 16000},
            ),
        ]
    )

    async def fake_spawn(*cmd, **kwargs):
        return mock_proc

    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        app = create_app(
            settings=settings,
            asr=FakeASR(),  # type: ignore[arg-type]
            agy_engine=real_agy,
            tts_provider=fake_tts,
            env_path=tmp_path / ".env",
        )
        with TestClient(app) as client:
            for expected_transcript in ("没事了，拜拜", "好了，谢谢"):
                r = client.post(
                    "/v1/turn",
                    headers=AUTH,
                    data={"session_id": "s-end"},
                    files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
                )
                assert r.status_code == 200
                body = r.json()
                assert body["status"] == "done"
                assert body["transcript"] == expected_transcript
                assert body["end_conversation"] is True
                assert body["answer"] == ""
                assert body["audio_base64"] == ""
                assert body["latency_ms"]["tts"] == 0
            assert len(fake_tts.calls) == 0

    # B. Non-native-audio path intercepts pure farewell BEFORE LLM and TTS!
    asr = FakeASR(transcript="先这样吧，谢谢", latency_ms=40)
    agy = FakeEngine("agy", "gemini-4-hydrogen-low", native_audio=False)
    tts2 = FakeTTSProvider()
    settings2 = Settings(
        _env_file=None,
        gateway_token=TOKEN,
        active_engine="agy",
        data_dir=str(tmp_path / "data_asr"),
    )
    app2 = create_app(
        settings=settings2,
        asr=asr,  # type: ignore[arg-type]
        agy_engine=agy,
        tts_provider=tts2,
        env_path=tmp_path / ".env2",
    )
    with TestClient(app2) as client2:
        r2 = client2.post(
            "/v1/turn",
            headers=AUTH,
            data={"session_id": "s-end-asr"},
            files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
        )
        assert r2.status_code == 200
        b2 = r2.json()
        assert b2["status"] == "done"
        assert b2["end_conversation"] is True
        assert b2["answer"] == ""
        assert b2["audio_base64"] == ""
        assert b2["latency_ms"]["llm"] == 0
        assert b2["latency_ms"]["tts"] == 0
        assert len(agy.text_calls) == 0
        assert len(tts2.calls) == 0
