from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Literal

VisionIntent = Literal["none", "inspect", "visual_memory"]


@dataclass(frozen=True)
class VisionRouteDecision:
    need_photo: bool
    matched_keyword: str = ""
    photo_question: str = ""
    intent: VisionIntent = "none"


# Chinese visual-memory phrases indicating the user wants to snap AND persist a visual memory.
_ZH_VISUAL_MEMORY_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    (
        "拍下来记住",
        re.compile(r"(?:拍下来|拍一下|拍张照?|拍个照|拍照).{0,8}(?:记住|记一下|记下来|帮我记|留档|存下来)"),
    ),
    (
        "记住视觉位置",
        re.compile(
            r"(?:记住|记一下|记下来|记着|帮我记).{0,16}"
            r"(?:放这|放在这|放这里|放在这里|放这儿|放在这儿|放那|放在那|在这|在这里|在这儿|"
            r"停这|停在这|停在这里|停这儿|白板|黑板|账单|小票|发票|收据|门牌|车位|停车位|"
            r"这个位置|这个地方|这个画面|这个东西|眼前|面前|桌上|桌子上|手里|手上|屏幕)"
        ),
    ),
    (
        "放这记住",
        re.compile(r"(?:放这|放在这|放这里|放在这里|放这儿|放在这儿|停在这|停这里).{0,8}(?:记住|记一下|记下来|帮我记)"),
    ),
    (
        "视觉记忆",
        re.compile(r"(?:视觉记忆|存到相册记忆|存进视觉相册|记下这个画面|记录一下眼前|记一下眼前|记住眼前)"),
    ),
)

_EN_VISUAL_MEMORY_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = tuple(
    (label, re.compile(pattern, re.IGNORECASE))
    for label, pattern in (
        ("remember where i put", r"\bremember\s+where\s+i\s+(?:put|left|placed|parked)\b"),
        (
            "remember this visual",
            r"\bremember\s+this\s+(?:spot|place|location|whiteboard|receipt|bill|note|label|parking|view|scene|desk)\b",
        ),
        ("take a photo to remember", r"\b(?:take\s+a\s+(?:photo|picture)|snap\s+(?:this|a\s+photo))\s+(?:and|to)\s+remember\b"),
        ("save to visual memory", r"\bsave\s+(?:this|a\s+photo)\s+to\s+(?:visual\s+)?memory\b"),
        ("visual memory", r"\bvisual\s+memory\b"),
    )
)

_RECALL_QUESTION_HINTS = ("放哪", "在哪", "在哪里", "哪儿", "哪里")
_EN_RECALL_QUESTION_RE = re.compile(r"\b(?:do|did|can|could|would)\s+you\s+remember\b", re.IGNORECASE)


# Chinese visual intent phrases that strongly indicate the user wants the glasses camera to look.
_ZH_KEYWORDS: tuple[str, ...] = (
    "看看",
    "看下",
    "看一下",
    "帮我看",
    "给我看",
    "拍一下",
    "拍张",
    "拍个照",
    "拍照",
    "这是什么",
    "那是什么",
    "这是啥",
    "那是啥",
    "手里",
    "手上",
    "桌上",
    "桌子上",
    "屏幕",
    "电脑上",
    "报错",
    "错误码",
    "读一下",
    "念一下",
    "眼前",
    "前面",
    "面前",
    "照片",
    "图片",
    "识别",
    "认一下",
    "翻译一下这个",
    "翻译这个",
    "上面写",
    "写着什么",
    "写的什么",
    "长什么样",
    "什么颜色",
    "什么牌子",
    "什么东西",
    "配料表",
    "说明书",
    "菜单",
    "路牌",
    "二维码",
)

# English visual intent patterns (matched case-insensitively on word boundaries).
_EN_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = tuple(
    (phrase, re.compile(rf"\b{re.escape(phrase)}\b", re.IGNORECASE))
    for phrase in (
        "what am i looking at",
        "look at",
        "what is this",
        "what's this",
        "what is that",
        "what's that",
        "take a photo",
        "take a picture",
        "snap a photo",
        "read this",
        "read that",
        "on my screen",
        "on the screen",
        "in my hand",
        "in front of me",
        "identify this",
        "translate this",
        "describe what you see",
        "what does this say",
    )
)


def detect_visual_intent(transcript: str) -> VisionRouteDecision:
    """Fast-path check for visual keywords so the glasses can snap a photo without waiting for LLM turn 1."""
    cleaned = (transcript or "").strip()
    if not cleaned:
        return VisionRouteDecision(need_photo=False, intent="none")

    # Check first-person visual-memory capture intent before generic inspection.
    # Avoid misclassifying recall questions ("你记得我把钥匙放哪了吗？") as new captures.
    is_recall_question = (
        "?" in cleaned
        or "？" in cleaned
        or any(hint in cleaned for hint in _RECALL_QUESTION_HINTS)
        or bool(_EN_RECALL_QUESTION_RE.search(cleaned))
    )
    if not is_recall_question:
        for label, pattern in _ZH_VISUAL_MEMORY_PATTERNS:
            if pattern.search(cleaned):
                return VisionRouteDecision(
                    need_photo=True,
                    matched_keyword=label,
                    photo_question=cleaned,
                    intent="visual_memory",
                )
        for label, pattern in _EN_VISUAL_MEMORY_PATTERNS:
            if pattern.search(cleaned):
                return VisionRouteDecision(
                    need_photo=True,
                    matched_keyword=label,
                    photo_question=cleaned,
                    intent="visual_memory",
                )

    for kw in _ZH_KEYWORDS:
        if kw in cleaned:
            return VisionRouteDecision(
                need_photo=True,
                matched_keyword=kw,
                photo_question=cleaned,
                intent="inspect",
            )

    for phrase, pattern in _EN_PATTERNS:
        if pattern.search(cleaned):
            return VisionRouteDecision(
                need_photo=True,
                matched_keyword=phrase,
                photo_question=cleaned,
                intent="inspect",
            )

    return VisionRouteDecision(need_photo=False, intent="none")
