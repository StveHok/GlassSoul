from __future__ import annotations

import re
from abc import ABC, abstractmethod
from dataclasses import dataclass


@dataclass(frozen=True)
class TTSResult:
    audio_bytes: bytes
    mime_type: str
    latency_ms: int
    provider: str


_FENCED_CODE_RE = re.compile(r"```[\s\S]*?```")
_INLINE_CODE_RE = re.compile(r"`([^`]+)`")
_MD_LINK_RE = re.compile(r"\[([^\]]+)\]\((?:[^)]+)\)")
_URL_RE = re.compile(r"https?://\S+")
_HEADING_RE = re.compile(r"(?m)^\s*#{1,6}\s*")
_BULLET_RE = re.compile(r"(?m)^\s*[-*•]\s+")
_BOLD_ITALIC_RE = re.compile(r"(\*\*|__|\*|~~)")
_MULTISPACE_RE = re.compile(r"[ \t]+")
_MULTINEWLINE_RE = re.compile(r"\n+")


def clean_text_for_voice(text: str) -> str:
    """Strip Markdown formatting, URLs, and code fences so text reads naturally over glasses speakers."""
    if not text:
        return ""
    s = text.replace("\r\n", "\n").replace("\r", "\n")
    s = _FENCED_CODE_RE.sub(" ", s)
    s = _MD_LINK_RE.sub(r"\1", s)
    s = _URL_RE.sub("", s)
    s = _INLINE_CODE_RE.sub(r"\1", s)
    s = _HEADING_RE.sub("", s)
    s = _BULLET_RE.sub("", s)
    s = _BOLD_ITALIC_RE.sub("", s)
    s = _MULTINEWLINE_RE.sub("。", s)
    s = re.sub(r"[。！？!?]{2,}", "。", s)
    s = _MULTISPACE_RE.sub(" ", s).strip()
    return s


class TTSProvider(ABC):
    """Pluggable Text-to-Speech provider interface."""

    provider_name: str = "base"

    @abstractmethod
    async def synthesize(self, text: str) -> TTSResult:
        """Synthesize spoken audio bytes from plain text."""

    async def prewarm(self) -> None:
        """Optionally prepare resources for the next synthesis call."""
        return None

    async def close(self) -> None:
        """Release idle resources. The next synthesis call can reopen them."""
        return None
