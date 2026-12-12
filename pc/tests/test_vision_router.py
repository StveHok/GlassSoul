from __future__ import annotations

import pytest

from app.services.vision_router import detect_visual_intent


@pytest.mark.parametrize(
    "utterance",
    [
        "帮我看看这是什么",
        "看下我手里拿着的东西",
        "屏幕上的报错是什么意思",
        "拍一下桌上的水杯",
        "念一下上面写着什么",
        "识别一下眼前这个二维码",
        "翻译一下这个英文菜单",
        "前面这个路牌写的什么",
        "What am I looking at right now?",
        "Can you look at this error on my screen?",
        "Take a photo and read this label",
        "What is this thing in my hand?",
        "Describe what you see in front of me",
    ],
)
def test_visual_queries_trigger_need_photo(utterance: str):
    decision = detect_visual_intent(utterance)
    assert decision.need_photo is True
    assert decision.matched_keyword != ""
    assert decision.photo_question == utterance


@pytest.mark.parametrize(
    "utterance",
    [
        "明天北京天气怎么样",
        "用两句话介绍一下高通骁龙AR1",
        "十五乘以二十三等于多少",
        "给我讲一个简短的笑话",
        "提醒我今晚八点开会",
        "How far is the Moon from Earth?",
        "Explain how Bluetooth A2DP works in two sentences",
        "",
        "   ",
    ],
)
def test_non_visual_queries_do_not_trigger_photo(utterance: str):
    decision = detect_visual_intent(utterance)
    assert decision.need_photo is False
    assert decision.matched_keyword == ""
