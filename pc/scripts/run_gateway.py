#!/usr/bin/env python3
"""Launch the legacy XiaoLink HTTP gateway with startup banner, mDNS status, optional terminal QR, and Uvicorn."""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import uvicorn

from app.config import Settings, ensure_env_file, get_lan_ips
from app.services.pairing import MDNS_SERVICE_TYPE, PairingManager


def _format_pc_agent_status(s: Settings) -> str:
    if not s.pc_agent_enabled:
        return "disabled"
    lock_note = "PUBLIC UNLOCKED" if s.pc_agent_allow_public else "public locked (LAN/local only)"
    return f"enabled ({lock_note})"


def _format_memory_status(s: Settings) -> str:
    if not s.memory_enabled:
        return "disabled"
    auto = "auto-extract on" if s.memory_auto_extract else "manual only"
    return f"enabled ({auto})"


def _print_pairing_qr(pairing: PairingManager, url: str) -> None:
    try:
        chosen_url, qr_text = pairing.render_qr_terminal(url)
        print("-" * 68)
        print(f"GlassSoul Pairing QR ({chosen_url})")
        print("Legacy HTTP clients only. For GlassSoul 1.1.0 use GlassSoul-PC.bat.")
        try:
            print(qr_text, end="")
        except UnicodeEncodeError:
            print(qr_text.encode("ascii", errors="replace").decode("ascii"), end="")
        print("-" * 68)
    except Exception as exc:
        print(f"Pairing QR      : unavailable ({exc})")


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Launch the legacy XiaoLink HTTP gateway")
    parser.add_argument(
        "--qr",
        action="store_true",
        help="Always print compact terminal pairing QR code on startup",
    )
    parser.add_argument(
        "--no-qr",
        action="store_true",
        help="Suppress terminal pairing QR code on startup",
    )
    parser.add_argument(
        "--qr-url",
        default="",
        help="Override URL encoded into the terminal pairing QR (e.g. EasyTier IP http://10.144.0.2:8765)",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> None:
    args = parse_args(argv)
    env_path = ensure_env_file()
    s = Settings()
    if not s.gateway_token.strip() or s.gateway_token == "change-me-strong-token":
        raise SystemExit("Replace the GATEWAY_TOKEN placeholder in .env before starting the gateway.")
    ips = [] if s.host in ("127.0.0.1", "localhost", "::1") else get_lan_ips()
    pairing = PairingManager(s)
    mdns_status = f"enabled ({MDNS_SERVICE_TYPE}, no token in TXT)" if s.mdns_enabled else "disabled"

    print("=" * 68)
    print("Legacy XiaoLink HTTP gateway starting")
    print(f"Config file     : {env_path}")
    print(f"Device Name     : {pairing.device_name}")
    print(f"Persona         : {s.active_persona_id}")
    print(f"Engine          : {s.active_engine} ({s.active_model})")
    print(
        f"Vision Fallback : {s.vision_fallback_engine} "
        f"(mode={s.vision_fallback_mode}, primary_vision={s.openai_supports_vision if s.active_engine == 'openai_compat' else True})"
    )
    print(f"TTS             : {s.tts_provider} ({s.active_tts_detail})")
    print(f"Memory          : {_format_memory_status(s)}")
    print(f"PC Agent        : {_format_pc_agent_status(s)}")
    print(f"mDNS Discovery  : {mdns_status}")
    print(f"Web UI          : http://127.0.0.1:{s.port}/")
    for ip in ips:
        print(f"LAN URL         : http://{ip}:{s.port}")
    print("Use the GATEWAY_TOKEN in the local .env file. Do not share it.")
    print("=" * 68, flush=True)

    should_print_qr = (args.qr or bool(args.qr_url)) and not args.no_qr
    if should_print_qr:
        qr_url = args.qr_url.strip() or (f"http://{ips[0]}:{s.port}" if ips else f"http://127.0.0.1:{s.port}")
        _print_pairing_qr(pairing, qr_url)

    uvicorn.run("app.main:app", host=s.host, port=s.port)


if __name__ == "__main__":
    main()
