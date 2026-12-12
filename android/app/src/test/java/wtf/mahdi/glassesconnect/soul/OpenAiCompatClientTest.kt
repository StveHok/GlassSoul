package wtf.mahdi.glassesconnect.soul

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.llm.OpenAiCompatClient
import wtf.mahdi.glassesconnect.soul.llm.cleanTextForVoice

class OpenAiCompatClientTest {

    private fun sseBody(vararg dataPayloads: String): String =
        buildString {
            for (p in dataPayloads) {
                append("data: ").append(p).append("\n\n")
            }
            append("data: [DONE]\n\n")
        }

    @Test
    fun streamsSseFiltersReasoningContentAndCapturesUsage() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sseBody(
                        """{"choices":[{"delta":{"reasoning_content":"先思考一下天气和情绪"}}]}""",
                        """{"choices":[{"delta":{"content":"今天天气挺不错，"}}]}""",
                        """{"choices":[{"delta":{"content":"出去走走吧！"},"finish_reason":"stop"}]}""",
                        """{"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":35}}""",
                    ),
                ),
        )
        server.start()
        try {
            val client = OpenAiCompatClient(OkHttpClient())
            val settings = SoulSettings(
                llmBaseUrl = server.url("/v1").toString(),
                llmApiKey = "sk-deepseek-test",
                llmModel = "deepseek-reasoner",
            )
            val chunks = mutableListOf<String>()
            val result = client.runTextTurnStream(
                settings = settings,
                systemPrompt = "你是大肥鱼。",
                userText = "今天适合出门吗？",
                onTextChunk = { chunks.add(it) },
            )

            assertEquals("今天天气挺不错，出去走走吧！", result.answer)
            assertEquals("今天天气挺不错，出去走走吧！", chunks.joinToString(""))
            assertFalse("reasoning_content must never appear in answer", result.answer.contains("先思考"))
            assertFalse(result.needPhoto)
            assertEquals(120, result.usage.promptTokens)
            assertEquals(35, result.usage.completionTokens)
            assertFalse(result.usage.estimated)

            val req = server.takeRequest()
            assertEquals("/v1/chat/completions", req.path)
            assertEquals("Bearer sk-deepseek-test", req.getHeader("Authorization"))
            val reqJson = JSONObject(req.body.readUtf8())
            assertTrue(reqJson.getBoolean("stream"))
            assertTrue(reqJson.getJSONObject("stream_options").getBoolean("include_usage"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun estimatesTokensWhenProviderOmitsUsageInSse() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sseBody(
                        """{"choices":[{"delta":{"content":"好的，已经帮你记下来了。"},"finish_reason":"stop"}]}""",
                    ),
                ),
        )
        server.start()
        try {
            val client = OpenAiCompatClient(OkHttpClient())
            val settings = SoulSettings(
                llmBaseUrl = server.url("/v1").toString(),
                llmApiKey = "sk-test",
                llmModel = "deepseek-chat",
            )
            val result = client.runTextTurnStream(
                settings = settings,
                systemPrompt = "你是镜灵助手。",
                userText = "记住我喜欢喝冰美式。",
            )
            assertTrue(result.usage.estimated)
            assertTrue(result.usage.promptTokens > 0)
            assertTrue(result.usage.completionTokens > 0)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun suppressesNeedPhotoMarkerAcrossSplitSseChunks() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sseBody(
                        """{"choices":[{"delta":{"content":"  ["}}]}""",
                        """{"choices":[{"delta":{"content":"NEED_"}}]}""",
                        """{"choices":[{"delta":{"content":"PHOTO] 看看桌上的快递单"}}]}""",
                    ),
                ),
        )
        server.start()
        try {
            val client = OpenAiCompatClient(OkHttpClient())
            val settings = SoulSettings(
                llmBaseUrl = server.url("/v1").toString(),
                llmApiKey = "sk-test",
                llmModel = "deepseek-chat",
            )
            val emitted = mutableListOf<String>()
            val result = client.runTextTurnStream(
                settings = settings,
                systemPrompt = "你是眼镜助手。",
                userText = "帮我念一下这个快递单号",
                allowNeedPhoto = true,
                onTextChunk = { emitted.add(it) },
            )
            assertTrue(result.needPhoto)
            assertEquals("看看桌上的快递单", result.photoQuestion)
            assertEquals("", result.answer)
            assertTrue("Zero audio chunks should be emitted on [NEED_PHOTO]", emitted.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun functionCallingLoopHandlesNormalToolsAndPendingConfirmationWithoutMidChatSystemMessage() {
        val server = MockWebServer()
        // Round 1: model calls two tools: first returns pending_confirmation, second should be skipped
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sseBody(
                        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"organize_folder","arguments":"{\"path\":"}}]}}]}""",
                        """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Desktop\"}"}},{"index":1,"id":"call_2","type":"function","function":{"name":"trash_files","arguments":"{\"files\":[\"a.tmp\"]}"}}]}}]}""",
                        """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                    ),
                ),
        )
        // Round 2: confirmation phrasing call (no tools)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sseBody(
                        """{"choices":[{"delta":{"content":"我准备帮你把桌面的12个文件按类型归类，确认执行还是取消呢？"},"finish_reason":"stop"}]}""",
                    ),
                ),
        )
        server.start()
        try {
            val client = OpenAiCompatClient(OkHttpClient())
            val settings = SoulSettings(
                llmBaseUrl = server.url("/v1").toString(),
                llmApiKey = "sk-test",
                llmModel = "deepseek-chat",
            )
            val tools = JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "organize_folder")
                            .put("parameters", JSONObject().put("type", "object")),
                    ),
            )
            val executedTools = mutableListOf<String>()
            val result = client.runTextTurnStream(
                settings = settings,
                systemPrompt = "你是大肥鱼。",
                userText = "帮我整理一下电脑桌面",
                toolsJson = tools,
                toolExecutor = { name, _ ->
                    executedTools.add(name)
                    JSONObject()
                        .put("status", "pending_confirmation")
                        .put("confirmation_id", "confirm_42")
                        .put("summary", "整理桌面 12 个文件")
                        .toString()
                },
            )

            assertEquals("confirm_42", result.pendingConfirmationId)
            assertEquals(listOf("organize_folder"), executedTools)
            assertEquals(listOf("organize_folder:pending_confirmation"), result.toolTrace)
            assertTrue(result.answer.contains("确认执行"))

            // Verify second request payload has NO mid-conversation role="system" message,
            // has tools omitted, embeds gateway_instruction in role="tool", and marks call_2 skipped!
            server.takeRequest()
            val confirmReq = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse("Confirmation turn must omit tools", confirmReq.has("tools"))
            val msgs = confirmReq.getJSONArray("messages")
            val systemIndices = (0 until msgs.length()).filter { msgs.getJSONObject(it).getString("role") == "system" }
            assertEquals(listOf(0), systemIndices)

            val toolMsgs = (0 until msgs.length())
                .map { msgs.getJSONObject(it) }
                .filter { it.getString("role") == "tool" }
            assertEquals(2, toolMsgs.size)
            val tool1Content = JSONObject(toolMsgs[0].getString("content"))
            assertTrue(tool1Content.getString("gateway_instruction").contains("确认执行"))
            val tool2Content = JSONObject(toolMsgs[1].getString("content"))
            assertEquals("skipped", tool2Content.getString("status"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun photoTurnSupportsDirectPersonaAndDescribeThenPersonaVisionFallbacks() {
        val visionServer = MockWebServer()
        val llmServer = MockWebServer()
        visionServer.start()
        llmServer.start()
        try {
            val client = OpenAiCompatClient(OkHttpClient())
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x01, 0x02)

            // 1. DIRECT_PERSONA -> 1 call directly to visionServer with persona prompt + image_url
            visionServer.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        sseBody(
                            """{"choices":[{"delta":{"content":"这是一杯冰美式呀！"},"finish_reason":"stop"}]}""",
                            """{"choices":[],"usage":{"prompt_tokens":300,"completion_tokens":15}}""",
                        ),
                    ),
            )
            val directSettings = SoulSettings(
                llmBaseUrl = llmServer.url("/v1").toString(),
                llmApiKey = "ds-key",
                llmModel = "deepseek-chat",
                llmSupportsVision = false,
                visionBaseUrl = visionServer.url("/v1").toString(),
                visionApiKey = "vis-key",
                visionModel = "Qwen/Qwen2.5-VL-7B-Instruct",
                visionFallbackMode = VisionFallbackMode.DIRECT_PERSONA,
            )
            val metrics = mutableListOf<String>()
            val directRes = client.runPhotoTurnStream(
                photoLog = { metrics.add(it) },
                settings = directSettings,
                systemPrompt = "你是大肥鱼，口语活泼。",
                userText = "这是什么？",
                jpegBytes = fakeJpeg,
            )
            assertEquals("这是一杯冰美式呀！", directRes.answer)
            assertEquals(0, llmServer.requestCount)
            val directReq = JSONObject(visionServer.takeRequest().body.readUtf8())
            assertEquals("Qwen/Qwen2.5-VL-7B-Instruct", directReq.getString("model"))
            val directUserParts = directReq.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            assertTrue(
                directUserParts.getJSONObject(1).getJSONObject("image_url").getString("url")
                    .startsWith("data:image/jpeg;base64,"),
            )

            // 2. DESCRIBE_THEN_PERSONA -> call 1 on visionServer (objective), call 2 on llmServer (persona)
            visionServer.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        sseBody(
                            """{"choices":[{"delta":{"content":"桌上有一张蓝色门禁卡和一把银色钥匙。"},"finish_reason":"stop"}]}""",
                            """{"choices":[],"usage":{"prompt_tokens":280,"completion_tokens":20}}""",
                        ),
                    ),
            )
            llmServer.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        sseBody(
                            """{"choices":[{"delta":{"content":"看到啦，蓝门禁卡和银钥匙都在桌上放着呢。"},"finish_reason":"stop"}]}""",
                            """{"choices":[],"usage":{"prompt_tokens":90,"completion_tokens":22}}""",
                        ),
                    ),
            )
            val twoStepSettings = directSettings.copy(
                visionFallbackMode = VisionFallbackMode.DESCRIBE_THEN_PERSONA,
            )
            val twoStepRes = client.runPhotoTurnStream(
                photoLog = { metrics.add(it) },
                settings = twoStepSettings,
                systemPrompt = "你是大肥鱼。",
                userText = "桌上有什么？",
                jpegBytes = fakeJpeg,
            )
            assertEquals("看到啦，蓝门禁卡和银钥匙都在桌上放着呢。", twoStepRes.answer)
            assertEquals(370, twoStepRes.usage.promptTokens)
            assertEquals(42, twoStepRes.usage.completionTokens)
            assertEquals(2, visionServer.requestCount)
            assertEquals(1, llmServer.requestCount)
            val llmReqBody = llmServer.takeRequest().body.readUtf8()
            assertTrue(llmReqBody.contains("蓝色门禁卡"))
            llmServer.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseBody("""{"choices":[{"delta":{"content":"本机图像测试"},"finish_reason":"stop"}]}""")
            ))
            val native = client.runPhotoTurnStream(
                settings = directSettings.copy(llmSupportsVision = true), systemPrompt = "test",
                userText = "眼前是什么", jpegBytes = fakeJpeg, photoLog = { metrics.add(it) }
            )
            assertEquals("本机图像测试", native.answer)
            assertEquals(2, llmServer.requestCount)
            assertEquals(2, visionServer.requestCount)
            for (route in listOf("direct", "describe", "retell", "native")) {
                val rows = metrics.filter { it.startsWith("Photo route=$route ") }
                for (field in listOf("prepareMs=", "firstTextMs=", "totalMs=")) {
                    assertEquals("$route $field", 1, rows.count { field in it })
                }
            }
            assertTrue(metrics.none { "key" in it || "门禁卡" in it || "base64" in it || "眼前" in it })
        } finally {
            visionServer.shutdown()
            llmServer.shutdown()
        }
    }

    @Test
    fun extractVisualMemoryCaptionParsesPreVoiceCleanedRawResponseAndJsonCompletionWorks() {
        val server = MockWebServer()
        // Wrapped in ```json code fence — voice cleaning would strip this, so rawResponse MUST be parsed!
        val fencedJson = "```json\n{\"title\":\"玄关门禁卡\",\"summary\":\"蓝色门禁卡放在玄关白色鞋柜左侧。\",\"objects\":[\"门禁卡\",\"钥匙\"],\"location_hint\":\"玄关鞋柜左侧\"}\n```"
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    JSONObject()
                        .put(
                            "choices",
                            JSONArray().put(
                                JSONObject()
                                    .put("finish_reason", "stop")
                                    .put("message", JSONObject().put("content", fencedJson)),
                            ),
                        )
                        .toString(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    JSONObject()
                        .put(
                            "choices",
                            JSONArray().put(
                                JSONObject()
                                    .put("finish_reason", "stop")
                                    .put(
                                        "message",
                                        JSONObject()
                                            .put("reasoning_content", "internal thought")
                                            .put("content", """{"memories":["喜欢冰美式"]}"""),
                                    ),
                            ),
                        )
                        .put("usage", JSONObject().put("prompt_tokens", 50).put("completion_tokens", 12))
                        .toString(),
                ),
        )
        server.start()
        try {
            val client = OpenAiCompatClient(OkHttpClient())
            val settings = SoulSettings(
                llmBaseUrl = server.url("/v1").toString(),
                llmApiKey = "sk-test",
                llmModel = "gpt-4o-mini",
                llmSupportsVision = true,
            )
            val caption = client.extractVisualMemoryCaption(
                settings = settings,
                jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01),
                userHint = "帮我记住门禁卡位置",
            )
            assertEquals("玄关门禁卡", caption.title)
            assertEquals("蓝色门禁卡放在玄关白色鞋柜左侧。", caption.summary)
            assertEquals(listOf("门禁卡", "钥匙"), caption.objects)
            assertEquals("玄关鞋柜左侧", caption.locationHint)

            val jsonRes = client.runJsonCompletion(
                settings = settings,
                systemPrompt = "Extract JSON",
                userPrompt = "我喜欢冰美式",
            )
            assertEquals("""{"memories":["喜欢冰美式"]}""", jsonRes.content)
            assertEquals(62, jsonRes.usage.totalTokens)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun cleanTextForVoiceStripsMarkdownCodeUrlsAndEmoji() {
        val dirty = """
            ### 今日总结 ✨
            - 去 [官网](https://example.com) 看一下
            - 详情见 https://foo.bar/baz
            **重点**是 `hello_world` 🎉
            ```kotlin
            val hidden = 1
            ```
        """.trimIndent()
        val clean = cleanTextForVoice(dirty)
        assertFalse(clean.contains("```"))
        assertFalse(clean.contains("https://"))
        assertFalse(clean.contains("**"))
        assertFalse(clean.contains("✨"))
        assertFalse(clean.contains("🎉"))
        assertTrue(clean.contains("今日总结"))
        assertTrue(clean.contains("官网"))
        assertTrue(clean.contains("hello_world"))
    }
}
