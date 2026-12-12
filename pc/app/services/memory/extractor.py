from __future__ import annotations

import asyncio
import json
import logging
import re
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from typing import Any, Literal

from app.services.memory.store import MemoryBackend, MemoryItem, MemoryKind
from app.services.vision_router import detect_visual_intent

logger = logging.getLogger(__name__)

LlmJsonFn = Callable[[str], Awaitable[dict[str, Any] | str | None]]

_REMEMBER_ZH_RE = re.compile(
    r"^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|还有|嗯|哦|那个|请|麻烦|你)[，,、\s]*)*"
    r"(?:帮我|给我|替我)?(?:记住|记一下|记下来|牢记|记着|帮我记)"
    r"(?:一下|哦|哈|啊)?[，,：:\s]*(.+)$"
)
_REMEMBER_EN_RE = re.compile(
    r"^(?:please\s+)?remember\s+(?:that\s+)?(.+)$",
    re.IGNORECASE,
)

_FORGET_WANGDIAO_ZH_RE = re.compile(
    r"^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|请|麻烦|你)[，,、\s]*)*"
    r"(?:帮我|给我|替我)?忘掉"
    r"(?:一下)?(?:关于)?[，,：:\s]*(.+?)"
    r"(?:的记忆|这条记忆|那条记忆|那些记忆|相关记忆|的记录|吧|啊|哦)?$"
)
_FORGET_WANGJI_CMD_ZH_RE = re.compile(
    r"^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|请|麻烦|你)[，,、\s]*)*"
    r"(?:(?:帮我|给我|替我|请|麻烦)\s*忘记(?:一下)?(?:关于)?|"
    r"忘记(?:一下)?关于)"
    r"[，,：:\s]*(.+?)"
    r"(?:的记忆|这条记忆|那条记忆|那些记忆|相关记忆|的记录|吧|啊|哦)?$"
)
_FORGET_WANGJI_MEM_ZH_RE = re.compile(
    r"^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|请|麻烦|你)[，,、\s]*)*"
    r"忘记(?:一下)?(?:关于)?[，,：:\s]*(.+?)"
    r"(?:的记忆|这条记忆|那条记忆|那些记忆|相关记忆|的记录)(?:吧|啊|哦)?$"
)
_DELETE_MEM_ZH_RE = re.compile(
    r"^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|请|麻烦|你)[，,、\s]*)*"
    r"(?:帮我|给我|替我)?(?:删掉|删除|清除)"
    r"(?:一下)?(?:关于)?[，,：:\s]*(.+?)"
    r"(?:的记忆|这条记忆|那条记忆|那些记忆|相关记忆)(?:吧|啊|哦)?$"
)
_FORGET_EN_RE = re.compile(
    r"^(?:please\s+)?forget\s+(?:about\s+|that\s+)?(.+)$",
    re.IGNORECASE,
)

_RECALL_QUESTION_HINTS = ("放哪", "在哪", "在哪里", "哪儿", "哪里")
_CASUAL_FORGET_TARGETS: frozenset[str] = frozenset(
    {"it", "that", "this", "all", "everything", "nevermind", "never mind", "这个", "那个", "它"}
)

_PREFERENCE_HINTS = ("喜欢", "爱喝", "爱吃", "偏好", "讨厌", "不喜欢", "不吃", "过敏", "习惯", "最爱", "prefer", "like", "hate", "allergic")
_QUESTION_ENDINGS = ("吗", "呢", "么")

_EXTRACTION_PROMPT_TEMPLATE = (
    "你是长期记忆提炼器。请分析下面这一轮用户与语音助手的对话，只提取值得长期保留的稳定事实（fact）、"
    "用户偏好（preference）或值得记住的重要经历/约定（episode）。\n"
    "不要提取一次性寒暄、普通问答、天气查询或临时闲聊；如果没有值得长期记住的信息，返回空数组。\n"
    "严格只输出合法 JSON，格式如下：\n"
    '{{\n'
    '  "memories": [\n'
    '    {{"kind": "fact|preference|episode", "content": "简洁完整的中文陈述", "tags": ["关键词"], "importance": 0.7}}\n'
    '  ],\n'
    '  "profile_facts": ["仅放极稳定、高置信度的用户长期画像（如称呼、固定偏好、职业方向、禁忌），没有就留空数组"]\n'
    '}}\n\n'
    "用户说：{user_text}\n"
    "助手答：{answer}\n"
)


@dataclass(frozen=True)
class ExplicitMemoryCommandResult:
    action: Literal["remember", "forget"]
    query_or_content: str
    spoken_reply: str
    affected_ids: list[str] = field(default_factory=list)
    affected_count: int = 0


def _infer_kind(content: str) -> MemoryKind:
    lowered = content.lower()
    if any(hint in lowered for hint in _PREFERENCE_HINTS):
        return "preference"
    return "fact"


def _clean_captured_phrase(text: str) -> str:
    cleaned = (text or "").strip().strip("。！!，,；;：:\"'“”‘’ ")
    return cleaned


def _parse_json_payload(raw: dict[str, Any] | str | None) -> dict[str, Any] | None:
    if raw is None:
        return None
    if isinstance(raw, dict):
        return raw
    text = str(raw).strip()
    if not text:
        return None
    if text.startswith("```"):
        lines = text.splitlines()
        if lines and lines[0].strip().startswith("```"):
            lines = lines[1:]
        if lines and lines[-1].strip() == "```":
            lines = lines[:-1]
        text = "\n".join(lines).strip()
    try:
        parsed = json.loads(text)
        return parsed if isinstance(parsed, dict) else None
    except json.JSONDecodeError:
        start = text.find("{")
        end = text.rfind("}")
        if start != -1 and end > start:
            try:
                parsed = json.loads(text[start : end + 1])
                return parsed if isinstance(parsed, dict) else None
            except json.JSONDecodeError:
                return None
    return None


class AsyncMemoryExtractor:
    """Handles both zero-latency explicit memory commands and post-reply background extraction."""

    def __init__(
        self,
        store: MemoryBackend,
        llm_json_fn: LlmJsonFn | None = None,
        *,
        enabled: bool = True,
        auto_extract: bool = True,
        min_user_chars: int = 4,
    ) -> None:
        self.store = store
        self.llm_json_fn = llm_json_fn
        self.enabled = bool(enabled)
        self.auto_extract = bool(auto_extract)
        self.min_user_chars = max(1, int(min_user_chars))
        self._tasks: set[asyncio.Task[Any]] = set()

    def set_llm_json_fn(self, llm_json_fn: LlmJsonFn | None) -> None:
        self.llm_json_fn = llm_json_fn

    def try_handle_explicit_command(
        self,
        transcript: str | None,
        *,
        session_id: str = "",
        skip_if_visual: bool = True,
    ) -> ExplicitMemoryCommandResult | None:
        """Synchronous fast path for explicit remember/forget voice commands.

        Returns an `ExplicitMemoryCommandResult` whose `spoken_reply` the gateway can speak
        directly without an LLM round-trip, or `None` if the utterance is not an explicit command.
        """
        if not self.enabled:
            return None
        raw = (transcript or "").strip()
        if not raw or "?" in raw or "？" in raw:
            return None

        # Never hijack visual-memory photo requests like "帮我记住我把钥匙放这了".
        if skip_if_visual:
            vis = detect_visual_intent(raw)
            if vis.intent == "visual_memory":
                return None

        stripped_no_punct = raw.rstrip("。！!~～ ")
        if stripped_no_punct.endswith(_QUESTION_ENDINGS):
            return None
        if any(hint in raw for hint in _RECALL_QUESTION_HINTS):
            return None

        # 1. Explicit forget ("忘掉..." / framed "帮我忘记..." / "忘记关于..." / "删掉...的记忆")
        for pattern in (
            _FORGET_WANGDIAO_ZH_RE,
            _FORGET_WANGJI_CMD_ZH_RE,
            _FORGET_WANGJI_MEM_ZH_RE,
            _DELETE_MEM_ZH_RE,
            _FORGET_EN_RE,
        ):
            m = pattern.match(raw)
            if m:
                target = _clean_captured_phrase(m.group(1))
                if len(target) < 2 or target.lower() in _CASUAL_FORGET_TARGETS:
                    return None
                archived = self.store.forget_by_query(target, limit=5)
                if archived:
                    return ExplicitMemoryCommandResult(
                        action="forget",
                        query_or_content=target,
                        spoken_reply=f"好的，已经帮你忘掉关于{target}的{len(archived)}条记忆了。",
                        affected_ids=[item.id for item in archived],
                        affected_count=len(archived),
                    )
                return ExplicitMemoryCommandResult(
                    action="forget",
                    query_or_content=target,
                    spoken_reply=f"我记忆里本来就没有找到关于{target}的内容。",
                    affected_ids=[],
                    affected_count=0,
                )

        # 2. Explicit remember ("记住..." / "帮我记一下...")
        for pattern in (_REMEMBER_ZH_RE, _REMEMBER_EN_RE):
            m = pattern.match(raw)
            if m:
                content = _clean_captured_phrase(m.group(1))
                if len(content) < 2:
                    return None
                kind = _infer_kind(content)
                item = self.store.add_memory(
                    content,
                    kind=kind,
                    tags=["显式记忆"],
                    source_session=session_id,
                    importance=0.85,
                    dedupe=True,
                )
                return ExplicitMemoryCommandResult(
                    action="remember",
                    query_or_content=content,
                    spoken_reply=f"好，我记住了：{content}。",
                    affected_ids=[item.id],
                    affected_count=1,
                )

        return None

    def schedule_extraction(
        self,
        session_id: str,
        user_text: str,
        answer: str,
        *,
        llm_json_fn: LlmJsonFn | None = None,
    ) -> asyncio.Task[list[MemoryItem]] | None:
        """Launch post-reply memory extraction in a background asyncio task (non-blocking)."""
        if not self.enabled or not self.auto_extract:
            return None
        fn = llm_json_fn or self.llm_json_fn
        if fn is None:
            return None
        if len((user_text or "").strip()) < self.min_user_chars:
            return None

        task = asyncio.create_task(
            self.extract_and_store(session_id, user_text, answer, llm_json_fn=fn)
        )
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)
        return task

    async def extract_and_store(
        self,
        session_id: str,
        user_text: str,
        answer: str,
        *,
        llm_json_fn: LlmJsonFn | None = None,
    ) -> list[MemoryItem]:
        """Run structured memory extraction, dedupe, and persist; logs and swallows all failures."""
        if not self.enabled or not self.auto_extract:
            return []
        fn = llm_json_fn or self.llm_json_fn
        if fn is None:
            return []

        prompt = _EXTRACTION_PROMPT_TEMPLATE.format(
            user_text=(user_text or "").strip()[:1200],
            answer=(answer or "").strip()[:1200],
        )

        try:
            raw_result = await fn(prompt)
            payload = _parse_json_payload(raw_result)
            if not payload:
                return []

            stored_items: list[MemoryItem] = []
            seen_batch: set[str] = set()

            raw_memories = payload.get("memories") or []
            if isinstance(raw_memories, list):
                for entry in raw_memories[:8]:
                    if not isinstance(entry, dict):
                        continue
                    content = re.sub(r"\s+", " ", str(entry.get("content") or "").strip())
                    if len(content) < 2 or len(content) > 500:
                        continue

                    batch_key = re.sub(r"[\s，。！？,.!?]+", "", content).lower()
                    if batch_key in seen_batch:
                        continue
                    seen_batch.add(batch_key)

                    raw_kind = str(entry.get("kind") or "fact").strip().lower()
                    kind: MemoryKind = (
                        raw_kind if raw_kind in ("fact", "preference", "episode") else "fact"
                    )  # type: ignore[assignment]
                    raw_tags = entry.get("tags") or []
                    tags = (
                        [str(t).strip() for t in raw_tags if str(t).strip()][:8]
                        if isinstance(raw_tags, list)
                        else []
                    )
                    try:
                        importance = min(1.0, max(0.0, float(entry.get("importance", 0.6))))
                    except (TypeError, ValueError):
                        importance = 0.6

                    existing = (
                        self.store.find_similar_memory(content, kind=None)
                        if hasattr(self.store, "find_similar_memory")
                        else None
                    )
                    if existing is not None:
                        continue

                    item = self.store.add_memory(
                        content,
                        kind=kind,
                        tags=tags,
                        source_session=session_id,
                        importance=importance,
                        dedupe=True,
                    )
                    stored_items.append(item)

                    if entry.get("profile_worthy") is True:
                        self.store.append_auto_profile_fact(content)

            raw_profile_facts = payload.get("profile_facts") or []
            if isinstance(raw_profile_facts, list):
                for fact in raw_profile_facts[:5]:
                    fact_str = str(fact or "").strip()
                    if len(fact_str) >= 2:
                        self.store.append_auto_profile_fact(fact_str)

            return stored_items
        except Exception as exc:
            logger.warning("Background memory extraction failed for session %s: %s", session_id, exc)
            return []

    async def drain(self) -> None:
        """Wait for all currently scheduled background extraction tasks to complete."""
        if not self._tasks:
            return
        pending = list(self._tasks)
        await asyncio.gather(*pending, return_exceptions=True)
