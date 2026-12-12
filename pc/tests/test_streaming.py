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
from app.services.engines.agy_engine import AgyEngine
from app.services.streaming import (
    IncrementalAnswerExtractor,
    OrderedStreamingTTS,
    SentenceBuffer,
)
from app.services.tts.base import TTSProvider, TTSResult
from app.services.voice_commands import HYDROGEN_LOW_MODEL, NEON_HIGH_MODEL
from tests.conftest import FakeASR, FakeEngine, FakeTTSProvider, make_jpeg_bytes, make_wav_bytes
from tests.test_agy_acp import MockAcpSubprocess

AUTH = {"Authorization": "Bearer stream-test-token"}


# ---------------------------------------------------------------------------
# 1. IncrementalAnswerExtractor unit tests
# ---------------------------------------------------------------------------


def test_extractor_streams_json_answer_incrementally_char_by_char():
    payload = (
        '{"transcript":"今天天气怎么样","need_photo":false,"photo_question":"",'
        '"control_action":"","end_conversation":false,'
        '"answer":"今天北京晴朗。\\n气温约22度，\\"非常舒适\\"！\\u4f60\\u597d\\uD83D\\uDE00"}'
    )
    extractor = IncrementalAnswerExtractor()
    emitted_parts: list[str] = []
    emitted_before_close_brace = False

    for idx, ch in enumerate(payload):
        delta = extractor.feed(ch)
        if delta:
            emitted_parts.append(delta)
            if idx < len(payload) - 2:
                emitted_before_close_brace = True

    tail = extractor.flush()
    if tail:
        emitted_parts.append(tail)

    full = "".join(emitted_parts)
    assert emitted_before_close_brace is True
    assert full == '今天北京晴朗。\n气温约22度，"非常舒适"！你好😀'
    assert extractor.has_emitted is True
    assert extractor.suppressed is False


def test_extractor_handles_code_fenced_json():
    payload = (
        '```json\n'
        '{"transcript":"测试","need_photo":false,"photo_question":"",'
        '"control_action":"","end_conversation":false,"answer":"第一句。第二句。"}\n'
        '```'
    )
    extractor = IncrementalAnswerExtractor()
    chunks = [payload[i : i + 5] for i in range(0, len(payload), 5)]
    out = "".join(extractor.feed(c) for c in chunks) + extractor.flush()
    assert out == "第一句。第二句。"


@pytest.mark.parametrize(
    "payload",
    [
        # need_photo=true -> zero false-start audio even if answer has stray text
        '{"transcript":"看看前面","need_photo":true,"photo_question":"看前面","control_action":"","end_conversation":false,"answer":"不应该播报"}',
        # end_conversation=true -> zero false-start audio
        '{"transcript":"好了不用了","need_photo":false,"photo_question":"","control_action":"","end_conversation":true,"answer":"不应该播报"}',
        # control_action non-empty -> zero false-start audio
        '{"transcript":"切换高阶模式","need_photo":false,"photo_question":"","control_action":"switch_neon_high","end_conversation":false,"answer":"不应该播报"}',
        # answer appears before need_photo is verified -> zero false-start audio
        '{"answer":"顺序错位不能抢跑","need_photo":true}',
    ],
)
def test_extractor_suppresses_non_spoken_json_zero_false_start(payload: str):
    extractor = IncrementalAnswerExtractor()
    out = "".join(extractor.feed(payload[i : i + 4]) for i in range(0, len(payload), 4))
    out += extractor.flush()
    assert out == ""
    assert extractor.has_emitted is False
    assert extractor.suppressed is True


def test_extractor_suppress_transcript_hook_blocks_before_answer():
    payload = (
        '{"transcript":"好了，拜拜","need_photo":false,"photo_question":"",'
        '"control_action":"","end_conversation":false,"answer":"再见！"}'
    )
    extractor = IncrementalAnswerExtractor(suppress_transcript_fn=lambda t: "拜拜" in t)
    out = "".join(extractor.feed(ch) for ch in payload) + extractor.flush()
    assert out == ""
    assert extractor.suppressed is True


def test_extractor_plain_text_fallback_and_need_photo_marker_suppression():
    # Plain text without JSON streams immediately
    ext_plain = IncrementalAnswerExtractor()
    out1 = ext_plain.feed("今天北京") + ext_plain.feed("天气晴朗。") + ext_plain.flush()
    assert out1 == "今天北京天气晴朗。"
    assert ext_plain.suppressed is False

    # [NEED_PHOTO] marker split across chunks is fully suppressed
    ext_np = IncrementalAnswerExtractor()
    out2 = ext_np.feed("[NE") + ext_np.feed("ED_PHOTO] 查看面前屏幕") + ext_np.flush()
    assert out2 == ""
    assert ext_np.suppressed is True

    # Non-marker bracketed plain text still emits cleanly
    ext_br = IncrementalAnswerExtractor()
    out3 = ext_br.feed("[提示") + ext_br.feed("] 请注意前方台阶。") + ext_br.flush()
    assert out3 == "[提示] 请注意前方台阶。"


# ---------------------------------------------------------------------------
# 2. SentenceBuffer unit tests
# ---------------------------------------------------------------------------


def test_sentence_buffer_splits_chinese_and_english_sentences_and_ignores_decimals():
    buf = SentenceBuffer()
    out: list[str] = []
    # Split right across decimal "3." + "14" to ensure chunk boundary doesn't misfire
    for chunk in [
        "圆周率约等于3.",
        "14，非常好记。",
        "价格是12.50元！",
        "Really? ",
        "Version v2.0 is ready. ",
        "最后一句",
    ]:
        out.extend(buf.push(chunk))
    out.extend(buf.flush())

    assert out == [
        "圆周率约等于3.14，非常好记。",
        "价格是12.50元！",
        "Really?",
        "Version v2.0 is ready.",
        "最后一句",
    ]


def test_sentence_buffer_min_visible_chars_guard():
    buf = SentenceBuffer()
    # Single char "嗯。" (< 2 visible chars) must NOT emit alone
    assert buf.push("嗯。") == []
    out = buf.push("好的，我明白了。")
    assert out == ["嗯。好的，我明白了。"]

    # 2 visible chars ("好的。") emits immediately
    assert buf.push("好的。") == ["好的。"]


def test_sentence_buffer_comma_fallback_only_over_35_chars():
    buf = SentenceBuffer(enable_soft_split=True)
    # <= 35 chars with commas: should NOT split on comma
    short_clause = "今天天气非常晴朗，微风轻拂，适合出门散步"
    assert len(short_clause) < 35
    assert buf.push(short_clause) == []

    # Push more text pushing unbroken buffer > 35 chars -> splits at comma with prefix >= 16 chars
    more = "，而且傍晚温度也很舒适不会太冷，记得带件薄外套"
    emitted = buf.push(more)
    assert len(emitted) >= 1
    assert emitted[0].endswith("，")
    assert len(emitted[0]) >= 16

    tail = buf.flush()
    assert len(tail) == 1
    assert "薄外套" in tail[0]


def test_sentence_buffer_ignores_thousands_comma_in_numbers():
    buf = SentenceBuffer(enable_soft_split=True)
    # Long string with numeric comma 1,000,000 before Chinese comma
    text = "这个项目的总预算大约是1,000,000元人民币，我们计划在下个月正式启动第一期测试工作"
    emitted = buf.push(text)
    assert len(emitted) == 1
    assert "1,000,000" in emitted[0]
    assert emitted[0].endswith("，")
    tail = buf.flush()
    assert tail == ["我们计划在下个月正式启动第一期测试工作"]


def test_sentence_buffer_default_keeps_long_sentence_intact():
    sentence = "今天天气非常晴朗，微风轻拂，适合出门散步，而且傍晚温度也很舒适不会太冷，记得出门的时候顺手带一件轻薄的小外套。"
    assert len(sentence) == 55
    buf = SentenceBuffer()
    assert buf.push(sentence[:-1]) == []
    assert buf.push(sentence[-1]) == [sentence]
    assert buf.flush() == []


def test_sentence_buffer_default_splits_complete_sentences():
    buf = SentenceBuffer()
    assert buf.push("第一句。第二句。") == ["第一句。", "第二句。"]
    assert buf.flush() == []


# ---------------------------------------------------------------------------
# 3. OrderedStreamingTTS unit tests
# ---------------------------------------------------------------------------


class _DelayedFakeTTS(TTSProvider):
    provider_name = "edge"

    def __init__(self, delays_by_text: dict[str, float]) -> None:
        self._delays = delays_by_text
        self.active = 0
        self.max_active = 0
        self.completed_order: list[str] = []

    async def synthesize(self, text: str) -> TTSResult:
        self.active += 1
        self.max_active = max(self.max_active, self.active)
        try:
            await asyncio.sleep(self._delays.get(text, 0.01))
            self.completed_order.append(text)
            return TTSResult(
                audio_bytes=f"MP3:{text}".encode("utf-8"),
                mime_type="audio/mpeg",
                latency_ms=int(self._delays.get(text, 0.01) * 1000),
                provider=self.provider_name,
            )
        finally:
            self.active -= 1


@pytest.mark.asyncio
async def test_ordered_streaming_tts_strict_order_and_concurrency_cap():
    # Sentence 0 is slowest, sentence 1 is fastest, sentence 2 & 3 verify semaphore(2) cap
    tts = _DelayedFakeTTS(
        {
            "第一句。": 0.12,
            "第二句。": 0.01,
            "第三句。": 0.03,
            "第四句。": 0.02,
        }
    )
    pipe = OrderedStreamingTTS(tts, max_concurrency=2)
    pipe.submit("第一句。")
    pipe.submit("第二句。")
    pipe.submit("第三句。")
    pipe.submit("第四句。")
    pipe.finish()

    yielded: list[tuple[int, str, bytes]] = []
    async for seq, text, res in pipe:
        yielded.append((seq, text, res.audio_bytes))

    # Even though sentence 1 finished first, outputs MUST be strictly 0, 1, 2, 3
    assert tts.completed_order[0] == "第二句。"
    assert [s for s, _, _ in yielded] == [0, 1, 2, 3]
    assert [t for _, t, _ in yielded] == ["第一句。", "第二句。", "第三句。", "第四句。"]
    assert tts.max_active <= 2


# ---------------------------------------------------------------------------
# 4. End-to-end NDJSON streaming HTTP tests (/v1/turn & /v1/turn/{id}/photo)
# ---------------------------------------------------------------------------


def _parse_ndjson(text: str) -> list[dict[str, Any]]:
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    return [json.loads(ln) for ln in lines]


class _ChunkedMockAcp(MockAcpSubprocess):
    """Emits reply text in fine-grained chunks so incremental extraction & sentence splitting run live."""

    def __init__(self, prompt_handlers: list[Any], *, chunk_size: int = 8) -> None:
        super().__init__(prompt_handlers=prompt_handlers)
        self._chunk_size = chunk_size

    def handle_client_line(self, raw_line: bytes) -> None:
        msg = json.loads(raw_line.decode("utf-8"))
        if msg.get("method") != "session/prompt":
            super().handle_client_line(raw_line)
            return

        req_id = msg.get("id")
        params = msg.get("params") or {}
        self.methods_seen.append(("session/prompt", params))
        handler = self._prompt_handlers.pop(0)
        reply_text, usage = handler(params) if callable(handler) else handler

        for i in range(0, len(reply_text), self._chunk_size):
            part = reply_text[i : i + self._chunk_size]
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
                "result": {"stopReason": "end_turn", "usage": usage},
            }
        )


def test_http_turn_and_photo_streaming_ndjson_with_agy_acp(tmp_path: Path):
    settings = Settings(
        _env_file=None,
        gateway_token="stream-test-token",
        active_engine="agy",
        agy_transport="acp",
        agy_native_audio=True,
        agy_on_demand_standby=True,
        agy_model=HYDROGEN_LOW_MODEL,
        data_dir=str(tmp_path / "data"),
    )
    real_agy = AgyEngine(settings)
    fake_tts = FakeTTSProvider(latency_ms=15)

    multi_sentence_reply = json.dumps(
        {
            "transcript": "介绍一下蓝牙音频",
            "need_photo": False,
            "photo_question": "",
            "control_action": "",
            "end_conversation": False,
            "answer": "蓝牙音频采用A2DP协议传输。它的延迟很低！非常适合智能眼镜日常播报。",
        },
        ensure_ascii=False,
    )
    need_photo_reply = json.dumps(
        {
            "transcript": "看看桌子上是什么",
            "need_photo": True,
            "photo_question": "查看桌面物体",
            "control_action": "",
            "end_conversation": False,
            "answer": "",
        },
        ensure_ascii=False,
    )
    photo_answer_reply = "桌上放着一个白色陶瓷杯。旁边还有一副眼镜。"
    end_chat_reply = json.dumps(
        {
            "transcript": "好了，不用聊了",
            "need_photo": False,
            "photo_question": "",
            "control_action": "",
            "end_conversation": True,
            "answer": "",
        },
        ensure_ascii=False,
    )
    switch_model_reply = json.dumps(
        {
            "transcript": "切换高阶模式",
            "need_photo": False,
            "photo_question": "",
            "control_action": "switch_neon_high",
            "end_conversation": False,
            "answer": "",
        },
        ensure_ascii=False,
    )

    mock_proc = _ChunkedMockAcp(
        prompt_handlers=[
            (multi_sentence_reply, {"cachedReadTokens": 16000}),
            (need_photo_reply, {"cachedReadTokens": 16000}),
            (photo_answer_reply, {"cachedReadTokens": 16000}),
            (end_chat_reply, {"cachedReadTokens": 16000}),
            (switch_model_reply, {"cachedReadTokens": 16000}),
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
            # 1. Multi-sentence streaming audio turn
            r1 = client.post(
                "/v1/turn",
                headers=AUTH,
                data={"session_id": "s-stream", "stream": "1"},
                files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
            )
            assert r1.status_code == 200
            assert "application/x-ndjson" in r1.headers["content-type"]
            events1 = _parse_ndjson(r1.text)
            audio_events = [e for e in events1 if e["event"] == "audio_chunk"]
            assert [e["seq"] for e in audio_events] == [0, 1, 2]
            assert audio_events[0]["text"] == "蓝牙音频采用A2DP协议传输。"
            assert audio_events[1]["text"] == "它的延迟很低！"
            assert audio_events[2]["text"] == "非常适合智能眼镜日常播报。"
            for e in audio_events:
                assert e["audio_mime"] == "audio/mpeg"
                assert len(base64.b64decode(e["audio_base64"])) > 10
            done1 = events1[-1]
            assert done1["event"] == "done"
            assert done1["transcript"] == "介绍一下蓝牙音频"
            assert done1["end_conversation"] is False
            assert done1["control_action"] == ""
            assert "first_audio" in done1["latency_ms"]
            assert done1["latency_ms"]["tts"] == 45

            # 2. Streaming need_photo -> 0 audio_chunk, 0 TTS calls, followed by streaming photo turn!
            tts_count_before = len(fake_tts.calls)
            r2 = client.post(
                "/v1/turn",
                headers=AUTH,
                data={"session_id": "s-stream", "stream": "true"},
                files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
            )
            assert r2.status_code == 200
            events2 = _parse_ndjson(r2.text)
            assert len(events2) == 1
            assert events2[0]["event"] == "need_photo"
            assert events2[0]["photo_question"] == "查看桌面物体"
            assert len(fake_tts.calls) == tts_count_before  # 0 false-start TTS!

            turn_id = events2[0]["turn_id"]
            r2p = client.post(
                f"/v1/turn/{turn_id}/photo",
                headers=AUTH,
                data={"stream": "1"},
                files={"image": ("snap.jpg", make_jpeg_bytes(), "image/jpeg")},
            )
            assert r2p.status_code == 200
            assert "application/x-ndjson" in r2p.headers["content-type"]
            events2p = _parse_ndjson(r2p.text)
            photo_chunks = [e for e in events2p if e["event"] == "audio_chunk"]
            assert [e["seq"] for e in photo_chunks] == [0, 1]
            assert "白色陶瓷杯" in photo_chunks[0]["text"]
            assert "眼镜" in photo_chunks[1]["text"]
            assert events2p[-1]["event"] == "done"
            assert events2p[-1]["end_conversation"] is False

            # 3. Streaming end_conversation=true -> 0 audio_chunk, 0 TTS calls!
            tts_count_before_end = len(fake_tts.calls)
            r3 = client.post(
                "/v1/turn",
                headers=AUTH,
                data={"session_id": "s-stream", "stream": "1"},
                files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
            )
            assert r3.status_code == 200
            events3 = _parse_ndjson(r3.text)
            assert len(events3) == 1
            assert events3[0]["event"] == "done"
            assert events3[0]["end_conversation"] is True
            assert events3[0]["answer"] == ""
            assert events3[0]["latency_ms"]["tts"] == 0
            assert len(fake_tts.calls) == tts_count_before_end

            # 4. Streaming control_action -> hot-switches model & emits confirmation audio_chunk + done
            r4 = client.post(
                "/v1/turn",
                headers=AUTH,
                data={"session_id": "s-stream", "stream": "1"},
                files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
            )
            assert r4.status_code == 200
            events4 = _parse_ndjson(r4.text)
            assert [e["event"] for e in events4] == ["audio_chunk", "done"]
            assert "深度高阶模式" in events4[0]["text"]
            assert events4[1]["control_action"] == "switch_neon_high"
            assert events4[1]["end_conversation"] is False
            assert settings.agy_model == NEON_HIGH_MODEL


def test_http_streaming_ndjson_openai_fallback_and_error_event(make_test_app):
    asr = FakeASR(transcript="明天会下雨吗", latency_ms=45)
    openai_eng = FakeEngine(
        "openai_compat",
        "deepseek-chat",
        native_audio=False,
        answer="明天多云转晴，不会下雨。",
        llm_latency_ms=300,
    )
    client, _, deps = make_test_app(
        token="stream-test-token",
        active_engine="openai_compat",
        asr=asr,
        openai_engine=openai_eng,
    )

    r = client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "s-oai-stream", "stream": "1"},
        files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
    )
    assert r.status_code == 200
    assert "application/x-ndjson" in r.headers["content-type"]
    events = _parse_ndjson(r.text)
    assert [e["event"] for e in events] == ["audio_chunk", "done"]
    assert events[0]["seq"] == 0
    assert events[0]["text"] == "明天多云转晴，不会下雨。"
    assert events[1]["engine"] == "openai_compat"
    assert events[1]["end_conversation"] is False
    assert len(deps["tts"].calls) == 1

    # Simulate engine failure in stream=1 -> emits {"event":"error","detail":...}
    async def boom(*args, **kwargs):
        raise RuntimeError("upstream openai timeout")

    openai_eng.run_text_turn = boom  # type: ignore[method-assign]
    r_err = client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "s-oai-stream", "stream": "1"},
        files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
    )
    assert r_err.status_code == 200
    err_events = _parse_ndjson(r_err.text)
    assert len(err_events) == 1
    assert err_events[0]["event"] == "error"
    assert "upstream openai timeout" in err_events[0]["detail"]
