from __future__ import annotations

import logging
import re
import threading
from pathlib import Path
from typing import Any

from app.services.agent.tools_notes_todos import NotesTodosStore
from app.services.memory.store import (
    ALLOWED_MARKDOWN_FILES,
    AUTO_SECTION_HEADING,
    TieredMemoryStore,
    now_utc_ms,
    validate_visual_id,
)
from app.services.persona import (
    PersonaManager,
    extract_and_normalize_tts_override,
    is_azure_neural_voice,
)

logger = logging.getLogger(__name__)

_HEADING_AUTO_RE = re.compile(r"^##\s+自动沉淀\s*$", re.MULTILINE)
_NEXT_H2_RE = re.compile(r"^##\s+", re.MULTILINE)
_PUNCT_NORM_RE = re.compile(r"[\s，。！？,.!?；;：:]+")


def _normalize_md(text: str) -> str:
    return (text or "").replace("\r\n", "\n").replace("\r", "\n")


def _normalize_fact_key(line: str) -> str:
    cleaned = re.sub(r"\s+", " ", (line or "").strip()).lstrip("-*• ").strip()
    if not cleaned:
        return ""
    return _PUNCT_NORM_RE.sub("", cleaned).lower()


def _format_bullet_line(line: str) -> str:
    stripped = (line or "").strip()
    if not stripped:
        return ""
    cleaned = re.sub(r"\s+", " ", stripped.lstrip("-*• ").strip())
    if not cleaned:
        return ""
    return f"- {cleaned}"


def _split_markdown_auto_section(text: str) -> tuple[str, bool, list[str], str]:
    """Split markdown into (prefix_before_auto, has_auto_heading, auto_lines, suffix_after_auto)."""
    norm = _normalize_md(text)
    match = _HEADING_AUTO_RE.search(norm)
    if match is None:
        return norm, False, [], ""

    prefix = norm[: match.start()]
    after_heading = match.end()
    next_h2 = _NEXT_H2_RE.search(norm, pos=after_heading)
    if next_h2 is not None:
        section_body = norm[after_heading : next_h2.start()]
        suffix = norm[next_h2.start() :]
    else:
        section_body = norm[after_heading:]
        suffix = ""

    bullets: list[str] = []
    for raw_line in section_body.splitlines():
        formatted = _format_bullet_line(raw_line)
        if formatted:
            bullets.append(formatted)
    return prefix, True, bullets, suffix


def _reassemble_markdown(
    prefix: str,
    has_auto: bool,
    bullets: list[str],
    suffix: str,
) -> str:
    if not has_auto and not bullets:
        return prefix + suffix

    parts: list[str] = []
    trimmed_prefix = prefix.rstrip("\n")
    if trimmed_prefix:
        parts.append(trimmed_prefix)

    auto_block_lines = [AUTO_SECTION_HEADING, *bullets]
    parts.append("\n".join(auto_block_lines))

    trimmed_suffix = suffix.lstrip("\n").rstrip("\n")
    if trimmed_suffix:
        parts.append(trimmed_suffix)

    return "\n\n".join(parts) + "\n"


def merge_markdown_with_auto_section(
    local_content: str,
    local_ts: int,
    incoming_content: str,
    incoming_ts: int,
) -> tuple[str, int, bool]:
    """Merge local and remote Markdown files preserving newer main body + deduplicated union of `## 自动沉淀`.

    Returns:
        (merged_content, merged_updated_at_ms, changed_local)
    """
    norm_local = _normalize_md(local_content)
    norm_incoming = _normalize_md(incoming_content)

    loc_prefix, loc_has_auto, loc_bullets, loc_suffix = _split_markdown_auto_section(norm_local)
    inc_prefix, inc_has_auto, inc_bullets, inc_suffix = _split_markdown_auto_section(norm_incoming)

    incoming_wins_body = int(incoming_ts) > int(local_ts)
    if incoming_wins_body:
        win_prefix, win_suffix = inc_prefix, inc_suffix
        primary_bullets, secondary_bullets = inc_bullets, loc_bullets
    else:
        win_prefix, win_suffix = loc_prefix, loc_suffix
        primary_bullets, secondary_bullets = loc_bullets, inc_bullets

    seen_keys: set[str] = set()
    merged_bullets: list[str] = []
    for bullet in (*primary_bullets, *secondary_bullets):
        key = _normalize_fact_key(bullet)
        if not key or key in seen_keys:
            continue
        seen_keys.add(key)
        merged_bullets.append(bullet)

    has_auto = loc_has_auto or inc_has_auto or bool(merged_bullets)

    # Preserve exact text of winning side if secondary contributed no new auto bullets
    secondary_added = len(merged_bullets) > len(
        {
            _normalize_fact_key(b)
            for b in primary_bullets
            if _normalize_fact_key(b)
        }
    )

    if not secondary_added:
        merged = norm_incoming if incoming_wins_body else norm_local
    else:
        merged = _reassemble_markdown(win_prefix, has_auto, merged_bullets, win_suffix)

    if merged == norm_local:
        return norm_local, int(local_ts), False

    if merged == norm_incoming:
        new_ts = max(int(incoming_ts), int(local_ts))
        if new_ts <= 0:
            new_ts = now_utc_ms()
        return merged, new_ts, True

    # Two-way merge created a combined version strictly newer than both inputs
    new_ts = max(int(local_ts), int(incoming_ts)) + 1
    return merged, new_ts, True


def normalize_sync_persona_record(record: dict[str, Any]) -> dict[str, Any]:
    """Normalize incoming synced persona TTS fields for Android v2 <-> PC consistency.

    Preserves `tts_provider = "mimo"` seamlessly and normalizes legacy
    `tts_provider == "azure"` to `""` while clearing Azure-only `*Neural` voices.
    """
    out = dict(record)
    raw_override = out.get("tts_override")
    ov_provider = (
        str(raw_override.get("provider") or raw_override.get("tts_provider") or "").strip().lower()
        if isinstance(raw_override, dict)
        else ""
    )
    flat_provider = str(out.get("tts_provider") or "").strip().lower()
    was_azure = (ov_provider == "azure") or (not ov_provider and flat_provider == "azure")

    normalized_override = extract_and_normalize_tts_override(out, strict=False)
    out["tts_override"] = normalized_override

    if was_azure:
        out["tts_provider"] = ""
        for voice_key in ("tts_voice_id", "tts_voice"):
            if voice_key in out and is_azure_neural_voice(out[voice_key]):
                out[voice_key] = ""
    elif flat_provider:
        out["tts_provider"] = flat_provider

    return out


class SyncCoordinator:
    """Bidirectional incremental LWW + tombstone sync coordinator across PC memory, personas, and notes/todos."""

    def __init__(
        self,
        *,
        memory_store: TieredMemoryStore,
        persona_manager: PersonaManager,
        notes_store: NotesTodosStore,
    ) -> None:
        self.memory_store = memory_store
        self.persona_manager = persona_manager
        self.notes_store = notes_store
        self._lock = threading.Lock()

    def apply_and_collect_delta(
        self,
        since_ms: int,
        device_id: str,
        changes: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Apply incoming device changes using LWW/tombstone/union-merge and return all server records with updated_at_ms > since_ms."""
        clean_since = max(0, int(since_ms or 0))
        _ = (device_id or "").strip()  # Logged/accepted for client diagnostics
        incoming = changes if isinstance(changes, dict) else {}

        applied_counts: dict[str, int] = {
            "personas": 0,
            "memories": 0,
            "visual_memories": 0,
            "diary_entries": 0,
            "todos": 0,
            "notes": 0,
            "reminders": 0,
            "markdown_files": 0,
        }

        with self._lock:
            # 1. Apply structured entities in dependency order (memories BEFORE visual_memories)
            for rec in incoming.get("personas") or []:
                if isinstance(rec, dict):
                    normalized_rec = normalize_sync_persona_record(rec)
                    if self.persona_manager.sync_upsert(normalized_rec):
                        applied_counts["personas"] += 1

            for rec in incoming.get("memories") or []:
                if isinstance(rec, dict) and self.memory_store.sync_upsert_memory(rec):
                    applied_counts["memories"] += 1

            for rec in incoming.get("visual_memories") or []:
                if isinstance(rec, dict) and self.memory_store.sync_upsert_visual_memory(rec):
                    applied_counts["visual_memories"] += 1

            for rec in incoming.get("diary_entries") or []:
                if isinstance(rec, dict) and self.memory_store.sync_upsert_diary_entry(rec):
                    applied_counts["diary_entries"] += 1

            for rec in incoming.get("todos") or []:
                if isinstance(rec, dict) and self.notes_store.sync_upsert_todo(rec):
                    applied_counts["todos"] += 1

            for rec in incoming.get("notes") or []:
                if isinstance(rec, dict) and self.notes_store.sync_upsert_note(rec):
                    applied_counts["notes"] += 1

            for rec in incoming.get("reminders") or []:
                if isinstance(rec, dict) and self.notes_store.sync_upsert_reminder(rec):
                    applied_counts["reminders"] += 1

            # 2. Merge Markdown files (user_profile.md / persona_notes.md)
            raw_md = incoming.get("markdown_files")
            if isinstance(raw_md, dict):
                for fname, entry in raw_md.items():
                    if fname not in ALLOWED_MARKDOWN_FILES or not isinstance(entry, dict):
                        continue
                    inc_content = str(entry.get("content") or "")
                    inc_ts = int(entry.get("updated_at_ms") or 0)
                    local_meta = self.memory_store.get_markdown_with_meta(fname)
                    merged_content, merged_ts, changed_local = merge_markdown_with_auto_section(
                        local_meta["content"],
                        int(local_meta["updated_at_ms"]),
                        inc_content,
                        inc_ts,
                    )
                    if changed_local:
                        self.memory_store.put_markdown_file(
                            fname,
                            merged_content,
                            updated_at_ms=merged_ts,
                        )
                        applied_counts["markdown_files"] += 1

            # 3. Collect all server records with updated_at_ms > since_ms
            out_md: dict[str, dict[str, Any]] = {}
            for fname in sorted(ALLOWED_MARKDOWN_FILES):
                meta = self.memory_store.get_markdown_with_meta(fname)
                if int(meta["updated_at_ms"]) > clean_since:
                    out_md[fname] = meta

            out_changes: dict[str, Any] = {
                "personas": [p.to_sync_dict() for p in self.persona_manager.list_since(clean_since)],
                "memories": [m.to_sync_dict() for m in self.memory_store.list_memories_since(clean_since)],
                "visual_memories": [
                    v.to_dict() for v in self.memory_store.list_visual_memories_since(clean_since)
                ],
                "diary_entries": [
                    d.to_dict() for d in self.memory_store.list_diary_entries_since(clean_since)
                ],
                "todos": self.notes_store.list_todos_since(clean_since),
                "notes": self.notes_store.list_notes_since(clean_since),
                "reminders": self.notes_store.list_reminders_since(clean_since),
                "markdown_files": out_md,
            }

            missing_visual_photos = self.memory_store.list_missing_visual_photos()
            server_time_ms = now_utc_ms()

        return {
            "ok": True,
            "server_time_ms": server_time_ms,
            "applied_counts": applied_counts,
            "changes": out_changes,
            "missing_visual_photos": missing_visual_photos,
        }

    # --- Visual Photo Sync Helpers ---

    @staticmethod
    def validate_visual_id(visual_id: str) -> str:
        return validate_visual_id(visual_id)

    def has_visual_photo(self, visual_id: str) -> bool:
        try:
            safe_id = validate_visual_id(visual_id)
        except ValueError:
            return False
        return self.memory_store.get_visual_photo_path(safe_id) is not None

    def get_visual_photo_path(self, visual_id: str) -> Path | None:
        safe_id = validate_visual_id(visual_id)
        return self.memory_store.get_visual_photo_path(safe_id)

    def save_visual_photo(self, visual_id: str, photo_bytes: bytes) -> Path:
        return self.memory_store.save_visual_photo_for_sync(visual_id, photo_bytes)
