from __future__ import annotations

import base64
import time

from tests.conftest import FakeASR, FakeEngine, make_jpeg_bytes, make_wav_bytes

AUTH = {"Authorization": "Bearer secret-test-token"}


def test_single_turn_voice_answer_agy(make_test_app):
    asr = FakeASR(transcript="用两句话介绍高通骁龙AR1", latency_ms=180)
    agy = FakeEngine("agy", "gemini-4-hydrogen-low", answer="骁龙AR1是高通专为智能眼镜设计的低功耗芯片。", llm_latency_ms=920)
    client, _, deps = make_test_app(asr=asr, agy_engine=agy)

    resp = client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "glasses-s1", "language": "zh", "instructions": "简洁回答"},
        files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
    )
    assert resp.status_code == 200
    body = resp.json()

    # Exact frozen contract keys
    assert body["status"] == "done"
    assert isinstance(body["turn_id"], str) and len(body["turn_id"]) > 8
    assert body["transcript"] == "用两句话介绍高通骁龙AR1"
    assert body["answer"] == "骁龙AR1是高通专为智能眼镜设计的低功耗芯片。"
    assert body["engine"] == "agy"
    assert body["audio_mime"] == "audio/mpeg"
    decoded_audio = base64.b64decode(body["audio_base64"])
    assert len(decoded_audio) > 10
    assert body["latency_ms"]["asr"] == 180
    assert body["latency_ms"]["llm"] == 920
    assert body["latency_ms"]["tts"] == 85
    assert body["latency_ms"]["total"] >= 0

    assert len(agy.text_calls) == 1
    assert agy.text_calls[0]["language"] == "zh"
    assert agy.text_calls[0]["instructions"] == "简洁回答"
    assert len(deps["tts"].calls) == 1


def test_two_step_fast_path_need_photo_then_photo_done(make_test_app):
    asr = FakeASR(transcript="帮我看看眼前这是什么", latency_ms=210)
    agy = FakeEngine("agy", "gemini-4-hydrogen-low", answer="这是一个黄色外壳的测试卡片。", llm_latency_ms=1100)
    client, _, deps = make_test_app(asr=asr, agy_engine=agy)

    # Step 1: audio only -> visual keyword fast-path returns need_photo WITHOUT calling LLM
    r1 = client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "glasses-vis-1"},
        files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
    )
    assert r1.status_code == 200
    b1 = r1.json()
    assert b1["status"] == "need_photo"
    assert b1["transcript"] == "帮我看看眼前这是什么"
    assert b1["photo_question"] == "帮我看看眼前这是什么"
    assert b1["engine"] == "agy"
    assert b1["latency_ms"]["asr"] == 210
    assert b1["latency_ms"]["llm"] == 0
    assert b1["latency_ms"]["tts"] == 0
    assert len(agy.text_calls) == 0  # Fast-path skipped turn-1 LLM!

    turn_id = b1["turn_id"]

    # Step 2: glasses uploads 576x432 JPEG to /v1/turn/{turn_id}/photo
    r2 = client.post(
        f"/v1/turn/{turn_id}/photo",
        headers=AUTH,
        files={"image": ("photo.jpg", make_jpeg_bytes(576, 432), "image/jpeg")},
    )
    assert r2.status_code == 200
    b2 = r2.json()
    assert b2["status"] == "done"
    assert b2["turn_id"] == turn_id
    assert b2["transcript"] == "帮我看看眼前这是什么"
    assert "黄色外壳" in b2["answer"]
    assert b2["engine"] == "agy"
    assert b2["audio_mime"] == "audio/mpeg"
    assert len(base64.b64decode(b2["audio_base64"])) > 10
    assert b2["latency_ms"]["asr"] == 210
    assert b2["latency_ms"]["llm"] == 1100
    assert b2["latency_ms"]["tts"] == 85
    assert len(agy.photo_calls) == 1
    assert agy.photo_calls[0]["image_path"].exists()

    # Photo is retrievable for dashboard display
    r_img = client.get(f"/v1/photos/{turn_id}.jpg")
    assert r_img.status_code == 200
    assert r_img.headers["content-type"] == "image/jpeg"

    # Consuming same turn_id twice -> 404
    r_dup = client.post(
        f"/v1/turn/{turn_id}/photo",
        headers=AUTH,
        files={"image": ("photo.jpg", make_jpeg_bytes(), "image/jpeg")},
    )
    assert r_dup.status_code == 404


def test_llm_fallback_need_photo_state_machine(make_test_app):
    # Utterance has NO fast-path keyword, so agy LLM decides it needs a photo
    asr = FakeASR(transcript="这件衣服搭不搭", latency_ms=150)
    agy = FakeEngine(
        "agy",
        "gemini-4-hydrogen-low",
        need_photo=True,
        photo_question="需要看衣服颜色和款式",
        answer="蓝白搭配很清爽。",
        llm_latency_ms=600,
    )
    client, _, _ = make_test_app(asr=asr, agy_engine=agy)

    r1 = client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "s-fallback"},
        files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
    )
    assert r1.status_code == 200
    b1 = r1.json()
    assert b1["status"] == "need_photo"
    assert b1["photo_question"] == "需要看衣服颜色和款式"
    assert b1["latency_ms"]["llm"] == 600
    assert len(agy.text_calls) == 1

    r2 = client.post(
        f"/v1/turn/{b1['turn_id']}/photo",
        headers=AUTH,
        files={"image": ("photo.jpg", make_jpeg_bytes(), "image/jpeg")},
    )
    assert r2.status_code == 200
    b2 = r2.json()
    assert b2["status"] == "done"
    assert b2["latency_ms"]["llm"] == 1200  # turn1 600 + photo 600


def test_turn_with_inline_image_skips_need_photo(make_test_app):
    asr = FakeASR(transcript="帮我看看这是什么", latency_ms=100)
    agy = FakeEngine("agy", "gemini-4-hydrogen-low", answer="这是一杯咖啡。", llm_latency_ms=500)
    client, _, _ = make_test_app(asr=asr, agy_engine=agy)

    resp = client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "s-inline"},
        files={
            "audio": ("turn.wav", make_wav_bytes(), "audio/wav"),
            "image": ("photo.jpg", make_jpeg_bytes(), "image/jpeg"),
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "done"
    assert body["answer"] == "这是一杯咖啡。"
    assert agy.text_calls[0]["has_image"] is True


def test_expired_pending_turn_returns_404(make_test_app):
    asr = FakeASR(transcript="看看眼前这是啥", latency_ms=50)
    client, _, _ = make_test_app(asr=asr, pending_turn_ttl_s=0)

    r1 = client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "s-exp"},
        files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
    )
    assert r1.status_code == 200
    turn_id = r1.json()["turn_id"]
    time.sleep(0.02)

    r2 = client.post(
        f"/v1/turn/{turn_id}/photo",
        headers=AUTH,
        files={"image": ("photo.jpg", make_jpeg_bytes(), "image/jpeg")},
    )
    assert r2.status_code == 404


def test_native_audio_and_photo_flow(make_test_app):
    asr = FakeASR(transcript="SHOULD NOT BE CALLED")
    agy_native = FakeEngine(
        "agy",
        "gemini-4-hydrogen-low",
        native_audio=True,
        need_photo=True,
        transcript_for_audio="帮我看下这张发票金额",
        photo_question="查看发票金额",
        answer="发票总金额是128元。",
        llm_latency_ms=420,
    )
    client, _, _ = make_test_app(active_engine="agy", asr=asr, agy_engine=agy_native)

    r1 = client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "s-native"},
        files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
    )
    assert r1.status_code == 200
    b1 = r1.json()
    assert b1["status"] == "need_photo"
    assert b1["engine"] == "agy"
    assert b1["transcript"] == "帮我看下这张发票金额"
    assert b1["latency_ms"]["asr"] == 0  # Native audio bypasses local ASR!
    assert len(asr.calls) == 0
    assert len(agy_native.audio_calls) == 1

    r2 = client.post(
        f"/v1/turn/{b1['turn_id']}/photo",
        headers=AUTH,
        files={"image": ("photo.jpg", make_jpeg_bytes(), "image/jpeg")},
    )
    assert r2.status_code == 200
    b2 = r2.json()
    assert b2["status"] == "done"
    assert "128元" in b2["answer"]
    assert b2["latency_ms"]["asr"] == 0


def test_dashboard_html_and_text_test_panel(make_test_app):
    client, _, _ = make_test_app()

    # GET / serves HTML dashboard
    r_home = client.get("/")
    assert r_home.status_code == 200
    assert "XiaoLink Assistant" in r_home.text

    # Browser text test endpoint
    r_txt = client.post(
        "/v1/dashboard/test-text",
        headers=AUTH,
        data={"text": "你好，测试一下", "session_id": "web-dashboard"},
    )
    assert r_txt.status_code == 200
    assert r_txt.json()["status"] == "done"

    # Dashboard state contains recorded history & stats
    r_state = client.get("/v1/dashboard/state", headers=AUTH)
    assert r_state.status_code == 200
    st = r_state.json()
    assert len(st["history"]) == 1
    assert "agy" in st["engine_stats"]

    # TTS preview endpoint works with fake injected TTS
    r_tts = client.post(
        "/v1/dashboard/test-tts",
        headers=AUTH,
        json={"text": "试听一下微软云端语音。"},
    )
    assert r_tts.status_code == 200
    t_body = r_tts.json()
    assert t_body["ok"] is True
    assert len(base64.b64decode(t_body["audio_base64"])) > 10
