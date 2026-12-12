package wtf.mahdi.glassesconnect.soul

import wtf.mahdi.glassesconnect.soul.companion.PrivateBook
import wtf.mahdi.glassesconnect.soul.companion.Sight
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.ai.AiHistory
import wtf.mahdi.glassesconnect.ai.AiTurn
import wtf.mahdi.glassesconnect.soul.asr.OpenAiCompatAsrProvider
import wtf.mahdi.glassesconnect.soul.asr.encodePcm16MonoWav
import wtf.mahdi.glassesconnect.soul.emotion.AffectEngine
import wtf.mahdi.glassesconnect.soul.emotion.InMemoryAffectStateStore
import wtf.mahdi.glassesconnect.soul.llm.OpenAiCompatClient
import wtf.mahdi.glassesconnect.soul.memory.InMemorySoulDataStore
import wtf.mahdi.glassesconnect.soul.memory.MemoryExtractor
import wtf.mahdi.glassesconnect.soul.memory.NightlyConsolidator
import wtf.mahdi.glassesconnect.soul.memory.PromptContextBuilder
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.VisionIntent
import wtf.mahdi.glassesconnect.soul.pc.PcPluginClient
import wtf.mahdi.glassesconnect.soul.pc.PendingPcConfirmationStore
import wtf.mahdi.glassesconnect.soul.tools.PhoneToolbox
import wtf.mahdi.glassesconnect.soul.tools.RemoteToolBridge
import wtf.mahdi.glassesconnect.soul.tts.MimoTtsProvider
import wtf.mahdi.glassesconnect.soul.tts.OrderedTtsChunk
import wtf.mahdi.glassesconnect.soul.tts.StreamingPcmTtsProvider
import wtf.mahdi.glassesconnect.soul.tts.TtsAudio
import wtf.mahdi.glassesconnect.soul.tts.TtsProvider
import wtf.mahdi.glassesconnect.soul.tts.TtsStreamSummary
import wtf.mahdi.glassesconnect.soul.usage.BalanceChecker
import wtf.mahdi.glassesconnect.soul.usage.InMemoryUsageStore
import wtf.mahdi.glassesconnect.soul.usage.UsageLedger
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class StandaloneBrainTest {

    @get:org.junit.Rule val privateRoot = org.junit.rules.TemporaryFolder()

    @Test fun glassesAndPhoneShareSightWithoutGeneralMemoryExtraction() {
        val server = MockWebServer()
        server.start()
        try {
            val s = SoulSettings(asrBaseUrl=server.url("/v1").toString(),asrApiKey="test")
            val harness = TestHarness(server,{s})
            val book=PrivateBook(privateRoot.newFolder())
            val desk=Sight(book,{"取件码：0007"},{_,_->error("unexpected network")},{_,_,_->},{})
            val brain=harness.brain
            brain.sight=desk
            server.enqueue(MockResponse().setBody("""{"text":"帮我记住取件码"}"""))
            val need=brain.processGlassesVoiceTurn(sampleWav()) as BrainTurnResult.NeedPhoto
            val picture=byteArrayOf(42)
            val answer=brain.processGlassesPhotoTurn(need,picture) as BrainTurnResult.Done
            assertTrue(answer.answer.contains("0007"))
            assertTrue(brain.processPhoneTextTurn("确认").answer.contains("已记下"))
            assertTrue(brain.processPhoneTextTurn("我的取件码是多少").answer.contains("0007"))
            assertEquals(1,desk.entries().size)
            assertTrue(brain.getSessionHistory().isEmpty())
            assertTrue(harness.repo.listVisualMemories().isEmpty())
            assertEquals(1,server.requestCount)
            brain.resetSession()
            assertNull(desk.recent())
        } finally {server.shutdown()}
    }

    private fun sse(vararg chunks: String): String = buildString {
        for (c in chunks) append("data: ").append(c).append("\n\n")
        append("data: [DONE]\n\n")
    }

    private fun sampleWav(): ByteArray = encodePcm16MonoWav(ShortArray(8_000) { 4_000 }, 16_000)

    private class TestHarness(
        val server: MockWebServer,
        val settingsRef: () -> SoulSettings,
        remoteBridge: RemoteToolBridge? = null,
        customTtsFactory: ((SoulSettings, wtf.mahdi.glassesconnect.soul.tts.PersonaTtsOverride?) -> TtsProvider)? = null,
        onMemoryMutated: (() -> Unit)? = null,
    ) {
        val http = OkHttpClient()
        val store = InMemorySoulDataStore()
        val repo = SoulMemoryRepository(store)
        val affect = AffectEngine(InMemoryAffectStateStore())
        val usage = UsageLedger(InMemoryUsageStore(), tokensPerRiceBowlProvider = { 10_000 })
        val balance = BalanceChecker(http)
        val consolidator = NightlyConsolidator(repo)
        val extractor = MemoryExtractor(repo)
        val promptBuilder = PromptContextBuilder(repo)
        val pcClient = PcPluginClient(http)
        val pending = PendingPcConfirmationStore()
        val toolbox = PhoneToolbox(
            repository = repo,
            consolidator = consolidator,
            usageLedger = usage,
            balanceChecker = balance,
            httpClient = http,
            settingsProvider = settingsRef,
            remoteBridge = remoteBridge,
        )
        val ttsCalls = AtomicInteger(0)
        val ttsTexts = CopyOnWriteArrayList<Pair<String, String>>()
        val fakeTts = object : TtsProvider {
            override val name = "fake_breezeblue"
            override fun synthesize(text: String, toneHint: String): TtsAudio {
                ttsCalls.incrementAndGet()
                ttsTexts.add(text to toneHint)
                return TtsAudio(text.toByteArray(), "audio/mpeg", 5L, name)
            }
        }
        val brain = StandaloneBrain(
            asrProvider = OpenAiCompatAsrProvider(http, settingsRef),
            openAiClient = OpenAiCompatClient(http),
            httpClient = http,
            repository = repo,
            memoryExtractor = extractor,
            consolidator = consolidator,
            promptBuilder = promptBuilder,
            affectEngine = affect,
            usageLedger = usage,
            balanceChecker = balance,
            phoneToolbox = toolbox,
            pcPluginClient = pcClient,
            pendingConfirmations = pending,
            settingsProvider = settingsRef,
            ttsProviderFactory = customTtsFactory ?: { _, _ -> fakeTts },
            extractionScope = null, // synchronous in JVM tests for deterministic assertions
            onMemoryMutated = onMemoryMutated,
        )
    }

    @Test
    fun glassesVoiceTurnRunsAsrLlmStreamOrderedTtsUsageAndMemoryExtraction() {
        val server = MockWebServer()
        // 1. ASR
        server.enqueue(MockResponse().setBody("""{"text":"我每天早上都喜欢喝冰美式，今天帮我打打气吧"}"""))
        // 2. LLM SSE stream (2 sentences + usage)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"content":"冰美式配早起太提神了！"}}]}""",
                        """{"choices":[{"delta":{"content":"今天也加油干完手头的事吧。"},"finish_reason":"stop"}]}""",
                        """{"choices":[],"usage":{"prompt_tokens":180,"completion_tokens":40}}""",
                    ),
                ),
        )
        // 3. Post-turn JSON memory extraction
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    JSONObject()
                        .put(
                            "choices",
                            JSONArray().put(
                                JSONObject().put(
                                    "message",
                                    JSONObject().put(
                                        "content",
                                        """{"memories":[{"content":"用户每天早上喜欢喝冰美式","kind":"preference","importance":0.85}],"profile_facts":["每天早上喜欢喝冰美式"]}""",
                                    ),
                                ),
                            ),
                        )
                        .put("usage", JSONObject().put("prompt_tokens", 60).put("completion_tokens", 30))
                        .toString(),
                ),
        )
        server.start()
        try {
            val base = server.url("/v1").toString().trimEnd('/')
            val settings = SoulSettings(
                asrBaseUrl = base,
                asrApiKey = "asr-key",
                llmBaseUrl = base,
                llmApiKey = "llm-key",
                memoryEnabled = true,
                memoryAutoExtract = true,
                emotionEnabled = true,
                emotionDrivesTts = true,
            )
            val h = TestHarness(server, { settings })

            var recognized = ""
            val deltas = StringBuilder()
            val audioChunks = mutableListOf<OrderedTtsChunk>()

            val res = h.brain.processGlassesVoiceTurn(
                wavBytes = sampleWav(),
                sessionId = "s1",
                onTranscript = { recognized = it },
                onTextDelta = { deltas.append(it) },
                onAudioChunk = { audioChunks.add(it) },
            )

            assertTrue(res is BrainTurnResult.Done)
            val done = res as BrainTurnResult.Done
            assertEquals("我每天早上都喜欢喝冰美式，今天帮我打打气吧", recognized)
            assertEquals(AiTurn.SOURCE_GLASSES, done.source)
            assertEquals("dafeiyu", done.personaId)
            assertEquals("冰美式配早起太提神了！今天也加油干完手头的事吧。", done.answer)
            assertEquals(done.answer, deltas.toString())

            // Ordered TTS received both sentences with affect tone hint
            assertEquals(2, audioChunks.size)
            assertEquals(listOf(0, 1), audioChunks.map { it.seq })
            assertTrue(h.ttsTexts.all { it.second.isNotBlank() })

            // Usage ledger tracked ASR, LLM, TTS, and extraction tokens
            val summary = h.usage.getDailySummary()
            assertEquals(310, summary.totalTokens)
            assertEquals(1, summary.turnsCount)
            assertTrue(summary.asrSeconds > 0.4)
            assertTrue(summary.ttsChars > 10)

            // Extracted memory is immediately recallable
            val recalled = h.repo.recallMemories("冰美式", topK = 5)
            assertTrue("Expected extracted memory in FTS recall", recalled.any { "冰美式" in it.memory.content })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun phoneTextTurnSharesContextWithGlassesStaysSilentByDefaultAndSpeaksWhenEnabled() {
        val server = MockWebServer()
        // Turn 1: glasses ASR + LLM
        server.enqueue(MockResponse().setBody("""{"text":"我下午三点要参加架构评审会"}"""))
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"content":"收到，下午三点架构评审会，需要我帮你定提醒吗？"},"finish_reason":"stop"}]}""",
                    ),
                ),
        )
        // Turn 2: phone text (speakAloud = false)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"content":"你刚才说下午三点有"}}]}""",
                        """{"choices":[{"delta":{"content":"架构评审会。"},"finish_reason":"stop"}]}""",
                    ),
                ),
        )
        // Turn 3: phone text (speakAloud = true)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"content":"好的，念给你听啦！"},"finish_reason":"stop"}]}""",
                    ),
                ),
        )
        server.start()
        try {
            val base = server.url("/v1").toString().trimEnd('/')
            val settings = SoulSettings(
                asrBaseUrl = base,
                asrApiKey = "asr-k",
                llmBaseUrl = base,
                llmApiKey = "llm-k",
                memoryAutoExtract = false,
            )
            val h = TestHarness(server, { settings })

            // 1. Glasses voice turn
            h.brain.processGlassesVoiceTurn(sampleWav(), sessionId = "shared", onAudioChunk = {})
            val ttsAfterGlasses = h.ttsCalls.get()
            assertTrue(ttsAfterGlasses >= 1)

            // 2. Phone text turn (default silent!)
            val streamedText = StringBuilder()
            val silentAudio = mutableListOf<OrderedTtsChunk>()
            val textDone = h.brain.processPhoneTextTurn(
                text = "我刚才说下午三点有什么会？",
                sessionId = "shared",
                speakAloud = false,
                onTextDelta = { streamedText.append(it) },
                onAudioChunk = { silentAudio.add(it) },
            )
            assertEquals(AiTurn.SOURCE_TEXT, textDone.source)
            assertEquals("你刚才说下午三点有架构评审会。", textDone.answer)
            assertEquals(textDone.answer, streamedText.toString())
            assertTrue("Silent phone text turn MUST NOT emit audio", silentAudio.isEmpty())
            assertEquals("TTS provider must NOT be called when speakAloud=false", ttsAfterGlasses, h.ttsCalls.get())

            // Verify Turn 2 LLM request carried Turn 1 glasses exchange in `messages`
            server.takeRequest() // ASR
            server.takeRequest() // Turn 1 LLM
            val turn2Req = JSONObject(server.takeRequest().body.readUtf8())
            val msgsStr = turn2Req.getJSONArray("messages").toString()
            assertTrue("Phone text turn must see prior glasses context", msgsStr.contains("架构评审会"))

            // 3. Phone text turn with speakAloud = true
            val aloudAudio = mutableListOf<OrderedTtsChunk>()
            val aloudDone = h.brain.processPhoneTextTurn(
                text = "帮我念出来",
                sessionId = "shared",
                speakAloud = true,
                onAudioChunk = { aloudAudio.add(it) },
            )
            assertEquals("好的，念给你听啦！", aloudDone.answer)
            assertEquals(1, aloudAudio.size)
            assertTrue(h.ttsCalls.get() > ttsAfterGlasses)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun visualMemoryTwoStepPhotoCaptureSavesPhotoAndIsRecallable() {
        val server = MockWebServer()
        // Step 1: ASR recognizes visual memory intent -> fast-path NeedPhoto (no LLM call!)
        server.enqueue(MockResponse().setBody("""{"text":"帮我记住我把蓝色门禁卡放在这里了"}"""))
        // Step 2: Vision caption extraction JSON
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    JSONObject()
                        .put(
                            "choices",
                            JSONArray().put(
                                JSONObject().put(
                                    "message",
                                    JSONObject().put(
                                        "content",
                                        """{"title":"玄关蓝色门禁卡","summary":"蓝色门禁卡放在玄关白色鞋柜左侧。","objects":["蓝色门禁卡","鞋柜"],"location_hint":"玄关白色鞋柜左侧"}""",
                                    ),
                                ),
                            ),
                        )
                        .toString(),
                ),
        )
        server.start()
        try {
            val base = server.url("/v1").toString().trimEnd('/')
            val settings = SoulSettings(
                asrBaseUrl = base,
                asrApiKey = "k",
                llmBaseUrl = base,
                llmApiKey = "k",
                llmSupportsVision = true,
                memoryEnabled = true,
            )
            val h = TestHarness(server, { settings })

            val step1 = h.brain.processGlassesVoiceTurn(sampleWav(), sessionId = "vis-s")
            assertTrue(step1 is BrainTurnResult.NeedPhoto)
            val needPhoto = step1 as BrainTurnResult.NeedPhoto
            assertEquals(VisionIntent.VISUAL_MEMORY, needPhoto.visionIntent)
            assertEquals(1, server.requestCount) // Only ASR ran; fast-path NeedPhoto skipped LLM!

            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x09, 0x08)
            val step2 = h.brain.processGlassesPhotoTurn(
                pendingPhoto = needPhoto,
                jpegBytes = fakeJpeg,
                sessionId = "vis-s",
                onAudioChunk = {},
            )
            assertTrue(step2 is BrainTurnResult.Done)
            val done = step2 as BrainTurnResult.Done
            assertTrue(done.visualMemorySaved)
            assertTrue(done.answer.contains("玄关白色鞋柜左侧"))

            val visuals = h.repo.listVisualMemories(limit = 10)
            assertEquals(1, visuals.size)
            assertEquals("玄关蓝色门禁卡", visuals[0].title)
            assertNotNull(h.repo.getVisualPhotoBytes(visuals[0].id))

            val recall = h.repo.recallMemories("蓝色门禁卡放哪了", topK = 5)
            assertTrue(recall.any { "玄关白色鞋柜左侧" in it.memory.content })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun highRiskPcToolEntersPendingConfirmationAndVoiceApproveAndCancelWorkEndToEnd() {
        val llmServer = MockWebServer()
        val pcServer = MockWebServer()
        llmServer.start()
        pcServer.start()
        try {
            val llmBase = llmServer.url("/v1").toString().trimEnd('/')
            val pcBase = pcServer.url("").toString().trimEnd('/')
            val settings = SoulSettings(
                asrBaseUrl = llmBase,
                asrApiKey = "k",
                llmBaseUrl = llmBase,
                llmApiKey = "k",
                memoryAutoExtract = false,
                pcPluginEnabled = true,
                pcPluginUrl = pcBase,
                pcPluginToken = "pc-tok-1",
            )
            val pcClient = PcPluginClient(OkHttpClient())
            val bridge = object : RemoteToolBridge {
                override fun isAvailable() = true
                override fun getToolSchemas() = listOf(
                    JSONObject("""{"type":"function","function":{"name":"organize_folder","description":"Organize folder","parameters":{"type":"object"}}}"""),
                )
                override fun executeRemoteTool(name: String, argsJson: String, sessionId: String): JSONObject =
                    pcClient.executeTool(pcBase, "pc-tok-1", name, argsJson, sessionId)
            }
            val h = TestHarness(llmServer, { settings }, remoteBridge = bridge)

            // --- Case A: High-risk PC tool -> pending_confirmation -> voice "确认执行" ---
            llmServer.enqueue(MockResponse().setBody("""{"text":"帮我整理一下电脑桌面"}"""))
            llmServer.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        sse(
                            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"organize_folder","arguments":"{\"path\":\"Desktop\"}"}}]},"finish_reason":"tool_calls"}]}""",
                        ),
                    ),
            )
            pcServer.enqueue(
                MockResponse().setBody(
                    """{"ok":true,"tool_name":"organize_folder","status":"pending_confirmation","confirmation_id":"act_desk_1","summary":"整理桌面 12 个文件"}""",
                ),
            )
            llmServer.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        sse(
                            """{"choices":[{"delta":{"content":"准备整理桌面12个文件，请说确认执行或取消。"},"finish_reason":"stop"}]}""",
                        ),
                    ),
            )

            val r1 = h.brain.processGlassesVoiceTurn(sampleWav(), sessionId = "pc-s", onAudioChunk = {}) as BrainTurnResult.Done
            assertEquals("act_desk_1", r1.pendingConfirmationId)
            assertEquals("act_desk_1", h.pending.getActive("pc-s")?.actionId)

            // User says "确认执行" -> intercepts before LLM and calls PC approve
            llmServer.enqueue(MockResponse().setBody("""{"text":"确认执行"}"""))
            pcServer.enqueue(MockResponse().setBody("""{"ok":true,"action_id":"act_desk_1","status":"ok","message":"已整理桌面 12 个文件"}"""))
            val r2 = h.brain.processGlassesVoiceTurn(sampleWav(), sessionId = "pc-s", onAudioChunk = {}) as BrainTurnResult.Done
            assertNull(h.pending.getActive("pc-s"))
            assertTrue(r2.answer.contains("已整理桌面"))
            assertEquals("/v1/plugin/tools/execute", pcServer.takeRequest().path)
            assertEquals("/v1/plugin/confirmations/act_desk_1/approve", pcServer.takeRequest().path)

            // --- Case B: Pending confirmation -> voice "算了取消" ---
            h.pending.put("pc-s", "act_desk_2", "trash_files", "移动 3 个文件到回收站")
            llmServer.enqueue(MockResponse().setBody("""{"text":"算了，取消吧"}"""))
            pcServer.enqueue(MockResponse().setBody("""{"ok":true,"action_id":"act_desk_2","status":"rejected"}"""))
            val r3 = h.brain.processGlassesVoiceTurn(sampleWav(), sessionId = "pc-s", onAudioChunk = {}) as BrainTurnResult.Done
            assertNull(h.pending.getActive("pc-s"))
            assertTrue(r3.answer.contains("取消"))
            assertEquals("/v1/plugin/confirmations/act_desk_2/reject", pcServer.takeRequest().path)
        } finally {
            llmServer.shutdown()
            pcServer.shutdown()
        }
    }

    @Test
    fun aiHistoryPreservesLegacyEntriesAndRoundTripsNewSoulMetadataFields() {
        val tempDir = Files.createTempDirectory("glasssoul_history_test").toFile()
        val histFile = File(tempDir, "ai-history.json")
        try {
            // Legacy JSON without source/persona_id/tool_summary/visual_memory_saved
            histFile.writeText(
                """[{"time":1000,"session":100,"q":"旧问题","a":"旧回答","photo":null,"captured":false,"error":null}]""",
            )
            val h1 = AiHistory(histFile)
            assertEquals(1, h1.turns.value.size)
            assertEquals(AiTurn.SOURCE_GLASSES, h1.turns.value[0].source)
            assertEquals("", h1.turns.value[0].personaId)
            assertFalse(h1.turns.value[0].visualMemorySaved)

            // Add text & proactive turns with full metadata and reload
            h1.add(
                AiTurn(
                    time = 2000L,
                    session = 100L,
                    question = "手机打字问题",
                    answer = "手机打字回复",
                    source = AiTurn.SOURCE_TEXT,
                    personaId = "dafeiyu",
                    toolSummary = "get_weather",
                    visualMemorySaved = true,
                ),
            )
            h1.add(
                AiTurn(
                    time = 3000L,
                    session = 100L,
                    question = "",
                    answer = "早安，今天可能下雨记得带伞哦！",
                    source = AiTurn.SOURCE_PROACTIVE,
                    personaId = "dafeiyu",
                ),
            )

            val h2 = AiHistory(histFile)
            assertEquals(3, h2.turns.value.size)
            val textTurn = h2.turns.value[1]
            assertEquals(AiTurn.SOURCE_TEXT, textTurn.source)
            assertEquals("dafeiyu", textTurn.personaId)
            assertEquals("get_weather", textTurn.toolSummary)
            assertTrue(textTurn.visualMemorySaved)
            assertEquals(AiTurn.SOURCE_PROACTIVE, h2.turns.value[2].source)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun emptyAsrTranscriptSetsEndConversationTrueToAvoidFollowUpLoop() {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/v1").toString()
            val settings = SoulSettings(
                asrBaseUrl = base,
                asrApiKey = "test-asr",
                llmBaseUrl = base,
                llmApiKey = "test-llm",
                ttsProvider = SoulTtsProvider.BREEZEBLUE,
                breezeBlueApiKey = "test-tts",
            )
            val h = TestHarness(server, { settings })
            server.enqueue(MockResponse().setBody("""{"text":"   "}"""))

            val audioChunks = mutableListOf<OrderedTtsChunk>()
            val res = h.brain.processGlassesVoiceTurn(
                wavBytes = sampleWav(),
                sessionId = "empty-asr",
                onAudioChunk = { chunk -> audioChunks.add(chunk) },
            )
            assertTrue(res is BrainTurnResult.Done)
            val done = res as BrainTurnResult.Done
            assertEquals("", done.transcript)
            assertEquals("", done.answer)
            assertTrue("Empty ASR transcript must set endConversation=true", done.endConversation)
            assertTrue(audioChunks.isEmpty())
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun streamingPcmTtsFastPathDelivers24kChunksAndRecordsLatencySummary() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"text":"今天状态怎么样"}"""))
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"content":"今天精神满满的！"}}]}""",
                        """{"choices":[{"delta":{"content":"随时准备陪你一起干活。"},"finish_reason":"stop"}]}""",
                    ),
                ),
        )
        server.start()
        try {
            val base = server.url("/v1").toString().trimEnd('/')
            val settings = SoulSettings(
                asrBaseUrl = base,
                asrApiKey = "asr-k",
                llmBaseUrl = base,
                llmApiKey = "llm-k",
                ttsProvider = SoulTtsProvider.MIMO,
                mimoApiKey = "mimo-k",
                mimoStreamingPcm = true,
                memoryAutoExtract = false,
            )
            val streamCalls = AtomicInteger(0)
            val fakeStreamingPcm = object : StreamingPcmTtsProvider {
                override val name = "mimo"
                override val pcmSampleRateHz = 24_000
                override fun synthesize(text: String, toneHint: String): TtsAudio =
                    TtsAudio(byteArrayOf(1, 2, 3, 4), "audio/mpeg", 5L, name)

                override fun synthesizePcmStream(
                    text: String,
                    toneHint: String,
                    onPcmChunk: (ByteArray) -> Unit,
                    cancelSignal: AtomicBoolean,
                ): TtsStreamSummary {
                    streamCalls.incrementAndGet()
                    onPcmChunk(byteArrayOf(0x01, 0x02, 0x03, 0x04))
                    onPcmChunk(byteArrayOf(0x05, 0x06, 0x07, 0x08))
                    return TtsStreamSummary(name, pcmSampleRateHz, 8L, 2, 12L, 25L, cancelled = false)
                }
            }
            val h = TestHarness(server, { settings }, customTtsFactory = { _, _ -> fakeStreamingPcm })
            val pcmChunks = mutableListOf<Pair<Int, ByteArray>>()
            val clipChunks = mutableListOf<OrderedTtsChunk>()

            val res = h.brain.processGlassesVoiceTurn(
                wavBytes = sampleWav(),
                sessionId = "stream-pcm-s1",
                onAudioChunk = { clipChunks.add(it) },
                onPcmChunk = { rate, bytes -> pcmChunks.add(rate to bytes) },
            )
            assertTrue(res is BrainTurnResult.Done)
            assertTrue("Expected StreamingPcmTtsProvider fast path", streamCalls.get() >= 1)
            assertTrue("Expected 24kHz PCM chunks delivered", pcmChunks.isNotEmpty())
            assertTrue(pcmChunks.all { it.first == 24_000 })
            assertTrue("Clip callback should not be used when streaming PCM fast path ran", clipChunks.isEmpty())

            val lat = h.brain.getLatencySummary()
            assertEquals(1, lat.sampleCount)
            assertTrue(lat.asr.lastMs >= 0L)
            assertTrue(lat.llmFirstToken.lastMs >= 0L)
            assertTrue(lat.ttsFirstAudio.lastMs >= 0L)
            assertTrue(lat.totalTurn.lastMs >= 0L)
            assertTrue(lat.recent.first().streamingPcm)
            assertEquals("mimo", lat.recent.first().ttsProvider)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun synthesizeSpeechWithSettingsUsesDraftWithZeroSideEffects() {
        val server = MockWebServer()
        server.start()
        try {
            val activeSettings = SoulSettings(
                ttsProvider = SoulTtsProvider.ANDROID_TTS,
                mimoApiKey = "",
            )
            val draftSettings = activeSettings.copy(
                ttsProvider = SoulTtsProvider.MIMO,
                mimoApiKey = "draft-mimo-key",
                mimoVoice = "茉莉",
            )
            val seenSettings = CopyOnWriteArrayList<SoulSettings>()
            val memoryMutated = AtomicInteger(0)
            val h = TestHarness(
                server = server,
                settingsRef = { activeSettings },
                customTtsFactory = { passedSettings, _ ->
                    seenSettings.add(passedSettings)
                    object : TtsProvider {
                        override val name = "draft_${passedSettings.ttsProvider.wireValue}"
                        override fun synthesize(text: String, toneHint: String): TtsAudio =
                            TtsAudio("draft-audio".toByteArray(), "audio/mpeg", 8L, name)
                    }
                },
                onMemoryMutated = { memoryMutated.incrementAndGet() },
            )

            val audio = h.brain.synthesizeSpeechWithSettings(draftSettings, "试听当前声线")
            assertEquals("draft_mimo", audio.provider)
            assertEquals(1, seenSettings.size)
            assertEquals("draft-mimo-key", seenSettings[0].mimoApiKey)
            assertEquals("茉莉", seenSettings[0].mimoVoice)

            // Zero side effects: usageLedger untouched, memory mutation callback NOT fired, sessionHistory empty!
            assertEquals(0, h.usage.getDailySummary().ttsChars)
            assertEquals(0, h.usage.getDailySummary().turnsCount)
            assertEquals(0, memoryMutated.get())
            assertTrue(h.brain.getSessionHistory().isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun askAboutPhotoBytesRoutesThroughUnifiedVisionAndRejectsUnconfigured() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"content":"这是一杯冰拿铁，旁边放着一副智能眼镜。"},"finish_reason":"stop"}]}""",
                        """{"choices":[],"usage":{"prompt_tokens":200,"completion_tokens":24}}""",
                    ),
                ),
        )
        server.start()
        try {
            val base = server.url("/v1").toString().trimEnd('/')
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x05, 0x06)

            // Unconfigured vision MUST fail fast with clear error
            var currentSettings = SoulSettings(
                llmBaseUrl = base,
                llmApiKey = "llm-k",
                llmSupportsVision = false,
                visionModel = "",
            )
            val h = TestHarness(server, { currentSettings })
            var threw = false
            try {
                h.brain.askAboutPhotoBytes(fakeJpeg, "这是什么？")
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(e.message!!.contains("视觉模型"))
            }
            assertTrue("Expected IllegalStateException when vision is unconfigured", threw)
            assertEquals(0, server.requestCount)

            // Configured custom vision model routes cleanly through OpenAiCompatClient
            currentSettings = currentSettings.copy(visionBaseUrl = base, visionApiKey = "vis-k", visionModel = "custom-vl")
            val answer = h.brain.askAboutPhotoBytes(fakeJpeg, "桌子上有什么？")
            assertEquals("这是一杯冰拿铁，旁边放着一副智能眼镜。", answer)
            assertEquals(1, server.requestCount)
            assertEquals(224, h.usage.getDailySummary().totalTokens)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun buildTodayDigestSummaryIsZeroLlmAndReflectsRealLocalData() {
        val server = MockWebServer()
        server.start()
        try {
            val h = TestHarness(server, { SoulSettings() })
            val emptyDigest = h.brain.buildTodayDigestSummary()
            assertTrue("Idle empty digest should show gentle fallback", emptyDigest.isNotBlank())
            assertEquals(0, server.requestCount)

            h.usage.recordLlm("deepseek-chat", wtf.mahdi.glassesconnect.soul.llm.LlmUsage(8_000, 2_000))
            h.repo.upsertTodo(wtf.mahdi.glassesconnect.soul.memory.TodoRecord(id = "t1", title = "写文档"))
            val digest = h.brain.buildTodayDigestSummary()
            assertTrue("Digest should mention today's turn count: $digest", digest.contains("1 轮"))
            assertTrue("Digest should mention rice bowls: $digest", digest.contains("1.0 碗饭"))
            assertTrue("Digest should mention open todos: $digest", digest.contains("1 件待办"))
            assertEquals("buildTodayDigestSummary must make ZERO network calls", 0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun cancelActiveTtsAbortsStalledMimoSseStreamAndUnblocksVoiceTurnImmediately() {
        val llmServer = MockWebServer()
        llmServer.enqueue(MockResponse().setBody("""{"text":"给我讲个长故事"}"""))
        llmServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"content":"从前有一只特别爱干饭的大肥鱼。"},"finish_reason":"stop"}]}""",
                    ),
                ),
        )

        val pcmFirst = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val b64 = pcmFirst.toByteString().base64()
        val firstEvent = "data: {\"choices\":[{\"delta\":{\"audio\":{\"data\":\"$b64\"}}}]}\n\n"
        val releaseStalledServer = CountDownLatch(1)
        val rawMimoServer = java.net.ServerSocket(0)
        val serverThread = Thread {
            try {
                rawMimoServer.accept().use { sock ->
                    val rawIn = sock.getInputStream()
                    val headerBuf = java.io.ByteArrayOutputStream()
                    var prev3 = 0
                    var prev2 = 0
                    var prev1 = 0
                    while (true) {
                        val b = rawIn.read()
                        if (b == -1) break
                        headerBuf.write(b)
                        if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                        prev3 = prev2
                        prev2 = prev1
                        prev1 = b
                    }
                    val headerStr = headerBuf.toString(Charsets.ISO_8859_1.name())
                    val contentLength = headerStr.lines()
                        .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                        ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                    var remaining = contentLength
                    val discard = ByteArray(1024)
                    while (remaining > 0) {
                        val n = rawIn.read(discard, 0, minOf(discard.size, remaining))
                        if (n <= 0) break
                        remaining -= n
                    }
                    val out = sock.getOutputStream()
                    val payloadBytes = firstEvent.toByteArray(Charsets.UTF_8)
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/event-stream\r\n" +
                        "Transfer-Encoding: chunked\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    out.write("${payloadBytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                    out.write(payloadBytes)
                    out.write("\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    // Keep SSE stream open & stalled until test finishes (simulating hung remote SSE socket)
                    releaseStalledServer.await(15, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
                // Expected once client cancels or test tears down socket
            }
        }.apply {
            isDaemon = true
            start()
        }

        llmServer.start()
        try {
            val base = llmServer.url("/v1").toString().trimEnd('/')
            val mimoEndpoint = "http://127.0.0.1:${rawMimoServer.localPort}/v1/chat/completions"
            val settings = SoulSettings(
                asrBaseUrl = base,
                asrApiKey = "asr-k",
                llmBaseUrl = base,
                llmApiKey = "llm-k",
                ttsProvider = SoulTtsProvider.MIMO,
                mimoApiKey = "mimo-k",
                mimoStreamingPcm = true,
                memoryAutoExtract = false,
            )
            val sharedClient = OkHttpClient()
            val h = TestHarness(
                server = llmServer,
                settingsRef = { settings },
                customTtsFactory = { s, _ ->
                    MimoTtsProvider(
                        client = sharedClient,
                        apiKey = s.mimoApiKey,
                        supportsPcmStreaming = true,
                        endpoint = mimoEndpoint,
                    )
                },
            )

            val turnCancel = AtomicBoolean(false)
            val firstChunkLatch = CountDownLatch(1)
            val receivedChunks = AtomicInteger(0)
            val turnResult = AtomicReference<BrainTurnResult?>()
            val turnError = AtomicReference<Throwable?>()

            val workerThread = Thread {
                try {
                    val res = h.brain.processGlassesVoiceTurn(
                        wavBytes = sampleWav(),
                        sessionId = "barge-in-s1",
                        onPcmChunk = { _, _ ->
                            receivedChunks.incrementAndGet()
                            firstChunkLatch.countDown()
                        },
                        cancelSignal = turnCancel,
                    )
                    turnResult.set(res)
                } catch (t: Throwable) {
                    turnError.set(t)
                }
            }
            workerThread.start()

            // Wait until MiMo delivers chunk #1 and stalls waiting for chunk #2 on the SSE socket
            assertTrue("Expected first PCM chunk before barge-in", firstChunkLatch.await(5, TimeUnit.SECONDS))
            val cancelStartMs = System.nanoTime() / 1_000_000L

            // Trigger barge-in cancellation via StandaloneBrain.cancelActiveTts(turnCancel)
            h.brain.cancelActiveTts(turnCancel)

            // Voice turn worker MUST unblock promptly (far below the 15s stall / 60s drain timeout!)
            workerThread.join(2_500L)
            val unblockElapsedMs = (System.nanoTime() / 1_000_000L) - cancelStartMs
            assertFalse("Voice turn worker stayed blocked after cancelActiveTts (>${unblockElapsedMs}ms)", workerThread.isAlive)
            assertNull("Voice turn should exit cleanly on barge-in without throwing", turnError.get())
            assertTrue("Expected Done result after clean barge-in cancel", turnResult.get() is BrainTurnResult.Done)
            assertEquals("No second chunk may arrive after barge-in", 1, receivedChunks.get())
            assertTrue("Expected prompt unblock (<2000ms), took ${unblockElapsedMs}ms", unblockElapsedMs < 2_000L)
        } finally {
            releaseStalledServer.countDown()
            runCatching { rawMimoServer.close() }
            serverThread.join(1_000L)
            llmServer.shutdown()
        }
    }
}
