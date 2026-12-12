package wtf.mahdi.glassesconnect.soul

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.emotion.AffectEngine
import wtf.mahdi.glassesconnect.soul.emotion.InMemoryAffectStateStore
import wtf.mahdi.glassesconnect.soul.llm.LlmUsage
import wtf.mahdi.glassesconnect.soul.memory.DiaryEntryRecord
import wtf.mahdi.glassesconnect.soul.memory.InMemorySoulDataStore
import wtf.mahdi.glassesconnect.soul.memory.NightlyConsolidator
import wtf.mahdi.glassesconnect.soul.memory.ReminderRecord
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.soul.proactive.BluetoothAudioDeviceDescriptor
import wtf.mahdi.glassesconnect.soul.proactive.PcJobNotice
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveEnvironment
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveGuard
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveKind
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveManager
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveUiStatus
import wtf.mahdi.glassesconnect.soul.proactive.selectGlassesBluetoothRoute
import wtf.mahdi.glassesconnect.soul.tools.ChineseTimeParser
import wtf.mahdi.glassesconnect.soul.tools.PhoneToolbox
import wtf.mahdi.glassesconnect.soul.tools.RemoteToolBridge
import wtf.mahdi.glassesconnect.soul.usage.BalanceChecker
import wtf.mahdi.glassesconnect.soul.usage.InMemoryUsageStore
import wtf.mahdi.glassesconnect.soul.usage.UsageLedger
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

class PhoneToolsAndProactiveTest {
    private val shanghaiTz: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    private fun localMs(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long {
        return Calendar.getInstance(shanghaiTz).apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun readyEnv(): ProactiveEnvironment = ProactiveEnvironment(
        glassesConnected = true,
        aiIdle = true,
        cameraIdle = true,
        recorderIdle = true,
        wearMode = 1L,
        inPhoneCall = false,
        hasBluetoothAudioOutput = true,
    )

    @Test
    fun chineseTimeParserHandlesRelativeAbsoluteRecurringAndRollover() {
        // Friday 2026-12-11 10:00:00 Asia/Shanghai
        val base = localMs(2026, 12, 11, 10, 0, 0)

        // Relative times (including compound "一个半小时后" / "两个半小时后" before bare "半小时后")
        assertEquals(base + 20 * 60_000L, ChineseTimeParser.parse("20分钟后", base, shanghaiTz).triggerAtMs)
        assertEquals(base + 30 * 60_000L, ChineseTimeParser.parse("半小时后", base, shanghaiTz).triggerAtMs)
        assertEquals(base + 30 * 60_000L, ChineseTimeParser.parse("过半小时后", base, shanghaiTz).triggerAtMs)
        assertEquals(base + 90 * 60_000L, ChineseTimeParser.parse("一个半小时后", base, shanghaiTz).triggerAtMs)
        assertEquals(base + 150 * 60_000L, ChineseTimeParser.parse("两个半小时后", base, shanghaiTz).triggerAtMs)
        assertEquals(base + 90 * 60_000L, ChineseTimeParser.parse("1个半小时后", base, shanghaiTz).triggerAtMs)
        assertEquals(base + 2 * 3_600_000L, ChineseTimeParser.parse("两小时后", base, shanghaiTz).triggerAtMs)
        assertEquals(base + 90 * 60_000L, ChineseTimeParser.parse("1小时30分钟后", base, shanghaiTz).triggerAtMs)
        assertEquals(base + 5_000L, ChineseTimeParser.parse("5秒后", base, shanghaiTz).triggerAtMs)

        // Absolute times
        assertEquals(localMs(2026, 12, 12, 9, 0), ChineseTimeParser.parse("明天上午9点", base, shanghaiTz).triggerAtMs)
        assertEquals(localMs(2026, 12, 11, 15, 30), ChineseTimeParser.parse("今天下午3点半", base, shanghaiTz).triggerAtMs)
        assertEquals(localMs(2026, 12, 13, 20, 0), ChineseTimeParser.parse("后天晚上8点", base, shanghaiTz).triggerAtMs)
        assertEquals(localMs(2026, 12, 20, 10, 0), ChineseTimeParser.parse("12月20日10点", base, shanghaiTz).triggerAtMs)
        assertEquals(localMs(2026, 12, 20, 9, 30), ChineseTimeParser.parse("2026-12-20 09:30", base, shanghaiTz).triggerAtMs)

        // Recurring rules
        val daily = ChineseTimeParser.parse("每天早上8点", base, shanghaiTz)
        assertEquals(ChineseTimeParser.REPEAT_DAILY, daily.repeatRule)
        assertEquals(localMs(2026, 12, 12, 8, 0), daily.triggerAtMs)

        // Base is Friday 10:00 -> next "工作日9点" must skip Saturday & Sunday and land on Monday 2026-12-14 09:00!
        val weekdays = ChineseTimeParser.parse("工作日9点", base, shanghaiTz)
        assertEquals(ChineseTimeParser.REPEAT_WEEKDAYS, weekdays.repeatRule)
        assertEquals(localMs(2026, 12, 14, 9, 0), weekdays.triggerAtMs)

        // Repeat rollover computation
        val nextDaily = ChineseTimeParser.computeNextRepeatTriggerMs(
            prevTriggerAtMs = localMs(2026, 12, 11, 8, 0),
            repeatRule = ChineseTimeParser.REPEAT_DAILY,
            nowMs = localMs(2026, 12, 11, 8, 1),
            timeZone = shanghaiTz,
        )
        assertEquals(localMs(2026, 12, 12, 8, 0), nextDaily)

        val nextWeekday = ChineseTimeParser.computeNextRepeatTriggerMs(
            prevTriggerAtMs = localMs(2026, 12, 11, 9, 0), // Friday 09:00
            repeatRule = ChineseTimeParser.REPEAT_WEEKDAYS,
            nowMs = localMs(2026, 12, 11, 9, 1),
            timeZone = shanghaiTz,
        )
        assertEquals(localMs(2026, 12, 14, 9, 0), nextWeekday) // Monday 09:00

        assertNull(ChineseTimeParser.computeNextRepeatTriggerMs(base, "", base, shanghaiTz))
    }

    @Test
    fun phoneToolboxHandlesNativeToolsOpenMeteoCacheWebSearchAndRemoteBridge() {
        val weatherFetches = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/geo") -> MockResponse().setResponseCode(200).setBody(
                        """{"results":[{"name":"上海","latitude":31.23,"longitude":121.47}]}""",
                    )
                    path.startsWith("/forecast") -> {
                        weatherFetches.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "current": {"time":"2026-12-11T10:00","temperature_2m":18.5,"apparent_temperature":17.0,"weather_code":61},
                              "hourly": {
                                "time": ["2026-12-11T09:00","2026-12-11T10:00","2026-12-11T11:00","2026-12-11T12:00","2026-12-11T13:00"],
                                "precipitation_probability": [20, 45, 75, 80, 30]
                              },
                              "daily": {
                                "temperature_2m_max": [21.0],
                                "temperature_2m_min": [12.0],
                                "precipitation_probability_max": [80],
                                "weather_code": [61]
                              }
                            }
                            """.trimIndent(),
                        )
                    }
                    path.startsWith("/ddg_instant") -> {
                        if (path.contains("wiki_only")) {
                            MockResponse().setResponseCode(200).setBody("""{"Heading":"","AbstractText":"","RelatedTopics":[]}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"Heading":"小米AI眼镜","AbstractText":"支持第一视角拍照与语音助手。","AbstractURL":"https://example.com/glasses","RelatedTopics":[]}""",
                            )
                        }
                    }
                    path.startsWith("/ddg_html") -> MockResponse().setResponseCode(200).setBody("<html><body></body></html>")
                    path.startsWith("/wiki_zh") || path.startsWith("/wiki_en") -> MockResponse().setResponseCode(200).setBody(
                        """{"query":{"search":[{"title":"蓝鲸","snippet":"蓝鲸是一种海洋哺乳动物，属于须鲸亚目。"}]}}""",
                    )
                    path.startsWith("/tavily") -> MockResponse().setResponseCode(200).setBody(
                        """{"results":[{"title":"GlassSoul 开源项目","url":"https://example.com/gs","content":"手机直连 AI 眼镜陪伴助手"}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            var now = localMs(2026, 12, 11, 10, 0)
            val repo = SoulMemoryRepository(InMemorySoulDataStore())
            val consolidator = NightlyConsolidator(repo, timeZone = shanghaiTz)
            // Seed yesterday's diary dream fragment for morning briefing
            repo.upsertDiaryEntry(
                DiaryEntryRecord(
                    id = "diary_yest",
                    dateStr = "2026-12-10",
                    personaId = "dafeiyu",
                    title = "昨日日记",
                    body = "昨天测试很顺利。",
                    dreamFragment = "昨晚梦见在雨云上面吃了一大碗白饭。",
                    createdAtMs = now - 86_400_000L,
                    updatedAtMs = now - 86_400_000L,
                ),
            )
            val usageLedger = UsageLedger(
                store = InMemoryUsageStore(),
                tokensPerRiceBowlProvider = { 10_000 },
                clockMs = { now },
                timeZone = shanghaiTz,
            )
            usageLedger.recordLlm("deepseek-chat", LlmUsage(promptTokens = 12_000, completionTokens = 3_000, estimated = false), createdAtMs = now)

            var currentSettings = SoulSettings(weatherDefaultCity = "上海", webSearchTavilyKey = "")
            val remoteCalls = mutableListOf<String>()
            var remoteOnline = true
            val bridge = object : RemoteToolBridge {
                override fun isAvailable(): Boolean = remoteOnline
                override fun getToolSchemas(): List<JSONObject> = listOf(
                    JSONObject(
                        """{"type":"function","function":{"name":"list_workspace_files","description":"列出电脑文件","parameters":{"type":"object"}}}""",
                    ),
                )
                override fun executeRemoteTool(name: String, argsJson: String, sessionId: String): JSONObject {
                    remoteCalls.add("$name:$sessionId")
                    return JSONObject().put("status", "ok").put("files", listOf("README.md"))
                }
            }

            val client = OkHttpClient()
            val toolbox = PhoneToolbox(
                repository = repo,
                consolidator = consolidator,
                usageLedger = usageLedger,
                balanceChecker = BalanceChecker(client),
                httpClient = client,
                settingsProvider = { currentSettings },
                remoteBridge = bridge,
                clockMs = { now },
                timeZone = shanghaiTz,
                openMeteoGeoUrl = server.url("/geo").toString(),
                openMeteoForecastUrl = server.url("/forecast").toString(),
                tavilySearchUrl = server.url("/tavily").toString(),
                ddgInstantUrl = server.url("/ddg_instant").toString(),
                ddgHtmlUrl = server.url("/ddg_html").toString(),
                wikipediaZhApiUrl = server.url("/wiki_zh").toString(),
                wikipediaEnApiUrl = server.url("/wiki_en").toString(),
            )

            // Schemas merge 11 native tools + 1 remote PC tool
            val schemas = toolbox.openAiToolSchemas()
            val names = schemas.map { it.getJSONObject("function").getString("name") }.toSet()
            assertEquals(12, names.size)
            assertTrue("get_weather" in names)
            assertTrue("get_rice_bowl_stats" in names)
            assertTrue("list_workspace_files" in names)

            // Todos (including explicit JSON null for optional fields!)
            val addTodo = JSONObject(toolbox.executeTool("add_todo", """{"title":"整理镜灵文档","due_at":null,"priority":"high"}"""))
            assertEquals("ok", addTodo.getString("status"))
            val completeTodo = JSONObject(toolbox.executeTool("complete_todo", """{"todo_id":null,"title_query":"镜灵文档"}"""))
            assertEquals("ok", completeTodo.getString("status"))
            assertTrue(completeTodo.getJSONObject("todo").getBoolean("completed"))

            // Flash notes
            val addNote = JSONObject(toolbox.executeTool("add_flash_note", """{"content":"蓝牙路由必须校验A2DP","tags":"安全,蓝牙"}"""))
            assertEquals("ok", addNote.getString("status"))
            val searchNotes = JSONObject(toolbox.executeTool("search_notes", """{"query":"A2DP"}"""))
            assertEquals(1, searchNotes.getInt("count"))

            // Reminders
            val setRem = JSONObject(toolbox.executeTool("set_reminder", """{"message":"喝水","time_expr":"20分钟后"}"""))
            assertEquals("ok", setRem.getString("status"))
            assertEquals(1200L, setRem.getLong("seconds_until"))
            assertEquals(1, JSONObject(toolbox.executeTool("list_reminders", "{}")).getInt("count"))

            // Open-Meteo weather + next-2h rain probability + 30-min cache hit
            val w1 = JSONObject(toolbox.executeTool("get_weather", """{"city":"上海"}"""))
            assertEquals("ok", w1.getString("status"))
            assertFalse(w1.getBoolean("cached"))
            assertEquals(80, w1.getInt("max_rain_prob_next_2h"))
            assertEquals("小雨", w1.getString("condition"))
            assertEquals(1, weatherFetches.get())

            val w2 = JSONObject(toolbox.executeTool("get_weather", """{"city":"上海"}"""))
            assertTrue(w2.getBoolean("cached"))
            assertEquals(1, weatherFetches.get()) // Served from 30-min cache!

            // Web search (free DuckDuckGo Instant -> Wikipedia fallback -> Tavily when key set)
            val sDdg = JSONObject(toolbox.executeTool("web_search", """{"query":"小米AI眼镜"}"""))
            assertEquals("ok", sDdg.getString("status"))
            assertEquals("duckduckgo_instant", sDdg.getString("provider"))
            assertEquals(1, sDdg.getInt("count"))

            val sWiki = JSONObject(toolbox.executeTool("web_search", """{"query":"wiki_only"}"""))
            assertEquals("ok", sWiki.getString("status"))
            assertEquals("wikipedia", sWiki.getString("provider"))
            assertEquals("蓝鲸", sWiki.getJSONArray("results").getJSONObject(0).getString("title"))

            currentSettings = currentSettings.copy(webSearchTavilyKey = "tvly-secret-123")
            val sTavily = JSONObject(toolbox.executeTool("web_search", """{"query":"GlassSoul"}"""))
            assertEquals("ok", sTavily.getString("status"))
            assertEquals("tavily", sTavily.getString("provider"))
            assertTrue(sTavily.getJSONArray("results").getJSONObject(0).getString("title").contains("GlassSoul"))

            // Morning briefing includes cached weather, today's reminder, and yesterday's dream fragment
            val briefing = JSONObject(toolbox.executeTool("get_morning_briefing", "{}"))
            assertEquals("ok", briefing.getString("status"))
            assertTrue(briefing.getString("dream_fragment").contains("白饭"))
            assertEquals(1, briefing.getJSONObject("reminders").getInt("today_count"))

            // Rice bowl stats
            val rice = JSONObject(toolbox.executeTool("get_rice_bowl_stats", """{"include_balance":false}"""))
            assertEquals("ok", rice.getString("status"))
            assertEquals(1.5, rice.getDouble("today_rice_bowls"), 0.01)
            assertEquals(15_000, rice.getInt("today_tokens"))

            // Remote PC tool bridge delegation + offline fallback
            val remoteOk = JSONObject(toolbox.executeTool("list_workspace_files", "{}", sessionId = "sess_1"))
            assertEquals("ok", remoteOk.getString("status"))
            assertEquals(listOf("list_workspace_files:sess_1"), remoteCalls)

            remoteOnline = false
            val remoteOff = JSONObject(toolbox.executeTool("list_workspace_files", "{}", sessionId = "sess_1"))
            assertEquals("error", remoteOff.getString("status"))
            assertTrue(remoteOff.getString("error").contains("未连接"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun proactiveGuardEnforcesAllFiveAntiEmbarrassmentGates() {
        val guard = ProactiveGuard(timeZone = shanghaiTz)
        val settings = SoulSettings(
            proactiveEnabled = true,
            requireWearForProactive = true,
            dndStartHour = 23,
            dndEndHour = 7,
            dailyProactiveCap = 4,
        )
        val daytime = localMs(2026, 12, 11, 14, 0)
        val midnight = localMs(2026, 12, 11, 1, 30)
        val baseEnv = readyEnv()

        // Pass case
        val ok = guard.evaluate(ProactiveKind.IDLE_CHITCHAT, baseEnv, settings, todayProactiveCount = 1, nowMs = daytime)
        assertTrue(ok.allowed)
        assertEquals("", ok.blockReason)

        // Gate 1: disconnected or AI busy (IDLE_CHITCHAT must NEVER fall back to phone notifications)
        val g1a = guard.evaluate(ProactiveKind.REMINDER, baseEnv.copy(glassesConnected = false), settings, 0, daytime)
        assertFalse(g1a.allowed)
        assertEquals(ProactiveGuard.REASON_GLASSES_DISCONNECTED, g1a.blockReason)
        assertTrue(g1a.fallbackToNotification)

        val g1Idle = guard.evaluate(ProactiveKind.IDLE_CHITCHAT, baseEnv.copy(glassesConnected = false), settings, 0, daytime)
        assertFalse(g1Idle.allowed)
        assertFalse("Blocked IDLE_CHITCHAT must not trigger phone notifications", g1Idle.fallbackToNotification)

        val g3Idle = guard.evaluate(ProactiveKind.IDLE_CHITCHAT, baseEnv.copy(wearMode = 0L), settings, 0, daytime)
        assertFalse(g3Idle.allowed)
        assertFalse("Unworn IDLE_CHITCHAT must not trigger phone notifications", g3Idle.fallbackToNotification)

        val g1b = guard.evaluate(ProactiveKind.IDLE_CHITCHAT, baseEnv.copy(aiIdle = false), settings, 0, daytime)
        assertFalse(g1b.allowed)
        assertEquals(ProactiveGuard.REASON_AI_BUSY, g1b.blockReason)

        // Gate 2: camera busy or recorder busy
        val g2a = guard.evaluate(ProactiveKind.REMINDER, baseEnv.copy(cameraIdle = false), settings, 0, daytime)
        assertFalse(g2a.allowed)
        assertEquals(ProactiveGuard.REASON_CAMERA_BUSY, g2a.blockReason)

        val g2b = guard.evaluate(ProactiveKind.REMINDER, baseEnv.copy(recorderIdle = false), settings, 0, daytime)
        assertFalse(g2b.allowed)
        assertEquals(ProactiveGuard.REASON_RECORDER_BUSY, g2b.blockReason)

        val g3 = guard.evaluate(ProactiveKind.MORNING_GREETING, baseEnv.copy(wearMode = 0L), settings, 0, daytime)
        assertFalse(g3.allowed)
        assertEquals(ProactiveGuard.REASON_NOT_WORN, g3.blockReason)
        assertTrue(g3.fallbackToNotification)

        val g3UnknownGreeting = guard.evaluate(ProactiveKind.MORNING_GREETING, baseEnv.copy(wearMode = null), settings, 0, daytime)

        assertTrue(g3UnknownGreeting.allowed)
        val g3UnknownIdle = guard.evaluate(ProactiveKind.IDLE_CHITCHAT, baseEnv.copy(wearMode = null), settings, 0, daytime)

        assertTrue(g3UnknownIdle.allowed)
        // When requireWearForProactive=false, null wearMode is explicitly permitted
        assertTrue(
            guard.evaluate(
                ProactiveKind.MORNING_GREETING,
                baseEnv.copy(wearMode = null),
                settings.copy(requireWearForProactive = false),
                0,
                daytime,
            ).allowed,
        )

        // Gate 4: phone call or missing Bluetooth A2DP/BLE audio (NEVER phone speaker!)
        val g4a = guard.evaluate(ProactiveKind.REMINDER, baseEnv.copy(inPhoneCall = true), settings, 0, daytime)
        assertFalse(g4a.allowed)
        assertEquals(ProactiveGuard.REASON_IN_PHONE_CALL, g4a.blockReason)
        assertTrue(g4a.fallbackToNotification)

        val g4b = guard.evaluate(ProactiveKind.REMINDER, baseEnv.copy(hasBluetoothAudioOutput = false), settings, 0, daytime)
        assertFalse(g4b.allowed)
        assertEquals(ProactiveGuard.REASON_NO_BLUETOOTH_AUDIO, g4b.blockReason)
        assertTrue(g4b.fallbackToNotification)

        // Gate 5: DND midnight wrap-around & daily cap (reminders/PC jobs exempt from cap)
        val g5a = guard.evaluate(ProactiveKind.IDLE_CHITCHAT, baseEnv, settings, 0, midnight)
        assertFalse(g5a.allowed)
        assertEquals(ProactiveGuard.REASON_DND_WINDOW, g5a.blockReason)
        assertTrue(guard.evaluate(ProactiveKind.REMINDER, baseEnv, settings, 0, midnight, allowReminderBypassDnd = true).allowed)

        val g5b = guard.evaluate(ProactiveKind.IDLE_CHITCHAT, baseEnv, settings, todayProactiveCount = 4, nowMs = daytime)
        assertFalse(g5b.allowed)
        assertEquals(ProactiveGuard.REASON_DAILY_CAP_REACHED, g5b.blockReason)
        assertTrue(guard.evaluate(ProactiveKind.REMINDER, baseEnv, settings, todayProactiveCount = 4, nowMs = daytime).allowed)
        assertTrue(guard.evaluate(ProactiveKind.PC_JOB_DONE, baseEnv, settings, todayProactiveCount = 4, nowMs = daytime).allowed)
    }

    @Test
    fun proactiveManagerValueBackoffHardwareRainAndRepeatingReminderRollover() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/geo") -> MockResponse().setResponseCode(200).setBody(
                        """{"results":[{"name":"杭州","latitude":30.27,"longitude":120.15}]}""",
                    )
                    path.startsWith("/forecast") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "current": {"time":"2026-12-11T10:00","temperature_2m":16.0,"apparent_temperature":15.0,"weather_code":63},
                          "hourly": {"time":["2026-12-11T10:00","2026-12-11T11:00"],"precipitation_probability":[70,85]},
                          "daily": {"temperature_2m_max":[19.0],"temperature_2m_min":[11.0],"precipitation_probability_max":[85],"weather_code":[63]}
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            var now = localMs(2026, 12, 11, 9, 0)
            val repo = SoulMemoryRepository(InMemorySoulDataStore())
            val consolidator = NightlyConsolidator(repo, timeZone = shanghaiTz)
            val affect = AffectEngine(InMemoryAffectStateStore(), timeZone = shanghaiTz)
            val usage = UsageLedger(InMemoryUsageStore(), clockMs = { now }, timeZone = shanghaiTz)
            val settings = SoulSettings(
                proactiveEnabled = true,
                idleChitChatEnabled = true,
                dailyProactiveCap = 10,
                lowBatteryAlertThreshold = 15,
                wearGreetingEnabled = true,
                rainAlertEnabled = true,
                weatherDefaultCity = "杭州",
                pcPluginEnabled = true,
                pcPluginUrl = "http://127.0.0.1:8765",
                pcPluginToken = "tok",
            )
            val client = OkHttpClient()
            val toolbox = PhoneToolbox(
                repository = repo,
                consolidator = consolidator,
                usageLedger = usage,
                balanceChecker = BalanceChecker(client),
                httpClient = client,
                settingsProvider = { settings },
                clockMs = { now },
                timeZone = shanghaiTz,
                openMeteoGeoUrl = server.url("/geo").toString(),
                openMeteoForecastUrl = server.url("/forecast").toString(),
            )

            val spokenEvents = mutableListOf<Pair<ProactiveKind, String>>()
            val fallbackNotifs = mutableListOf<Pair<String, String>>()
            val pendingPcJobs = mutableListOf<PcJobNotice>()

            val manager = ProactiveManager(
                repository = repo,
                consolidator = consolidator,
                affectEngine = affect,
                phoneToolbox = toolbox,
                settingsProvider = { settings },
                guard = ProactiveGuard(timeZone = shanghaiTz),
                onSpeakProactive = { kind, text, _ -> spokenEvents.add(kind to text) },
                onFallbackNotification = { title, body -> fallbackNotifs.add(title to body) },
                pcJobEventsPoller = {
                    val drained = pendingPcJobs.toList()
                    pendingPcJobs.clear()
                    drained
                },
                clockMs = { now },
                timeZone = shanghaiTz,
            )

            // 0. Seed yesterday's diary dream fragment and trigger scheduled 08:30 MORNING_GREETING
            repo.upsertDiaryEntry(
                DiaryEntryRecord(
                    id = "diary_prev_night",
                    dateStr = "2026-12-10",
                    personaId = "dafeiyu",
                    title = "前夜日记",
                    body = "前夜写完了测试。",
                    dreamFragment = "昨晚梦见云端下了一场蓝莓味的小雨。",
                    createdAtMs = localMs(2026, 12, 10, 23, 5),
                    updatedAtMs = localMs(2026, 12, 10, 23, 5),
                ),
            )
            val morningOutcomes = manager.evaluateTick(localMs(2026, 12, 11, 8, 35), readyEnv(), batteryPercent = 80)
            val morningHit = morningOutcomes.firstOrNull { it.kind == ProactiveKind.MORNING_GREETING }
            assertNotNull(morningHit)
            assertTrue(morningHit!!.spoken)
            assertTrue(morningHit.text.contains("蓝莓味的小雨"))
            // Rain alert also checks on this morning tick and fires once for 2026-12-11
            assertTrue(morningOutcomes.any { it.kind == ProactiveKind.RAIN_ALERT && it.spoken && it.text.contains("带伞") })

            // 1. Repeating daily reminder rollover + PC job completion at 09:00
            val rem = repo.upsertReminder(
                ReminderRecord(
                    id = "rem_daily_1",
                    message = "吃维生素",
                    triggerAtMs = localMs(2026, 12, 11, 9, 0),
                    repeatRule = ChineseTimeParser.REPEAT_DAILY,
                    fired = false,
                    createdAtMs = now - 60_000L,
                    updatedAtMs = now - 60_000L,
                ),
            )
            pendingPcJobs.add(PcJobNotice("job_1", "整理桌面", "completed", "已归类 12 个文件"))

            val nineAmOutcomes = manager.evaluateTick(now, readyEnv(), batteryPercent = 60)
            assertTrue(nineAmOutcomes.any { it.kind == ProactiveKind.REMINDER && it.spoken })
            assertTrue(nineAmOutcomes.any { it.kind == ProactiveKind.PC_JOB_DONE && it.spoken })
            // Rain alert must NOT fire a second time on the same day
            assertFalse(nineAmOutcomes.any { it.kind == ProactiveKind.RAIN_ALERT })

            // Verify repeating reminder rolled forward to next day 2026-12-12 09:00 and remains active!
            val updatedRem = repo.listReminders(includeFired = false).firstOrNull { it.id == rem.id }
            assertNotNull(updatedRem)
            assertEquals(localMs(2026, 12, 12, 9, 0), updatedRem!!.triggerAtMs)
            assertFalse(updatedRem.fired)

            // 2. Low-battery single-fire hysteresis (15% fires once, 12% does NOT re-fire, 28% resets, 14% fires again!)
            val low1 = manager.evaluateTick(now + 60_000L, readyEnv(), batteryPercent = 15)
            assertEquals(1, low1.count { it.kind == ProactiveKind.LOW_BATTERY && it.spoken })

            val low2 = manager.evaluateTick(now + 120_000L, readyEnv(), batteryPercent = 12)
            assertEquals(0, low2.count { it.kind == ProactiveKind.LOW_BATTERY })

            // Recharge >= threshold + 10 (25%) resets cycle
            manager.evaluateTick(now + 180_000L, readyEnv(), batteryPercent = 28)
            assertFalse(manager.stateSnapshot().lowBatteryAlertFiredInCycle)

            val low3 = manager.evaluateTick(now + 240_000L, readyEnv(), batteryPercent = 14)
            assertEquals(1, low3.count { it.kind == ProactiveKind.LOW_BATTERY && it.spoken })

            // 3. Wear reconnect greeting after >= 3h gap
            manager.onUserInitiatedOrReplied(localMs(2026, 12, 11, 10, 0))
            // Take glasses off
            manager.evaluateTick(localMs(2026, 12, 11, 10, 5), readyEnv().copy(wearMode = 0L), batteryPercent = 50)
            // Put glasses back on after 3h 30m -> triggers WEAR_GREETING
            val wearBack = manager.evaluateTick(localMs(2026, 12, 11, 13, 30), readyEnv(), batteryPercent = 50)
            assertTrue(wearBack.any { it.kind == ProactiveKind.WEAR_GREETING && it.spoken })

            // 4. Value score + 2-ignore exponential backoff + reply reset
            val scoreHigh = manager.computeValueScore(urgency = 0.8, relevance = 0.8, intrusion = 0.1)
            val scoreLow = manager.computeValueScore(urgency = 0.2, relevance = 0.2, intrusion = 0.9)
            assertTrue(scoreHigh > ProactiveManager.IDLE_CHITCHAT_VALUE_THRESHOLD)
            assertTrue(scoreLow < ProactiveManager.IDLE_CHITCHAT_VALUE_THRESHOLD)

            assertEquals(ProactiveManager.BASE_IDLE_COOLDOWN_MS, manager.idleChitChatCooldownMs(0))
            assertEquals(ProactiveManager.BASE_IDLE_COOLDOWN_MS * 2L, manager.idleChitChatCooldownMs(1))
            assertNull(manager.idleChitChatCooldownMs(2))

            // Simulate user interaction at 14:00, then 2h30m idle -> idle chit-chat fires at 16:30
            manager.onUserInitiatedOrReplied(localMs(2026, 12, 11, 14, 0))
            val idle1 = manager.evaluateTick(localMs(2026, 12, 11, 16, 30), readyEnv(), batteryPercent = 50)
            assertTrue("Expected first idle chit-chat to fire", idle1.any { it.kind == ProactiveKind.IDLE_CHITCHAT && it.spoken })

            // User ignores twice -> idle chit-chat is PAUSED even after 5 hours!
            manager.onProactiveIgnored(localMs(2026, 12, 11, 16, 35))
            manager.onProactiveIgnored(localMs(2026, 12, 11, 16, 40))
            assertEquals(2, manager.stateSnapshot().consecutiveIgnored)

            val idlePaused = manager.evaluateTick(localMs(2026, 12, 11, 21, 50), readyEnv(), batteryPercent = 50)
            assertFalse("Idle chit-chat must be paused after 2 ignores", idlePaused.any { it.kind == ProactiveKind.IDLE_CHITCHAT })

            // 5. Scheduled evening greeting (22:35) and nightly diary generation (23:05)
            val eveningOutcomes = manager.evaluateTick(localMs(2026, 12, 11, 22, 35), readyEnv(), batteryPercent = 50)
            assertTrue(eveningOutcomes.any { it.kind == ProactiveKind.EVENING_GREETING && it.spoken })

            manager.evaluateTick(localMs(2026, 12, 11, 23, 5), readyEnv(), batteryPercent = 50)
            val tonightDiary = repo.getDiaryEntryByDate("2026-12-11")
            assertNotNull("Expected NightlyConsolidator to generate 2026-12-11 diary at 23:05", tonightDiary)

            // Next morning (2026-12-12 09:05): rolled-over reminder & rain alert fire; then user speaks at 10:00 -> backoff resets to 0!
            manager.evaluateTick(localMs(2026, 12, 12, 9, 5), readyEnv(), batteryPercent = 80)
            manager.onUserInitiatedOrReplied(localMs(2026, 12, 12, 10, 0))
            assertEquals(0, manager.stateSnapshot().consecutiveIgnored)
            val idleResumed = manager.evaluateTick(localMs(2026, 12, 12, 13, 0), readyEnv(), batteryPercent = 75)
            assertTrue("Idle chit-chat should resume after user reply", idleResumed.any { it.kind == ProactiveKind.IDLE_CHITCHAT && it.spoken })

            // 6. Blocked IDLE_CHITCHAT across consecutive ticks (disconnected / unworn / in-call / no-BT / DND)
            //    must NOT spam notifications or proactive_log
            val quietRepo = SoulMemoryRepository(InMemorySoulDataStore())
            val quietNotifs = mutableListOf<Pair<String, String>>()
            val quietSettings = settings.copy(rainAlertEnabled = false, nightlyDiaryEnabled = false, wearGreetingEnabled = false)
            val quietManager = ProactiveManager(
                repository = quietRepo,
                consolidator = NightlyConsolidator(quietRepo, timeZone = shanghaiTz),
                affectEngine = AffectEngine(InMemoryAffectStateStore(), timeZone = shanghaiTz),
                phoneToolbox = toolbox,
                settingsProvider = { quietSettings },
                guard = ProactiveGuard(timeZone = shanghaiTz),
                onSpeakProactive = { kind, text, _ -> spokenEvents.add(kind to text) },
                onFallbackNotification = { title, body -> quietNotifs.add(title to body) },
                clockMs = { now },
                timeZone = shanghaiTz,
            )
            quietManager.onUserInitiatedOrReplied(localMs(2026, 12, 13, 10, 0))
            val blockedEnvs = listOf(
                localMs(2026, 12, 13, 13, 0) to readyEnv().copy(glassesConnected = false, hasBluetoothAudioOutput = false),
                localMs(2026, 12, 13, 13, 1) to readyEnv().copy(wearMode = 0L),
                localMs(2026, 12, 13, 13, 2) to readyEnv().copy(inPhoneCall = true),
                localMs(2026, 12, 13, 13, 3) to readyEnv().copy(hasBluetoothAudioOutput = false),
                localMs(2026, 12, 13, 23, 30) to readyEnv(), // DND window
            )
            for ((tickMs, tickEnv) in blockedEnvs) {
                val res = quietManager.evaluateTick(tickMs, tickEnv, batteryPercent = 80)
                assertTrue("Expected no proactive outcomes on blocked idle tick", res.isEmpty())
            }
            assertEquals("Blocked IDLE_CHITCHAT must emit 0 fallback notifications", 0, quietNotifs.size)
            assertEquals("Blocked IDLE_CHITCHAT must not grow proactive_log", 0, quietRepo.listProactiveLogsByDate("2026-12-13").size)

            // Once glasses become worn & ready outside DND, idle chit-chat fires cleanly!
            val recoveredIdle = quietManager.evaluateTick(localMs(2026, 12, 13, 14, 0), readyEnv(), batteryPercent = 80)
            assertTrue(recoveredIdle.any { it.kind == ProactiveKind.IDLE_CHITCHAT && it.spoken })
            assertEquals(1, quietRepo.listProactiveLogsByDate("2026-12-13").size)

            // 7. Manual greeting preview respects anti-embarrassment speaker block when glasses disconnected
            val previewBlocked = manager.triggerManualGreetingPreview(
                nowMs = localMs(2026, 12, 12, 13, 5),
                env = readyEnv().copy(glassesConnected = false, hasBluetoothAudioOutput = false),
            )
            assertFalse(previewBlocked.spoken)
            assertTrue(fallbackNotifs.isNotEmpty())

            // 8. Snooze for today & one-tap resumeProactive()
            val snoozeDay = localMs(2026, 12, 14, 10, 0)
            manager.snoozeForToday(snoozeDay)
            assertTrue(manager.isSnoozedToday(snoozeDay))
            assertEquals(ProactiveUiStatus.DND, manager.currentUiStatus(readyEnv(), snoozeDay).status)
            val snoozedEvening = manager.evaluateTick(localMs(2026, 12, 14, 22, 35), readyEnv(), batteryPercent = 80)
            assertFalse("Snoozed day must mute EVENING_GREETING", snoozedEvening.any { it.kind == ProactiveKind.EVENING_GREETING })

            manager.onProactiveIgnored(snoozeDay + 1_000)
            manager.onProactiveIgnored(snoozeDay + 2_000)
            assertEquals(2, manager.stateSnapshot().consecutiveIgnored)
            manager.resumeProactive(snoozeDay + 3_000)
            assertFalse(manager.isSnoozedToday(snoozeDay + 3_000))
            assertEquals(0, manager.stateSnapshot().consecutiveIgnored)
            assertEquals(ProactiveUiStatus.ACTIVE, manager.currentUiStatus(readyEnv(), snoozeDay + 3_000).status)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun proactiveUiStatusResolutionAndBluetoothRouteMatchingCoverAllStates() {
        val guard = ProactiveGuard(timeZone = shanghaiTz)
        val settings = SoulSettings(
            proactiveEnabled = true,
            requireWearForProactive = true,
            dndStartHour = 23,
            dndEndHour = 7,
        )
        val daytime = localMs(2026, 12, 11, 14, 0)
        val night = localMs(2026, 12, 11, 2, 0)
        val ready = readyEnv()

        assertEquals(ProactiveUiStatus.ACTIVE, guard.resolveUiStatus(settings, ready, 0, false, daytime).status)
        assertEquals(ProactiveUiStatus.DISABLED, guard.resolveUiStatus(settings.copy(proactiveEnabled = false), ready, 0, false, daytime).status)
        assertEquals(ProactiveUiStatus.DND, guard.resolveUiStatus(settings, ready, 0, snoozedToday = true, nowMs = daytime).status)
        assertEquals(ProactiveUiStatus.DND, guard.resolveUiStatus(settings, ready, 0, false, night).status)
        assertEquals(ProactiveUiStatus.PAUSED_BACKOFF, guard.resolveUiStatus(settings, ready, 2, false, daytime).status)
        assertEquals(ProactiveUiStatus.WAITING_GLASSES, guard.resolveUiStatus(settings, ready.copy(glassesConnected = false), 0, false, daytime).status)
        assertEquals(guard.resolveUiStatus(settings, ready, 0, false, daytime).status, guard.resolveUiStatus(settings, ready.copy(wearMode = null), 0, false, daytime).status)
        assertEquals(ProactiveUiStatus.WAITING_GLASSES, guard.resolveUiStatus(settings, ready.copy(wearMode = 0L), 0, false, daytime).status)
        assertEquals(ProactiveUiStatus.WAITING_GLASSES, guard.resolveUiStatus(settings, ready.copy(hasBluetoothAudioOutput = false), 0, false, daytime).status)

    }

    @Test
    fun proactivePlaybackRequiresAnIdentifiableGlassesOutput() {
        val glassesDev = BluetoothAudioDeviceDescriptor("Xiaomi AI Glasses", "AA:BB:CC:DD:EE:FF")
        val otherSpeaker = BluetoothAudioDeviceDescriptor("LivingRoom Speaker", "11:22:33:44:55:66")
        val maskedDev = BluetoothAudioDeviceDescriptor("BT Audio", "02:00:00:00:00:00")

        val hidden = maskedDev.copy(productName = glassesDev.productName)
        fun select(vararg devices: BluetoothAudioDeviceDescriptor) =
            selectGlassesBluetoothRoute(devices.toList(), glassesDev.address.lowercase(), glassesDev.productName)

        assertEquals(null, select())
        assertEquals(glassesDev, select(glassesDev))
        assertEquals(glassesDev, select(otherSpeaker, hidden, glassesDev))
        assertEquals(null, select(otherSpeaker))
        assertEquals(null, select(otherSpeaker.copy(productName = glassesDev.productName)))
        assertEquals(null, select(maskedDev))
        assertEquals(null, selectGlassesBluetoothRoute(listOf(maskedDev), glassesDev.address))
        assertEquals(hidden, select(otherSpeaker, hidden))
        assertEquals(null, select(hidden, hidden.copy(address = "")))
    }
}
