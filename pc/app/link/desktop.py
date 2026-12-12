"""Windows companion. Pairing secrets never go through a browser or HTTP server."""

import asyncio
import json
import os
import sys
import threading
import time
import tkinter as tk
import winreg
from pathlib import Path
from tkinter import filedialog, messagebox

import pystray
import segno
from .desktop_ui import Dashboard, AGENTS, BLUE, MUTED, icon, placeholder

from app.config import Settings
from .channel import Link, atomic
from .hub import Hub
from .instance import single_client
from .files import valid_part, _is_sensitive_root

FROZEN = getattr(sys, "frozen", False)
PROJECT = Path(sys.executable).parent if FROZEN else Path(__file__).resolve().parents[2]
START = r"Software\Microsoft\Windows\CurrentVersion\Run"


class Desktop(Dashboard):
    def __init__(self, root, base=None):
        self.root = root
        self.loop = asyncio.new_event_loop()
        self.thread = threading.Thread(target=self.loop.run_forever, daemon=True)
        self.thread.start()
        base = base or client_base()
        settings = Settings(_env_file=base / ".env", data_dir=str(base / "data")) if FROZEN else Settings()
        self.hub = Hub(base, settings)
        self.options = self.hub.base / "desktop.json"
        conf = (
            json.loads(self.options.read_text("utf8")) if self.options.exists() else {}
        )
        self.roots = conf.get("roots", {})
        self.hub.default = conf.get("agent", self.hub.default)
        self.links = {}
        self.start_lock = asyncio.Lock()
        self.mode = tk.StringVar(value="lan")
        self.status = tk.StringVar(value="选择授权目录，然后生成配对码")
        self.expires = 0
        self.last = None
        self.peer_ids = []
        self.tray = None
        self.build()
        root.protocol("WM_DELETE_WINDOW", self.hide)
        self.tick_id = root.after(500, self.tick)
        for mode in set(k.split(":")[0] for k in self.hub.devices):
            self.wait(self.ensure(mode))

    def wait(self, coro):
        return asyncio.run_coroutine_threadsafe(coro, self.loop)

    async def ensure(self, mode):
        async with self.start_lock:
            if mode not in self.links:
                link = Link(self.hub, mode)
                await link.start()
                self.links[mode] = link
            return self.links[mode]

    def save(self):
        self.hub.default = list(AGENTS)[self.agent.current()]
        self.show_agent()
        atomic(self.options, dict(roots=self.roots, agent=self.hub.default))

    def invalidate(self):
        if getattr(self, "request", None):
            self.request.cancel()
            self.request = None
        self.loop.call_soon_threadsafe(self.hub.invites.clear)
        self.expires = 0
        self.qr_data = None
        self.sync_choices()
        self.show_status(self.problem() or "配对码 5 分钟内有效，仅供本人扫码")

    def problem(self):
        roles = {key for key, flag in self.flags.items() if flag.get()}
        if not roles:
            return "请至少选择一项手机权限"
        if "photos" in roles and "sync" not in roles:
            return "照片同步需要同时选择记录同步"
        if roles & {"manage", "jobs"} and "read" not in roles:
            return "文件管理和后台任务需要读取文件权限"
        if "read" in roles and not self.roots:
            return "请先添加手机可以访问的目录"
        return ""

    def refresh_roots(self):
        selected = self.folders.curselection()
        offset = self.folders.yview()[0]
        self.folders.delete(0, "end")
        for key, path in self.roots.items():
            self.folders.insert("end", self.folder_label(key, path))
        if selected and selected[0] < len(self.roots):
            self.folders.selection_set(selected[0])
            self.folders.yview_moveto(offset)
        placeholder(self.no_roots, not self.roots)
        if hasattr(self, "peers"):
            self.selection()

    def add(self):
        chosen = filedialog.askdirectory(mustexist=True)
        if not chosen:
            return
        p = Path(chosen).resolve()
        if (
            _is_sensitive_root(p)
            or p == Path.home()
            or not valid_part(p.name)
            or p.parent == p
            or self.hub.base.is_relative_to(p)
            or p.is_relative_to(self.hub.base)
            or PROJECT.is_relative_to(p)
        ):
            return messagebox.showwarning(
                "目录范围过大", "请选择具体资料子目录，避开插件配置和密钥。"
            )
        if str(p) in self.roots.values():
            return
        key = p.name
        if key.startswith("."):
            return messagebox.showwarning("请选择资料目录", "不支持隐藏目录")
        while key in self.roots:
            key += "_"
        self.roots[key] = str(p)
        self.refresh_roots()
        self.save()
        self.invalidate()

    def remove(self):
        if not self.folders.curselection():
            return
        key = list(self.roots)[self.folders.curselection()[0]]
        if messagebox.askyesno(
            "移除授权",
            f"移除 {self.roots[key]} 的授权？\n使用该目录的设备将断开，进行中的任务也会停止。",
        ):
            for peer, dev in self.hub.devices.copy().items():
                if key in dev["roots"]:
                    self.loop.call_soon_threadsafe(self.hub.revoke, peer)
            del self.roots[key]
            self.folders.selection_clear(0, "end")
            self.refresh_roots()
            self.save()
            self.invalidate()

    def revoke(self):
        selected = self.peers.curselection()
        if not selected:
            return
        peer = self.peer_ids[selected[0]]
        device = self.hub.devices.get(peer)
        if device and messagebox.askyesno(
            "撤销设备", f"撤销「{device['name']}」的授权？该设备的后台任务也会停止。"
        ):
            self.loop.call_soon_threadsafe(self.hub.revoke, peer)

    def generate(self):
        self.invalidate()
        mode = self.mode.get()
        roles = [k for k, v in self.flags.items() if v.get()]
        roots = self.roots.copy()
        if reason := self.problem():
            self.show_status(reason, "#b65725")
            return
        self.show_status("正在建立加密连接…", BLUE, busy=True)

        async def make():
            link = await self.ensure(mode)
            if mode == "p2p" and not link.ep.addr().relay_url():
                try:
                    await asyncio.wait_for(link.ep.online(), 8)
                except TimeoutError:
                    pass
            async with self.hub.lock:
                obj = self.hub.invite(mode, link.ticket(), roots, roles)
                return obj, link.ep.addr().relay_url()

        self.request = self.wait(make())

    def tick(self):
        try:
            self.refresh_invite()
            self.update_peers()
        finally:
            self.tick_id = self.root.after(1000, self.tick)

    def refresh_invite(self):
        if getattr(self, "request", None) and self.request.done():
            future, self.request = self.request, None
            try:
                obj, relay = future.result()
                if obj["mode"] != self.mode.get() or not self.hub.invites:
                    return
                self.qr_data = segno.make(
                    json.dumps(obj, ensure_ascii=False, separators=(",", ":")),
                    error="l",
                    boost_error=False,
                    encoding="utf-8",
                    eci=True,
                )
                self.expires = self.hub.invites.get(
                    obj["code"], (None, time.monotonic())
                )[1]
                self.hint = (
                    "中继未就绪，异地可能失败"
                    if obj["mode"] == "p2p" and not relay
                    else "等待手机确认"
                )
            except Exception as ex:
                self.qr_data = None
                detail = (
                    str(ex).strip() or f"连接初始化失败（{type(ex).__name__}），请重试"
                )
                self.show_status("无法生成配对码 · " + detail[:90], "#b65725")
        if self.expires:
            left = max(0, int(self.expires - time.monotonic() + 0.999))
            if left <= 0 or not self.hub.invites:
                self.qr_data = None
                self.expires = 0
                self.show_status(
                    "配对成功" if left > 0 else "配对码已过期，请重新生成", BLUE
                )
            else:
                self.show_status(self.hint + f"  ·  {left//60}:{left%60:02d}", BLUE)

    def update_peers(self):
        devices = self.hub.devices.copy()
        rows = []
        online = 0
        for peer, d in devices.items():
            active = time.time() - self.hub.seen.get(peer, 0) < 65
            online += active
            state = "在线" if active else "离线"
            mode = "P2P" if peer.startswith("p2p:") else "局域网"
            rows.append(
                f"{state}    {d['name']}   ·   {mode}   ·   {peer.split(':')[-1][:8]}"
            )
        if self.last == rows and self.peer_ids == list(devices):
            return
        self.last = rows
        self.online.configure(
            text=f"●  {online} 台设备在线" if online else "暂无设备在线",
            fg="#157b65" if online else MUTED,
        )
        self.device_count.configure(text=str(len(rows)))
        previous = self.peers.curselection()
        selected = self.peer_ids[previous[0]] if previous else None
        self.peer_ids = list(devices)
        self.peers.delete(0, "end")
        for index, row in enumerate(rows):
            self.peers.insert("end", row)
            if row.startswith("在线"):
                self.peers.itemconfigure(index, fg="#157b65")
        if selected in self.peer_ids:
            self.peers.selection_set(self.peer_ids.index(selected))
        placeholder(self.no_peers, not rows)
        self.selection()

    def startup_enabled(self):
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, START) as k:
                return winreg.QueryValueEx(k, "GlassSoulLink")[0] == startup_command()
        except OSError:
            return False

    def startup(self):
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, START) as k:
            if self.auto.get():
                winreg.SetValueEx(
                    k,
                    "GlassSoulLink",
                    0,
                    winreg.REG_SZ,
                    startup_command(),
                )
            elif self.startup_enabled():
                winreg.DeleteValue(k, "GlassSoulLink")

    def show(self):
        self.root.deiconify()
        self.root.lift()
        self.root.focus_force()

    def hide(self):
        if self.tray:
            self.root.withdraw()
        else:
            self.quit()

    def quit(self):
        self.root.after_cancel(self.tick_id)
        self.folders.unbind("<Configure>")
        if getattr(self, "request", None):
            self.request.cancel()
        if self.tray:
            self.tray.stop()

        async def stop():
            for task in list(self.hub.jobs.live.values()):
                task.cancel()
            await asyncio.gather(
                *(link.close() for link in self.links.values()), return_exceptions=True
            )

        try:
            self.wait(stop()).result(5)
        finally:
            self.loop.call_soon_threadsafe(self.loop.stop)
            self.thread.join(timeout=2)
            if not self.thread.is_alive():
                self.loop.close()
            self.root.destroy()

    def tray_start(self):
        def show():
            self.root.after(0, self.show)

        self.tray = pystray.Icon(
            "GlassSoul",
            icon("brand", size=64),
            "镜灵 · 我的电脑",
            pystray.Menu(
                pystray.MenuItem("我的电脑", show, default=True),
                pystray.MenuItem("退出", lambda: self.root.after(0, self.quit)),
            ),
        )
        self.tray.run_detached()
        if "--tray" in sys.argv:
            self.hide()


def client_base():
    return Path(os.environ["LOCALAPPDATA"]) / "GlassSoul" / "Link"


def startup_command():
    if FROZEN:
        return f'"{sys.executable}" --tray'
    path = Path(sys.executable).with_name("pythonw.exe")
    return f'"{path}" "{PROJECT / "mirror.pyw"}" --tray'


def main():
    # Acquire before opening the store: a duplicate must not initialize jobs or keys.
    with single_client(client_base(), activate="--tray" not in sys.argv) as wake:
        if wake is None:
            return
        root = tk.Tk()
        desktop = Desktop(root)
        desktop.tray_start()

        def poll_wake():
            if wake():
                desktop.show()
            root.after(250, poll_wake)

        poll_wake()
        root.mainloop()
