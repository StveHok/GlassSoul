from __future__ import annotations

import asyncio
import base64
import json
from pathlib import Path
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient

import app.main as gateway_main
from app.config import Settings
from app.services.agent import PathSandbox, create_agent_toolbox
from app.services.agent.guardrails import PUBLIC_LOCK_MESSAGE_ZH
from app.services.asr import ASRResult
from app.services.engines.base import EngineTurnResult, LLMEngine, invoke_text_chunk
from app.services.engines.openai_compat_engine import OpenAICompatibleEngine
from app.services.tts.base import TTSProvider, TTSResult
from app.services.voice_commands import detect_pending_confirmation_reply


def _fake_wav() -> bytes:
    return b"RIFF\x24\x00\x00\x00WAVEfmt \x10\x00\x00\x00\x01\x00\x01\x00\x80>\x00\x00\x00}\x00\x00\x02\x00\x10\x00data\x00\x00\x00\x00"


def _fake_jpg(tag: bytes = b"TEST") -> bytes:
    return b"\xff\xd8\xff\xe0\x00\x10JFIF" + tag + b"\xff\xd9"


class QueueASR:
    def __init__(self, transcripts: list[str] | None = None) -> None:
        self.transcripts = list(transcripts or ["你好"])
        self.is_loaded = True

    async def warmup(self) -> int:
        return 0

    async def transcribe(self, audio_bytes: bytes, language: str | None = None) -> ASRResult:
        text = self.transcripts.pop(0) if self.transcripts else "你好"
        return ASRResult(text=text, language=language or "zh", latency_ms=12)

    async def close(self) -> None:
        return None


class RecordingTTS(TTSProvider):
    def __init__(self, label: str = "fake_tts", mime_type: str = "audio/mpeg") -> None:
        self.provider_name = label
        self.mime_type = mime_type
        self.calls: list[str] = []

    async def synthesize(self, text: str) -> TTSResult:
        self.calls.append(text)
        payload = f"{self.provider_name}:{text}".encode("utf-8")
        return TTSResult(
            audio_bytes=payload,
            mime_type=self.mime_type,
            latency_ms=5,
            provider=self.provider_name,
        )

    async def close(self) -> None:
        return None


class RecordingVisionEngine(LLMEngine):
    """Lightweight vision-capable fake engine (acts as mock `agy`) recording all calls."""

    engine_name = "agy"

    def __init__(
        self,
        *,
        text_answer: str = "这是模拟文字回复。",
        photo_answer: str = "照片里是一个白色的保温杯。",
        visual_memory_json: str | None = None,
    ) -> None:
        self._model = "gemini-4-hydrogen-low"
        self.text_answer = text_answer
        self.photo_answer = photo_answer
        self.visual_memory_json = visual_memory_json or json.dumps(
            {
                "title": "白色门禁卡",
                "summary": "白色门禁卡放在玄关黑色托盘里",
                "objects": ["门禁卡", "黑色托盘"],
                "location_hint": "玄关黑色托盘里",
            },
            ensure_ascii=False,
        )
        self.text_calls: list[dict[str, Any]] = []
        self.photo_calls: list[dict[str, Any]] = []

    @property
    def active_model(self) -> str:
        return self._model

    @property
    def supports_vision(self) -> bool:
        return True

    async def set_model(self, model_id: str) -> None:
        self._model = model_id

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
        tool_executor: Any = None,
    ) -> EngineTurnResult:
        self.text_calls.append(
            {
                "session_id": session_id,
                "transcript": transcript,
                "system_prompt": system_prompt or "",
                "has_image": image_bytes is not None,
                "tools_count": len(tools or []),
            }
        )
        return EngineTurnResult(
            transcript=transcript,
            answer=self.text_answer,
            need_photo=False,
            engine_name=self.engine_name,
            model_name=self._model,
            llm_latency_ms=15,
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
        tool_executor: Any = None,
    ) -> EngineTurnResult:
        self.photo_calls.append(
            {
                "session_id": session_id,
                "transcript": transcript,
                "photo_question": photo_question,
                "system_prompt": system_prompt or "",
                "image_len": len(image_bytes),
            }
        )
        is_vmem = "视觉记忆提炼器" in (system_prompt or "") or "视觉记忆 JSON" in photo_question
        ans = self.visual_memory_json if is_vmem else self.photo_answer
        return EngineTurnResult(
            transcript=transcript,
            answer=ans,
            need_photo=False,
            engine_name=self.engine_name,
            model_name=self._model,
            llm_latency_ms=20,
            raw_meta={"raw_response": ans},
        )

    async def run_photo_turn_stream(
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
        tool_executor: Any = None,
        on_text_chunk: Any = None,
    ) -> EngineTurnResult:
        res = await self.run_photo_turn(
            session_id,
            transcript,
            photo_question,
            image_path=image_path,
            image_bytes=image_bytes,
            language=language,
            instructions=instructions,
            system_prompt=system_prompt,
            tools=tools,
            tool_executor=tool_executor,
        )
        if on_text_chunk is not None and res.answer:
            await invoke_text_chunk(on_text_chunk, res.answer)
        return res


def _sse_body(chunks: list[dict[str, Any]]) -> bytes:
    lines = [f"data: {json.dumps(c, ensure_ascii=False)}\n\n" for c in chunks]
    lines.append("data: [DONE]\n\n")
    return "".join(lines).encode("utf-8")


def _sse_text_response(text: str, *, chunk_pieces: list[str] | None = None) -> httpx.Response:
    pieces = chunk_pieces if chunk_pieces is not None else [text]
    chunks: list[dict[str, Any]] = [
        {"choices": [{"index": 0, "delta": {"content": p}, "finish_reason": None}]}
        for p in pieces
    ]
    chunks.append({"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]})
    return httpx.Response(
        200,
        headers={"content-type": "text/event-stream"},
        content=_sse_body(chunks),
    )


def _sse_tool_call_response(
    tool_name: str,
    arguments: dict[str, Any],
    *,
    call_id: str = "call_1",
) -> httpx.Response:
    arg_str = json.dumps(arguments, ensure_ascii=False)
    chunks = [
        {
            "choices": [
                {
                    "index": 0,
                    "delta": {
                        "tool_calls": [
                            {
                                "index": 0,
                                "id": call_id,
                                "type": "function",
                                "function": {"name": tool_name, "arguments": arg_str},
                            }
                        ]
                    },
                    "finish_reason": None,
                }
            ]
        },
        {"choices": [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}]},
    ]
    return httpx.Response(
        200,
        headers={"content-type": "text/event-stream"},
        content=_sse_body(chunks),
    )


class _FakeWorkerProc:
    def __init__(self, stdout_payload: bytes, delay_s: float = 0.01) -> None:
        self.pid = 99999
        self.returncode: int | None = None
        self._stdout_payload = stdout_payload
        self._delay_s = delay_s
        self._cancelled = False

    async def communicate(self) -> tuple[bytes, bytes]:
        await asyncio.sleep(self._delay_s)
        if self._cancelled:
            self.returncode = -9
            return b"", b"cancelled"
        self.returncode = 0
        return self._stdout_payload, b""

    def kill(self) -> None:
        self._cancelled = True


def _make_settings(tmp_path: Path, **overrides: Any) -> Settings:
    defaults: dict[str, Any] = {
        "gateway_token": "tok-assistant-test",
        "active_engine": "agy",
        "agy_native_audio": False,
        "agy_prewarm_on_startup": False,
        "agy_on_demand_standby": True,
        "agy_idle_sleep_s": 0,
        "public_hardening": True,
        "embedded_ddns_enabled": False,
        "mdns_enabled": False,
        "data_dir": str(tmp_path / "data"),
        "tts_cache_enabled": False,
        "memory_enabled": True,
        "memory_auto_extract": False,
        "pc_agent_enabled": True,
        "pc_agent_allow_public": False,
        "openai_base_url": "https://api.deepseek.com/v1",
        "openai_api_key": "sk-test-deepseek-key",
        "openai_model": "deepseek-chat",
        "openai_supports_vision": False,
    }
    defaults.update(overrides)
    return Settings(_env_file=None, **defaults)


def _make_toolbox(tmp_path: Path, settings: Settings, *, process_launcher: Any = None):
    sandbox_root = tmp_path / "sandbox"
    sandbox_root.mkdir(parents=True, exist_ok=True)
    sandbox = PathSandbox(
        settings=settings,
        allowed_roots=[sandbox_root],
        folder_aliases={"desktop": sandbox_root, "workspace": sandbox_root},
    )

    async def _default_launcher(cmd: list[str], cwd: Path) -> _FakeWorkerProc:
        return _FakeWorkerProc(
            json.dumps({"response": "后台整理完成，生成了 1 份摘要报告。"}, ensure_ascii=False).encode("utf-8"),
            delay_s=0.05,
        )

    toolbox = create_agent_toolbox(
        settings,
        sandbox=sandbox,
        db_path=settings.data_path / "assistant.db",
        process_launcher=process_launcher or _default_launcher,
        toast_fn=lambda title, msg: True,
        ddgs_search_fn=lambda q, n: [{"title": f"Result for {q}", "url": "https://example.com", "snippet": "ok"}],
        reminder_interval_s=3600.0,
    )
    return toolbox, sandbox_root


# ---------------------------------------------------------------------------
# 1. Voice confirmation helper separation
# ---------------------------------------------------------------------------


def test_voice_commands_confirmation_helper_separation() -> None:
    # Never fires when there is no pending confirmation
    assert detect_pending_confirmation_reply("确认执行", has_pending_action=False) is None
    assert detect_pending_confirmation_reply("取消", has_pending_action=False) is None

    # Clean confirm/cancel when a pending confirmation exists
    assert detect_pending_confirmation_reply("确认执行", has_pending_action=True) == "confirm"
    assert detect_pending_confirmation_reply("好的确认", has_pending_action=True) == "confirm"
    assert detect_pending_confirmation_reply("取消吧", has_pending_action=True) == "cancel"
    assert detect_pending_confirmation_reply("不要执行", has_pending_action=True) == "cancel"

    # Normal chatter or ambiguous speech must not be hijacked
    assert detect_pending_confirmation_reply("好的，今天天气怎么样", has_pending_action=True) is None
    assert detect_pending_confirmation_reply("帮我查一下上海天气", has_pending_action=True) is None
    assert detect_pending_confirmation_reply("确认吗？", has_pending_action=True) is None


# ---------------------------------------------------------------------------
# 2. Health, Dashboard State, Config Update & Secret Redaction
# ---------------------------------------------------------------------------


def test_health_dashboard_state_and_config_secret_redaction(tmp_path: Path) -> None:
    env_file = tmp_path / ".env"
    settings = _make_settings(tmp_path)
    toolbox, _ = _make_toolbox(tmp_path, settings)
    app = gateway_main.create_app(
        settings,
        asr=QueueASR(),
        agy_engine=RecordingVisionEngine(),
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
        env_path=env_file,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # Unauth public /v1/health strictly leaks nothing beyond ok/auth_ok
        r_pub_unauth = client.get("/v1/health", headers={"X-Public-Edge": "1"})
        assert r_pub_unauth.status_code == 200
        assert r_pub_unauth.json() == {"ok": True, "auth_ok": False}

        # Authenticated /v1/health includes active persona alongside existing fields
        r_auth = client.get("/v1/health", headers={**auth, "X-Public-Edge": "1"})
        assert r_auth.status_code == 200
        hdata = r_auth.json()
        assert hdata["ok"] is True
        assert hdata["auth_ok"] is True
        assert hdata["persona"] == "dafeiyu"
        assert hdata["engine"] == "agy"

        # Dashboard state exposes full Phase 4 contract fields
        r_state = client.get("/v1/dashboard/state", headers=auth)
        assert r_state.status_code == 200
        st = r_state.json()
        expected_keys = {
            "openai_base_url",
            "openai_model",
            "has_openai_api_key",
            "openai_supports_vision",
            "openai_proxy",
            "openai_presets_json",
            "vision_fallback_engine",
            "vision_fallback_mode",
            "vision_openai_base_url",
            "has_vision_openai_api_key",
            "vision_openai_model",
            "has_breezeblue_api_key",
            "breezeblue_voice_id",
            "breezeblue_model_id",
            "breezeblue_language",
            "breezeblue_instructions",
            "breezeblue_proxy",
            "custom_tts_url",
            "custom_tts_format",
            "has_custom_tts_api_key",
            "custom_tts_model",
            "custom_tts_voice",
            "custom_tts_ref_audio",
            "custom_tts_extra_json",
            "active_persona_id",
            "active_persona_name",
            "memory_enabled",
            "memory_auto_extract",
            "pc_agent_enabled",
            "pc_agent_allow_public",
            "pc_agent_allowed_dirs",
            "pc_agent_resolved_roots",
            "pc_agent_confirm_ttl_s",
            "weather_default_city",
            "has_web_search_tavily_key",
            "pending_confirmations_count",
            "running_jobs_count",
            "open_todos_count",
        }
        assert expected_keys.issubset(st.keys())

        # Update config with secrets & save=True -> secrets MUST NOT leak back in JSON
        secrets_payload = {
            "active_engine": "openai_compat",
            "openai_base_url": "https://api.deepseek.com/v1",
            "openai_api_key": "SECRET_OPENAI_999",
            "openai_model": "deepseek-chat",
            "openai_supports_vision": False,
            "vision_fallback_engine": "openai_vision",
            "vision_fallback_mode": "describe_then_persona",
            "vision_openai_base_url": "https://vision.example.com/v1",
            "vision_openai_api_key": "SECRET_VISION_888",
            "vision_openai_model": "qwen-vl-max",
            "tts_provider": "breezeblue",
            "breezeblue_api_key": "SECRET_BREEZE_777",
            "breezeblue_voice_id": "voice-dafeiyu",
            "breezeblue_instructions": "傲娇可爱语速自然",
            "custom_tts_url": "http://127.0.0.1:9880/v1/audio/speech",
            "custom_tts_api_key": "SECRET_CUSTOM_666",
            "web_search_tavily_key": "SECRET_TAVILY_555",
            "weather_default_city": "上海",
            "pc_agent_confirm_ttl_s": 180,
            "memory_enabled": True,
            "memory_auto_extract": True,
            "save": True,
        }
        r_cfg = client.post("/v1/config/engine", json=secrets_payload, headers=auth)
        assert r_cfg.status_code == 200
        cfg_text = r_cfg.text
        for secret in (
            "SECRET_OPENAI_999",
            "SECRET_VISION_888",
            "SECRET_BREEZE_777",
            "SECRET_CUSTOM_666",
            "SECRET_TAVILY_555",
        ):
            assert secret not in cfg_text

        cfg = r_cfg.json()
        assert cfg["saved"] is True
        assert cfg["has_openai_api_key"] is True
        assert cfg["has_vision_openai_api_key"] is True
        assert cfg["has_breezeblue_api_key"] is True
        assert cfg["has_custom_tts_api_key"] is True
        assert cfg["has_web_search_tavily_key"] is True
        assert cfg["weather_default_city"] == "上海"
        assert cfg["pc_agent_confirm_ttl_s"] == 180

        # Dashboard state also redacts all secrets
        r_state2 = client.get("/v1/dashboard/state", headers=auth)
        for secret in (
            "SECRET_OPENAI_999",
            "SECRET_VISION_888",
            "SECRET_BREEZE_777",
            "SECRET_CUSTOM_666",
            "SECRET_TAVILY_555",
        ):
            assert secret not in r_state2.text

        # .env file persisted values
        assert env_file.is_file()
        env_text = env_file.read_text(encoding="utf-8")
        assert "ACTIVE_ENGINE=openai_compat" in env_text
        assert "TTS_PROVIDER=breezeblue" in env_text
        assert "WEATHER_DEFAULT_CITY=上海" in env_text


# ---------------------------------------------------------------------------
# 3. Strict Public-Edge 404 Verification for ALL New Management Routes
# ---------------------------------------------------------------------------


def test_public_edge_blocks_all_new_management_routes_with_404(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    toolbox, _ = _make_toolbox(tmp_path, settings)
    app = gateway_main.create_app(
        settings,
        asr=QueueASR(),
        agy_engine=RecordingVisionEngine(),
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    pub_headers = {
        "X-Public-Edge": "1",
        "Authorization": "Bearer tok-assistant-test",
    }

    blocked_requests: list[tuple[str, str, dict[str, Any] | None]] = [
        ("GET", "/", None),
        ("GET", "/v1/dashboard/state", None),
        ("POST", "/v1/config/engine", {"active_engine": "agy"}),
        ("POST", "/v1/dashboard/test-tts", {"text": "hi"}),
        ("GET", "/v1/personas", None),
        ("POST", "/v1/personas", {"name": "hack", "system_prompt": "x"}),
        ("POST", "/v1/personas/import", {"name": "hack", "text": "x"}),
        ("POST", "/v1/personas/dafeiyu/activate", {}),
        ("DELETE", "/v1/personas/custom_1", None),
        ("GET", "/v1/memory/files", None),
        ("PUT", "/v1/memory/files/user_profile.md", {"content": "x"}),
        ("GET", "/v1/memory/items", None),
        ("POST", "/v1/memory/items", {"content": "x"}),
        ("DELETE", "/v1/memory/items/mem_1234", None),
        ("GET", "/v1/memory/visuals", None),
        ("GET", "/v1/memory/visuals/vis_1234567890ab.jpg", None),
        ("DELETE", "/v1/memory/visuals/vis_1234567890ab", None),
        ("GET", "/v1/assistant/todos", None),
        ("POST", "/v1/assistant/todos", {"title": "x"}),
        ("POST", "/v1/assistant/todos/1/complete", {}),
        ("DELETE", "/v1/assistant/todos/1", None),
        ("GET", "/v1/assistant/notes", None),
        ("POST", "/v1/assistant/notes", {"content": "x"}),
        ("DELETE", "/v1/assistant/notes/1", None),
        ("GET", "/v1/assistant/reminders", None),
        ("POST", "/v1/assistant/reminders", {"message": "x", "time_expr": "10分钟后"}),
        ("DELETE", "/v1/assistant/reminders/1", None),
        ("GET", "/v1/agent/confirmations", None),
        ("POST", "/v1/agent/confirmations/act_1234/approve", {}),
        ("POST", "/v1/agent/confirmations/act_1234/reject", {}),
        ("GET", "/v1/agent/jobs", None),
        ("POST", "/v1/agent/jobs/job_1234/cancel", {}),
        ("GET", "/v1/agent/audit", None),
        ("GET", "/v1/photos/turn_1234.jpg", None),
    ]

    with TestClient(app) as client:
        for method, path, body in blocked_requests:
            if body is not None:
                resp = client.request(method, path, headers=pub_headers, json=body)
            else:
                resp = client.request(method, path, headers=pub_headers)
            assert resp.status_code == 404, f"Expected 404 on public edge for {method} {path}, got {resp.status_code}"


# ---------------------------------------------------------------------------
# 4. Personas CRUD, Import, Activate & TTS Preview (BreezeBlue / CustomHTTP)
# ---------------------------------------------------------------------------


def test_personas_crud_import_activate_and_tts_preview(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    env_file = tmp_path / ".env"
    settings = _make_settings(tmp_path)
    toolbox, _ = _make_toolbox(tmp_path, settings)

    seen_providers: list[tuple[str, str]] = []

    def _fake_factory(s: Settings) -> TTSProvider:
        detail = (
            s.breezeblue_voice_id
            if s.tts_provider == "breezeblue"
            else s.custom_tts_voice
            if s.tts_provider == "custom_http"
            else s.edge_tts_voice
        )
        seen_providers.append((s.tts_provider, detail))
        return RecordingTTS(label=f"{s.tts_provider}:{detail}")

    monkeypatch.setattr(gateway_main, "create_tts_provider", _fake_factory)

    app = gateway_main.create_app(
        settings,
        asr=QueueASR(),
        agy_engine=RecordingVisionEngine(),
        agent_toolbox=toolbox,
        env_path=env_file,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # List built-in personas
        r_list = client.get("/v1/personas", headers=auth)
        assert r_list.status_code == 200
        ids = [p["id"] for p in r_list.json()["personas"]]
        assert "dafeiyu" in ids
        assert "assistant" in ids

        # Create custom persona with BreezeBlue TTS override (using frontend generic keys)
        r_create = client.post(
            "/v1/personas",
            headers=auth,
            json={
                "id": "tech_coach",
                "name": "技术教练",
                "aliases": ["教练"],
                "system_prompt": "你是严谨的架构教练。",
                "speaking_style": "干脆利落",
                "tts_override": {
                    "provider": "breezeblue",
                    "voice_id": "coach-voice-01",
                    "instructions": "冷静专业",
                },
            },
        )
        assert r_create.status_code == 200
        assert r_create.json()["persona"]["id"] == "tech_coach"

        # Invalid tts_override rejected with 400
        r_bad = client.post(
            "/v1/personas",
            headers=auth,
            json={
                "name": "bad",
                "tts_override": {"tts_provider": "nonexistent_tts"},
            },
        )
        assert r_bad.status_code == 400

        # Import persona from Markdown / SillyTavern text
        r_imp = client.post(
            "/v1/personas/import",
            headers=auth,
            json={
                "name": "星际导航员",
                "text": "# 星际导航员\n你是一名冷静幽默的飞船AI，称呼用户为舰长。",
                "aliases": ["导航员"],
            },
        )
        assert r_imp.status_code == 200
        imported_id = r_imp.json()["persona"]["id"]
        assert imported_id

        # Activate & save to .env
        r_act = client.post(
            "/v1/personas/tech_coach/activate",
            headers=auth,
            json={"save": True},
        )
        assert r_act.status_code == 200
        assert r_act.json()["active_persona_id"] == "tech_coach"
        assert "ACTIVE_PERSONA_ID=tech_coach" in env_file.read_text(encoding="utf-8")

        # Preview BreezeBlue TTS (explicit provider + persona_id)
        r_preview_bb = client.post(
            "/v1/dashboard/test-tts",
            headers=auth,
            json={
                "text": "清风蓝测试语音",
                "persona_id": "tech_coach",
                "breezeblue_api_key": "bb-test-key",
            },
        )
        assert r_preview_bb.status_code == 200
        bb_data = r_preview_bb.json()
        assert bb_data["provider"] == "breezeblue:coach-voice-01"
        assert base64.b64decode(bb_data["audio_base64"]).startswith(b"breezeblue:coach-voice-01:")

        # Preview Custom HTTP TTS
        r_preview_custom = client.post(
            "/v1/dashboard/test-tts",
            headers=auth,
            json={
                "text": "自定义语音测试",
                "tts_provider": "custom_http",
                "custom_tts_url": "http://127.0.0.1:9880/v1/audio/speech",
                "custom_tts_voice": "cosy-v1",
            },
        )
        assert r_preview_custom.status_code == 200
        assert r_preview_custom.json()["provider"] == "custom_http:cosy-v1"

        # Delete imported persona succeeds; deleting active persona falls back to dafeiyu; nonexistent -> 404
        assert client.delete(f"/v1/personas/{imported_id}", headers=auth).status_code == 200
        r_del_active = client.delete("/v1/personas/tech_coach", headers=auth)
        assert r_del_active.status_code == 200
        assert r_del_active.json()["active_persona_id"] == "dafeiyu"
        assert client.delete("/v1/personas/does_not_exist", headers=auth).status_code == 404


# ---------------------------------------------------------------------------
# 5. Memory Files/Items + Todos/Notes/Reminders REST CRUD
# ---------------------------------------------------------------------------


def test_memory_and_assistant_todos_notes_reminders_crud(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    toolbox, _ = _make_toolbox(tmp_path, settings)
    app = gateway_main.create_app(
        settings,
        asr=QueueASR(),
        agy_engine=RecordingVisionEngine(),
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # Memory Markdown files
        r_files = client.get("/v1/memory/files", headers=auth)
        assert r_files.status_code == 200
        assert set(r_files.json()["files"].keys()) == {"user_profile.md", "persona_notes.md"}

        r_put = client.put(
            "/v1/memory/files/user_profile.md",
            headers=auth,
            json={"content": "# 用户画像\n- 喜欢手冲咖啡\n"},
        )
        assert r_put.status_code == 200
        assert "手冲咖啡" in r_put.json()["content"]

        # Reject invalid markdown filename
        assert (
            client.put(
                "/v1/memory/files/evil.md",
                headers=auth,
                json={"content": "nope"},
            ).status_code
            == 400
        )

        # Memory items CRUD
        r_madd = client.post(
            "/v1/memory/items",
            headers=auth,
            json={"content": "常用开发语言是 Python 和 Kotlin", "kind": "fact", "tags": ["技术", "开发"]},
        )
        assert r_madd.status_code == 200
        mem_id = r_madd.json()["item"]["id"]

        r_mlist = client.get("/v1/memory/items", params={"q": "Kotlin"}, headers=auth)
        assert r_mlist.status_code == 200
        assert any(m["id"] == mem_id for m in r_mlist.json()["items"])

        assert client.delete(f"/v1/memory/items/{mem_id}", headers=auth).status_code == 200
        assert client.delete(f"/v1/memory/items/{mem_id}", headers=auth).status_code == 404

        # Todos CRUD
        r_tadd = client.post(
            "/v1/assistant/todos",
            headers=auth,
            json={"title": "提交周报", "due_at": "今晚8点", "priority": "high"},
        )
        assert r_tadd.status_code == 200
        todo_id = r_tadd.json()["todo"]["id"]

        r_tlist = client.get("/v1/assistant/todos", headers=auth)
        assert r_tlist.status_code == 200
        assert any(t["id"] == todo_id and t["status"] == "open" for t in r_tlist.json()["todos"])

        r_tdone = client.post(f"/v1/assistant/todos/{todo_id}/complete", headers=auth)
        assert r_tdone.status_code == 200

        assert client.delete(f"/v1/assistant/todos/{todo_id}", headers=auth).status_code == 200

        # Flash notes CRUD
        r_nadd = client.post(
            "/v1/assistant/notes",
            headers=auth,
            json={"content": "新版本眼镜需要优化首句 TTS 延迟", "tags": ["灵感"]},
        )
        assert r_nadd.status_code == 200
        note_id = r_nadd.json()["note"]["id"]

        r_nlist = client.get("/v1/assistant/notes", params={"q": "TTS"}, headers=auth)
        assert r_nlist.status_code == 200
        assert any(n["id"] == note_id for n in r_nlist.json()["notes"])
        assert client.delete(f"/v1/assistant/notes/{note_id}", headers=auth).status_code == 200

        # Reminders CRUD
        r_radd = client.post(
            "/v1/assistant/reminders",
            headers=auth,
            json={"message": "喝水休息一下", "time_expr": "30分钟后"},
        )
        assert r_radd.status_code == 200
        rem_id = r_radd.json()["reminder"]["id"]

        r_rlist = client.get("/v1/assistant/reminders", headers=auth)
        assert r_rlist.status_code == 200
        assert any(r["id"] == rem_id for r in r_rlist.json()["reminders"])
        assert client.delete(f"/v1/assistant/reminders/{rem_id}", headers=auth).status_code == 200


# ---------------------------------------------------------------------------
# 6. Voice Persona Switch + Per-Persona TTS Override
# ---------------------------------------------------------------------------


def test_voice_persona_switch_and_per_persona_tts_override(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    created_tts: dict[str, RecordingTTS] = {}

    def _fake_factory(s: Settings) -> TTSProvider:
        key = f"{s.tts_provider}:{s.edge_tts_voice}"
        prov = RecordingTTS(label=key)
        created_tts[key] = prov
        return prov

    monkeypatch.setattr(gateway_main, "create_tts_provider", _fake_factory)

    settings = _make_settings(tmp_path, edge_tts_voice="zh-CN-XiaoxiaoNeural")
    toolbox, _ = _make_toolbox(tmp_path, settings)
    asr = QueueASR(["切换极简效率助手", "切换海盗船长", "切回大肥鱼"])
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=RecordingVisionEngine(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # Create a custom persona with a distinct Edge TTS voice override
        r_up = client.post(
            "/v1/personas",
            headers=auth,
            json={
                "id": "pirate_cap",
                "name": "海盗船长",
                "aliases": ["船长"],
                "system_prompt": "你是豪爽的船长。",
                "tts_override": {
                    "tts_provider": "edge",
                    "edge_tts_voice": "zh-CN-YunxiNeural",
                },
            },
        )
        assert r_up.status_code == 200

        # 1) Voice switch to built-in assistant (uses global TTS XiaoxiaoNeural)
        r1 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-persona"},
        )
        assert r1.status_code == 200
        d1 = r1.json()
        assert d1["control_action"] == "switch_persona:assistant"
        assert d1["persona"] == "assistant"
        assert base64.b64decode(d1["audio_base64"]).startswith(b"edge:zh-CN-XiaoxiaoNeural:")

        # 2) Voice switch to pirate_cap -> confirmation itself speaks with YunxiNeural!
        r2 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-persona"},
        )
        assert r2.status_code == 200
        d2 = r2.json()
        assert d2["control_action"] == "switch_persona:pirate_cap"
        assert d2["persona"] == "pirate_cap"
        assert base64.b64decode(d2["audio_base64"]).startswith(b"edge:zh-CN-YunxiNeural:")

        # 3) Voice switch back to dafeiyu -> reverts cleanly to global XiaoxiaoNeural
        r3 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-persona"},
        )
        assert r3.status_code == 200
        d3 = r3.json()
        assert d3["control_action"] == "switch_persona:dafeiyu"
        assert d3["persona"] == "dafeiyu"
        assert base64.b64decode(d3["audio_base64"]).startswith(b"edge:zh-CN-XiaoxiaoNeural:")


# ---------------------------------------------------------------------------
# 7. Explicit Remember/Forget + Async Extraction + Recall & Notice Injection
# ---------------------------------------------------------------------------


def test_memory_explicit_auto_extract_recall_and_due_notices_injection(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path, memory_enabled=True, memory_auto_extract=True)
    toolbox, _ = _make_toolbox(tmp_path, settings)
    agy = RecordingVisionEngine(text_answer="好的，帮你推荐一杯冰美式。")
    extracted_calls: list[str] = []

    async def _fake_memory_llm(prompt: str) -> dict[str, Any]:
        extracted_calls.append(prompt)
        return {
            "memories": [
                {
                    "kind": "preference",
                    "content": "用户平时下班后喜欢去健身房跑步",
                    "tags": ["运动", "健身"],
                    "importance": 0.85,
                }
            ],
            "profile_updates": [],
            "persona_notes": [],
        }

    asr = QueueASR(
        [
            "记住我最喜欢喝无糖冰美式咖啡",
            "帮我推荐一杯提神咖啡",
            "我下班后想运动一下",
            "忘掉无糖冰美式咖啡",
            "再来推荐一杯咖啡",
        ]
    )
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=agy,
        tts_provider=RecordingTTS(),
        memory_llm_fn=_fake_memory_llm,
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # 1) Explicit remember fast path (does NOT invoke LLM)
        r1 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-mem"},
        )
        assert r1.status_code == 200
        assert r1.json()["control_action"] == "memory_remember"
        assert len(agy.text_calls) == 0

        # Seed a real due reminder & a real completed background job in SQLite
        from datetime import datetime, timedelta

        notes_store = app.state.gateway.agent.notes_store
        notes_store.set_reminder_sync("记得吃维生素D", "1分钟后")
        notes_store.claim_due_reminders_sync(now=datetime.now() + timedelta(minutes=5))

        wm = app.state.gateway.agent.worker_manager
        wm._insert_job_sync(
            job_id="job_demo",
            title="整理桌面文档",
            instruction="整理文档",
            workdir=str(tmp_path),
            session_id="s-mem",
        )
        wm._update_job_sync(
            "job_demo",
            status="completed",
            output_summary="已归类 5 个文件",
            notified_voice=0,
        )

        # 2) Subsequent turn injects recalled memory + due reminder + finished job into system_prompt
        r2 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-mem"},
        )
        assert r2.status_code == 200
        assert len(agy.text_calls) == 1
        prompt_turn2 = agy.text_calls[0]["system_prompt"]
        assert "无糖冰美式" in prompt_turn2
        assert "记得吃维生素D" in prompt_turn2
        assert "整理桌面文档" in prompt_turn2

        # Drain async background extraction triggered by turn 2
        asyncio.run(app.state.gateway.memory_extractor.drain())
        assert len(extracted_calls) >= 1

        # 3) Turn 3 recalls the auto-extracted gym memory
        r3 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-mem"},
        )
        assert r3.status_code == 200
        assert "健身房跑步" in agy.text_calls[1]["system_prompt"]

        # 4) Explicit forget archives "无糖冰美式"
        r4 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-mem"},
        )
        assert r4.status_code == 200
        assert r4.json()["control_action"] == "memory_forget"

        # 5) Turn 5 no longer recalls the forgotten coffee memory
        r5 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-mem"},
        )
        assert r5.status_code == 200
        assert "无糖冰美式" not in agy.text_calls[2]["system_prompt"]


# ---------------------------------------------------------------------------
# 8. Visual Memory Capture -> Album API -> Recall on Later Question
# ---------------------------------------------------------------------------


def test_visual_memory_capture_gallery_and_recall_end_to_end(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    toolbox, _ = _make_toolbox(tmp_path, settings)
    agy = RecordingVisionEngine(text_answer="你的门禁卡放在玄关黑色托盘里。")
    asr = QueueASR(["帮我记住我把门禁卡放这里了", "我门禁卡放哪了"])
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=agy,
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}
    photo_bytes = _fake_jpg(b"KEYCARD")

    with TestClient(app) as client:
        # Step 1: Voice command triggers need_photo with vision_intent="visual_memory"
        r1 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-vmem"},
        )
        assert r1.status_code == 200
        d1 = r1.json()
        assert d1["status"] == "need_photo"
        assert d1["vision_intent"] == "visual_memory"
        turn_id = d1["turn_id"]

        # Step 2: Upload glasses photo -> extracts caption & saves visual memory
        r2 = client.post(
            f"/v1/turn/{turn_id}/photo",
            headers=auth,
            files={"image": ("snap.jpg", photo_bytes, "image/jpeg")},
        )
        assert r2.status_code == 200
        d2 = r2.json()
        assert d2["status"] == "done"
        assert d2["visual_memory_saved"] is True
        assert "玄关黑色托盘" in d2["answer"]

        # Step 3: Verify Visual Memory Album REST API + JPEG fetch
        r_vis = client.get("/v1/memory/visuals", params={"q": "门禁卡"}, headers=auth)
        assert r_vis.status_code == 200
        visuals = r_vis.json()["visuals"]
        assert len(visuals) == 1
        vis_id = visuals[0]["id"]
        assert visuals[0]["photo_url"] == f"/v1/memory/visuals/{vis_id}.jpg"
        assert visuals[0]["location_hint"] == "玄关黑色托盘里"

        r_jpg = client.get(visuals[0]["photo_url"], headers=auth)
        assert r_jpg.status_code == 200
        assert r_jpg.content == photo_bytes

        # Reject invalid visual id with 400
        assert client.get("/v1/memory/visuals/bad!.jpg", headers=auth).status_code == 400

        # Step 4: Ask later "我门禁卡放哪了" -> visual memory injected into system_prompt
        r3 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-vmem"},
        )
        assert r3.status_code == 200
        assert len(agy.text_calls) == 1
        assert "玄关黑色托盘" in agy.text_calls[0]["system_prompt"]

        # Step 5: Delete visual memory removes both DB record and JPEG file
        assert client.delete(f"/v1/memory/visuals/{vis_id}", headers=auth).status_code == 200
        assert client.get(f"/v1/memory/visuals/{vis_id}.jpg", headers=auth).status_code == 404


# ---------------------------------------------------------------------------
# 9. High-Risk Tool -> Voice Confirm / Cancel & Web Approve / Reject + Jobs
# ---------------------------------------------------------------------------


def test_high_risk_tool_voice_confirm_cancel_and_web_approve_reject(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    trashed_paths: list[str] = []
    monkeypatch.setattr(
        "app.services.agent.tools_files.send2trash",
        lambda p: trashed_paths.append(str(p)),
    )

    settings = _make_settings(
        tmp_path,
        active_engine="openai_compat",
        openai_supports_vision=False,
    )
    toolbox, sandbox_root = _make_toolbox(tmp_path, settings)

    file_a = sandbox_root / "old_a.txt"
    file_b = sandbox_root / "old_b.txt"
    file_c = sandbox_root / "old_c.txt"
    file_a.write_text("alpha", encoding="utf-8")
    file_b.write_text("beta", encoding="utf-8")
    file_c.write_text("gamma", encoding="utf-8")

    # Scripted MockTransport responses for OpenAICompatibleEngine
    scripted_responses: list[httpx.Response] = [
        # Turn 1: high-risk trash_files(file_a) -> needs confirmation -> follow-up spoken prompt
        _sse_tool_call_response("trash_files", {"paths": [str(file_a)]}, call_id="c1"),
        _sse_text_response("准备把 old_a.txt 移到回收站，请说确认执行或取消。"),
        # Unrelated session says "好的" -> must NOT be hijacked, hits LLM
        _sse_text_response("好的，随时听候差遣。"),
        # Turn 2: high-risk trash_files(file_b) -> voice cancel
        _sse_tool_call_response("trash_files", {"paths": [str(file_b)]}, call_id="c2"),
        _sse_text_response("准备把 old_b.txt 移到回收站，确认执行吗？"),
        # Turn 3: high-risk submit_background_task -> web approve -> job list & cancel
        _sse_tool_call_response(
            "submit_background_task",
            {"title": "汇总项目笔记", "instruction": "整理工作区笔记", "workdir": str(sandbox_root)},
            call_id="c3",
        ),
        _sse_text_response("已准备好提交后台任务汇总项目笔记，请确认执行。"),
        # Turn 4: high-risk trash_files(file_c) -> web reject
        _sse_tool_call_response("trash_files", {"paths": [str(file_c)]}, call_id="c4"),
        _sse_text_response("准备把 old_c.txt 移到回收站，请确认。"),
    ]

    async def _handler(request: httpx.Request) -> httpx.Response:
        assert scripted_responses, f"Unexpected extra OpenAI HTTP call: {request.content.decode('utf-8')}"
        return scripted_responses.pop(0)

    openai_eng = OpenAICompatibleEngine(
        settings,
        transport=httpx.MockTransport(_handler),
    )
    asr = QueueASR(
        [
            "帮我把 old_a.txt 删掉",
            "好的",
            "确认执行",
            "把 old_b.txt 也删掉",
            "取消",
            "帮我后台汇总一下项目笔记",
            "把 old_c.txt 移到回收站",
        ]
    )
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=RecordingVisionEngine(),
        openai_engine=openai_eng,
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # 1) High-risk tool queues confirmation (does NOT execute yet!)
        r1 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-agent"},
        )
        assert r1.status_code == 200
        d1 = r1.json()
        assert d1["pending_confirmation_id"]
        assert d1["tool_calls_count"] == 1
        assert trashed_paths == []

        r_conf = client.get("/v1/agent/confirmations", headers=auth)
        assert r_conf.status_code == 200
        assert r_conf.json()["count"] == 1

        # 2) Different session saying "好的" is NOT hijacked
        r_other = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-other"},
        )
        assert r_other.status_code == 200
        assert r_other.json()["control_action"] == ""
        assert trashed_paths == []

        # 3) Original session says "确认执行" -> executes send2trash!
        r_confirm = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-agent"},
        )
        assert r_confirm.status_code == 200
        assert r_confirm.json()["control_action"] == "confirm_agent_action"
        assert len(trashed_paths) == 1
        assert Path(trashed_paths[0]).name == "old_a.txt"
        assert client.get("/v1/agent/confirmations", headers=auth).json()["count"] == 0

        # 4) Second high-risk tool -> voice "取消" rejects it without deleting
        r_b = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-agent"},
        )
        assert r_b.status_code == 200
        assert r_b.json()["pending_confirmation_id"]

        r_cancel = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-agent"},
        )
        assert r_cancel.status_code == 200
        assert r_cancel.json()["control_action"] == "cancel_agent_action"
        assert len(trashed_paths) == 1

        # 5) High-risk submit_background_task -> Web UI approve -> appears in /v1/agent/jobs
        r_job_req = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-agent"},
        )
        assert r_job_req.status_code == 200
        job_conf_id = r_job_req.json()["pending_confirmation_id"]
        assert job_conf_id

        r_approve = client.post(f"/v1/agent/confirmations/{job_conf_id}/approve", headers=auth)
        assert r_approve.status_code == 200
        assert r_approve.json()["ok"] is True
        job_id = r_approve.json()["result"]["job_id"]

        r_jobs = client.get("/v1/agent/jobs", headers=auth)
        assert r_jobs.status_code == 200
        assert any(j["job_id"] == job_id for j in r_jobs.json()["jobs"])

        r_jcancel = client.post(f"/v1/agent/jobs/{job_id}/cancel", headers=auth)
        assert r_jcancel.status_code == 200

        # 6) Fourth high-risk tool -> Web UI reject
        r_c = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-agent"},
        )
        c_conf_id = r_c.json()["pending_confirmation_id"]
        r_rej = client.post(
            f"/v1/agent/confirmations/{c_conf_id}/reject",
            headers=auth,
            json={"reason": "not_needed"},
        )
        assert r_rej.status_code == 200
        assert r_rej.json()["action"]["status"] == "rejected"

        # 7) Audit log recorded all tool calls & approvals
        r_audit = client.get("/v1/agent/audit", headers=auth)
        assert r_audit.status_code == 200
        assert r_audit.json()["count"] >= 4


# ---------------------------------------------------------------------------
# 10. Public-Edge PC Agent Kill-Switch
# ---------------------------------------------------------------------------


def test_public_edge_pc_agent_kill_switch(tmp_path: Path) -> None:
    settings = _make_settings(
        tmp_path,
        active_engine="openai_compat",
        pc_agent_enabled=True,
        pc_agent_allow_public=False,
    )
    toolbox, _ = _make_toolbox(tmp_path, settings)
    tool_outputs_seen: list[dict[str, Any]] = []

    call_idx = 0

    async def _handler(request: httpx.Request) -> httpx.Response:
        nonlocal call_idx
        body = json.loads(request.content.decode("utf-8"))
        for msg in body.get("messages", []):
            if msg.get("role") == "tool":
                tool_outputs_seen.append(json.loads(msg["content"]))

        call_idx += 1
        if call_idx in (1, 3):
            return _sse_tool_call_response("add_todo", {"title": "买牛奶"}, call_id=f"tc_{call_idx}")
        return _sse_text_response("已处理你的请求。")

    openai_eng = OpenAICompatibleEngine(settings, transport=httpx.MockTransport(_handler))
    asr = QueueASR(["帮我加个买牛奶的待办", "帮我加个买牛奶的待办"])
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=RecordingVisionEngine(),
        openai_engine=openai_eng,
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # 1) Public edge request -> PC Agent tool MUST be blocked!
        r_pub = client.post(
            "/v1/turn",
            headers={**auth, "X-Public-Edge": "1"},
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-pub"},
        )
        assert r_pub.status_code == 200
        assert tool_outputs_seen[-1]["status"] == "blocked"
        assert tool_outputs_seen[-1]["reason"] == "public_edge_locked"
        assert tool_outputs_seen[-1]["message"] == PUBLIC_LOCK_MESSAGE_ZH
        assert client.get("/v1/assistant/todos", headers=auth).json()["count"] == 0

        # Audit log captured blocked public call
        audit_events = client.get("/v1/agent/audit", params={"status": "blocked"}, headers=auth).json()["events"]
        assert any(ev["tool_name"] == "add_todo" and ev["is_public"] is True for ev in audit_events)

        # 2) Same request on LAN (no X-Public-Edge) -> succeeds and persists todo!
        r_lan = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-lan"},
        )
        assert r_lan.status_code == 200
        assert tool_outputs_seen[-1]["status"] == "ok"
        assert client.get("/v1/assistant/todos", headers=auth).json()["count"] == 1


# ---------------------------------------------------------------------------
# 11. OpenAI Compat (Text-Only) + Vision Fallback Coordinator Photo Turn
# ---------------------------------------------------------------------------


def test_openai_compat_vision_fallback_photo_turn_direct_and_describe_modes(
    tmp_path: Path,
) -> None:
    settings = _make_settings(
        tmp_path,
        active_engine="openai_compat",
        openai_supports_vision=False,
        vision_fallback_engine="agy",
        vision_fallback_mode="direct_persona",
    )
    toolbox, _ = _make_toolbox(tmp_path, settings)
    agy = RecordingVisionEngine(photo_answer="你手里拿的是一瓶无糖乌龙茶。")
    openai_requests: list[dict[str, Any]] = []

    async def _handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        openai_requests.append(body)
        return _sse_text_response("哼，这不就是一瓶无糖乌龙茶嘛，挺会挑的。")

    openai_eng = OpenAICompatibleEngine(settings, transport=httpx.MockTransport(_handler))
    asr = QueueASR(["帮我看看我手里拿的是什么", "帮我看看桌上这瓶饮料"])
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=agy,
        openai_engine=openai_eng,
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # Mode 1: direct_persona -> agy answers directly with persona prompt, primary history synced
        r1 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-vis"},
        )
        assert r1.status_code == 200
        assert r1.json()["status"] == "need_photo"
        tid1 = r1.json()["turn_id"]

        r1p = client.post(
            f"/v1/turn/{tid1}/photo",
            headers=auth,
            files={"image": ("snap.jpg", _fake_jpg(b"TEA1"), "image/jpeg")},
        )
        assert r1p.status_code == 200
        assert "无糖乌龙茶" in r1p.json()["answer"]
        assert len(agy.photo_calls) == 1
        assert "大肥鱼" in agy.photo_calls[0]["system_prompt"]
        assert len(openai_requests) == 0
        # Primary OpenAI session history was synced with the fallback exchange
        assert len(openai_eng.get_session_history("s-vis")) == 2

        # Mode 2: switch to describe_then_persona -> agy describes objectively, DeepSeek speaks in persona
        r_sw = client.post(
            "/v1/config/engine",
            headers=auth,
            json={"vision_fallback_mode": "describe_then_persona"},
        )
        assert r_sw.status_code == 200

        r2 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-vis"},
        )
        assert r2.json()["status"] == "need_photo"
        tid2 = r2.json()["turn_id"]

        r2p = client.post(
            f"/v1/turn/{tid2}/photo",
            headers=auth,
            files={"image": ("snap.jpg", _fake_jpg(b"TEA2"), "image/jpeg")},
        )
        assert r2p.status_code == 200
        assert "挺会挑的" in r2p.json()["answer"]
        assert len(agy.photo_calls) == 2
        assert "客观" in agy.photo_calls[1]["system_prompt"]
        assert len(openai_requests) == 1
        user_msg = openai_requests[0]["messages"][-1]["content"]
        assert "无糖乌龙茶" in user_msg


# ---------------------------------------------------------------------------
# 12. Streaming NDJSON `/v1/turn` (`stream=1`) with Persona, Memory & Tools
# ---------------------------------------------------------------------------


def test_streaming_ndjson_with_persona_memory_and_tools(tmp_path: Path) -> None:
    settings = _make_settings(
        tmp_path,
        active_engine="openai_compat",
        openai_supports_vision=False,
    )
    toolbox, _ = _make_toolbox(tmp_path, settings)
    captured_requests: list[dict[str, Any]] = []

    call_n = 0

    async def _handler(request: httpx.Request) -> httpx.Response:
        nonlocal call_n
        captured_requests.append(json.loads(request.content.decode("utf-8")))
        call_n += 1
        if call_n == 1:
            return _sse_tool_call_response("add_todo", {"title": "准备周会PPT"}, call_id="c_stream")
        return _sse_text_response(
            "好啦，已经帮你记下准备周会PPT的待办。记得别熬夜太晚哦！",
            chunk_pieces=["好啦，已经帮你记下准备周会PPT的待办。", "记得别熬夜太晚哦！"],
        )

    openai_eng = OpenAICompatibleEngine(settings, transport=httpx.MockTransport(_handler))
    asr = QueueASR(["帮我加一个准备周会PPT的待办"])
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=RecordingVisionEngine(),
        openai_engine=openai_eng,
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # Seed a memory item that should be recalled into the streaming system_prompt
        client.post(
            "/v1/memory/items",
            headers=auth,
            json={"content": "每周五上午十点有项目周会", "kind": "fact", "tags": ["工作"]},
        )

        with client.stream(
            "POST",
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-stream", "stream": "1"},
        ) as resp:
            assert resp.status_code == 200
            events = [json.loads(line) for line in resp.iter_lines() if line.strip()]

        audio_chunks = [e for e in events if e.get("event") == "audio_chunk"]
        done_events = [e for e in events if e.get("event") == "done"]
        assert len(audio_chunks) >= 2
        assert [c["seq"] for c in audio_chunks] == list(range(len(audio_chunks)))
        assert len(done_events) == 1
        done = done_events[0]
        assert done["persona"] == "dafeiyu"
        assert done["tool_calls_count"] == 1
        assert "周会PPT" in done["answer"]

        # Verify persona + recalled memory + OpenAI tools were all sent on the first call
        first_sys = captured_requests[0]["messages"][0]["content"]
        assert "大肥鱼" in first_sys
        assert "周五上午十点" in first_sys
        assert len(captured_requests[0].get("tools") or []) >= 1

        # Verify tool actually persisted the todo
        todos = client.get("/v1/assistant/todos", headers=auth).json()["todos"]
        assert any(t["title"] == "准备周会PPT" for t in todos)


# ---------------------------------------------------------------------------
# 13. Dashboard Test-Text (Inline Visual Memory) & Public Voice-Confirm Lock
# ---------------------------------------------------------------------------


def test_dashboard_test_text_inline_visual_memory_and_public_confirm_lock(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    trashed: list[str] = []
    monkeypatch.setattr("app.services.agent.tools_files.send2trash", lambda p: trashed.append(str(p)))

    settings = _make_settings(tmp_path, pc_agent_enabled=True, pc_agent_allow_public=False)
    toolbox, sandbox_root = _make_toolbox(tmp_path, settings)
    target = sandbox_root / "keep_me.txt"
    target.write_text("safe", encoding="utf-8")

    # Queue a pending high-risk confirmation on LAN for session "s-lock"
    action = toolbox.confirmations.create(
        "s-lock",
        "trash_files",
        {"paths": [str(target)]},
        "把 keep_me.txt 移入回收站",
        is_public=False,
    )

    asr = QueueASR(["确认执行"])
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=RecordingVisionEngine(),
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # 1) Attempting voice confirm over public edge MUST be blocked while pc_agent_allow_public=False
        r_pub_conf = client.post(
            "/v1/turn",
            headers={**auth, "X-Public-Edge": "1"},
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-lock"},
        )
        assert r_pub_conf.status_code == 200
        assert PUBLIC_LOCK_MESSAGE_ZH in r_pub_conf.json()["answer"]
        assert trashed == []
        # Confirmation must remain pending (not consumed)
        assert any(c["action_id"] == action.action_id for c in client.get("/v1/agent/confirmations", headers=auth).json()["confirmations"])

        # 2) Dashboard test-text with inline image + visual memory intent saves directly to visual album
        r_vmem = client.post(
            "/v1/dashboard/test-text",
            headers=auth,
            data={"text": "记住我把门禁卡放这里了", "session_id": "web-dashboard"},
            files={"image": ("card.jpg", _fake_jpg(b"INLINE"), "image/jpeg")},
        )
        assert r_vmem.status_code == 200
        assert r_vmem.json()["visual_memory_saved"] is True
        assert client.get("/v1/memory/visuals", headers=auth).json()["count"] == 1


# ---------------------------------------------------------------------------
# 14. Regression: Due Notices Preserved Across [NEED_PHOTO], Error & Silent End
# ---------------------------------------------------------------------------


def test_due_notices_preserved_across_llm_need_photo_error_and_silent_end(
    tmp_path: Path,
) -> None:
    from datetime import datetime, timedelta

    class ScriptedTurnEngine(RecordingVisionEngine):
        def __init__(self) -> None:
            super().__init__(photo_answer="好的，我看到了桌上的咖啡杯。")
            self.modes: list[str] = ["need_photo", "error", "ok", "silent_end", "ok"]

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
            tool_executor: Any = None,
        ) -> EngineTurnResult:
            self.text_calls.append(
                {
                    "session_id": session_id,
                    "transcript": transcript,
                    "system_prompt": system_prompt or "",
                }
            )
            mode = self.modes.pop(0)
            if mode == "need_photo":
                return EngineTurnResult(
                    transcript=transcript,
                    answer="",
                    need_photo=True,
                    photo_question="请看桌上是什么",
                    engine_name=self.engine_name,
                    model_name=self._model,
                    llm_latency_ms=10,
                )
            if mode == "error":
                raise RuntimeError("transient backend failure")
            if mode == "silent_end":
                return EngineTurnResult(
                    transcript=transcript,
                    answer="",
                    need_photo=False,
                    end_conversation=True,
                    engine_name=self.engine_name,
                    model_name=self._model,
                    llm_latency_ms=5,
                )
            return EngineTurnResult(
                transcript=transcript,
                answer="好的，没问题。",
                need_photo=False,
                engine_name=self.engine_name,
                model_name=self._model,
                llm_latency_ms=10,
            )

    settings = _make_settings(tmp_path)
    toolbox, _ = _make_toolbox(tmp_path, settings)
    eng = ScriptedTurnEngine()
    asr = QueueASR(["那个杯子满了吗", "今天天气", "今天天气", "嗯先这样", "还在吗"])
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=eng,
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        notes_store = app.state.gateway.agent.notes_store
        wm = app.state.gateway.agent.worker_manager

        # A) LLM [NEED_PHOTO] must carry popped notices onto PendingTurn -> delivered on /photo!
        notes_store.set_reminder_sync("记得开项目例会", "1分钟后")
        notes_store.claim_due_reminders_sync(now=datetime.now() + timedelta(minutes=5))
        wm._insert_job_sync(
            job_id="job_carry",
            title="编译固件",
            instruction="build",
            workdir=str(tmp_path),
            session_id="s-notice",
        )
        wm._update_job_sync(
            "job_carry",
            status="completed",
            output_summary="编译成功",
            notified_voice=0,
        )

        r1 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-notice"},
        )
        assert r1.status_code == 200
        assert r1.json()["status"] == "need_photo"
        tid1 = r1.json()["turn_id"]

        r1p = client.post(
            f"/v1/turn/{tid1}/photo",
            headers=auth,
            files={"image": ("cup.jpg", _fake_jpg(b"CUP"), "image/jpeg")},
        )
        assert r1p.status_code == 200
        assert len(eng.photo_calls) == 1
        photo_prompt = eng.photo_calls[0]["system_prompt"]
        assert "记得开项目例会" in photo_prompt
        assert "编译固件" in photo_prompt

        # B) Engine failure on Turn 1 must requeue popped notices -> delivered on Turn 2!
        notes_store.set_reminder_sync("记得取快递", "1分钟后")
        notes_store.claim_due_reminders_sync(now=datetime.now() + timedelta(minutes=5))

        r_err = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-notice"},
        )
        assert r_err.status_code == 502

        r_retry = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-notice"},
        )
        assert r_retry.status_code == 200
        assert "记得取快递" in eng.text_calls[-1]["system_prompt"]

        # C) Silent end_conversation must requeue popped notices -> delivered on next turn!
        notes_store.set_reminder_sync("记得给花浇水", "1分钟后")
        notes_store.claim_due_reminders_sync(now=datetime.now() + timedelta(minutes=5))

        r_end = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-notice"},
        )
        assert r_end.status_code == 200
        assert r_end.json()["end_conversation"] is True

        r_next = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-notice"},
        )
        assert r_next.status_code == 200
        assert "记得给花浇水" in eng.text_calls[-1]["system_prompt"]


# ---------------------------------------------------------------------------
# 15. Regression: memory_enabled=False Gates Visual Memory Capture
# ---------------------------------------------------------------------------


def test_memory_disabled_blocks_visual_memory_capture(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path, memory_enabled=False, memory_auto_extract=False)
    toolbox, _ = _make_toolbox(tmp_path, settings)
    agy = RecordingVisionEngine(photo_answer="这是一张白色门禁卡。", text_answer="这是一张白色门禁卡。")
    asr = QueueASR(["帮我记住我把门禁卡放这里了"])
    app = gateway_main.create_app(
        settings,
        asr=asr,
        agy_engine=agy,
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # 1) 2-step flow falls back to "inspect" instead of "visual_memory"
        r1 = client.post(
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-nomem"},
        )
        assert r1.status_code == 200
        d1 = r1.json()
        assert d1["status"] == "need_photo"
        assert d1["vision_intent"] == "inspect"

        r1p = client.post(
            f"/v1/turn/{d1['turn_id']}/photo",
            headers=auth,
            files={"image": ("card.jpg", _fake_jpg(b"NOMEM"), "image/jpeg")},
        )
        assert r1p.status_code == 200
        assert r1p.json()["visual_memory_saved"] is False
        assert client.get("/v1/memory/visuals", headers=auth).json()["count"] == 0

        # 2) Inline image on /v1/dashboard/test-text also respects memory_enabled=False
        r_inline = client.post(
            "/v1/dashboard/test-text",
            headers=auth,
            data={"text": "帮我记住我把门禁卡放这里了", "session_id": "web-dashboard"},
            files={"image": ("card.jpg", _fake_jpg(b"NOMEM2"), "image/jpeg")},
        )
        assert r_inline.status_code == 200
        assert r_inline.json()["visual_memory_saved"] is False
        assert client.get("/v1/memory/visuals", headers=auth).json()["count"] == 0
        visuals_dir = settings.data_path / "memory" / "visuals"
        assert not list(visuals_dir.glob("*.jpg")) if visuals_dir.exists() else True


# ---------------------------------------------------------------------------
# 16. Regression: Native-Audio Streaming Pending Confirm & Persona Switch
# ---------------------------------------------------------------------------


def test_native_audio_streaming_confirmation_and_persona_switch(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    trashed: list[str] = []
    monkeypatch.setattr("app.services.agent.tools_files.send2trash", lambda p: trashed.append(str(p)))

    class FakeNativeAudioEngine(RecordingVisionEngine):
        def __init__(self, transcripts: list[str]) -> None:
            super().__init__()
            self._transcripts = list(transcripts)
            self.received_callbacks: list[bool] = []

        @property
        def supports_native_audio(self) -> bool:
            return True

        async def run_audio_turn_stream(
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
            tool_executor: Any = None,
            on_text_chunk: Any = None,
        ) -> EngineTurnResult:
            self.received_callbacks.append(on_text_chunk is not None)
            transcript = self._transcripts.pop(0)
            hallucination = "这是不应该泄露的幻觉回复。"
            if on_text_chunk is not None:
                await invoke_text_chunk(on_text_chunk, hallucination)
            return EngineTurnResult(
                transcript=transcript,
                answer=hallucination,
                need_photo=False,
                engine_name=self.engine_name,
                model_name=self._model,
                llm_latency_ms=10,
            )

    settings = _make_settings(
        tmp_path,
        agy_native_audio=True,
        pc_agent_enabled=True,
        pc_agent_allow_public=False,
    )
    toolbox, sandbox_root = _make_toolbox(tmp_path, settings)
    target = sandbox_root / "native_del.txt"
    target.write_text("bye", encoding="utf-8")

    toolbox.confirmations.create(
        "s-native",
        "trash_files",
        {"paths": [str(target)]},
        "把 native_del.txt 移入回收站",
        is_public=False,
    )

    native_eng = FakeNativeAudioEngine(["确认执行", "确认执行", "切换极简效率助手"])
    app = gateway_main.create_app(
        settings,
        asr=QueueASR(),
        agy_engine=native_eng,
        tts_provider=RecordingTTS(),
        agent_toolbox=toolbox,
    )
    auth = {"Authorization": "Bearer tok-assistant-test"}

    with TestClient(app) as client:
        # 1) Public edge + pending confirmation -> NO LLM audio leaked, speaks public-lock refusal
        with client.stream(
            "POST",
            "/v1/turn",
            headers={**auth, "X-Public-Edge": "1"},
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-native", "stream": "1"},
        ) as resp:
            assert resp.status_code == 200
            ev1 = [json.loads(line) for line in resp.iter_lines() if line.strip()]
        chunks1 = [e["text"] for e in ev1 if e.get("event") == "audio_chunk"]
        assert native_eng.received_callbacks[0] is False
        assert not any("幻觉" in c for c in chunks1)
        assert any(PUBLIC_LOCK_MESSAGE_ZH in c for c in chunks1)
        assert trashed == []

        # 2) LAN + pending confirmation -> NO LLM audio leaked, executes send2trash & speaks outcome
        with client.stream(
            "POST",
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-native", "stream": "1"},
        ) as resp:
            assert resp.status_code == 200
            ev2 = [json.loads(line) for line in resp.iter_lines() if line.strip()]
        chunks2 = [e["text"] for e in ev2 if e.get("event") == "audio_chunk"]
        done2 = [e for e in ev2 if e.get("event") == "done"][0]
        assert native_eng.received_callbacks[1] is False
        assert not any("幻觉" in c for c in chunks2)
        assert done2["control_action"] == "confirm_agent_action"
        assert len(chunks2) >= 1
        assert len(trashed) == 1

        # 3) Persona switch during native-audio streaming still speaks persona confirmation (never dropped)
        with client.stream(
            "POST",
            "/v1/turn",
            headers=auth,
            files={"audio": ("a.wav", _fake_wav(), "audio/wav")},
            data={"session_id": "s-native", "stream": "1"},
        ) as resp:
            assert resp.status_code == 200
            ev3 = [json.loads(line) for line in resp.iter_lines() if line.strip()]
        chunks3 = [e["text"] for e in ev3 if e.get("event") == "audio_chunk"]
        done3 = [e for e in ev3 if e.get("event") == "done"][0]
        assert done3["control_action"] == "switch_persona:assistant"
        assert any("已切换到" in c for c in chunks3)
