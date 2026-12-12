"""Windows-only dashboard checks. Use temporary state and never open a network endpoint."""

import sys
from concurrent.futures import Future
from types import SimpleNamespace

import pytest

if sys.platform != "win32":
    pytest.skip("Windows desktop only", allow_module_level=True)

from app.link import desktop


@pytest.fixture
def panel(tmp_path, monkeypatch):
    monkeypatch.setattr(
        desktop,
        "Settings",
        lambda: SimpleNamespace(openai_api_key="", openai_base_url=""),
    )
    monkeypatch.setattr(desktop.Desktop, "startup_enabled", lambda self: False)
    root = desktop.tk.Tk()
    root.withdraw()
    window = desktop.Desktop(root, tmp_path / "state")
    try:
        yield window
    finally:
        window.quit()
        window.thread.join(timeout=5)
        assert not window.thread.is_alive()
        window.loop.close()


def test_permissions_and_invite_invalidation(panel, tmp_path):
    panel.generate()
    assert not panel.hub.invites
    panel.roots["demo"] = str(tmp_path / "demo")
    panel.refresh_roots()
    assert not panel.problem()
    panel.checks["read"].invoke()
    panel.checks["jobs"].invoke()
    assert panel.problem() and not panel.flags["read"].get()
    panel.checks["read"].invoke()
    panel.checks["photos"].invoke()
    assert panel.problem() and not panel.flags["sync"].get()
    panel.checks["sync"].invoke()
    assert not panel.problem()

    invite = panel.hub.invite("lan", "test", panel.roots, ["read"])
    panel.request = Future()
    panel.request.set_result((invite, None))
    panel.refresh_invite()
    assert panel.qr_data and panel.expires
    panel.modes["p2p"].invoke()
    assert panel.mode.get() == "p2p" and not panel.qr_data and not panel.expires
    panel.wait(desktop.asyncio.sleep(0)).result(2)
    assert not panel.hub.invites


def test_revoke_only_selected_peer_if_list_changes_during_confirmation(
    panel, monkeypatch
):
    panel.hub.devices = {k: dict(name=k, roots={}) for k in ["lan:first", "lan:second"]}
    panel.update_peers()
    panel.peers.selection_set(0)

    def confirm(*args):
        del panel.hub.devices["lan:first"]
        panel.update_peers()
        return True

    monkeypatch.setattr(desktop.messagebox, "askyesno", confirm)
    panel.revoke()
    panel.wait(desktop.asyncio.sleep(0)).result(2)
    assert list(panel.hub.devices) == ["lan:second"]
    assert not panel.peers.curselection()

def test_second_launch_wakes_owner_before_loading_user_state(tmp_path, monkeypatch):
    import subprocess
    from app.link.instance import single_client

    base = tmp_path / "link"
    monkeypatch.setattr(desktop, "client_base", lambda: base)
    monkeypatch.setattr(
        desktop, "Desktop", lambda *a: pytest.fail("second client started")
    )
    with single_client(base) as wake:
        assert wake and not wake()
        monkeypatch.setattr(sys, "argv", ["mirror.pyw", "--tray"])
        desktop.main()
        assert not wake()
        subprocess.run(
            [
                sys.executable,
                "-c",
                "import sys;from app.link.instance import single_client\nwith single_client(sys.argv[1]) as other: assert other is None",
                str(base),
            ],
            check=True,
            timeout=10,
        )
        assert wake() and not wake()
        assert not base.exists()
    with single_client(base) as new_owner:
        assert new_owner and not new_owner()


def test_p2p_conflict_has_port_and_allows_retry(panel, tmp_path):
    import socket

    panel.roots["demo"] = str(tmp_path)
    panel.modes["p2p"].invoke()
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as held:
        held.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        held.bind(("0.0.0.0", 0))
        port = held.getsockname()[1]
        panel.hub.ports["p2p"] = port
        panel.generate_btn.invoke()
        assert isinstance(panel.request.exception(timeout=12), OSError)
        panel.refresh_invite()
        assert str(port) in panel.status.get()
        assert panel.generate_btn.enabled and not panel.hub.invites
    panel.generate_btn.invoke()
    obj, _ = panel.request.result(timeout=20)
    panel.refresh_invite()
    assert obj["mode"] == "p2p" and panel.qr_data
    assert obj["code"] in panel.hub.invites


def test_frozen_paths_and_startup(tmp_path, monkeypatch):
    monkeypatch.setattr(desktop, "FROZEN", True)
    exe = tmp_path / "镜灵 PC" / "GlassSoul-PC.exe"
    monkeypatch.setattr(sys, "executable", str(exe))
    assert desktop.startup_command() == f'"{exe}" --tray'
    root = desktop.tk.Tk()
    root.withdraw()
    base = tmp_path / "Link"
    window = desktop.Desktop(root, base)
    try:
        assert window.hub.settings.data_path == base / "data"
    finally:
        window.quit()
