"""Validate both modes on a disposable Android emulator with the matching test APK installed."""
import asyncio
import base64
import json
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace

import iroh

from app.link.channel import Link
from app.link.hub import Hub


async def run(serial, mode):
    assert serial.startswith("emulator-")
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp).resolve()
        folder = root / "demo"
        folder.mkdir()
        (folder / "sample.txt").write_bytes(b"abcdefgh" * 80000)
        h = Hub(root / "link", SimpleNamespace(openai_api_key="", openai_base_url=""))
        h.ports = {"lan": 29765, "p2p": 29766}
        link = Link(h, mode)
        await link.start()
        try:
            if mode == "lan":
                addr = iroh.EndpointAddr(link.ep.id(), None, ["10.0.2.2:29765"])
            else:
                await asyncio.wait_for(link.ep.online(), 20)
                relay = link.ep.addr().relay_url()
                assert relay
                addr = iroh.EndpointAddr(link.ep.id(), relay, [])
            ticket = str(iroh.EndpointTicket.from_addr(addr))
            qr = h.invite(mode, ticket, {"demo": str(folder)}, ["read"])
            value = base64.urlsafe_b64encode(json.dumps(qr).encode()).decode()
            process = await asyncio.create_subprocess_exec(
                os.environ.get("ADB","adb"), "-s", serial, "shell", "am", "instrument", "-w",
                "-e", "invite", value, "-e", "class",
                "wtf.mahdi.glassesconnect.soul.pc.PeerPairingTest",
                "com.glasssoul.app.test/androidx.test.runner.AndroidJUnitRunner",
                stdout=-1,stderr=-2)
            out, _ = await asyncio.wait_for(process.communicate(), 90)
            print(mode, out.decode(errors="replace").replace(value, "[test]")[:1900])
            assert b"OK (1 test)" in out and not h.devices and not h.invites
        finally:
            await link.close()


if __name__ == "__main__":
    asyncio.run(run(sys.argv[1],sys.argv[2]))
