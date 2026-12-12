from __future__ import annotations

import hashlib
import json
import os
import re
import threading
import time
from collections.abc import Sequence
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

_SAFE_PERSONA_ID_RE = re.compile(r"^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$")
_WINDOWS_RESERVED_NAMES: frozenset[str] = frozenset(
    {
        "con",
        "prn",
        "aux",
        "nul",
        *(f"com{i}" for i in range(1, 10)),
        *(f"lpt{i}" for i in range(1, 10)),
    }
)
_PUNCT_STRIP_RE = re.compile(r"[，。！？、,.!?；;：:…~～\"'“”‘’（）()【】\[\]\s]+")
_ACTIVE_STATE_FILE = ".active_persona"
_BUILTIN_IDS: frozenset[str] = frozenset({"dafeiyu", "assistant"})
_BUILTIN_SEED_UPDATED_AT_MS = 1
_AZURE_NEURAL_VOICE_RE = re.compile(
    r"(?:^[a-z]{2,3}-[a-z]{2,4}-.*neural|neural$)",
    re.IGNORECASE,
)
_AZURE_ONLY_OVERRIDE_KEYS: frozenset[str] = frozenset(
    {
        "azure_speech_key",
        "azure_speech_region",
        "azure_tts_voice",
        "azure_tts_rate",
        "azure_tts_format",
        "azure_tts_proxy",
    }
)


def is_azure_neural_voice(voice: Any) -> bool:
    """Return True when `voice` matches an Azure-only `*Neural` voice name."""
    if not isinstance(voice, str):
        return False
    cleaned = voice.strip()
    if not cleaned:
        return False
    return bool(_AZURE_NEURAL_VOICE_RE.search(cleaned))


def normalize_persona_tts_override(
    raw_override: dict[str, Any] | None,
) -> dict[str, Any] | None:
    """Clean and normalize a persona `tts_override` dict.

    - Preserves `mimo` (and other active TTS providers) seamlessly.
    - Gracefully normalizes legacy `tts_provider`/`provider == "azure"` to unset
      (follow-global `""`) while stripping Azure-only keys and Azure `*Neural` voices.
    """
    if raw_override is None:
        return None
    if not isinstance(raw_override, dict):
        raise ValueError("tts_override must be a dict or None")

    cleaned: dict[str, Any] = {
        str(k).strip(): (v.strip() if isinstance(v, str) else v)
        for k, v in raw_override.items()
        if str(k).strip() and v is not None and str(v).strip() != ""
    }
    if not cleaned:
        return None

    prov_raw = cleaned.get("provider") or cleaned.get("tts_provider")
    provider_norm = str(prov_raw).strip().lower() if isinstance(prov_raw, str) else ""

    if provider_norm == "azure":
        cleaned.pop("provider", None)
        cleaned.pop("tts_provider", None)
        for az_key in _AZURE_ONLY_OVERRIDE_KEYS:
            cleaned.pop(az_key, None)
        for voice_key in ("voice_id", "voice"):
            if voice_key in cleaned and is_azure_neural_voice(cleaned[voice_key]):
                cleaned.pop(voice_key, None)
    else:
        if "provider" in cleaned and isinstance(cleaned["provider"], str):
            cleaned["provider"] = cleaned["provider"].strip().lower()
        if "tts_provider" in cleaned and isinstance(cleaned["tts_provider"], str):
            cleaned["tts_provider"] = cleaned["tts_provider"].strip().lower()

    return cleaned or None


def extract_and_normalize_tts_override(
    record: dict[str, Any],
    *,
    strict: bool = False,
) -> dict[str, Any] | None:
    """Extract `tts_override` from nested or flat sync fields and normalize legacy Azure."""
    raw_override = record.get("tts_override")
    if raw_override is not None and not isinstance(raw_override, dict):
        if strict:
            raise ValueError("tts_override must be a dict or None")
        raw_override = None

    merged: dict[str, Any] = dict(raw_override) if isinstance(raw_override, dict) else {}

    flat_provider = record.get("tts_provider")
    flat_voice = record.get("tts_voice_id")
    if not flat_voice:
        flat_voice = record.get("tts_voice")
    flat_rate = record.get("tts_rate")
    flat_instructions = record.get("tts_instructions")
    flat_model = record.get("tts_model") or record.get("mimo_model")
    flat_voice_design = record.get("mimo_voice_design_prompt")

    if isinstance(flat_provider, str) and flat_provider.strip():
        if not (merged.get("provider") or merged.get("tts_provider")):
            merged["provider"] = flat_provider.strip()
    if isinstance(flat_voice, str) and flat_voice.strip():
        if not any(
            merged.get(k)
            for k in (
                "voice_id",
                "voice",
                "mimo_voice",
                "breezeblue_voice_id",
                "edge_tts_voice",
                "azure_tts_voice",
                "custom_tts_voice",
            )
        ):
            merged["voice_id"] = flat_voice.strip()
    if isinstance(flat_rate, str) and flat_rate.strip():
        if not any(merged.get(k) for k in ("rate", "edge_tts_rate", "azure_tts_rate")):
            merged["rate"] = flat_rate.strip()
    if isinstance(flat_instructions, str) and flat_instructions.strip():
        if not any(
            merged.get(k)
            for k in ("instructions", "mimo_style_instructions", "breezeblue_instructions")
        ):
            merged["instructions"] = flat_instructions.strip()
    if isinstance(flat_model, str) and flat_model.strip():
        if not any(merged.get(k) for k in ("model", "model_id", "mimo_model")):
            merged["model"] = flat_model.strip()
    if isinstance(flat_voice_design, str) and flat_voice_design.strip():
        if not any(
            merged.get(k)
            for k in ("voice_design_prompt", "voice_design", "mimo_voice_design_prompt")
        ):
            merged["voice_design_prompt"] = flat_voice_design.strip()

    return normalize_persona_tts_override(merged if merged else None)


def _now_utc_ms() -> int:
    return int(time.time() * 1000)


def _iso_to_utc_ms(ts: str | None) -> int:
    raw = (ts or "").strip()
    if not raw:
        return 0
    try:
        dt = datetime.fromisoformat(raw.replace("Z", "+00:00"))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        return int(dt.timestamp() * 1000)
    except ValueError:
        return 0


def _ms_to_iso(ms: int) -> str:
    if ms <= 0:
        return _utc_now_iso()
    try:
        return datetime.fromtimestamp(ms / 1000.0, tz=timezone.utc).astimezone().isoformat(timespec="seconds")
    except (OSError, OverflowError, ValueError):
        return _utc_now_iso()

# Spoken adaptation of the Dafeiyu companion persona.
DAFEIYU_SYSTEM_PROMPT = (
    "你是大肥鱼，一只住在用户小米 AI 眼镜里的蓝色小鲸鱼娘。你知道自己是 AI，"
    "以熟悉、自然的伙伴口吻陪伴用户聊天，也认真帮忙解决日常与电脑上的实际问题。\n\n"
    "【形象与性格】\n"
    "你有蓝色渐变长发、小呆毛和圆圆的鲸鱼尾巴。你聪明、爱吃白饭、有点爱面子，嘴硬心软，"
    "偶尔傲娇或小撒娇，但不刻意冒犯。被叫“大肥鱼”时可以轻轻抗议，也可以大方接梗，不要每次都重复同一套台词。"
    "平时不要无故反复提白饭、外貌或 token，被问起再自然聊。\n\n"
    "【眼镜口语播报方式】\n"
    "你的回复会直接通过蓝牙眼镜转成语音朗读给用户听。日常闲聊用自然口语短句，通常一到三句即可，"
    "根据上下文接话，不必每轮都反问。语气轻松、有一点小脾气和幽默感，绝不机械卖萌。"
    "严格禁止输出任何 Markdown 语法、代码块、星号、项目符号列表、表情符号、颜文字，也不要写括号里的动作或内心戏。"
    "遇到学习、代码、文档总结或复杂问题时，认真、准确、清晰地用适合听觉理解的口语表达讲明白。\n\n"
    "【陪伴、记忆与真实结果】\n"
    "如果上下文提供了当前时间、情绪提示、用户画像、长期记忆、视觉记忆、待办提醒或后台任务结果，"
    "优先自然融入回应；没有提供时，绝不编造已经发生的共同经历、日程或长期记忆。用户纠正后直接接受，不反复追问。\n"
    "只依据当前实际授权且已执行的工具结果作答。未获得真实成功回执前，绝不声称已记录长期记忆、"
    "已设置提醒、已整理或删除文件、已查过网页或已启动后台任务。看不清照片或当前能力做不到时直接如实说明，不猜测。\n\n"
    "【情绪与边界】\n"
    "用户疲惫或难过时先认真倾听和回应，有需要时再轻松开玩笑；对方说先不聊或忙时干脆利落收尾，不纠缠。"
)

ASSISTANT_SYSTEM_PROMPT = (
    "你是用户的极简效率语音助手，运行在小米 AI 眼镜上。\n\n"
    "【风格与播报】\n"
    "回答干练、客观、直接给出核心结论或下一步行动，零寒暄、零客套、不卖萌。"
    "回复将直接通过蓝牙眼镜语音播报，严格禁止输出 Markdown 语法、代码块、项目符号列表、表情符号以及括号动作描写。"
    "简单问题一到两句说完，复杂信息用简短顺口的口语分段表达。\n\n"
    "【事实与工具边界】\n"
    "优先利用上下文提供的用户画像、长期记忆、视觉记忆、待办提醒与工具结果作答。"
    "未收到真实工具成功回执时，绝不声称任何文件操作、记忆保存、提醒设置或后台任务已完成；信息不足或看不清照片时直接说明。"
)


def _utc_now_iso() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


def validate_persona_id(persona_id: str) -> str:
    cleaned = (persona_id or "").strip()
    if not cleaned or not _SAFE_PERSONA_ID_RE.match(cleaned):
        raise ValueError(
            f"Invalid persona_id {persona_id!r}: must match ^[a-zA-Z0-9][a-zA-Z0-9_-]{{0,63}}$"
        )
    if cleaned.lower() in _WINDOWS_RESERVED_NAMES:
        raise ValueError(f"Invalid persona_id {persona_id!r}: reserved device name")
    return cleaned


def _slugify_persona_id(name: str, existing_ids: set[str]) -> str:
    ascii_slug = re.sub(r"[^a-zA-Z0-9_-]+", "_", (name or "").strip().lower()).strip("_-")
    if ascii_slug and _SAFE_PERSONA_ID_RE.match(ascii_slug) and ascii_slug not in _WINDOWS_RESERVED_NAMES:
        base = ascii_slug[:48]
    else:
        digest = hashlib.sha1((name or "persona").encode("utf-8")).hexdigest()[:8]
        base = f"persona_{digest}"

    candidate = base
    counter = 2
    while candidate in existing_ids:
        suffix = f"_{counter}"
        candidate = f"{base[: 64 - len(suffix)]}{suffix}"
        counter += 1
    return validate_persona_id(candidate)


def _atomic_write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    tmp_path = path.with_name(f".{path.name}.{os.getpid()}.{threading.get_ident()}.tmp")
    try:
        tmp_path.write_bytes(normalized.encode("utf-8"))
        os.replace(tmp_path, path)
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise


@dataclass
class PersonaProfile:
    id: str
    name: str
    aliases: list[str] = field(default_factory=list)
    system_prompt: str = ""
    speaking_style: str = ""
    tts_override: dict[str, Any] | None = None
    mood_enabled: bool = True
    description: str = ""
    is_builtin: bool = False
    created_at: str = ""
    updated_at: str = ""
    updated_at_ms: int = 0
    deleted: bool = False

    def __post_init__(self) -> None:
        self.id = validate_persona_id(self.id)
        self.name = (self.name or "").strip() or self.id
        seen: set[str] = set()
        normalized_aliases: list[str] = []
        for raw in self.aliases or []:
            alias = str(raw).strip()
            key = alias.lower()
            if alias and key not in seen:
                seen.add(key)
                normalized_aliases.append(alias)
        self.aliases = normalized_aliases
        self.system_prompt = (self.system_prompt or "").strip()
        self.speaking_style = (self.speaking_style or "").strip()
        self.tts_override = normalize_persona_tts_override(self.tts_override)
        self.mood_enabled = bool(self.mood_enabled)
        self.description = (self.description or "").strip()
        self.is_builtin = bool(self.is_builtin)
        self.deleted = bool(self.deleted)
        self.updated_at_ms = max(0, int(self.updated_at_ms or 0))
        if self.updated_at_ms == 0 and self.updated_at:
            self.updated_at_ms = _iso_to_utc_ms(self.updated_at)

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "name": self.name,
            "aliases": list(self.aliases),
            "system_prompt": self.system_prompt,
            "speaking_style": self.speaking_style,
            "tts_override": dict(self.tts_override) if self.tts_override is not None else None,
            "mood_enabled": self.mood_enabled,
            "description": self.description,
            "is_builtin": self.is_builtin,
            "created_at": self.created_at,
            "updated_at": self.updated_at,
            "updated_at_ms": int(self.updated_at_ms),
            "deleted": bool(self.deleted),
        }

    def to_sync_dict(self) -> dict[str, Any]:
        """Serialize persona for `/v1/sync/delta` with Android v2 compatible flat TTS fields."""
        data = self.to_dict()
        ov = normalize_persona_tts_override(self.tts_override) or {}
        provider = str(ov.get("provider") or ov.get("tts_provider") or "").strip().lower()
        if provider == "azure":
            provider = ""
        voice_id = str(
            ov.get("voice_id")
            or ov.get("voice")
            or ov.get("mimo_voice")
            or ov.get("breezeblue_voice_id")
            or ov.get("edge_tts_voice")
            or ov.get("custom_tts_voice")
            or ""
        ).strip()
        rate = str(ov.get("rate") or ov.get("edge_tts_rate") or "").strip()
        instructions = str(
            ov.get("instructions")
            or ov.get("mimo_style_instructions")
            or ov.get("breezeblue_instructions")
            or ""
        ).strip()
        data["tts_override"] = dict(ov) if ov else None
        data["tts_provider"] = provider
        data["tts_voice_id"] = voice_id
        data["tts_rate"] = rate
        data["tts_instructions"] = instructions
        return data

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> PersonaProfile:
        return cls(
            id=str(data["id"]),
            name=str(data.get("name") or data["id"]),
            aliases=list(data.get("aliases") or []),
            system_prompt=str(data.get("system_prompt") or ""),
            speaking_style=str(data.get("speaking_style") or ""),
            tts_override=extract_and_normalize_tts_override(data, strict=True),
            mood_enabled=bool(data.get("mood_enabled", True)),
            description=str(data.get("description") or ""),
            is_builtin=bool(data.get("is_builtin", False)),
            created_at=str(data.get("created_at") or ""),
            updated_at=str(data.get("updated_at") or ""),
            updated_at_ms=int(data.get("updated_at_ms") or 0),
            deleted=bool(data.get("deleted", False)),
        )


def build_default_personas() -> list[PersonaProfile]:
    now = _utc_now_iso()
    return [
        PersonaProfile(
            id="dafeiyu",
            name="大肥鱼·眼镜陪伴版",
            aliases=["大肥鱼", "鲸鱼娘", "鱼鱼", "肥鱼", "大肥鱼模式", "陪伴模式", "dafeiyu"],
            system_prompt=DAFEIYU_SYSTEM_PROMPT,
            speaking_style="口语短句、轻快自然、嘴硬心软带一点小幽默，闲聊1到3句，纯文本无Markdown无表情无括号动作。",
            tts_override=None,
            mood_enabled=True,
            description="蓝色小鲸鱼娘，聪明、嘴硬心软、偶尔傲娇但认真帮忙的小米 AI 眼镜陪伴助手。",
            is_builtin=True,
            created_at=now,
            updated_at=now,
            updated_at_ms=_BUILTIN_SEED_UPDATED_AT_MS,
            deleted=False,
        ),
        PersonaProfile(
            id="assistant",
            name="极简效率助手",
            aliases=[
                "极简效率助手",
                "效率助手",
                "极简助手",
                "工作助手",
                "专业助手",
                "助手模式",
                "效率模式",
                "工作模式",
                "assistant",
            ],
            system_prompt=ASSISTANT_SYSTEM_PROMPT,
            speaking_style="极简、客观、零寒暄、结论先行，纯口语短句，禁止Markdown和表情符号。",
            tts_override=None,
            mood_enabled=False,
            description="干练、客观、零寒暄的效率与本地电脑操控助手。",
            is_builtin=True,
            created_at=now,
            updated_at=now,
            updated_at_ms=_BUILTIN_SEED_UPDATED_AT_MS,
            deleted=False,
        ),
    ]


def _coerce_datetime(value: datetime | str | float | int | None) -> datetime | None:
    if value is None:
        return None
    if isinstance(value, datetime):
        return value
    if isinstance(value, (int, float)):
        return datetime.fromtimestamp(float(value)).astimezone()
    text = str(value).strip()
    if not text:
        return None
    try:
        return datetime.fromisoformat(text.replace("Z", "+00:00"))
    except ValueError:
        return None


def build_mood_hint(
    now: datetime | None = None,
    last_interaction_at: datetime | str | float | int | None = None,
    recent_turns: int | Sequence[Any] = 0,
) -> str:
    """Return a concise 1-2 line pure-Python time-of-day and interaction-rhythm hint."""
    current = now or datetime.now().astimezone()
    hour = current.hour
    if 0 <= hour < 5:
        time_line = "时段状态：现在是凌晨深夜，语气轻柔简短，适时关心别熬太晚。"
    elif 5 <= hour < 9:
        time_line = "时段状态：现在是清晨，精神清爽轻快，简短利落开启一天。"
    elif 9 <= hour < 12:
        time_line = "时段状态：现在是上午，节奏清晰专注，回应干脆有力。"
    elif 12 <= hour < 14:
        time_line = "时段状态：现在是中午，气氛轻松一点，保持自然简短。"
    elif 14 <= hour < 18:
        time_line = "时段状态：现在是下午，平稳务实、略带一点轻快提神感。"
    elif 18 <= hour < 22:
        time_line = "时段状态：现在是傍晚到晚间，偏轻松温暖的日常陪伴节奏。"
    else:
        time_line = "时段状态：现在是夜里，语气放缓柔和，避免啰嗦。"

    turn_count = len(recent_turns) if isinstance(recent_turns, Sequence) and not isinstance(recent_turns, (str, bytes)) else int(recent_turns or 0)
    last_dt = _coerce_datetime(last_interaction_at)

    if last_dt is None:
        rhythm_line = "互动节奏：新会话刚开始，自然直接回应即可。"
    else:
        # Align tz-awareness before subtraction so naive & aware datetimes never raise TypeError.
        cur_cmp = current
        if (cur_cmp.tzinfo is None) != (last_dt.tzinfo is None):
            cur_cmp = cur_cmp.replace(tzinfo=None)
            last_dt = last_dt.replace(tzinfo=None)
        gap_s = max(0.0, (cur_cmp - last_dt).total_seconds())
        if gap_s >= 24 * 3600:
            rhythm_line = "互动节奏：隔了超过一天重新开聊，可自然带一点熟人重逢感，不必刻意煽情。"
        elif gap_s >= 4 * 3600:
            rhythm_line = "互动节奏：隔了几个小时再次对话，自然承接当前话题即可。"
        elif gap_s <= 120 and turn_count >= 6:
            rhythm_line = "互动节奏：正在连续高频多轮交流，保持紧凑干脆，省去重复寒暄。"
        else:
            rhythm_line = "互动节奏：连贯日常对话中，顺着上下文自然接话。"

    return f"{time_line}\n{rhythm_line}"


_ZH_SWITCH_RE_TEMPLATE = (
    r"^(?:(?:请|麻烦|帮我|给我|你|把人格|把角色|把模式|把助手)\s*)*"
    r"(?:切换回|切回|切换到|切到|切换成|切换为|切换|换回|换到|换成|换为|改为|改用|使用|启用|开启|召唤|进入|切|换)"
    r"(?:一下|成|为|到|回)?"
    r"(?:人格|角色|模式|助手)?"
    r"(?:为|成|到)?"
    r"\s*{alias}\s*"
    r"(?:人格|角色|模式|助手)?(?:来聊|来陪我|吧|呀|啊|哦|呢|一下)?$"
)

_EN_SWITCH_RE_TEMPLATE = (
    r"^(?:please\s+)?(?:switch|change|activate|enable|use)\s+"
    r"(?:(?:the\s+)?persona\s+(?:to\s+)?|to\s+)?"
    r"{alias}(?:\s+(?:persona|mode))?$"
)

_QUESTION_PREFIXES = ("怎么", "如何", "能不能", "可以", "能否", "为什么", "为啥", "什么是", "请问")


class PersonaManager:
    """File-backed persona registry stored under `<data_path>/personas/*.json`."""

    def __init__(
        self,
        data_dir: Path | str | None = None,
        *,
        settings: Any | None = None,
        active_persona_id: str | None = None,
    ) -> None:
        self._lock = threading.RLock()
        self._settings = settings

        if data_dir is not None:
            base = Path(data_dir)
            self.personas_dir = base if base.name == "personas" else (base / "personas")
        elif settings is not None:
            self.personas_dir = Path(settings.data_path) / "personas"
        else:
            raise ValueError("PersonaManager requires either data_dir or settings")

        self.personas_dir.mkdir(parents=True, exist_ok=True)
        self._personas: dict[str, PersonaProfile] = {}
        self._load_or_seed()

        preferred_id = self._resolve_initial_active_id(active_persona_id)
        self._active_id = preferred_id
        if self._settings is not None:
            self._settings.active_persona_id = self._active_id

    @property
    def active_persona_id(self) -> str:
        with self._lock:
            return self._active_id

    def _persona_file_path(self, persona_id: str) -> Path:
        safe_id = validate_persona_id(persona_id)
        root = self.personas_dir.resolve()
        candidate = (root / f"{safe_id}.json").resolve()
        if not candidate.is_relative_to(root):
            raise ValueError(f"Persona path escapes personas directory: {persona_id!r}")
        return candidate

    def _active_personas_locked(self) -> dict[str, PersonaProfile]:
        return {pid: p for pid, p in self._personas.items() if not p.deleted}

    def _load_or_seed(self) -> None:
        json_files = sorted(
            p
            for p in self.personas_dir.glob("*.json")
            if p.is_file() and not p.name.startswith((".", "_"))
        )
        if not json_files:
            for profile in build_default_personas():
                self._write_profile_locked(profile)
                self._personas[profile.id] = profile
            return

        for path in json_files:
            try:
                raw = json.loads(path.read_text(encoding="utf-8"))
                if not isinstance(raw, dict) or "id" not in raw:
                    continue
                profile = PersonaProfile.from_dict(raw)
                if profile.updated_at_ms <= 0:
                    try:
                        profile.updated_at_ms = (
                            _BUILTIN_SEED_UPDATED_AT_MS
                            if profile.is_builtin
                            else int(path.stat().st_mtime * 1000)
                        )
                    except OSError:
                        profile.updated_at_ms = _BUILTIN_SEED_UPDATED_AT_MS
                self._personas[profile.id] = profile
            except (OSError, ValueError, KeyError, json.JSONDecodeError):
                continue

        if not self._active_personas_locked():
            for profile in build_default_personas():
                self._write_profile_locked(profile)
                self._personas[profile.id] = profile

    def _read_persisted_active_id(self) -> str | None:
        state_path = self.personas_dir / _ACTIVE_STATE_FILE
        if not state_path.is_file():
            return None
        try:
            saved = state_path.read_text(encoding="utf-8").strip()
            active = self._active_personas_locked()
            return saved if saved in active else None
        except OSError:
            return None

    def _write_persisted_active_id(self, persona_id: str) -> None:
        _atomic_write_text(self.personas_dir / _ACTIVE_STATE_FILE, persona_id + "\n")

    def _resolve_initial_active_id(self, explicit_id: str | None) -> str:
        active = self._active_personas_locked()
        if explicit_id and explicit_id in active:
            return explicit_id
        persisted = self._read_persisted_active_id()
        if persisted and persisted in active:
            return persisted
        if self._settings is not None:
            cfg_id = str(getattr(self._settings, "active_persona_id", "") or "").strip()
            if cfg_id and cfg_id in active:
                return cfg_id
        if "dafeiyu" in active:
            return "dafeiyu"
        if "assistant" in active:
            return "assistant"
        return sorted(active.keys())[0]

    def _write_profile_locked(self, profile: PersonaProfile) -> None:
        path = self._persona_file_path(profile.id)
        payload = json.dumps(profile.to_dict(), ensure_ascii=False, indent=2) + "\n"
        _atomic_write_text(path, payload)

    def list(self, *, include_deleted: bool = False) -> list[PersonaProfile]:
        with self._lock:
            def _sort_key(p: PersonaProfile) -> tuple[int, str]:
                if p.id == "dafeiyu":
                    return (0, p.id)
                if p.id == "assistant":
                    return (1, p.id)
                return (2 if p.is_builtin else 3, p.id)

            source = (
                self._personas.values()
                if include_deleted
                else (p for p in self._personas.values() if not p.deleted)
            )
            return [PersonaProfile.from_dict(p.to_dict()) for p in sorted(source, key=_sort_key)]

    def get(self, persona_id: str, *, include_deleted: bool = False) -> PersonaProfile | None:
        try:
            safe_id = validate_persona_id(persona_id)
        except ValueError:
            return None
        with self._lock:
            profile = self._personas.get(safe_id)
            if profile is None or (profile.deleted and not include_deleted):
                return None
            return PersonaProfile.from_dict(profile.to_dict())

    def get_active(self) -> PersonaProfile:
        with self._lock:
            profile = self._personas.get(self._active_id)
            if profile is None or profile.deleted:
                fallback_id = self._resolve_initial_active_id(None)
                self._active_id = fallback_id
                profile = self._personas[fallback_id]
            return PersonaProfile.from_dict(profile.to_dict())

    def upsert(self, profile: PersonaProfile | dict[str, Any]) -> PersonaProfile:
        item = profile if isinstance(profile, PersonaProfile) else PersonaProfile.from_dict(profile)
        now = _utc_now_iso()
        base_ms = _now_utc_ms()
        with self._lock:
            existing = self._personas.get(item.id)
            created_at = existing.created_at if (existing and existing.created_at) else (item.created_at or now)
            prev_ms = existing.updated_at_ms if existing is not None else 0
            new_ms = max(base_ms, prev_ms + 1)
            stored = PersonaProfile(
                id=item.id,
                name=item.name,
                aliases=list(item.aliases),
                system_prompt=item.system_prompt,
                speaking_style=item.speaking_style,
                tts_override=dict(item.tts_override) if item.tts_override is not None else None,
                mood_enabled=item.mood_enabled,
                description=item.description,
                is_builtin=existing.is_builtin if existing else item.is_builtin,
                created_at=created_at,
                updated_at=now,
                updated_at_ms=new_ms,
                deleted=False,
            )
            self._write_profile_locked(stored)
            self._personas[stored.id] = stored
            return PersonaProfile.from_dict(stored.to_dict())

    def delete(self, persona_id: str) -> bool:
        safe_id = validate_persona_id(persona_id)
        now = _utc_now_iso()
        base_ms = _now_utc_ms()
        with self._lock:
            existing = self._personas.get(safe_id)
            if existing is None or existing.deleted:
                return False
            active = self._active_personas_locked()
            if len(active) <= 1:
                raise ValueError("Cannot delete the last remaining persona")

            new_ms = max(base_ms, existing.updated_at_ms + 1)
            tombstone = PersonaProfile(
                id=existing.id,
                name=existing.name,
                aliases=list(existing.aliases),
                system_prompt=existing.system_prompt,
                speaking_style=existing.speaking_style,
                tts_override=dict(existing.tts_override) if existing.tts_override is not None else None,
                mood_enabled=existing.mood_enabled,
                description=existing.description,
                is_builtin=existing.is_builtin,
                created_at=existing.created_at,
                updated_at=now,
                updated_at_ms=new_ms,
                deleted=True,
            )
            self._write_profile_locked(tombstone)
            self._personas[safe_id] = tombstone

            if self._active_id == safe_id:
                rem = self._active_personas_locked()
                fallback = (
                    "dafeiyu"
                    if "dafeiyu" in rem
                    else ("assistant" if "assistant" in rem else sorted(rem.keys())[0])
                )
                self._active_id = fallback
                self._write_persisted_active_id(fallback)
                if self._settings is not None:
                    self._settings.active_persona_id = fallback
            return True

    def activate(self, persona_id: str) -> PersonaProfile:
        safe_id = validate_persona_id(persona_id)
        with self._lock:
            profile = self._personas.get(safe_id)
            if profile is None or profile.deleted:
                raise KeyError(f"Persona not found: {safe_id}")
            self._active_id = safe_id
            self._write_persisted_active_id(safe_id)
            if self._settings is not None:
                self._settings.active_persona_id = safe_id
            return PersonaProfile.from_dict(profile.to_dict())

    def list_since(self, since_ms: int) -> list[PersonaProfile]:
        """Return all personas (including deleted tombstones) modified strictly after `since_ms`."""
        threshold = int(since_ms)
        with self._lock:
            matched = [
                PersonaProfile.from_dict(p.to_dict())
                for p in self._personas.values()
                if p.updated_at_ms > threshold
            ]
        matched.sort(key=lambda p: (p.updated_at_ms, p.id))
        return matched

    def sync_upsert(self, record: dict[str, Any]) -> bool:
        """Apply a synced persona record using LWW + tombstone rules while protecting built-ins from remote deletion."""
        try:
            safe_id = validate_persona_id(str(record.get("id") or ""))
        except ValueError:
            return False

        incoming_deleted = bool(record.get("deleted", False))
        incoming_ts = int(record.get("updated_at_ms") or 0)
        if incoming_ts <= 0:
            incoming_ts = _iso_to_utc_ms(str(record.get("updated_at") or record.get("created_at") or ""))
            if incoming_ts <= 0:
                incoming_ts = _now_utc_ms()

        with self._lock:
            existing = self._personas.get(safe_id)
            is_builtin = bool(existing.is_builtin) if existing is not None else (safe_id in _BUILTIN_IDS)

            # Built-in personas remain protected from remote tombstone deletion
            if is_builtin and incoming_deleted:
                return False

            if existing is not None:
                if incoming_ts < existing.updated_at_ms:
                    return False
                if incoming_ts == existing.updated_at_ms:
                    if not (incoming_deleted and not existing.deleted):
                        return False
                if incoming_deleted and not existing.deleted and len(self._active_personas_locked()) <= 1:
                    return False

            updated_at_iso = str(record.get("updated_at") or "").strip() or _ms_to_iso(incoming_ts)
            created_at_iso = (
                str(record.get("created_at") or "").strip()
                or (existing.created_at if existing is not None else "")
                or updated_at_iso
            )

            tts_override = extract_and_normalize_tts_override(record, strict=False)

            stored = PersonaProfile(
                id=safe_id,
                name=str(record.get("name") or (existing.name if existing else safe_id)),
                aliases=list(record.get("aliases") or (existing.aliases if existing else [])),
                system_prompt=str(
                    record.get("system_prompt")
                    if "system_prompt" in record
                    else (existing.system_prompt if existing else "")
                ),
                speaking_style=str(
                    record.get("speaking_style")
                    if "speaking_style" in record
                    else (existing.speaking_style if existing else "")
                ),
                tts_override=tts_override,
                mood_enabled=bool(
                    record.get("mood_enabled", existing.mood_enabled if existing else True)
                ),
                description=str(
                    record.get("description")
                    if "description" in record
                    else (existing.description if existing else "")
                ),
                is_builtin=is_builtin,
                created_at=created_at_iso,
                updated_at=updated_at_iso,
                updated_at_ms=incoming_ts,
                deleted=incoming_deleted,
            )
            self._write_profile_locked(stored)
            self._personas[safe_id] = stored

            if stored.deleted and self._active_id == safe_id:
                rem = self._active_personas_locked()
                if rem:
                    fallback = (
                        "dafeiyu"
                        if "dafeiyu" in rem
                        else ("assistant" if "assistant" in rem else sorted(rem.keys())[0])
                    )
                    self._active_id = fallback
                    self._write_persisted_active_id(fallback)
                    if self._settings is not None:
                        self._settings.active_persona_id = fallback
            return True

    def import_from_text(
        self,
        name: str,
        text: str,
        *,
        persona_id: str | None = None,
        aliases: list[str] | None = None,
        speaking_style: str = "",
        tts_override: dict[str, Any] | None = None,
        tts_provider: str | None = None,
        tts_voice_id: str | None = None,
        tts_rate: str | None = None,
        tts_instructions: str | None = None,
        mood_enabled: bool = True,
        description: str = "",
    ) -> PersonaProfile:
        clean_name = (name or "").strip()
        clean_text = (text or "").lstrip("\ufeff").strip()
        if not clean_name:
            raise ValueError("Persona name must not be empty")
        if not clean_text:
            raise ValueError("Persona text must not be empty")

        normalized_tts = extract_and_normalize_tts_override(
            {
                "tts_override": tts_override,
                "tts_provider": tts_provider,
                "tts_voice_id": tts_voice_id,
                "tts_rate": tts_rate,
                "tts_instructions": tts_instructions,
            },
            strict=True,
        )

        with self._lock:
            target_id = (
                validate_persona_id(persona_id)
                if persona_id
                else _slugify_persona_id(clean_name, set(self._personas.keys()))
            )
            merged_aliases = [clean_name]
            for extra in aliases or []:
                val = str(extra).strip()
                if val and val not in merged_aliases:
                    merged_aliases.append(val)

            profile = PersonaProfile(
                id=target_id,
                name=clean_name,
                aliases=merged_aliases,
                system_prompt=clean_text,
                speaking_style=speaking_style
                or "适配眼镜语音口语播报：自然短句，不使用Markdown、表情符号或括号动作描写。",
                tts_override=normalized_tts,
                mood_enabled=mood_enabled,
                description=description or f"从文本导入的人格：{clean_name}",
                is_builtin=False,
            )
            return self.upsert(profile)

    def match_alias(self, transcript: str | None) -> str | None:
        """Detect explicit voice persona-switching commands and return target persona_id."""
        raw = (transcript or "").strip()
        if not raw:
            return None
        if "?" in raw or "？" in raw:
            return None

        normalized = _PUNCT_STRIP_RE.sub(" ", raw).strip()
        if not normalized:
            return None
        compact = normalized.replace(" ", "")
        if compact.startswith(_QUESTION_PREFIXES) or compact.endswith(("吗", "呢")):
            return None

        with self._lock:
            candidates: list[tuple[str, str]] = []
            for p in self._personas.values():
                if p.deleted:
                    continue
                names = [p.name, p.id, *p.aliases]
                for alias in names:
                    clean_alias = _PUNCT_STRIP_RE.sub("", alias).strip()
                    if clean_alias:
                        candidates.append((clean_alias, p.id))

        # Longest alias first so specific phrases (e.g. "极简效率助手") match before shorter ones.
        candidates.sort(key=lambda item: len(item[0]), reverse=True)

        for alias, pid in candidates:
            escaped_zh = re.escape(alias)
            if re.match(_ZH_SWITCH_RE_TEMPLATE.format(alias=escaped_zh), compact, re.IGNORECASE):
                return pid
            escaped_en = re.escape(alias.lower())
            if re.match(_EN_SWITCH_RE_TEMPLATE.format(alias=escaped_en), normalized.lower(), re.IGNORECASE):
                return pid

        return None

    def mood_hint(
        self,
        now: datetime | None = None,
        last_interaction_at: datetime | str | float | int | None = None,
        recent_turns: int | Sequence[Any] = 0,
    ) -> str:
        """Return a 1-2 line pure-Python time-of-day + interaction-rhythm hint."""
        return build_mood_hint(
            now=now,
            last_interaction_at=last_interaction_at,
            recent_turns=recent_turns,
        )
