from __future__ import annotations

import re
from collections.abc import Sequence
from datetime import datetime
from typing import Any

from app.services.memory.store import MemoryBackend, MemoryItem
from app.services.persona import PersonaProfile, build_mood_hint

GLASSES_SPOKEN_RULES = (
    "【眼镜语音播报规范】\n"
    "1. 回复将直接转为蓝牙眼镜语音朗读，请使用纯口语自然短句；严禁 Markdown、代码块、星号、项目符号列表、表情符号以及括号动作描写。\n"
    "2. 未收到真实工具成功回执前，绝不声称已记录记忆、已设置提醒、已操作电脑文件或已启动后台任务。"
)

_WEEKDAY_ZH = ("周一", "周二", "周三", "周四", "周五", "周六", "周日")
_KIND_LABELS = {
    "fact": "事实",
    "preference": "偏好",
    "episode": "经历",
    "visual": "视觉记忆",
}
_EMPTY_BULLET_RE = re.compile(r"^[-*•]\s*[^：:]{1,24}[：:]\s*$")


def _truncate_text(text: str, max_chars: int) -> str:
    if max_chars <= 0:
        return ""
    if len(text) <= max_chars:
        return text
    if max_chars == 1:
        return "…"
    return text[: max_chars - 1].rstrip() + "…"


def _compact_markdown_digest(raw: str) -> str:
    """Strip blank template bullets and empty headings so unused defaults consume zero budget."""
    kept: list[str] = []
    for line in (raw or "").splitlines():
        s = line.strip()
        if not s:
            continue
        if _EMPTY_BULLET_RE.match(s):
            continue
        kept.append(s)

    # Drop headings that have no content lines underneath them.
    pruned: list[str] = []
    for idx, line in enumerate(kept):
        if line.startswith("#"):
            has_body = False
            for nxt in kept[idx + 1 :]:
                if nxt.startswith("#"):
                    break
                has_body = True
                break
            if not has_body:
                continue
        pruned.append(line)
    return "\n".join(pruned)


def _format_timestamp_display(ts: str) -> str:
    text = (ts or "").strip()
    if not text:
        return ""
    try:
        dt = datetime.fromisoformat(text.replace("Z", "+00:00"))
        return dt.strftime("%Y-%m-%d %H:%M")
    except ValueError:
        return text[:16]


def _format_memory_line(item: MemoryItem) -> str:
    if item.kind == "visual":
        cap_display = _format_timestamp_display(item.captured_at or item.created_at)
        loc_suffix = (
            f"（位置：{item.location_hint}）"
            if item.location_hint and item.location_hint not in item.content
            else ""
        )
        time_part = f" | 拍摄时间：{cap_display}" if cap_display else ""
        return f"- [视觉记忆{time_part}] {item.content}{loc_suffix}"

    label = _KIND_LABELS.get(item.kind, item.kind)
    date_part = _format_timestamp_display(item.updated_at or item.created_at)
    meta = f"{label} | {date_part}" if date_part else label
    return f"- [{meta}] {item.content}"


class AssistantPromptBuilder:
    """Deterministic, budgeted hot-path system prompt builder (zero extra LLM calls)."""

    def __init__(
        self,
        memory_store: MemoryBackend | None = None,
        *,
        memory_enabled: bool = True,
        recall_top_k: int = 6,
        default_char_budget: int = 4000,
    ) -> None:
        self.memory_store = memory_store
        self.memory_enabled = bool(memory_enabled)
        self.recall_top_k = max(1, int(recall_top_k))
        self.default_char_budget = max(200, int(default_char_budget))

    def build(
        self,
        persona: PersonaProfile,
        transcript: str,
        session_id: str = "",
        *,
        now: datetime | None = None,
        last_interaction_at: datetime | str | float | int | None = None,
        recent_turns: int | Sequence[Any] = 0,
        extra_sections: list[str] | None = None,
        char_budget: int | None = None,
        memory_enabled: bool | None = None,
        recall_top_k: int | None = None,
    ) -> str:
        """Assemble persona, spoken rules, time/mood, profile digest, recalled memories, and extras."""
        _ = session_id  # Reserved for future per-session scoping without breaking callers.
        budget = self.default_char_budget if char_budget is None else max(64, int(char_budget))
        use_memory = self.memory_enabled if memory_enabled is None else bool(memory_enabled)
        top_k = self.recall_top_k if recall_top_k is None else max(0, int(recall_top_k))

        now_dt = now or datetime.now().astimezone()
        weekday = _WEEKDAY_ZH[now_dt.weekday()]

        # 1. Core persona + spoken rules
        core_parts: list[str] = []
        if persona.system_prompt:
            core_parts.append(persona.system_prompt)
        if persona.speaking_style and persona.speaking_style not in persona.system_prompt:
            core_parts.append(f"【口语风格】\n{persona.speaking_style}")
        core_parts.append(GLASSES_SPOKEN_RULES)
        persona_section = "\n\n".join(core_parts)

        # 2. Local datetime + mood hint
        time_lines = [f"【当前时间与状态】\n当前本地时间：{now_dt.strftime('%Y-%m-%d %H:%M')}（{weekday}）"]
        if persona.mood_enabled:
            time_lines.append(
                build_mood_hint(
                    now=now_dt,
                    last_interaction_at=last_interaction_at,
                    recent_turns=recent_turns,
                )
            )
        time_section = "\n".join(time_lines)

        # 3. Profile & persona notes digest
        profile_section = ""
        if use_memory and self.memory_store is not None:
            profile_blocks: list[str] = []
            try:
                user_md = _compact_markdown_digest(self.memory_store.get_markdown_file("user_profile.md"))
                if user_md:
                    profile_blocks.append(user_md)
            except Exception:
                pass
            try:
                notes_md = _compact_markdown_digest(self.memory_store.get_markdown_file("persona_notes.md"))
                if notes_md:
                    profile_blocks.append(notes_md)
            except Exception:
                pass
            if profile_blocks:
                profile_section = "【用户画像与助手笔记】\n" + "\n\n".join(profile_blocks)

        # 4. FTS5 recall top-K
        recall_section = ""
        if use_memory and self.memory_store is not None and top_k > 0 and (transcript or "").strip():
            recalled = self.memory_store.recall(transcript, top_k=top_k, now=now_dt)
            if recalled:
                lines = [_format_memory_line(item) for item in recalled]
                recall_section = "【相关长期记忆】\n" + "\n".join(lines)

        # 5. Extra dynamic sections (todos, due reminders, finished background jobs, confirmations)
        clean_extras = [s.strip() for s in (extra_sections or []) if s and s.strip()]
        extra_section = "\n\n".join(clean_extras)

        # Assemble deterministically within `budget`
        # First reserve space for persona + time; if tight, trim persona gracefully.
        sep = "\n\n"
        base_core = f"{persona_section}{sep}{time_section}"
        if len(base_core) >= budget:
            # Always keep time_section if budget allows, trimming persona_section first.
            if len(time_section) + len(sep) + 32 <= budget:
                persona_budget = budget - len(time_section) - len(sep)
                return f"{_truncate_text(persona_section, persona_budget)}{sep}{time_section}"
            return _truncate_text(base_core, budget)

        remaining = budget - len(base_core)

        # Allocate remaining budget cleanly among optional sections in priority order:
        # extra_section (confirmations/reminders) -> recall_section -> profile_section,
        # while rendering in canonical order: core -> profile -> recall -> extra.
        allocated_extra = ""
        allocated_recall = ""
        allocated_profile = ""

        # Compute fair caps so one huge block cannot starve the others.
        optional_present = sum(bool(x) for x in (extra_section, recall_section, profile_section))
        if optional_present > 0 and remaining > len(sep) + 16:
            if extra_section:
                other_count = int(bool(recall_section)) + int(bool(profile_section))
                extra_cap = remaining - len(sep) if other_count == 0 else max(120, int(remaining * 0.40))
                extra_cap = min(extra_cap, remaining - len(sep))
                if extra_cap > 0:
                    allocated_extra = _truncate_text(extra_section, extra_cap)
                    remaining -= len(sep) + len(allocated_extra)

            if recall_section and remaining > len(sep) + 16:
                recall_cap = remaining - len(sep) if not profile_section else max(120, int(remaining * 0.60))
                recall_cap = min(recall_cap, remaining - len(sep))
                if recall_cap > 0:
                    allocated_recall = _truncate_text(recall_section, recall_cap)
                    remaining -= len(sep) + len(allocated_recall)

            if profile_section and remaining > len(sep) + 16:
                profile_cap = remaining - len(sep)
                if profile_cap > 0:
                    allocated_profile = _truncate_text(profile_section, profile_cap)
                    remaining -= len(sep) + len(allocated_profile)

        final_sections = [persona_section, time_section]
        if allocated_profile:
            final_sections.append(allocated_profile)
        if allocated_recall:
            final_sections.append(allocated_recall)
        if allocated_extra:
            final_sections.append(allocated_extra)

        assembled = sep.join(final_sections)
        return _truncate_text(assembled, budget) if len(assembled) > budget else assembled
