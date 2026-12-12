from __future__ import annotations

import re
import time
from urllib.parse import urlparse
from xml.sax.saxutils import escape as xml_escape

import httpx

from app.services.tts.base import TTSProvider, TTSResult, clean_text_for_voice

_AZURE_HOST_RE = re.compile(
    r"^([a-z0-9-]+)\.(?:api\.cognitive|tts\.speech)\.microsoft\.com$"
)
_REGION_SLUG_RE = re.compile(r"^[a-z0-9-]{2,32}$")
_VOICE_LANG_RE = re.compile(r"^([a-z]{2,3}-[A-Za-z]{2,4})(?:-|$)")


def normalize_azure_region(region_or_endpoint: str) -> str:
    """Normalize an Azure region name or official endpoint URL into a region slug (e.g. 'eastasia').

    Accepts forms such as:
    - 'eastasia'
    - 'East Asia'
    - 'https://eastasia.api.cognitive.microsoft.com/'
    - 'https://eastasia.tts.speech.microsoft.com/cognitiveservices/v1'
    Rejects arbitrary non-Microsoft hostnames to prevent SSRF.
    """
    raw = (region_or_endpoint or "").strip().lower()
    if not raw:
        return "eastasia"

    if "://" in raw or "/" in raw or "." in raw:
        candidate = raw if "://" in raw else f"https://{raw}"
        parsed = urlparse(candidate)
        host = (parsed.hostname or "").strip().lower()
        match = _AZURE_HOST_RE.match(host)
        if not match:
            raise ValueError(
                f"Invalid Azure Speech region or endpoint: {region_or_endpoint!r}. "
                "Use a region like 'eastasia' or an official *.microsoft.com endpoint."
            )
        return match.group(1)

    slug = re.sub(r"\s+", "", raw)
    if not _REGION_SLUG_RE.match(slug):
        raise ValueError(
            f"Invalid Azure Speech region: {region_or_endpoint!r}. "
            "Expected letters/digits/hyphens such as 'eastasia'."
        )
    return slug


def infer_voice_lang(voice: str) -> str:
    """Infer xml:lang (e.g. 'zh-CN') from an Azure Neural voice name."""
    match = _VOICE_LANG_RE.match((voice or "").strip())
    return match.group(1) if match else "zh-CN"


def infer_mime_type(output_format: str) -> str:
    fmt = (output_format or "").lower()
    if "mp3" in fmt:
        return "audio/mpeg"
    if "ogg" in fmt or "opus" in fmt:
        return "audio/ogg"
    if "riff" in fmt or "wav" in fmt:
        return "audio/wav"
    return "audio/mpeg"


def build_azure_ssml(text: str, *, voice: str, rate: str = "+5%") -> str:
    """Build XML-safe Azure Speech SSML payload."""
    lang = infer_voice_lang(voice)
    safe_lang = xml_escape(lang, {'"': "&quot;", "'": "&apos;"})
    safe_voice = xml_escape(voice.strip() or "zh-CN-XiaoxiaoNeural", {'"': "&quot;", "'": "&apos;"})
    safe_text = xml_escape(text)

    rate_clean = (rate or "").strip()
    if rate_clean and rate_clean.lower() not in ("0%", "+0%", "-0%", "default"):
        safe_rate = xml_escape(rate_clean, {'"': "&quot;", "'": "&apos;"})
        inner = f'<prosody rate="{safe_rate}">{safe_text}</prosody>'
    else:
        inner = safe_text

    return (
        f'<speak version="1.0" xml:lang="{safe_lang}">'
        f'<voice xml:lang="{safe_lang}" name="{safe_voice}">{inner}</voice>'
        f"</speak>"
    )


class AzureTTSProvider(TTSProvider):
    """Official Microsoft Azure AI Speech REST TTS provider with keep-alive pooling.

    Connects directly to `https://<region>.tts.speech.microsoft.com/cognitiveservices/v1`
    with `trust_env=False` by default so domestic calls to East Asia (Hong Kong) skip
    local proxy overhead and achieve ~300-600 ms latency.
    """

    provider_name = "azure"

    def __init__(
        self,
        api_key: str,
        region: str = "eastasia",
        voice: str = "zh-CN-XiaoxiaoNeural",
        rate: str = "+5%",
        output_format: str = "audio-24khz-48kbitrate-mono-mp3",
        proxy: str = "",
        timeout_s: float = 15.0,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self.api_key = (api_key or "").strip()
        self.region = normalize_azure_region(region)
        self.voice = (voice or "zh-CN-XiaoxiaoNeural").strip()
        self.rate = (rate or "+5%").strip()
        self.output_format = (output_format or "audio-24khz-48kbitrate-mono-mp3").strip()
        self.proxy = (proxy or "").strip()
        self.timeout_s = max(2.0, float(timeout_s))
        self._transport = transport
        self._client: httpx.AsyncClient | None = None

    @property
    def endpoint(self) -> str:
        return f"https://{self.region}.tts.speech.microsoft.com/cognitiveservices/v1"

    def _get_client(self) -> httpx.AsyncClient:
        if self._client is None or self._client.is_closed:
            kwargs: dict[str, object] = {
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
            self._client = httpx.AsyncClient(**kwargs)  # type: ignore[arg-type]
        return self._client

    async def synthesize(self, text: str) -> TTSResult:
        if not self.api_key:
            raise RuntimeError(
                "Azure Speech key is not configured (set AZURE_SPEECH_KEY in .env or dashboard)"
            )

        t0 = time.perf_counter()
        spoken = clean_text_for_voice(text)
        if not spoken:
            spoken = "好的。"

        ssml = build_azure_ssml(spoken, voice=self.voice, rate=self.rate)
        headers = {
            "Ocp-Apim-Subscription-Key": self.api_key,
            "Content-Type": "application/ssml+xml",
            "X-Microsoft-OutputFormat": self.output_format,
            "User-Agent": "XiaoLinkGateway/0.3",
        }
        payload = ssml.encode("utf-8")

        resp: httpx.Response | None = None
        last_exc: Exception | None = None
        for attempt in range(2):
            client = self._get_client()
            try:
                resp = await client.post(self.endpoint, headers=headers, content=payload)
                break
            except (httpx.RemoteProtocolError, httpx.ReadError, httpx.ConnectError) as exc:
                last_exc = exc
                # Drop potentially stale pooled connection and retry once.
                await self.close()
                if attempt == 1:
                    raise RuntimeError(f"Azure Speech transport error: {exc}") from exc

        if resp is None:
            raise RuntimeError(f"Azure Speech request failed: {last_exc}")

        if resp.status_code == 401 or resp.status_code == 403:
            raise RuntimeError(
                f"Azure Speech authentication failed (HTTP {resp.status_code}); "
                f"verify AZURE_SPEECH_KEY and region '{self.region}'."
            )
        if resp.status_code == 429:
            raise RuntimeError(
                "Azure Speech rate/quota limit reached (HTTP 429; F0 allows 20 req/min & 500k chars/month)."
            )
        if resp.status_code != 200:
            snippet = resp.text[:240].strip()
            raise RuntimeError(
                f"Azure Speech HTTP {resp.status_code} ({self.region}): {snippet or 'unknown error'}"
            )

        audio_bytes = resp.content
        if not audio_bytes:
            raise RuntimeError("Azure Speech returned empty audio payload")

        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return TTSResult(
            audio_bytes=audio_bytes,
            mime_type=infer_mime_type(self.output_format),
            latency_ms=elapsed_ms,
            provider=self.provider_name,
        )

    async def prewarm(self) -> None:
        if not self.api_key:
            return
        try:
            await self._get_client().head(self.endpoint, timeout=min(4.0, self.timeout_s))
        except httpx.HTTPError:
            pass

    async def close(self) -> None:
        client = self._client
        self._client = None
        if client is not None and not client.is_closed:
            await client.aclose()
