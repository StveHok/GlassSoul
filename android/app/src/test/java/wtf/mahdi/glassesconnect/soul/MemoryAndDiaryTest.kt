package wtf.mahdi.glassesconnect.soul

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.memory.DefaultPersonas
import wtf.mahdi.glassesconnect.soul.memory.DiaryEntryRecord
import wtf.mahdi.glassesconnect.soul.memory.ExplicitMemoryCommandResult
import wtf.mahdi.glassesconnect.soul.memory.FlashNoteRecord
import wtf.mahdi.glassesconnect.soul.memory.FtsTokenizer
import wtf.mahdi.glassesconnect.soul.memory.InMemorySoulDataStore
import wtf.mahdi.glassesconnect.soul.memory.MarkdownDoc
import wtf.mahdi.glassesconnect.soul.memory.MarkdownMemoryMerger
import wtf.mahdi.glassesconnect.soul.memory.MemoryExtractor
import wtf.mahdi.glassesconnect.soul.memory.MemoryRecord
import wtf.mahdi.glassesconnect.soul.memory.NightlyConsolidator
import wtf.mahdi.glassesconnect.soul.memory.PersonaRecord
import wtf.mahdi.glassesconnect.soul.memory.PromptContextBuilder
import wtf.mahdi.glassesconnect.soul.memory.ReminderRecord
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.SyncChangesBundle
import wtf.mahdi.glassesconnect.soul.memory.TodoRecord
import wtf.mahdi.glassesconnect.soul.memory.VisionIntent
import wtf.mahdi.glassesconnect.soul.memory.VisionIntentRouter
import wtf.mahdi.glassesconnect.soul.memory.VisualCaptionInput
import wtf.mahdi.glassesconnect.soul.memory.VisualMemoryRecord
import java.util.Calendar
import java.util.TimeZone

class MemoryAndDiaryTest {
    private val shanghaiTz: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    private fun localTimeMs(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int): Long {
        return Calendar.getInstance(shanghaiTz).apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun chineseFtsTokenizationAndRecallWorkAccurately() {
        val tokens = FtsTokenizer.tokenizeForFts("门禁卡放在客厅玄关鞋柜，喜欢冰美式，周三开会")
        assertTrue(tokens.contains("门禁"))
        assertTrue(tokens.contains("禁卡"))
        assertTrue(tokens.contains("冰美"))
        assertTrue(tokens.contains("美式"))
        assertTrue(tokens.contains("周三"))
        assertTrue(tokens.contains("开会"))

        val ftsQuery = FtsTokenizer.buildFtsQuery("我的门禁卡放哪了")
        assertTrue(ftsQuery.contains("\"门禁\""))
        assertTrue(ftsQuery.contains("\"禁卡\""))
        assertTrue(ftsQuery.contains(" OR "))

        val repo = SoulMemoryRepository(InMemorySoulDataStore())
        val now = localTimeMs(2026, 12, 11, 14, 0)
        repo.addMemory("门禁卡放在客厅玄关鞋柜第二个抽屉里", kind = MemoryRecord.KIND_FACT, tags = listOf("钥匙", "门禁卡"), importance = 0.85, createdAtMs = now)
        repo.addMemory("平时最喜欢喝冰美式，少冰不加糖", kind = MemoryRecord.KIND_PREFERENCE, tags = listOf("咖啡"), importance = 0.8, createdAtMs = now)
        repo.addMemory("下周三上午十点开会评审眼镜端架构", kind = MemoryRecord.KIND_EPISODE, tags = listOf("会议"), importance = 0.75, createdAtMs = now)
        repo.addMemory("门口有一只橘猫在晒太阳", kind = MemoryRecord.KIND_EPISODE, importance = 0.3, createdAtMs = now)

        val hitCard = repo.recallMemories("我的门禁卡放哪了", topK = 3, nowMs = now)
        assertTrue(hitCard.isNotEmpty())
        assertTrue(hitCard.first().memory.content.contains("门禁卡"))
        assertFalse(hitCard.any { it.memory.content.contains("橘猫") })

        val hitCoffee = repo.recallMemories("冰美式", topK = 3, nowMs = now)
        assertTrue(hitCoffee.isNotEmpty())
        assertTrue(hitCoffee.first().memory.content.contains("冰美式"))

        val hitMeeting = repo.recallMemories("周三开会", topK = 3, nowMs = now)
        assertTrue(hitMeeting.isNotEmpty())
        assertTrue(hitMeeting.first().memory.content.contains("周三"))
        assertEquals(1, hitMeeting.first().memory.accessCount)
    }

    @Test
    fun explicitRememberAndFramedForgetSafety() {
        val repo = SoulMemoryRepository(InMemorySoulDataStore())
        val extractor = MemoryExtractor(repo)
        val now = localTimeMs(2026, 12, 11, 15, 0)

        // Explicit remember
        val rem1 = extractor.tryHandleExplicitCommand("大肥鱼，帮我记一下我最爱喝冰美式不加糖", sessionId = "s1", nowMs = now)
        assertNotNull(rem1)
        assertEquals(ExplicitMemoryCommandResult.ACTION_REMEMBER, rem1!!.action)
        assertEquals(1, rem1.affectedCount)

        val rem2 = extractor.tryHandleExplicitCommand("记住我的门禁卡放在书桌左上角", sessionId = "s1", nowMs = now)
        assertNotNull(rem2)
        assertEquals(ExplicitMemoryCommandResult.ACTION_REMEMBER, rem2!!.action)

        // Casual "忘记" and English "forget it" MUST NOT delete anything
        assertNull(extractor.tryHandleExplicitCommand("我今天忘记带钥匙了"))
        assertNull(extractor.tryHandleExplicitCommand("忘记带门禁卡了"))
        assertNull(extractor.tryHandleExplicitCommand("forget it"))
        assertNull(extractor.tryHandleExplicitCommand("forget that"))
        // Recall questions MUST NOT be intercepted
        assertNull(extractor.tryHandleExplicitCommand("你记得我的门禁卡放哪了吗？"))
        assertNull(extractor.tryHandleExplicitCommand("我的门禁卡在哪里"))
        // Visual memory request MUST NOT be hijacked as text-only remember
        assertNull(extractor.tryHandleExplicitCommand("帮我记住我把钥匙放这了"))

        // Verify memories are still intact
        assertTrue(repo.recallMemories("门禁卡", nowMs = now).isNotEmpty())
        assertTrue(repo.recallMemories("冰美式", nowMs = now).isNotEmpty())

        // Framed forget commands MUST succeed and tombstone matching memories
        val f1 = extractor.tryHandleExplicitCommand("帮我忘记关于冰美式的记忆", nowMs = now + 1000)
        assertNotNull(f1)
        assertEquals(ExplicitMemoryCommandResult.ACTION_FORGET, f1!!.action)
        assertEquals(1, f1.affectedCount)
        assertTrue(repo.recallMemories("冰美式", nowMs = now + 2000).isEmpty())

        val f2 = extractor.tryHandleExplicitCommand("忘记门禁卡的记忆", nowMs = now + 3000)
        assertNotNull(f2)
        assertEquals(1, f2!!.affectedCount)
        assertTrue(repo.recallMemories("门禁卡", nowMs = now + 4000).isEmpty())

        // Unmatched framed forget reports gracefully
        val f3 = extractor.tryHandleExplicitCommand("帮我忘记关于火星基地的事", nowMs = now + 5000)
        assertNotNull(f3)
        assertEquals(0, f3!!.affectedCount)
    }

    @Test
    fun postTurnExtractionDeduplicatesAppendsAutoProfileAndSwallowsErrors() {
        val repo = SoulMemoryRepository(InMemorySoulDataStore())
        val extractor = MemoryExtractor(repo)
        repo.addMemory("用户习惯每天早上喝冰美式", kind = MemoryRecord.KIND_PREFERENCE)

        val stored = extractor.extractAndStore(
            sessionId = "s2",
            userText = "我叫小陈，在杭州做嵌入式开发，平时早上喝冰美式，对花生过敏。",
            answer = "记下啦，以后给你推荐吃的会避开花生。",
        ) { _ ->
            """
            ```json
            {
              "memories": [
                {"kind": "preference", "content": "用户习惯每天早上喝冰美式", "tags": ["咖啡"], "importance": 0.7},
                {"kind": "fact", "content": "用户对花生严重过敏", "tags": ["过敏", "健康"], "importance": 0.95, "profile_worthy": true},
                {"kind": "fact", "content": "用户对花生严重过敏！", "tags": ["过敏"], "importance": 0.8}
              ],
              "profile_facts": ["称呼：小陈", "职业：杭州嵌入式工程师"]
            }
            ```
            """.trimIndent()
        }

        // Duplicate existing memory & duplicate within batch both skipped -> only 1 new memory inserted
        assertEquals(1, stored.size)
        assertTrue(stored.first().content.contains("花生"))

        val profile = repo.getMarkdownDoc(MarkdownMemoryMerger.FILE_USER_PROFILE).content
        assertTrue(profile.contains("## 自动沉淀"))
        assertTrue(profile.contains("- 称呼：小陈"))
        assertTrue(profile.contains("- 职业：杭州嵌入式工程师"))
        assertTrue(profile.contains("- 用户对花生严重过敏"))

        // Throwing LLM must be caught silently and return emptyList
        var logged = false
        val silentExtractor = MemoryExtractor(repo, logger = { _, _ -> logged = true })
        val failed = silentExtractor.extractAndStore("s3", "今天讨论了一下新架构方案", "好的") {
            throw RuntimeException("simulated network error")
        }
        assertTrue(failed.isEmpty())
        assertTrue(logged)
    }

    @Test
    fun markdownAutoSectionUnionMergePreservesManualEditsAndBothSidesBullets() {
        val local = """
            # 用户画像

            - 称呼：老王（手机手动改）

            ## 自动沉淀
            - 喜欢喝冰美式
            - 手机端沉淀：周三固定开会

            ## 备注
            本地备注
        """.trimIndent() + "\n"

        val remote = """
            # 用户画像

            - 称呼：老王（电脑最新手动编辑）

            ## 自动沉淀
            - 喜欢喝冰美式！
            - 电脑端沉淀：习惯用深色主题

            ## 备注
            电脑端最新备注
        """.trimIndent() + "\n"

        val merged = MarkdownMemoryMerger.mergeAutoSection(
            localContent = local,
            localTs = 1000L,
            incomingContent = remote,
            incomingTs = 2000L,
        )

        assertTrue(merged.changedLocal)
        assertEquals(2001L, merged.updatedAtMs)
        // Newer remote manual edits win outside `## 自动沉淀`
        assertTrue(merged.content.contains("老王（电脑最新手动编辑）"))
        assertTrue(merged.content.contains("电脑端最新备注"))
        // Both sides' auto bullets are union-merged and deduplicated (punctuation-insensitive)
        assertTrue(merged.content.contains("- 电脑端沉淀：习惯用深色主题"))
        assertTrue(merged.content.contains("- 手机端沉淀：周三固定开会"))
        val coffeeCount = merged.content.lines().count { it.contains("冰美式") }
        assertEquals(1, coffeeCount)

        // Strict filename whitelist rejects traversal
        var rejected = false
        try {
            MarkdownMemoryMerger.validateFilename("../secret.md")
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun lwwSyncAndTombstoneNeverResurrectedPlusJsonRoundTrip() {
        val phoneRepo = SoulMemoryRepository(InMemorySoulDataStore())
        val pcRepo = SoulMemoryRepository(InMemorySoulDataStore())

        // Round-trip sync JSON for every model (including PC wire fields)
        val pJson = DefaultPersonas.builtInList().first().copy(ttsProvider = "breezeblue", ttsVoiceId = "voc_1").toSyncJson()
        val pParsed = PersonaRecord.fromSyncJson(pJson)
        assertEquals("dafeiyu", pParsed.id)
        assertEquals("breezeblue", pParsed.ttsProvider)
        assertEquals("voc_1", pParsed.ttsVoiceId)

        // MiMo persona override round-trips intact; legacy Azure persona override normalizes to null & clears *Neural voice
        val mimoPersonaJson = DefaultPersonas.builtInList().first()
            .copy(ttsProvider = "mimo", ttsVoiceId = "茉莉")
            .toSyncJson()
        val mimoParsed = PersonaRecord.fromSyncJson(mimoPersonaJson)
        assertEquals("mimo", mimoParsed.ttsProvider)
        assertEquals("茉莉", mimoParsed.ttsVoiceId)

        val legacyAzurePersonaJson = JSONObject(
            """{"id":"custom_p","name":"旧角色","system_prompt":"测试","tts_provider":"azure","tts_voice_id":"zh-CN-XiaoxiaoNeural","updated_at_ms":6000,"deleted":false}""",
        )
        val normalizedPersona = PersonaRecord.fromSyncJson(legacyAzurePersonaJson)
        assertNull(normalizedPersona.ttsProvider)
        assertEquals("", normalizedPersona.ttsVoiceId)

        // Applying a legacy Azure persona via SyncChangesBundle also normalizes before storing
        phoneRepo.applySyncChanges(
            SyncChangesBundle(
                personas = listOf(
                    PersonaRecord(
                        id = "sync_azure_p",
                        name = "同步旧角色",
                        systemPrompt = "测试",
                        ttsProvider = "AZURE",
                        ttsVoiceId = "zh-CN-YunxiNeural",
                        updatedAtMs = 7000L,
                    ),
                ),
            ),
        )
        val storedNormalized = phoneRepo.getPersona("sync_azure_p")
        assertNotNull(storedNormalized)
        assertNull(storedNormalized!!.ttsProvider)
        assertEquals("", storedNormalized.ttsVoiceId)

        val pcTodoJson = JSONObject(
            """{"id":"todo_1","title":"买咖啡豆","priority":"high","status":"done","updated_at_ms":5000,"deleted":false}""",
        )
        val parsedTodo = TodoRecord.fromSyncJson(pcTodoJson)
        assertTrue(parsedTodo.completed)
        assertEquals("high", parsedTodo.priority)

        val pcNoteJson = JSONObject(
            """{"id":"note_1","content":"灵感：双端同步","tags":"架构,灵感","updated_at_ms":5000,"deleted":false}""",
        )
        val parsedNote = FlashNoteRecord.fromSyncJson(pcNoteJson)
        assertEquals(listOf("架构", "灵感"), parsedNote.tags)

        val pcRemJson = JSONObject(
            """{"id":"rem_1","message":"喝水","remind_at_ts":1765432100.0,"status":"pending","repeat_rule":"daily","updated_at_ms":5000,"deleted":false}""",
        )
        val parsedRem = ReminderRecord.fromSyncJson(pcRemJson)
        assertEquals(1765432100_000L, parsedRem.triggerAtMs)
        assertFalse(parsedRem.fired)

        // Seed identical memory on both sides at ts = 1000
        val sharedMem = MemoryRecord(
            id = "mem_sync_01",
            kind = MemoryRecord.KIND_FACT,
            content = "钥匙放在玄关柜上",
            tags = listOf("钥匙"),
            importance = 0.8,
            createdAtMs = 1000L,
            updatedAtMs = 1000L,
        )
        phoneRepo.applySyncChanges(SyncChangesBundle(memories = listOf(sharedMem)))
        pcRepo.applySyncChanges(SyncChangesBundle(memories = listOf(sharedMem)))

        // Phone deletes memory at ts = 3000 -> tombstone created
        assertTrue(phoneRepo.deleteMemory("mem_sync_01", nowMs = 3000L))
        assertNull(phoneRepo.getMemory("mem_sync_01"))

        // Stale PC active update at ts = 2000 MUST NOT resurrect phone tombstone
        val stalePcUpdate = sharedMem.copy(content = "旧版本修改", updatedAtMs = 2000L, deleted = false)
        val staleRes = phoneRepo.applySyncChanges(SyncChangesBundle(memories = listOf(stalePcUpdate)))
        assertEquals(0, staleRes.memoriesApplied)
        assertTrue(phoneRepo.getMemory("mem_sync_01", includeDeleted = true)!!.deleted)

        // Equal-timestamp active record at ts = 3000 MUST NOT resurrect tombstone either
        val tieActive = sharedMem.copy(content = "同时间戳活跃记录", updatedAtMs = 3000L, deleted = false)
        assertEquals(0, phoneRepo.applySyncChanges(SyncChangesBundle(memories = listOf(tieActive))).memoriesApplied)

        // Phone pushes delta since ts = 1500 to PC -> tombstone propagates and deletes on PC
        val delta = phoneRepo.collectSyncChangesSince(1500L)
        val roundTrippedDelta = SyncChangesBundle.fromSyncJson(delta.toSyncJson())
        assertTrue(roundTrippedDelta.memories.any { it.id == "mem_sync_01" && it.deleted })
        pcRepo.applySyncChanges(roundTrippedDelta)
        assertNull(pcRepo.getMemory("mem_sync_01"))
        assertTrue(pcRepo.getMemory("mem_sync_01", includeDeleted = true)!!.deleted)

        // Built-in persona cannot be deleted by remote sync tombstone
        val evilDelete = DefaultPersonas.builtInList().first().copy(deleted = true, updatedAtMs = 999_999L)
        val personaRes = phoneRepo.applySyncChanges(SyncChangesBundle(personas = listOf(evilDelete)))
        assertEquals(0, personaRes.personasApplied)
        assertNotNull(phoneRepo.getPersona(DefaultPersonas.ID_DAFEIYU))

        // Visual & Diary & Markdown round-trip inside SyncChangesBundle
        val vis = VisualMemoryRecord("vis_abc123", "mem_vis_01", "visuals/vis_abc123.jpg", "白板", "架构草图", listOf("白板"), "办公室", 4000L, 4000L)
        val diary = DiaryEntryRecord("diary_01", "2026-12-11", "dafeiyu", "今日日记", "正文内容", "梦境碎片", listOf("vis_abc123"), """{"energy":60}""", """{"rice_bowls":1.5}""", 4000L, 4000L)
        val md = MarkdownDoc("user_profile.md", "# 用户画像\n\n## 自动沉淀\n- 喜欢徒步\n", 4500L)
        val bundle = SyncChangesBundle(
            visualMemories = listOf(vis),
            diaryEntries = listOf(diary),
            todos = listOf(parsedTodo),
            flashNotes = listOf(parsedNote),
            reminders = listOf(parsedRem),
            markdownDocs = mapOf("user_profile.md" to md),
        )
        val parsedBundle = SyncChangesBundle.fromSyncJson(bundle.toSyncJson())
        val applied = pcRepo.applySyncChanges(parsedBundle)
        assertEquals(1, applied.visualMemoriesApplied)
        assertEquals(1, applied.diaryEntriesApplied)
        assertEquals(1, applied.todosApplied)
        assertEquals(1, applied.flashNotesApplied)
        assertEquals(1, applied.remindersApplied)
        assertEquals(1, applied.markdownDocsApplied)
        assertTrue(pcRepo.getMarkdownDoc("user_profile.md").content.contains("喜欢徒步"))
    }

    @Test
    fun nightlyConsolidatorDeduplicatesDecaysGeneratesDiaryAndOneTimeMorningDream() {
        val repo = SoulMemoryRepository(InMemorySoulDataStore())
        val consolidator = NightlyConsolidator(repo, timeZone = shanghaiTz)

        val nightMs = localTimeMs(2026, 12, 11, 23, 15)
        val ninetyDaysAgoMs = nightMs - 90L * 86_400_000L

        // 1. Two near-identical recent memories (Jaccard >= 0.72)
        val m1 = repo.addMemory("平时最喜欢喝冰美式咖啡不加糖", kind = MemoryRecord.KIND_PREFERENCE, tags = listOf("咖啡"), importance = 0.7, createdAtMs = nightMs - 3600_000L)
        val m2 = repo.addMemory("平时最喜欢喝冰美式咖啡不加糖哦", kind = MemoryRecord.KIND_PREFERENCE, tags = listOf("饮品"), importance = 0.85, createdAtMs = nightMs - 1800_000L)
        assertTrue(FtsTokenizer.jaccardSimilarity(m1.content, m2.content) >= NightlyConsolidator.NIGHTLY_DEDUPE_JACCARD_THRESHOLD)

        // 2. Old low-importance untouched trivia vs old high-importance & frequently accessed facts
        val staleTrivia = repo.upsertMemoryRecord(
            MemoryRecord(
                id = "mem_stale_trivia",
                kind = MemoryRecord.KIND_EPISODE,
                content = "某天路过街角看见一辆红色卡车",
                importance = 0.2,
                accessCount = 0,
                lastAccessedMs = 0L,
                decayScore = 1.0,
                createdAtMs = ninetyDaysAgoMs,
                updatedAtMs = ninetyDaysAgoMs,
            ),
        )
        val protectedHighImp = repo.upsertMemoryRecord(
            MemoryRecord(
                id = "mem_high_imp",
                kind = MemoryRecord.KIND_FACT,
                content = "用户对花生严重过敏必须避开",
                importance = 0.95,
                accessCount = 2,
                lastAccessedMs = ninetyDaysAgoMs,
                decayScore = 1.0,
                createdAtMs = ninetyDaysAgoMs,
                updatedAtMs = ninetyDaysAgoMs,
            ),
        )
        val protectedFreq = repo.upsertMemoryRecord(
            MemoryRecord(
                id = "mem_freq_hit",
                kind = MemoryRecord.KIND_FACT,
                content = "家庭门禁密码与玄关收纳习惯",
                importance = 0.55,
                accessCount = 12,
                lastAccessedMs = ninetyDaysAgoMs,
                decayScore = 1.0,
                createdAtMs = ninetyDaysAgoMs,
                updatedAtMs = ninetyDaysAgoMs,
            ),
        )

        // 3. Today's visual memory & completed todo
        val vis = repo.addVisualMemory(
            photoBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
            caption = VisualCaptionInput(title = "黄昏窗外晚霞", summary = "橘粉色云层映在写字楼玻璃上", objects = listOf("晚霞"), locationHint = "阳台"),
            capturedAtMs = localTimeMs(2026, 12, 11, 17, 40),
        )
        val todo = repo.upsertTodo(TodoRecord(id = "", title = "提交 GlassSoul 记忆模块单测", createdAtMs = localTimeMs(2026, 12, 11, 10, 0)))
        repo.completeTodo(todo.id, nowMs = localTimeMs(2026, 12, 11, 16, 30))

        val persona = repo.getActivePersona(DefaultPersonas.ID_DAFEIYU)
        val result = consolidator.runNightlyPatrol(
            nowMs = nightMs,
            persona = persona,
            todayTurns = listOf("聊了眼镜端记忆架构", "拍了阳台晚霞"),
            todayRiceBowls = 1.8,
            moodSnapshotJson = """{"energy":32,"mood":26,"warmth":74}""",
        ) { _ ->
            """
            {
              "title": "晚霞与一点八碗白饭",
              "body": "今天跟着你跑完了一整天，总共才干掉一点八碗白饭，算非常省粮的小鲸鱼啦！下午在阳台拍到那片橘粉色的晚霞真的很好看，我第一时间给你存进视觉相册了。看你把记忆模块待办稳稳划掉的时候，我尾巴都跟着翘起来了，今晚好好睡一觉吧。",
              "dream_fragment": "昨晚梦见咱们把橘粉色晚霞折成纸船，顺着星河飘进了一碗热腾腾的白饭里。"
            }
            """.trimIndent()
        }

        assertFalse(result.usedOfflineFallback)
        assertEquals("2026-12-11", result.dateStr)
        assertEquals(1, result.deduplicatedCount)
        assertTrue(result.decayUpdatedCount >= 3)
        assertEquals(listOf(vis.id), result.diaryEntry.photoIds)
        assertTrue(result.diaryEntry.body.length in 100..200)
        assertTrue(result.diaryEntry.dreamFragment.contains("晚霞"))

        // Verify duplicate survivor kept merged tags and loser was tombstoned
        val survivor = repo.getMemory(m2.id)
        assertNotNull(survivor)
        assertTrue(survivor!!.tags.contains("咖啡"))
        assertTrue(survivor.tags.contains("饮品"))
        assertNull(repo.getMemory(m1.id))

        // Verify decay protection: stale trivia faded far below high-importance and frequently accessed memories
        val triviaDecay = repo.getMemory(staleTrivia.id)!!.decayScore
        val highImpDecay = repo.getMemory(protectedHighImp.id)!!.decayScore
        val freqDecay = repo.getMemory(protectedFreq.id)!!.decayScore
        assertTrue("Expected trivia decay < 0.45, got $triviaDecay", triviaDecay < 0.45)
        assertTrue("Expected highImpDecay ($highImpDecay) > triviaDecay ($triviaDecay) + 0.3", highImpDecay > triviaDecay + 0.3)
        assertTrue("Expected freqDecay ($freqDecay) > triviaDecay ($triviaDecay) + 0.3", freqDecay > triviaDecay + 0.3)

        // Morning dream fragment delivered ONCE on 2026-12-12, then returns null
        val firstMorning = consolidator.getLatestDreamFragmentForMorning("2026-12-12")
        assertNotNull(firstMorning)
        assertTrue(firstMorning!!.contains("晚霞"))
        assertNull(consolidator.getLatestDreamFragmentForMorning("2026-12-12"))

        // Graceful offline fallback when LLM fails (next night: also verifies stale decay never bounces back up!)
        val fallbackRes = consolidator.runNightlyPatrol(
            nowMs = localTimeMs(2026, 12, 12, 23, 10),
            persona = persona,
            todayTurns = listOf("早上问了天气"),
            todayRiceBowls = 0.6,
            moodSnapshotJson = "{}",
        ) { _ -> throw IllegalStateException("offline") }
        assertTrue(fallbackRes.usedOfflineFallback)
        assertTrue(fallbackRes.diaryEntry.body.length >= 60)
        assertTrue(fallbackRes.diaryEntry.dreamFragment.isNotBlank())
        val nextNightTriviaDecay = repo.getMemory(staleTrivia.id)!!.decayScore
        assertTrue(
            "Stale trivia decay must not bounce upward on subsequent nights: day90=$triviaDecay day91=$nextNightTriviaDecay",
            nextNightTriviaDecay <= triviaDecay + 0.0001,
        )
    }

    @Test
    fun personaSwitchVisionRouterAndPromptContextBuilderBudget() {
        val repo = SoulMemoryRepository(InMemorySoulDataStore())
        // Persona alias voice switching
        assertEquals(DefaultPersonas.ID_DAFEIYU, repo.matchPersonaSwitchAlias("切换大肥鱼模式"))
        assertEquals(DefaultPersonas.ID_ASSISTANT, repo.matchPersonaSwitchAlias("帮我换成效率助手"))
        assertEquals(DefaultPersonas.ID_ASSISTANT, repo.matchPersonaSwitchAlias("switch to assistant"))
        assertNull(repo.matchPersonaSwitchAlias("怎么切换大肥鱼模式？"))
        assertNull(repo.matchPersonaSwitchAlias("可以换成效率助手吗"))

        // VisionIntentRouter
        assertEquals(VisionIntent.VISUAL_MEMORY, VisionIntentRouter.detect("帮我记住我把钥匙放这了").intent)
        assertEquals(VisionIntent.VISUAL_MEMORY, VisionIntentRouter.detect("拍下来记住这个白板").intent)
        assertEquals(VisionIntent.VISUAL_MEMORY, VisionIntentRouter.detect("remember where i parked").intent)
        assertEquals(VisionIntent.INSPECT, VisionIntentRouter.detect("帮我看看前面这是什么").intent)
        assertEquals(VisionIntent.INSPECT, VisionIntentRouter.detect("读一下配料表").intent)
        assertEquals(VisionIntent.INSPECT, VisionIntentRouter.detect("what is on my screen").intent)
        assertEquals(VisionIntent.NONE, VisionIntentRouter.detect("今天天气怎么样").intent)
        assertEquals(VisionIntent.NONE, VisionIntentRouter.detect("你记得我把钥匙放哪了吗？").intent)

        // PromptContextBuilder with visual capture timestamp, affectLine, profile, and strict budget
        val now = localTimeMs(2026, 12, 11, 19, 30)
        repo.appendAutoProfileFact("喜欢喝冰美式")
        repo.addVisualMemory(
            photoBytes = byteArrayOf(1, 2, 3),
            caption = VisualCaptionInput(title = "门禁卡位置", summary = "蓝白色门禁卡放在玄关托盘里", objects = listOf("门禁卡"), locationHint = "玄关托盘"),
            capturedAtMs = localTimeMs(2026, 12, 11, 9, 15),
        )
        val builder = PromptContextBuilder(store = repo, timeZone = shanghaiTz)
        val dafeiyu = repo.getActivePersona(DefaultPersonas.ID_DAFEIYU)
        val affectLine = "心境状态：精力60/100、心情+20、余温70（傍晚轻松陪伴）。"
        val prompt = builder.buildSystemPrompt(
            persona = dafeiyu,
            transcript = "我的门禁卡放哪了",
            nowMs = now,
            affectLine = affectLine,
            extraSections = listOf("【待办】今晚取快递"),
            charBudget = 3200,
        )

        assertTrue(prompt.length <= 3200)
        assertTrue(prompt.contains("大肥鱼"))
        assertTrue(prompt.contains("2026-12-11 19:30"))
        assertTrue(prompt.contains(affectLine))
        assertTrue(prompt.contains("喜欢喝冰美式"))
        assertTrue(prompt.contains("拍摄时间：2026-12-11 09:15"))
        assertTrue(prompt.contains("今晚取快递"))
        // Blank template bullets like "- 称呼：" should be stripped
        assertFalse(prompt.contains("- 称呼："))

        // Strict tight budget check
        val tight = builder.buildSystemPrompt(
            persona = dafeiyu,
            transcript = "门禁卡",
            nowMs = now,
            affectLine = affectLine,
            extraSections = listOf("【待办】" + "很长的事项".repeat(120)),
            charBudget = 420,
        )
        assertTrue("Tight prompt exceeded budget: ${tight.length}", tight.length <= 420)
    }
}
