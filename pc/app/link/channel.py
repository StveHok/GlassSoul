"""One RPC per authenticated QUIC stream. No public HTTP gateway or API token."""

import asyncio
import errno
import ipaddress
import json
import secrets
import socket
from pathlib import Path

import iroh

ALPN = b"glasssoul/2"
LIMIT = 16 * 1024 * 1024


def local_addr(s):
    try:
        ip = ipaddress.ip_address(s.rsplit(":", 1)[0].strip("[]").split("%")[0])
        return ip.version == 4 and ip.is_private and not ip.is_link_local and not ip.is_loopback
    except ValueError:
        return False


def atomic(path: Path, data):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf8")
    temp.replace(path)


class Link:
    def __init__(self, hub, mode):
        self.hub, self.mode = hub, mode
        self.ep = None
        self.acceptor = None
        self.connections = set()
        self.gate = asyncio.Semaphore(16)

    async def start(self):
        path = self.hub.base / (self.mode + ".key")
        if not path.exists():
            with path.open("xb") as f:
                f.write(secrets.token_bytes(32))
        lan = self.mode == "lan"
        port = self.hub.ports[self.mode]
        options = iroh.EndpointOptions(
            preset=iroh.preset_minimal() if lan else iroh.preset_n0(),
            relay_mode=iroh.RelayMode.disabled() if lan else iroh.RelayMode.default_mode(),
            bind_addr=f"0.0.0.0:{port}",
            secret_key=path.read_bytes(),
            alpns=[ALPN],
        )
        try:
            self.ep = await iroh.Endpoint.bind(options)
        except Exception as error:
            # Some native binding errors have an empty message. Diagnose only on failure.
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
                try:
                    probe.bind(("0.0.0.0", port))
                except OSError as exc:
                    if isinstance(exc, PermissionError) or exc.errno in (errno.EADDRINUSE, 10048):
                        raise OSError(
                            f"UDP {port} 被占用或受限。请从系统托盘退出旧版镜灵后重试。"
                        ) from error
            raise
        self.acceptor = asyncio.create_task(self.serve())

    def ticket(self, test=False):
        addr = self.ep.addr()
        if self.mode == "lan":
            ips = [s for s in addr.direct_addresses() if local_addr(s)]
            if test:
                ips = ["127.0.0.1:" + str(self.hub.ports["lan"])]
            if not ips:
                raise ValueError("未找到局域网地址，请检查电脑网络")
            addr = iroh.EndpointAddr(addr.id(), None, ips)
        return str(iroh.EndpointTicket.from_addr(addr))

    async def serve(self):
        while incoming := await self.ep.accept_next():
            if self.mode == "lan":
                remote = await incoming.remote_addr()
                if not isinstance(remote, iroh.IncomingAddr.IP) or not (
                    local_addr(remote.addr) or remote.addr.startswith("127.0.0.1:")
                ):
                    await incoming.refuse()
                    continue
            if len(self.connections) >= 48:
                await incoming.refuse()
                continue
            task = asyncio.create_task(self.connection(incoming))
            self.connections.add(task)
            task.add_done_callback(self.connections.discard)

    async def connection(self, incoming):
        conn = None
        try:
            async with asyncio.timeout(12):
                conn = await (await incoming.accept()).connect()
            peer = self.mode + ":" + str(conn.remote_id())
            while True:
                stream = await asyncio.wait_for(conn.accept_bi(), 90)
                async with self.gate:
                    payload = await asyncio.wait_for(stream.recv().read_to_end(LIMIT), 30)
                    try:
                        req = json.loads(payload)
                        result = await self.hub.handle(peer, req)
                        reply = dict(code=200, data=result)
                    except (PermissionError, ValueError, FileNotFoundError) as ex:
                        reply = dict(
                            code=403 if isinstance(ex, PermissionError) else 400,
                            data=dict(status="denied", detail=str(ex)[:350]),
                        )
                    except Exception as ex:
                        reply = dict(code=500, data=dict(status="error", detail=type(ex).__name__))
                    out = json.dumps(reply, ensure_ascii=False).encode()
                    if len(out) > LIMIT:
                        out = b'{"code":413,"data":{"detail":"Response too large"}}'
                    send = stream.send()
                    await asyncio.wait_for(send.write_all(out), 30)
                    await send.finish()
        except (iroh.IrohError, TimeoutError, ValueError, ConnectionError, UnicodeError):
            pass
        finally:
            if conn:
                conn.close(0, b"closed")

    async def close(self):
        if self.acceptor:
            self.acceptor.cancel()
        for task in list(self.connections):
            task.cancel()
        if self.ep:
            await self.ep.close()
