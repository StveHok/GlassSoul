from __future__ import annotations

import asyncio
import io
import json
import threading
import time
import wave
from pathlib import Path
from typing import Any

import numpy as np

from app.config import BASE_DIR, Settings
from app.services.persona import normalize_persona_tts_override
from app.services.tts.azure_tts_provider import AzureTTSProvider
from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice
from app.services.tts.breezeblue_provider import BreezeBlueTTSProvider
from app.services.tts.cached_tts import CachedTTSProvider
from app.services.tts.custom_http_provider import CustomHttpTTSProvider
from app.services.tts.edge_tts_provider import EdgeTTSProvider
from app.services.tts.mimo_provider import MIMO_VOICE_DESIGN_MODEL, MiMoTTSProvider

_VOCODER_HINTS = ("vocos", "vocoder", "hifigan")
_FST_PRIORITY = ("phone", "date", "number", "new_heteronym")


class SherpaModelNotFoundError(FileNotFoundError, NotImplementedError):
    """Raised when local sherpa-onnx TTS model files are not yet installed in `model_dir`.

    Inherits from both `FileNotFoundError` and `NotImplementedError` (a `RuntimeError`
    subclass) so callers catching `FileNotFoundError`, `RuntimeError`, or legacy
    `NotImplementedError` all handle unconfigured offline TTS gracefully.
    """


def _is_vocoder_onnx(path: Path) -> bool:
    name = path.name.lower()
    return any(hint in name for hint in _VOCODER_HINTS)


def _select_primary_onnx(candidates: list[Path]) -> Path:
    ordered = sorted(candidates, key=lambda p: p.name.lower())
    for preferred in ("model.onnx", "model.int8.onnx"):
        for cand in ordered:
            if cand.name.lower() == preferred:
                return cand
    return ordered[0]


def _collect_rule_fsts(root: Path) -> str:
    fsts = [p for p in root.glob("*.fst") if p.is_file()]
    if not fsts:
        return ""

    def _sort_key(p: Path) -> tuple[int, str]:
        stem = p.stem.lower()
        for idx, prefix in enumerate(_FST_PRIORITY):
            if stem == prefix or stem.startswith(f"{prefix}-") or stem.startswith(f"{prefix}_"):
                return (idx, stem)
        return (len(_FST_PRIORITY), stem)

    return ",".join(str(p) for p in sorted(fsts, key=_sort_key))


def _collect_rule_fars(root: Path) -> str:
    fars = sorted((p for p in root.glob("*.far") if p.is_file()), key=lambda p: p.name.lower())
    return ",".join(str(p) for p in fars)


def _collect_lexicons(root: Path) -> str:
    lexicons = sorted(
        (p for p in root.glob("lexicon*.txt") if p.is_file()),
        key=lambda p: (0 if p.name.lower() == "lexicon.txt" else 1, p.name.lower()),
    )
    return ",".join(str(p) for p in lexicons)


def _encode_pcm16_wav(samples: Any, sample_rate: int) -> bytes:
    """Encode float32 [-1.0, 1.0] mono audio samples into standard 16-bit PCM WAV bytes."""
    arr = np.asarray(samples, dtype=np.float32).reshape(-1)
    if arr.size == 0 or sample_rate <= 0:
        raise RuntimeError("sherpa-onnx TTS returned empty audio or invalid sample rate")
    clipped = np.clip(arr, -1.0, 1.0)
    pcm16 = np.round(clipped * 32767.0).astype("<i2")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(int(sample_rate))
        wf.writeframes(pcm16.tobytes())
    return buf.getvalue()


class SherpaOnnxTTSProvider(TTSProvider):
    """Offline CPU TTS via `sherpa_onnx.OfflineTts` (0 VRAM, lazy-loaded).

    Auto-detects Matcha+Vocos, Kokoro, or VITS model layouts inside `model_dir`
    (either directly or one subdirectory deep) and emits standard 16-bit PCM WAV.
    """

    provider_name = "sherpa_onnx"

    def __init__(
        self,
        model_dir: str | Path = "models/sherpa-onnx-tts",
        num_threads: int = 4,
        speaker_id: int = 0,
        speed: float = 1.05,
    ) -> None:
        self.model_dir = Path(model_dir)
        self.num_threads = max(1, int(num_threads))
        self.speaker_id = int(speaker_id)
        self.speed = float(speed)
        self._engine: Any = None
        self._model_kind: str = ""
        self._load_lock = threading.Lock()

    @property
    def is_loaded(self) -> bool:
        return self._engine is not None

    @property
    def model_kind(self) -> str:
        return self._model_kind

    def _resolve_base_dir(self) -> Path:
        if self.model_dir.is_absolute():
            return self.model_dir
        if self.model_dir.exists():
            return self.model_dir.resolve()
        candidate = BASE_DIR / self.model_dir
        if candidate.exists():
            return candidate
        return self.model_dir

    def _find_model_root(self) -> Path | None:
        base = self._resolve_base_dir()
        if not base.is_dir():
            return None

        def _has_model_files(directory: Path) -> bool:
            return any(p.is_file() for p in directory.glob("*.onnx")) and (
                directory / "tokens.txt"
            ).is_file()

        if _has_model_files(base):
            return base

        for sub in sorted(base.iterdir(), key=lambda p: p.name.lower()):
            if sub.is_dir() and _has_model_files(sub):
                return sub
        return None

    def _detect_model_spec(self, root: Path, base: Path) -> tuple[str, dict[str, Any]]:
        tokens = root / "tokens.txt"
        onnx_files = sorted(
            (p for p in root.glob("*.onnx") if p.is_file()),
            key=lambda p: p.name.lower(),
        )
        if not onnx_files or not tokens.is_file():
            raise SherpaModelNotFoundError(
                f"No valid Sherpa-ONNX TTS model (*.onnx + tokens.txt) found in '{base}'. "
                "Place an extracted Matcha+Vocos, VITS, or Kokoro model there, or switch "
                "TTS_PROVIDER=edge for zero-download free synthesis."
            )

        lexicon = _collect_lexicons(root)
        data_dir = str(root / "espeak-ng-data") if (root / "espeak-ng-data").is_dir() else ""
        dict_dir = str(root / "dict") if (root / "dict").is_dir() else ""
        rule_fsts = _collect_rule_fsts(root)
        rule_fars = _collect_rule_fars(root)

        # 1. Kokoro detection: voices.bin (or voices*.bin) + model.onnx + tokens.txt
        voices_files = sorted(
            (p for p in root.glob("voices*.bin") if p.is_file()),
            key=lambda p: p.name.lower(),
        )
        non_vocoder_onnx = [p for p in onnx_files if not _is_vocoder_onnx(p)]
        if voices_files and non_vocoder_onnx:
            return (
                "kokoro",
                {
                    "model": str(_select_primary_onnx(non_vocoder_onnx)),
                    "voices": str(voices_files[0]),
                    "tokens": str(tokens),
                    "lexicon": lexicon,
                    "data_dir": data_dir,
                    "dict_dir": dict_dir,
                    "rule_fsts": rule_fsts,
                    "rule_fars": rule_fars,
                },
            )

        # 2. Matcha + Vocos detection: acoustic model .onnx + vocoder .onnx (in root or parent)
        vocoders = [p for p in onnx_files if _is_vocoder_onnx(p)]
        if not vocoders and root != base and base.is_dir():
            vocoders = sorted(
                (p for p in base.glob("*.onnx") if p.is_file() and _is_vocoder_onnx(p)),
                key=lambda p: p.name.lower(),
            )
        if vocoders and non_vocoder_onnx:
            return (
                "matcha",
                {
                    "acoustic_model": str(_select_primary_onnx(non_vocoder_onnx)),
                    "vocoder": str(vocoders[0]),
                    "tokens": str(tokens),
                    "lexicon": lexicon,
                    "data_dir": data_dir,
                    "dict_dir": dict_dir,
                    "rule_fsts": rule_fsts,
                    "rule_fars": rule_fars,
                },
            )

        # 3. VITS fallback: single/primary .onnx + tokens.txt
        return (
            "vits",
            {
                "model": str(_select_primary_onnx(non_vocoder_onnx or onnx_files)),
                "tokens": str(tokens),
                "lexicon": lexicon,
                "data_dir": data_dir,
                "dict_dir": dict_dir,
                "rule_fsts": rule_fsts,
                "rule_fars": rule_fars,
            },
        )

    def _ensure_engine(self) -> Any:
        if self._engine is not None:
            return self._engine

        with self._load_lock:
            if self._engine is not None:
                return self._engine

            base = self._resolve_base_dir()
            root = self._find_model_root()
            if root is None:
                raise SherpaModelNotFoundError(
                    f"Sherpa-ONNX TTS model files not found in '{base}'. "
                    "Expected *.onnx and tokens.txt for a Matcha+Vocos, VITS, or Kokoro "
                    "offline CPU model. Switch TTS_PROVIDER=edge (free default) or install "
                    "a sherpa-onnx TTS model under SHERPA_TTS_DIR."
                )

            kind, spec = self._detect_model_spec(root, base)

            try:
                import sherpa_onnx  # type: ignore[import-untyped]
            except ImportError as exc:
                raise RuntimeError(
                    "sherpa-onnx is not installed in the active Python environment. "
                    "Install sherpa-onnx or switch TTS_PROVIDER=edge."
                ) from exc

            if kind == "kokoro":
                model_cfg = sherpa_onnx.OfflineTtsModelConfig(
                    kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(
                        model=spec["model"],
                        voices=spec["voices"],
                        tokens=spec["tokens"],
                        lexicon=spec["lexicon"],
                        data_dir=spec["data_dir"],
                        dict_dir=spec["dict_dir"],
                    ),
                    num_threads=self.num_threads,
                    debug=False,
                    provider="cpu",
                )
            elif kind == "matcha":
                model_cfg = sherpa_onnx.OfflineTtsModelConfig(
                    matcha=sherpa_onnx.OfflineTtsMatchaModelConfig(
                        acoustic_model=spec["acoustic_model"],
                        vocoder=spec["vocoder"],
                        tokens=spec["tokens"],
                        lexicon=spec["lexicon"],
                        data_dir=spec["data_dir"],
                        dict_dir=spec["dict_dir"],
                    ),
                    num_threads=self.num_threads,
                    debug=False,
                    provider="cpu",
                )
            else:
                model_cfg = sherpa_onnx.OfflineTtsModelConfig(
                    vits=sherpa_onnx.OfflineTtsVitsModelConfig(
                        model=spec["model"],
                        tokens=spec["tokens"],
                        lexicon=spec["lexicon"],
                        data_dir=spec["data_dir"],
                        dict_dir=spec["dict_dir"],
                    ),
                    num_threads=self.num_threads,
                    debug=False,
                    provider="cpu",
                )

            tts_config = sherpa_onnx.OfflineTtsConfig(
                model=model_cfg,
                rule_fsts=spec["rule_fsts"],
                rule_fars=spec["rule_fars"],
                max_num_sentences=1,
            )
            validate_fn = getattr(tts_config, "validate", None)
            if callable(validate_fn) and validate_fn() is False:
                raise RuntimeError(
                    f"Invalid Sherpa-ONNX {kind} TTS configuration detected in '{root}'. "
                    "Verify all required model, vocoder/voices, tokens, and lexicon files."
                )

            self._engine = sherpa_onnx.OfflineTts(tts_config)
            self._model_kind = kind
            return self._engine

    def _generate_sync(self, spoken: str) -> bytes:
        engine = self._ensure_engine()
        audio = engine.generate(spoken, sid=self.speaker_id, speed=self.speed)
        samples = getattr(audio, "samples", None)
        sample_rate = int(getattr(audio, "sample_rate", 0) or 0)
        if samples is None or len(samples) == 0 or sample_rate <= 0:
            raise RuntimeError("sherpa-onnx OfflineTts returned empty audio")
        return _encode_pcm16_wav(samples, sample_rate)

    async def synthesize(self, text: str) -> TTSResult:
        t0 = time.perf_counter()
        spoken = clean_text_for_voice(text)
        if not spoken:
            spoken = "好的。"
        wav_bytes = await asyncio.to_thread(self._generate_sync, spoken)
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return TTSResult(
            audio_bytes=wav_bytes,
            mime_type="audio/wav",
            latency_ms=elapsed_ms,
            provider=self.provider_name,
        )

    async def prewarm(self) -> None:
        if self._find_model_root() is None:
            return
        await asyncio.to_thread(self._ensure_engine)

    async def close(self) -> None:
        with self._load_lock:
            self._engine = None
            self._model_kind = ""


class GpuLocalTTSProvider(TTSProvider):
    """Plugin stub for local GPU neural TTS (e.g. CosyVoice / Qwen3-TTS) on RTX 5070 Ti.

    Idle-VRAM Unload Hook Design:
    - Model weights are lazy-loaded onto CUDA on the first `synthesize()` call.
    - After each synthesis completes, `_schedule_idle_unload()` resets an asyncio timer
      (default `idle_unload_seconds = 180`).
    - When the idle timer fires with no active requests, `unload_from_vram()` moves the model
      off GPU, deletes references, and calls `torch.cuda.empty_cache()` so the RTX 5070 Ti
      returns to 0 MB idle VRAM usage between conversations.
    """

    provider_name = "gpu_local"

    def __init__(
        self,
        model_id: str = "local-gpu-tts",
        device: str = "cuda:0",
        idle_unload_seconds: int = 180,
    ) -> None:
        self.model_id = model_id
        self.device = device
        self.idle_unload_seconds = idle_unload_seconds
        self._model: Any = None
        self._unload_task: asyncio.Task[None] | None = None

    def _schedule_idle_unload(self) -> None:
        """Hook: cancel previous idle timer and schedule VRAM release after `idle_unload_seconds`."""
        if self._unload_task and not self._unload_task.done():
            self._unload_task.cancel()

        async def _wait_and_unload() -> None:
            await asyncio.sleep(self.idle_unload_seconds)
            await self.unload_from_vram()

        self._unload_task = asyncio.create_task(_wait_and_unload())

    async def unload_from_vram(self) -> None:
        """Hook: release GPU weights and call torch.cuda.empty_cache()."""
        self._model = None

    async def synthesize(self, text: str) -> TTSResult:
        raise NotImplementedError(
            "GpuLocalTTSProvider is a plugin stub with idle-VRAM unload hooks. Switch "
            "TTS_PROVIDER=edge or plug in CosyVoice/Qwen3-TTS in app/services/tts/local_stubs.py."
        )

    async def close(self) -> None:
        if self._unload_task and not self._unload_task.done():
            self._unload_task.cancel()
        await self.unload_from_vram()


_VALID_TTS_PROVIDERS = frozenset(
    {"edge", "azure", "mimo", "breezeblue", "custom_http", "sherpa_onnx", "gpu_local"}
)
_ALLOWED_PERSONA_TTS_FIELDS = frozenset(
    {
        "tts_provider",
        "tts_cache_enabled",
        "sherpa_tts_dir",
        "edge_tts_voice",
        "edge_tts_rate",
        "edge_tts_proxy",
        "azure_speech_region",
        "azure_tts_voice",
        "azure_tts_rate",
        "azure_tts_format",
        "azure_tts_proxy",
        "mimo_model",
        "mimo_voice",
        "mimo_voice_design_prompt",
        "mimo_style_instructions",
        "breezeblue_voice_id",
        "breezeblue_model_id",
        "breezeblue_language",
        "breezeblue_instructions",
        "breezeblue_proxy",
        "custom_tts_url",
        "custom_tts_format",
        "custom_tts_model",
        "custom_tts_voice",
        "custom_tts_ref_audio",
        "custom_tts_extra_json",
    }
)


def resolve_persona_tts_settings(
    base_settings: Settings,
    persona_tts_override: dict[str, Any] | Any | None,
) -> Settings:
    """Return a `Settings` copy applying a persona's optional `tts_override` dict.

    Supports both compact generic keys (`provider`, `voice_id`/`voice`, `rate`,
    `model_id`/`model`, `language`/`language_code`, `instructions`, `url`,
    `format`, `ref_audio`, `extra_json`) and explicit `Settings` TTS field names.
    Never mutates `base_settings` and rejects non-TTS fields.
    """
    raw_override = persona_tts_override
    if raw_override is not None and not isinstance(raw_override, dict):
        if hasattr(raw_override, "tts_override"):
            raw_override = getattr(raw_override, "tts_override")
        else:
            raw_override = None

    if not isinstance(raw_override, dict) or not raw_override:
        return base_settings.model_copy()

    raw_override = normalize_persona_tts_override(raw_override)
    if not raw_override:
        return base_settings.model_copy()

    updates: dict[str, Any] = {}
    raw_provider = raw_override.get("provider") or raw_override.get("tts_provider")
    if isinstance(raw_provider, str) and raw_provider.strip():
        cand = raw_provider.strip().lower()
        if cand not in _VALID_TTS_PROVIDERS:
            raise ValueError(f"Unsupported persona tts_override provider: {raw_provider!r}")
        target_provider = cand
        updates["tts_provider"] = cand
    else:
        target_provider = base_settings.tts_provider

    # Compact generic override keys mapped to the active provider's settings fields
    voice_val = raw_override.get("voice_id")
    if not voice_val:
        voice_val = raw_override.get("voice")
    if isinstance(voice_val, str) and voice_val.strip():
        v = voice_val.strip()
        if target_provider == "edge":
            updates["edge_tts_voice"] = v
        elif target_provider == "azure":
            updates["azure_tts_voice"] = v
        elif target_provider == "mimo":
            updates["mimo_voice"] = v
        elif target_provider == "breezeblue":
            updates["breezeblue_voice_id"] = v
        elif target_provider == "custom_http":
            updates["custom_tts_voice"] = v

    rate_val = raw_override.get("rate")
    if isinstance(rate_val, str) and rate_val.strip():
        r = rate_val.strip()
        if target_provider == "edge":
            updates["edge_tts_rate"] = r
        elif target_provider == "azure":
            updates["azure_tts_rate"] = r

    if "instructions" in raw_override and raw_override["instructions"] is not None:
        if target_provider == "breezeblue":
            updates["breezeblue_instructions"] = str(raw_override["instructions"]).strip()
        elif target_provider == "mimo":
            updates["mimo_style_instructions"] = str(raw_override["instructions"]).strip()

    voice_design_val = raw_override.get("voice_design_prompt") or raw_override.get("voice_design")
    if isinstance(voice_design_val, str) and voice_design_val.strip() and target_provider == "mimo":
        updates["mimo_voice_design_prompt"] = voice_design_val.strip()

    model_val = raw_override.get("model_id") or raw_override.get("model")
    if isinstance(model_val, str) and model_val.strip():
        m = model_val.strip()
        if target_provider == "mimo":
            updates["mimo_model"] = m
        elif target_provider == "breezeblue":
            updates["breezeblue_model_id"] = m
        elif target_provider == "custom_http":
            updates["custom_tts_model"] = m

    lang_val = raw_override.get("language_code") or raw_override.get("language")
    if isinstance(lang_val, str) and lang_val.strip():
        if target_provider == "breezeblue":
            updates["breezeblue_language"] = lang_val.strip()

    url_val = raw_override.get("url")
    if isinstance(url_val, str) and url_val.strip() and target_provider == "custom_http":
        updates["custom_tts_url"] = url_val.strip()

    fmt_val = raw_override.get("format")
    if isinstance(fmt_val, str) and fmt_val.strip():
        f = fmt_val.strip()
        if target_provider == "custom_http":
            updates["custom_tts_format"] = f
        elif target_provider == "azure":
            updates["azure_tts_format"] = f

    ref_audio_val = raw_override.get("ref_audio")
    if isinstance(ref_audio_val, str) and ref_audio_val.strip() and target_provider == "custom_http":
        updates["custom_tts_ref_audio"] = ref_audio_val.strip()

    if "extra_json" in raw_override and raw_override["extra_json"] is not None:
        if target_provider == "custom_http":
            ej = raw_override["extra_json"]
            updates["custom_tts_extra_json"] = (
                json.dumps(ej, ensure_ascii=False, sort_keys=True)
                if isinstance(ej, dict)
                else str(ej).strip()
            )

    # Explicit Settings TTS field overrides (allowlisted only; take precedence over generic keys)
    for field_name in _ALLOWED_PERSONA_TTS_FIELDS:
        if field_name not in raw_override:
            continue
        val = raw_override[field_name]
        if val is None:
            continue
        if field_name == "tts_provider":
            cand = str(val).strip().lower()
            if cand not in _VALID_TTS_PROVIDERS:
                raise ValueError(f"Unsupported persona tts_provider: {val!r}")
            updates["tts_provider"] = cand
        elif field_name == "tts_cache_enabled":
            updates[field_name] = bool(val)
        elif field_name == "custom_tts_extra_json" and isinstance(val, dict):
            updates[field_name] = json.dumps(val, ensure_ascii=False, sort_keys=True)
        else:
            updates[field_name] = str(val).strip()

    return base_settings.model_copy(update=updates)


def build_tts_cache_salt(provider: TTSProvider, settings: Settings) -> str:
    """Build a deterministic cache-key salt from active voice/rate/format settings."""
    name = (provider.provider_name or "").strip().lower()
    if name == "edge":
        voice = (
            getattr(provider, "voice")
            if hasattr(provider, "voice")
            else getattr(settings, "edge_tts_voice", "")
        )
        rate = (
            getattr(provider, "rate")
            if hasattr(provider, "rate")
            else getattr(settings, "edge_tts_rate", "")
        )
        return f"edge|{voice}|{rate}"
    if name == "azure":
        voice = (
            getattr(provider, "voice")
            if hasattr(provider, "voice")
            else getattr(settings, "azure_tts_voice", "")
        )
        rate = (
            getattr(provider, "rate")
            if hasattr(provider, "rate")
            else getattr(settings, "azure_tts_rate", "")
        )
        fmt = (
            getattr(provider, "output_format")
            if hasattr(provider, "output_format")
            else getattr(settings, "azure_tts_format", "")
        )
        return f"azure|{voice}|{rate}|{fmt}"
    if name == "mimo":
        model = (
            getattr(provider, "model")
            if hasattr(provider, "model")
            else getattr(settings, "mimo_model", "mimo-v2.5-tts")
        )
        voice = (
            getattr(provider, "voice")
            if hasattr(provider, "voice")
            else getattr(settings, "mimo_voice", "冰糖")
        )
        voice_design = (
            getattr(provider, "voice_design_prompt")
            if hasattr(provider, "voice_design_prompt")
            else getattr(settings, "mimo_voice_design_prompt", "")
        )
        style = (
            getattr(provider, "style_instructions")
            if hasattr(provider, "style_instructions")
            else getattr(settings, "mimo_style_instructions", "")
        )
        emotion = getattr(provider, "emotion_hint", "")
        out_fmt = getattr(provider, "output_format", "mp3")
        if str(model).strip().lower() == MIMO_VOICE_DESIGN_MODEL:
            return f"mimo|{model}|design={voice_design}|style={style}|emotion={emotion}|{out_fmt}"
        return f"mimo|{model}|voice={voice}|style={style}|emotion={emotion}|{out_fmt}"
    if name == "breezeblue":
        voice_id = (
            getattr(provider, "voice_id")
            if hasattr(provider, "voice_id")
            else getattr(settings, "breezeblue_voice_id", "")
        )
        model_id = (
            getattr(provider, "model_id")
            if hasattr(provider, "model_id")
            else getattr(settings, "breezeblue_model_id", "")
        )
        lang = (
            getattr(provider, "language_code")
            if hasattr(provider, "language_code")
            else getattr(settings, "breezeblue_language", "")
        )
        instructions = (
            getattr(provider, "instructions")
            if hasattr(provider, "instructions")
            else getattr(settings, "breezeblue_instructions", "")
        )
        out_fmt = getattr(provider, "output_format", "mp3")
        return f"breezeblue|{voice_id}|{model_id}|{lang}|{out_fmt}|{instructions}"
    if name == "custom_http":
        fmt = (
            getattr(provider, "fmt")
            if hasattr(provider, "fmt")
            else getattr(settings, "custom_tts_format", "")
        )
        url = (
            getattr(provider, "url")
            if hasattr(provider, "url")
            else getattr(settings, "custom_tts_url", "")
        )
        model = (
            getattr(provider, "model")
            if hasattr(provider, "model")
            else getattr(settings, "custom_tts_model", "")
        )
        voice = (
            getattr(provider, "voice")
            if hasattr(provider, "voice")
            else getattr(settings, "custom_tts_voice", "")
        )
        ref_audio = (
            getattr(provider, "ref_audio")
            if hasattr(provider, "ref_audio")
            else getattr(settings, "custom_tts_ref_audio", "")
        )
        extra_json = (
            getattr(provider, "extra_json")
            if hasattr(provider, "extra_json")
            else getattr(settings, "custom_tts_extra_json", "")
        )
        return f"custom_http|{fmt}|{url}|{model}|{voice}|{ref_audio}|{extra_json}"
    if name == "sherpa_onnx":
        model_dir = str(
            getattr(provider, "model_dir")
            if hasattr(provider, "model_dir")
            else getattr(settings, "sherpa_tts_dir", "models/sherpa-onnx-tts")
        )
        sid = getattr(provider, "speaker_id", 0)
        speed = getattr(provider, "speed", 1.05)
        return f"sherpa_onnx|{model_dir}|sid={sid}|speed={speed}"
    detail = getattr(settings, "active_tts_detail", "")
    voice = getattr(provider, "voice", "")
    rate = getattr(provider, "rate", "")
    return f"{name}|{voice}|{rate}|{detail}"


def wrap_with_tts_cache(
    provider: TTSProvider,
    settings: Settings,
    *,
    cache_dir: Path | str | None = None,
    max_bytes: int | None = None,
    max_text_len: int | None = None,
) -> TTSProvider:
    """Wrap `provider` in `CachedTTSProvider` when `settings.tts_cache_enabled` is True."""
    if not getattr(settings, "tts_cache_enabled", False):
        return provider
    if isinstance(provider, CachedTTSProvider):
        return provider

    if cache_dir is not None:
        resolved_dir = Path(cache_dir)
    else:
        cfg_dir = getattr(settings, "tts_cache_dir", "")
        resolved_dir = Path(cfg_dir) if cfg_dir else (settings.data_path / "tts_cache")

    resolved_max_bytes = (
        int(max_bytes)
        if max_bytes is not None
        else int(getattr(settings, "tts_cache_max_bytes", 200 * 1024 * 1024))
    )
    resolved_max_text_len = (
        int(max_text_len)
        if max_text_len is not None
        else int(getattr(settings, "tts_cache_max_text_len", 160))
    )
    salt = build_tts_cache_salt(provider, settings)
    return CachedTTSProvider(
        inner=provider,
        cache_dir=resolved_dir,
        max_bytes=resolved_max_bytes,
        max_text_len=resolved_max_text_len,
        cache_key_salt=salt,
    )


def create_tts_provider(settings: Settings, *, enable_cache: bool = False) -> TTSProvider:
    """Factory creating the active TTSProvider based on runtime settings.

    Returns the unwrapped provider by default for backward compatibility with callers
    inspecting concrete provider attributes; pass `enable_cache=True` or call
    `wrap_with_tts_cache(provider, settings)` to enable disk caching.
    """
    provider: TTSProvider
    if settings.tts_provider == "edge":
        provider = EdgeTTSProvider(
            voice=settings.edge_tts_voice,
            rate=settings.edge_tts_rate,
            proxy=settings.edge_tts_proxy,
        )
    elif settings.tts_provider == "azure":
        provider = AzureTTSProvider(
            api_key=settings.azure_speech_key,
            region=settings.azure_speech_region,
            voice=settings.azure_tts_voice,
            rate=settings.azure_tts_rate,
            output_format=settings.azure_tts_format,
            proxy=settings.azure_tts_proxy,
        )
    elif settings.tts_provider == "mimo":
        provider = MiMoTTSProvider(
            api_key=settings.mimo_api_key,
            model=settings.mimo_model,
            voice=settings.mimo_voice,
            voice_design_prompt=settings.mimo_voice_design_prompt,
            style_instructions=settings.mimo_style_instructions,
        )
    elif settings.tts_provider == "breezeblue":
        provider = BreezeBlueTTSProvider(
            api_key=settings.breezeblue_api_key,
            voice_id=settings.breezeblue_voice_id,
            model_id=settings.breezeblue_model_id,
            language_code=settings.breezeblue_language,
            instructions=settings.breezeblue_instructions,
            proxy=settings.breezeblue_proxy,
        )
    elif settings.tts_provider == "custom_http":
        provider = CustomHttpTTSProvider(
            url=settings.custom_tts_url,
            fmt=settings.custom_tts_format,
            api_key=settings.custom_tts_api_key,
            model=settings.custom_tts_model,
            voice=settings.custom_tts_voice,
            ref_audio=settings.custom_tts_ref_audio,
            extra_json=settings.custom_tts_extra_json,
            language=getattr(settings, "default_language", "zh"),
        )
    elif settings.tts_provider == "sherpa_onnx":
        provider = SherpaOnnxTTSProvider(
            model_dir=getattr(settings, "sherpa_tts_dir", "models/sherpa-onnx-tts"),
        )
    elif settings.tts_provider == "gpu_local":
        provider = GpuLocalTTSProvider()
    else:
        raise ValueError(f"Unsupported tts_provider: {settings.tts_provider}")

    if enable_cache:
        return wrap_with_tts_cache(provider, settings)
    return provider
