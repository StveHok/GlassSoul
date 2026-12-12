from __future__ import annotations

import asyncio
import functools
import gc
import io
import os
import re
import threading
import time
import wave
from dataclasses import dataclass
from typing import Any

import numpy as np

from app.config import Settings


# Map common free-text language names (English & Chinese) to Whisper ISO language codes.
_LANGUAGE_ALIASES: dict[str, str] = {
    "chinese": "zh",
    "mandarin": "zh",
    "simplified chinese": "zh",
    "traditional chinese": "zh",
    "zh-cn": "zh",
    "zh-tw": "zh",
    "zh-hk": "zh",
    "zh-hans": "zh",
    "zh-hant": "zh",
    "中文": "zh",
    "汉语": "zh",
    "普通话": "zh",
    "简体中文": "zh",
    "中文简体": "zh",
    "繁体中文": "zh",
    "国语": "zh",
    "cantonese": "yue",
    "粤语": "yue",
    "广东话": "yue",
    "english": "en",
    "英文": "en",
    "英语": "en",
    "japanese": "ja",
    "日语": "ja",
    "日文": "ja",
    "korean": "ko",
    "韩语": "ko",
    "韩文": "ko",
    "german": "de",
    "deutsch": "de",
    "德语": "de",
    "德文": "de",
    "french": "fr",
    "français": "fr",
    "francais": "fr",
    "法语": "fr",
    "法文": "fr",
    "spanish": "es",
    "español": "es",
    "espanol": "es",
    "西班牙语": "es",
    "russian": "ru",
    "俄语": "ru",
    "italian": "it",
    "意大利语": "it",
    "portuguese": "pt",
    "葡萄牙语": "pt",
    "arabic": "ar",
    "阿拉伯语": "ar",
    "hindi": "hi",
    "印地语": "hi",
    "thai": "th",
    "泰语": "th",
    "vietnamese": "vi",
    "越南语": "vi",
    "dutch": "nl",
    "荷兰语": "nl",
    "polish": "pl",
    "波兰语": "pl",
    "turkish": "tr",
    "土耳其语": "tr",
    "indonesian": "id",
    "印尼语": "id",
    "malay": "ms",
    "马来语": "ms",
    "ukrainian": "uk",
    "乌克兰语": "uk",
}

_LOCALE_SPLIT_RE = re.compile(r"[-_]")


@functools.lru_cache(maxsize=1)
def _get_valid_whisper_codes() -> frozenset[str]:
    from faster_whisper.tokenizer import _LANGUAGE_CODES

    return frozenset(_LANGUAGE_CODES)


def normalize_whisper_language(raw: str | None) -> str | None:
    """Normalize free-text / locale language hints (e.g. 'Chinese', '中文', 'zh_CN') to a valid Whisper code.

    Returns None (Whisper auto-detect) for empty, 'auto', or unrecognized values instead of raising ValueError.
    """
    if not raw:
        return None
    cleaned = raw.strip().lower()
    if not cleaned or cleaned in ("auto", "自动", "自动检测"):
        return None

    valid_codes = _get_valid_whisper_codes()

    # 1. Exact alias match (handles full names, Chinese names, and locale aliases)
    alias_hit = _LANGUAGE_ALIASES.get(cleaned)
    if alias_hit and alias_hit in valid_codes:
        return alias_hit

    # 2. Direct valid Whisper ISO code
    if cleaned in valid_codes:
        return cleaned

    # 3. Locale style (e.g. zh_CN, en-US, zh-Hans-CN, pt_BR)
    normalized_hyphen = cleaned.replace("_", "-")
    alias_hyphen = _LANGUAGE_ALIASES.get(normalized_hyphen)
    if alias_hyphen and alias_hyphen in valid_codes:
        return alias_hyphen

    base = _LOCALE_SPLIT_RE.split(cleaned, maxsplit=1)[0]
    if base in valid_codes:
        return base
    base_alias = _LANGUAGE_ALIASES.get(base)
    if base_alias and base_alias in valid_codes:
        return base_alias

    # 4. Unrecognized free-text -> safe auto-detect instead of crashing faster-whisper
    return None


@dataclass(frozen=True)
class ASRResult:
    text: str
    language: str
    latency_ms: int


def normalize_quiet_audio(samples: np.ndarray, target_peak: float = 0.65, max_gain: float = 30.0) -> np.ndarray:
    """Boost very quiet glasses mic PCM (e.g. -45 dBFS / RMS ~180) without clipping or amplifying dead silence."""
    if samples.size == 0:
        return samples
    peak = float(np.max(np.abs(samples)))
    if peak < 0.0008 or peak >= target_peak:
        return samples
    gain = min(target_peak / peak, max_gain)
    return np.clip(samples * gain, -1.0, 1.0).astype(np.float32, copy=False)


def normalize_quiet_wav_bytes(audio_bytes: bytes, target_peak: float = 0.65, max_gain: float = 30.0) -> bytes:
    """Peak-normalize quiet 16-bit PCM WAV bytes before sending to native-audio cloud LLMs."""
    samples = decode_wav_to_float32_16k(audio_bytes)
    if samples is None or samples.size == 0:
        return audio_bytes
    boosted = normalize_quiet_audio(samples, target_peak=target_peak, max_gain=max_gain)
    if boosted is samples:
        return audio_bytes
    pcm16 = np.clip(np.round(boosted * 32767.0), -32768, 32767).astype("<i2")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(16000)
        wf.writeframes(pcm16.tobytes())
    return buf.getvalue()


def decode_wav_to_float32_16k(audio_bytes: bytes) -> np.ndarray | None:
    """Decode standard PCM WAV bytes to a mono 16kHz float32 numpy array without ffmpeg."""
    try:
        with wave.open(io.BytesIO(audio_bytes), "rb") as wf:
            channels = wf.getnchannels()
            sampwidth = wf.getsampwidth()
            framerate = wf.getframerate()
            frames = wf.readframes(wf.getnframes())
    except (wave.Error, EOFError):
        return None

    if not frames or channels <= 0 or framerate <= 0:
        return np.zeros(0, dtype=np.float32)

    if sampwidth == 2:
        samples = np.frombuffer(frames, dtype="<i2").astype(np.float32) / 32768.0
    elif sampwidth == 1:
        samples = (np.frombuffer(frames, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
    elif sampwidth == 4:
        samples = np.frombuffer(frames, dtype="<i4").astype(np.float32) / 2147483648.0
    else:
        return None

    if channels > 1:
        usable = (samples.size // channels) * channels
        samples = samples[:usable].reshape(-1, channels).mean(axis=1)

    if framerate != 16000 and samples.size > 1:
        target_len = max(1, int(round(samples.size * 16000.0 / framerate)))
        old_idx = np.linspace(0.0, samples.size - 1, num=samples.size, dtype=np.float64)
        new_idx = np.linspace(0.0, samples.size - 1, num=target_len, dtype=np.float64)
        samples = np.interp(new_idx, old_idx, samples).astype(np.float32)

    return samples.astype(np.float32, copy=False)


class FasterWhisperASR:
    """Lazy-loaded faster-whisper wrapper. Defaults to CPU int8 (0 VRAM at idle)."""

    def __init__(self, settings: Settings) -> None:
        self._settings = settings
        self._model: Any = None
        self._loaded_spec: tuple[str, str, str] | None = None
        self._lock = threading.Lock()

    @property
    def is_loaded(self) -> bool:
        return self._model is not None

    def _current_spec(self) -> tuple[str, str, str]:
        return (
            self._settings.whisper_model,
            self._settings.whisper_device,
            self._settings.whisper_compute_type,
        )

    def _get_or_load_model(self) -> Any:
        with self._lock:
            spec = self._current_spec()
            if self._model is not None and self._loaded_spec == spec:
                return self._model
            # Disable hf_xet by default so Windows VPN/proxy setups never hang downloading Whisper weights.
            os.environ.setdefault("HF_HUB_DISABLE_XET", "1")
            from faster_whisper import WhisperModel

            model_size, device, compute_type = spec
            self._model = WhisperModel(
                model_size,
                device=device,
                compute_type=compute_type,
            )
            self._loaded_spec = spec
            return self._model

    async def warmup(self) -> int:
        """Explicitly load the Whisper model into memory and return load time in ms."""
        t0 = time.perf_counter()
        await asyncio.to_thread(self._get_or_load_model)
        return int((time.perf_counter() - t0) * 1000)

    def unload(self) -> bool:
        with self._lock:
            unloaded = self._model is not None
            self._model = None
            self._loaded_spec = None
            if unloaded:
                gc.collect()
            return unloaded

    async def close(self) -> None:
        await asyncio.to_thread(self.unload)

    def _transcribe_sync(self, audio_bytes: bytes, language: str | None) -> ASRResult:
        t0 = time.perf_counter()
        if not audio_bytes:
            return ASRResult(text="", language=language or self._settings.default_language, latency_ms=0)

        audio_input: Any = decode_wav_to_float32_16k(audio_bytes)
        if audio_input is not None:
            if audio_input.size < 160:  # < 10ms of audio
                return ASRResult(text="", language=language or self._settings.default_language, latency_ms=0)
            audio_input = normalize_quiet_audio(audio_input)
        else:
            audio_input = io.BytesIO(audio_bytes)

        model = self._get_or_load_model()

        raw_lang = language if (language is not None and language.strip()) else self._settings.default_language
        lang = normalize_whisper_language(raw_lang)

        initial_prompt = "以下是普通话的句子。" if lang == "zh" else None

        segments, info = model.transcribe(
            audio_input,
            language=lang,
            beam_size=1,
            best_of=1,
            vad_filter=False,
            condition_on_previous_text=False,
            initial_prompt=initial_prompt,
        )
        parts = [seg.text.strip() for seg in segments if seg.text and seg.text.strip()]
        transcript = "".join(parts) if (lang == "zh" or (getattr(info, "language", "") == "zh")) else " ".join(parts)
        detected_lang = getattr(info, "language", None) or lang or "zh"
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return ASRResult(text=transcript.strip(), language=detected_lang, latency_ms=elapsed_ms)

    async def transcribe(self, audio_bytes: bytes, language: str | None = None) -> ASRResult:
        return await asyncio.to_thread(self._transcribe_sync, audio_bytes, language)
