import asyncio
import base64
import json
import socket
from types import SimpleNamespace

import iroh
import pytest

from app.link.channel import ALPN, Link
from app.link.hub import Hub


@pytest.fixture
def hub(tmp_path):
    (tmp_path / "论文.txt").write_text(
        "开头\n" + "其他\n" * 9500 + "局限性是样本量小", encoding="utf8"
    )
    return Hub(tmp_path / "state", SimpleNamespace(openai_api_key="", openai_base_url=""))


def pair(hub, peer="lan:a", roles=("read",)):
    inv = hub.invite("lan", "test", {"课题": str(hub.base.parent)}, roles)
    hub.pair(peer, inv)
    return inv


async def rpc(c, path, data):
    s = await c.open_bi()
    send = s.send()
    await send.write_all(json.dumps(dict(path=path, data=data)).encode())
    await send.finish()
    return json.loads(await asyncio.wait_for(s.recv().read_to_end(2000000), 5))


@pytest.mark.asyncio
@pytest.mark.parametrize("mode", ["lan", "p2p"])
async def test_quic(hub, mode):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.bind(("127.0.0.1", 0))
        hub.ports[mode] = sock.getsockname()[1]
    link = Link(hub, mode)
    await link.start()
    client = await iroh.Endpoint.bind(
        iroh.EndpointOptions(preset=iroh.preset_minimal(), relay_mode=iroh.RelayMode.disabled())
    )
    try:
        ticket = link.ticket(True)
        inv = hub.invite(mode, ticket, {"课题": str(hub.base.parent)}, ["read"])
        addr = iroh.EndpointTicket.from_string(ticket).endpoint_addr()
        c = await asyncio.wait_for(client.connect(addr, ALPN), 10)
        assert (await rpc(c, "/v1/plugin/capabilities", {}))["code"] == 403
        assert (await rpc(c, "/pair", inv))["code"] == 200
        assert (await rpc(c, "/pair", inv))["code"] == 403
        assert (await rpc(c, "/v1/plugin/capabilities", {}))["data"]["roles"] == ["read"]
        path = "课题/论文.txt"
        res = await rpc(c, "/download", dict(path=path, offset=2))
        assert (
            base64.b64decode(res["data"]["chunk"])
            == (hub.base.parent / "论文.txt").read_bytes()[2:]
        )
        hub.revoke(next(iter(hub.devices)))
        assert (await rpc(c, "/download", dict(path=path, offset=2)))["code"] == 403
    finally:
        await client.close()
        await link.close()


@pytest.mark.asyncio
async def test_consent(hub):
    pair(hub)

    async def call(op="read_document_summary", receiver="model", **kw):
        return await hub.handle(
            "lan:a",
            dict(
                path="/v1/plugin/tools/execute",
                data=dict(
                    tool_name=op,
                    arguments=kw or dict(path="课题/论文.txt", question="局限性"),
                    receiver=receiver,
                    session_id="test",
                ),
            ),
        )

    for bad in ["课题/../论文.txt", "课题/C:/test", "课题/a.txt:stream", "other/论文.txt"]:
        with pytest.raises(PermissionError):
            await call(path=bad, question="test")
    with pytest.raises(PermissionError):
        await call("trash_files")
    r = await call()
    path = "/v1/plugin/confirmations/" + r["confirmation_id"] + "/approve"
    with pytest.raises(PermissionError):
        await hub.handle("lan:b", dict(path=path))
    res = await hub.handle("lan:a", dict(path=path, data=dict(receiver="model")))
    assert "样本量小" in res["result"]["excerpts"]
    assert (await call())["status"] == "ok"
    assert (await call(receiver="other"))["status"] == "pending_confirmation"
    (hub.base.parent / "论文.txt").write_text("changed")
    assert (await call())["status"] == "pending_confirmation"


@pytest.mark.asyncio
async def test_jobs(hub, monkeypatch):
    pair(hub, roles=["read", "jobs"])
    monkeypatch.setattr(hub.jobs, "choices", lambda: ["codex"])
    # Hub picks its default before the stub is installed, based on the host's PATH.
    hub.default = "codex"

    async def fake(*args):
        return "测试结果"

    monkeypatch.setattr("app.link.jobs.generate", fake)
    r = await hub.handle(
        "lan:a",
        dict(
            path="/v1/plugin/tools/execute",
            data=dict(
                tool_name="submit_background_task",
                arguments=dict(paths=["课题/论文.txt"], instruction="局限性"),
            ),
        ),
    )
    assert not hub.jobs.rows
    res = await hub.handle(
        "lan:a", dict(path="/v1/plugin/confirmations/" + r["confirmation_id"] + "/approve")
    )
    jid = res["result"]["job_id"]
    await hub.jobs.live[jid]
    assert not hub.jobs.list("lan:b")
    row = hub.jobs.list("lan:a", True)[0]
    assert row["status"] == "completed" and (hub.base.parent / row["file"].split("/")[1]).exists()
    await hub.handle("lan:a", dict(path="/ack", data=dict(ids=[jid])))
    assert not hub.jobs.list("lan:a", True)


@pytest.mark.asyncio
async def test_manage_risk(hub):
    pair(hub, roles=["read", "manage"])
    folder = hub.base.parent
    (folder / "A.txt").write_text("first")
    (folder / "C.txt").write_text("old")

    async def tool(name, **args):
        return await hub.handle(
            "lan:a",
            dict(path="/v1/plugin/tools/execute", data=dict(tool_name=name, arguments=args)),
        )

    async def confirm(row, action):
        return await hub.handle(
            "lan:a", dict(path="/v1/plugin/confirmations/" + row["confirmation_id"] + "/" + action)
        )

    r = await tool("move_or_rename_file", source="课题/A.txt", destination="课题/B.txt")
    assert r["status"] == "completed"
    r = await tool("move_or_rename_file", source="课题/B.txt", destination="课题/C.txt")
    assert "覆盖" in r["summary"]
    await confirm(r, "reject")
    assert (folder / "B.txt").read_text() == "first" and (folder / "C.txt").read_text() == "old"
    r = await tool("organize_folder", folder="课题")
    assert "B.txt" in r["summary"] and not (folder / "文档").exists()
    (folder / "B.txt").write_text("edited")
    with pytest.raises(ValueError):
        await confirm(r, "approve")
    r = await tool("organize_folder", folder="课题")
    await confirm(r, "approve")
    assert (folder / "文档" / "B.txt").read_text() == "edited"
    with pytest.raises(PermissionError):
        await tool("send_file_to_phone", path="课题/key.pem")


@pytest.mark.asyncio
async def test_sync_opt_in(hub):
    from app.config import Settings

    hub.settings = Settings(_env_file=None, data_dir=str(hub.base / "data"))
    pair(hub)
    req = dict(path="/v1/sync/delta", data=dict(since_ms=0, device_id="test", changes={}))
    with pytest.raises(PermissionError):
        await hub.handle("lan:a", req)
    pair(hub, peer="lan:b", roles=["sync"])
    out = await hub.handle("lan:b", req)
    assert out["ok"] and not out["photos_allowed"] and not out["missing_visual_photos"]
    with pytest.raises(PermissionError):
        await hub.handle("lan:b", dict(path="/v1/sync/visuals/demo/photo"))


@pytest.mark.asyncio
async def test_tampered_invite_and_job_cancellation(hub, monkeypatch):
    inv = hub.invite("lan", "test", {}, [])
    with pytest.raises(PermissionError):
        hub.pair("lan:a", dict(inv, roles=["sync"]))
    with pytest.raises(PermissionError):
        hub.pair("p2p:a", inv)
    pair(hub, roles=["read", "jobs"])
    monkeypatch.setattr(hub.jobs, "choices", lambda: ["codex", "claude"])

    async def wait_forever(*args):
        await asyncio.sleep(300)

    monkeypatch.setattr("app.link.jobs.generate", wait_forever)
    args = dict(paths=["课题/论文.txt"], instruction="汇总", agent="codex")
    req = dict(
        path="/v1/plugin/tools/execute",
        data=dict(tool_name="submit_background_task", arguments=args),
    )
    r = await hub.handle("lan:a", req)
    hub.default = "claude"
    path = "/v1/plugin/confirmations/" + r["confirmation_id"] + "/approve"
    job = await hub.handle("lan:a", dict(path=path))
    jid = job["result"]["job_id"]
    assert hub.jobs.rows[jid]["agent"] == "codex"
    with pytest.raises(PermissionError):
        await hub.handle("lan:a", dict(path=path))
    with pytest.raises(PermissionError):
        hub.jobs.cancel("lan:b", jid)
    hub.jobs.cancel("lan:a", jid)
    assert hub.jobs.rows[jid]["status"] == "cancelled"


@pytest.mark.asyncio
@pytest.mark.parametrize("agent", ["codex", "claude", "agy"])
async def test_agent_input(agent, monkeypatch):
    from app.link import jobs

    captured = {}

    class Process:
        returncode = 0

        async def communicate(self, stdin):
            captured["input"] = stdin.decode()
            if agent == "agy":
                return (
                    b'{"event":"result","result":{"status":"SUCCESS","response":"report"}}\n',
                    b"",
                )
            return b"report", b""

    async def launch(*args, **opts):
        captured["argv"] = args
        assert not list(Path(opts["cwd"]).iterdir())
        return Process()

    from pathlib import Path

    monkeypatch.setattr(jobs, "executable", lambda e: e)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", launch)
    assert await jobs.generate(agent, "选中的摘录", None) == "report"
    assert "选中的摘录" in captured["input"] and "选中的摘录" not in str(captured["argv"])
    assert not any("dangerously" in a for a in captured["argv"])


@pytest.mark.asyncio
async def test_openai_contract(monkeypatch):
    from app.link import jobs
    import httpx

    def mock(request):
        assert request.url.path == "/v1/chat/completions"
        assert json.loads(request.content)["messages"][0]["content"] == "test text"
        return httpx.Response(200, json={"choices": [{"message": {"content": "report"}}]})

    original = httpx.AsyncClient
    monkeypatch.setattr(
        jobs.httpx,
        "AsyncClient",
        lambda **opts: original(transport=httpx.MockTransport(mock), **opts),
    )
    cfg = SimpleNamespace(
        openai_base_url="https://example.invalid/v1", openai_api_key="fake", openai_model="test"
    )
    assert await jobs.generate("api", "test text", cfg) == "report"
