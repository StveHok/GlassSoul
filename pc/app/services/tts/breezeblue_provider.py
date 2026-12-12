from __future__ import annotations

import time
from typing import Any
from urllib.parse import quote

import httpx

from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice

_BREEZEBLUE_BASE_URL = "https://api.breeze.blue/v1/text-to-speech"


def _scrub_secret(text: str, secret: str) -> str:
    if not text or not secret:
        return text
    return text.replace(secret, "***")


class BreezeBlueTTSProvider(TTSProvider):
    """BreezeBlue Developer API TTS provider with persistent httpx connection pooling.

    Protocol:
        POST https://api.breeze.blue/v1/text-to-speech/{quote(voice_id, safe='')}?output_format=mp3
        Headers: xi-api-key, content-type: application/json
        Body: {"text": ..., "model_id": ..., "language_code": ...[, "instructions": ...]}
    """

    provider_name = "breezeblue"

    def __init__(
        self,
        api_key: str,
        voice_id: str = "",
        model_id: str = "breeze-tts-2",
        language_code: str = "zh",
        instructions: str = "",
        proxy: str = "",
        output_format: str = "mp3",
        timeout_s: float = 20.0,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self.api_key = (api_key or "").strip()
        self.voice_id = (voice_id or "").strip()
        self.model_id = (model_id or "breeze-tts-2").strip()
        self.language_code = (language_code or "zh").strip()
        self.instructions = (instructions or "").strip()
        self.proxy = (proxy or "").strip()
        self.output_format = (output_format or "mp3").strip().lower()
        self.timeout_s = max(2.0, float(timeout_s))
        self._transport = transport
        self._client: httpx.AsyncClient | None = None

    @property
    def endpoint(self) -> str:
        encoded_voice = quote(self.voice_id, safe="")
        return f"{_BREEZEBLUE_BASE_URL}/{encoded_voice}?output_format={quote(self.output_format, safe='')}"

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
            elif self.proxy:
                kwargs["proxy"] = self.proxy
            self._client = httpx.AsyncClient(**kwargs)
        return self._client

    async def synthesize(self, text: str) -> TTSResult:
        if not self.api_key:
            raise RuntimeError(
                "BreezeBlue API key is not configured (set BREEZEBLUE_API_KEY in .env or dashboard)"
            )
        if not self.voice_id:
            raise RuntimeError(
                "BreezeBlue voice_id is not configured (set BREEZEBLUE_VOICE_ID in .env or dashboard)"
            )

        t0 = time.perf_counter()
        spoken = clean_text_for_voice(text)
        if not spoken:
            spoken = "好的。"

        body: dict[str, Any] = {
            "text": spoken,
            "model_id": self.model_id,
            "language_code": self.language_code,
        }
        if self.instructions:
            body["instructions"] = self.instructions

        headers = {
            "xi-api-key": self.api_key,
            "content-type": "application/json",
        }

        resp: httpx.Response | None = None
        last_exc: Exception | None = None
        for attempt in range(2):
            client = self._get_client()
            try:
                resp = await client.post(self.endpoint, headers=headers, json=body)
                break
            except (httpx.RemoteProtocolError, httpx.ReadError, httpx.ConnectError) as exc:
                last_exc = exc
                await self.close()
                if attempt == 1:
                    safe = _scrub_secret(str(exc), self.api_key)
                    raise RuntimeError(f"BreezeBlue TTS transport error: {safe}") from exc
            except httpx.TimeoutException as exc:
                raise RuntimeError(
                    f"BreezeBlue TTS timed out after {self.timeout_s:.1f}s"
                ) from exc
            except httpx.HTTPError as exc:
                safe = _scrub_secret(str(exc), self.api_key)
                raise RuntimeError(f"BreezeBlue TTS HTTP error: {safe}") from exc

        if resp is None:
            safe = _scrub_secret(str(last_exc), self.api_key)
            raise RuntimeError(f"BreezeBlue TTS request failed: {safe}")

        if resp.status_code in (401, 403):
            raise RuntimeError(
                f"BreezeBlue TTS authentication failed (HTTP {resp.status_code}); "
                "verify BREEZEBLUE_API_KEY."
            )
        if resp.status_code == 429:
            raise RuntimeError("BreezeBlue TTS rate/quota limit reached (HTTP 429).")
        if resp.status_code != 200:
            snippet = _scrub_secret(resp.text[:240].strip(), self.api_key)
            raise RuntimeError(
                f"BreezeBlue TTS HTTP {resp.status_code}: {snippet or 'unknown error'}"
            )

        raw_ct = (resp.headers.get("content-type") or "").split(";")[0].strip().lower()
        if not raw_ct.startswith("audio/"):
            snippet = _scrub_secret(resp.text[:240].strip(), self.api_key)
            raise RuntimeError(
                f"BreezeBlue TTS returned non-audio content-type '{raw_ct or 'missing'}': "
                f"{snippet or 'unexpected payload'}"
            )

        audio_bytes = resp.content
        if not audio_bytes:
            raise RuntimeError("BreezeBlue TTS returned empty audio payload")

        mime_type = "audio/mpeg" if raw_ct == "audio/mp3" else raw_ct
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return TTSResult(
            audio_bytes=audio_bytes,
            mime_type=mime_type,
            latency_ms=elapsed_ms,
            provider=self.provider_name,
        )

    async def prewarm(self) -> None:
        if self.api_key and self.voice_id:
            self._get_client()

    async def close(self) -> None:
        client = self._client
        self._client = None
        if client is not None and not client.is_closed:
            await client.aclose()
