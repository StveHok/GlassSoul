"""Windows controls for the GlassSoul pairing dashboard."""

from pathlib import Path
import tkinter as tk
from tkinter import ttk
from tkinter.font import Font

from PIL import Image, ImageDraw, ImageTk

INK = "#172e52"
MUTED = "#586f91"
BLUE = "#2864db"
PALE = "#e9f1ff"
PAPER = "#eef4fc"
WELL = "#f4f8fe"
WHITE = "#ffffff"
BORDER = "#d8e4f5"
AGENTS = {
    "api": "自定义 API",
    "codex": "Codex",
    "agy": "Antigravity",
    "claude": "Claude Code",
}
ROLES = {
    "read": "读取文件",
    "manage": "文件管理",
    "jobs": "后台任务",
    "sync": "记录同步",
    "photos": "照片同步",
}
MODES = {"lan": "局域网", "p2p": "P2P 异地"}


def font(size, bold=False):
    return ("Microsoft YaHei UI", -size, "bold" if bold else "normal")


def icon(kind, color=BLUE, size=20):
    """Rasterize small line icons at 4x for crisp Windows edges."""
    im = Image.new("RGBA", (96, 96))
    draw = ImageDraw.Draw(im)

    def line(*points):
        draw.line(tuple(i * 4 for i in points), fill=color, width=7, joint="curve")

    def box(x, y, r, b, rad=2, fill=None):
        draw.rounded_rectangle(
            (x * 4, y * 4, r * 4, b * 4), rad * 4, outline=color, width=7, fill=fill
        )

    if kind == "brand":
        draw.rounded_rectangle((0, 0, 95, 95), 29, fill=BLUE)
        draw.ellipse((15, 37, 73, 73), fill="white")
        draw.polygon(
            [(52, 52), (67, 45), (63, 24), (75, 32), (89, 28), (80, 45), (70, 59)],
            fill="white",
        )
        draw.ellipse((27, 48, 34, 55), fill=BLUE)
        draw.ellipse((26, 24, 34, 32), fill="#a0e4ff")
        draw.ellipse((38, 15, 49, 26), fill="white")
    elif kind == "folder":
        line(
            2,
            9,
            2,
            6,
            4,
            4,
            10,
            4,
            13,
            7,
            20,
            7,
            22,
            9,
            22,
            18,
            20,
            20,
            4,
            20,
            2,
            18,
            2,
            9,
            22,
            9,
        )
    elif kind == "phone":
        box(5, 2, 19, 22, 3)
        line(10, 18, 14, 18)
    elif kind == "devices":
        box(2, 4, 17, 16)
        line(5, 20, 12, 20)
        line(9, 16, 9, 20)
        box(14, 9, 22, 21, 2, WHITE)
    elif kind == "shield":
        line(12, 2, 21, 6, 20, 14, 17, 19, 12, 22, 7, 19, 4, 14, 3, 6, 12, 2)
        line(8, 11, 11, 14, 16, 9)
    elif kind == "plus":
        line(12, 4, 12, 20)
        line(4, 12, 20, 12)
    elif kind == "qr":
        for x, y in ((3, 3), (14, 3), (3, 14)):
            box(x, y, x + 7, y + 7, 1)
        line(14, 13, 14, 17, 18, 17, 18, 21)
        line(21, 13, 21, 16)
        line(13, 21, 15, 21)
    elif kind == "lan":
        for n in (0, 4, 8):
            draw.arc(
                (4 * n, 4 * (4 + n), 96 - 4 * n, 96 + 4 * (4 - n)),
                222,
                318,
                fill=color,
                width=7,
            )
        draw.ellipse((41, 70, 55, 84), fill=color)
    elif kind == "p2p":
        draw.ellipse((7, 7, 89, 89), outline=color, width=7)
        draw.ellipse((29, 7, 67, 89), outline=color, width=6)
        line(2, 12, 22, 12)
    elif kind in ("checked", "unchecked"):
        box(2, 2, 22, 22, 5, BLUE if kind == "checked" else WHITE)
        if kind == "checked":
            draw.line((24, 47, 42, 64, 72, 33), fill=WHITE, width=9, joint="curve")
    return im.resize((size, size), Image.Resampling.LANCZOS)


class Surface(tk.Canvas):
    """Rounded frame painted on resize, with a normal Tk layout inside."""

    def __init__(self, parent, fill=WHITE, radius=18, pad=0, **kw):
        super().__init__(parent, bg=parent["bg"], bd=0, highlightthickness=0, **kw)
        self.radius = radius
        self.inner = tk.Frame(self, bg=fill)
        self.inner.place(
            x=pad, y=pad, relwidth=1, relheight=1, width=-2 * pad, height=-2 * pad
        )
        self.bind("<Configure>", lambda _: self.paint(fill), add="+")

    def paint(self, color, outline=None):
        w, h = self.winfo_width(), self.winfo_height()
        if min(w, h) < 2:
            return
        canvas = Image.new("RGB", (w * 2, h * 2), self["bg"])
        ImageDraw.Draw(canvas).rounded_rectangle(
            (0, 0, w * 2 - 1, h * 2 - 1),
            self.radius * 2,
            fill=color,
            outline=outline,
            width=2,
        )
        self.photo = ImageTk.PhotoImage(canvas.resize((w, h), Image.Resampling.LANCZOS))
        self.delete("surface")
        self.create_image(0, 0, anchor="nw", image=self.photo, tags="surface")
        self.inner.configure(bg=color)


class Action(Surface):
    def __init__(
        self, parent, title, command, kind="light", glyph=None, width=110, height=36
    ):
        super().__init__(parent, width=width, height=height, radius=11, takefocus=True)
        self.inner.place_forget()
        self.glyph = glyph
        self.title = title
        self.command = command
        self.kind = kind
        self.hover = False
        self.enabled = True
        self.bind("<Configure>", self.render)
        self.bind("<Enter>", lambda e: self.over(True))
        self.bind("<Leave>", lambda e: self.over(False))
        for key in ("<FocusIn>", "<FocusOut>"):
            self.bind(key, self.render)
        for key in ("<Return>", "<space>", "<ButtonRelease-1>"):
            self.bind(key, self.invoke)

    def invoke(self, event=None):
        if (
            event is not None
            and event.num == 1
            and not (
                0 <= event.x < self.winfo_width() and 0 <= event.y < self.winfo_height()
            )
        ):
            return
        if self.enabled:
            self.command()

    def over(self, on):
        self.hover = on
        self.render()

    def render(self, event=None):
        bg, hot, fg = {
            "primary": (BLUE, "#1852c6", WHITE),
            "light": (PALE, "#dceaff", BLUE),
            "quiet": (WHITE, WELL, MUTED),
            "danger": (WHITE, "#fff0f0", "#bc4353"),
            "choice": (WELL, PALE, MUTED),
            "selected": (PALE, "#dbeaff", BLUE),
            "segment": (WHITE, WHITE, BLUE),
            "plain": (self["bg"], PALE, MUTED),
        }[self.kind]
        if not self.enabled:
            bg, fg = self["bg"], "#94a6be"
        elif self.hover:
            bg = hot
        self.configure(cursor="hand2" if self.enabled else "arrow")
        self.delete("all")
        self.paint(bg, BLUE if self.tk.call("focus") == str(self) else None)
        big = self.kind == "primary"
        x, y = self.winfo_width() / 2, self.winfo_height() / 2
        f = font(
            16 if big else 14, self.kind in ("primary", "segment", "selected", "light")
        )
        text = self.create_text(
            x + (13 if self.glyph else 0), y, text=self.title, font=f, fill=fg
        )
        if self.glyph:
            tint = (
                "#a7bbd6"
                if self.glyph == "unchecked"
                else (BLUE if self.glyph == "checked" else fg)
            )
            self.symbol = ImageTk.PhotoImage(icon(self.glyph, tint, 20 if big else 17))
            self.create_image(self.bbox(text)[0] - 15, y, image=self.symbol)


def label(parent, text, size=14, color=INK, bold=False, **kw):
    return tk.Label(
        parent,
        text=text,
        bg=parent["bg"],
        fg=color,
        bd=0,
        padx=0,
        pady=0,
        font=font(size, bold),
        **kw,
    )


def title(parent, glyph, text):
    row = tk.Frame(parent, bg=WHITE, height=36)
    row.pack(fill="x")
    row.pack_propagate(False)
    mark = label(row, "")
    mark.photo = ImageTk.PhotoImage(icon(glyph, size=23))
    mark.config(image=mark.photo)
    mark.pack(side="left", padx=(0, 9))
    label(row, text, 18, bold=True).pack(side="left")
    return row


def list_field(parent, empty):
    well = Surface(parent, fill=WELL, radius=11, pad=7, height=55, width=200)
    well.pack(fill="both", expand=True, pady=(10, 0))
    items = tk.Listbox(
        well.inner,
        height=2,
        width=10,
        bg=WELL,
        bd=0,
        highlightthickness=0,
        selectforeground=INK,
        selectbackground="#dceaff",
        activestyle="none",
        exportselection=False,
        font=font(14),
        fg=INK,
    )
    scroll = ttk.Scrollbar(well.inner, orient="vertical", command=items.yview)

    def show_scroll(a, b):
        scroll.set(a, b)
        if float(a) > 0 or float(b) < 1:
            scroll.pack(side="right", fill="y", before=items)
        else:
            scroll.pack_forget()

    items.config(yscrollcommand=show_scroll)
    items.pack(fill="both", expand=True, padx=5)
    placeholder = label(items, empty, 14, MUTED)
    return items, placeholder


def placeholder(widget, visible):
    if visible:
        widget.place(relx=0.5, rely=0.5, anchor="center")
    else:
        widget.place_forget()


def setup(root):
    root.title("镜灵  ·  我的电脑")
    root.configure(bg=PAPER)
    root.minsize(924, 650)
    root.geometry(f"1040x{min(756,max(650,root.winfo_screenheight()-100))}")
    root.option_add("*Font", font(14))
    root.option_add("*TCombobox*Listbox.font", font(14))
    style = ttk.Style(root)
    style.theme_use("clam")
    style.configure(
        "TCombobox",
        fieldbackground=WELL,
        background=WELL,
        bordercolor=BORDER,
        arrowcolor=BLUE,
        foreground=INK,
        padding=6,
        lightcolor=WELL,
        darkcolor=WELL,
    )
    style.map(
        "TCombobox",
        fieldbackground=[("readonly", WELL)],
        foreground=[("readonly", INK)],
        selectbackground=[("readonly", WELL)],
        selectforeground=[("readonly", INK)],
    )
    style.configure(
        "Vertical.TScrollbar",
        background=BORDER,
        troughcolor=WELL,
        borderwidth=0,
        arrowsize=11,
    )


class Dashboard:
    def build(self):
        root = self.root
        setup(root)
        self.logo = ImageTk.PhotoImage(icon("brand", size=44))
        root.iconphoto(True, self.logo)
        header = tk.Frame(root, bg=PAPER, height=82)
        header.pack(fill="x", padx=28)
        header.pack_propagate(False)
        label(header, "", image=self.logo).pack(side="left")
        label(header, "镜灵", 25, bold=True).pack(side="left", padx=(12, 8))
        label(header, "GlassSoul", 16, BLUE, True).pack(side="left")
        tk.Frame(header, bg="#c9d8ed", width=1, height=21).pack(side="left", padx=18)
        label(header, "我的电脑", 17, MUTED).pack(side="left")
        self.auto = tk.BooleanVar(value=self.startup_enabled())
        self.start_check = Action(
            header, "登录后启动", self.toggle_start, "plain", width=126
        )
        self.start_check.pack(side="right")
        self.draw_start()
        self.online = label(header, "", 14, MUTED)
        self.online.pack(side="right", padx=(0, 16))

        body = tk.Frame(root, bg=PAPER)
        body.pack(fill="both", expand=True, padx=26, pady=(0, 24))
        body.rowconfigure(0, weight=1)
        body.columnconfigure(0, weight=2, minsize=352)
        body.columnconfigure(1, weight=3, minsize=502)
        panel = Surface(body, pad=22, width=350, height=530)
        panel.grid(row=0, column=0, sticky="nsew", padx=(0, 16))
        self.connection(panel.inner)
        side = tk.Frame(body, bg=PAPER, width=500, height=530)
        side.grid(row=0, column=1, sticky="nsew")
        side.columnconfigure(0, weight=1)
        for i in (0, 2):
            side.rowconfigure(i, weight=1, minsize=125)

        def card(index, height):
            panel = Surface(side, pad=18, height=height, width=470)
            panel.grid(
                row=index, column=0, sticky="nsew", pady=(0 if not index else 14, 0)
            )
            return panel.inner

        folders = card(0, 138)
        row = title(folders, "folder", "授权目录")
        Action(row, "添加目录", self.add, glyph="plus", width=116).pack(side="right")
        self.remove_folder = Action(row, "移除", self.remove, "danger", width=64)
        self.remove_folder.pack(side="right", padx=(0, 6))
        self.folders, self.no_roots = list_field(
            folders, "尚未添加目录，手机无法读取电脑文件"
        )
        self.folders.bind("<<ListboxSelect>>", self.selection)
        self.folder_font = Font(font=self.folders["font"])
        self.folders.bind("<Configure>", lambda _: self.refresh_roots())
        self.folders.bind("<Double-Button-1>", self.folder_details)
        self.folders.bind("<Return>", self.folder_details)
        self.refresh_roots()
        self.permissions(card(1, 232))
        devices = card(2, 138)
        row = title(devices, "devices", "已配对设备")
        self.device_count = label(row, "0", 15, BLUE, True)
        self.device_count.pack(side="left", padx=9)
        self.revoke_device = Action(row, "撤销授权", self.revoke, "danger", width=88)
        self.revoke_device.pack(side="right")
        self.peers, self.no_peers = list_field(devices, "暂无已配对的手机")
        self.peers.bind("<<ListboxSelect>>", self.selection)
        self.update_peers()
        self.selection()
        self.invalidate()

    def folder_label(self, key, path):
        name = key if len(key) <= 18 else key[:15] + "…"
        full = f"{name}   ·   {path}"
        width = max(240, self.folders.winfo_width() - 14)
        if self.folder_font.measure(full) <= width:
            return full
        prefix = f"{name}   ·   {Path(path).anchor}…"
        budget = max(0, width - self.folder_font.measure(prefix))
        start = max(0, len(path) - 100)
        while start < len(path) and self.folder_font.measure(path[start:]) > budget:
            start += 1
        return prefix + path[start:]

    def folder_details(self, event):
        from tkinter import messagebox

        selected = self.folders.curselection()
        if selected:
            name, path = list(self.roots.items())[selected[0]]
            messagebox.showinfo("授权目录", f"{name}\n{path}", parent=self.root)

    def connection(self, parent):
        title(parent, "phone", "连接手机")
        selector = Surface(parent, fill=WELL, radius=13, pad=4, height=46, width=270)
        selector.pack(fill="x", pady=(12, 8))
        self.modes = {}
        for key, text in MODES.items():
            btn = Action(
                selector.inner,
                text,
                lambda k=key: self.set_mode(k),
                "plain",
                glyph=key,
                width=106,
            )
            btn.pack(side="left", fill="both", expand=True)
            self.modes[key] = btn
        self.mode_hint = label(parent, "", 13, MUTED)
        self.mode_hint.pack(pady=(0, 6))
        label(parent, "镜灵  ›  设置  ›  我的电脑  ›  扫码配对", 13, MUTED).pack(
            side="bottom", pady=(12, 0)
        )
        self.generate_btn = Action(
            parent, "生成一次性配对码", self.generate, "primary", "qr", height=48
        )
        self.generate_btn.pack(fill="x", side="bottom")
        self.message = label(
            parent,
            "",
            14,
            MUTED,
            textvariable=self.status,
            wraplength=300,
            justify="center",
        )
        self.message.pack(side="bottom", pady=(8, 12))
        self.stage = tk.Frame(parent, bg=WHITE)
        self.stage.pack(fill="both", expand=True)
        self.qr = label(self.stage, "")
        self.qr.place(relx=0.5, rely=0.5, anchor="center")
        self.qr_data = None
        self.last_stage = None
        self.stage.bind("<Configure>", lambda _: self.draw_stage())
        with Image.open(Path(__file__).with_name("companion.webp")) as sheet:
            half = sheet.width // 2
            self.scenes = {
                "lan": sheet.crop((half, 0, half * 2, half)),
                "p2p": sheet.crop((0, half, half, half * 2)),
            }

    def draw_stage(self):
        size = min(self.stage.winfo_width(), self.stage.winfo_height(), 440)
        key = (size, self.mode.get(), self.qr_data)
        if size < 8 or key == self.last_stage:
            return
        self.last_stage = key
        if self.qr_data is None:
            art = self.scenes[self.mode.get()].resize(
                (size, size), Image.Resampling.LANCZOS
            )
            mask = Image.new("L", (size * 2, size * 2))
            ImageDraw.Draw(mask).rounded_rectangle(
                (0, 0, size * 2 - 1, size * 2 - 1), 36, fill=255
            )
            art.putalpha(mask.resize((size, size), Image.Resampling.LANCZOS))
        else:
            import io

            buf = io.BytesIO()
            qr = self.qr_data
            qr.save(
                buf,
                kind="png",
                border=4,
                scale=max(1, size // qr.symbol_size(border=4)[0]),
            )
            art = Image.open(buf).convert("RGB")
        self.image = ImageTk.PhotoImage(art)
        self.qr.configure(image=self.image)

    def permissions(self, parent):
        row = title(parent, "shield", "手机权限")
        label(row, "扫码时可在手机上进一步选择", 13, MUTED).pack(side="right")
        grid = tk.Frame(parent, bg=WHITE)
        grid.pack(fill="x", pady=(10, 8))
        self.flags = {}
        self.checks = {}
        for n, (key, text) in enumerate(ROLES.items()):
            grid.columnconfigure(n % 3, weight=1, uniform="roles")
            self.flags[key] = tk.BooleanVar(value=key == "read")
            btn = Action(
                grid,
                text,
                lambda k=key: self.toggle_role(k),
                "choice",
                width=104,
                height=38,
            )
            btn.grid(
                row=n // 3,
                column=n % 3,
                padx=(0, 8 if n % 3 != 2 else 0),
                pady=(0, 7),
                sticky="ew",
            )
            self.checks[key] = btn
        tk.Frame(parent, bg=BORDER, height=1).pack(fill="x")
        bottom = tk.Frame(parent, bg=WHITE)
        bottom.pack(fill="x", pady=(10, 0))
        label(bottom, "默认助手", 14, INK, True).pack(side="left", padx=(0, 12))
        self.agent = ttk.Combobox(
            bottom,
            values=list(AGENTS.values()),
            state="readonly",
            width=14,
            font=font(14),
        )
        self.agent.current(
            list(AGENTS).index(self.hub.default) if self.hub.default in AGENTS else 0
        )
        self.agent.pack(side="left")
        self.detected = label(bottom, "", 13, MUTED)
        self.detected.pack(side="left", padx=12)
        self.available = set(self.hub.jobs.choices())
        self.show_agent()
        self.agent.bind("<<ComboboxSelected>>", lambda _: self.save())

    def show_agent(self):
        enabled = self.hub.default in self.available
        self.detected.config(
            text="已检测到此助手" if enabled else "未检测到此助手",
            fg="#157b65" if enabled else MUTED,
        )
        self.agent.selection_clear()

    def toggle_role(self, k):
        self.flags[k].set(not self.flags[k].get())
        self.invalidate()

    def set_mode(self, k):
        if self.mode.get() != k:
            self.mode.set(k)
            self.invalidate()

    def toggle_start(self):
        self.auto.set(not self.auto.get())
        try:
            self.startup()
        except OSError:
            from tkinter import messagebox

            self.auto.set(self.startup_enabled())
            messagebox.showerror("登录后启动", "无法修改 Windows 启动设置。")
        self.draw_start()

    def draw_start(self):
        self.start_check.glyph = "checked" if self.auto.get() else "unchecked"
        self.start_check.render()

    def selection(self, event=None):
        for button, items in (
            (self.remove_folder, self.folders),
            (self.revoke_device, self.peers),
        ):
            button.enabled = bool(items.curselection())
            button.render()

    def sync_choices(self):
        for k, btn in self.checks.items():
            on = self.flags[k].get()
            btn.kind = "selected" if on else "choice"
            btn.glyph = "checked" if on else "unchecked"
            btn.render()
        for k, btn in self.modes.items():
            btn.kind = "segment" if k == self.mode.get() else "plain"
            btn.render()
        self.mode_hint.config(
            text=(
                "手机和电脑需连接同一局域网"
                if self.mode.get() == "lan"
                else "适合异地或手机流量，优先直连，支持中继"
            )
        )

    def show_status(self, text, tone=MUTED, busy=False):
        self.message.config(fg=tone)
        self.status.set(text)
        self.generate_btn.title = (
            "正在生成…"
            if busy
            else ("刷新配对码" if self.qr_data else "生成一次性配对码")
        )
        self.generate_btn.enabled = not busy
        self.generate_btn.render()
        self.draw_stage()
