from __future__ import annotations

import asyncio
import base64
import json
from pathlib import Path
from typing import Any
from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.services.engines.agy_engine import (
    AgyEngine,
    parse_acp_structured_turn,
)
from tests.conftest import FakeASR, FakeTTSProvider, make_jpeg_bytes, make_wav_bytes


class MockAcpSubprocess:
    """In-memory mock of `agy acp --dangerously-skip-permissions` stdio JSON-RPC 2.0 stream."""

    def __init__(
        self,
        *,
        prompt_handlers: list[Any],
        crash_on_prompt_calls: set[int] | None = None,
    ) -> None:
        self._prompt_handlers = prompt_handlers
        self._crash_on_prompt_calls = crash_on_prompt_calls or set()
        self.returncode: int | None = None
        self._stdout_queue: asyncio.Queue[bytes] = asyncio.Queue()
        self._stderr_queue: asyncio.Queue[bytes] = asyncio.Queue()
        self._session_counter = 0
        self._prompt_call_count = 0
        self.methods_seen: list[tuple[str, dict[str, Any]]] = []
        self.terminated = False
        self.killed = False

        self.stdin = _MockStdin(self)
        self.stdout = _MockStreamReader(self._stdout_queue)
        self.stderr = _MockStreamReader(self._stderr_queue)

    def _emit(self, obj: dict[str, Any]) -> None:
        self._stdout_queue.put_nowait((json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8"))

    def _emit_eof(self) -> None:
        self._stdout_queue.put_nowait(b"")
        self._stderr_queue.put_nowait(b"")

    def handle_client_line(self, raw_line: bytes) -> None:
        msg = json.loads(raw_line.decode("utf-8"))
        req_id = msg.get("id")
        method = msg.get("method")
        params = msg.get("params") or {}
        self.methods_seen.append((str(method), params))

        if method == "initialize":
            self._emit(
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "protocolVersion": 1,
                        "agentCapabilities": {
                            "promptCapabilities": {
                                "image": True,
                                "audio": True,
                                "embeddedContext": True,
                            }
                        },
                    },
                }
            )
            return

        if method == "session/new":
            self._session_counter += 1
            self._emit(
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "sessionId": f"acp-sid-{self._session_counter}",
                        "models": {"availableModels": []},
                    },
                }
            )
            return

        if method == "session/set_model":
            self._emit({"jsonrpc": "2.0", "id": req_id, "result": {}})
            return

        if method == "session/prompt":
            self._prompt_call_count += 1
            if self._prompt_call_count in self._crash_on_prompt_calls:
                self.returncode = 1
                self._emit_eof()
                return

            handler = self._prompt_handlers.pop(0)
            reply_text, usage = handler(params) if callable(handler) else handler
            # Emit streamed agent_message_chunk notifications
            mid = max(1, len(reply_text) // 2)
            for part in (reply_text[:mid], reply_text[mid:]):
                if part:
                    self._emit(
                        {
                            "jsonrpc": "2.0",
                            "method": "session/update",
                            "params": {
                                "sessionId": params.get("sessionId"),
                                "update": {
                                    "sessionUpdate": "agent_message_chunk",
                                    "content": {"type": "text", "text": part},
                                },
                            },
                        }
                    )
            self._emit(
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "stopReason": "end_turn",
                        "usage": usage,
                    },
                }
            )
            return

        self._emit(
            {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32601, "message": f"Unknown method {method}"},
            }
        )

    def terminate(self) -> None:
        self.terminated = True
        self.returncode = 0
        self._emit_eof()

    def kill(self) -> None:
        self.killed = True
        self.returncode = -9
        self._emit_eof()

    async def wait(self) -> int:
        if self.returncode is None:
            self.returncode = 0
        return self.returncode


class _MockStdin:
    def __init__(self, parent: MockAcpSubprocess) -> None:
        self._parent = parent
        self._buf = bytearray()
        self._closed = False

    def is_closing(self) -> bool:
        return self._closed

    def write(self, data: bytes) -> None:
        if self._closed or self._parent.returncode is not None:
            raise BrokenPipeError("mock stdin closed")
        self._buf.extend(data)
        while b"\n" in self._buf:
            idx = self._buf.index(b"\n")
            line = bytes(self._buf[: idx + 1])
            del self._buf[: idx + 1]
            self._parent.handle_client_line(line)

    async def drain(self) -> None:
        await asyncio.sleep(0)

    def close(self) -> None:
        self._closed = True


class _MockStreamReader:
    def __init__(self, queue: asyncio.Queue[bytes]) -> None:
        self._queue = queue

    async def readline(self) -> bytes:
        return await self._queue.get()


def test_parse_acp_structured_turn_robustness():
    # Clean JSON
    obj, is_json = parse_acp_structured_turn(
        '{"transcript":"你好","need_photo":false,"photo_question":"","answer":"你好呀！"}'
    )
    assert is_json is True
    assert obj["transcript"] == "你好"
    assert obj["need_photo"] is False
    assert obj["answer"] == "你好呀！"

    # Markdown code-fenced JSON with leading chatter
    fenced = '好的，结果如下：\n```json\n{"transcript":"这是什么","need_photo":true,"photo_question":"看物体","answer":""}\n```'
    obj2, is_json2 = parse_acp_structured_turn(fenced)
    assert is_json2 is True
    assert obj2["need_photo"] is True
    assert obj2["photo_question"] == "看物体"

    # Graceful fallback on plain `[NEED_PHOTO]`
    obj3, is_json3 = parse_acp_structured_turn("[NEED_PHOTO] 查看面前屏幕报错", fallback_transcript="看报错")
    assert is_json3 is False
    assert obj3["need_photo"] is True
    assert obj3["photo_question"] == "查看面前屏幕报错"

    # Graceful fallback on plain prose (never crashes)
    obj4, is_json4 = parse_acp_structured_turn("今天北京晴天，气温二十度。")
    assert is_json4 is False
    assert obj4["need_photo"] is False
    assert "晴天" in obj4["answer"]


@pytest.mark.asyncio
async def test_agy_acp_prewarm_pool_inline_wav_photo_and_model_hotswitch(tmp_path: Path):
    settings = Settings(
        _env_file=None,
        agy_transport="acp",
        agy_native_audio=True,
        agy_model="gemini-4-hydrogen-low",
    )
    engine = AgyEngine(settings)
    assert engine.supports_native_audio is True

    prompt_log: list[dict[str, Any]] = []

    def _on_prewarm(params: dict[str, Any]):
        prompt_log.append(params)
        return "OK", {"inputTokens": 16500, "cachedReadTokens": 0, "totalTokens": 16505}

    def _on_audio_need_photo(params: dict[str, Any]):
        prompt_log.append(params)
        return (
            json.dumps(
                {
                    "transcript": "帮我看看手里这是什么",
                    "need_photo": True,
                    "photo_question": "看看手里物体",
                    "answer": "",
                },
                ensure_ascii=False,
            ),
            {"inputTokens": 16600, "cachedReadTokens": 16303, "totalTokens": 16640},
        )

    def _on_photo_turn(params: dict[str, Any]):
        prompt_log.append(params)
        return (
            "这是一个印着白色 XIAOLINK 字样的红色标牌。",
            {"inputTokens": 16900, "cachedReadTokens": 16303, "totalTokens": 16935},
        )

    def _on_neon_turn(params: dict[str, Any]):
        prompt_log.append(params)
        return (
            json.dumps(
                {
                    "transcript": "深入解释一下蓝牙低功耗音频",
                    "need_photo": False,
                    "photo_question": "",
                    "answer": "低功耗蓝牙音频采用LC3编解码，在更低码率下保持清晰语音。",
                },
                ensure_ascii=False,
            ),
            {"inputTokens": 17100, "cachedReadTokens": 16303, "totalTokens": 17160},
        )

    mock_proc = MockAcpSubprocess(
        prompt_handlers=[_on_prewarm, _on_audio_need_photo, _on_photo_turn, _on_neon_turn]
    )
    spawn_cmds: list[tuple[str, ...]] = []

    async def fake_spawn(*cmd, **kwargs):
        spawn_cmds.append(cmd)
        return mock_proc

    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        # 1. Pre-warm creates 1-slot warm pool session (acp-sid-1) in readonly sandbox by default
        warm = await engine.ensure_prewarmed()
        assert warm["warmed"] is True
        assert len(spawn_cmds) == 1
        assert "acp" in spawn_cmds[0]
        assert "--dangerously-skip-permissions" not in spawn_cmds[0]

        st = engine.get_acp_status()
        assert st["agy_acp_ready"] is True
        assert st["agy_acp_warmed"] is True
        assert st["agy_acp_model"] == "gemini-4-hydrogen-low"

        # 2. First incoming glasses session binds directly to pre-warmed acp-sid-1 & sends inline WAV!
        wav_bytes = make_wav_bytes()
        r1 = await engine.run_audio_turn("glasses-session-1", wav_bytes, language="zh")
        assert r1.need_photo is True
        assert r1.transcript == "帮我看看手里这是什么"
        assert r1.photo_question == "看看手里物体"
        assert r1.raw_meta["acp_session_id"] == "acp-sid-1"
        assert r1.raw_meta["cached_read_tokens"] == 16303
        assert prompt_log[1]["sessionId"] == "acp-sid-1"
        assert prompt_log[1]["prompt"][0]["type"] == "audio"
        assert prompt_log[1]["prompt"][0]["mimeType"] == "audio/wav"

        # 3. Follow-up photo turn sends inline JPEG directly on the same acp-sid-1 (no read_file!)
        img_path = tmp_path / "snap.jpg"
        jpg_bytes = make_jpeg_bytes(576, 432)
        img_path.write_bytes(jpg_bytes)
        r2 = await engine.run_photo_turn(
            "glasses-session-1",
            r1.transcript,
            r1.photo_question,
            image_path=img_path,
            image_bytes=jpg_bytes,
            language="zh",
        )
        assert r2.need_photo is False
        assert "XIAOLINK" in r2.answer
        assert prompt_log[2]["sessionId"] == "acp-sid-1"
        assert prompt_log[2]["prompt"][0]["type"] == "image"
        assert prompt_log[2]["prompt"][0]["mimeType"] == "image/jpeg"
        assert base64.b64decode(prompt_log[2]["prompt"][0]["data"]) == jpg_bytes

        # 4. Instant hot-switch to gemini-4-neon-high WITHOUT spawning a new process!
        await engine.set_model("gemini-4-neon-high")
        assert len(spawn_cmds) == 1  # Still the SAME persistent daemon!
        set_model_calls = [p for m, p in mock_proc.methods_seen if m == "session/set_model"]
        assert set_model_calls[-1] == {"sessionId": "acp-sid-1", "modelId": "gemini-4-neon-high"}
        assert engine.get_acp_status()["agy_acp_model"] == "gemini-4-neon-high"

        r3 = await engine.run_audio_turn("glasses-session-1", wav_bytes, language="zh")
        assert r3.need_photo is False
        assert "LC3" in r3.answer
        assert r3.model_name == "gemini-4-neon-high"

        # 5. Clean shutdown terminates mock subprocess cleanly
        await engine.close()
        assert mock_proc.terminated is True
        assert engine.get_acp_status()["agy_acp_ready"] is False


@pytest.mark.asyncio
async def test_agy_acp_crash_eof_auto_recovery():
    settings = Settings(
        _env_file=None,
        agy_transport="acp",
        agy_native_audio=True,
        agy_model="gemini-4-hydrogen-low",
    )
    engine = AgyEngine(settings)

    # First subprocess dies with EOF on its first prompt; second subprocess succeeds!
    proc1 = MockAcpSubprocess(prompt_handlers=[], crash_on_prompt_calls={1})
    proc2 = MockAcpSubprocess(
        prompt_handlers=[
            (
                '{"transcript":"重启后测试","need_photo":false,"photo_question":"","answer":"已自动恢复并正常回答。"}',
                {"inputTokens": 16500, "cachedReadTokens": 0, "totalTokens": 16530},
            )
        ]
    )
    procs = [proc1, proc2]
    spawn_count = 0

    async def fake_spawn(*cmd, **kwargs):
        nonlocal spawn_count
        spawn_count += 1
        return procs.pop(0)

    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        res = await engine.run_audio_turn("s-recover", make_wav_bytes(), language="zh")
        assert spawn_count == 2
        assert res.answer == "已自动恢复并正常回答。"
        assert res.raw_meta["recovered"] is True
        await engine.close()
        assert proc2.terminated is True


def test_http_endpoints_acp_native_audio_prewarm_and_hotswitch(tmp_path: Path):
    """End-to-end FastAPI test verifying /v1/health ACP fields, /v1/turn ASR=0, /v1/agy/prewarm, /v1/config/engine, and lifespan shutdown."""
    settings = Settings(
        _env_file=None,
        gateway_token="acp-token",
        active_engine="agy",
        agy_transport="acp",
        agy_native_audio=True,
        agy_prewarm_on_startup=False,
        agy_model="gemini-4-hydrogen-low",
        data_dir=str(tmp_path / "data"),
    )
    fake_asr = FakeASR(transcript="SHOULD NOT BE CALLED")
    real_agy = AgyEngine(settings)
    fake_tts = FakeTTSProvider(latency_ms=40)

    mock_proc = MockAcpSubprocess(
        prompt_handlers=[
            ("OK", {"inputTokens": 16400, "cachedReadTokens": 0, "totalTokens": 16405}),
            (
                json.dumps(
                    {
                        "transcript": "今天心情不错",
                        "need_photo": False,
                        "photo_question": "",
                        "answer": "太棒了，祝你今天一切顺利！",
                    },
                    ensure_ascii=False,
                ),
                {"inputTokens": 16500, "cachedReadTokens": 16303, "totalTokens": 16530},
            ),
        ]
    )

    async def fake_spawn(*cmd, **kwargs):
        return mock_proc

    auth = {"Authorization": "Bearer acp-token"}

    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        app = create_app(
            settings=settings,
            asr=fake_asr,  # type: ignore[arg-type]
            agy_engine=real_agy,
            tts_provider=fake_tts,
            env_path=tmp_path / ".env",
        )
        with TestClient(app) as client:
            # 1. Health includes all ACP status fields
            h1 = client.get("/v1/health", headers=auth).json()
            assert h1["ok"] is True
            assert h1["auth_ok"] is True
            assert h1["agy_transport"] == "acp"
            assert h1["agy_native_audio"] is True
            assert h1["agy_acp_ready"] is False

            # 2. On-demand prewarm endpoint
            pw = client.post("/v1/agy/prewarm", headers=auth, json={"force": False})
            assert pw.status_code == 200
            pw_body = pw.json()
            assert pw_body["ok"] is True
            assert pw_body["agy_acp_warmed"] is True

            # 3. Hot-switch model via /v1/config/engine
            sw = client.post(
                "/v1/config/engine",
                headers=auth,
                json={"active_engine": "agy", "agy_model": "gemini-4-neon-high", "save": True},
            )
            assert sw.status_code == 200
            assert sw.json()["agy_acp_model"] == "gemini-4-neon-high"
            env_saved = (tmp_path / ".env").read_text(encoding="utf-8")
            assert "AGY_TRANSPORT=acp" in env_saved
            assert "AGY_NATIVE_AUDIO=true" in env_saved

            # 4. Native WAV turn skips faster-whisper (ASR = 0 ms!)
            t_resp = client.post(
                "/v1/turn",
                headers=auth,
                data={"session_id": "phone-1", "language": "zh"},
                files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
            )
            assert t_resp.status_code == 200
            t_body = t_resp.json()
            assert t_body["status"] == "done"
            assert t_body["transcript"] == "今天心情不错"
            assert "顺利" in t_body["answer"]
            assert t_body["latency_ms"]["asr"] == 0
            assert len(fake_asr.calls) == 0

            h2 = client.get("/v1/health", headers=auth).json()
            assert h2["agy_acp_last_cached_tokens"] == 16303

        # 5. Lifespan shutdown cleanly closed the persistent ACP subprocess!
        assert mock_proc.terminated is True
