from __future__ import annotations

import asyncio
import json
from datetime import datetime, timedelta, timezone

import pytest

from app.config import Settings
from app.services.memory import (
    AUTO_SECTION_HEADING,
    GLASSES_SPOKEN_RULES,
    AssistantPromptBuilder,
    AsyncMemoryExtractor,
    MemoryBackend,
    TieredMemoryStore,
    tokenize_for_fts,
)
from app.services.persona import PersonaManager, PersonaProfile, build_mood_hint
from app.services.vision_router import VisionRouteDecision, detect_visual_intent


# ---------------------------------------------------------------------------
# PersonaManager & Mood Hint Tests
# ---------------------------------------------------------------------------


def test_persona_manager_seeds_defaults_and_persists(tmp_path):
    settings = Settings(data_dir=str(tmp_path), active_persona_id="dafeiyu")
    mgr = PersonaManager(settings=settings)

    personas = mgr.list()
    ids = [p.id for p in personas]
    assert ids == ["dafeiyu", "assistant"]

    dafeiyu = mgr.get("dafeiyu")
    assert dafeiyu is not None
    assert "大肥鱼" in dafeiyu.name
    assert "大肥鱼" in dafeiyu.aliases
    assert "鱼鱼" in dafeiyu.aliases
    assert "鲸鱼娘" in dafeiyu.aliases
    assert dafeiyu.mood_enabled is True
    assert "Markdown" in dafeiyu.system_prompt
    assert "蓝色小鲸鱼娘" in dafeiyu.system_prompt

    assistant = mgr.get("assistant")
    assert assistant is not None
    assert assistant.mood_enabled is False

    # Persisted on disk as data/personas/*.json
    assert (tmp_path / "personas" / "dafeiyu.json").is_file()
    assert (tmp_path / "personas" / "assistant.json").is_file()

    # Activation persists across restarts and updates settings
    activated = mgr.activate("assistant")
    assert activated.id == "assistant"
    assert settings.active_persona_id == "assistant"

    mgr2 = PersonaManager(tmp_path)
    assert mgr2.get_active().id == "assistant"


def test_persona_crud_import_and_path_traversal_rejection(tmp_path):
    mgr = PersonaManager(tmp_path)

    # Import from text with Chinese name & UTF-8 BOM
    imported = mgr.import_from_text(
        "温柔海豚酱",
        "\ufeff你是温柔海豚酱，说话轻声细语，简洁明了。",
        aliases=["海豚酱", "海豚"],
        tts_override={"provider": "breezeblue", "voice_id": "voc_test123"},
    )
    assert imported.id.startswith("persona_")
    assert imported.name == "温柔海豚酱"
    assert "海豚酱" in imported.aliases
    assert imported.tts_override == {"provider": "breezeblue", "voice_id": "voc_test123"}
    assert imported.system_prompt.startswith("你是温柔海豚酱")

    # Upsert updates existing persona
    updated = mgr.upsert(
        PersonaProfile(
            id=imported.id,
            name="温柔海豚酱Pro",
            aliases=["海豚酱"],
            system_prompt="升级版海豚酱设定。",
            mood_enabled=False,
        )
    )
    assert updated.name == "温柔海豚酱Pro"
    assert mgr.get(imported.id).mood_enabled is False

    # Activate then delete -> falls back safely to dafeiyu
    mgr.activate(imported.id)
    assert mgr.delete(imported.id) is True
    assert mgr.get(imported.id) is None
    assert mgr.get_active().id == "dafeiyu"

    # Deleting non-existent returns False
    assert mgr.delete("does_not_exist") is False

    # Deleting second persona works, deleting last remaining raises ValueError
    assert mgr.delete("assistant") is True
    with pytest.raises(ValueError, match="last remaining"):
        mgr.delete("dafeiyu")

    # Path traversal IDs and Windows reserved device names rejected
    for bad_id in ("../evil", "..\\evil", "a/b", "bad id!", "", "CON", "nul", "PRN", "aux", "COM1", "lpt9"):
        with pytest.raises(ValueError):
            PersonaProfile(id=bad_id, name="bad")
        assert mgr.get(bad_id) is None
    # Verify no orphan .tmp files left behind
    assert list((tmp_path / "personas").glob("*.tmp")) == []


@pytest.mark.parametrize(
    ("utterance", "expected_id"),
    [
        ("切换大肥鱼模式", "dafeiyu"),
        ("切换到大肥鱼", "dafeiyu"),
        ("切回鱼鱼", "dafeiyu"),
        ("把人格换成鲸鱼娘吧", "dafeiyu"),
        ("换成效率助手", "assistant"),
        ("切回极简助手", "assistant"),
        ("使用效率模式", "assistant"),
        ("switch to assistant", "assistant"),
        ("Switch persona to dafeiyu", "dafeiyu"),
        # Must NOT false-trigger on regular speech or questions
        ("大肥鱼你今天吃白饭了吗", None),
        ("大肥鱼帮我看看桌上的东西", None),
        ("怎么切换大肥鱼模式？", None),
        ("可以换成效率助手吗", None),
        ("明天北京天气怎么样", None),
        ("", None),
    ],
)
def test_persona_match_alias(tmp_path, utterance: str, expected_id: str | None):
    mgr = PersonaManager(tmp_path)
    assert mgr.match_alias(utterance) == expected_id


def test_mood_hint_time_of_day_and_rhythm(tmp_path):
    mgr = PersonaManager(tmp_path)
    tz = timezone(timedelta(hours=8))

    late_night = datetime(2026, 12, 11, 1, 30, tzinfo=tz)
    hint_night = mgr.mood_hint(now=late_night, last_interaction_at=None, recent_turns=0)
    assert "凌晨深夜" in hint_night
    assert "新会话" in hint_night

    morning = datetime(2026, 12, 11, 7, 15, tzinfo=tz)
    hint_reunion = build_mood_hint(
        now=morning,
        last_interaction_at=morning - timedelta(days=2),
        recent_turns=1,
    )
    assert "清晨" in hint_reunion
    assert "超过一天" in hint_reunion

    afternoon = datetime(2026, 12, 11, 15, 0, tzinfo=tz)
    hint_streak = build_mood_hint(
        now=afternoon,
        last_interaction_at=afternoon - timedelta(seconds=30),
        recent_turns=8,
    )
    assert "下午" in hint_streak
    assert "连续高频" in hint_streak


# ---------------------------------------------------------------------------
# TieredMemoryStore, Markdown, events.jsonl, FTS5 & Visual Memory Tests
# ---------------------------------------------------------------------------


def test_memory_store_markdown_preserves_user_edits_and_blocks_traversal(tmp_path):
    with TieredMemoryStore(tmp_path / "memory") as store:
        assert isinstance(store, MemoryBackend)

        # Verify SQLite WAL mode
        mode = store._conn.execute("PRAGMA journal_mode;").fetchone()[0]
        assert str(mode).lower() == "wal"

        # User writes custom profile content & another section below ## 自动沉淀
        custom_profile = (
            "# 用户画像\n\n"
            "- 称呼：阿明\n"
            "- 重要说明：千万不要覆盖我手写的这一段！\n\n"
            f"{AUTO_SECTION_HEADING}\n"
            "- 已有自动事实\n\n"
            "## 我的私人备注\n"
            "- 保留在底部的手写内容\n"
        )
        store.put_markdown_file("user_profile.md", custom_profile)

        # Appending auto facts inserts ONLY under ## 自动沉淀 and dedupes
        assert store.append_auto_profile_fact("喜欢喝冰美式") is True
        assert store.append_auto_profile_fact("喜欢喝冰美式。") is False  # deduped

        after = store.get_markdown_file("user_profile.md")
        assert "千万不要覆盖我手写的这一段！" in after
        assert "保留在底部的手写内容" in after
        assert after.index("- 喜欢喝冰美式") > after.index(AUTO_SECTION_HEADING)
        assert after.index("- 喜欢喝冰美式") < after.index("## 我的私人备注")

        # Even if user removes ## 自动沉淀, appending re-creates it at bottom without clobbering
        store.put_markdown_file("user_profile.md", "# 我的自定义档案\n手写内容保持不变。\n")
        assert store.append_auto_profile_fact("对花生过敏") is True
        after2 = store.get_markdown_file("user_profile.md")
        assert "手写内容保持不变。" in after2
        assert f"{AUTO_SECTION_HEADING}\n- 对花生过敏" in after2

        # persona_notes.md read/write & Windows CRLF normalization (no \r\r\n corruption)
        store.put_markdown_file("persona_notes.md", "# 笔记\r\n- 约定：叫我老板\r\n")
        raw_notes_bytes = (tmp_path / "memory" / "persona_notes.md").read_bytes()
        assert b"\r\r\n" not in raw_notes_bytes
        assert b"\r" not in raw_notes_bytes
        assert "叫我老板" in store.get_markdown_file("persona_notes.md")

        # Disallow unknown or traversal paths
        for bad_name in ("../evil.md", "secrets.txt", "visuals/a.jpg", ""):
            with pytest.raises(ValueError):
                store.get_markdown_file(bad_name)
            with pytest.raises(ValueError):
                store.put_markdown_file(bad_name, "hack")


def test_memory_store_events_jsonl_append_only(tmp_path):
    with TieredMemoryStore(tmp_path / "memory") as store:
        store.append_event({"session_id": "s1", "user": "你好", "answer": "在呢"})
        store.append_event({"session_id": "s1", "user": "我喜欢喝冰美式", "answer": "记下了"})

        lines = (tmp_path / "memory" / "events.jsonl").read_text(encoding="utf-8").splitlines()
        assert len(lines) == 2
        first = json.loads(lines[0])
        assert first["user"] == "你好"
        assert "ts" in first

        recent = store.read_recent_events(limit=1)
        assert len(recent) == 1
        assert recent[0]["user"] == "我喜欢喝冰美式"


def test_memory_store_fts5_chinese_and_english_recall_ranking_and_forget(tmp_path):
    tokens = tokenize_for_fts("周三开会带RTX 5070门禁卡")
    assert "周三" in tokens
    assert "开会" in tokens
    assert "门禁" in tokens
    assert "禁卡" in tokens
    assert "rtx" in tokens
    assert "5070" in tokens

    tz = timezone(timedelta(hours=8))
    now = datetime(2026, 12, 11, 15, 0, tzinfo=tz)

    with TieredMemoryStore(tmp_path / "memory") as store:
        m_card = store.add_memory(
            "门禁卡放在客厅玄关鞋柜上的棕色托盘里",
            kind="fact",
            tags=["门禁卡", "玄关"],
            importance=0.8,
            created_at=now - timedelta(hours=2),
        )
        m_meeting = store.add_memory(
            "每周三下午三点要开科研组会",
            kind="episode",
            tags=["周三开会", "组会"],
            importance=0.7,
            created_at=now - timedelta(days=1),
        )
        m_coffee = store.add_memory(
            "用户喜欢喝冰美式，少冰不加糖",
            kind="preference",
            tags=["咖啡", "冰美式"],
            importance=0.85,
            created_at=now - timedelta(days=2),
        )
        m_gpu = store.add_memory(
            "台式机显卡是 RTX 5070 Ti，本地跑模型",
            kind="fact",
            tags=["硬件", "GPU"],
            importance=0.6,
            created_at=now - timedelta(days=3),
        )
        m_cat = store.add_memory(
            "家里养了一只橘猫",
            kind="fact",
            importance=0.5,
            created_at=now - timedelta(days=1),
        )

        # Chinese natural-language recall
        hits_card = store.recall("我门禁卡放哪了", top_k=3, now=now)
        assert hits_card and hits_card[0].id == m_card.id

        hits_meeting = store.recall("周三开会是什么时候", top_k=3, now=now)
        assert hits_meeting and hits_meeting[0].id == m_meeting.id

        hits_coffee = store.recall("我喜欢喝冰美式吗", top_k=3, now=now)
        assert hits_coffee and hits_coffee[0].id == m_coffee.id

        hits_gpu = store.recall("RTX 5070", top_k=3, now=now)
        assert hits_gpu and hits_gpu[0].id == m_gpu.id

        hits_cat = store.recall("猫", top_k=3, now=now)
        assert hits_cat and hits_cat[0].id == m_cat.id

        # Special FTS5 syntax chars must not throw OperationalError
        assert isinstance(store.recall('C++ "quote" (test-1): * OR NOT ^foo', now=now), list)

        # Recency decay + importance test on comparable items
        old_low = store.add_memory(
            "项目进度复盘文档存放在报告文件夹",
            kind="fact",
            importance=0.3,
            created_at=now - timedelta(days=90),
        )
        new_high = store.add_memory(
            "项目进度复盘文档最新存放在报告文件夹",
            kind="fact",
            importance=0.95,
            created_at=now - timedelta(minutes=10),
        )
        ranked = store.recall("项目进度复盘文档", top_k=5, now=now)
        ranked_ids = [r.id for r in ranked]
        assert ranked_ids.index(new_high.id) < ranked_ids.index(old_low.id)

        # forget_by_query archives matches and hides them from recall
        forgotten = store.forget_by_query("冰美式")
        assert any(item.id == m_coffee.id for item in forgotten)
        assert all(item.id != m_coffee.id for item in store.recall("冰美式", now=now))
        assert any(
            item.id == m_coffee.id and item.archived
            for item in store.list_memories(include_archived=True)
        )

        # delete_memory removes permanently
        assert store.delete_memory(m_cat.id) is True
        assert store.delete_memory(m_cat.id) is False
        assert all(item.id != m_cat.id for item in store.list_memories(include_archived=True))


def test_visual_memory_album_archive_recall_and_delete(tmp_path):
    tz = timezone(timedelta(hours=8))
    captured = datetime(2026, 12, 11, 10, 25, 0, tzinfo=tz)
    fake_jpg = b"\xff\xd8\xff\xe0\x00\x10JFIFfake-jpeg-bytes"

    with TieredMemoryStore(tmp_path / "memory") as store:
        vis = store.add_visual_memory(
            fake_jpg,
            {
                "title": "钥匙放在玄关柜",
                "summary": "一串银色门钥匙放在木质玄关鞋柜左上角的白色小碟子里",
                "objects": ["钥匙", "白色小碟子", "玄关鞋柜"],
                "location_hint": "客厅玄关鞋柜左上角",
            },
            captured_at=captured,
            source_session="sess-vis",
        )
        assert vis.photo_relpath.startswith("visuals/")
        photo_path = store.get_visual_photo_path(vis.id)
        assert photo_path is not None
        assert photo_path.is_file()
        assert photo_path.read_bytes() == fake_jpg

        listed = store.list_visual_memories()
        assert len(listed) == 1
        assert listed[0].id == vis.id
        assert "钥匙" in listed[0].objects

        # FTS5 recall hits the linked visual memory with captured_at populated
        hits = store.recall("我钥匙放哪了", top_k=3, now=captured + timedelta(hours=3))
        assert len(hits) >= 1
        assert hits[0].kind == "visual"
        assert hits[0].visual_id == vis.id
        assert hits[0].captured_at.startswith("2026-12-11T10:25:00")
        assert "玄关" in hits[0].location_hint

        # Deleting visual memory removes both DB rows and the jpeg file
        assert store.delete_visual_memory(vis.id) is True
        assert store.list_visual_memories() == []
        assert store.get_visual_photo_path(vis.id) is None
        assert not photo_path.exists()


# ---------------------------------------------------------------------------
# AsyncMemoryExtractor Tests (Sync Explicit + Background Async)
# ---------------------------------------------------------------------------


def test_explicit_memory_commands_fast_path(tmp_path):
    with TieredMemoryStore(tmp_path / "memory") as store:
        extractor = AsyncMemoryExtractor(store)

        # Remember preference
        res1 = extractor.try_handle_explicit_command("记住我喜欢喝冰美式", session_id="s1")
        assert res1 is not None
        assert res1.action == "remember"
        assert "冰美式" in res1.spoken_reply
        recalled = store.recall("冰美式")
        assert len(recalled) == 1
        assert recalled[0].kind == "preference"

        # Remember fact
        res2 = extractor.try_handle_explicit_command("帮我记一下周三下午三点开组会", session_id="s1")
        assert res2 is not None
        assert res2.action == "remember"
        assert len(store.recall("周三开组会")) == 1

        # Must NOT hijack visual-memory capture commands
        assert extractor.try_handle_explicit_command("帮我记住我把钥匙放这了") is None
        assert extractor.try_handle_explicit_command("拍下来记住这个白板") is None

        # Must NOT hijack PC Agent file delete commands or questions
        assert extractor.try_handle_explicit_command("帮我把桌面上的测试文件删掉") is None
        assert extractor.try_handle_explicit_command("你还记住我喜欢喝什么吗？") is None

        # Seed key & door-card memories to ensure casual "忘记" statements NEVER destroy them
        store.add_memory("钥匙放在玄关抽屉里", kind="fact", tags=["钥匙"])
        store.add_memory("门禁卡放在客厅鞋柜上", kind="fact", tags=["门禁卡"])

        # Must NOT hijack casual first-person "忘记" statements or English "forget it"
        for safe_utterance in (
            "忘记带钥匙了",
            "对了，忘记门禁卡放哪了",
            "忘记了",
            "忘掉了",
            "我忘记密码了",
            "forget it",
            "Forget about it",
            "forget that",
        ):
            assert extractor.try_handle_explicit_command(safe_utterance) is None, safe_utterance

        assert len(store.recall("钥匙")) == 1
        assert len(store.recall("门禁卡")) == 1

        # Explicit framed "忘记" commands DO work
        res_framed = extractor.try_handle_explicit_command("帮我忘记关于门禁卡的记忆")
        assert res_framed is not None
        assert res_framed.action == "forget"
        assert res_framed.affected_count == 1
        assert store.recall("门禁卡") == []

        # Explicit forget archives matching memory
        res_forget = extractor.try_handle_explicit_command("忘掉关于冰美式的记忆")
        assert res_forget is not None
        assert res_forget.action == "forget"
        assert res_forget.affected_count == 1
        assert store.recall("冰美式") == []

        # Forget when nothing matches returns friendly reply
        res_empty = extractor.try_handle_explicit_command("忘记关于火星基地的记忆")
        assert res_empty is not None
        assert res_empty.affected_count == 0
        assert "没有找到" in res_empty.spoken_reply


def test_async_background_extraction_dedupe_and_error_swallowing(tmp_path):
    async def _run():
        with TieredMemoryStore(tmp_path / "memory") as store:
            calls: list[str] = []

            async def fake_llm(prompt: str) -> dict:
                calls.append(prompt)
                return {
                    "memories": [
                        {
                            "kind": "preference",
                            "content": "用户喝咖啡偏好冰美式不加糖",
                            "tags": ["咖啡", "冰美式"],
                            "importance": 0.85,
                        },
                        {
                            "kind": "fact",
                            "content": "用户在研究肝包虫超声分类项目",
                            "tags": ["科研", "肝包虫"],
                            "importance": 0.8,
                        },
                    ],
                    "profile_facts": ["咖啡偏好：冰美式不加糖"],
                }

            extractor = AsyncMemoryExtractor(store, llm_json_fn=fake_llm)

            # First scheduled extraction stores memories + auto profile section
            task1 = extractor.schedule_extraction(
                "s1",
                "我平时只喝冰美式不加糖，最近在赶肝包虫超声论文。",
                "好的，喝冰美式提提神，论文加油。",
            )
            assert task1 is not None
            stored1 = await task1
            assert len(stored1) == 2
            assert len(calls) == 1
            assert "咖啡偏好：冰美式不加糖" in store.get_markdown_file("user_profile.md")

            # Second identical extraction deduplicates cleanly
            task2 = extractor.schedule_extraction(
                "s2",
                "我平时只喝冰美式不加糖，最近在赶肝包虫超声论文。",
                "嗯嗯记住啦。",
            )
            assert task2 is not None
            stored2 = await task2
            assert stored2 == []
            assert len(store.list_memories()) == 2
            assert store.get_markdown_file("user_profile.md").count("咖啡偏好：冰美式不加糖") == 1

            # Fenced JSON string output also works
            async def fenced_llm(_prompt: str) -> str:
                return '```json\n{"memories":[{"kind":"episode","content":"计划周六去爬山","tags":["周末"],"importance":0.6}],"profile_facts":[]}\n```'

            task3 = extractor.schedule_extraction(
                "s3",
                "我打算周六去爬山放松一下。",
                "听起来不错，记得带水。",
                llm_json_fn=fenced_llm,
            )
            assert task3 is not None
            stored3 = await task3
            assert len(stored3) == 1
            assert stored3[0].kind == "episode"

            # Failing llm_json_fn is logged and swallowed cleanly
            async def failing_llm(_prompt: str) -> dict:
                raise RuntimeError("upstream LLM timeout")

            task4 = extractor.schedule_extraction(
                "s4",
                "今天天气真不错，我想记个事情。",
                "好呀。",
                llm_json_fn=failing_llm,
            )
            assert task4 is not None
            stored4 = await task4
            assert stored4 == []

            await extractor.drain()

    asyncio.run(_run())


# ---------------------------------------------------------------------------
# AssistantPromptBuilder Tests
# ---------------------------------------------------------------------------


def test_prompt_builder_assembles_deterministic_budgeted_prompt(tmp_path):
    tz = timezone(timedelta(hours=8))
    now = datetime(2026, 12, 11, 20, 15, tzinfo=tz)

    mgr = PersonaManager(tmp_path)
    dafeiyu = mgr.get("dafeiyu")
    assistant = mgr.get("assistant")
    assert dafeiyu is not None and assistant is not None

    with TieredMemoryStore(tmp_path / "memory") as store:
        store.put_markdown_file(
            "user_profile.md",
            "# 用户画像\n- 称呼：阿明\n- 常用偏好：冰美式\n",
        )
        store.add_visual_memory(
            b"\xff\xd8\xff\xe0fake",
            {
                "title": "门禁卡位置",
                "summary": "蓝色门禁卡放在玄关鞋柜托盘上",
                "objects": ["门禁卡"],
                "location_hint": "玄关鞋柜",
            },
            captured_at=datetime(2026, 12, 11, 8, 40, tzinfo=tz),
        )

        builder = AssistantPromptBuilder(store, default_char_budget=3000)

        p1 = builder.build(
            dafeiyu,
            "我门禁卡放哪了",
            "sess-1",
            now=now,
            last_interaction_at=now - timedelta(minutes=5),
            recent_turns=2,
            extra_sections=[
                "【今日待办】\n- 晚上9点提交周报",
                "【待确认高危操作】\n- 等待确认是否移入回收站：test.txt",
            ],
        )
        p2 = builder.build(
            dafeiyu,
            "我门禁卡放哪了",
            "sess-1",
            now=now,
            last_interaction_at=now - timedelta(minutes=5),
            recent_turns=2,
            extra_sections=[
                "【今日待办】\n- 晚上9点提交周报",
                "【待确认高危操作】\n- 等待确认是否移入回收站：test.txt",
            ],
        )
        # Deterministic output
        assert p1 == p2
        assert "蓝色小鲸鱼娘" in p1
        assert GLASSES_SPOKEN_RULES in p1
        assert "2026-12-11 20:15（周五）" in p1
        assert "时段状态：" in p1
        assert "称呼：阿明" in p1
        assert "视觉记忆" in p1
        assert "2026-12-11 08:40" in p1
        assert "玄关鞋柜" in p1
        assert "晚上9点提交周报" in p1
        assert "待确认高危操作" in p1
        assert len(p1) <= 3000

        # Assistant persona has mood_enabled=False -> omits mood hint
        p_assist = builder.build(assistant, "我门禁卡放哪了", "sess-1", now=now)
        assert "时段状态：" not in p_assist
        assert "2026-12-11 20:15（周五）" in p_assist

        # Strict character budget enforcement
        tight_budget = 450
        p_tight = builder.build(
            dafeiyu,
            "我门禁卡放哪了",
            "sess-1",
            now=now,
            extra_sections=["【长提示】" + "A" * 1000],
            char_budget=tight_budget,
        )
        assert len(p_tight) <= tight_budget

        # memory_enabled=False skips profile & recall
        p_nomem = builder.build(
            dafeiyu,
            "我门禁卡放哪了",
            "sess-1",
            now=now,
            memory_enabled=False,
        )
        assert "称呼：阿明" not in p_nomem
        assert "相关长期记忆" not in p_nomem


# ---------------------------------------------------------------------------
# VisionRouter Intent Extension Tests
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "utterance",
    [
        "帮我记住我把钥匙放这了",
        "记住我把门禁卡放这里了",
        "拍下来记住这个白板",
        "拍张照记住我车停在这儿",
        "帮我记一下这张小票",
        "帮我把眼前这个画面存进视觉相册",
        "Remember where I put my keys",
        "Take a photo to remember this whiteboard",
        "Save this to visual memory",
    ],
)
def test_vision_router_visual_memory_intent(utterance: str):
    dec = detect_visual_intent(utterance)
    assert dec.need_photo is True
    assert dec.intent == "visual_memory"
    assert dec.matched_keyword != ""
    assert dec.photo_question == utterance


@pytest.mark.parametrize(
    "utterance",
    [
        "帮我看看这是什么",
        "拍一下桌上的水杯",
        "屏幕上的报错是什么意思",
        "What am I looking at right now?",
    ],
)
def test_vision_router_inspect_intent(utterance: str):
    dec = detect_visual_intent(utterance)
    assert dec.need_photo is True
    assert dec.intent == "inspect"


@pytest.mark.parametrize(
    "utterance",
    [
        "记住我喜欢喝冰美式",
        "帮我记一下周三下午三点开会",
        "我门禁卡放哪了",
        "你记得我把钥匙放哪了吗？",
        "Do you remember where I put my keys",
        "明天北京天气怎么样",
        "",
    ],
)
def test_vision_router_non_visual_intent_is_none(utterance: str):
    dec = detect_visual_intent(utterance)
    assert dec.need_photo is False
    assert dec.intent == "none"


def test_vision_route_decision_default_backward_compatible():
    dec = VisionRouteDecision(need_photo=False)
    assert dec.intent == "none"
    assert dec.matched_keyword == ""
    assert dec.photo_question == ""
