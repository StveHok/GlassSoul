from __future__ import annotations

import ipaddress
import secrets
import socket
from pathlib import Path
from typing import Literal

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict

BASE_DIR = Path(__file__).resolve().parent.parent


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=str(BASE_DIR / ".env"),
        env_file_encoding="utf-8",
        extra="ignore",
    )

    host: str = "127.0.0.1"
    port: int = 8765
    gateway_token: str = "change-me-strong-token"

    # Active LLM engine: "agy" (local agy ACP/CLI) | "openai_compat" (OpenAI-compatible REST)
    active_engine: Literal["agy", "openai_compat"] = "agy"

    # agy engine configuration (default: ACP with local Whisper transcription)
    agy_bin: str = "agy"
    agy_transport: Literal["acp", "cli"] = "acp"
    agy_native_audio: bool = False
    agy_prewarm_on_startup: bool = True
    agy_on_demand_standby: bool = True
    agy_idle_sleep_s: int = 900
    agy_sandbox_readonly: bool = True
    agy_model: str = "gemini-4-hydrogen-low"
    agy_effort: str = "low"
    agy_timeout_s: int = 45

    # OpenAI-compatible LLM engine & vision fallback configuration
    openai_base_url: str = "https://api.deepseek.com/v1"
    openai_api_key: str = ""
    openai_model: str = "deepseek-chat"
    openai_supports_vision: bool = False
    openai_proxy: str = ""
    openai_timeout_s: int = 45
    openai_presets_json: str = ""
    vision_fallback_engine: Literal["agy", "openai_vision"] = "agy"
    vision_fallback_mode: Literal["direct_persona", "describe_then_persona"] = "direct_persona"
    vision_openai_base_url: str = ""
    vision_openai_api_key: str = ""
    vision_openai_model: str = ""

    # Public IPv6 HTTPS edge hardening & Aliyun DDNS settings
    public_hardening: bool = True
    max_upload_bytes: int = 10 * 1024 * 1024
    public_domain: str = ""
    public_https_port: int = 18443
    aliyun_access_key_id: str = ""
    aliyun_access_key_secret: str = ""
    ddns_interval_s: int = 300
    embedded_ddns_enabled: bool = False
    mdns_enabled: bool = False

    # Local ASR configuration (faster-whisper, lazy-loaded on CPU int8)
    whisper_model: str = "small"
    whisper_device: str = "cpu"  # "cpu" (0 VRAM) or "cuda"
    whisper_compute_type: str = "int8"

    # TTS configuration (edge | azure | mimo | breezeblue | custom_http | sherpa_onnx | gpu_local)
    tts_provider: Literal[
        "edge", "azure", "mimo", "breezeblue", "custom_http", "sherpa_onnx", "gpu_local"
    ] = "edge"
    tts_cache_enabled: bool = True
    sherpa_tts_dir: str = "models/sherpa-onnx-tts"
    edge_tts_voice: str = "zh-CN-XiaoxiaoNeural"
    edge_tts_rate: str = "+5%"
    edge_tts_proxy: str = ""
    azure_speech_key: str = ""
    azure_speech_region: str = "eastasia"
    azure_tts_voice: str = "zh-CN-XiaoxiaoNeural"
    azure_tts_rate: str = "+5%"
    azure_tts_format: str = "audio-24khz-48kbitrate-mono-mp3"
    azure_tts_proxy: str = ""
    mimo_api_key: str = ""
    mimo_model: str = "mimo-v2.5-tts"
    mimo_voice: str = "冰糖"
    mimo_voice_design_prompt: str = ""
    mimo_style_instructions: str = ""
    breezeblue_api_key: str = ""
    breezeblue_voice_id: str = ""
    breezeblue_model_id: str = "breeze-tts-2"
    breezeblue_language: str = "zh"
    breezeblue_instructions: str = ""
    breezeblue_proxy: str = ""
    custom_tts_url: str = ""
    custom_tts_format: Literal[
        "openai_speech", "gptsovits", "fish_speech", "generic_json"
    ] = "openai_speech"
    custom_tts_api_key: str = ""
    custom_tts_model: str = "tts-1"
    custom_tts_voice: str = "default"
    custom_tts_ref_audio: str = ""
    custom_tts_extra_json: str = ""

    # Persona, tiered long-term memory & personal PC agent settings
    active_persona_id: str = "dafeiyu"
    memory_enabled: bool = True
    memory_auto_extract: bool = True
    pc_agent_enabled: bool = True
    pc_agent_allow_public: bool = False
    pc_agent_allowed_dirs: str = ""
    pc_agent_confirm_ttl_s: int = 120
    weather_default_city: str = ""
    web_search_tavily_key: str = ""

    # Runtime storage & limits
    data_dir: str = Field(default=str(BASE_DIR / "data"))
    pending_turn_ttl_s: int = 120
    max_history_items: int = 100
    default_language: str = "zh"
    default_instructions: str = ""

    @property
    def data_path(self) -> Path:
        p = Path(self.data_dir)
        if not p.is_absolute():
            p = BASE_DIR / p
        return p

    @property
    def active_model(self) -> str:
        if self.active_engine == "openai_compat":
            return self.openai_model
        return self.agy_model

    @property
    def active_tts_detail(self) -> str:
        if self.tts_provider == "edge":
            return self.edge_tts_voice
        if self.tts_provider == "azure":
            return f"{self.azure_tts_voice} ({self.azure_speech_region})"
        if self.tts_provider == "mimo":
            if self.mimo_model.strip().lower() == "mimo-v2.5-tts-voicedesign":
                return f"voicedesign ({self.mimo_model})"
            return f"{self.mimo_voice or '冰糖'} ({self.mimo_model})"
        if self.tts_provider == "breezeblue":
            return f"{self.breezeblue_voice_id} ({self.breezeblue_model_id})"
        if self.tts_provider == "custom_http":
            return f"{self.custom_tts_format}:{self.custom_tts_voice or self.custom_tts_model}"
        return self.tts_provider


def get_lan_ips() -> list[str]:
    """Return sorted non-loopback local IPv4 addresses, prioritizing the primary LAN interface."""
    found: list[str] = []

    # 1. Discover primary outbound interface IP without sending actual traffic.
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            primary_ip = s.getsockname()[0]
            if _is_usable_ipv4(primary_ip):
                found.append(primary_ip)
    except OSError:
        pass

    # 2. Enumerate all interface IPv4 addresses bound to hostname.
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if _is_usable_ipv4(ip) and ip not in found:
                found.append(ip)
    except OSError:
        pass

    # Prefer RFC1918 private LAN addresses (192.168.x.x, 10.x.x.x, 172.16-31.x.x) first.
    def _sort_key(ip: str) -> tuple[int, int]:
        addr = ipaddress.IPv4Address(ip)
        is_primary = 0 if (found and ip == found[0]) else 1
        if ip.startswith("192.168."):
            net_rank = 0
        elif addr.is_private:
            net_rank = 1
        else:
            net_rank = 2
        return (is_primary, net_rank)

    return sorted(found, key=_sort_key)


def _is_usable_ipv4(ip: str) -> bool:
    try:
        addr = ipaddress.IPv4Address(ip)
    except ValueError:
        return False
    return not (addr.is_loopback or addr.is_link_local or addr.is_multicast or addr.is_unspecified)


def _sanitize_env_value(value: str) -> str:
    return str(value).replace("\r", "").replace("\n", " ")


def ensure_env_file(env_path: Path | None = None) -> Path:
    """Create a .env file with a random strong gateway token if none exists yet."""
    target = env_path or (BASE_DIR / ".env")
    if target.exists():
        return target

    token = secrets.token_urlsafe(24)
    content = (
        "# Auto-generated XiaoLink Assistant configuration\n"
        "HOST=127.0.0.1\n"
        "PORT=8765\n"
        f"GATEWAY_TOKEN={token}\n\n"
        "# Active engine: agy | openai_compat\n"
        "ACTIVE_ENGINE=agy\n\n"
        "# agy ACP/CLI settings\n"
        "AGY_BIN=agy\n"
        "AGY_TRANSPORT=acp\n"
        "AGY_NATIVE_AUDIO=false\n"
        "AGY_PREWARM_ON_STARTUP=true\n"
        "AGY_ON_DEMAND_STANDBY=true\n"
        "AGY_IDLE_SLEEP_S=900\n"
        "AGY_SANDBOX_READONLY=true\n"
        "AGY_MODEL=gemini-4-hydrogen-low\n"
        "AGY_EFFORT=low\n"
        "AGY_TIMEOUT_S=45\n\n"
        "# OpenAI-compatible engine & vision fallback settings\n"
        "OPENAI_BASE_URL=https://api.deepseek.com/v1\n"
        "OPENAI_API_KEY=\n"
        "OPENAI_MODEL=deepseek-chat\n"
        "OPENAI_SUPPORTS_VISION=false\n"
        "OPENAI_PROXY=\n"
        "OPENAI_TIMEOUT_S=45\n"
        "OPENAI_PRESETS_JSON=\n"
        "VISION_FALLBACK_ENGINE=agy\n"
        "VISION_FALLBACK_MODE=direct_persona\n"
        "VISION_OPENAI_BASE_URL=\n"
        "VISION_OPENAI_API_KEY=\n"
        "VISION_OPENAI_MODEL=\n\n"
        "# Public IPv6 HTTPS edge hardening & Aliyun DDNS settings\n"
        "PUBLIC_HARDENING=true\n"
        "MAX_UPLOAD_BYTES=10485760\n"
        "PUBLIC_DOMAIN=\n"
        "PUBLIC_HTTPS_PORT=18443\n"
        "ALIYUN_ACCESS_KEY_ID=\n"
        "ALIYUN_ACCESS_KEY_SECRET=\n"
        "DDNS_INTERVAL_S=300\n"
        "EMBEDDED_DDNS_ENABLED=false\n"
        "MDNS_ENABLED=false\n\n"
        "# Local ASR settings (lazy-loaded on CPU int8, 0 VRAM at idle)\n"
        "WHISPER_MODEL=small\n"
        "WHISPER_DEVICE=cpu\n"
        "WHISPER_COMPUTE_TYPE=int8\n\n"
        "# TTS settings (edge | azure | mimo | breezeblue | custom_http | sherpa_onnx | gpu_local)\n"
        "TTS_PROVIDER=edge\n"
        "TTS_CACHE_ENABLED=true\n"
        "SHERPA_TTS_DIR=models/sherpa-onnx-tts\n"
        "EDGE_TTS_VOICE=zh-CN-XiaoxiaoNeural\n"
        "EDGE_TTS_RATE=+5%\n"
        "EDGE_TTS_PROXY=\n"
        "AZURE_SPEECH_KEY=\n"
        "AZURE_SPEECH_REGION=eastasia\n"
        "AZURE_TTS_VOICE=zh-CN-XiaoxiaoNeural\n"
        "AZURE_TTS_RATE=+5%\n"
        "AZURE_TTS_FORMAT=audio-24khz-48kbitrate-mono-mp3\n"
        "AZURE_TTS_PROXY=\n"
        "MIMO_API_KEY=\n"
        "MIMO_MODEL=mimo-v2.5-tts\n"
        "MIMO_VOICE=冰糖\n"
        "MIMO_VOICE_DESIGN_PROMPT=\n"
        "MIMO_STYLE_INSTRUCTIONS=\n"
        "BREEZEBLUE_API_KEY=\n"
        "BREEZEBLUE_VOICE_ID=\n"
        "BREEZEBLUE_MODEL_ID=breeze-tts-2\n"
        "BREEZEBLUE_LANGUAGE=zh\n"
        "BREEZEBLUE_INSTRUCTIONS=\n"
        "BREEZEBLUE_PROXY=\n"
        "CUSTOM_TTS_URL=\n"
        "CUSTOM_TTS_FORMAT=openai_speech\n"
        "CUSTOM_TTS_API_KEY=\n"
        "CUSTOM_TTS_MODEL=tts-1\n"
        "CUSTOM_TTS_VOICE=default\n"
        "CUSTOM_TTS_REF_AUDIO=\n"
        "CUSTOM_TTS_EXTRA_JSON=\n\n"
        "# Persona, tiered memory & personal PC agent settings\n"
        "ACTIVE_PERSONA_ID=dafeiyu\n"
        "MEMORY_ENABLED=true\n"
        "MEMORY_AUTO_EXTRACT=true\n"
        "PC_AGENT_ENABLED=true\n"
        "PC_AGENT_ALLOW_PUBLIC=false\n"
        "PC_AGENT_ALLOWED_DIRS=\n"
        "PC_AGENT_CONFIRM_TTL_S=120\n"
        "WEATHER_DEFAULT_CITY=\n"
        "WEB_SEARCH_TAVILY_KEY=\n"
    )
    target.write_text(content, encoding="utf-8")
    return target


def save_settings_to_env(settings: Settings, env_path: Path | None = None) -> Path:
    """Persist mutable runtime settings back into .env while preserving unknown keys."""
    target = env_path or (BASE_DIR / ".env")
    updates = {
        "ACTIVE_ENGINE": settings.active_engine,
        "AGY_TRANSPORT": settings.agy_transport,
        "AGY_NATIVE_AUDIO": "true" if settings.agy_native_audio else "false",
        "AGY_PREWARM_ON_STARTUP": "true" if settings.agy_prewarm_on_startup else "false",
        "AGY_ON_DEMAND_STANDBY": "true" if settings.agy_on_demand_standby else "false",
        "AGY_IDLE_SLEEP_S": str(settings.agy_idle_sleep_s),
        "AGY_MODEL": settings.agy_model,
        "AGY_EFFORT": settings.agy_effort,
        "OPENAI_BASE_URL": settings.openai_base_url,
        "OPENAI_API_KEY": settings.openai_api_key,
        "OPENAI_MODEL": settings.openai_model,
        "OPENAI_SUPPORTS_VISION": "true" if settings.openai_supports_vision else "false",
        "OPENAI_PROXY": settings.openai_proxy,
        "OPENAI_TIMEOUT_S": str(settings.openai_timeout_s),
        "OPENAI_PRESETS_JSON": settings.openai_presets_json,
        "VISION_FALLBACK_ENGINE": settings.vision_fallback_engine,
        "VISION_FALLBACK_MODE": settings.vision_fallback_mode,
        "VISION_OPENAI_BASE_URL": settings.vision_openai_base_url,
        "VISION_OPENAI_API_KEY": settings.vision_openai_api_key,
        "VISION_OPENAI_MODEL": settings.vision_openai_model,
        "EMBEDDED_DDNS_ENABLED": "true" if settings.embedded_ddns_enabled else "false",
        "TTS_PROVIDER": settings.tts_provider,
        "TTS_CACHE_ENABLED": "true" if settings.tts_cache_enabled else "false",
        "SHERPA_TTS_DIR": settings.sherpa_tts_dir,
        "EDGE_TTS_VOICE": settings.edge_tts_voice,
        "EDGE_TTS_RATE": settings.edge_tts_rate,
        "EDGE_TTS_PROXY": settings.edge_tts_proxy,
        "AZURE_SPEECH_KEY": settings.azure_speech_key,
        "AZURE_SPEECH_REGION": settings.azure_speech_region,
        "AZURE_TTS_VOICE": settings.azure_tts_voice,
        "AZURE_TTS_RATE": settings.azure_tts_rate,
        "AZURE_TTS_FORMAT": settings.azure_tts_format,
        "AZURE_TTS_PROXY": settings.azure_tts_proxy,
        "MIMO_API_KEY": settings.mimo_api_key,
        "MIMO_MODEL": settings.mimo_model,
        "MIMO_VOICE": settings.mimo_voice,
        "MIMO_VOICE_DESIGN_PROMPT": settings.mimo_voice_design_prompt,
        "MIMO_STYLE_INSTRUCTIONS": settings.mimo_style_instructions,
        "BREEZEBLUE_API_KEY": settings.breezeblue_api_key,
        "BREEZEBLUE_VOICE_ID": settings.breezeblue_voice_id,
        "BREEZEBLUE_MODEL_ID": settings.breezeblue_model_id,
        "BREEZEBLUE_LANGUAGE": settings.breezeblue_language,
        "BREEZEBLUE_INSTRUCTIONS": settings.breezeblue_instructions,
        "BREEZEBLUE_PROXY": settings.breezeblue_proxy,
        "CUSTOM_TTS_URL": settings.custom_tts_url,
        "CUSTOM_TTS_FORMAT": settings.custom_tts_format,
        "CUSTOM_TTS_API_KEY": settings.custom_tts_api_key,
        "CUSTOM_TTS_MODEL": settings.custom_tts_model,
        "CUSTOM_TTS_VOICE": settings.custom_tts_voice,
        "CUSTOM_TTS_REF_AUDIO": settings.custom_tts_ref_audio,
        "CUSTOM_TTS_EXTRA_JSON": settings.custom_tts_extra_json,
        "ACTIVE_PERSONA_ID": settings.active_persona_id,
        "MEMORY_ENABLED": "true" if settings.memory_enabled else "false",
        "MEMORY_AUTO_EXTRACT": "true" if settings.memory_auto_extract else "false",
        "PC_AGENT_ENABLED": "true" if settings.pc_agent_enabled else "false",
        "PC_AGENT_ALLOW_PUBLIC": "true" if settings.pc_agent_allow_public else "false",
        "PC_AGENT_ALLOWED_DIRS": settings.pc_agent_allowed_dirs,
        "PC_AGENT_CONFIRM_TTL_S": str(settings.pc_agent_confirm_ttl_s),
        "WEATHER_DEFAULT_CITY": settings.weather_default_city,
        "WEB_SEARCH_TAVILY_KEY": settings.web_search_tavily_key,
    }

    lines: list[str] = []
    seen: set[str] = set()
    if target.exists():
        for raw_line in target.read_text(encoding="utf-8").splitlines():
            stripped = raw_line.strip()
            if stripped and not stripped.startswith("#") and "=" in stripped:
                key = stripped.split("=", 1)[0].strip()
                if key in updates:
                    lines.append(f"{key}={_sanitize_env_value(updates[key])}")
                    seen.add(key)
                    continue
            lines.append(raw_line)

    for key, value in updates.items():
        if key not in seen:
            lines.append(f"{key}={_sanitize_env_value(value)}")

    target.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return target
