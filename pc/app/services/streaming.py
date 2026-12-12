from __future__ import annotations

import asyncio
import json
import re
from collections.abc import AsyncIterator, Callable
from contextlib import suppress
from typing import Any

from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice

_VISIBLE_CLEAN_RE = re.compile(r"[\s，。！？、,.!?；;：:“”\"'‘’（）()【】\[\]《》<>…—\-~～`]+")
_STRONG_PUNCT = frozenset("。！？!?；;\n")
_SOFT_PUNCT = frozenset("，,、：:")
_CLOSING_TRAILING = frozenset("”’\"'）)】》")
_NEED_PHOTO_PREFIX = "[need_photo]"

_JSON_SIMPLE_ESCAPES: dict[str, str] = {
    '"': '"',
    "\\": "\\",
    "/": "/",
    "b": "\b",
    "f": "\f",
    "n": "\n",
    "r": "\r",
    "t": "\t",
}


def _visible_char_count(text: str) -> int:
    if not text:
        return 0
    return len(_VISIBLE_CLEAN_RE.sub("", text))


class _JsonStringDecoder:
    """Incremental JSON string content decoder (expects opening quote already consumed)."""

    def __init__(self) -> None:
        self.done: bool = False
        self._in_escape: bool = False
        self._unicode_buf: str | None = None
        self._pending_high_surrogate: int | None = None

    def _flush_pending_surrogate(self) -> str:
        if self._pending_high_surrogate is not None:
            self._pending_high_surrogate = None
            return ""
        return ""

    def feed_char(self, ch: str) -> tuple[str, bool]:
        """Consume one raw character from inside a JSON string.

        Returns `(decoded_text, ended)` where `ended=True` means the closing `"` was consumed.
        """
        if self.done:
            return "", True

        if self._unicode_buf is not None:
            self._unicode_buf += ch
            if len(self._unicode_buf) < 4:
                return "", False
            hex4 = self._unicode_buf
            self._unicode_buf = None
            try:
                cp = int(hex4, 16)
            except ValueError:
                self._flush_pending_surrogate()
                return "\\u" + hex4, False

            if 0xD800 <= cp <= 0xDBFF:
                self._pending_high_surrogate = cp
                return "", False
            if 0xDC00 <= cp <= 0xDFFF and self._pending_high_surrogate is not None:
                hi = self._pending_high_surrogate
                self._pending_high_surrogate = None
                combined = 0x10000 + ((hi - 0xD800) << 10) + (cp - 0xDC00)
                return chr(combined), False
            self._flush_pending_surrogate()
            if 0xDC00 <= cp <= 0xDFFF:
                return "", False
            return chr(cp), False

        if self._in_escape:
            self._in_escape = False
            if ch == "u":
                self._unicode_buf = ""
                return "", False
            self._flush_pending_surrogate()
            if ch in _JSON_SIMPLE_ESCAPES:
                return _JSON_SIMPLE_ESCAPES[ch], False
            return ch, False

        if ch == "\\":
            self._in_escape = True
            return "", False

        if ch == '"':
            self._flush_pending_surrogate()
            self.done = True
            return "", True

        self._flush_pending_surrogate()
        return ch, False


class IncrementalAnswerExtractor:
    """Streaming state machine that extracts unescaped `answer` text from ACP JSON chunks.

    Guarantees zero false-start audio:
    - In JSON mode, `answer` text is emitted ONLY AFTER metadata fields appearing before
      `answer` confirm `need_photo` is False, `end_conversation` is False, and
      `control_action` is empty (plus optional transcript suppression check).
    - If `need_photo=true`, `end_conversation=true`, non-empty `control_action`, or
      `answer` appears before `need_photo` is verified, streaming stays silent so the
      final parsed JSON handles the turn cleanly.
    - Gracefully falls back to plain-text passthrough if the stream is non-JSON and does
      not start with `[NEED_PHOTO]`.
    """

    _ST_INIT = "init"
    _ST_FENCE_HEADER = "fence_header"
    _ST_MAYBE_NEED_PHOTO = "maybe_need_photo"
    _ST_PLAIN = "plain"
    _ST_JSON_KEY_OR_END = "json_key_or_end"
    _ST_JSON_READ_KEY = "json_read_key"
    _ST_JSON_EXPECT_COLON = "json_expect_colon"
    _ST_JSON_EXPECT_VALUE = "json_expect_value"
    _ST_JSON_SKIP_VALUE = "json_skip_value"
    _ST_JSON_STREAM_ANSWER = "json_stream_answer"
    _ST_SUPPRESSED = "suppressed"
    _ST_DONE = "done"

    def __init__(
        self,
        *,
        expect_json: bool = True,
        suppress_need_photo_marker: bool = True,
        suppress_transcript_fn: Callable[[str], bool] | None = None,
    ) -> None:
        self._expect_json = expect_json
        self._suppress_need_photo_marker = suppress_need_photo_marker
        self._suppress_transcript_fn = suppress_transcript_fn

        self._state: str = self._ST_INIT
        self._init_buf: str = ""
        self._raw_parts: list[str] = []
        self._emitted_any: bool = False
        self._suppressed: bool = False

        # JSON object scanning state
        self._fields: dict[str, Any] = {}
        self._current_key: str = ""
        self._key_decoder: _JsonStringDecoder | None = None
        self._key_parts: list[str] = []
        self._answer_decoder: _JsonStringDecoder | None = None

        # Non-answer JSON value collector (supports strings, primitives, nested objects/arrays)
        self._val_buf: list[str] = []
        self._val_depth: int = 0
        self._val_in_string: bool = False
        self._val_escape: bool = False

    @property
    def has_emitted(self) -> bool:
        return self._emitted_any

    @property
    def suppressed(self) -> bool:
        return self._suppressed

    @property
    def raw_text(self) -> str:
        return "".join(self._raw_parts)

    def _can_stream_answer(self) -> bool:
        if "need_photo" not in self._fields:
            return False
        if bool(self._fields.get("need_photo")):
            return False
        if bool(self._fields.get("end_conversation")):
            return False
        ctrl = self._fields.get("control_action")
        if isinstance(ctrl, str) and ctrl.strip():
            return False
        if self._suppress_transcript_fn is not None:
            transcript = self._fields.get("transcript")
            if isinstance(transcript, str) and transcript.strip():
                if self._suppress_transcript_fn(transcript):
                    return False
        return True

    def _record_non_answer_field(self) -> None:
        raw_val = "".join(self._val_buf).strip()
        self._val_buf.clear()
        self._val_depth = 0
        self._val_in_string = False
        self._val_escape = False
        if not raw_val:
            return
        try:
            parsed_val = json.loads(raw_val)
        except json.JSONDecodeError:
            parsed_val = raw_val
        self._fields[self._current_key] = parsed_val

        # Early suppression as soon as a blocking metadata flag is known
        if self._current_key == "need_photo" and bool(parsed_val):
            self._suppressed = True
            self._state = self._ST_SUPPRESSED
        elif self._current_key == "end_conversation" and bool(parsed_val):
            self._suppressed = True
            self._state = self._ST_SUPPRESSED
        elif self._current_key == "control_action" and isinstance(parsed_val, str) and parsed_val.strip():
            self._suppressed = True
            self._state = self._ST_SUPPRESSED
        elif (
            self._current_key == "transcript"
            and self._suppress_transcript_fn is not None
            and isinstance(parsed_val, str)
            and parsed_val.strip()
            and self._suppress_transcript_fn(parsed_val)
        ):
            self._suppressed = True
            self._state = self._ST_SUPPRESSED

    def feed(self, chunk: str) -> str:
        """Feed one incremental raw text chunk; return unlocked answer text delta."""
        if not chunk:
            return ""
        self._raw_parts.append(chunk)
        if self._state in (self._ST_SUPPRESSED, self._ST_DONE):
            return ""
        if self._state == self._ST_PLAIN:
            self._emitted_any = True
            return chunk

        out: list[str] = []
        i = 0
        n = len(chunk)
        while i < n:
            ch = chunk[i]
            i += 1

            if self._state in (self._ST_SUPPRESSED, self._ST_DONE):
                break

            if self._state == self._ST_PLAIN:
                rest = ch + chunk[i:]
                if rest:
                    out.append(rest)
                    self._emitted_any = True
                break

            if self._state == self._ST_INIT:
                if not self._init_buf and ch.isspace():
                    continue
                self._init_buf += ch
                if self._expect_json:
                    if self._init_buf == "{":
                        self._init_buf = ""
                        self._state = self._ST_JSON_KEY_OR_END
                        continue
                    if "```".startswith(self._init_buf):
                        if self._init_buf == "```":
                            self._init_buf = ""
                            self._state = self._ST_FENCE_HEADER
                        continue
                if self._suppress_need_photo_marker and _NEED_PHOTO_PREFIX.startswith(self._init_buf.lower()):
                    if len(self._init_buf) >= len(_NEED_PHOTO_PREFIX):
                        self._init_buf = ""
                        self._suppressed = True
                        self._state = self._ST_SUPPRESSED
                        break
                    self._state = self._ST_MAYBE_NEED_PHOTO
                    continue

                # Confirmed plain text
                emitted = self._init_buf
                self._init_buf = ""
                self._state = self._ST_PLAIN
                if emitted:
                    out.append(emitted)
                    self._emitted_any = True
                continue

            if self._state == self._ST_FENCE_HEADER:
                if ch == "\n":
                    self._init_buf = ""
                    self._state = self._ST_INIT
                elif len(self._init_buf) > 24:
                    # Unexpected non-newline after ```, treat as plain text
                    emitted = "```" + self._init_buf + ch
                    self._init_buf = ""
                    self._state = self._ST_PLAIN
                    out.append(emitted)
                    self._emitted_any = True
                else:
                    self._init_buf += ch
                continue

            if self._state == self._ST_MAYBE_NEED_PHOTO:
                self._init_buf += ch
                lower = self._init_buf.lower()
                if lower == _NEED_PHOTO_PREFIX:
                    self._init_buf = ""
                    self._suppressed = True
                    self._state = self._ST_SUPPRESSED
                    break
                if _NEED_PHOTO_PREFIX.startswith(lower):
                    continue
                # Diverged from [NEED_PHOTO] -> flush buffered prefix as plain text
                emitted = self._init_buf
                self._init_buf = ""
                self._state = self._ST_PLAIN
                out.append(emitted)
                self._emitted_any = True
                continue

            if self._state == self._ST_JSON_KEY_OR_END:
                if ch.isspace() or ch == ",":
                    continue
                if ch == '"':
                    self._key_decoder = _JsonStringDecoder()
                    self._key_parts.clear()
                    self._state = self._ST_JSON_READ_KEY
                    continue
                if ch == "}":
                    self._state = self._ST_DONE
                    break
                # Malformed JSON inside object -> suppress rather than leak JSON syntax
                self._suppressed = True
                self._state = self._ST_SUPPRESSED
                break

            if self._state == self._ST_JSON_READ_KEY:
                assert self._key_decoder is not None
                decoded, ended = self._key_decoder.feed_char(ch)
                if decoded:
                    self._key_parts.append(decoded)
                if ended:
                    self._current_key = "".join(self._key_parts)
                    self._key_decoder = None
                    self._state = self._ST_JSON_EXPECT_COLON
                continue

            if self._state == self._ST_JSON_EXPECT_COLON:
                if ch.isspace():
                    continue
                if ch == ":":
                    self._state = self._ST_JSON_EXPECT_VALUE
                    continue
                self._suppressed = True
                self._state = self._ST_SUPPRESSED
                break

            if self._state == self._ST_JSON_EXPECT_VALUE:
                if ch.isspace():
                    continue
                if self._current_key == "answer":
                    if ch == '"' and self._can_stream_answer():
                        self._answer_decoder = _JsonStringDecoder()
                        self._state = self._ST_JSON_STREAM_ANSWER
                        continue
                    self._suppressed = True
                    self._state = self._ST_SUPPRESSED
                    break

                # Begin capturing a non-answer JSON value
                self._val_buf = [ch]
                self._val_depth = 0
                self._val_in_string = False
                self._val_escape = False
                if ch == '"':
                    self._val_in_string = True
                elif ch in ("{", "["):
                    self._val_depth = 1
                self._state = self._ST_JSON_SKIP_VALUE
                continue

            if self._state == self._ST_JSON_SKIP_VALUE:
                if self._val_in_string:
                    self._val_buf.append(ch)
                    if self._val_escape:
                        self._val_escape = False
                    elif ch == "\\":
                        self._val_escape = True
                    elif ch == '"':
                        self._val_in_string = False
                        if self._val_depth == 0:
                            self._record_non_answer_field()
                            if self._state != self._ST_SUPPRESSED:
                                self._state = self._ST_JSON_KEY_OR_END
                    continue

                if self._val_depth > 0:
                    self._val_buf.append(ch)
                    if ch == '"':
                        self._val_in_string = True
                    elif ch in ("{", "["):
                        self._val_depth += 1
                    elif ch in ("}", "]"):
                        self._val_depth -= 1
                        if self._val_depth == 0:
                            self._record_non_answer_field()
                            if self._state != self._ST_SUPPRESSED:
                                self._state = self._ST_JSON_KEY_OR_END
                    continue

                # Primitive value (true, false, null, number) ends at ',' or '}' or whitespace
                if ch in (",", "}") or ch.isspace():
                    self._record_non_answer_field()
                    if self._state == self._ST_SUPPRESSED:
                        break
                    if ch == "}":
                        self._state = self._ST_DONE
                        break
                    self._state = self._ST_JSON_KEY_OR_END
                    continue

                self._val_buf.append(ch)
                continue

            if self._state == self._ST_JSON_STREAM_ANSWER:
                assert self._answer_decoder is not None
                decoded, ended = self._answer_decoder.feed_char(ch)
                if decoded:
                    out.append(decoded)
                    self._emitted_any = True
                if ended:
                    self._answer_decoder = None
                    self._state = self._ST_DONE
                    break
                continue

        return "".join(out)

    def flush(self) -> str:
        """Flush any buffered plain-text prefix once the upstream stream finishes."""
        if self._state in (self._ST_INIT, self._ST_MAYBE_NEED_PHOTO) and self._init_buf:
            pending = self._init_buf
            self._init_buf = ""
            if self._suppress_need_photo_marker and pending.lower().startswith(_NEED_PHOTO_PREFIX):
                self._suppressed = True
                self._state = self._ST_SUPPRESSED
                return ""
            if self._expect_json and pending.startswith(("{", "```")):
                self._state = self._ST_DONE
                return ""
            self._state = self._ST_DONE
            self._emitted_any = True
            return pending
        return ""


class SentenceBuffer:
    """Chinese/English spoken-text sentence splitter for low-latency pipelined TTS.

    - Strong boundaries: `。！？!?；;\\n` plus ASCII `.` when not part of a decimal
      (e.g. `3.14`), ellipsis (`...`), or identifier/domain. Requires >= `min_visible_chars`
      visible characters (default 2).
    - With `enable_soft_split=True`, an unbroken buffer longer than `soft_split_threshold`
      (default 35 chars) can split at a comma/pause (`，,、：:`) after `soft_min_chars`
      (default 16 chars).
    """

    def __init__(
        self,
        *,
        min_visible_chars: int = 2,
        enable_soft_split: bool = False,
        soft_split_threshold: int = 35,
        soft_min_chars: int = 16,
    ) -> None:
        self._min_visible_chars = max(1, min_visible_chars)
        self._enable_soft_split = enable_soft_split
        self._soft_split_threshold = max(10, soft_split_threshold)
        self._soft_min_chars = max(4, soft_min_chars)
        self._buf: str = ""

    def _is_decimal_or_non_sentence_dot(self, text: str, idx: int) -> bool:
        prev_ch = text[idx - 1] if idx > 0 else ""
        next_ch = text[idx + 1] if idx + 1 < len(text) else ""

        # Ellipsis or repeated dots
        if prev_ch == "." or next_ch == ".":
            return True

        # Decimal point (e.g. 3.14) or pending digit at chunk boundary ("3." waiting for "14")
        if prev_ch.isdigit():
            if not next_ch or next_ch.isdigit():
                return True

        # Domain/version/abbreviation followed immediately by letter or digit (e.g. example.com, v2.0)
        if next_ch and (next_ch.isascii() and (next_ch.isalnum() or next_ch in ("_", "-"))):
            return True

        return False

    def _find_strong_split(self, text: str) -> int | None:
        n = len(text)
        i = 0
        while i < n:
            ch = text[i]
            is_boundary = False
            if ch in _STRONG_PUNCT:
                is_boundary = True
            elif ch == "." and not self._is_decimal_or_non_sentence_dot(text, i):
                is_boundary = True

            if is_boundary:
                end = i + 1
                while end < n and text[end] in _STRONG_PUNCT:
                    end += 1
                while end < n and text[end] in _CLOSING_TRAILING:
                    end += 1
                candidate = text[:end]
                if _visible_char_count(candidate) >= self._min_visible_chars:
                    return end
                i = end
                continue
            i += 1
        return None

    def _find_soft_split(self, text: str) -> int | None:
        stripped = text.lstrip()
        lead_ws = len(text) - len(stripped)
        if len(stripped) <= self._soft_split_threshold:
            return None

        n = len(text)
        for i in range(lead_ws, n):
            ch = text[i]
            if ch not in _SOFT_PUNCT:
                continue
            # Ignore numeric thousands separators like 1,000
            if ch == "," and i > 0 and i + 1 < n and text[i - 1].isdigit() and text[i + 1].isdigit():
                continue
            prefix = text[lead_ws : i + 1].strip()
            if len(prefix) >= self._soft_min_chars and _visible_char_count(prefix) >= self._min_visible_chars:
                return i + 1
        return None

    def _clean_sentence(self, raw: str) -> str:
        cleaned = clean_text_for_voice(raw)
        if _visible_char_count(cleaned) == 0:
            return ""
        return cleaned

    def push(self, delta: str) -> list[str]:
        """Append incremental answer text and return 0 or more complete sentences."""
        if not delta:
            return []
        self._buf += delta
        emitted: list[str] = []

        while self._buf:
            split_idx = self._find_strong_split(self._buf)
            if split_idx is None and self._enable_soft_split:
                split_idx = self._find_soft_split(self._buf)
            if split_idx is None:
                break

            piece = self._buf[:split_idx]
            self._buf = self._buf[split_idx:].lstrip(" \t")
            cleaned = self._clean_sentence(piece)
            if cleaned:
                emitted.append(cleaned)

        return emitted

    def flush(self) -> list[str]:
        """Emit any remaining buffered text at stream completion."""
        if not self._buf:
            return []
        piece = self._buf
        self._buf = ""
        cleaned = self._clean_sentence(piece)
        return [cleaned] if cleaned else []


class OrderedStreamingTTS:
    """Concurrent sentence-level TTS scheduler that yields audio strictly in sequence order."""

    def __init__(self, tts_provider: TTSProvider, *, max_concurrency: int = 2) -> None:
        self._tts = tts_provider
        self._sem = asyncio.Semaphore(max(1, max_concurrency))
        self._queue: asyncio.Queue[tuple[int, str, asyncio.Task[TTSResult]] | None] = asyncio.Queue()
        self._tasks: list[asyncio.Task[TTSResult]] = []
        self._next_seq: int = 0
        self._closed: bool = False
        self._cancelled: bool = False

    @property
    def submitted_count(self) -> int:
        return self._next_seq

    def submit(self, text: str) -> int | None:
        cleaned = (text or "").strip()
        if not cleaned or self._closed or self._cancelled:
            return None
        seq = self._next_seq
        self._next_seq += 1

        async def _synthesize_one(sentence: str) -> TTSResult:
            async with self._sem:
                return await self._tts.synthesize(sentence)

        task = asyncio.create_task(_synthesize_one(cleaned))
        self._tasks.append(task)
        self._queue.put_nowait((seq, cleaned, task))
        return seq

    def finish(self) -> None:
        if not self._closed:
            self._closed = True
            self._queue.put_nowait(None)

    async def cancel(self) -> None:
        self._cancelled = True
        self.finish()
        for task in self._tasks:
            if not task.done():
                task.cancel()
        for task in self._tasks:
            with suppress(asyncio.CancelledError, Exception):
                await task
        self._tasks.clear()

    async def __aiter__(self) -> AsyncIterator[tuple[int, str, TTSResult]]:
        try:
            while True:
                item = await self._queue.get()
                if item is None:
                    break
                seq, text, task = item
                result = await task
                yield seq, text, result
        except BaseException:
            await self.cancel()
            raise
