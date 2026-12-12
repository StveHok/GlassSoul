from __future__ import annotations

import json
import time
from typing import Any, Literal

import httpx

from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice

CustomTTSFormat = Literal["openai_speech", "gptsovits", "fish_speech", "generic_json"]

_MIME_ALIASES: dict[str, str] = {
    "audio/mp3": "audio/mpeg",
    "audio/x-mpeg": "audio/mpeg",
    "audio/x-wav": "audio/wav",
    "audio/wave": "audio/wav",
    "audio/vnd.wave": "audio/wav",
    "audio/x-flac": "audio/flac",
}


def _scrub_secret(text: str, secret: str) -> str:
    if not text or not secret:
        return text
    return text.replace(secret, "***")


def detect_audio_mime_type(
    content_type_header: str,
    audio_bytes: bytes,
    *,
    fallback: str = "audio/mpeg",
) -> str:
    """Detect returned audio MIME type from HTTP Content-Type header or magic bytes."""
    ct = (content_type_header or "").split(";")[0].strip().lower()
    if ct.startswith("audio/"):
        return _MIME_ALIASES.get(ct, ct)

    if len(audio_bytes) >= 12 and audio_bytes[:4] == b"RIFF" and audio_bytes[8:12] == b"WAVE":
        return "audio/wav"
    if audio_bytes.startswith(b"OggS"):
        return "audio/ogg"
    if audio_bytes.startswith(b"fLaC"):
        return "audio/flac"
    if audio_bytes.startswith(b"ID3") or (
        len(audio_bytes) >= 2 and audio_bytes[0] == 0xFF and (audio_bytes[1] & 0xE0) == 0xE0
    ):
        return "audio/mpeg"
    if len(audio_bytes) >= 8 and audio_bytes[4:8] == b"ftyp":
        return "audio/mp4"
    return fallback


class CustomHttpTTSProvider(TTSProvider):
    """Generic HTTP TTS provider supporting OpenAI `/v1/audio/speech`, GPT-SoVITS,
    Fish Speech, and arbitrary JSON local/self-hosted TTS services.
    """

    provider_name = "custom_http"

    def __init__(
        self,
        url: str,
        *,
        fmt: CustomTTSFormat = "openai_speech",
        api_key: str = "",
        model: str = "tts-1",
        voice: str = "default",
        ref_audio: str = "",
        extra_json: str = "",
        language: str = "zh",
        timeout_s: float = 30.0,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self.url = (url or "").strip()
        self.fmt: CustomTTSFormat = fmt
        self.api_key = (api_key or "").strip()
        self.model = (model or "tts-1").strip()
        self.voice = (voice or "default").strip()
        self.ref_audio = (ref_audio or "").strip()
        self.extra_json = (extra_json or "").strip()
        self.language = (language or "zh").strip()
        self.timeout_s = max(2.0, float(timeout_s))
        self._transport = transport
        self._client: httpx.AsyncClient | None = None

    def _resolve_endpoint(self) -> str:
        raw = self.url
        if not raw or not raw.startswith(("http://", "https://")):
            raise RuntimeError(
                "Custom HTTP TTS URL is not configured or invalid "
                "(set CUSTOM_TTS_URL to an http:// or https:// endpoint)"
            )
        if self.fmt == "openai_speech" and raw.rstrip("/").endswith("/v1"):
            return f"{raw.rstrip('/')}/audio/speech"
        return raw

    def _parse_extra_json(self) -> dict[str, Any]:
        if not self.extra_json:
            return {}
        try:
            parsed = json.loads(self.extra_json)
        except json.JSONDecodeError as exc:
            raise RuntimeError(f"Invalid CUSTOM_TTS_EXTRA_JSON: {exc}") from exc
        if not isinstance(parsed, dict):
            raise RuntimeError("CUSTOM_TTS_EXTRA_JSON must be a JSON object")
        return parsed

    def _build_payload(self, spoken: str) -> dict[str, Any]:
        extra = self._parse_extra_json()
        if self.fmt == "openai_speech":
            body: dict[str, Any] = {
                "model": self.model or "tts-1",
                "voice": self.voice or "default",
                "input": spoken,
                "response_format": "mp3",
            }
            body.update(extra)
            return body

        if self.fmt == "gptsovits":
            body = {
                "text": spoken,
                "text_lang": self.language or "zh",
                "ref_audio_path": self.ref_audio,
                "prompt_text": "",
                "prompt_lang": self.language or "zh",
            }
            body.update(extra)
            return body

        if self.fmt == "fish_speech":
            body = {
                "text": spoken,
                "format": "mp3",
            }
            if self.voice and self.voice != "default":
                body["reference_id"] = self.voice
            if self.ref_audio:
                body["reference_audio"] = self.ref_audio
            body.update(extra)
            return body

        # generic_json
        body = {"text": spoken}
        if self.voice:
            body["voice"] = self.voice
        if self.model:
            body["model"] = self.model
        if self.ref_audio:
            body["ref_audio"] = self.ref_audio
        body.update(extra)
        return body

    def _get_client(self) -> httpx.AsyncClient:
        if self._client is None or self._client.is_closed:
            kwargs: dict[str, Any] = {
                "timeout": httpx.Timeout(self.timeout_s, connect=min(8.0, self.timeout_s)),
                "trust_env": False,
                "limits": httpx.Limits(
                    max_keepalive_connections=4,
                    max_connections=8,
                    keepalive_expiry=300.0,
                ),
            }
            if self._transport is not None:
                kwargs["transport"] = self._transport
            self._client = httpx.AsyncClient(**kwargs)
        return self._client

    async def synthesize(self, text: str) -> TTSResult:
        endpoint = self._resolve_endpoint()
        t0 = time.perf_counter()

        spoken = clean_text_for_voice(text)
        if not spoken:
            spoken = "好的。"

        payload = self._build_payload(spoken)
        headers: dict[str, str] = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"

        resp: httpx.Response | None = None
        last_exc: Exception | None = None
        for attempt in range(2):
            client = self._get_client()
            try:
                resp = await client.post(endpoint, headers=headers, json=payload)
                break
            except (httpx.RemoteProtocolError, httpx.ReadError, httpx.ConnectError) as exc:
                last_exc = exc
                await self.close()
                if attempt == 1:
                    safe = _scrub_secret(str(exc), self.api_key)
                    raise RuntimeError(f"Custom HTTP TTS transport error: {safe}") from exc
            except httpx.TimeoutException as exc:
                raise RuntimeError(
                    f"Custom HTTP TTS timed out after {self.timeout_s:.1f}s"
                ) from exc
            except httpx.HTTPError as exc:
                safe = _scrub_secret(str(exc), self.api_key)
                raise RuntimeError(f"Custom HTTP TTS HTTP error: {safe}") from exc

        if resp is None:
            safe = _scrub_secret(str(last_exc), self.api_key)
            raise RuntimeError(f"Custom HTTP TTS request failed: {safe}")

        if resp.status_code in (401, 403):
            raise RuntimeError(
                f"Custom HTTP TTS authentication failed (HTTP {resp.status_code}); "
                "verify CUSTOM_TTS_API_KEY."
            )
        if resp.status_code != 200:
            snippet = _scrub_secret(resp.text[:240].strip(), self.api_key)
            raise RuntimeError(
                f"Custom HTTP TTS HTTP {resp.status_code} ({self.fmt}): {snippet or 'unknown error'}"
            )

        raw_ct = (resp.headers.get("content-type") or "").split(";")[0].strip().lower()
        if raw_ct.startswith("text/") or raw_ct == "application/json":
            snippet = _scrub_secret(resp.text[:240].strip(), self.api_key)
            raise RuntimeError(
                f"Custom HTTP TTS returned non-audio content-type '{raw_ct}': "
                f"{snippet or 'unexpected payload'}"
            )

        audio_bytes = resp.content
        if not audio_bytes:
            raise RuntimeError("Custom HTTP TTS returned empty audio payload")

        default_mime = "audio/wav" if self.fmt == "gptsovits" else "audio/mpeg"
        mime_type = detect_audio_mime_type(raw_ct, audio_bytes, fallback=default_mime)
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return TTSResult(
            audio_bytes=audio_bytes,
            mime_type=mime_type,
            latency_ms=elapsed_ms,
            provider=self.provider_name,
        )

    async def prewarm(self) -> None:
        if self.url.startswith(("http://", "https://")):
            self._get_client()

    async def close(self) -> None:
        client = self._client
        self._client = None
        if client is not None and not client.is_closed:
            await client.aclose()
