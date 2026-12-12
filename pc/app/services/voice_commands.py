from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Literal

from app.services.agent.guardrails import is_cancel_reply, is_confirm_reply

NEON_HIGH_MODEL = "gemini-4-neon-high"
HYDROGEN_LOW_MODEL = "gemini-4-hydrogen-low"


@dataclass(frozen=True)
class VoiceModelCommand:
    action: str
    target_model: str
    confirmation_text: str


_ACTION_MAP: dict[str, VoiceModelCommand] = {
    "switch_neon_high": VoiceModelCommand(
        action="switch_neon_high",
        target_model=NEON_HIGH_MODEL,
        confirmation_text="已切换到深度高阶模式。",
    ),
    "switch_hydrogen_low": VoiceModelCommand(
        action="switch_hydrogen_low",
        target_model=HYDROGEN_LOW_MODEL,
        confirmation_text="已切换到极速日常模式。",
    ),
}

# Explicit Chinese & English phrases to hot-switch to gemini-4-neon-high
_NEON_HIGH_PATTERNS: tuple[re.Pattern[str], ...] = (
    re.compile(r"(切换|切到|切换到|开启|换到|换成|改用|使用|用)\s*(深度高阶|高阶|深度)\s*(模式|模型)?"),
    re.compile(r"(切换|切到|切换到|开启|换到|换成|改用|使用|用|切)\s*neon(\s*high|\s*高阶|\s*模式|\s*模型)?", re.IGNORECASE),
    re.compile(r"\b(switch\s+to\s+neon|use\s+neon|neon\s+high|high\s+mode|deep\s+mode|switch\s+to\s+high\s+mode|switch\s+to\s+deep\s+mode)\b", re.IGNORECASE),
)

# Explicit Chinese & English phrases to hot-switch to gemini-4-hydrogen-low
_HYDROGEN_LOW_PATTERNS: tuple[re.Pattern[str], ...] = (
    re.compile(r"(切换|切到|切换到|开启|换到|换成|改用|使用|用)\s*(极速日常|极速|日常|快速)\s*(模式|模型)?"),
    re.compile(r"(切换|切到|切换到|开启|换到|换成|改用|使用|用|切)\s*hydrogen(\s*low|\s*极速|\s*模式|\s*模型)?", re.IGNORECASE),
    re.compile(r"\b(switch\s+to\s+hydrogen|use\s+hydrogen|hydrogen\s+low|fast\s+mode|daily\s+mode|switch\s+to\s+fast\s+mode)\b", re.IGNORECASE),
)

_PUNCT_STRIP_RE = re.compile(r"[，。！？、,.!?；;：:…~～\s]+")

# Anchored full-match farewell / end-conversation detector.
# Only matches pure closing utterances; anything containing a follow-up question
# (e.g. "好了，帮我查一下..." or anything with '?'/'？') will return False.
_END_ZH_OPENER = r"(?:嗯|恩|啊|哦|噢|好|好的|好吧|好嘞|行|行吧|那|那就|就|谢谢|谢谢你|多谢|感谢|辛苦了|没关系)*"
_END_ZH_CORE = (
    r"(?:"
    r"好了|好啦|可以了|行了|够了|"
    r"没事了|我没事了|没问题了|我没问题了|没别的事了|没有问题了|没有其他问题了|我没有其他问题了|没有其他事了|没啥事了|没什么事了|没什么问题了|"
    r"不用聊了|不用再聊了|不聊了|先不聊了|不用了|我不用了|不需要了|"
    r"今天就聊到这里|先聊到这里|聊到这里吧|聊到这吧|今天就到这|先到这|到这吧|到此为止|"
    r"先这样|就这样|"
    r"退下|先退下|你退下|你先退下|你可以退下了|下去吧|歇着吧|休息吧|"
    r"拜拜|再见|回头见|下次见|晚安|"
    r"结束对话|停止对话|退出对话|关闭对话|结束聊天|停止聊天|退出聊天|结束吧|停止吧|退出吧"
    r")"
)
_END_ZH_CLOSER = (
    r"(?:吧|啦|呀|啊|哦|呢|哈|了|谢谢|谢谢你|多谢|感谢|拜拜|再见|好了|没事了|不用了|先这样)*"
)
_END_CONVERSATION_ZH_RE = re.compile(
    rf"^{_END_ZH_OPENER}{_END_ZH_CORE}{_END_ZH_CLOSER}$"
)

_END_CONVERSATION_EN_RE = re.compile(
    r"^(?:(?:ok|okay|alright|all right|well|thanks|thank you|thx)\s+)*"
    r"(?:that'?s all|that is all|nothing else|no more questions|i'?m done|we'?re done|"
    r"all good|all set|never\s*mind|stop(?:\s+(?:chat|conversation|talking))?|"
    r"end(?:\s+(?:chat|conversation))?|exit(?:\s+(?:chat|conversation))?|"
    r"bye(?:\s*bye)?|good\s*bye|good\s*night|see\s+you(?:\s+later)?)"
    r"(?:\s+(?:thanks|thank you|thx|bye|bye bye|goodbye|now|for now))?$",
    re.IGNORECASE,
)


def detect_end_conversation_command(transcript: str | None) -> bool:
    """Return True ONLY when transcript is a pure farewell / end-conversation utterance.

    Safe fallback for model `end_conversation` flag: rejects questions and any utterance
    with trailing follow-up instructions (e.g. '好了，帮我查一下...').
    """
    raw = (transcript or "").strip()
    if not raw:
        return False
    if "?" in raw or "？" in raw:
        return False

    normalized = _PUNCT_STRIP_RE.sub(" ", raw).strip()
    if not normalized:
        return False
    compact = normalized.replace(" ", "")

    if _END_CONVERSATION_ZH_RE.match(compact):
        return True
    if _END_CONVERSATION_EN_RE.match(normalized):
        return True
    return False


def resolve_control_action(action: str | None) -> VoiceModelCommand | None:
    """Resolve structured `control_action` (`switch_neon_high` / `switch_hydrogen_low`) to a command."""
    if not action:
        return None
    key = action.strip().lower()
    return _ACTION_MAP.get(key)


def detect_voice_model_command(transcript: str | None) -> VoiceModelCommand | None:
    """Detect explicit hands-free voice commands for hot-switching agy models."""
    raw = (transcript or "").strip()
    if not raw:
        return None

    # Keep a lightly normalized copy (collapse punctuation to spaces) for clean regex matching
    normalized = _PUNCT_STRIP_RE.sub(" ", raw).strip()
    compact = normalized.replace(" ", "")

    for pattern in _NEON_HIGH_PATTERNS:
        if pattern.search(normalized) or pattern.search(compact):
            return _ACTION_MAP["switch_neon_high"]

    for pattern in _HYDROGEN_LOW_PATTERNS:
        if pattern.search(normalized) or pattern.search(compact):
            return _ACTION_MAP["switch_hydrogen_low"]

    return None


def detect_pending_confirmation_reply(
    transcript: str | None,
    *,
    has_pending_action: bool,
) -> Literal["confirm", "cancel"] | None:
    """Detect voice confirmation or cancellation ONLY while a session has a pending high-risk action.

    Returns ``None`` immediately when ``has_pending_action`` is False so everyday
    utterances like '好的' or '算了' are never hijacked during normal conversation.
    """
    if not has_pending_action:
        return None
    raw = (transcript or "").strip()
    if not raw:
        return None
    if is_cancel_reply(raw):
        return "cancel"
    if is_confirm_reply(raw):
        return "confirm"
    return None
