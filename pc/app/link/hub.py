import asyncio
import base64
import json
import secrets
import socket
import time
from pathlib import Path
from urllib.parse import urlsplit

from .channel import atomic
from .files import Files, digest, excerpts
from .jobs import Jobs

ROLES = {"read", "manage", "jobs", "sync", "photos"}
TOOLS = {
    "list_workspace_files": ("read", "列出电脑文件", [], ["folder"]),
    "search_workspace_files": ("read", "根据文件名关键词查电脑文件，返回相对路径", ["query"], []),
    "send_file_to_phone": ("read", "把选定的电脑原件传回手机", ["path"], []),
    "read_document_summary": (
        "read",
        "阅读文档或追问，提供准确原文位置。先检索真实文件名",
        ["path", "question"],
        [],
    ),
    "move_or_rename_file": ("manage", "移动或重命名单个文件", ["source", "destination"], []),
    "trash_files": ("manage", "将选定文件移入回收站", ["paths"], []),
    "organize_folder": ("manage", "预览按类型整理此目录", ["folder"], []),
    "submit_background_task": (
        "jobs",
        "分析选中资料，生成 Markdown 报告",
        ["paths", "instruction"],
        ["agent"],
    ),
    "check_background_tasks": ("jobs", "查询电脑任务进度和结果", [], []),
    "cancel_background_task": ("jobs", "取消本人未结束的任务", ["job_id"], []),
}


def schema(name, engines):
    _, desc, required, optional = TOOLS[name]
    props = {
        k: ({"type": "array", "items": {"type": "string"}} if k == "paths" else {"type": "string"})
        for k in required + optional
    }
    if "agent" in props:
        props["agent"]["enum"] = engines
    return dict(
        type="function",
        function=dict(
            name=name,
            description=desc,
            parameters=dict(
                type="object", properties=props, required=required, additionalProperties=False
            ),
        ),
    )


class Hub:
    def __init__(self, base, settings):
        self.base = Path(base)
        self.base.mkdir(parents=True, exist_ok=True)
        self.settings = settings
        self.store = self.base / "devices.json"
        self.devices = json.loads(self.store.read_text("utf8")) if self.store.exists() else {}
        self.ports = {"lan": 28765, "p2p": 28766}
        self.name = socket.gethostname()
        self.invites, self.pending, self.grants, self.seen = {}, {}, {}, {}
        self.jobs = Jobs(self.base, settings)
        self.sync = None
        self.lock = asyncio.Lock()
        self.default = (
            "api" if "api" in self.jobs.choices() else next(iter(self.jobs.choices()), "api")
        )

    def invite(self, mode, ticket, roots, roles):
        self.invites.clear()
        code = secrets.token_urlsafe(26)
        self.invites[code] = (mode, time.monotonic() + 300, dict(roots), set(roles) & ROLES)
        return dict(
            app="glasssoul",
            v=2,
            mode=mode,
            ticket=ticket,
            code=code,
            name=self.name,
            roots=list(roots),
            roles=sorted(self.invites[code][3]),
        )

    def revoke(self, peer):
        self.devices.pop(peer, None)
        self.seen.pop(peer, None)
        for jid, task in list(self.jobs.live.items()):
            if self.jobs.rows[jid]["peer"] == peer:
                self.jobs.cancel(peer, jid)
        self.grants = {k: v for k, v in self.grants.items() if k[0] != peer}
        self.pending = {k: v for k, v in self.pending.items() if v[0] != peer}
        atomic(self.store, self.devices)

    def pair(self, peer, a):
        entry = self.invites.get(a.get("code"))
        if not entry or entry[1] < time.monotonic() or not peer.startswith(entry[0] + ":"):
            raise PermissionError("二维码已失效，请在电脑刷新")
        roles, roots = set(a["roles"]), set(a["roots"])
        if not roles <= entry[3] or not roots <= entry[2].keys():
            raise PermissionError("超出电脑提供的权限")
        if "photos" in roles and "sync" not in roles:
            raise ValueError("同步照片需要先授权记录同步")
        if roles.intersection({"jobs", "manage", "read"}) and not (roots and "read" in roles):
            raise ValueError("请勾选文件读取并选择目录")
        del self.invites[a["code"]]
        self.devices[peer] = dict(
            roles=sorted(roles),
            roots={k: entry[2][k] for k in roots},
            name=str(a.get("name", "手机"))[:48],
        )
        atomic(self.store, self.devices)
        return dict(ok=True, name=self.name)

    async def handle(self, peer, req):
        async with self.lock:
            path, a = req["path"], req.get("data", {})
            if path == "/pair":
                return self.pair(peer, a)
            if peer not in self.devices:
                raise PermissionError("设备未配对或授权已撤销，请重新扫码")
            device = self.devices[peer]
            self.seen[peer] = time.time()
            roles = device["roles"]
            fs = Files(device["roots"])
            if path == "/v1/plugin/capabilities":
                agents = self.jobs.choices()
                default = self.default if self.default in agents else ""
                return dict(
                    ok=True,
                    plugin_version="2.0",
                    device_name=self.name,
                    pc_agent_enabled=True,
                    pc_tools_available=True,
                    roles=roles,
                    agents=agents if "jobs" in roles else [],
                    default_agent=default,
                    allowed_roots=list(fs.roots),
                    tools=[schema(n, agents) for n, v in TOOLS.items() if v[0] in roles],
                )
            if path.startswith("/v1/sync/") and "sync" in roles:
                return await asyncio.to_thread(self.synchronize, path, a, roles)
            if path == "/v1/plugin/events/pending":
                return dict(events=self.jobs.list(peer, True) if "jobs" in roles else [])
            if path == "/ack" and "jobs" in roles:
                for jid in a["ids"]:
                    row = self.jobs.rows.get(jid)
                    if row and row["peer"] == peer:
                        row["seen"] = True
                atomic(self.jobs.db, self.jobs.rows)
                return dict(ok=True)
            if path == "/unpair":
                self.revoke(peer)
                return dict(ok=True)
            if path == "/download" and "read" in roles:
                f = fs.resolve(a["path"])
                offset = int(a["offset"])
                if offset < 0 or offset > f.stat().st_size:
                    raise ValueError("文件已变化，请重试")
                with f.open("rb") as stream:
                    stream.seek(offset)
                    return dict(chunk=base64.b64encode(stream.read(512 * 1024)).decode())
            if path == "/v1/plugin/tools/execute":
                return await self.tool(
                    peer,
                    fs,
                    roles,
                    a["tool_name"],
                    a["arguments"],
                    str(a.get("session_id", "")),
                    str(a.get("receiver", "")),
                )
            if path.startswith("/v1/plugin/confirmations/"):
                cid, action = path.split("/")[-2:]
                entry = self.pending.get(cid)
                if not entry or entry[0] != peer or entry[1] < time.monotonic():
                    raise PermissionError("确认已失效")
                del self.pending[cid]
                if action != "approve":
                    return dict(ok=True, status="rejected")
                _, _, op, params, sid, receiver, proof = entry
                if op == "read_document_summary" and receiver != a.get("receiver"):
                    raise PermissionError("模型已切换，请重新授权")
                result = await self.tool(peer, fs, roles, op, params, sid, receiver, proof)
                return dict(ok=True, result=result, status=result["status"])
            raise PermissionError("未授权的功能")

    async def tool(self, peer, fs, roles, op, a, sid, receiver, proof=None):
        if op not in TOOLS or TOOLS[op][0] not in roles:
            raise PermissionError("未授权此操作")
        if not all(k in a for k in TOOLS[op][2]):
            raise ValueError("工具缺少必要参数")

        def confirm(msg, evidence):
            self.pending = {k: v for k, v in self.pending.items() if v[1] > time.monotonic()}
            cid = secrets.token_hex(16)
            self.pending[cid] = peer, time.monotonic() + 180, op, a, sid, receiver, evidence
            return dict(status="pending_confirmation", confirmation_id=cid, summary=msg)

        if op in ("list_workspace_files", "search_workspace_files"):
            return dict(
                status="ok",
                files=await asyncio.to_thread(fs.listing, a.get("query", ""), a.get("folder", "")),
            )
        if op == "check_background_tasks":
            return dict(status="ok", jobs=self.jobs.list(peer)[:50])
        if op == "cancel_background_task":
            return self.jobs.cancel(peer, a["job_id"])
        if op == "send_file_to_phone":
            f = fs.resolve(a["path"])
            return dict(
                status="ready",
                file=a["path"],
                size=f.stat().st_size,
                sha256=await asyncio.to_thread(digest, f),
            )
        if op == "read_document_summary":
            if not receiver or not sid:
                raise ValueError("请选择接收文档的模型")
            f = fs.resolve(a["path"])
            stamp = await asyncio.to_thread(digest, f)
            key = peer, sid
            evidence = a["path"], stamp, receiver
            if proof is None and self.grants.get(key, (None, 0))[0] != evidence:
                return confirm(
                    f"本次伴读将把《{a['path']}》的相关原文发送给 {receiver}，允许连续追问吗？",
                    evidence,
                )
            if proof is None and self.grants[key][1] < time.monotonic():
                return confirm(f"继续把《{a['path']}》相关原文交给 {receiver}？", evidence)
            if proof is not None and proof != evidence:
                raise PermissionError("文件发生变化，请重新授权")
            content = await asyncio.to_thread(excerpts, f, a["question"])
            if await asyncio.to_thread(digest, f) != stamp:
                raise PermissionError("文件发生变化，请重新授权")
            self.grants[key] = evidence, time.monotonic() + 900
            return dict(
                status="ok",
                file=a["path"],
                excerpts=content,
                receiver=receiver,
                question=a["question"],
            )
        if op == "submit_background_task":
            paths = a["paths"]
            if (
                not isinstance(paths, list)
                or not 1 <= len(paths) <= 30
                or not a["instruction"].strip()
            ):
                raise ValueError("每批选择 1–30 份文档并说明任务")
            engines = self.jobs.choices()
            engine = a.get("agent") or self.default
            if engine not in engines:
                raise ValueError("该助手尚未配置，请在电脑检查")
            a["agent"] = engine
            inputs = {v: await asyncio.to_thread(digest, fs.resolve(v)) for v in paths}
            if proof is None:
                service = (
                    engine
                    if engine != "api"
                    else str(urlsplit(self.settings.openai_base_url).hostname)
                    + " "
                    + self.settings.openai_model
                )
                return confirm(
                    f"将以下 {len(inputs)} 份文档的摘录发给 {service}，并在 {paths[0].split('/')[0]} 新建报告？\n"
                    + a["instruction"]
                    + "\n"
                    + "\n".join(inputs),
                    inputs,
                )
            if proof != inputs:
                raise PermissionError("资料已变，请重新确认")
            return self.jobs.create(peer, fs, engine, a["instruction"], inputs)
        plan = fs.plan(op, a)
        if proof is None and (op != "move_or_rename_file" or plan[0][3]):
            lines = [
                src + " → " + (dst or "回收站") + ("（覆盖）" if existing else "")
                for src, dst, _, existing in plan
            ]
            return confirm(f"确认更改 {len(plan)} 个文件？\n" + "\n".join(lines), plan)
        return await asyncio.to_thread(fs.apply, op, a, proof or plan)

    def synchronize(self, path, a, roles):
        if self.sync is None:
            from app.services.sync import (
                SyncCoordinator,
                TieredMemoryStore,
                PersonaManager,
                NotesTodosStore,
            )

            d = self.settings.data_path
            self.sync = SyncCoordinator(
                memory_store=TieredMemoryStore(d / "memory"),
                persona_manager=PersonaManager(settings=self.settings),
                notes_store=NotesTodosStore(d / "assistant.db"),
            )
        if path == "/v1/sync/delta":
            result = self.sync.apply_and_collect_delta(a["since_ms"], a["device_id"], a["changes"])
            result["photos_allowed"] = "photos" in roles
            if "photos" not in roles:
                result["missing_visual_photos"] = []
            return result
        if "photos" in roles and path.startswith("/v1/sync/visuals/") and path.endswith("/photo"):
            vid = self.sync.validate_visual_id(path.split("/")[-2])
            if "bytes" in a:
                self.sync.save_visual_photo(vid, base64.b64decode(a["bytes"], validate=True))
                return dict(ok=True)
            return dict(
                bytes=base64.b64encode(self.sync.get_visual_photo_path(vid).read_bytes()).decode()
            )
        raise PermissionError("未授权照片同步")
