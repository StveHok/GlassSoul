from __future__ import annotations

import asyncio
import base64
import json
import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import BASE_DIR, Settings
from app.main import PC_PLUGIN_TOOL_NAMES, create_app
from app.services.agent import PathSandbox, create_agent_toolbox
from app.services.agent.tools_notes_todos import NotesTodosStore
from app.services.memory.store import (
    AUTO_SECTION_HEADING,
    TieredMemoryStore,
)
from app.services.pairing import (
    MDNS_SERVICE_TYPE,
    PairingManager,
    build_pairing_payload,
    render_qr_svg,
    render_qr_terminal,
)
from app.services.persona import PersonaManager, PersonaProfile
from app.services.security import IpSecurityGuard, is_public_allowed_route
from app.services.sync import SyncCoordinator, merge_markdown_with_auto_section
from app.services.tts import MiMoTTSProvider, create_tts_provider
from app.services.tts.local_stubs import build_tts_cache_salt, resolve_persona_tts_settings
from app.services.tts.mimo_provider import (
    MIMO_API_URL,
    MIMO_DEFAULT_MODEL,
    MIMO_DEFAULT_VOICE,
    MIMO_VOICE_DESIGN_MODEL,
)
from tests.conftest import FakeASR, FakeEngine, FakeTTSProvider, make_jpeg_bytes

TOKEN = "glasssoul-test-secret-token-2026"
AUTH = {"Authorization": f"Bearer {TOKEN}"}
PUB_HEADERS = {"X-Public-Edge": "1", "X-Real-IP": "2403:d400::77", **AUTH}


class _FakeAsyncZeroconf:
    def __init__(self, *, fail_on_register: bool = False) -> None:
        self.fail_on_register = fail_on_register
        self.registered: list[Any] = []
        self.unregistered: list[Any] = []
        self.closed: bool = False

    async def async_register_service(self, info: Any, allow_name_change: bool = False) -> None:
        if self.fail_on_register:
            raise OSError("UDP multicast port 5353 blocked")
        self.registered.append(info)

    async def async_unregister_service(self, info: Any) -> None:
        self.unregistered.append(info)

    async def async_close(self) -> None:
        self.closed = True


class _FakeWorkerProc:
    def __init__(self, stdout_payload: bytes) -> None:
        self.pid = 77777
        self.returncode: int | None = None
        self._stdout_payload = stdout_payload

    async def communicate(self) -> tuple[bytes, bytes]:
        await asyncio.sleep(0.01)
        self.returncode = 0
        return self._stdout_payload, b""

    def kill(self) -> None:
        self.returncode = -9


def _make_plugin_app(
    tmp_path: Path,
    *,
    pc_agent_enabled: bool = True,
    pc_agent_allow_public: bool = True,
    public_hardening: bool = True,
    mdns_enabled: bool = False,
    max_upload_bytes: int = 10 * 1024 * 1024,
    security: IpSecurityGuard | None = None,
    zeroconf_factory: Any = None,
    process_launcher: Any = None,
    trash_fn: Any = None,
):
    sandbox_root = tmp_path / "workspace"
    desktop_dir = sandbox_root / "Desktop"
    desktop_dir.mkdir(parents=True, exist_ok=True)
    downloads_dir = sandbox_root / "Downloads"
    downloads_dir.mkdir(parents=True, exist_ok=True)

    settings = Settings(
        _env_file=None,
        gateway_token=TOKEN,
        active_engine="agy",
        agy_prewarm_on_startup=False,
        agy_on_demand_standby=True,
        agy_idle_sleep_s=0,
        public_hardening=public_hardening,
        max_upload_bytes=max_upload_bytes,
        mdns_enabled=mdns_enabled,
        embedded_ddns_enabled=False,
        pc_agent_enabled=pc_agent_enabled,
        pc_agent_allow_public=pc_agent_allow_public,
        pc_agent_allowed_dirs=str(sandbox_root),
        data_dir=str(tmp_path / "data"),
    )

    sandbox = PathSandbox(
        allowed_roots=[desktop_dir, downloads_dir, sandbox_root],
        folder_aliases={"desktop": desktop_dir, "downloads": downloads_dir, "workspace": sandbox_root},
    )
    toolbox = create_agent_toolbox(
        settings,
        sandbox=sandbox,
        process_launcher=process_launcher,
        toast_fn=lambda _t, _b: True,
        reminder_interval_s=60.0,
    )
    if trash_fn is not None:
        toolbox.file_tools._trash_fn = trash_fn

    pairing = PairingManager(
        settings,
        device_name="Lab-Workstation",
        zeroconf_factory=zeroconf_factory,
    )

    app = create_app(
        settings=settings,
        asr=FakeASR(),  # type: ignore[arg-type]
        agy_engine=FakeEngine("agy", "gemini-4-hydrogen-low"),
        openai_engine=FakeEngine("openai_compat", "deepseek-chat"),
        tts_provider=FakeTTSProvider(),
        security=security,
        agent_toolbox=toolbox,
        pairing_manager=pairing,
        env_path=tmp_path / ".env",
    )
    return app, settings, desktop_dir


# ---------------------------------------------------------------------------
# 1. Backward-Compatible Schema Auto-Migration Tests
# ---------------------------------------------------------------------------


def test_legacy_sqlite_and_persona_auto_migration(tmp_path: Path):
    mem_dir = tmp_path / "memory"
    mem_dir.mkdir(parents=True, exist_ok=True)
    mem_db = mem_dir / "memory.db"

    # Build legacy memory.db WITHOUT sync/decay columns or diary_entries table
    conn = sqlite3.connect(str(mem_db))
    conn.executescript(
        """
        CREATE TABLE memories (
            id TEXT PRIMARY KEY,
            kind TEXT NOT NULL,
            content TEXT NOT NULL,
            tags TEXT NOT NULL DEFAULT '[]',
            source_session TEXT NOT NULL DEFAULT '',
            importance REAL NOT NULL DEFAULT 0.5,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL,
            archived INTEGER NOT NULL DEFAULT 0
        );
        CREATE VIRTUAL TABLE memories_fts USING fts5(
            memory_id UNINDEXED, tokens, tags_tokens, tokenize='unicode61 remove_diacritics 0'
        );
        CREATE TABLE visual_memories (
            id TEXT PRIMARY KEY,
            memory_id TEXT NOT NULL,
            photo_relpath TEXT NOT NULL,
            title TEXT NOT NULL DEFAULT '',
            summary TEXT NOT NULL DEFAULT '',
            objects_json TEXT NOT NULL DEFAULT '[]',
            location_hint TEXT NOT NULL DEFAULT '',
            captured_at TEXT NOT NULL,
            FOREIGN KEY(memory_id) REFERENCES memories(id) ON DELETE CASCADE
        );
        INSERT INTO memories VALUES (
            'mem_legacy1', 'fact', '旧版记忆内容', '["旧版"]', 's0', 0.8,
            '2026-10-01T08:00:00+08:00', '2026-10-01T08:00:00+08:00', 0
        );
        INSERT INTO visual_memories VALUES (
            'vis_legacy1', 'mem_legacy1', 'visuals/legacy.jpg', '旧图', '旧描述', '["杯子"]', '书桌',
            '2026-10-01T08:00:00+08:00'
        );
        """
    )
    conn.commit()
    conn.close()

    # Build legacy assistant.db WITHOUT sync_id / updated_at_ms / deleted / repeat_rule
    assist_db = tmp_path / "assistant.db"
    aconn = sqlite3.connect(str(assist_db))
    aconn.executescript(
        """
        CREATE TABLE todos (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            title TEXT NOT NULL,
            due_at TEXT NOT NULL DEFAULT '',
            priority TEXT NOT NULL DEFAULT 'normal',
            status TEXT NOT NULL DEFAULT 'open',
            created_at TEXT NOT NULL,
            completed_at TEXT
        );
        CREATE TABLE flash_notes (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            content TEXT NOT NULL,
            tags TEXT NOT NULL DEFAULT '',
            created_at TEXT NOT NULL
        );
        CREATE TABLE reminders (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            message TEXT NOT NULL,
            remind_at TEXT NOT NULL,
            remind_at_ts REAL NOT NULL,
            status TEXT NOT NULL DEFAULT 'pending',
            toast_sent INTEGER NOT NULL DEFAULT 0,
            notified_voice INTEGER NOT NULL DEFAULT 0,
            created_at TEXT NOT NULL,
            fired_at TEXT
        );
        INSERT INTO todos(title, created_at) VALUES ('旧待办', '2026-10-01 09:00:00');
        INSERT INTO flash_notes(content, tags, created_at) VALUES ('旧笔记', 'tag1', '2026-10-01 09:00:00');
        INSERT INTO reminders(message, remind_at, remind_at_ts, created_at)
        VALUES ('旧提醒', '2026-10-02 09:00:00', 1790902800.0, '2026-10-01 09:00:00');
        """
    )
    aconn.commit()
    aconn.close()

    # Build legacy persona json WITHOUT updated_at_ms / deleted
    p_dir = tmp_path / "personas"
    p_dir.mkdir(parents=True, exist_ok=True)
    (p_dir / "legacy_bot.json").write_text(
        json.dumps(
            {
                "id": "legacy_bot",
                "name": "旧人格",
                "aliases": ["旧人格"],
                "system_prompt": "你好",
                "created_at": "2026-10-01T08:00:00+08:00",
                "updated_at": "2026-10-01T08:00:00+08:00",
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    with TieredMemoryStore(mem_dir) as mstore:
        mems = mstore.list_memories_since(0)
        assert len(mems) == 1
        assert mems[0].id == "mem_legacy1"
        assert mems[0].updated_at_ms > 0
        assert mems[0].deleted is False
        assert mems[0].decay_score == 1.0

        vis = mstore.list_visual_memories_since(0)
        assert len(vis) == 1
        assert vis[0].id == "vis_legacy1"
        assert vis[0].updated_at_ms > 0

        # Diary table works immediately
        diary = mstore.upsert_diary_entry(
            {"date_str": "2026-12-11", "persona_id": "dafeiyu", "title": "测试日记", "body": "今天很开心"}
        )
        assert len(mstore.list_diary_entries()) == 1
        assert mstore.list_diary_entries()[0].id == diary.id

    nstore = NotesTodosStore(assist_db)
    todos = nstore.list_todos_since(0)
    assert len(todos) == 1 and todos[0]["id"].startswith("todo_") and todos[0]["updated_at_ms"] > 0
    notes = nstore.list_notes_since(0)
    assert len(notes) == 1 and notes[0]["id"].startswith("note_") and notes[0]["updated_at_ms"] > 0
    rems = nstore.list_reminders_since(0)
    assert len(rems) == 1 and rems[0]["id"].startswith("rem_") and rems[0]["repeat_rule"] == ""

    pmgr = PersonaManager(p_dir)
    loaded = pmgr.get("legacy_bot")
    assert loaded is not None
    assert loaded.updated_at_ms > 0
    assert loaded.deleted is False


# ---------------------------------------------------------------------------
# 2. Markdown `## 自动沉淀` Union Merge Tests
# ---------------------------------------------------------------------------


def test_markdown_merge_newer_body_and_auto_section_union():
    local_md = (
        "# 用户画像\n\n"
        "- 称呼：旧称呼\n\n"
        f"{AUTO_SECTION_HEADING}\n"
        "- 喜欢喝冰美式\n"
        "- 电脑在实验室\n\n"
        "## 我的私人备注\n"
        "- 保留底部段落\n"
    )
    incoming_md = (
        "# 用户画像\n\n"
        "- 称呼：阿明\n\n"
        f"{AUTO_SECTION_HEADING}\n"
        "- 喜欢喝冰美式。\n"  # punctuation duplicate of local
        "- 对花生过敏\n\n"
        "## 我的私人备注\n"
        "- 手机端新备注\n"
    )

    # Case 1: Incoming is newer -> incoming main body wins, auto bullets are deduplicated union!
    merged, merged_ts, changed = merge_markdown_with_auto_section(local_md, 1000, incoming_md, 2000)
    assert changed is True
    assert merged_ts == 2001  # Strictly newer than both sides since two-way merge occurred
    assert "称呼：阿明" in merged
    assert "称呼：旧称呼" not in merged
    assert "手机端新备注" in merged
    assert "喜欢喝冰美式" in merged
    assert "电脑在实验室" in merged
    assert "对花生过敏" in merged
    # Deduplicated: 冰美式 only appears once
    assert merged.count("冰美式") == 1

    # Case 2: Local is newer -> local main body wins, still pulls incoming's new auto fact!
    merged2, merged_ts2, changed2 = merge_markdown_with_auto_section(local_md, 3000, incoming_md, 2000)
    assert changed2 is True
    assert merged_ts2 == 3001
    assert "称呼：旧称呼" in merged2
    assert "保留底部段落" in merged2
    assert "电脑在实验室" in merged2
    assert "对花生过敏" in merged2
    assert merged2.count("冰美式") == 1

    # Case 3: Local is newer and incoming has NO new facts -> unchanged
    merged3, merged_ts3, changed3 = merge_markdown_with_auto_section(
        local_md, 3000, "# 用户画像\n- 称呼：旧\n\n## 自动沉淀\n- 喜欢喝冰美式\n", 1000
    )
    assert changed3 is False
    assert merged_ts3 == 3000
    assert merged3 == local_md


# ---------------------------------------------------------------------------
# 3. Bidirectional LWW, Tombstones, Diaries, Personas & Photo Sync Tests
# ---------------------------------------------------------------------------


def test_sync_delta_lww_tombstones_diaries_markdown_and_photos(tmp_path: Path):
    app, _settings, _desktop = _make_plugin_app(tmp_path)
    client = TestClient(app, client=("127.0.0.1", 51001))
    gw = app.state.gateway

    # Seed PC-side data
    pc_mem = gw.memory_store.add_memory("PC 本地记忆：喜欢猫", kind="fact", tags=["宠物"])
    pc_todo = gw.agent.notes_store.add_todo_sync("PC 待办：交周报", priority="high")["todo"]
    gw.memory_store.put_markdown_file(
        "user_profile.md",
        f"# 用户画像\n- 称呼：PC称呼\n\n{AUTO_SECTION_HEADING}\n- PC 端事实\n",
        updated_at_ms=1000,
    )

    # 1. Phone performs initial bidirectional delta sync
    r1 = client.post(
        "/v1/sync/delta",
        headers=AUTH,
        json={
            "since_ms": 0,
            "device_id": "android-1",
            "changes": {
                "personas": [
                    {
                        "id": "catgirl",
                        "name": "小猫娘",
                        "aliases": ["猫娘"],
                        "system_prompt": "喵喵助手",
                        "updated_at_ms": 2000,
                        "deleted": False,
                    },
                    # Attempt to remotely delete built-in dafeiyu MUST be ignored!
                    {
                        "id": "dafeiyu",
                        "name": "大肥鱼",
                        "updated_at_ms": 9999999999999,
                        "deleted": True,
                    },
                ],
                "memories": [
                    {
                        "id": "mem_phone_1",
                        "kind": "preference",
                        "content": "手机端记忆：只喝冰美式",
                        "tags": ["咖啡"],
                        "importance": 0.9,
                        "updated_at_ms": 2000,
                        "deleted": False,
                        "access_count": 3,
                        "decay_score": 0.95,
                    }
                ],
                "visual_memories": [
                    {
                        "id": "vis_phone_01",
                        "memory_id": "mem_phone_1",
                        "photo_relpath": "visuals/vis_phone_01.jpg",
                        "title": "工位咖啡",
                        "summary": "桌上一杯冰美式",
                        "objects": ["冰美式", "杯子"],
                        "location_hint": "工位",
                        "captured_at": "2026-12-11T14:00:00+08:00",
                        "updated_at_ms": 2100,
                        "deleted": False,
                    }
                ],
                "diary_entries": [
                    {
                        "id": "diary_20261211",
                        "date_str": "2026-12-11",
                        "persona_id": "dafeiyu",
                        "title": "今天喝了冰美式",
                        "body": "陪主人写了一天代码，真充实。",
                        "dream_fragment": "梦见一条发光的蓝色小鲸鱼在咖啡海里游泳。",
                        "photo_ids": ["vis_phone_01"],
                        "mood_snapshot": {"energy": 78, "mood": 45},
                        "stats": {"rice_bowls": 1.4, "turns": 12},
                        "created_at_ms": 2200,
                        "updated_at_ms": 2200,
                        "deleted": False,
                    }
                ],
                "todos": [
                    {
                        "id": "todo_phone_uuid_1",
                        "title": "手机待办：买牛奶",
                        "priority": "normal",
                        "status": "open",
                        "updated_at_ms": 2300,
                        "deleted": False,
                    }
                ],
                "notes": [
                    {
                        "id": "note_phone_uuid_1",
                        "content": "闪念：给眼镜换鼻托",
                        "tags": "硬件,眼镜",
                        "updated_at_ms": 2400,
                        "deleted": False,
                    }
                ],
                "reminders": [
                    {
                        "id": "rem_phone_uuid_1",
                        "message": "喝水提醒",
                        "remind_at": "2026-12-12 09:00:00",
                        "remind_at_ts": 1797037200.0,
                        "status": "pending",
                        "repeat_rule": "daily",
                        "updated_at_ms": 2500,
                        "deleted": False,
                    }
                ],
                "markdown_files": {
                    "user_profile.md": {
                        "content": f"# 用户画像\n- 称呼：手机新称呼\n\n{AUTO_SECTION_HEADING}\n- 手机端事实\n",
                        "updated_at_ms": 2600,
                    },
                    "../evil.md": {
                        "content": "hack",
                        "updated_at_ms": 9999,
                    },
                },
            },
        },
    )
    assert r1.status_code == 200
    body1 = r1.json()
    assert body1["ok"] is True
    assert body1["server_time_ms"] > 0
    assert body1["applied_counts"]["personas"] == 1  # catgirl applied, dafeiyu delete blocked!
    assert body1["applied_counts"]["memories"] == 1
    assert body1["applied_counts"]["visual_memories"] == 1
    assert body1["applied_counts"]["diary_entries"] == 1
    assert body1["applied_counts"]["todos"] == 1
    assert body1["applied_counts"]["notes"] == 1
    assert body1["applied_counts"]["reminders"] == 1
    assert body1["applied_counts"]["markdown_files"] == 1
    assert "vis_phone_01" in body1["missing_visual_photos"]

    # Built-in dafeiyu still alive!
    assert gw.persona_manager.get("dafeiyu") is not None
    assert gw.persona_manager.get("catgirl") is not None

    # PC's existing memory and todo returned to phone
    returned_mem_ids = {m["id"] for m in body1["changes"]["memories"]}
    assert pc_mem.id in returned_mem_ids
    returned_todo_ids = {t["id"] for t in body1["changes"]["todos"]}
    assert pc_todo["sync_id"] in returned_todo_ids

    # Markdown merged both PC and Phone auto facts!
    md_out = body1["changes"]["markdown_files"]["user_profile.md"]
    assert "称呼：手机新称呼" in md_out["content"]
    assert "PC 端事实" in md_out["content"]
    assert "手机端事实" in md_out["content"]
    assert md_out["updated_at_ms"] == 2601

    # Diary endpoint lists synced diary
    r_diaries = client.get("/v1/memory/diaries")
    assert r_diaries.status_code == 200
    diaries = r_diaries.json()["diaries"]
    assert len(diaries) == 1
    assert diaries[0]["id"] == "diary_20261211"
    assert "蓝色小鲸鱼" in diaries[0]["dream_fragment"]

    # 2. Upload visual photo (multipart) and verify download + cleared from missing_visual_photos
    jpg = make_jpeg_bytes(64, 48)
    r_up = client.post(
        "/v1/sync/visuals/vis_phone_01/photo",
        headers=AUTH,
        files={"image": ("vis_phone_01.jpg", jpg, "image/jpeg")},
    )
    assert r_up.status_code == 200
    assert r_up.json()["bytes"] == len(jpg)

    r_dl = client.get("/v1/sync/visuals/vis_phone_01/photo", headers=AUTH)
    assert r_dl.status_code == 200
    assert r_dl.content == jpg

    # Also test raw JPEG upload on a second visual memory
    r_raw = client.post(
        "/v1/sync/visuals/vis_phone_02/photo",
        headers={**AUTH, "Content-Type": "image/jpeg"},
        content=jpg,
    )
    assert r_raw.status_code == 200

    # 3. Test LWW conflict + Tombstone non-resurrection + Tie-break deletion!
    # Equal timestamp tombstone beats active record (2000 == 2000 with deleted=True)
    r2 = client.post(
        "/v1/sync/delta",
        headers=AUTH,
        json={
            "since_ms": 0,
            "device_id": "android-1",
            "changes": {
                "memories": [
                    {
                        "id": "mem_phone_1",
                        "kind": "preference",
                        "content": "手机端记忆：只喝冰美式",
                        "updated_at_ms": 2000,
                        "deleted": True,
                    }
                ],
                "personas": [
                    {
                        "id": "catgirl",
                        "name": "小猫娘",
                        "updated_at_ms": 2000,
                        "deleted": True,
                    }
                ],
                "todos": [
                    {
                        "id": "todo_phone_uuid_1",
                        "title": "手机待办：买牛奶",
                        "updated_at_ms": 2300,
                        "deleted": True,
                    }
                ],
            },
        },
    )
    assert r2.status_code == 200
    assert r2.json()["applied_counts"]["memories"] == 1
    assert r2.json()["applied_counts"]["personas"] == 1
    assert r2.json()["applied_counts"]["todos"] == 1
    assert "vis_phone_01" not in r2.json()["missing_visual_photos"]

    # Tombstoned records MUST NOT appear in normal queries!
    assert gw.memory_store.recall("冰美式") == []
    assert all(m.id != "mem_phone_1" for m in gw.memory_store.list_memories(include_archived=True))
    assert gw.persona_manager.get("catgirl") is None
    assert all(p.id != "catgirl" for p in gw.persona_manager.list())
    assert gw.persona_manager.match_alias("切换猫娘") is None
    assert all(t["sync_id"] != "todo_phone_uuid_1" for t in gw.agent.notes_store.list_todos_sync("all")["todos"])

    # Stale non-deleted update (1999 <= 2000) MUST NOT resurrect deleted tombstone!
    r3 = client.post(
        "/v1/sync/delta",
        headers=AUTH,
        json={
            "since_ms": 1999,
            "device_id": "android-stale",
            "changes": {
                "memories": [
                    {
                        "id": "mem_phone_1",
                        "kind": "preference",
                        "content": "尝试复活旧记忆",
                        "updated_at_ms": 1999,
                        "deleted": False,
                    }
                ],
                "personas": [
                    {
                        "id": "catgirl",
                        "name": "复活小猫娘",
                        "updated_at_ms": 2000,  # Equal ts, non-deleted MUST NOT beat tombstone!
                        "deleted": False,
                    }
                ],
            },
        },
    )
    assert r3.status_code == 200
    assert r3.json()["applied_counts"]["memories"] == 0
    assert r3.json()["applied_counts"]["personas"] == 0
    assert gw.memory_store.recall("冰美式") == []
    assert gw.persona_manager.get("catgirl") is None
    # Server sends back the tombstones so stale device converges!
    tomb_mems = [m for m in r3.json()["changes"]["memories"] if m["id"] == "mem_phone_1"]
    assert len(tomb_mems) == 1 and tomb_mems[0]["deleted"] is True
    tomb_personas = [p for p in r3.json()["changes"]["personas"] if p["id"] == "catgirl"]
    assert len(tomb_personas) == 1 and tomb_personas[0]["deleted"] is True

    # Syncing reminder pending -> fired MUST mark notified_voice=1 & toast_sent=1 so PC doesn't re-announce
    r_rem_fired = client.post(
        "/v1/sync/delta",
        headers=AUTH,
        json={
            "since_ms": 2500,
            "device_id": "android-1",
            "changes": {
                "reminders": [
                    {
                        "id": "rem_phone_uuid_1",
                        "message": "喝水提醒",
                        "remind_at": "2026-12-12 09:00:00",
                        "remind_at_ts": 1797037200.0,
                        "status": "fired",
                        "repeat_rule": "daily",
                        "fired_at": "2026-12-12 09:00:01",
                        "updated_at_ms": 3000,
                        "deleted": False,
                    }
                ]
            },
        },
    )
    assert r_rem_fired.status_code == 200
    assert r_rem_fired.json()["applied_counts"]["reminders"] == 1
    assert gw.agent.notes_store.pop_due_voice_notices_sync() == []

    # Rescheduling a repeating reminder fired -> pending resets notified_voice=0 & toast_sent=0
    r_rem_resched = client.post(
        "/v1/sync/delta",
        headers=AUTH,
        json={
            "since_ms": 3000,
            "device_id": "android-1",
            "changes": {
                "reminders": [
                    {
                        "id": "rem_phone_uuid_1",
                        "message": "喝水提醒",
                        "remind_at": "2026-12-13 09:00:00",
                        "remind_at_ts": 1797123600.0,
                        "status": "pending",
                        "repeat_rule": "daily",
                        "fired_at": None,
                        "updated_at_ms": 3500,
                        "deleted": False,
                    }
                ]
            },
        },
    )
    assert r_rem_resched.status_code == 200
    assert r_rem_resched.json()["applied_counts"]["reminders"] == 1
    rems_all = gw.agent.notes_store.list_reminders_sync(include_fired=True)["reminders"]
    rem_row = next(r for r in rems_all if r["sync_id"] == "rem_phone_uuid_1")
    assert rem_row["status"] == "pending"
    assert rem_row["notified_voice"] == 0
    assert rem_row["toast_sent"] == 0

    # Delete diary via dashboard API -> hidden from list, visible as tombstone in delta!
    r_del_diary = client.delete("/v1/memory/diaries/diary_20261211")
    assert r_del_diary.status_code == 200
    assert client.get("/v1/memory/diaries").json()["diaries"] == []
    r_delta_diary = client.post(
        "/v1/sync/delta",
        headers=AUTH,
        json={"since_ms": 2200, "device_id": "android-1", "changes": {}},
    )
    assert r_delta_diary.status_code == 200
    diary_deltas = [d for d in r_delta_diary.json()["changes"]["diary_entries"] if d["id"] == "diary_20261211"]
    assert len(diary_deltas) == 1 and diary_deltas[0]["deleted"] is True

    # Invalid / traversal visual_id rejected
    assert client.post("/v1/sync/visuals/..evil/photo", headers=AUTH, content=jpg).status_code == 400
    assert client.get("/v1/sync/visuals/..evil/photo", headers=AUTH).status_code == 400

    # Deleted visual memory rejects subsequent photo upload & download with 404
    gw.memory_store.sync_upsert_visual_memory(
        {"id": "vis_phone_01", "memory_id": "mem_phone_1", "updated_at_ms": 5000, "deleted": True}
    )
    assert client.post("/v1/sync/visuals/vis_phone_01/photo", headers=AUTH, content=jpg).status_code == 404
    assert client.get("/v1/sync/visuals/vis_phone_01/photo", headers=AUTH).status_code == 404

    # Oversized visual photo upload returns 413
    small_app, _, _ = _make_plugin_app(tmp_path / "small_cap", max_upload_bytes=128)
    small_client = TestClient(small_app, client=("127.0.0.1", 51099))
    assert (
        small_client.post(
            "/v1/sync/visuals/vis_big_01/photo",
            headers=AUTH,
            content=b"\xff\xd8\xff" + (b"0" * 512),
        ).status_code
        == 413
    )


# ---------------------------------------------------------------------------
# 4. PC Plugin API: Capabilities, Execute, High-Risk Approve/Reject, Public Lock & Events
# ---------------------------------------------------------------------------


def test_pc_plugin_capabilities_execute_high_risk_and_public_lock(tmp_path: Path):
    trashed_paths: list[str] = []

    app, settings, desktop = _make_plugin_app(
        tmp_path,
        pc_agent_enabled=True,
        pc_agent_allow_public=True,
        trash_fn=lambda p: trashed_paths.append(p),
    )
    (desktop / "report.txt").write_text("hello glasssoul", encoding="utf-8")
    (desktop / "delete_me.txt").write_text("trash me", encoding="utf-8")
    (desktop / "keep_me.txt").write_text("keep me", encoding="utf-8")

    client = TestClient(app, client=("127.0.0.1", 51002))

    # 1. Capabilities exposes ONLY the 8 PC-specific tools
    r_cap = client.get("/v1/plugin/capabilities", headers=AUTH)
    assert r_cap.status_code == 200
    cap = r_cap.json()
    assert cap["ok"] is True
    assert cap["plugin_version"] == "1.0"
    assert cap["device_name"] == "Lab-Workstation"
    assert cap["pc_tools_available"] is True
    tool_names = [t["function"]["name"] for t in cap["tools"]]
    assert tool_names == list(PC_PLUGIN_TOOL_NAMES)
    assert "add_todo" not in tool_names
    assert "get_weather" not in tool_names

    # 2. Execute read-only PC tool succeeds
    r_list = client.post(
        "/v1/plugin/tools/execute",
        headers=AUTH,
        json={"tool_name": "list_workspace_files", "arguments": {"folder": "desktop"}, "session_id": "phone-s1"},
    )
    assert r_list.status_code == 200
    list_body = r_list.json()
    assert list_body["ok"] is True
    assert list_body["status"] == "ok"
    assert any(f["name"] == "report.txt" for f in list_body["files"])

    # 3. Non-PC tool rejected with 403
    r_forbidden = client.post(
        "/v1/plugin/tools/execute",
        headers=AUTH,
        json={"tool_name": "add_todo", "arguments": {"title": "should fail"}, "session_id": "phone-s1"},
    )
    assert r_forbidden.status_code == 403

    # 4. High-risk tool queues pending confirmation -> approve executes safely
    r_trash = client.post(
        "/v1/plugin/tools/execute",
        headers=AUTH,
        json={
            "tool_name": "trash_files",
            "arguments": {"paths": ["desktop/delete_me.txt"]},
            "session_id": "phone-s1",
        },
    )
    assert r_trash.status_code == 200
    tb = r_trash.json()
    assert tb["status"] == "pending_confirmation"
    cid1 = tb["confirmation_id"]
    assert cid1 and tb["summary"]
    assert trashed_paths == []

    r_approve = client.post(f"/v1/plugin/confirmations/{cid1}/approve", headers=AUTH)
    assert r_approve.status_code == 200
    assert r_approve.json()["ok"] is True
    assert len(trashed_paths) == 1
    assert trashed_paths[0].endswith("delete_me.txt")

    # Duplicate approve -> 409
    assert client.post(f"/v1/plugin/confirmations/{cid1}/approve", headers=AUTH).status_code == 409

    # 5. Queue second high-risk tool -> reject cancels without trashing
    r_trash2 = client.post(
        "/v1/plugin/tools/execute",
        headers=AUTH,
        json={
            "tool_name": "trash_files",
            "arguments": {"paths": ["desktop/keep_me.txt"]},
            "session_id": "phone-s1",
        },
    )
    cid2 = r_trash2.json()["confirmation_id"]
    r_rej = client.post(
        f"/v1/plugin/confirmations/{cid2}/reject",
        headers=AUTH,
        json={"reason": "voice_cancel"},
    )
    assert r_rej.status_code == 200
    assert r_rej.json()["ok"] is True
    assert r_rej.json()["status"] == "rejected"
    assert len(trashed_paths) == 1

    # 6. Public-edge lock enforcement (pc_agent_allow_public=False + X-Public-Edge: 1)
    r_trash3 = client.post(
        "/v1/plugin/tools/execute",
        headers=AUTH,
        json={
            "tool_name": "trash_files",
            "arguments": {"paths": ["desktop/keep_me.txt"]},
            "session_id": "phone-s1",
        },
    )
    cid3 = r_trash3.json()["confirmation_id"]

    settings.pc_agent_allow_public = False

    r_pub_cap = client.get("/v1/plugin/capabilities", headers=PUB_HEADERS)
    assert r_pub_cap.status_code == 200
    assert r_pub_cap.json()["pc_tools_available"] is False
    assert r_pub_cap.json()["unavailable_reason"] == "public_edge_locked"
    assert r_pub_cap.json()["tools"] == []

    r_pub_exec = client.post(
        "/v1/plugin/tools/execute",
        headers=PUB_HEADERS,
        json={"tool_name": "list_workspace_files", "arguments": {"folder": "desktop"}, "session_id": "pub-s1"},
    )
    assert r_pub_exec.status_code == 200
    assert r_pub_exec.json()["ok"] is False
    assert r_pub_exec.json()["status"] == "blocked"
    assert r_pub_exec.json()["reason"] == "public_edge_locked"

    # Public approve & reject BOTH blocked with 403 when public lock is active!
    r_pub_app = client.post(f"/v1/plugin/confirmations/{cid3}/approve", headers=PUB_HEADERS)
    assert r_pub_app.status_code == 403
    assert r_pub_app.json()["reason"] == "public_edge_locked"

    r_pub_rej = client.post(f"/v1/plugin/confirmations/{cid3}/reject", headers=PUB_HEADERS)
    assert r_pub_rej.status_code == 403
    assert r_pub_rej.json()["reason"] == "public_edge_locked"
    assert len(trashed_paths) == 1  # Still NOT trashed!


def test_pc_plugin_pending_events_pops_finished_background_jobs(tmp_path: Path):
    async def fake_launcher(_cmd: list[str], _cwd: Path) -> _FakeWorkerProc:
        payload = json.dumps({"response": "已完成桌面周报汇总并生成 summary.md"}, ensure_ascii=False).encode("utf-8")
        return _FakeWorkerProc(payload)

    app, _settings, _desktop = _make_plugin_app(
        tmp_path,
        process_launcher=fake_launcher,
    )

    with TestClient(app, client=("127.0.0.1", 51003)) as client:
        # Submit background task via plugin API -> confirm -> wait -> pop event!
        r_sub = client.post(
            "/v1/plugin/tools/execute",
            headers=AUTH,
            json={
                "tool_name": "submit_background_task",
                "arguments": {"title": "整理周报", "instruction": "汇总桌面文件", "workdir": "desktop"},
                "session_id": "phone-s2",
            },
        )
        assert r_sub.status_code == 200
        assert r_sub.json()["status"] == "pending_confirmation"
        cid = r_sub.json()["confirmation_id"]

        r_app = client.post(f"/v1/plugin/confirmations/{cid}/approve", headers=AUTH)
        assert r_app.status_code == 200
        job_id = r_app.json()["result"]["job_id"]

        # Wait briefly for fake background worker to finish
        events: list[dict[str, Any]] = []
        for _ in range(30):
            r_ev = client.get("/v1/plugin/events/pending", headers=AUTH)
            assert r_ev.status_code == 200
            events = r_ev.json()["events"]
            if events:
                break
            import time as _time

            _time.sleep(0.05)

        assert len(events) == 1
        assert events[0]["job_id"] == job_id
        assert events[0]["title"] == "整理周报"
        assert events[0]["status"] == "completed"
        assert "summary.md" in events[0]["summary"]
        assert events[0]["finished_at"]

        # Second pop returns empty list (atomic consume)
        r_ev2 = client.get("/v1/plugin/events/pending", headers=AUTH)
        assert r_ev2.status_code == 200
        assert r_ev2.json()["events"] == []


# ---------------------------------------------------------------------------
# 5. Pairing QR & mDNS Lifecycle Tests
# ---------------------------------------------------------------------------


def test_pairing_payload_qr_and_mdns_lifecycle_no_token_in_txt(tmp_path: Path):
    payload_str = build_pairing_payload("http://192.168.1.25:8765/", TOKEN, "My-PC")
    parsed = json.loads(payload_str)
    assert parsed == {
        "app": "glasssoul",
        "v": 1,
        "url": "http://192.168.1.25:8765",
        "token": TOKEN,
        "name": "My-PC",
    }

    with pytest.raises(ValueError):
        build_pairing_payload("javascript:alert(1)", TOKEN, "My-PC")

    svg = render_qr_svg(payload_str)
    assert svg.startswith("<svg") and "</svg>" in svg

    term = render_qr_terminal(payload_str)
    assert len(term.strip().splitlines()) >= 8

    # mDNS TXT properties MUST NEVER contain gateway_token!
    fake_zc = _FakeAsyncZeroconf()
    settings = Settings(_env_file=None, gateway_token=TOKEN, mdns_enabled=True, data_dir=str(tmp_path / "d"))
    pm = PairingManager(settings, device_name="Studio-PC", zeroconf_factory=lambda: fake_zc)

    props = pm.build_mdns_properties()
    assert props["name"] == "Studio-PC"
    assert props["port"] == str(settings.port)
    assert props["version"] == "1.0"
    assert props["plugin"] == "1"
    assert "token" not in props
    assert TOKEN not in json.dumps(props)

    async def _lifecycle():
        ok = await pm.start()
        assert ok is True
        assert pm.is_running is True
        assert len(fake_zc.registered) == 1
        reg_info = fake_zc.registered[0]
        assert reg_info.type == MDNS_SERVICE_TYPE
        raw_props = {
            (k.decode() if isinstance(k, bytes) else k): (v.decode() if isinstance(v, bytes) else str(v))
            for k, v in reg_info.properties.items()
        }
        assert "token" not in raw_props
        assert TOKEN not in json.dumps(raw_props)

        await pm.stop()
        assert pm.is_running is False
        assert len(fake_zc.unregistered) == 1
        assert fake_zc.closed is True

    asyncio.run(_lifecycle())

    # Graceful degradation when zeroconf cannot bind
    failing_zc = _FakeAsyncZeroconf(fail_on_register=True)
    pm_fail = PairingManager(settings, device_name="Restricted-PC", zeroconf_factory=lambda: failing_zc)

    async def _fail_case():
        ok = await pm_fail.start()
        assert ok is False
        assert pm_fail.is_running is False
        assert "5353" in pm_fail.last_error
        assert failing_zc.closed is True

    asyncio.run(_fail_case())

    # FastAPI lifespan starts and stops PairingManager when mdns_enabled=True
    lifespan_zc = _FakeAsyncZeroconf()
    app, _, _ = _make_plugin_app(
        tmp_path / "life",
        mdns_enabled=True,
        zeroconf_factory=lambda: lifespan_zc,
    )
    with TestClient(app, client=("127.0.0.1", 51004)) as client:
        assert app.state.gateway.pairing_manager.is_running is True
        st = client.get("/v1/dashboard/state").json()
        assert st["mdns_running"] is True
        assert st["mdns_service_type"] == MDNS_SERVICE_TYPE

        r_qr = client.get("/v1/dashboard/pairing-qr?url=http://10.144.0.9:8765")
        assert r_qr.status_code == 200
        qr_data = r_qr.json()
        assert qr_data["ok"] is True
        assert qr_data["url"] == "http://10.144.0.9:8765"
        assert qr_data["svg"].startswith("<svg")
        assert qr_data["mdns_running"] is True
        assert qr_data["service_type"] == MDNS_SERVICE_TYPE
        assert isinstance(qr_data["candidate_urls"], list)
        assert "token" not in qr_data

        # Invalid URL rejected with 400
        assert client.get("/v1/dashboard/pairing-qr?url=javascript:alert(1)").status_code == 400

    assert app.state.gateway.pairing_manager.is_running is False
    assert lifespan_zc.closed is True


# ---------------------------------------------------------------------------
# 6. Public-Edge 404 Boundaries, Strict Auth, Rate Limits & Open-Source Scrub
# ---------------------------------------------------------------------------


def test_public_edge_boundaries_auth_and_rate_limits(tmp_path: Path):
    guard = IpSecurityGuard(plugin_rate_limit_per_min=5, sync_rate_limit_per_min=5)
    app, _, _ = _make_plugin_app(tmp_path, security=guard)

    local_client = TestClient(app, client=("127.0.0.1", 51010))
    lan_client = TestClient(app, client=("192.168.1.55", 51011))

    # Route whitelist unit checks
    assert is_public_allowed_route("GET", "/v1/plugin/capabilities") is True
    assert is_public_allowed_route("POST", "/v1/plugin/tools/execute") is True
    assert is_public_allowed_route("POST", "/v1/plugin/confirmations/act_1234/approve") is True
    assert is_public_allowed_route("POST", "/v1/plugin/confirmations/act_1234/reject") is True
    assert is_public_allowed_route("GET", "/v1/plugin/events/pending") is True
    assert is_public_allowed_route("POST", "/v1/sync/delta") is True
    assert is_public_allowed_route("GET", "/v1/sync/visuals/vis_1234/photo") is True
    assert is_public_allowed_route("POST", "/v1/sync/visuals/vis_1234/photo") is True

    # Management routes strictly FALSE on public edge
    for method, path in (
        ("GET", "/"),
        ("GET", "/v1/dashboard/state"),
        ("GET", "/v1/dashboard/pairing-qr"),
        ("POST", "/v1/config/engine"),
        ("GET", "/v1/personas"),
        ("GET", "/v1/memory/items"),
        ("GET", "/v1/memory/diaries"),
        ("DELETE", "/v1/memory/diaries/diary_1234"),
        ("GET", "/v1/memory/visuals"),
        ("GET", "/v1/assistant/todos"),
        ("GET", "/v1/agent/confirmations"),
        ("GET", "/v1/agent/audit"),
        # Wrong methods on plugin/sync routes
        ("POST", "/v1/plugin/capabilities"),
        ("GET", "/v1/sync/delta"),
        ("DELETE", "/v1/sync/visuals/vis_1234/photo"),
    ):
        assert is_public_allowed_route(method, path) is False, f"{method} {path} should be blocked"

    # End-to-end public-edge 404 check even with valid Bearer token
    for method, path in (
        ("GET", "/"),
        ("GET", "/v1/dashboard/state"),
        ("GET", "/v1/dashboard/pairing-qr"),
        ("POST", "/v1/config/engine"),
        ("GET", "/v1/personas"),
        ("GET", "/v1/memory/items"),
        ("GET", "/v1/memory/diaries"),
        ("GET", "/v1/assistant/todos"),
        ("GET", "/v1/agent/confirmations"),
    ):
        resp = local_client.request(method, path, headers=PUB_HEADERS)
        assert resp.status_code == 404, f"Public {method} {path} expected 404, got {resp.status_code}"

    # Non-localhost LAN caller without Bearer token cannot read pairing-qr (401); WITH Bearer token gets 200
    assert lan_client.get("/v1/dashboard/pairing-qr").status_code == 401
    assert lan_client.get("/v1/dashboard/pairing-qr", headers=AUTH).status_code == 200

    # Strict Bearer required on plugin & sync even from localhost!
    assert local_client.get("/v1/plugin/capabilities").status_code == 401
    assert local_client.post("/v1/plugin/tools/execute", json={"tool_name": "list_workspace_files"}).status_code == 401
    assert local_client.get("/v1/plugin/events/pending").status_code == 401
    assert local_client.post("/v1/sync/delta", json={"since_ms": 0}).status_code == 401
    assert local_client.get("/v1/sync/visuals/vis_1234/photo").status_code == 401

    # Rate limit enforced on plugin & sync buckets (5/min)
    rl_headers = {"X-Public-Edge": "1", "X-Real-IP": "2403:d400::rl9", **AUTH}
    for _ in range(5):
        assert local_client.get("/v1/plugin/capabilities", headers=rl_headers).status_code == 200
    assert local_client.get("/v1/plugin/capabilities", headers=rl_headers).status_code == 429

    for _ in range(5):
        assert local_client.post("/v1/sync/delta", headers=rl_headers, json={"since_ms": 0}).status_code == 200
    assert local_client.post("/v1/sync/delta", headers=rl_headers, json={"since_ms": 0}).status_code == 429

    # Brute-force auth lockout enforced on /v1/sync/delta & /v1/plugin/capabilities
    bad_headers = {"X-Public-Edge": "1", "X-Real-IP": "2403:d400::bf1", "Authorization": "Bearer wrong"}
    for _ in range(10):
        assert local_client.post("/v1/sync/delta", headers=bad_headers, json={"since_ms": 0}).status_code == 401
    # 11th attempt banned (429) even with valid token!
    assert (
        local_client.get(
            "/v1/plugin/capabilities",
            headers={"X-Public-Edge": "1", "X-Real-IP": "2403:d400::bf1", **AUTH},
        ).status_code
        == 429
    )


def test_open_source_scrub_defaults():
    s = Settings(_env_file=None)
    assert s.public_domain == ""
    assert s.mdns_enabled is False
    for rel in ("app/config.py", ".env.example", "deploy/Caddyfile"):
        text = (BASE_DIR / rel).read_text(encoding="utf-8")
        if rel == "deploy/Caddyfile":
            assert "{$PUBLIC_DOMAIN:your-domain.example.com}" in text
        elif rel == ".env.example":
            assert "PUBLIC_DOMAIN=" in text.splitlines()
            assert "BREEZEBLUE_VOICE_ID=" in text.splitlines()
        else:
            assert "PUBLIC_DOMAIN=\\n" in text


# ---------------------------------------------------------------------------
# 7. Xiaomi MiMo-V2.5-TTS Provider & Persona Sync Compatibility Tests
# ---------------------------------------------------------------------------


def _make_mimo_sse_body(chunks: list[bytes]) -> str:
    lines = [
        ": keep-alive",
        'data: {"id":"cmpl-0","choices":[{"index":0,"delta":{"role":"assistant"}}]}',
    ]
    for idx, chunk in enumerate(chunks, start=1):
        b64 = base64.b64encode(chunk).decode("ascii")
        lines.append(
            "data: "
            + json.dumps(
                {
                    "id": f"cmpl-{idx}",
                    "choices": [{"index": 0, "delta": {"audio": {"data": b64}}}],
                }
            )
        )
    lines.append('data: {"id":"cmpl-end","choices":[],"usage":{"total_tokens":12}}')
    lines.append("data: [DONE]")
    return "\n\n".join(lines) + "\n\n"


@pytest.mark.asyncio
async def test_mimo_tts_provider_preset_voice_and_sse_mp3_concatenation():
    captured: list[httpx.Request] = []
    calls = 0
    mp3_parts = [b"ID3\x03\x00mimo-hdr-", b"\xff\xfb\x90\x00frame-1-", b"frame-2-tail"]
    sse_payload = _make_mimo_sse_body(mp3_parts)

    def _handler(request: httpx.Request) -> httpx.Response:
        nonlocal calls
        calls += 1
        captured.append(request)
        if calls == 1:
            raise httpx.RemoteProtocolError("stale keepalive socket")
        return httpx.Response(
            200,
            headers={"content-type": "text/event-stream; charset=utf-8"},
            text=sse_payload,
        )

    provider = MiMoTTSProvider(
        api_key="mimo-test-secret-001",
        model=MIMO_DEFAULT_MODEL,
        voice="冰糖",
        voice_design_prompt="不应注入预置模式",
        style_instructions="口语短句、轻快自然",
        emotion_hint="开心且带一点小傲娇",
        transport=httpx.MockTransport(_handler),
    )
    try:
        res = await provider.synthesize("**你好呀**，今天想先干嘛？")
    finally:
        await provider.close()

    assert calls == 2
    assert res.provider == "mimo"
    assert res.mime_type == "audio/mpeg"
    assert res.audio_bytes == b"".join(mp3_parts)

    req = captured[-1]
    assert req.method == "POST"
    assert str(req.url) == MIMO_API_URL
    assert req.headers["authorization"] == "Bearer mimo-test-secret-001"
    body = json.loads(req.content.decode("utf-8"))
    assert body["model"] == "mimo-v2.5-tts"
    assert body["stream"] is True
    assert body["audio"] == {"format": "mp3", "voice": "冰糖"}
    assert len(body["messages"]) == 2
    assert body["messages"][0]["role"] == "user"
    user_prompt = body["messages"][0]["content"]
    assert "不应注入预置模式" not in user_prompt
    assert "口语短句、轻快自然" in user_prompt
    assert "开心且带一点小傲娇" in user_prompt
    assert user_prompt.index("口语短句、轻快自然") < user_prompt.index("开心且带一点小傲娇")
    assert body["messages"][1] == {"role": "assistant", "content": "你好呀，今天想先干嘛？"}


@pytest.mark.asyncio
async def test_mimo_tts_provider_voicedesign_omits_voice_and_layers_prompts():
    captured_bodies: list[dict[str, Any]] = []
    expected_bytes = b"ID3\x03\x00voicedesign-audio-bytes"
    sse_payload = _make_mimo_sse_body([expected_bytes[:10], expected_bytes[10:]])

    def _handler(request: httpx.Request) -> httpx.Response:
        captured_bodies.append(json.loads(request.content.decode("utf-8")))
        return httpx.Response(
            200,
            headers={"content-type": "text/event-stream"},
            text=sse_payload,
        )

    provider = MiMoTTSProvider(
        api_key="mimo-vd-key",
        model=MIMO_VOICE_DESIGN_MODEL,
        voice="冰糖",
        voice_design_prompt="清脆温暖的蓝色小鲸鱼少女声线",
        style_instructions="自然短句陪伴风格",
        emotion_hint="日常平稳",
        transport=httpx.MockTransport(_handler),
    )
    try:
        res = await provider.synthesize("晚上好，早点休息哦。", emotion_hint="轻柔困倦关心")
    finally:
        await provider.close()

    assert res.provider == "mimo"
    assert res.mime_type == "audio/mpeg"
    assert res.audio_bytes == expected_bytes

    body = captured_bodies[0]
    assert body["model"] == "mimo-v2.5-tts-voicedesign"
    assert body["stream"] is True
    assert body["audio"] == {"format": "mp3"}
    assert "voice" not in body["audio"]
    user_prompt = body["messages"][0]["content"]
    assert "清脆温暖的蓝色小鲸鱼少女声线" in user_prompt
    assert "自然短句陪伴风格" in user_prompt
    assert "轻柔困倦关心" in user_prompt
    assert (
        user_prompt.index("清脆温暖的蓝色小鲸鱼少女声线")
        < user_prompt.index("自然短句陪伴风格")
        < user_prompt.index("轻柔困倦关心")
    )
    assert body["messages"][1] == {"role": "assistant", "content": "晚上好，早点休息哦。"}


@pytest.mark.asyncio
async def test_mimo_tts_provider_errors_and_secret_scrubbing():
    secret = "sk-mimo-ultra-secret-token+999/xyz"

    # Missing key
    p_empty_key = MiMoTTSProvider(api_key="")
    with pytest.raises(RuntimeError, match="MIMO_API_KEY"):
        await p_empty_key.synthesize("你好")

    # 401 auth failure scrubs key
    p_401 = MiMoTTSProvider(
        api_key=secret,
        transport=httpx.MockTransport(lambda req: httpx.Response(401, text=f"Invalid key {secret}")),
    )
    try:
        with pytest.raises(RuntimeError, match="HTTP 401") as exc_401:
            await p_401.synthesize("你好")
        assert secret not in str(exc_401.value)
    finally:
        await p_401.close()

    # 429 rate limit
    p_429 = MiMoTTSProvider(
        api_key=secret,
        transport=httpx.MockTransport(lambda req: httpx.Response(429, text=f"quota {secret}")),
    )
    try:
        with pytest.raises(RuntimeError, match="HTTP 429") as exc_429:
            await p_429.synthesize("你好")
        assert secret not in str(exc_429.value)
    finally:
        await p_429.close()

    # 500 error body echoing secret is scrubbed
    p_500 = MiMoTTSProvider(
        api_key=secret,
        transport=httpx.MockTransport(
            lambda req: httpx.Response(500, text=f"upstream failed with Bearer {secret}")
        ),
    )
    try:
        with pytest.raises(RuntimeError, match="HTTP 500") as exc_500:
            await p_500.synthesize("你好")
        assert secret not in str(exc_500.value)
        assert "***" in str(exc_500.value)
    finally:
        await p_500.close()

    # SSE inline error event scrubs secret
    p_sse_err = MiMoTTSProvider(
        api_key=secret,
        transport=httpx.MockTransport(
            lambda req: httpx.Response(
                200,
                headers={"content-type": "text/event-stream"},
                text=f'data: {{"error":{{"message":"rejected {secret}"}}}}\n\n',
            )
        ),
    )
    try:
        with pytest.raises(RuntimeError, match="MiMo TTS error") as exc_sse:
            await p_sse_err.synthesize("你好")
        assert secret not in str(exc_sse.value)
        assert "***" in str(exc_sse.value)
    finally:
        await p_sse_err.close()

    # Transport error scrubs secret
    def _boom(_req: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError(f"cannot connect using {secret}")

    p_conn = MiMoTTSProvider(api_key=secret, transport=httpx.MockTransport(_boom))
    try:
        with pytest.raises(RuntimeError, match="transport error") as exc_conn:
            await p_conn.synthesize("你好")
        assert secret not in str(exc_conn.value)
    finally:
        await p_conn.close()

    # Empty SSE audio payload rejected
    p_no_audio = MiMoTTSProvider(
        api_key=secret,
        transport=httpx.MockTransport(
            lambda req: httpx.Response(
                200,
                headers={"content-type": "text/event-stream"},
                text="data: [DONE]\n\n",
            )
        ),
    )
    try:
        with pytest.raises(RuntimeError, match="empty audio"):
            await p_no_audio.synthesize("你好")
    finally:
        await p_no_audio.close()


def test_mimo_config_factory_dashboard_and_public_hardening(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    base = Settings(_env_file=None, gateway_token=TOKEN, data_dir=str(tmp_path / "d"))
    assert base.mimo_model == MIMO_DEFAULT_MODEL
    assert base.mimo_voice == MIMO_DEFAULT_VOICE
    assert base.mimo_api_key == ""

    # Factory registration & persona override resolution + cache salt isolation
    s_preset = resolve_persona_tts_settings(
        base.model_copy(update={"mimo_api_key": "k-global"}),
        {
            "provider": "mimo",
            "voice_id": "茉莉",
            "instructions": "温柔自然",
            "mimo_api_key": "FORBIDDEN_OVERRIDE",  # Must be ignored!
            "gateway_token": "FORBIDDEN_TOKEN",
        },
    )
    assert s_preset.tts_provider == "mimo"
    assert s_preset.mimo_voice == "茉莉"
    assert s_preset.mimo_style_instructions == "温柔自然"
    assert s_preset.mimo_api_key == "k-global"
    assert s_preset.gateway_token == TOKEN

    prov_preset = create_tts_provider(s_preset)
    assert isinstance(prov_preset, MiMoTTSProvider)
    assert prov_preset.voice == "茉莉"
    assert prov_preset.style_instructions == "温柔自然"

    s_vd = resolve_persona_tts_settings(
        base.model_copy(update={"mimo_api_key": "k-global"}),
        {
            "provider": "mimo",
            "model": MIMO_VOICE_DESIGN_MODEL,
            "voice_design_prompt": "清亮年轻女声",
            "instructions": "语速轻快",
        },
    )
    prov_vd = create_tts_provider(s_vd)
    assert isinstance(prov_vd, MiMoTTSProvider)
    assert prov_vd.is_voice_design is True
    assert prov_vd.voice_design_prompt == "清亮年轻女声"
    assert "voicedesign" in s_vd.active_tts_detail

    salt_preset = build_tts_cache_salt(prov_preset, s_preset)
    salt_vd = build_tts_cache_salt(prov_vd, s_vd)
    assert salt_preset != salt_vd

    # Dashboard config update redacts mimo_api_key, exposes fields, and preserves public-edge 404
    app, _settings, _desktop = _make_plugin_app(tmp_path / "dash")
    client = TestClient(app, client=("127.0.0.1", 51042))
    mimo_secret = "mimo-dashboard-secret-987654"

    r_cfg = client.post(
        "/v1/config/engine",
        json={
            "tts_provider": "mimo",
            "mimo_api_key": mimo_secret,
            "mimo_model": MIMO_VOICE_DESIGN_MODEL,
            "mimo_voice": "苏打",
            "mimo_voice_design_prompt": "俏皮海豚少女声线",
            "mimo_style_instructions": "轻松口语短句",
            "save": True,
        },
    )
    assert r_cfg.status_code == 200
    cfg_data = r_cfg.json()
    assert cfg_data["tts"] == "mimo"
    assert cfg_data["has_mimo_api_key"] is True
    assert cfg_data["mimo_model"] == MIMO_VOICE_DESIGN_MODEL
    assert cfg_data["mimo_voice"] == "苏打"
    assert cfg_data["mimo_voice_design_prompt"] == "俏皮海豚少女声线"
    assert cfg_data["mimo_style_instructions"] == "轻松口语短句"
    assert mimo_secret not in r_cfg.text

    r_st = client.get("/v1/dashboard/state")
    assert r_st.status_code == 200
    st = r_st.json()
    assert st["tts"] == "mimo"
    assert st["has_mimo_api_key"] is True
    assert st["mimo_voice"] == "苏打"
    assert mimo_secret not in r_st.text

    # Dashboard HTML exposes MiMo controls without exposing any secret
    r_html = client.get("/")
    assert r_html.status_code == 200
    assert "cfg-tts-mimo" in r_html.text
    assert "mimo-v2.5-tts-voicedesign" in r_html.text
    assert mimo_secret not in r_html.text

    # Saved into isolated test .env (never repo .env)
    saved_env = (tmp_path / "dash" / ".env").read_text(encoding="utf-8")
    assert "TTS_PROVIDER=mimo" in saved_env
    assert f"MIMO_API_KEY={mimo_secret}" in saved_env
    assert f"MIMO_MODEL={MIMO_VOICE_DESIGN_MODEL}" in saved_env
    assert "MIMO_VOICE=苏打" in saved_env

    # Preview endpoint `/v1/dashboard/test-tts` supports MiMo draft preview without mutating settings
    import app.main as main_mod

    preview_captured: list[dict[str, Any]] = []
    preview_mp3 = b"ID3\x03\x00preview-mimo-bytes"

    def _fake_create_tts(s: Settings):
        if s.tts_provider != "mimo":
            return create_tts_provider(s)
        return MiMoTTSProvider(
            api_key=s.mimo_api_key,
            model=s.mimo_model,
            voice=s.mimo_voice,
            voice_design_prompt=s.mimo_voice_design_prompt,
            style_instructions=s.mimo_style_instructions,
            transport=httpx.MockTransport(
                lambda req: (
                    preview_captured.append(json.loads(req.content.decode("utf-8"))),
                    httpx.Response(
                        200,
                        headers={"content-type": "text/event-stream"},
                        text=_make_mimo_sse_body([preview_mp3]),
                    ),
                )[1]
            ),
        )

    monkeypatch.setattr(main_mod, "create_tts_provider", _fake_create_tts)
    preview_app = create_app(
        settings=Settings(
            _env_file=None,
            gateway_token=TOKEN,
            tts_provider="edge",
            mimo_api_key="stored-mimo-key",
            mimo_model=MIMO_DEFAULT_MODEL,
            mimo_voice="冰糖",
            agy_prewarm_on_startup=False,
            agy_idle_sleep_s=0,
            mdns_enabled=False,
            embedded_ddns_enabled=False,
            data_dir=str(tmp_path / "preview_data"),
        ),
        asr=FakeASR(),  # type: ignore[arg-type]
        agy_engine=FakeEngine("agy", "gemini-4-hydrogen-low"),
        openai_engine=FakeEngine("openai_compat", "deepseek-chat"),
        env_path=tmp_path / "preview.env",
    )
    preview_client = TestClient(preview_app, client=("127.0.0.1", 51044))
    r_prev = preview_client.post(
        "/v1/dashboard/test-tts",
        json={
            "text": "试听小米语音。",
            "tts_provider": "mimo",
            "mimo_model": MIMO_DEFAULT_MODEL,
            "mimo_voice": "茉莉",
            "mimo_style_instructions": "轻快自然",
        },
    )
    assert r_prev.status_code == 200
    prev_data = r_prev.json()
    assert prev_data["ok"] is True
    assert prev_data["provider"] == "mimo"
    assert prev_data["audio_mime"] == "audio/mpeg"
    assert base64.b64decode(prev_data["audio_base64"]) == preview_mp3
    assert preview_captured[0]["audio"] == {"format": "mp3", "voice": "茉莉"}
    assert preview_app.state.gateway.settings.tts_provider == "edge"
    assert preview_app.state.gateway.settings.mimo_voice == "冰糖"

    # Public-edge 404 hardening remains strictly intact
    for method, path in (
        ("GET", "/"),
        ("GET", "/v1/dashboard/state"),
        ("POST", "/v1/config/engine"),
        ("POST", "/v1/dashboard/test-tts"),
    ):
        resp = client.request(method, path, headers=PUB_HEADERS)
        assert resp.status_code == 404, f"Public {method} {path} expected 404, got {resp.status_code}"


def test_persona_import_and_sync_delta_mimo_roundtrip_and_legacy_azure_normalization(tmp_path: Path):
    # 1. Legacy persona JSON on disk with Azure + *Neural voice auto-normalizes on load
    disk_dir = tmp_path / "personas"
    disk_dir.mkdir(parents=True, exist_ok=True)
    (disk_dir / "old_az_disk.json").write_text(
        json.dumps(
            {
                "id": "old_az_disk",
                "name": "磁盘旧人设",
                "system_prompt": "你好",
                "tts_override": {
                    "provider": "azure",
                    "voice_id": "zh-CN-XiaoxiaoNeural",
                    "azure_speech_region": "eastasia",
                },
                "updated_at_ms": 1500,
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    disk_mgr = PersonaManager(disk_dir)
    loaded_disk = disk_mgr.get("old_az_disk")
    assert loaded_disk is not None
    assert loaded_disk.tts_override is None
    assert loaded_disk.to_sync_dict()["tts_provider"] == ""
    assert loaded_disk.to_sync_dict()["tts_voice_id"] == ""

    # 2. Persona import preserves MiMo, normalizes legacy Azure, and keeps Edge *Neural intact
    app, _settings, _desktop = _make_plugin_app(tmp_path / "sync_app")
    client = TestClient(app, client=("127.0.0.1", 51043))
    gw = app.state.gateway

    r_imp_mimo = client.post(
        "/v1/personas/import",
        json={
            "id": "mimo_imported",
            "name": "冰糖小鲸鱼",
            "text": "你是活泼的冰糖小鲸鱼。",
            "tts_override": {
                "provider": "mimo",
                "voice_id": "冰糖",
                "instructions": "甜美活泼",
            },
        },
    )
    assert r_imp_mimo.status_code == 200
    assert r_imp_mimo.json()["persona"]["tts_override"] == {
        "provider": "mimo",
        "voice_id": "冰糖",
        "instructions": "甜美活泼",
    }

    r_imp_az = client.post(
        "/v1/personas/import",
        json={
            "id": "legacy_az_imported",
            "name": "旧版微软人设",
            "text": "你是旧版人设。",
            "tts_override": {
                "provider": "azure",
                "voice_id": "zh-CN-XiaochenNeural",
                "instructions": "温柔平和",
            },
        },
    )
    assert r_imp_az.status_code == 200
    imp_az = r_imp_az.json()["persona"]
    assert imp_az["tts_override"] == {"instructions": "温柔平和"}
    assert "provider" not in imp_az["tts_override"]
    assert "voice_id" not in imp_az["tts_override"]

    # Edge provider still keeps its *Neural voice!
    r_imp_edge = client.post(
        "/v1/personas/import",
        json={
            "id": "edge_kept",
            "name": "Edge人设",
            "text": "使用 Edge 语音。",
            "tts_override": {
                "provider": "edge",
                "voice_id": "zh-CN-YunxiNeural",
            },
        },
    )
    assert r_imp_edge.status_code == 200
    assert r_imp_edge.json()["persona"]["tts_override"] == {
        "provider": "edge",
        "voice_id": "zh-CN-YunxiNeural",
    }

    # 3. `/v1/sync/delta` MiMo round-trip + legacy Azure normalization (nested, flat, and mixed)
    r_sync = client.post(
        "/v1/sync/delta",
        headers=AUTH,
        json={
            "since_ms": 0,
            "device_id": "android-v2",
            "changes": {
                "personas": [
                    {
                        "id": "sync_mimo_preset",
                        "name": "米莫预置伙伴",
                        "aliases": ["米莫"],
                        "system_prompt": "使用 MiMo 预置音色。",
                        "tts_override": {
                            "provider": "mimo",
                            "voice_id": "白桦",
                            "instructions": "沉稳自然",
                        },
                        "tts_provider": "mimo",
                        "tts_voice_id": "白桦",
                        "tts_instructions": "沉稳自然",
                        "updated_at_ms": 5000,
                        "deleted": False,
                    },
                    {
                        "id": "sync_mimo_flat",
                        "name": "米莫平铺同步",
                        "system_prompt": "仅携带顶层 tts_provider 字段。",
                        "tts_override": None,
                        "tts_provider": "mimo",
                        "tts_voice_id": "茉莉",
                        "tts_instructions": "轻快温暖",
                        "updated_at_ms": 5100,
                        "deleted": False,
                    },
                    {
                        "id": "sync_mimo_vd",
                        "name": "米莫捏音色",
                        "system_prompt": "文字捏音色。",
                        "tts_override": {
                            "provider": "mimo",
                            "model": MIMO_VOICE_DESIGN_MODEL,
                            "voice_design_prompt": "软萌微沙哑少女音",
                            "instructions": "带笑意朗读",
                        },
                        "tts_provider": "mimo",
                        "updated_at_ms": 5200,
                        "deleted": False,
                    },
                    {
                        "id": "sync_legacy_az_full",
                        "name": "旧版Azure全量",
                        "system_prompt": "来自 v1 的 Azure 人设。",
                        "tts_override": {
                            "provider": "azure",
                            "voice_id": "zh-CN-XiaoxiaoNeural",
                            "azure_speech_region": "eastasia",
                        },
                        "tts_provider": "azure",
                        "tts_voice_id": "zh-CN-XiaoxiaoNeural",
                        "updated_at_ms": 5300,
                        "deleted": False,
                    },
                    {
                        "id": "sync_legacy_az_mixed",
                        "name": "旧版Azure混合字段",
                        "system_prompt": "provider 在 override、voice 在顶层。",
                        "tts_override": {"provider": "azure"},
                        "tts_voice_id": "zh-CN-XiaoyiNeural",
                        "updated_at_ms": 5400,
                        "deleted": False,
                    },
                    {
                        "id": "sync_legacy_az_flat",
                        "name": "旧版Azure纯平铺",
                        "system_prompt": "仅顶层 azure 字段。",
                        "tts_provider": "AZURE",
                        "tts_voice_id": "en-US-AvaMultilingualNeural",
                        "tts_instructions": "温和陪伴",
                        "updated_at_ms": 5500,
                        "deleted": False,
                    },
                ]
            },
        },
    )
    assert r_sync.status_code == 200
    body = r_sync.json()
    assert body["applied_counts"]["personas"] == 6

    by_id = {p["id"]: p for p in body["changes"]["personas"]}

    # MiMo preset round-trip
    p_mimo = by_id["sync_mimo_preset"]
    assert p_mimo["tts_provider"] == "mimo"
    assert p_mimo["tts_voice_id"] == "白桦"
    assert p_mimo["tts_instructions"] == "沉稳自然"
    assert p_mimo["tts_override"] == {
        "provider": "mimo",
        "voice_id": "白桦",
        "instructions": "沉稳自然",
    }

    # MiMo flat-only round-trip
    p_mimo_flat = by_id["sync_mimo_flat"]
    assert p_mimo_flat["tts_provider"] == "mimo"
    assert p_mimo_flat["tts_voice_id"] == "茉莉"
    assert p_mimo_flat["tts_instructions"] == "轻快温暖"
    assert p_mimo_flat["tts_override"]["provider"] == "mimo"

    # MiMo voicedesign round-trip
    p_mimo_vd = by_id["sync_mimo_vd"]
    assert p_mimo_vd["tts_provider"] == "mimo"
    assert p_mimo_vd["tts_override"]["model"] == MIMO_VOICE_DESIGN_MODEL
    assert p_mimo_vd["tts_override"]["voice_design_prompt"] == "软萌微沙哑少女音"

    # Legacy Azure full -> completely cleared to follow-global ("")
    p_az_full = by_id["sync_legacy_az_full"]
    assert p_az_full["tts_provider"] == ""
    assert p_az_full["tts_voice_id"] == ""
    assert p_az_full["tts_override"] is None
    assert gw.persona_manager.get("sync_legacy_az_full").tts_override is None

    # Legacy Azure mixed -> both provider and top-level *Neural voice cleared
    p_az_mixed = by_id["sync_legacy_az_mixed"]
    assert p_az_mixed["tts_provider"] == ""
    assert p_az_mixed["tts_voice_id"] == ""
    assert p_az_mixed["tts_override"] is None

    # Legacy Azure flat -> provider + *Neural voice cleared, non-Azure instructions preserved
    p_az_flat = by_id["sync_legacy_az_flat"]
    assert p_az_flat["tts_provider"] == ""
    assert p_az_flat["tts_voice_id"] == ""
    assert p_az_flat["tts_instructions"] == "温和陪伴"
    assert p_az_flat["tts_override"] == {"instructions": "温和陪伴"}

    # Imported MiMo persona also appears in delta with flat tts_provider="mimo"
    p_imp_mimo = by_id["mimo_imported"]
    assert p_imp_mimo["tts_provider"] == "mimo"
    assert p_imp_mimo["tts_voice_id"] == "冰糖"
