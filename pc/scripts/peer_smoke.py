"""Run after building the sibling Android debug app. Uses fresh temporary endpoints."""

import asyncio, json, os, sys, tempfile
from pathlib import Path
from types import SimpleNamespace
import iroh
from app.link.channel import Link
from app.link.hub import Hub


def classpath():
    root = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    jars = [
        "computer.iroh/iroh/1.2.0",
        "org.jetbrains.kotlin/kotlin-stdlib/2.4.21",
        "org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.10.2",
        "org.json/json/20240303",
        "net.java.dev.jna/jna/5.6.0",
    ]
    paths = [next((root / name).glob("*/*.jar")) for name in jars]
    paths.append(
        Path(
            "../android/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"
        )
    )
    return os.pathsep.join(map(str, paths))


async def smoke(mode):
    with tempfile.TemporaryDirectory() as d:
        path = Path(d).resolve()
        (path / "sample.txt").write_bytes(b"abc")
        hub = Hub(path / "settings", SimpleNamespace(openai_api_key="", openai_base_url=""))
        hub.ports = {"lan": 29765, "p2p": 29766}
        link = Link(hub, mode)
        await link.start()
        try:
            if mode == "p2p":
                try:
                    await asyncio.wait_for(link.ep.online(), 12)
                except TimeoutError:
                    print("Relay not ready", flush=True)
                print("Relay ready:", bool(link.ep.addr().relay_url()), flush=True)
            ticket = link.ticket(test=True)
            if mode == "p2p" and link.ep.addr().relay_url():
                ticket = str(
                    iroh.EndpointTicket.from_addr(
                        iroh.EndpointAddr(link.ep.id(), link.ep.addr().relay_url(), [])
                    )
                )
            qr = hub.invite(mode, ticket, {"demo": str(path)}, ["read"])
            p = await asyncio.create_subprocess_exec(
                os.environ.get("JAVA", "java"),
                "-Dfile.encoding=UTF-8",
                "-cp",
                classpath(),
                "scripts/PeerSmoke.java",
                stdin=-1,
            )
            await p.communicate((json.dumps(qr) + "\n").encode())
            assert p.returncode == 0
        finally:
            await link.close()


if __name__ == "__main__":
    asyncio.run(smoke(sys.argv[1]))
