from __future__ import annotations

import json
from pathlib import Path
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import httpx
import pytest

from app.config import Settings
from app.services.engines import (
    AgyEngine,
    EngineTurnResult,
    ExternalBrainBridge,
    ExternalBridgeConfig,
    ExternalBridgeHealth,
    ExternalMemorySyncItem,
    ExternalTurnRequest,
    ExternalTurnResponse,
    LLMEngine,
    OpenAICompatibleEngine,
    VisionFallbackCoordinator,
    format_tools_for_agy_prompt,
    parse_tool_call_marker,
    parse_visual_memory_caption,
)
from tests.conftest import make_jpeg_bytes
from tests.test_agy_acp import MockAcpSubprocess


def _sse_response(events: list[dict[str, Any] | str]) -> httpx.Response:
    lines: list[str] = []
    for ev in events:
        if isinstance(ev, str):
            lines.append(f"data: {ev}\n\n")
        else:
            lines.append(f"data: {json.dumps(ev, ensure_ascii=False)}\n\n")
    lines.append("data: [DONE]\n\n")
    return httpx.Response(
        200,
        headers={"content-type": "text/event-stream; charset=utf-8"},
        content="".join(lines).encode("utf-8"),
    )


def _delta_chunk(
    *,
    content: str | None = None,
    reasoning_content: str | None = None,
    tool_calls: list[dict[str, Any]] | None = None,
    finish_reason: str | None = None,
    usage: dict[str, Any] | None = None,
) -> dict[str, Any]:
    delta: dict[str, Any] = {}
    if content is not None:
        delta["content"] = content
    if reasoning_content is not None:
        delta["reasoning_content"] = reasoning_content
    if tool_calls is not None:
        delta["tool_calls"] = tool_calls
    obj: dict[str, Any] = {
        "id": "chatcmpl-test",
        "object": "chat.completion.chunk",
        "choices": [{"index": 0, "delta": delta, "finish_reason": finish_reason}],
    }
    if usage is not None:
        obj["usage"] = usage
    return obj


SAMPLE_TOOLS = [
    {
        "type": "function",
        "function": {
            "name": "get_weather",
            "description": "查询指定城市实时天气",
            "parameters": {
                "type": "object",
                "properties": {"city": {"type": "string", "description": "城市名称"}},
                "required": ["city"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "trash_files",
            "description": "把白名单文件移入回收站（高危）",
            "parameters": {
                "type": "object",
                "properties": {"paths": {"type": "array", "items": {"type": "string"}}},
                "required": ["paths"],
            },
        },
    },
]


# ---------------------------------------------------------------------------
# 1. OpenAICompatibleEngine: SSE streaming, reasoning filter, [NEED_PHOTO]
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_openai_compat_sse_streaming_and_reasoning_filter():
    captured_requests: list[dict[str, Any]] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        assert str(request.url) == "https://api.deepseek.com/v1/chat/completions"
        assert request.headers["authorization"] == "Bearer sk-deepseek-test"
        body = json.loads(request.content.decode("utf-8"))
        captured_requests.append(body)
        return _sse_response(
            [
                _delta_chunk(reasoning_content="先思考一下用户的问候..."),
                _delta_chunk(reasoning_content="准备用大肥鱼口吻回复。"),
                _delta_chunk(content="哼，"),
                _delta_chunk(content="今天**精神**不错嘛。"),
                _delta_chunk(
                    finish_reason="stop",
                    usage={"prompt_tokens": 30, "completion_tokens": 18, "total_tokens": 48},
                ),
            ]
        )

    settings = Settings(
        _env_file=None,
        openai_base_url="https://api.deepseek.com/v1",
        openai_api_key="sk-deepseek-test",
        openai_model="deepseek-reasoner",
        openai_supports_vision=False,
    )
    engine = OpenAICompatibleEngine(settings, transport=httpx.MockTransport(_handler))
    assert engine.engine_name == "openai_compat"
    assert engine.supports_tool_calling is True
    assert engine.supports_vision is False
    assert engine.active_model == "deepseek-reasoner"

    streamed: list[str] = []
    try:
        res = await engine.run_text_turn_stream(
            "sess-r1",
            "早上好",
            system_prompt="你是大肥鱼，蓝色小鲸鱼娘，说话俏皮简洁。",
            on_text_chunk=streamed.append,
        )
    finally:
        await engine.close()

    assert res.engine_name == "openai_compat"
    assert res.model_name == "deepseek-reasoner"
    assert res.need_photo is False
    assert res.answer == "哼，今天精神不错嘛。"
    assert "".join(streamed) == "哼，今天**精神**不错嘛。"
    assert "思考" not in res.answer
    assert "思考" not in "".join(streamed)
    assert res.raw_meta["reasoning_chars_filtered"] > 0
    assert res.raw_meta["usage"]["total_tokens"] == 48

    # Verify system_prompt replaced default glasses prompt and stream=True was sent
    sent = captured_requests[0]
    assert sent["stream"] is True
    assert sent["model"] == "deepseek-reasoner"
    assert sent["messages"][0]["role"] == "system"
    assert "大肥鱼" in sent["messages"][0]["content"]
    assert "小米 AI 眼镜" not in sent["messages"][0]["content"]


@pytest.mark.asyncio
async def test_openai_compat_need_photo_suppressed_from_stream_and_hotswitch():
    calls: list[dict[str, Any]] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        calls.append(body)
        if len(calls) == 1:
            return _sse_response(
                [
                    _delta_chunk(content="[NEED_"),
                    _delta_chunk(content="PHOTO] 查看桌上杯子"),
                    _delta_chunk(finish_reason="stop"),
                ]
            )
        return _sse_response([_delta_chunk(content="热切换成功。"), _delta_chunk(finish_reason="stop")])

    settings = Settings(
        _env_file=None,
        openai_base_url="https://api.deepseek.com/v1",
        openai_api_key="sk-test",
        openai_model="deepseek-chat",
    )
    engine = OpenAICompatibleEngine(settings, transport=httpx.MockTransport(_handler))

    streamed: list[str] = []
    try:
        r1 = await engine.run_text_turn_stream(
            "s-photo",
            "帮我看看桌上这是什么",
            allow_need_photo=True,
            on_text_chunk=streamed.append,
        )
        assert r1.need_photo is True
        assert r1.photo_question == "查看桌上杯子"
        assert r1.answer == ""
        assert streamed == []  # Zero false-start audio!

        # Hot-switch model live on shared Settings
        settings.openai_model = "qwen-plus"
        assert engine.active_model == "qwen-plus"
        r2 = await engine.run_text_turn("s-photo", "现在用的什么模型")
        assert r2.model_name == "qwen-plus"
        assert r2.answer == "热切换成功。"
        assert calls[1]["model"] == "qwen-plus"
        # [NEED_PHOTO] turn was NOT persisted as completed answer in session history
        assert len(calls[1]["messages"]) == 2  # system + current user only
    finally:
        await engine.close()


# ---------------------------------------------------------------------------
# 2. OpenAICompatibleEngine: Function Calling loop, 4-round cap, confirmation
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_openai_compat_tool_calling_multi_round_and_max_rounds_cap():
    requests_seen: list[dict[str, Any]] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        requests_seen.append(body)
        idx = len(requests_seen)
        if idx == 1:
            return _sse_response(
                [
                    _delta_chunk(
                        tool_calls=[
                            {
                                "index": 0,
                                "id": "call_w1",
                                "type": "function",
                                "function": {"name": "get_weather", "arguments": '{"ci'},
                            }
                        ]
                    ),
                    _delta_chunk(
                        tool_calls=[
                            {
                                "index": 0,
                                "function": {"arguments": 'ty":"上海"}'},
                            }
                        ],
                        finish_reason="tool_calls",
                    ),
                ]
            )
        return _sse_response(
            [
                _delta_chunk(content="上海现在晴天，"),
                _delta_chunk(content="气温24度。"),
                _delta_chunk(finish_reason="stop"),
            ]
        )

    settings = Settings(
        _env_file=None,
        openai_base_url="https://api.deepseek.com/v1",
        openai_api_key="sk-tools",
        openai_model="deepseek-chat",
    )
    engine = OpenAICompatibleEngine(settings, transport=httpx.MockTransport(_handler))

    executed: list[tuple[str, dict[str, Any]]] = []

    async def fake_executor(name: str, args: dict[str, Any]) -> dict[str, Any]:
        executed.append((name, args))
        return {"city": args["city"], "temp_c": 24, "condition": "晴"}

    chunks: list[str] = []
    try:
        res = await engine.run_text_turn_stream(
            "s-tools",
            "上海今天天气怎么样",
            tools=SAMPLE_TOOLS,
            tool_executor=fake_executor,
            on_text_chunk=chunks.append,
        )
    finally:
        await engine.close()

    assert executed == [("get_weather", {"city": "上海"})]
    assert res.answer == "上海现在晴天，气温24度。"
    assert "".join(chunks) == "上海现在晴天，气温24度。"
    assert res.pending_confirmation_id == ""
    assert len(res.tool_calls_trace) == 1
    assert res.tool_calls_trace[0]["name"] == "get_weather"
    assert res.tool_calls_trace[0]["result"]["temp_c"] == 24
    # Second request contains assistant tool_calls + tool result message
    msgs_r2 = requests_seen[1]["messages"]
    assert msgs_r2[-2]["role"] == "assistant"
    assert msgs_r2[-2]["tool_calls"][0]["id"] == "call_w1"
    assert msgs_r2[-1]["role"] == "tool"
    assert msgs_r2[-1]["tool_call_id"] == "call_w1"

    # Now verify 4-round safety cap: model keeps requesting tools every time tools are offered
    loop_reqs: list[dict[str, Any]] = []

    def _infinite_tool_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        loop_reqs.append(body)
        if "tools" in body:
            return _sse_response(
                [
                    _delta_chunk(
                        tool_calls=[
                            {
                                "index": 0,
                                "id": f"call_{len(loop_reqs)}",
                                "type": "function",
                                "function": {"name": "get_weather", "arguments": '{"city":"北京"}'},
                            }
                        ],
                        finish_reason="tool_calls",
                    )
                ]
            )
        return _sse_response([_delta_chunk(content="已汇总北京天气。"), _delta_chunk(finish_reason="stop")])

    engine_cap = OpenAICompatibleEngine(settings, transport=httpx.MockTransport(_infinite_tool_handler))
    try:
        cap_res = await engine_cap.run_text_turn(
            "s-cap",
            "查北京天气",
            tools=SAMPLE_TOOLS,
            tool_executor=lambda n, a: {"ok": True},
        )
    finally:
        await engine_cap.close()

    assert len(cap_res.tool_calls_trace) == 4  # Strictly capped at 4 tool rounds!
    assert len(loop_reqs) == 5  # 4 tool rounds + 1 final synthesis call without tools
    assert "tools" not in loop_reqs[-1]
    assert cap_res.answer == "已汇总北京天气。"


@pytest.mark.asyncio
async def test_openai_compat_pending_confirmation_stops_loop_and_fallback():
    calls_seen: list[dict[str, Any]] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        calls_seen.append(body)
        if len(calls_seen) == 1:
            # Model requests TWO tools in the same batch; the first returns pending_confirmation
            return _sse_response(
                [
                    _delta_chunk(
                        tool_calls=[
                            {
                                "index": 0,
                                "id": "call_del",
                                "type": "function",
                                "function": {
                                    "name": "trash_files",
                                    "arguments": '{"paths":["C:/Users/me/Desktop/a.txt"]}',
                                },
                            },
                            {
                                "index": 1,
                                "id": "call_after",
                                "type": "function",
                                "function": {"name": "get_weather", "arguments": '{"city":"北京"}'},
                            },
                        ],
                        finish_reason="tool_calls",
                    )
                ]
            )
        # Follow-up call must NOT offer tools
        assert "tools" not in body
        return _sse_response(
            [
                _delta_chunk(content="准备把桌面上的 a.txt 移入回收站，请说确认执行或取消。"),
                _delta_chunk(finish_reason="stop"),
            ]
        )

    settings = Settings(
        _env_file=None,
        openai_base_url="https://api.deepseek.com/v1",
        openai_api_key="sk-confirm",
        openai_model="deepseek-chat",
    )
    engine = OpenAICompatibleEngine(settings, transport=httpx.MockTransport(_handler))

    exec_names: list[str] = []

    async def fake_exec(name: str, args: dict[str, Any]) -> dict[str, Any]:
        exec_names.append(name)
        return {
            "status": "pending_confirmation",
            "confirmation_id": "conf-9988",
            "summary": "将桌面上的 a.txt 移入回收站",
        }

    chunks: list[str] = []
    try:
        res = await engine.run_text_turn_stream(
            "s-conf",
            "把桌面上的a.txt删了",
            tools=SAMPLE_TOOLS,
            tool_executor=fake_exec,
            on_text_chunk=chunks.append,
        )
    finally:
        await engine.close()

    # Subsequent tool in same batch was skipped, loop stopped immediately
    assert exec_names == ["trash_files"]
    assert res.pending_confirmation_id == "conf-9988"
    assert "回收站" in res.answer
    assert "确认执行" in "".join(chunks)
    # Protocol integrity: both tool_call_ids received a tool message in follow-up request,
    # and NO mid-conversation role="system" message is appended (strict OpenAI-compat backends).
    followup_msgs = calls_seen[1]["messages"]
    assert [i for i, m in enumerate(followup_msgs) if m["role"] == "system"] == [0]
    tool_msgs = [m for m in followup_msgs if m["role"] == "tool"]
    assert [m["tool_call_id"] for m in tool_msgs] == ["call_del", "call_after"]
    first_tool_payload = json.loads(tool_msgs[0]["content"])
    assert first_tool_payload["status"] == "pending_confirmation"
    assert "gateway_instruction" in first_tool_payload
    assert json.loads(tool_msgs[1]["content"])["status"] == "skipped"

    # Also test fallback template when round 0 streamed preamble text AND follow-up LLM fails
    def _fail_followup_with_preamble(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        if "tools" in body:
            return _sse_response(
                [
                    _delta_chunk(content="好的，我先帮你确认一下。"),
                    _delta_chunk(
                        tool_calls=[
                            {
                                "index": None,  # Regression: defensive guard for proxies sending index: null
                                "id": "call_del2",
                                "type": "function",
                                "function": {"name": "trash_files", "arguments": '{"paths":["b.txt"]}'},
                            }
                        ],
                        finish_reason="tool_calls",
                    ),
                ]
            )
        return httpx.Response(500, text="upstream error")

    engine2 = OpenAICompatibleEngine(
        settings, transport=httpx.MockTransport(_fail_followup_with_preamble)
    )
    fb_chunks: list[str] = []
    try:
        res2 = await engine2.run_text_turn_stream(
            "s-conf2",
            "删掉b.txt",
            tools=SAMPLE_TOOLS,
            tool_executor=fake_exec,
            on_text_chunk=fb_chunks.append,
        )
    finally:
        await engine2.close()

    assert res2.pending_confirmation_id == "conf-9988"
    assert "将桌面上的 a.txt 移入回收站" in res2.answer
    assert "确认执行" in res2.answer
    # Even though round 0 emitted preamble text, the confirmation fallback MUST still be emitted!
    assert fb_chunks[-1] == res2.answer
    assert "好的，我先帮你确认一下。" in "".join(fb_chunks)


# ---------------------------------------------------------------------------
# 3. OpenAICompatibleEngine: Vision data URI, history sliding window, errors
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_openai_compat_vision_history_window_and_error_security(tmp_path: Path):
    seen_payloads: list[dict[str, Any]] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        seen_payloads.append(body)
        return httpx.Response(
            200,
            headers={"content-type": "application/json"},
            json={
                "choices": [
                    {
                        "message": {"role": "assistant", "content": f"收到第{len(seen_payloads)}轮。"},
                        "finish_reason": "stop",
                    }
                ]
            },
        )

    settings = Settings(
        _env_file=None,
        openai_base_url="http://127.0.0.1:11434/v1",
        openai_api_key="",  # Allowed for loopback (Ollama)
        openai_model="qwen2.5-vl",
        openai_supports_vision=True,
    )
    engine = OpenAICompatibleEngine(
        settings,
        max_history_turns=2,
        transport=httpx.MockTransport(_handler),
    )

    jpg = make_jpeg_bytes(64, 64)
    img_path = tmp_path / "cup.jpg"
    img_path.write_bytes(jpg)

    try:
        # Vision photo turn sends image_url data URI
        r_photo = await engine.run_photo_turn(
            "s-vis",
            "看看这是什么",
            "识别眼前物体",
            image_path=img_path,
            image_bytes=jpg,
        )
        assert r_photo.answer == "收到第1轮。"
        user_content = seen_payloads[0]["messages"][-1]["content"]
        assert isinstance(user_content, list)
        assert user_content[1]["type"] == "image_url"
        assert user_content[1]["image_url"]["url"].startswith("data:image/jpeg;base64,")

        # Sliding window keeps only last 2 turns (4 messages)
        await engine.run_text_turn("s-vis", "第二轮问题")
        await engine.run_text_turn("s-vis", "第三轮问题")
        await engine.run_text_turn("s-vis", "第四轮问题")
        # messages = [system] + 4 history msgs + [current user] = 6
        assert len(seen_payloads[-1]["messages"]) == 6
        assert all(isinstance(m["content"], str) for m in seen_payloads[-1]["messages"])

        engine.reset_session("s-vis")
        assert engine.get_session_history("s-vis") == []

        # When openai_supports_vision flips to False, direct photo call fails cleanly
        settings.openai_supports_vision = False
        with pytest.raises(RuntimeError, match="OPENAI_SUPPORTS_VISION=false"):
            await engine.run_photo_turn(
                "s-vis", "看图", "看图", image_path=img_path, image_bytes=jpg
            )
    finally:
        await engine.close()

    # Remote URL with missing API key fails cleanly
    remote_no_key = Settings(
        _env_file=None,
        openai_base_url="https://api.deepseek.com/v1",
        openai_api_key="",
        openai_model="deepseek-chat",
    )
    eng_no_key = OpenAICompatibleEngine(
        remote_no_key,
        transport=httpx.MockTransport(lambda req: httpx.Response(200)),
    )
    with pytest.raises(RuntimeError, match="OPENAI_API_KEY"):
        await eng_no_key.run_text_turn("s-err", "hi")
    await eng_no_key.close()

    # HTTP 500 scrubs secret key if echoed by upstream
    secret = "sk-super-secret-value-xyz"
    remote_err = Settings(
        _env_file=None,
        openai_base_url="https://api.deepseek.com/v1",
        openai_api_key=secret,
        openai_model="deepseek-chat",
    )
    eng_err = OpenAICompatibleEngine(
        remote_err,
        transport=httpx.MockTransport(lambda req: httpx.Response(500, text=f"bad key {secret}")),
    )
    try:
        with pytest.raises(RuntimeError) as exc_info:
            await eng_err.run_text_turn("s-err2", "hi")
        assert secret not in str(exc_info.value)
        assert "HTTP 500" in str(exc_info.value)
    finally:
        await eng_err.close()


# ---------------------------------------------------------------------------
# 4. VisionFallbackCoordinator: direct_persona, describe_then_persona, caption
# ---------------------------------------------------------------------------


class _StubEngine(LLMEngine):
    def __init__(
        self,
        name: str,
        model: str,
        *,
        supports_vision: bool,
        text_reply: str = "文本回复",
        photo_reply: str = "视觉回复",
    ) -> None:
        self.engine_name = name
        self._model = model
        self._supports_vision = supports_vision
        self.text_reply = text_reply
        self.photo_reply = photo_reply
        self.text_calls: list[dict[str, Any]] = []
        self.photo_calls: list[dict[str, Any]] = []
        self.recorded_exchanges: list[tuple[str, str, str]] = []
        self.reset_sessions: list[str] = []

    @property
    def supports_vision(self) -> bool:
        return self._supports_vision

    @property
    def active_model(self) -> str:
        return self._model

    def record_exchange(self, session_id: str, user_text: str, assistant_text: str) -> None:
        self.recorded_exchanges.append((session_id, user_text, assistant_text))

    def reset_session(self, session_id: str) -> None:
        self.reset_sessions.append(session_id)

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
                "system_prompt": system_prompt,
                "allow_need_photo": allow_need_photo,
            }
        )
        return EngineTurnResult(
            transcript=transcript,
            answer=self.text_reply,
            engine_name=self.engine_name,
            model_name=self._model,
            llm_latency_ms=110,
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
                "system_prompt": system_prompt,
                "image_bytes_len": len(image_bytes),
            }
        )
        return EngineTurnResult(
            transcript=transcript,
            answer=self.photo_reply,
            engine_name=self.engine_name,
            model_name=self._model,
            llm_latency_ms=180,
        )


@pytest.mark.asyncio
async def test_vision_fallback_direct_persona_and_describe_then_persona(tmp_path: Path):
    img_path = tmp_path / "desk.jpg"
    jpg = make_jpeg_bytes(64, 64)
    img_path.write_bytes(jpg)

    primary_text_only = _StubEngine(
        "openai_compat",
        "deepseek-chat",
        supports_vision=False,
        text_reply="哼，桌上那张蓝色门禁卡就在你键盘旁边呀！",
    )
    vision_agy = _StubEngine(
        "agy",
        "gemini-4-hydrogen-low",
        supports_vision=True,
        photo_reply="桌面上有一张蓝色门禁卡，放在白色机械键盘右侧。",
    )

    # Mode 1: direct_persona
    s_direct = Settings(
        _env_file=None,
        vision_fallback_engine="agy",
        vision_fallback_mode="direct_persona",
    )
    coord = VisionFallbackCoordinator(s_direct, agy_engine=vision_agy)
    assert coord.needs_fallback(primary_text_only) is True
    assert coord.needs_fallback(vision_agy) is False

    chunks_direct: list[str] = []
    res_direct = await coord.run_photo_turn_stream(
        primary_text_only,
        "sess-fb1",
        "看看我桌上有什么",
        "看桌面物体",
        image_path=img_path,
        image_bytes=jpg,
        system_prompt="你是大肥鱼。",
        on_text_chunk=chunks_direct.append,
    )
    assert res_direct.engine_name == "agy"
    assert res_direct.answer == "桌面上有一张蓝色门禁卡，放在白色机械键盘右侧。"
    assert chunks_direct == [res_direct.answer]
    assert vision_agy.photo_calls[0]["system_prompt"] == "你是大肥鱼。"
    assert len(primary_text_only.text_calls) == 0
    # Continuity synced to primary text engine
    assert len(primary_text_only.recorded_exchanges) == 1
    assert primary_text_only.recorded_exchanges[0][0] == "sess-fb1"
    assert res_direct.raw_meta["vision_fallback"]["mode"] == "direct_persona"

    # Mode 2: describe_then_persona
    s_direct.vision_fallback_mode = "describe_then_persona"
    chunks_desc: list[str] = []
    res_desc = await coord.run_photo_turn_stream(
        primary_text_only,
        "sess-fb2",
        "我门禁卡在哪",
        "找门禁卡",
        image_path=img_path,
        image_bytes=jpg,
        system_prompt="你是大肥鱼。",
        on_text_chunk=chunks_desc.append,
    )
    assert res_desc.engine_name == "openai_compat"
    assert res_desc.transcript == "我门禁卡在哪"  # Preserves original user transcript
    assert res_desc.answer == "哼，桌上那张蓝色门禁卡就在你键盘旁边呀！"
    # Only primary's persona reply streamed; intermediate description was NOT spoken
    assert chunks_desc == [res_desc.answer]
    assert res_desc.llm_latency_ms == 180 + 110
    assert res_desc.raw_meta["vision_fallback"]["mode"] == "describe_then_persona"
    assert "蓝色门禁卡" in res_desc.raw_meta["vision_fallback"]["visual_description"]
    assert "蓝色门禁卡" in primary_text_only.text_calls[0]["transcript"]
    assert primary_text_only.text_calls[0]["allow_need_photo"] is False
    assert primary_text_only.text_calls[0]["system_prompt"] == "你是大肥鱼。"

    # When primary natively supports vision, no fallback is used
    vision_primary = _StubEngine("openai_compat", "gpt-4o", supports_vision=True, photo_reply="原生识图。")
    res_native = await coord.run_photo_turn(
        vision_primary,
        "sess-native",
        "这是什么",
        "看物体",
        image_path=img_path,
        image_bytes=jpg,
    )
    assert res_native.answer == "原生识图。"
    assert "vision_fallback" not in res_native.raw_meta


@pytest.mark.asyncio
async def test_vision_fallback_extract_visual_memory_caption_and_openai_vision():
    jpg = make_jpeg_bytes(48, 48)

    # 1. Via default agy vision engine returning fenced JSON
    vision_agy = _StubEngine(
        "agy",
        "gemini-4-hydrogen-low",
        supports_vision=True,
        photo_reply='```json\n{"title":"玄关门禁卡","summary":"蓝色门禁卡放在玄关白色鞋柜台面上。","objects":["蓝色门禁卡","鞋柜","钥匙"],"location_hint":"玄关鞋柜台面"}\n```',
    )
    settings = Settings(_env_file=None, vision_fallback_engine="agy")
    coord = VisionFallbackCoordinator(settings, agy_engine=vision_agy)
    cap = await coord.extract_visual_memory_caption(jpg, "记住我把门禁卡放这了")
    assert cap == {
        "title": "玄关门禁卡",
        "summary": "蓝色门禁卡放在玄关白色鞋柜台面上。",
        "objects": ["蓝色门禁卡", "鞋柜", "钥匙"],
        "location_hint": "玄关鞋柜台面",
    }
    assert len(vision_agy.reset_sessions) == 1

    # 2. Via real OpenAICompatibleEngine (vision_openai_*) returning fenced pretty-printed JSON
    seen_models: list[str] = []
    pretty_fenced_oai = (
        "```json\n"
        "{\n"
        '  "title": "书桌白板笔记",\n'
        '  "summary": "白板上写着周五上午十点项目评审。",\n'
        '  "objects": ["白板", "马克笔"],\n'
        '  "location_hint": "书房书桌上方"\n'
        "}\n"
        "```"
    )

    def _vis_oai_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        seen_models.append(body["model"])
        return _sse_response(
            [
                _delta_chunk(content=pretty_fenced_oai),
                _delta_chunk(finish_reason="stop"),
            ]
        )

    s_vis_oai = Settings(
        _env_file=None,
        vision_fallback_engine="openai_vision",
        vision_openai_base_url="https://vision.example.com/v1",
        vision_openai_api_key="sk-vis-key",
        vision_openai_model="qwen-vl-max",
    )
    coord_oai = VisionFallbackCoordinator(
        s_vis_oai,
        transport=httpx.MockTransport(_vis_oai_handler),
    )
    try:
        cap2 = await coord_oai.extract_visual_memory_caption(jpg, "拍下来记住这个白板")
    finally:
        await coord_oai.close()

    assert seen_models == ["qwen-vl-max"]
    assert cap2 == {
        "title": "书桌白板笔记",
        "summary": "白板上写着周五上午十点项目评审。",
        "objects": ["白板", "马克笔"],
        "location_hint": "书房书桌上方",
    }

    # 3. Via real AgyEngine (mock ACP subprocess) returning fenced pretty-printed JSON
    pretty_fenced_agy = (
        "```json\n"
        "{\n"
        '  "title": "客厅茶几遥控器",\n'
        '  "summary": "黑色空调遥控器放在茶几左侧纸巾盒旁边。",\n'
        '  "objects": ["空调遥控器", "纸巾盒"],\n'
        '  "location_hint": "客厅茶几左侧"\n'
        "}\n"
        "```"
    )
    agy_settings = Settings(
        _env_file=None,
        agy_transport="acp",
        agy_sandbox_readonly=True,
        vision_fallback_engine="agy",
    )
    real_agy = AgyEngine(agy_settings)
    mock_proc = MockAcpSubprocess(prompt_handlers=[(pretty_fenced_agy, {})])

    async def fake_spawn(*cmd, **kwargs):
        return mock_proc

    coord_real_agy = VisionFallbackCoordinator(agy_settings, agy_engine=real_agy)
    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        try:
            cap3 = await coord_real_agy.extract_visual_memory_caption(jpg, "记住遥控器放这了")
        finally:
            await real_agy.close()

    assert cap3 == {
        "title": "客厅茶几遥控器",
        "summary": "黑色空调遥控器放在茶几左侧纸巾盒旁边。",
        "objects": ["空调遥控器", "纸巾盒"],
        "location_hint": "客厅茶几左侧",
    }

    # 4. Malformed plain-text fallback never crashes
    degraded = parse_visual_memory_caption("看起来是一把银色钥匙放在床头柜上。", user_hint="钥匙位置")
    assert degraded["title"] == "钥匙位置"
    assert "银色钥匙" in degraded["summary"]
    assert degraded["objects"] == []
    assert degraded["location_hint"] == ""


# ---------------------------------------------------------------------------
# 5. ExternalBrainBridge ABC contract
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_external_brain_bridge_contract():
    with pytest.raises(TypeError):
        ExternalBrainBridge()  # type: ignore[abstract]

    class _DemoAstrBotBridge(ExternalBrainBridge):
        bridge_name = "astrbot_demo"

        def __init__(self, cfg: ExternalBridgeConfig) -> None:
            self.cfg = cfg

        async def send_turn(self, request: ExternalTurnRequest, *, on_text_chunk=None) -> ExternalTurnResponse:
            if on_text_chunk is not None:
                on_text_chunk("桥接回复")
            return ExternalTurnResponse(answer="桥接回复", model_name="astrbot-v1", latency_ms=50)

        async def sync_memory(self, items: list[ExternalMemorySyncItem], *, direction: str = "push", cursor: str = "") -> dict[str, Any]:
            return {"synced": len(items), "direction": direction}

        async def health_check(self) -> ExternalBridgeHealth:
            return ExternalBridgeHealth(ok=True, bridge_name=self.bridge_name, latency_ms=12)

    bridge = _DemoAstrBotBridge(ExternalBridgeConfig(bridge_name="astrbot", endpoint="http://127.0.0.1:6185"))
    chunks: list[str] = []
    resp = await bridge.send_turn(ExternalTurnRequest(session_id="s1", transcript="你好"), on_text_chunk=chunks.append)
    assert chunks == ["桥接回复"]
    turn_res = resp.to_engine_turn_result(transcript="你好", engine_name=bridge.bridge_name)
    assert turn_res.answer == "桥接回复"
    assert turn_res.engine_name == "astrbot_demo"
    sync = await bridge.sync_memory([ExternalMemorySyncItem(item_id="m1", kind="fact", content="喜欢冰美式")])
    assert sync == {"synced": 1, "direction": "push"}
    health = await bridge.health_check()
    assert health.ok is True
    await bridge.close()


# ---------------------------------------------------------------------------
# 6. AgyEngine: system_prompt & gateway-side [TOOL_CALL] protocol (ACP & CLI)
# ---------------------------------------------------------------------------


def test_agy_tool_call_parser_and_formatter():
    assert parse_tool_call_marker('  [TOOL_CALL]{"name":"get_weather","arguments":{"city":"北京"}}  ') == (
        "get_weather",
        {"city": "北京"},
    )
    assert parse_tool_call_marker('```text\n[tool_call] {"name": "list_todos"}\n```') == (
        "list_todos",
        {},
    )
    assert parse_tool_call_marker("今天天气不错。") is None

    prompt_text = format_tools_for_agy_prompt(SAMPLE_TOOLS)
    assert "[TOOL_CALL]" in prompt_text
    assert "get_weather" in prompt_text
    assert "trash_files" in prompt_text


@pytest.mark.asyncio
async def test_agy_acp_system_prompt_and_text_tool_protocol_with_pending_confirmation(tmp_path: Path):
    settings = Settings(
        _env_file=None,
        agy_transport="acp",
        agy_native_audio=False,
        agy_sandbox_readonly=True,
        agy_model="gemini-4-hydrogen-low",
        data_dir=str(tmp_path / "data"),
    )
    engine = AgyEngine(settings)
    assert engine.supports_tool_calling is False  # Backward-compatibility contract!

    prompts_received: list[str] = []

    def _r1_tool_call(params: dict[str, Any]):
        prompts_received.append(params["prompt"][-1]["text"])
        return '[TOOL_CALL]{"name":"get_weather","arguments":{"city":"杭州"}}', {}

    def _r2_answer(params: dict[str, Any]):
        prompts_received.append(params["prompt"][-1]["text"])
        return "杭州现在多云，21度，挺舒服的。", {}

    def _r3_high_risk_call(params: dict[str, Any]):
        prompts_received.append(params["prompt"][-1]["text"])
        return '[TOOL_CALL]{"name":"trash_files","arguments":{"paths":["Desktop/old.txt"]}}', {}

    def _r4_confirm_speak(params: dict[str, Any]):
        prompts_received.append(params["prompt"][-1]["text"])
        return "准备把桌面的 old.txt 移入回收站，请说确认执行或取消。", {}

    mock_proc = MockAcpSubprocess(
        prompt_handlers=[_r1_tool_call, _r2_answer, _r3_high_risk_call, _r4_confirm_speak]
    )
    spawn_cmds: list[tuple[str, ...]] = []

    async def fake_spawn(*cmd, **kwargs):
        spawn_cmds.append(cmd)
        return mock_proc

    tool_calls_log: list[tuple[str, dict[str, Any]]] = []

    async def fake_tool_executor(name: str, args: dict[str, Any]) -> dict[str, Any]:
        tool_calls_log.append((name, args))
        if name == "get_weather":
            return {"city": args["city"], "temp_c": 21, "weather": "多云"}
        return {
            "status": "pending_confirmation",
            "confirmation_id": "agy-conf-42",
            "summary": "将 Desktop/old.txt 移入回收站",
        }

    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        # Turn 1: Read-only tool executed gateway-side while agy ACP stays readonly!
        chunks1: list[str] = []
        res1 = await engine.run_text_turn_stream(
            "agy-tool-s1",
            "杭州天气怎么样",
            system_prompt="你是大肥鱼，性格活泼。",
            tools=SAMPLE_TOOLS,
            tool_executor=fake_tool_executor,
            on_text_chunk=chunks1.append,
        )
        assert "--dangerously-skip-permissions" not in spawn_cmds[0]
        assert "你是大肥鱼" in prompts_received[0]
        assert "[TOOL_CALL]" in prompts_received[0]
        assert "[TOOL_RESULT]" in prompts_received[1]
        assert res1.answer == "杭州现在多云，21度，挺舒服的。"
        assert res1.pending_confirmation_id == ""
        assert len(res1.tool_calls_trace) == 1
        assert res1.tool_calls_trace[0]["name"] == "get_weather"
        # Streaming suppressed the [TOOL_CALL] line completely!
        assert "[TOOL_CALL]" not in "".join(chunks1)
        assert "杭州" in "".join(chunks1)

        # Turn 2: High-risk tool triggers pending_confirmation
        chunks2: list[str] = []
        res2 = await engine.run_text_turn_stream(
            "agy-tool-s1",
            "删掉桌面old.txt",
            system_prompt="你是大肥鱼，性格活泼。",
            tools=SAMPLE_TOOLS,
            tool_executor=fake_tool_executor,
            on_text_chunk=chunks2.append,
        )
        assert res2.pending_confirmation_id == "agy-conf-42"
        assert "回收站" in res2.answer
        assert "[TOOL_CALL]" not in "".join(chunks2)
        assert "确认执行" in "".join(chunks2)
        assert tool_calls_log == [
            ("get_weather", {"city": "杭州"}),
            ("trash_files", {"paths": ["Desktop/old.txt"]}),
        ]

        await engine.close()


@pytest.mark.asyncio
async def test_agy_cli_text_tool_protocol_max_3_rounds():
    settings = Settings(_env_file=None, agy_transport="cli", agy_model="gemini-4-hydrogen-low")
    engine = AgyEngine(settings)

    def _make_proc(reply: str):
        proc = MagicMock()
        proc.returncode = 0
        proc.communicate = AsyncMock(
            return_value=(
                json.dumps({"conversation_id": "conv-tool", "status": "SUCCESS", "response": reply}).encode(
                    "utf-8"
                ),
                b"",
            )
        )
        proc.kill = MagicMock()
        return proc

    # 3 consecutive tool calls then 1 final spoken reply (testing max 3 rounds)
    procs = [
        _make_proc('[TOOL_CALL]{"name":"get_weather","arguments":{"city":"北京"}}'),
        _make_proc('[TOOL_CALL]{"name":"get_weather","arguments":{"city":"上海"}}'),
        _make_proc('[TOOL_CALL]{"name":"get_weather","arguments":{"city":"广州"}}'),
        _make_proc("三座城市都查好了：北京晴、上海多云、广州小雨。"),
    ]
    cli_prompts: list[str] = []

    async def fake_exec(*cmd, **kwargs):
        p_idx = cmd.index("-p") + 1
        cli_prompts.append(cmd[p_idx])
        return procs.pop(0)

    with patch("asyncio.create_subprocess_exec", side_effect=fake_exec):
        res = await engine.run_text_turn(
            "cli-s1",
            "帮我查北上广天气",
            system_prompt="你是极简效率助手。",
            tools=SAMPLE_TOOLS,
            tool_executor=lambda n, a: {"city": a["city"], "ok": True},
        )

    assert "你是极简效率助手。" in cli_prompts[0]
    assert len(res.tool_calls_trace) == 3
    assert [t["arguments"]["city"] for t in res.tool_calls_trace] == ["北京", "上海", "广州"]
    assert "三座城市" in res.answer
    assert "已达上限" in cli_prompts[-1]

    # If model still tries a 4th [TOOL_CALL] after cap, executor is NOT called 4th time & no raw marker leaks
    procs_over = [
        _make_proc('[TOOL_CALL]{"name":"get_weather","arguments":{"city":"A"}}'),
        _make_proc('[TOOL_CALL]{"name":"get_weather","arguments":{"city":"B"}}'),
        _make_proc('[TOOL_CALL]{"name":"get_weather","arguments":{"city":"C"}}'),
        _make_proc('[TOOL_CALL]{"name":"get_weather","arguments":{"city":"D"}}'),
    ]
    call_count = 0

    def counting_exec(n: str, a: dict[str, Any]) -> dict[str, Any]:
        nonlocal call_count
        call_count += 1
        return {"ok": True}

    async def fake_exec_over(*cmd, **kwargs):
        return procs_over.pop(0)

    with patch("asyncio.create_subprocess_exec", side_effect=fake_exec_over):
        res_over = await engine.run_text_turn(
            "cli-s2",
            "查天气",
            tools=SAMPLE_TOOLS,
            tool_executor=counting_exec,
        )
    assert call_count == 3
    assert len(res_over.tool_calls_trace) == 3
    assert "[TOOL_CALL]" not in res_over.answer


@pytest.mark.asyncio
async def test_agy_acp_stream_suppresses_fenced_and_line2_tool_calls_and_emits_confirm_fallback(
    tmp_path: Path,
):
    settings = Settings(
        _env_file=None,
        agy_transport="acp",
        agy_native_audio=False,
        agy_sandbox_readonly=True,
        agy_model="gemini-4-hydrogen-low",
        data_dir=str(tmp_path / "data"),
    )
    engine = AgyEngine(settings)

    # Case 1: fenced ```json\n[TOOL_CALL]{...}\n``` must emit ZERO chunks during round 0
    # Case 2: preamble line + line-2 [TOOL_CALL] with pending_confirmation + empty follow-up
    #         must suppress line-2 [TOOL_CALL] AND still emit the confirmation fallback text!
    mock_proc = MockAcpSubprocess(
        prompt_handlers=[
            ('```json\n[TOOL_CALL]{"name":"get_weather","arguments":{"city":"深圳"}}\n```', {}),
            ("深圳今天26度，微风。", {}),
            ('好的，我帮你提交一下。\n[TOOL_CALL]{"name":"trash_files","arguments":{"paths":["x.txt"]}}', {}),
            ("", {}),  # Empty confirmation follow-up triggers spoken fallback!
        ]
    )

    async def fake_spawn(*cmd, **kwargs):
        return mock_proc

    async def fake_exec(name: str, args: dict[str, Any]) -> dict[str, Any]:
        if name == "get_weather":
            return {"city": args["city"], "temp_c": 26}
        return {
            "status": "pending_confirmation",
            "confirmation_id": "agy-fb-99",
            "summary": "将 x.txt 移入回收站",
        }

    with patch("asyncio.create_subprocess_exec", side_effect=fake_spawn):
        chunks1: list[str] = []
        r1 = await engine.run_text_turn_stream(
            "s-fence",
            "深圳天气",
            tools=SAMPLE_TOOLS,
            tool_executor=fake_exec,
            on_text_chunk=chunks1.append,
        )
        streamed1 = "".join(chunks1)
        assert "```" not in streamed1
        assert "[TOOL_CALL]" not in streamed1
        assert "get_weather" not in streamed1
        assert "深圳今天26度" in streamed1
        assert r1.answer == "深圳今天26度，微风。"

        chunks2: list[str] = []
        r2 = await engine.run_text_turn_stream(
            "s-fence",
            "删掉x.txt",
            tools=SAMPLE_TOOLS,
            tool_executor=fake_exec,
            on_text_chunk=chunks2.append,
        )
        streamed2 = "".join(chunks2)
        assert "[TOOL_CALL]" not in streamed2
        assert "trash_files" not in streamed2
        assert "好的，我帮你提交一下。" in streamed2
        assert r2.pending_confirmation_id == "agy-fb-99"
        assert "将 x.txt 移入回收站" in r2.answer
        assert "将 x.txt 移入回收站" in streamed2  # Fallback emitted despite round-0 preamble!

        await engine.close()
