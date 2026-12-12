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
