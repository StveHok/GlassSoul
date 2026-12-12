from __future__ import annotations

import base64
import binascii
import json
import time
from typing import Any
from urllib.parse import quote

import httpx

from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice

MIMO_API_URL = "https://api.xiaomimimo.com/v1/chat/completions"
MIMO_DEFAULT_MODEL = "mimo-v2.5-tts"
MIMO_VOICE_DESIGN_MODEL = "mimo-v2.5-tts-voicedesign"
MIMO_DEFAULT_VOICE = "冰糖"
MIMO_PRESET_VOICES: tuple[str, ...] = (
    "冰糖",
    "茉莉",
    "苏打",
    "白桦",
    "mimo_default",
    "Mia",
    "Chloe",
)

_MIME_BY_FORMAT: dict[str, str] = {
    "mp3": "audio/mpeg",
    "mpeg": "audio/mpeg",
    "wav": "audio/wav",
    "pcm16": "audio/pcm",
    "pcm": "audio/pcm",
    "ogg": "audio/ogg",
    "flac": "audio/flac",
}


def _scrub_secret(text: str, secret: str) -> str:
    if not text or not secret:
        return text
    cleaned = text.replace(secret, "***")
    encoded = quote(secret, safe="")
    if encoded and encoded != secret:
        cleaned = cleaned.replace(encoded, "***")
    return cleaned


def _decode_base64_chunk(chunk_b64: str, api_key: str) -> bytes:
    compact = "".join(chunk_b64.split())
    if not compact:
        return b""
    try:
        return base64.b64decode(compact, validate=True)
    except (binascii.Error, ValueError) as exc:
        safe = _scrub_secret(str(exc), api_key)
        raise RuntimeError(f"MiMo TTS returned invalid base64 audio chunk: {safe}") from exc


class MiMoTTSProvider(TTSProvider):
    """Xiaomi MiMo-V2.5-TTS provider over OpenAI-compatible SSE `/v1/chat/completions`.

    Protocol:
        POST https://api.xiaomimimo.com/v1/chat/completions
        Headers: Authorization: Bearer <mimo_api_key>, Content-Type: application/json
        Body:
            {
                "model": "mimo-v2.5-tts" | "mimo-v2.5-tts-voicedesign",
                "messages": [
                    {"role": "user", "content": "<layered voice_design + style + emotion>"},
                    {"role": "assistant", "content": "<spoken text>"}
                ],
                "audio": {"format": "mp3", "voice": "<voice>"},  # `voice` omitted for voicedesign
                "stream": true
            }
        Response: SSE stream delivering base64 chunks in `choices[0].delta.audio.data`.
    """

    provider_name = "mimo"

    def __init__(
        self,
        api_key: str,
        model: str = MIMO_DEFAULT_MODEL,
        voice: str = MIMO_DEFAULT_VOICE,
        voice_design_prompt: str = "",
        style_instructions: str = "",
        emotion_hint: str = "",
        output_format: str = "mp3",
        proxy: str = "",
        timeout_s: float = 30.0,
        api_url: str = MIMO_API_URL,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self.api_key = (api_key or "").strip()
        self.model = (model or MIMO_DEFAULT_MODEL).strip() or MIMO_DEFAULT_MODEL
        self.voice = (voice or "").strip() or MIMO_DEFAULT_VOICE
        self.voice_design_prompt = (voice_design_prompt or "").strip()
        self.style_instructions = (style_instructions or "").strip()
        self.emotion_hint = (emotion_hint or "").strip()
        self.output_format = (output_format or "mp3").strip().lower() or "mp3"
        self.proxy = (proxy or "").strip()
        self.timeout_s = max(2.0, float(timeout_s))
        self.api_url = (api_url or MIMO_API_URL).strip() or MIMO_API_URL
        self._transport = transport
        self._client: httpx.AsyncClient | None = None

    @property
    def is_voice_design(self) -> bool:
        return self.model.strip().lower() == MIMO_VOICE_DESIGN_MODEL

    def build_user_instruction(
        self,
        *,
        style_instructions: str = "",
        emotion_hint: str = "",
    ) -> str:
        """Assemble layered user instruction preserving timbre stability before style & emotion."""
        layers: list[str] = []
        if self.is_voice_design and self.voice_design_prompt:
            layers.append(f"基础音色描述：{self.voice_design_prompt}")
        eff_style = (style_instructions or "").strip() or self.style_instructions
        if eff_style:
            layers.append(f"说话风格：{eff_style}")
        eff_emotion = (emotion_hint or "").strip() or self.emotion_hint
        if eff_emotion:
            layers.append(f"当前语气情绪：{eff_emotion}")

        if not layers:
            if self.is_voice_design:
                return "基础音色描述：清晰自然的中文口语音色，语速适中，吐字清晰。"
            return "请用自然流畅的口语朗读。"
        return "\n".join(layers)

    def build_request_payload(
        self,
        spoken_text: str,
        *,
        style_instructions: str = "",
        emotion_hint: str = "",
    ) -> dict[str, Any]:
        audio_cfg: dict[str, Any] = {"format": self.output_format}
        if not self.is_voice_design:
            audio_cfg["voice"] = self.voice or MIMO_DEFAULT_VOICE

        user_content = self.build_user_instruction(
            style_instructions=style_instructions,
            emotion_hint=emotion_hint,
        )
        return {
            "model": self.model,
            "messages": [
                {"role": "user", "content": user_content},
                {"role": "assistant", "content": spoken_text},
            ],
            "audio": audio_cfg,
            "stream": True,
        }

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

    def _extract_audio_b64(self, obj: dict[str, Any]) -> str:
        err = obj.get("error")
        if err:
            if isinstance(err, dict):
                detail = str(err.get("message") or err.get("code") or err)
            else:
                detail = str(err)
            safe = _scrub_secret(detail[:240].strip(), self.api_key)
            raise RuntimeError(f"MiMo TTS error: {safe or 'unknown error'}")

        choices = obj.get("choices")
        if not isinstance(choices, list) or not choices:
            return ""
        first = choices[0]
        if not isinstance(first, dict):
            return ""

        delta = first.get("delta")
        if isinstance(delta, dict):
            audio = delta.get("audio")
            if isinstance(audio, dict):
                data = audio.get("data")
                if isinstance(data, str) and data.strip():
                    return data

        message = first.get("message")
        if isinstance(message, dict):
            audio = message.get("audio")
            if isinstance(audio, dict):
                data = audio.get("data")
                if isinstance(data, str) and data.strip():
                    return data

        return ""

    async def synthesize(
        self,
        text: str,
        *,
        emotion_hint: str = "",
        style_instructions: str = "",
    ) -> TTSResult:
        if not self.api_key:
            raise RuntimeError(
                "MiMo API key is not configured (set MIMO_API_KEY in .env or dashboard)"
            )

        t0 = time.perf_counter()
        spoken = clean_text_for_voice(text)
        if not spoken:
            spoken = "好的。"

        payload = self.build_request_payload(
            spoken,
            style_instructions=style_instructions,
            emotion_hint=emotion_hint,
        )
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
        }

        audio_buf = bytearray()
        last_exc: Exception | None = None
        completed = False

        for attempt in range(2):
            audio_buf.clear()
            client = self._get_client()
            try:
                async with client.stream(
                    "POST",
                    self.api_url,
                    headers=headers,
                    json=payload,
                ) as resp:
                    if resp.status_code in (401, 403):
                        await resp.aread()
                        raise RuntimeError(
                            f"MiMo TTS authentication failed (HTTP {resp.status_code}); "
                            "verify MIMO_API_KEY."
                        )
                    if resp.status_code == 429:
                        await resp.aread()
                        raise RuntimeError("MiMo TTS rate/quota limit reached (HTTP 429).")
                    if resp.status_code != 200:
                        await resp.aread()
                        snippet = _scrub_secret(resp.text[:240].strip(), self.api_key)
                        raise RuntimeError(
                            f"MiMo TTS HTTP {resp.status_code}: {snippet or 'unknown error'}"
                        )

                    raw_ct = (
                        (resp.headers.get("content-type") or "").split(";")[0].strip().lower()
                    )
                    if raw_ct == "text/html":
                        await resp.aread()
                        snippet = _scrub_secret(resp.text[:240].strip(), self.api_key)
                        raise RuntimeError(
                            f"MiMo TTS returned unexpected content-type 'text/html': "
                            f"{snippet or 'unexpected payload'}"
                        )
                    if raw_ct == "application/json":
                        await resp.aread()
                        try:
                            data_obj = json.loads(resp.text)
                        except json.JSONDecodeError as exc:
                            snippet = _scrub_secret(resp.text[:240].strip(), self.api_key)
                            raise RuntimeError(
                                f"MiMo TTS invalid JSON response: {snippet or 'malformed payload'}"
                            ) from exc
                        if isinstance(data_obj, dict):
                            b64_part = self._extract_audio_b64(data_obj)
                            if b64_part:
                                audio_buf.extend(_decode_base64_chunk(b64_part, self.api_key))
                    else:
                        async for raw_line in resp.aiter_lines():
                            line = raw_line.strip()
                            if not line or line.startswith(":") or not line.startswith("data:"):
                                continue
                            data_str = line[5:].strip()
                            if not data_str:
                                continue
                            if data_str == "[DONE]":
                                break
                            try:
                                chunk_obj = json.loads(data_str)
                            except json.JSONDecodeError as exc:
                                snippet = _scrub_secret(data_str[:240], self.api_key)
                                raise RuntimeError(
                                    f"MiMo TTS malformed SSE JSON chunk: {snippet}"
                                ) from exc
                            if isinstance(chunk_obj, dict):
                                b64_part = self._extract_audio_b64(chunk_obj)
                                if b64_part:
                                    audio_buf.extend(_decode_base64_chunk(b64_part, self.api_key))
                completed = True
                break
            except (httpx.RemoteProtocolError, httpx.ReadError, httpx.ConnectError) as exc:
                last_exc = exc
                await self.close()
                if attempt == 1:
                    safe = _scrub_secret(str(exc), self.api_key)
                    raise RuntimeError(f"MiMo TTS transport error: {safe}") from exc
            except httpx.TimeoutException as exc:
                raise RuntimeError(
                    f"MiMo TTS timed out after {self.timeout_s:.1f}s"
                ) from exc
            except httpx.HTTPError as exc:
                safe = _scrub_secret(str(exc), self.api_key)
                raise RuntimeError(f"MiMo TTS HTTP error: {safe}") from exc

        if not completed:
            safe = _scrub_secret(str(last_exc), self.api_key)
            raise RuntimeError(f"MiMo TTS request failed: {safe}")

        if not audio_buf:
            raise RuntimeError("MiMo TTS returned empty audio payload")

        mime_type = _MIME_BY_FORMAT.get(self.output_format, "audio/mpeg")
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return TTSResult(
            audio_bytes=bytes(audio_buf),
            mime_type=mime_type,
            latency_ms=elapsed_ms,
            provider=self.provider_name,
        )

    async def prewarm(self) -> None:
        if self.api_key:
            self._get_client()

    async def close(self) -> None:
        client = self._client
        self._client = None
        if client is not None and not client.is_closed:
            await client.aclose()
