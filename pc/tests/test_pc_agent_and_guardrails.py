from __future__ import annotations

import asyncio
import json
import os
import subprocess
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import httpx
import pytest

from app.config import Settings
from app.services.agent import (
    AgentAuditLogger,
    AsyncAgentWorkerManager,
    ConfirmationManager,
    FileTools,
    NotesTodosStore,
    PathSandbox,
    PathSecurityError,
    ReminderWatcher,
    ToolRegistry,
    ToolSpec,
    WebTools,
    check_public_allowed,
    create_agent_toolbox,
    discover_default_user_folders,
    is_cancel_reply,
    is_confirm_reply,
    parse_chinese_time,
)
from app.services.agent import guardrails as guardrails_mod
from app.services.agent import tools_files as tools_files_mod


def _make_settings(tmp_path: Path, **overrides: Any) -> Settings:
    defaults: dict[str, Any] = {
        "data_dir": str(tmp_path / "data"),
        "pc_agent_enabled": True,
        "pc_agent_allow_public": True,
        "pc_agent_allowed_dirs": "",
        "pc_agent_confirm_ttl_s": 120,
        "weather_default_city": "北京",
        "web_search_tavily_key": "",
        "agy_bin": "agy",
    }
    defaults.update(overrides)
    return Settings(_env_file=None, **defaults)


def _make_sandbox(tmp_path: Path, settings: Settings | None = None) -> tuple[PathSandbox, dict[str, Path]]:
    desktop = tmp_path / "sandbox" / "Desktop"
    downloads = tmp_path / "sandbox" / "Downloads"
    workspace = tmp_path / "sandbox" / "workspace"
    desktop.mkdir(parents=True, exist_ok=True)
    downloads.mkdir(parents=True, exist_ok=True)
    workspace.mkdir(parents=True, exist_ok=True)
    sandbox = PathSandbox(
        settings=settings,
        folder_aliases={
            "desktop": desktop,
            "downloads": downloads,
            "workspace": workspace,
        },
    )
    return sandbox, {"desktop": desktop, "downloads": downloads, "workspace": workspace}


def _create_minimal_pdf(path: Path, text: str) -> None:
    """Write a valid single-page PDF containing ASCII text using raw PDF 1.4 objects."""
    escaped = text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
    stream = f"BT /F1 12 Tf 72 720 Td ({escaped}) Tj ET".encode("latin-1")
    objs = [
        b"1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n",
        b"2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n",
        b"3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
        b"/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>\nendobj\n",
        b"4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n",
        (
            f"5 0 obj\n<< /Length {len(stream)} >>\nstream\n".encode("latin-1")
            + stream
            + b"\nendstream\nendobj\n"
        ),
    ]
    buf = bytearray(b"%PDF-1.4\n")
    offsets: list[int] = [0]
    for obj in objs:
        offsets.append(len(buf))
        buf.extend(obj)
    xref_pos = len(buf)
    buf.extend(f"xref\n0 {len(offsets)}\n".encode("latin-1"))
    buf.extend(b"0000000000 65535 f \n")
    for off in offsets[1:]:
        buf.extend(f"{off:010d} 00000 n \n".encode("latin-1"))
    buf.extend(
        f"trailer\n<< /Size {len(offsets)} /Root 1 0 R >>\nstartxref\n{xref_pos}\n%%EOF\n".encode("latin-1")
    )
    path.write_bytes(bytes(buf))


class FakeSubprocess:
    """Controllable async subprocess double for AsyncAgentWorkerManager tests."""

    def __init__(
        self,
        *,
        stdout: bytes = b"",
        stderr: bytes = b"",
        returncode: int = 0,
        delay_s: float = 0.0,
        block_event: asyncio.Event | None = None,
        on_run: Any = None,
    ) -> None:
        self._stdout = stdout
        self._stderr = stderr
        self.returncode: int | None = None
        self._final_rc = returncode
        self._delay_s = delay_s
        self._block_event = block_event
        self._on_run = on_run
        self.killed = False
        self.pid = None  # None avoids invoking OS taskkill on test doubles

    async def communicate(self) -> tuple[bytes, bytes]:
        if self._delay_s > 0:
            await asyncio.sleep(self._delay_s)
        if self._block_event is not None:
            await self._block_event.wait()
        if self._on_run is not None:
            self._on_run()
        self.returncode = -9 if self.killed else self._final_rc
        return self._stdout, self._stderr

    def kill(self) -> None:
        self.killed = True
        self.returncode = -9
        if self._block_event is not None:
            self._block_event.set()


# ===========================================================================
# 1. PathSandbox, Known Folders & Security Guardrails
# ===========================================================================


def test_path_sandbox_allowed_and_escape_rejection(tmp_path: Path) -> None:
    sandbox, dirs = _make_sandbox(tmp_path)
    inside = dirs["desktop"] / "report.txt"
    inside.write_text("ok", encoding="utf-8")

    assert sandbox.resolve_path("desktop/report.txt", must_exist=True) == inside.resolve()
    assert sandbox.resolve_path("桌面/report.txt", must_exist=True) == inside.resolve()
    assert sandbox.resolve_folder("下载") == dirs["downloads"].resolve()

    # Reject '..' path traversal outside sandbox
    outside = tmp_path / "outside_secret.txt"
    outside.write_text("top-secret", encoding="utf-8")
    with pytest.raises(PathSecurityError) as exc_info:
        sandbox.resolve_path("desktop/../../outside_secret.txt")
    assert exc_info.value.code == "path_escape"

    with pytest.raises(PathSecurityError):
        sandbox.resolve_path(str(outside))

    # Reject Windows sensitive system paths
    for bad in (
        r"C:\Windows\System32\drivers\etc\hosts",
        r"C:\Program Files\Common Files\x.txt",
        r"C:\Users\Example\AppData\Roaming\secret.txt",
        r"C:\Users\Example\.ssh\id_rsa",
        r"\\evil-server\share\file.txt",
        r"\\.\C:\Windows\win.ini",
        "desktop/report.txt:hidden_stream",
        "desktop/bad\x00name.txt",
        "desktop/CON",
        "desktop/NUL.txt",
        "desktop/COM1",
    ):
        with pytest.raises(PathSecurityError):
            sandbox.resolve_path(bad)

    # Reject sensitive subdirectories even when nested inside an allowed root
    ssh_inside = dirs["desktop"] / ".ssh"
    ssh_inside.mkdir()
    (ssh_inside / "id_rsa").write_text("key", encoding="utf-8")
    with pytest.raises(PathSecurityError) as ssh_err:
        sandbox.resolve_path(ssh_inside / "id_rsa")
    assert ssh_err.value.code == "sensitive_path"

    appdata_inside = dirs["desktop"] / "AppData"
    appdata_inside.mkdir()
    with pytest.raises(PathSecurityError) as appdata_err:
        sandbox.resolve_path(appdata_inside / "config.json")
    assert appdata_err.value.code == "sensitive_path"

    # Sensitive entries in pc_agent_allowed_dirs are ignored
    s = _make_settings(tmp_path, pc_agent_allowed_dirs=r"C:\Windows;C:\Program Files;C:\;C:\Users\Admin\.ssh")
    sb_with_bad_extra, _ = _make_sandbox(tmp_path, settings=s)
    for root in sb_with_bad_extra.get_all_roots():
        assert "windows" not in str(root).lower()
        assert ".ssh" not in str(root).lower()


def test_path_sandbox_rejects_symlink_and_junction_escape(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    sandbox, dirs = _make_sandbox(tmp_path)
    outside_dir = tmp_path / "secret_outside"
    outside_dir.mkdir()
    secret_file = outside_dir / "passwords.txt"
    secret_file.write_text("hunter2", encoding="utf-8")

    link_path = dirs["desktop"] / "escape_link"
    created_real_link = False
    try:
        os.symlink(outside_dir, link_path, target_is_directory=True)
        created_real_link = True
    except OSError:
        # On Windows without Developer Mode, create a directory junction (no admin needed!)
        if os.name == "nt":
            res = subprocess.run(
                ["cmd", "/c", "mklink", "/J", str(link_path), str(outside_dir)],
                capture_output=True,
                check=False,
            )
            created_real_link = res.returncode == 0 and link_path.exists()

    if created_real_link:
        with pytest.raises(PathSecurityError) as exc_info:
            sandbox.resolve_path(link_path / "passwords.txt")
        assert exc_info.value.code in ("symlink_escape", "path_escape")
    else:
        # Fallback: verify symlink detection logic via monkeypatch
        fake_link = dirs["desktop"] / "fake_symlink.txt"
        fake_link.write_text("stub", encoding="utf-8")
        monkeypatch.setattr(guardrails_mod, "_is_symlink_or_junction", lambda p: p == fake_link)
        monkeypatch.setattr(os, "readlink", lambda p: str(secret_file))
        with pytest.raises(PathSecurityError) as exc_info:
            sandbox.resolve_path(fake_link)
        assert exc_info.value.code == "symlink_escape"


def test_discover_onedrive_redirected_desktop(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    onedrive_desktop = tmp_path / "OneDrive" / "Desktop"
    onedrive_desktop.mkdir(parents=True)
    downloads_dir = tmp_path / "Downloads"
    downloads_dir.mkdir(parents=True)

    def _fake_known_folder(guid: str) -> Path | None:
        if guid == guardrails_mod._FOLDERID_DESKTOP:
            return onedrive_desktop
        if guid == guardrails_mod._FOLDERID_DOWNLOADS:
            return downloads_dir
        return None

    monkeypatch.setattr(guardrails_mod, "_get_windows_known_folder", _fake_known_folder)
    folders = discover_default_user_folders(tmp_path / "data")
    assert folders["desktop"] == onedrive_desktop
    assert folders["downloads"] == downloads_dir
    assert folders["workspace"] == tmp_path / "data" / "agent_workspace"


def test_voice_confirm_and_cancel_classifiers() -> None:
    for phrase in ("确认", "确认执行", "执行吧", "好的执行", "好的，确认执行！", "嗯，删吧", "好的，确认，删吧", "confirm", "yes approve"):
        assert is_confirm_reply(phrase) is True, f"Expected confirm for {phrase!r}"
        assert is_cancel_reply(phrase) is False, f"Unexpected cancel for {phrase!r}"

    for phrase in ("取消", "算了", "不要了", "别删", "别删了", "算了，别删了", "取消，不要了", "不要执行", "拒绝", "cancel", "abort"):
        assert is_cancel_reply(phrase) is True, f"Expected cancel for {phrase!r}"
        assert is_confirm_reply(phrase) is False, f"Unexpected confirm for {phrase!r}"

    # Ambiguous / unrelated / question utterances must match neither
    for phrase in (
        "",
        "确认吗？",
        "确认一下桌面有什么文件",
        "帮我取消明天的闹钟",
        "今天天气怎么样",
        "好的帮我查下新闻",
    ):
        assert is_confirm_reply(phrase) is False, f"False confirm on {phrase!r}"
        assert is_cancel_reply(phrase) is False, f"False cancel on {phrase!r}"


# ===========================================================================
# 2. Public Lock, Tier Routing, Confirmation Lifecycle & Audit Log
# ===========================================================================


async def test_public_lock_disabled_and_tier_routing(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path, pc_agent_allow_public=False)
    db_path = tmp_path / "data" / "assistant.db"
    audit = AgentAuditLogger(db_path)
    clock = [1000.0]
    cm = ConfirmationManager(settings=settings, audit_logger=audit, now_fn=lambda: clock[0])
    reg = ToolRegistry(settings=settings, confirmations=cm, audit_logger=audit)

    executed: list[str] = []

    async def _ro_tool(x: str = "") -> dict[str, Any]:
        executed.append(f"ro:{x}")
        return {"status": "ok", "val": x}

    async def _sw_tool(x: str = "") -> dict[str, Any]:
        executed.append(f"sw:{x}")
        return {"status": "ok", "undo_map": {"b": "a"}}

    async def _hr_tool(target: str = "", _confirmed: bool = False) -> dict[str, Any]:
        assert _confirmed is True
        executed.append(f"hr:{target}")
        return {"status": "ok", "deleted": target}

    reg.register_many(
        [
            ToolSpec("ro", "read", {"type": "object", "properties": {}}, "read_only", _ro_tool),
            ToolSpec("sw", "write", {"type": "object", "properties": {}}, "safe_write", _sw_tool),
            ToolSpec(
                "hr",
                "danger",
                {"type": "object", "properties": {"target": {"type": "string"}}},
                "high_risk",
                _hr_tool,
                summary_builder=lambda a: f"删除 {a.get('target')}",
            ),
        ]
    )

    # OpenAI tools export
    exported = reg.openai_tools()
    assert len(exported) == 3
    assert exported[0]["type"] == "function"
    assert "ro" in reg.agy_tools_prompt()

    # Public lock blocks ALL tools when is_public=True and pc_agent_allow_public=False
    ok_pub, msg_pub = check_public_allowed(True, settings)
    assert ok_pub is False
    assert "公网安全锁定" in msg_pub

    res_pub = await reg.execute("ro", {"x": "1"}, session_id="s1", is_public=True)
    assert res_pub["status"] == "blocked"
    assert res_pub["reason"] == "public_edge_locked"
    assert executed == []

    # LAN (is_public=False) executes read_only & safe_write immediately
    res_ro = await reg.execute("ro", {"x": "ok"}, session_id="s1", is_public=False)
    assert res_ro["status"] == "ok"
    res_sw = await reg.execute("sw", {"x": "ok", "api_key": "super-secret"}, session_id="s1", is_public=False)
    assert res_sw["status"] == "ok"
    assert executed == ["ro:ok", "sw:ok"]

    # High-risk returns pending_confirmation and does NOT run handler
    res_hr = await reg.execute("hr", {"target": "draft.txt"}, session_id="s1", is_public=False)
    assert res_hr["status"] == "pending_confirmation"
    cid = res_hr["confirmation_id"]
    assert res_hr["summary"] == "删除 draft.txt"
    assert executed == ["ro:ok", "sw:ok"]

    pending = cm.get_pending_for_session("s1")
    assert pending is not None and pending.action_id == cid
    assert len(cm.list_pending("s1")) == 1

    # TOCTOU: run_confirmed from public while public-locked is blocked
    res_toctou = await reg.run_confirmed(cid, is_public=True)
    assert res_toctou["status"] == "blocked"
    assert executed == ["ro:ok", "sw:ok"]

    # Confirm from LAN -> runs once, second attempt refused
    res_run = await reg.run_confirmed(cid, is_public=False)
    assert res_run["status"] == "ok"
    assert res_run["deleted"] == "draft.txt"
    assert executed == ["ro:ok", "sw:ok", "hr:draft.txt"]

    res_dup = await reg.run_confirmed(cid, is_public=False)
    assert res_dup["status"] == "error"
    assert res_dup["reason"] == "already_resolved"

    # Cancel flow
    res_hr2 = await reg.execute("hr", {"target": "keep.txt"}, session_id="s2", is_public=False)
    cid2 = res_hr2["confirmation_id"]
    cm.reject(cid2, reason="voice_cancel")
    assert cm.get_pending_for_session("s2") is None
    res_rej = await reg.run_confirmed(cid2, is_public=False)
    assert res_rej["status"] == "rejected"

    # TTL expiration flow
    res_hr3 = await reg.execute("hr", {"target": "old.txt"}, session_id="s3", is_public=False)
    cid3 = res_hr3["confirmation_id"]
    clock[0] += 121.0
    assert cm.get_pending_for_session("s3") is None
    res_exp = await reg.run_confirmed(cid3, is_public=False)
    assert res_exp["status"] == "expired"

    # Audit log recorded undo_info & redacted secrets
    logs = audit.list_recent(limit=20)
    sw_logs = [entry for entry in logs if entry["tool_name"] == "sw"]
    assert sw_logs
    assert sw_logs[0]["undo_info"] == {"b": "a"}
    assert sw_logs[0]["arguments"]["api_key"] == "***REDACTED***"

    # Agent disabled switch blocks everything and hides openai_tools
    settings.pc_agent_enabled = False
    assert reg.openai_tools() == []
    res_off = await reg.execute("ro", {"x": "2"}, session_id="s1", is_public=False)
    assert res_off["status"] == "blocked"
    assert res_off["reason"] == "pc_agent_disabled"


# ===========================================================================
# 3. File Tools (list, search, doc reading, organize + undo, move escalation, trash)
# ===========================================================================


async def test_file_tools_read_documents_all_formats(tmp_path: Path) -> None:
    sandbox, dirs = _make_sandbox(tmp_path)
    ft = FileTools(sandbox)
    desk = dirs["desktop"]

    (desk / "note.txt").write_text("Hello XiaoLink " * 20, encoding="utf-8")
    (desk / "readme.md").write_text("# 标题\n这是 Markdown 内容。", encoding="utf-8")
    (desk / "data.csv").write_text("name,score\nAlice,95\nBob,88\n", encoding="utf-8")
    (desk / "cfg.json").write_text('{"mode": "glasses", "ok": true}', encoding="utf-8")
    (desk / "bin.dat").write_bytes(b"\x00\x01\x02")

    # Test txt with truncation cap
    r_txt = await ft.read_document_summary("desktop/note.txt", max_chars=100)
    assert r_txt["status"] == "ok"
    assert r_txt["truncated"] is True
    assert len(r_txt["content"]) == 100

    # Test md, csv, json
    r_md = await ft.read_document_summary("desktop/readme.md")
    assert r_md["status"] == "ok" and "Markdown" in r_md["content"]

    r_csv = await ft.read_document_summary("desktop/data.csv")
    assert r_csv["status"] == "ok" and "Alice | 95" in r_csv["content"]

    r_json = await ft.read_document_summary("desktop/cfg.json")
    assert r_json["status"] == "ok" and '"glasses"' in r_json["content"]

    # Test PDF via pypdf
    pdf_path = desk / "sample.pdf"
    _create_minimal_pdf(pdf_path, "XiaoLink PDF Summary Test")
    r_pdf = await ft.read_document_summary(str(pdf_path))
    assert r_pdf["status"] == "ok"
    assert r_pdf["page_count"] == 1
    assert "XiaoLink PDF Summary Test" in r_pdf["content"]

    # Test DOCX via python-docx
    from docx import Document

    docx_path = desk / "meeting.docx"
    doc = Document()
    doc.add_paragraph("周三下午三点项目复盘")
    table = doc.add_table(rows=1, cols=2)
    table.cell(0, 0).text = "负责人"
    table.cell(0, 1).text = "大肥鱼"
    doc.save(str(docx_path))
    r_docx = await ft.read_document_summary(str(docx_path))
    assert r_docx["status"] == "ok"
    assert "项目复盘" in r_docx["content"]
    assert "大肥鱼" in r_docx["content"]

    # Unsupported format returns graceful error
    r_bin = await ft.read_document_summary("desktop/bin.dat")
    assert r_bin["status"] == "error"

    # Secret files (.env, .pem) are strictly blocked
    (desk / ".env").write_text("GATEWAY_TOKEN=secret", encoding="utf-8")
    (desk / "server.pem").write_text("PRIVATE KEY", encoding="utf-8")
    with pytest.raises(PathSecurityError):
        await ft.read_document_summary("desktop/.env")
    with pytest.raises(PathSecurityError):
        await ft.read_document_summary("desktop/server.pem")


async def test_file_tools_list_search_organize_move_and_trash(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    settings = _make_settings(tmp_path)
    sandbox, dirs = _make_sandbox(tmp_path, settings=settings)
    desk = dirs["desktop"]

    # Seed files
    (desk / "report.pdf").write_bytes(b"%PDF-1.4")
    (desk / "photo.png").write_bytes(b"\x89PNG")
    (desk / "budget.xlsx").write_bytes(b"xlsx")
    (desk / "app.lnk").write_text("shortcut", encoding="utf-8")
    (desk / "site.url").write_text("[InternetShortcut]", encoding="utf-8")
    # Pre-existing collision in target category folder to verify never-overwrite!
    (desk / "文档").mkdir()
    (desk / "文档" / "report.pdf").write_text("existing-keep-me", encoding="utf-8")

    trashed_calls: list[str] = []
    monkeypatch.setattr(tools_files_mod, "send2trash", lambda p: trashed_calls.append(str(p)))

    ft = FileTools(sandbox)
    reg = ToolRegistry(settings=settings, audit_logger=AgentAuditLogger(tmp_path / "data" / "assistant.db"))
    reg.register_many(ft.build_tool_specs())

    # list & search
    listed = await reg.execute("list_workspace_files", {"folder": "desktop", "pattern": "*.pdf"})
    assert listed["status"] == "ok"
    assert [f["name"] for f in listed["files"]] == ["report.pdf"]

    found = await reg.execute("search_workspace_files", {"query": "budget", "folder": "all"})
    assert found["status"] == "ok" and found["count"] == 1

    # organize_folder dry_run first
    dry = await reg.execute("organize_folder", {"folder": "desktop", "strategy": "by_type", "dry_run": True})
    assert dry["status"] == "ok"
    assert dry["dry_run"] is True
    assert dry["moved_count"] == 3
    assert dry["skipped_count"] == 2  # .lnk & .url skipped
    assert (desk / "report.pdf").exists()  # untouched during dry_run

    # organize_folder real run
    org = await reg.execute("organize_folder", {"folder": "desktop", "strategy": "by_type", "dry_run": False})
    assert org["status"] == "ok"
    assert org["moved_count"] == 3
    assert (desk / "app.lnk").exists() and (desk / "site.url").exists()
    # Original file inside 文档/report.pdf was NOT overwritten; moved file became report_1.pdf
    assert (desk / "文档" / "report.pdf").read_text(encoding="utf-8") == "existing-keep-me"
    assert (desk / "文档" / "report_1.pdf").exists()
    assert str((desk / "文档" / "report_1.pdf").resolve()) in org["undo_map"]
    assert org["undo_map"][str((desk / "文档" / "report_1.pdf").resolve())] == str((desk / "report.pdf").resolve())

    # organize by_month
    dl = dirs["downloads"]
    monthly_f = dl / "notes.txt"
    monthly_f.write_text("hi", encoding="utf-8")
    org_m = await reg.execute("organize_folder", {"folder": "downloads", "strategy": "by_month"})
    assert org_m["status"] == "ok" and org_m["moved_count"] == 1
    expected_ym = datetime.now().strftime("%Y-%m")
    assert (dl / expected_ym / "notes.txt").exists()

    # move_or_rename_file: safe_write when dst does not exist
    a_file = dirs["workspace"] / "a.txt"
    a_file.write_text("alpha", encoding="utf-8")
    mv_ok = await reg.execute(
        "move_or_rename_file",
        {"src_path": str(a_file), "dst_path": "b.txt"},
    )
    assert mv_ok["status"] == "ok"
    assert (dirs["workspace"] / "b.txt").exists()

    # move_or_rename_file: escalates to high_risk when dst ALREADY exists!
    c_file = dirs["workspace"] / "c.txt"
    c_file.write_text("gamma", encoding="utf-8")
    mv_esc = await reg.execute(
        "move_or_rename_file",
        {"src_path": str(c_file), "dst_path": str(dirs["workspace"] / "b.txt")},
        session_id="sess_mv",
    )
    assert mv_esc["status"] == "pending_confirmation"
    assert (dirs["workspace"] / "b.txt").read_text(encoding="utf-8") == "alpha"  # untouched!

    mv_confirmed = await reg.run_confirmed(mv_esc["confirmation_id"])
    assert mv_confirmed["status"] == "ok"
    assert mv_confirmed["overwrote"] is True
    assert str((dirs["workspace"] / "b.txt").resolve()) in trashed_calls  # old dst went to Recycle Bin!

    # trash_files: escape rejected BEFORE queuing confirmation
    tr_escape = await reg.execute(
        "trash_files",
        {"paths": [r"C:\Windows\System32\cmd.exe"]},
        session_id="sess_tr",
    )
    assert tr_escape["status"] == "denied"
    assert reg.confirmations.get_pending_for_session("sess_tr") is None

    # trash_files: valid file enters pending_confirmation, then calls send2trash ONLY after confirm
    target_f = dirs["workspace"] / "obsolete.txt"
    target_f.write_text("bye", encoding="utf-8")
    tr_pending = await reg.execute(
        "trash_files",
        {"paths": [str(target_f)]},
        session_id="sess_tr",
    )
    assert tr_pending["status"] == "pending_confirmation"
    before_count = len(trashed_calls)
    tr_done = await reg.run_confirmed(tr_pending["confirmation_id"])
    assert tr_done["status"] == "ok"
    assert tr_done["trashed_count"] == 1
    assert len(trashed_calls) == before_count + 1
    assert trashed_calls[-1] == str(target_f.resolve())


# ===========================================================================
# 4. Notes, Todos, Chinese Time Parsing & ReminderWatcher
# ===========================================================================


def test_parse_chinese_time_relative_and_absolute() -> None:
    ref = datetime(2026, 12, 11, 14, 0, 0)

    assert parse_chinese_time("20分钟后", now=ref) == ref + timedelta(minutes=20)
    assert parse_chinese_time("半小时后", now=ref) == ref + timedelta(minutes=30)
    assert parse_chinese_time("两小时后", now=ref) == ref + timedelta(hours=2)
    assert parse_chinese_time("1小时30分钟后", now=ref) == ref + timedelta(hours=1, minutes=30)
    assert parse_chinese_time("一刻钟后", now=ref) == ref + timedelta(minutes=15)

    assert parse_chinese_time("明天上午9点", now=ref) == datetime(2026, 12, 12, 9, 0, 0)
    assert parse_chinese_time("今天下午3点半", now=ref) == datetime(2026, 12, 11, 15, 30, 0)
    assert parse_chinese_time("12月20日10点", now=ref) == datetime(2026, 12, 20, 10, 0, 0)
    assert parse_chinese_time("今晚8点一刻", now=ref) == datetime(2026, 12, 11, 20, 15, 0)
    # Date earlier in year rolls to next year when no year given
    assert parse_chinese_time("1月5日9点", now=ref) == datetime(2027, 1, 5, 9, 0, 0)

    with pytest.raises(ValueError):
        parse_chinese_time("随便什么时候", now=ref)


async def test_todos_notes_reminders_and_watcher(tmp_path: Path) -> None:
    current = [datetime(2026, 12, 11, 14, 0, 0)]
    store = NotesTodosStore(tmp_path / "data" / "assistant.db", now_fn=lambda: current[0])

    # Todos
    t1 = await store.add_todo("买牛奶", due_at="今天下午5点", priority="high")
    assert t1["status"] == "ok" and t1["todo"]["due_at"] == "2026-12-11 17:00:00"
    listed = await store.list_todos("open")
    assert listed["count"] == 1

    done = await store.complete_todo(title_query="牛奶")
    assert done["status"] == "ok" and done["todo"]["status"] == "done"
    assert (await store.list_todos("open"))["count"] == 0

    # Flash notes
    n1 = await store.add_flash_note("把门禁卡和工牌放在玄关托盘", tags="日常,钥匙")
    assert n1["status"] == "ok"
    found = await store.search_notes("门禁卡")
    assert found["count"] == 1

    # Reminders + ReminderWatcher lifecycle
    r1 = await store.set_reminder("起身喝水", "20分钟后")
    assert r1["status"] == "ok"
    assert r1["reminder"]["remind_at"] == "2026-12-11 14:20:00"
    assert (await store.list_reminders())["count"] == 1

    toasts: list[tuple[str, str]] = []

    async def _fake_toast(title: str, body: str) -> bool:
        toasts.append((title, body))
        return True

    watcher = ReminderWatcher(store, interval_s=0.05, toast_fn=_fake_toast, now_fn=lambda: current[0])

    # Before due time -> nothing fires
    assert await watcher.check_once() == []
    assert watcher.pop_due_voice_notices() == []

    # Advance past due time -> toast fires & voice notice queued once
    current[0] = datetime(2026, 12, 11, 14, 21, 0)
    fired = await watcher.check_once()
    assert len(fired) == 1
    assert toasts == [("小灵定时提醒", "起身喝水")]

    notices = watcher.pop_due_voice_notices()
    assert len(notices) == 1 and notices[0]["message"] == "起身喝水"
    # Second pop is empty (not double-spoken)
    assert watcher.pop_due_voice_notices() == []

    # Watcher never crashes even when toast_fn raises
    await store.set_reminder("拉伸一下", "5分钟后")
    current[0] = datetime(2026, 12, 11, 14, 30, 0)

    def _boom_toast(title: str, body: str) -> bool:
        raise RuntimeError("toast service down")

    watcher2 = ReminderWatcher(store, toast_fn=_boom_toast, now_fn=lambda: current[0])
    fired2 = await watcher2.check_once()
    assert len(fired2) == 1
    assert len(watcher2.pop_due_voice_notices()) == 1


# ===========================================================================
# 5. Web Tools (DuckDuckGo, Tavily, Open-Meteo Weather + Cache, Morning Briefing)
# ===========================================================================


async def test_web_tools_search_weather_cache_and_briefing(tmp_path: Path) -> None:
    calls: list[str] = []

    def _mock_transport_handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        calls.append(url)
        if "api.tavily.com/search" in url:
            body = json.loads(request.content.decode("utf-8"))
            assert body["api_key"] == "tvly-secret-test"
            return httpx.Response(
                200,
                json={
                    "results": [
                        {"title": "Tavily Result", "url": "https://example.com/t", "content": "Snippet T"}
                    ]
                },
            )
        if "geocoding-api.open-meteo.com" in url:
            return httpx.Response(
                200,
                json={
                    "results": [
                        {"name": "北京", "country": "中国", "latitude": 39.9, "longitude": 116.4}
                    ]
                },
            )
        if "api.open-meteo.com/v1/forecast" in url:
            return httpx.Response(
                200,
                json={
                    "current": {
                        "temperature_2m": 18.5,
                        "apparent_temperature": 17.0,
                        "relative_humidity_2m": 45,
                        "weather_code": 0,
                        "wind_speed_10m": 8.2,
                    },
                    "daily": {
                        "time": ["2026-12-11", "2026-12-12"],
                        "temperature_2m_max": [21.0, 19.0],
                        "temperature_2m_min": [9.0, 7.0],
                        "precipitation_probability_max": [10, 60],
                        "weather_code": [0, 61],
                    },
                },
            )
        return httpx.Response(404)

    transport = httpx.MockTransport(_mock_transport_handler)
    async with httpx.AsyncClient(transport=transport) as client:
        settings = _make_settings(tmp_path, weather_default_city="北京", web_search_tavily_key="")
        store = NotesTodosStore(tmp_path / "data" / "assistant.db")
        await store.add_todo("提交周报")
        await store.set_reminder("喝咖啡", "30分钟后")

        now_clock = [1000.0]

        def _fake_ddgs(q: str, max_results: int) -> list[dict[str, Any]]:
            return [{"title": f"DDG {q}", "href": "https://ddg.example", "body": "摘要内容"}]

        web = WebTools(
            settings=settings,
            notes_store=store,
            http_client=client,
            ddgs_search_fn=_fake_ddgs,
            weather_cache_ttl_s=60.0,
            now_fn=lambda: now_clock[0],
        )

        # DuckDuckGo search
        sr = await web.web_search("人工智能眼镜")
        assert sr["status"] == "ok" and sr["provider"] == "duckduckgo"
        assert sr["results"][0]["title"] == "DDG 人工智能眼镜"

        # Tavily search when key is set
        settings.web_search_tavily_key = "tvly-secret-test"
        sr_tav = await web.web_search("AI news")
        assert sr_tav["status"] == "ok" and sr_tav["provider"] == "tavily"
        assert sr_tav["results"][0]["title"] == "Tavily Result"

        # Graceful error when ddgs raises
        settings.web_search_tavily_key = ""
        web_err = WebTools(
            settings=settings,
            http_client=client,
            ddgs_search_fn=lambda q, n: (_ for _ in ()).throw(RuntimeError("network down")),
        )
        er = await web_err.web_search("test")
        assert er["status"] == "error" and er["results"] == []

        # Weather fetch + cache hit
        w1 = await web.get_weather("")
        assert w1["status"] == "ok" and w1["cached"] is False
        assert w1["city"] == "北京"
        assert w1["current"]["condition"] == "晴"
        calls_after_w1 = len(calls)

        w2 = await web.get_weather("北京")
        assert w2["status"] == "ok" and w2["cached"] is True
        assert len(calls) == calls_after_w1  # served from cache!

        # Morning briefing combines weather + todos + reminders
        briefing = await web.get_morning_briefing()
        assert briefing["status"] == "ok"
        assert briefing["weather"]["city"] == "北京"
        assert briefing["todos"]["open_count"] == 1
        assert briefing["reminders"]["pending_count"] == 1


# ===========================================================================
# 6. AsyncAgentWorkerManager (High-Risk Confirm, Queue, Cancel, Timeout, Voice Notice)
# ===========================================================================


async def test_async_worker_lifecycle_queue_cancel_timeout_and_voice_notices(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    sandbox, dirs = _make_sandbox(tmp_path, settings=settings)

    launched_cmds: list[tuple[list[str], Path]] = []
    toasts: list[tuple[str, str]] = []
    job1_gate = asyncio.Event()
    job1_started = asyncio.Event()

    async def _fake_launcher(cmd: list[str], cwd: Path) -> FakeSubprocess:
        launched_cmds.append((cmd, cwd))
        idx = len(launched_cmds)
        if idx == 1:
            job1_started.set()

            def _produce_file() -> None:
                (cwd / "summary_out.txt").write_text("done", encoding="utf-8")

            return FakeSubprocess(
                stdout=json.dumps({"status": "SUCCESS", "response": "已完成桌面表格汇总。"}).encode("utf-8"),
                returncode=0,
                block_event=job1_gate,
                on_run=_produce_file,
            )
        return FakeSubprocess(
            stdout=json.dumps({"status": "SUCCESS", "response": "第二个任务完成。"}).encode("utf-8"),
            returncode=0,
        )

    toolbox = create_agent_toolbox(
        settings,
        sandbox=sandbox,
        process_launcher=_fake_launcher,
        toast_fn=lambda t, b: toasts.append((t, b)) or True,
        worker_timeout_s=5.0,
    )
    reg = toolbox.registry
    wm = toolbox.worker_manager

    try:
        # Escaping workdir rejected BEFORE creating PendingAction
        bad_res = await reg.execute(
            "submit_background_task",
            {"title": "坏任务", "instruction": "读取系统盘", "workdir": r"C:\Windows"},
            session_id="s_bg",
        )
        assert bad_res["status"] == "denied"
        assert toolbox.confirmations.get_pending_for_session("s_bg") is None

        # Valid submission requires high-risk confirmation
        p1 = await reg.execute(
            "submit_background_task",
            {"title": "整理桌面表格", "instruction": "合并所有 CSV 文件", "workdir": "desktop"},
            session_id="s_bg",
        )
        assert p1["status"] == "pending_confirmation"
        assert len(launched_cmds) == 0

        # Approve and run job 1
        r1 = await reg.run_confirmed(p1["confirmation_id"])
        assert r1["status"] == "queued"
        job1_id = r1["job_id"]
        await asyncio.wait_for(job1_started.wait(), timeout=2.0)

        # Submit & approve job 2 and job 3 while job 1 is running -> concurrency 1 queues them!
        p2 = await reg.execute(
            "submit_background_task",
            {"title": "任务二", "instruction": "整理下载", "workdir": "downloads"},
            session_id="s_bg",
        )
        r2 = await reg.run_confirmed(p2["confirmation_id"])
        job2_id = r2["job_id"]

        p3 = await reg.execute(
            "submit_background_task",
            {"title": "待取消任务三", "instruction": "不要跑", "workdir": "workspace"},
            session_id="s_bg",
        )
        r3 = await reg.run_confirmed(p3["confirmation_id"])
        job3_id = r3["job_id"]

        assert len(launched_cmds) == 1  # Strictly concurrency 1!
        assert wm.get_job(job1_id)["status"] == "running"  # type: ignore[index]
        assert wm.get_job(job2_id)["status"] == "queued"  # type: ignore[index]

        # Cancel queued job 3 before it starts
        cancel_res = await wm.cancel_job(job3_id)
        assert cancel_res["job_status"] == "cancelled"

        # Unblock job 1 -> both job 1 and job 2 finish sequentially
        job1_gate.set()
        await wm.wait_for_idle(timeout=5.0)

        assert len(launched_cmds) == 2  # job 3 never spawned!
        cmd1, cwd1 = launched_cmds[0]
        assert cwd1 == dirs["desktop"].resolve()
        assert "--dangerously-skip-permissions" not in cmd1
        assert "--add-dir" in cmd1
        assert str(dirs["desktop"].resolve()) in cmd1
        assert "--output-format" in cmd1 and "json" in cmd1

        j1 = wm.get_job(job1_id)
        assert j1 is not None
        assert j1["status"] == "completed"
        assert "已完成桌面表格汇总" in j1["output_summary"]
        assert "summary_out.txt" in j1["output_files"]
        assert wm.get_job(job2_id)["status"] == "completed"  # type: ignore[index]
        assert wm.get_job(job3_id)["status"] == "cancelled"  # type: ignore[index]

        # check_background_tasks tool (read_only)
        chk = await reg.execute("check_background_tasks", {"job_id": job1_id})
        assert chk["status"] == "ok" and chk["job"]["status"] == "completed"

        # Toast fired & voice notices returned once
        assert len(toasts) == 2
        notices = wm.pop_finished_voice_notices()
        assert [n["job_id"] for n in notices] == [job1_id, job2_id]
        assert wm.pop_finished_voice_notices() == []
    finally:
        await toolbox.close()


async def test_async_worker_timeout_and_running_cancel(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    sandbox, _ = _make_sandbox(tmp_path, settings=settings)

    # 1) Timeout test
    hang_proc = FakeSubprocess(block_event=asyncio.Event())

    async def _timeout_launcher(cmd: list[str], cwd: Path) -> FakeSubprocess:
        return hang_proc

    wm_timeout = AsyncAgentWorkerManager(
        settings=settings,
        sandbox=sandbox,
        db_path=tmp_path / "data" / "timeout.db",
        timeout_s=0.1,
        process_launcher=_timeout_launcher,
        toast_fn=lambda t, b: True,
    )
    try:
        job = await wm_timeout.enqueue_job(title="超时任务", instruction="死循环", workdir="workspace")
        await wm_timeout.wait_for_idle(timeout=3.0)
        done = wm_timeout.get_job(job["job_id"])
        assert done is not None
        assert done["status"] == "timeout"
        assert hang_proc.killed is True
        notices = wm_timeout.pop_finished_voice_notices()
        assert len(notices) == 1 and notices[0]["status"] == "timeout"
    finally:
        await wm_timeout.stop()

    # 2) Cancel actively running job
    started = asyncio.Event()
    run_proc = FakeSubprocess(block_event=asyncio.Event())

    async def _cancel_launcher(cmd: list[str], cwd: Path) -> FakeSubprocess:
        started.set()
        return run_proc

    wm_cancel = AsyncAgentWorkerManager(
        settings=settings,
        sandbox=sandbox,
        db_path=tmp_path / "data" / "cancel.db",
        timeout_s=10.0,
        process_launcher=_cancel_launcher,
        toast_fn=lambda t, b: True,
    )
    try:
        job = await wm_cancel.enqueue_job(title="运行中取消", instruction="长任务", workdir="workspace")
        await asyncio.wait_for(started.wait(), timeout=2.0)
        res = await wm_cancel.cancel_job(job["job_id"])
        assert res["job_status"] == "cancelled"
        await wm_cancel.wait_for_idle(timeout=3.0)
        assert run_proc.killed is True
        final = wm_cancel.get_job(job["job_id"])
        assert final is not None and final["status"] == "cancelled"
    finally:
        await wm_cancel.stop()

    # 3) Non-zero exit code -> failed status + voice notice
    async def _fail_launcher(cmd: list[str], cwd: Path) -> FakeSubprocess:
        return FakeSubprocess(stderr=b"boom error", returncode=1)

    wm_fail = AsyncAgentWorkerManager(
        settings=settings,
        sandbox=sandbox,
        db_path=tmp_path / "data" / "fail.db",
        timeout_s=5.0,
        process_launcher=_fail_launcher,
        toast_fn=lambda t, b: True,
    )
    try:
        job = await wm_fail.enqueue_job(title="失败任务", instruction="执行失败", workdir="workspace")
        await wm_fail.wait_for_idle(timeout=3.0)
        final = wm_fail.get_job(job["job_id"])
        assert final is not None and final["status"] == "failed"
        assert "boom error" in final["error"]
        notices = wm_fail.pop_finished_voice_notices()
        assert len(notices) == 1 and notices[0]["status"] == "failed"
    finally:
        await wm_fail.stop()


# ===========================================================================
# 7. Verifier Regression Tests (Move-Dir Root Protection, Concurrent Confirm,
#    Worker Pre-Launch Failure / In-Flight Cancel, TZ-Aware Time, Partial Weather)
# ===========================================================================


async def test_move_directory_cannot_trash_sandbox_root_or_move_into_self(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    settings = _make_settings(tmp_path)
    sandbox, dirs = _make_sandbox(tmp_path, settings=settings)
    trashed: list[str] = []
    monkeypatch.setattr(tools_files_mod, "send2trash", lambda p: trashed.append(str(p)))

    ft = FileTools(sandbox)
    reg = ToolRegistry(settings=settings, audit_logger=AgentAuditLogger(tmp_path / "data" / "assistant.db"))
    reg.register_many(ft.build_tool_specs())

    # 1) Moving desktop/mydir to "downloads" must move into downloads/mydir, NEVER trash Downloads!
    mydir = dirs["desktop"] / "mydir"
    mydir.mkdir()
    (mydir / "file.txt").write_text("hello", encoding="utf-8")
    (dirs["downloads"] / "keep_existing.txt").write_text("precious", encoding="utf-8")

    res = await reg.execute("move_or_rename_file", {"src_path": "desktop/mydir", "dst_path": "downloads"})
    assert res["status"] == "ok"
    assert (dirs["downloads"] / "mydir" / "file.txt").exists()
    assert (dirs["downloads"] / "keep_existing.txt").exists()
    assert trashed == []

    # 2) Moving a directory into its own subdirectory must be denied
    nested = dirs["downloads"] / "mydir" / "sub"
    nested.mkdir()
    res_self = await reg.execute(
        "move_or_rename_file",
        {"src_path": str(dirs["downloads"] / "mydir"), "dst_path": str(nested)},
    )
    assert res_self["status"] == "denied"

    # 3) Moving into a non-existent configured root itself must be denied
    missing_root = tmp_path / "sandbox" / "extra_root"
    sb2 = PathSandbox(
        settings=settings,
        folder_aliases={"desktop": dirs["desktop"], "extra": missing_root},
    )
    ft2 = FileTools(sb2)
    reg2 = ToolRegistry(settings=settings)
    reg2.register_many(ft2.build_tool_specs())
    d2 = dirs["desktop"] / "dir2"
    d2.mkdir()
    res_root = await reg2.execute(
        "move_or_rename_file",
        {"src_path": str(d2), "dst_path": str(missing_root)},
    )
    assert res_root["status"] == "denied"


async def test_run_confirmed_concurrent_double_execution_prevented(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    cm = ConfirmationManager(settings=settings, db_path=tmp_path / "data" / "assistant.db")
    reg = ToolRegistry(settings=settings, confirmations=cm)

    calls = 0
    gate = asyncio.Event()
    started = asyncio.Event()

    async def _slow_high_risk(target: str = "", _confirmed: bool = False) -> dict[str, Any]:
        nonlocal calls
        calls += 1
        started.set()
        await gate.wait()
        return {"status": "ok", "target": target}

    reg.register(
        ToolSpec(
            name="slow_danger",
            description="slow danger",
            parameters_schema={"type": "object", "properties": {"target": {"type": "string"}}},
            risk="high_risk",
            handler=_slow_high_risk,
        )
    )

    pending = await reg.execute("slow_danger", {"target": "x"}, session_id="s_race")
    cid = pending["confirmation_id"]

    t1 = asyncio.create_task(reg.run_confirmed(cid))
    await asyncio.wait_for(started.wait(), timeout=2.0)
    # Concurrent second call while first is still executing must be rejected immediately
    r2 = await reg.run_confirmed(cid)
    assert r2["status"] == "error"
    assert r2["reason"] == "already_executing"

    gate.set()
    r1 = await t1
    assert r1["status"] == "ok"
    assert calls == 1

    # Also verify simultaneous gather() calls only run once
    pending2 = await reg.execute("slow_danger", {"target": "y"}, session_id="s_race")
    cid2 = pending2["confirmation_id"]
    calls = 0
    gate.set()
    res_a, res_b = await asyncio.gather(reg.run_confirmed(cid2), reg.run_confirmed(cid2))
    statuses = sorted([res_a["status"], res_b["status"]])
    assert statuses == ["error", "ok"]
    assert calls == 1


async def test_async_worker_workdir_error_and_inflight_launch_cancel(tmp_path: Path) -> None:
    settings = _make_settings(tmp_path)
    sandbox, dirs = _make_sandbox(tmp_path, settings=settings)

    # 1) Workdir preparation failure marks job 'failed' instead of staying stuck in 'queued'
    blocking_file = dirs["workspace"] / "not_a_dir"
    blocking_file.write_text("file blocking mkdir", encoding="utf-8")

    wm_err = AsyncAgentWorkerManager(
        settings=settings,
        sandbox=sandbox,
        db_path=tmp_path / "data" / "workdir_err.db",
        timeout_s=5.0,
        process_launcher=lambda cmd, cwd: FakeSubprocess(),  # type: ignore[arg-type,return-value]
        toast_fn=lambda t, b: True,
    )
    try:
        job = await wm_err.enqueue_job(
            title="坏目录",
            instruction="测试失败",
            workdir=str(blocking_file / "nested"),
        )
        await wm_err.wait_for_idle(timeout=3.0)
        final = wm_err.get_job(job["job_id"])
        assert final is not None
        assert final["status"] == "failed"
        assert "准备工作目录失败" in final["error"]
        assert len(wm_err.pop_finished_voice_notices()) == 1
    finally:
        await wm_err.stop()

    # 2) Cancel arriving while launcher is in-flight kills proc immediately & skips communicate()
    launch_entered = asyncio.Event()
    release_launch = asyncio.Event()
    comm_called = False

    class _StrictCancelProc(FakeSubprocess):
        async def communicate(self) -> tuple[bytes, bytes]:
            nonlocal comm_called
            comm_called = True
            return await super().communicate()

    created_proc = _StrictCancelProc(stdout=b'{"response":"should not run"}', returncode=0)

    async def _slow_launcher(cmd: list[str], cwd: Path) -> FakeSubprocess:
        launch_entered.set()
        await release_launch.wait()
        return created_proc

    wm_cancel = AsyncAgentWorkerManager(
        settings=settings,
        sandbox=sandbox,
        db_path=tmp_path / "data" / "inflight_cancel.db",
        timeout_s=5.0,
        process_launcher=_slow_launcher,
        toast_fn=lambda t, b: True,
    )
    try:
        job = await wm_cancel.enqueue_job(title="启动中取消", instruction="测试", workdir="workspace")
        await asyncio.wait_for(launch_entered.wait(), timeout=2.0)
        c_res = await wm_cancel.cancel_job(job["job_id"])
        assert c_res["job_status"] == "cancelled"
        release_launch.set()
        await wm_cancel.wait_for_idle(timeout=3.0)
        assert created_proc.killed is True
        assert comm_called is False
        final = wm_cancel.get_job(job["job_id"])
        assert final is not None and final["status"] == "cancelled"
    finally:
        await wm_cancel.stop()


async def test_tz_aware_chinese_time_and_partial_weather_arrays(tmp_path: Path) -> None:
    # 1) Offset-aware datetime passed to parse_chinese_time never raises TypeError
    tz_bj = timezone(timedelta(hours=8))
    aware_ref = datetime(2026, 12, 11, 14, 0, 0, tzinfo=tz_bj)
    dt1 = parse_chinese_time("5点", now=aware_ref)
    assert dt1 == datetime(2026, 12, 12, 5, 0, 0, tzinfo=tz_bj)
    dt2 = parse_chinese_time("1月5日9点", now=aware_ref)
    assert dt2 == datetime(2027, 1, 5, 9, 0, 0, tzinfo=tz_bj)
    dt3 = parse_chinese_time("2026-12-20 10:00", now=aware_ref)
    assert dt3.tzinfo == tz_bj

    # 2) Partial Open-Meteo daily arrays (missing optional fields / shorter list) don't crash
    def _partial_weather_handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if "geocoding-api.open-meteo.com" in url:
            return httpx.Response(
                200,
                json={"results": [{"name": "上海", "country": "中国", "latitude": 31.2, "longitude": 121.5}]},
            )
        return httpx.Response(
            200,
            json={
                "current": {"temperature_2m": 16.0, "weather_code": 2},
                "daily": {
                    "time": ["2026-12-11", "2026-12-12"],
                    "temperature_2m_max": [18.0],  # intentionally shorter than time!
                    # temperature_2m_min & precipitation_probability_max intentionally omitted!
                },
            },
        )

    transport = httpx.MockTransport(_partial_weather_handler)
    async with httpx.AsyncClient(transport=transport) as client:
        web = WebTools(settings=_make_settings(tmp_path), http_client=client)
        w = await web.get_weather("上海")
        assert w["status"] == "ok"
        assert w["today"]["temp_max_c"] == 18.0
        assert w["today"]["precip_probability_pct"] is None
        assert w["tomorrow"]["temp_max_c"] is None
        assert w["tomorrow"]["temp_min_c"] is None
