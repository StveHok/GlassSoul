from __future__ import annotations

import hashlib
import json
import logging
import os
import threading
import time
import uuid
from contextlib import suppress
from dataclasses import dataclass
from pathlib import Path

from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice

logger = logging.getLogger(__name__)


@dataclass
class _CacheEntryMeta:
    stem: str
    paths: list[Path]
    total_size: int
    mtime_ns: int


def _atomic_write_bytes(target: Path, data: bytes) -> None:
    """Atomically write bytes via a sibling temp file and `os.replace`."""
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.parent / f".{target.name}.{os.getpid()}.{uuid.uuid4().hex}.tmp"
    try:
        with open(tmp, "wb") as fh:
            fh.write(data)
            fh.flush()
        os.replace(tmp, target)
    except BaseException:
        with suppress(OSError):
            tmp.unlink(missing_ok=True)
        raise


class CachedTTSProvider(TTSProvider):
    """Universal disk-backed LRU cache decorator for any TTSProvider.

    Caches synthesized audio clips for normalized utterances up to `max_text_len`
    characters under `cache_dir` keyed by
    `sha256(f"{inner.provider_name}|{cache_key_salt}|{cleaned_text}")`.
    Cache hits return immediately with `latency_ms=0` and refresh mtime for LRU.
    """

    def __init__(
        self,
        inner: TTSProvider,
        cache_dir: Path | str,
        max_bytes: int = 200 * 1024 * 1024,
        max_text_len: int = 160,
        cache_key_salt: str = "",
    ) -> None:
        self.inner = inner
        self.cache_dir = Path(cache_dir)
        self.max_bytes = max(0, int(max_bytes))
        self.max_text_len = max(0, int(max_text_len))
        self.cache_key_salt = str(cache_key_salt or "")
        self.cache_hits: int = 0
        self.cache_misses: int = 0
        self._io_lock = threading.Lock()
        self._last_touch_ns: int = 0
        self.cache_dir.mkdir(parents=True, exist_ok=True)

    @property
    def provider_name(self) -> str:  # type: ignore[override]
        return self.inner.provider_name

    def cache_key_for(self, text: str) -> str | None:
        """Compute the sha256 cache key for `text`, or None if text bypasses cache."""
        cleaned = clean_text_for_voice(text)
        if not cleaned or self.max_text_len <= 0 or len(cleaned) > self.max_text_len:
            return None
        raw = f"{self.inner.provider_name}|{self.cache_key_salt}|{cleaned}"
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()

    def _entry_paths(self, key: str) -> tuple[Path, Path]:
        return self.cache_dir / f"{key}.bin", self.cache_dir / f"{key}.json"

    def _next_touch_ns_locked(self) -> int:
        now_ns = time.time_ns()
        if now_ns <= self._last_touch_ns:
            now_ns = self._last_touch_ns + 1_000_000  # +1 ms monotonic step
        self._last_touch_ns = now_ns
        return now_ns

    def _touch_pair_locked(self, bin_path: Path, meta_path: Path) -> None:
        ts = self._next_touch_ns_locked()
        for path in (bin_path, meta_path):
            with suppress(OSError):
                os.utime(path, ns=(ts, ts))

    def _remove_pair_locked(self, bin_path: Path, meta_path: Path) -> None:
        for path in (bin_path, meta_path):
            with suppress(OSError):
                path.unlink(missing_ok=True)

    def _try_read_cache(self, key: str) -> TTSResult | None:
        bin_path, meta_path = self._entry_paths(key)
        with self._io_lock:
            bin_exists = bin_path.is_file()
            meta_exists = meta_path.is_file()
            if not bin_exists and not meta_exists:
                return None
            if not (bin_exists and meta_exists):
                logger.warning("Removing incomplete TTS cache entry %s", key)
                self._remove_pair_locked(bin_path, meta_path)
                return None

            try:
                raw_meta = meta_path.read_text(encoding="utf-8")
                meta = json.loads(raw_meta)
                if not isinstance(meta, dict):
                    raise ValueError("Cache metadata must be a JSON object")

                mime_type = meta.get("mime_type")
                if not isinstance(mime_type, str) or not mime_type.strip():
                    raise ValueError("Cache metadata missing valid mime_type")

                expected_size = meta.get("size")
                if expected_size is not None and (
                    not isinstance(expected_size, int) or expected_size <= 0
                ):
                    raise ValueError("Cache metadata has invalid size")

                audio_bytes = bin_path.read_bytes()
                if not audio_bytes:
                    raise ValueError("Cached audio payload is empty")
                if expected_size is not None and len(audio_bytes) != expected_size:
                    raise ValueError(
                        f"Cached audio size mismatch: got {len(audio_bytes)}, expected {expected_size}"
                    )
            except (OSError, UnicodeDecodeError, json.JSONDecodeError, ValueError) as exc:
                logger.warning("Evicting corrupt TTS cache entry %s: %s", key, exc)
                self._remove_pair_locked(bin_path, meta_path)
                return None

            self._touch_pair_locked(bin_path, meta_path)
            self.cache_hits += 1
            return TTSResult(
                audio_bytes=audio_bytes,
                mime_type=mime_type.strip(),
                latency_ms=0,
                provider=self.inner.provider_name,
            )

    def _write_cache(self, key: str, result: TTSResult) -> None:
        if self.max_bytes <= 0 or not result.audio_bytes:
            return
        meta_bytes = json.dumps(
            {
                "mime_type": result.mime_type,
                "provider": result.provider or self.inner.provider_name,
                "size": len(result.audio_bytes),
            },
            ensure_ascii=False,
        ).encode("utf-8")
        entry_size = len(result.audio_bytes) + len(meta_bytes)
        if entry_size > self.max_bytes:
            return

        bin_path, meta_path = self._entry_paths(key)
        with self._io_lock:
            try:
                self.cache_dir.mkdir(parents=True, exist_ok=True)
                _atomic_write_bytes(bin_path, result.audio_bytes)
                _atomic_write_bytes(meta_path, meta_bytes)
                self._touch_pair_locked(bin_path, meta_path)
                self._evict_lru_locked(protected_key=key)
            except OSError as exc:
                logger.warning("Failed to write TTS cache entry %s: %s", key, exc)

    def _evict_lru_locked(self, *, protected_key: str) -> None:
        if not self.cache_dir.is_dir():
            return
        grouped: dict[str, list[Path]] = {}
        for item in self.cache_dir.iterdir():
            if not item.is_file():
                continue
            name = item.name
            if name.startswith(".") or name.endswith(".tmp"):
                continue
            if item.suffix not in (".bin", ".json"):
                continue
            grouped.setdefault(item.stem, []).append(item)

        entries: list[_CacheEntryMeta] = []
        total_bytes = 0
        for stem, paths in grouped.items():
            # Clean up stray half-entries that aren't the newly written pair
            suffixes = {p.suffix for p in paths}
            if stem != protected_key and suffixes != {".bin", ".json"}:
                for p in paths:
                    with suppress(OSError):
                        p.unlink(missing_ok=True)
                continue

            entry_size = 0
            mtime_ns = 0
            for p in paths:
                try:
                    st = p.stat()
                except OSError:
                    continue
                entry_size += st.st_size
                if st.st_mtime_ns > mtime_ns:
                    mtime_ns = st.st_mtime_ns
            if entry_size > 0:
                entries.append(
                    _CacheEntryMeta(
                        stem=stem,
                        paths=paths,
                        total_size=entry_size,
                        mtime_ns=mtime_ns,
                    )
                )
                total_bytes += entry_size

        if total_bytes <= self.max_bytes:
            return

        entries.sort(key=lambda e: (e.mtime_ns, e.stem))
        for entry in entries:
            if total_bytes <= self.max_bytes:
                break
            if entry.stem == protected_key:
                continue
            for p in entry.paths:
                with suppress(OSError):
                    p.unlink(missing_ok=True)
            total_bytes -= entry.total_size

    def current_cache_bytes(self) -> int:
        """Return total size in bytes of cached `.bin`/`.json` files on disk."""
        with self._io_lock:
            if not self.cache_dir.is_dir():
                return 0
            total = 0
            for item in self.cache_dir.iterdir():
                if not item.is_file():
                    continue
                if item.name.startswith(".") or item.suffix not in (".bin", ".json"):
                    continue
                with suppress(OSError):
                    total += item.stat().st_size
            return total

    async def synthesize(self, text: str) -> TTSResult:
        key = self.cache_key_for(text)
        if key is None:
            return await self.inner.synthesize(text)

        cached = self._try_read_cache(key)
        if cached is not None:
            return cached

        self.cache_misses += 1
        result = await self.inner.synthesize(text)
        self._write_cache(key, result)
        return result

    async def prewarm(self) -> None:
        await self.inner.prewarm()

    async def close(self) -> None:
        await self.inner.close()
