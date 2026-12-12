package wtf.mahdi.glassesconnect.soul

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.memory.InMemorySoulDataStore
import wtf.mahdi.glassesconnect.soul.memory.MarkdownMemoryMerger
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.TodoRecord
import wtf.mahdi.glassesconnect.soul.memory.VisualCaptionInput
import wtf.mahdi.glassesconnect.soul.pc.DiscoveredPcHost
import wtf.mahdi.glassesconnect.soul.pc.PcMdnsDiscovery
import wtf.mahdi.glassesconnect.soul.pc.PcPluginClient
import wtf.mahdi.glassesconnect.soul.pc.PendingPcConfirmationStore
import wtf.mahdi.glassesconnect.soul.pc.SyncEngine
import wtf.mahdi.glassesconnect.soul.pc.isCancelReply
import wtf.mahdi.glassesconnect.soul.pc.isConfirmReply
import wtf.mahdi.glassesconnect.soul.pc.parsePairingQr
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PcPluginAndSyncTest {

    @Test
    fun parsePairingQrValidatesGlassSoulPayloadAndRejectsMalformed() {
        val valid = parsePairingQr(
            """{"app":"glasssoul","v":1,"url":"http://192.168.1.50:8765/","token":"tok-pair-1","name":"My-Desktop"}""",
        )
        assertNotNull(valid)
        assertEquals("http://192.168.1.50:8765", valid!!.url)
        assertEquals("tok-pair-1", valid.token)
        assertEquals("My-Desktop", valid.name)
        assertEquals(1, valid.version)

        // Blank name falls back to hostname
        val fallbackName = parsePairingQr(
            """{"app":"glasssoul","v":1,"url":"https://pc.lan.local:8443","token":"tok-2"}""",
        )
        assertEquals("pc.lan.local", fallbackName?.name)

        // Invalid payloads MUST return null
        assertNull(parsePairingQr("""{"app":"otherapp","v":1,"url":"http://1.2.3.4:8765","token":"t"}"""))
        assertNull(parsePairingQr("""{"app":"glasssoul","v":0,"url":"http://1.2.3.4:8765","token":"t"}"""))
        assertNull(parsePairingQr("""{"app":"glasssoul","v":1,"url":"file:///etc/passwd","token":"t"}"""))
        assertNull(parsePairingQr("""{"app":"glasssoul","v":1,"url":"http://1.2.3.4:8765","token":"   "}"""))
        assertNull(parsePairingQr("not-json"))
    }

    @Test
    fun voiceConfirmationClassifiersAndTtlStoreWorkAccurately() {
        assertTrue(isConfirmReply("确认执行"))
        assertTrue(isConfirmReply("好的，执行！"))
        assertTrue(isConfirmReply("执行吧"))
        assertTrue(isConfirmReply("confirm"))
        assertFalse(isConfirmReply("不确认"))
        assertFalse(isConfirmReply("不要执行"))
        assertFalse(isConfirmReply("今天天气怎么样"))

        assertTrue(isCancelReply("取消"))
        assertTrue(isCancelReply("算了吧"))
        assertTrue(isCancelReply("不要了"))
        assertTrue(isCancelReply("别删了！"))
        assertTrue(isCancelReply("cancel"))
        assertFalse(isCancelReply("确认执行"))
        assertFalse(isCancelReply("今天天气怎么样"))

        var now = 10_000L
        val store = PendingPcConfirmationStore(defaultTtlMs = 120_000L, clockMs = { now })
        val pending = store.put(
            sessionId = "sess_1",
            actionId = "act_abc",
            toolName = "organize_folder",
            summaryZh = "整理桌面 8 个文件",
        )
        assertEquals("act_abc", pending.actionId)
        assertEquals("act_abc", store.getActive("sess_1")?.actionId)
        assertEquals(1, store.listActive().size)

        // Advance past TTL -> automatically expires
        now += 120_000L
        assertNull(store.getActive("sess_1"))
        assertTrue(store.listActive().isEmpty())

        // Put and clearByActionId
        store.put("sess_2", "act_xyz", "trash_files", "移入回收站")
        assertTrue(store.clearByActionId("act_xyz"))
        assertNull(store.getActive("sess_2"))
    }

    @Test
    fun pcPluginClientHandlesCapabilitiesExecuteConfirmationsEventsAndAuthError() {
        val server = MockWebServer()
        // 1. capabilities
        server.enqueue(
            MockResponse().setBody(
                """{
                    "ok": true,
                    "plugin_version": "1.0",
                    "device_name": "DEV-PC",
                    "pc_agent_enabled": true,
                    "pc_agent_allow_public": true,
                    "pc_tools_available": true,
                    "unavailable_reason": "",
                    "allowed_roots": ["C:\\Users\\Me\\Desktop"],
                    "tools": [
                        {"type":"function","function":{"name":"list_workspace_files","description":"List files","parameters":{"type":"object"}}}
                    ]
                }""",
            ),
        )
        // 2. executeTool -> pending_confirmation
        server.enqueue(
            MockResponse().setBody(
                """{
                    "ok": true,
                    "tool_name": "organize_folder",
                    "status": "pending_confirmation",
                    "confirmation_id": "act_99",
                    "summary": "按类型整理桌面 12 个文件",
                    "risk": "high_risk",
                    "expires_in_s": 120
                }""",
            ),
        )
        // 3. approveConfirmation -> 200 ok
        server.enqueue(
            MockResponse().setBody(
                """{"ok": true, "action_id": "act_99", "status": "ok", "result": {"moved": 12}}""",
            ),
        )
        // 4. rejectConfirmation -> 409 expired structured JSON
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"ok": false, "action_id": "act_99", "status": "expired", "message": "操作已过期"}""",
            ),
        )
        // 5. executeTool -> 403 public_edge_locked structured JSON
        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                """{"ok": false, "tool_name": "trash_files", "status": "blocked", "reason": "public_edge_locked"}""",
            ),
        )
        // 6. pollPendingJobEvents
        server.enqueue(
            MockResponse().setBody(
                """{
                    "ok": true,
                    "events": [
                        {"job_id": "job_1", "title": "整理周报", "status": "completed", "summary": "已生成周报.md", "finished_at": "2026-12-12 13:15:00"}
                    ]
                }""",
            ),
        )
        // 7. fetchCapabilities -> 401 unauthorized
        server.enqueue(
            MockResponse().setResponseCode(401).setBody("unauthorized secret-pc-tok"),
        )
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val token = "secret-pc-tok"
            val pcClient = PcPluginClient(OkHttpClient())

            val caps = pcClient.fetchCapabilities(baseUrl, token)
            assertTrue(caps.ok)
            assertEquals("DEV-PC", caps.deviceName)
            assertTrue(caps.pcToolsAvailable)
            assertEquals(1, caps.allowedRoots.size)
            assertEquals(1, caps.toolSchemasJson.size)
            val capReq = server.takeRequest()
            assertEquals("/v1/plugin/capabilities", capReq.path)
            assertEquals("Bearer $token", capReq.getHeader("Authorization"))

            val execRes = pcClient.executeTool(baseUrl, token, "organize_folder", """{"path":"Desktop"}""", "s1")
            assertEquals("pending_confirmation", execRes.getString("status"))
            assertEquals("act_99", execRes.getString("confirmation_id"))
            val execReq = server.takeRequest()
            assertEquals("/v1/plugin/tools/execute", execReq.path)
            val execReqJson = JSONObject(execReq.body.readUtf8())
            assertEquals("organize_folder", execReqJson.getString("tool_name"))
            assertEquals("Desktop", execReqJson.getJSONObject("arguments").getString("path"))
            assertEquals("s1", execReqJson.getString("session_id"))

            val approveRes = pcClient.approveConfirmation(baseUrl, token, "act_99")
            assertTrue(approveRes.getBoolean("ok"))
            assertEquals("/v1/plugin/confirmations/act_99/approve", server.takeRequest().path)

            val rejectRes = pcClient.rejectConfirmation(baseUrl, token, "act_99", reason = "user_said_cancel")
            assertFalse(rejectRes.getBoolean("ok"))
            assertEquals("expired", rejectRes.getString("status"))
            val rejectReq = server.takeRequest()
            assertEquals("/v1/plugin/confirmations/act_99/reject", rejectReq.path)
            assertEquals("user_said_cancel", JSONObject(rejectReq.body.readUtf8()).getString("reason"))

            val blockedRes = pcClient.executeTool(baseUrl, token, "trash_files", "{}", "s1")
            assertFalse(blockedRes.getBoolean("ok"))
            assertEquals("public_edge_locked", blockedRes.getString("reason"))
            server.takeRequest()

            val events = pcClient.pollPendingJobEvents(baseUrl, token)
            assertEquals(1, events.size)
            assertEquals("job_1", events[0].jobId)
            assertEquals("completed", events[0].status)
            assertEquals("已生成周报.md", events[0].summary)
            assertEquals("/v1/plugin/events/pending", server.takeRequest().path)

            // 401 must throw IOException without leaking token
            var authErr: IOException? = null
            try {
                pcClient.fetchCapabilities(baseUrl, token)
            } catch (e: IOException) {
                authErr = e
            }
            assertNotNull(authErr)
            assertFalse("Token must never leak in error", authErr!!.message!!.contains(token))

            // Path-traversal actionId must be rejected locally
            var badIdRejected = false
            try {
                pcClient.approveConfirmation(baseUrl, token, "../admin")
            } catch (_: IllegalArgumentException) {
                badIdRejected = true
            }
            assertTrue(badIdRejected)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun mdnsDiscoveryHelpersFormatUrlsDeduplicateAndNullContextIsSafe() {
        assertEquals("http://192.168.1.25:8765", PcMdnsDiscovery.buildHostUrl("192.168.1.25", 8765))
        assertEquals("http://[fe80::1]:8765", PcMdnsDiscovery.buildHostUrl("fe80::1%wlan0", 8765))

        val deduped = PcMdnsDiscovery.deduplicateHosts(
            listOf(
                DiscoveredPcHost("svc1", "Office-PC", "192.168.1.10", 8765, "http://192.168.1.10:8765"),
                DiscoveredPcHost("svc1-dup", "Office-PC Updated", "192.168.1.10", 8765, "http://192.168.1.10:8765"),
                DiscoveredPcHost("svc2", "Alpha-PC", "192.168.1.20", 8765, "http://192.168.1.20:8765"),
            ),
        )
        assertEquals(2, deduped.size)
        assertEquals("Alpha-PC", deduped[0].displayName)
        assertEquals("Office-PC Updated", deduped[1].displayName)

        // Null context lifecycle must never crash even when stopped twice
        val discovery = PcMdnsDiscovery(context = null)
        discovery.start()
        discovery.stop()
        discovery.stop()
        discovery.clear()
        assertFalse(discovery.scanning.value)
        assertTrue(discovery.hosts.value.isEmpty())
    }

    @Test
    fun syncEngineExchangesDeltaAppliesTombstonesMergesMarkdownAndSyncsPhotosBidirectionally() {
        val repo = SoulMemoryRepository(InMemorySoulDataStore())
        val phoneJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x11, 0x22, 0x33)
        val pcJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0x44, 0x55, 0x66, 0x77)

        // Seed local phone records
        repo.addMemory("用户手机端记忆：门禁卡放玄关", sourceSession = "s1", createdAtMs = 1_000_100L)
        val phoneVisual = repo.addVisualMemory(
            photoBytes = phoneJpeg,
            caption = VisualCaptionInput(title = "书桌钥匙", summary = "银色钥匙放在书桌右上角", objects = listOf("钥匙")),
            capturedAtMs = 1_000_200L,
        )
        repo.upsertTodo(
            TodoRecord(
                id = "todo_tomb_1",
                title = "买牛奶",
                createdAtMs = 1_000_000L,
                updatedAtMs = 1_000_300L,
                deleted = false,
            ),
        )
        repo.putMarkdownDoc(
            MarkdownMemoryMerger.FILE_USER_PROFILE,
            "# 用户画像\n- 称呼：阿明\n\n## 自动沉淀\n- 手机沉淀：喜欢冰美式\n",
            updatedAtMs = 1_000_400L,
        )

        val uploadedPhotoBytes = AtomicReference<ByteArray?>(null)
        val receivedDeltaBody = AtomicReference<JSONObject?>(null)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Authorization") != "Bearer sync-tok-99") {
                    return MockResponse().setResponseCode(401).setBody("unauthorized")
                }
                val path = request.path.orEmpty()
                return when {
                    path == "/v1/sync/delta" && request.method == "POST" -> {
                        receivedDeltaBody.set(JSONObject(request.body.readUtf8()))
                        val responseJson = JSONObject()
                            .put("ok", true)
                            .put("server_time_ms", 2_000_000L)
                            .put("missing_visual_photos", JSONArray().put(phoneVisual.id))
                            .put(
                                "changes",
                                JSONObject()
                                    .put(
                                        "personas",
                                        JSONArray()
                                            .put(
                                                JSONObject()
                                                    .put("id", "pc_legacy_azure")
                                                    .put("name", "PC旧语音角色")
                                                    .put("system_prompt", "测试")
                                                    .put("tts_provider", "azure")
                                                    .put("tts_voice_id", "zh-CN-XiaoxiaoNeural")
                                                    .put("created_at_ms", 1_400_000L)
                                                    .put("updated_at_ms", 1_400_000L)
                                                    .put("deleted", false),
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("id", "pc_mimo_persona")
                                                    .put("name", "PC小米声线角色")
                                                    .put("system_prompt", "测试")
                                                    .put("tts_provider", "mimo")
                                                    .put("tts_voice_id", "冰糖")
                                                    .put("created_at_ms", 1_450_000L)
                                                    .put("updated_at_ms", 1_450_000L)
                                                    .put("deleted", false),
                                            ),
                                    )
                                    .put(
                                        "memories",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("id", "mem_pc_1")
                                                .put("kind", "fact")
                                                .put("content", "电脑端记忆：周三上午十点组会")
                                                .put("tags", JSONArray().put("会议"))
                                                .put("importance", 0.8)
                                                .put("created_at_ms", 1_500_000L)
                                                .put("updated_at_ms", 1_500_000L)
                                                .put("deleted", false),
                                        ),
                                    )
                                    .put(
                                        "visual_memories",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("id", "vis_pc_photo_1")
                                                .put("memory_id", "mem_vis_pc_1")
                                                .put("photo_relpath", "visuals/vis_pc_photo_1.jpg")
                                                .put("title", "电脑端照片")
                                                .put("summary", "白板上的架构草图")
                                                .put("objects", JSONArray().put("白板"))
                                                .put("location_hint", "会议室")
                                                .put("captured_at_ms", 1_600_000L)
                                                .put("updated_at_ms", 1_600_000L)
                                                .put("deleted", false),
                                        ),
                                    )
                                    .put(
                                        "diary_entries",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("id", "diary_pc_1")
                                                .put("date_str", "2026-12-12")
                                                .put("persona_id", "dafeiyu")
                                                .put("title", "大肥鱼的一天")
                                                .put("body", "今天陪主人整理了桌面。")
                                                .put("dream_fragment", "梦见游进冰美式海洋")
                                                .put("photo_ids", JSONArray().put("vis_pc_photo_1"))
                                                .put("created_at_ms", 1_700_000L)
                                                .put("updated_at_ms", 1_700_000L)
                                                .put("deleted", false),
                                        ),
                                    )
                                    .put(
                                        "todos",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("id", "todo_tomb_1")
                                                .put("title", "买牛奶")
                                                .put("status", "open")
                                                .put("updated_at_ms", 1_800_000L)
                                                .put("deleted", true),
                                        ),
                                    )
                                    .put("notes", JSONArray())
                                    .put("reminders", JSONArray())
                                    .put(
                                        "markdown_files",
                                        JSONObject().put(
                                            MarkdownMemoryMerger.FILE_USER_PROFILE,
                                            JSONObject()
                                                .put(
                                                    "content",
                                                    "# 用户画像\n- 称呼：阿明\n\n## 自动沉淀\n- 电脑沉淀：常在晚上写代码\n",
                                                )
                                                .put("updated_at_ms", 1_900_000L),
                                        ),
                                    ),
                            )
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(responseJson.toString())
                    }
                    path == "/v1/sync/visuals/${phoneVisual.id}/photo" && request.method == "POST" -> {
                        uploadedPhotoBytes.set(request.body.readByteArray())
                        MockResponse().setBody("""{"ok": true, "visual_id": "${phoneVisual.id}", "bytes": ${phoneJpeg.size}}""")
                    }
                    path == "/v1/sync/visuals/vis_pc_photo_1/photo" && request.method == "GET" -> {
                        MockResponse()
                            .setHeader("Content-Type", "image/jpeg")
                            .setBody(Buffer().write(pcJpeg))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val engine = SyncEngine(OkHttpClient(), repo, deviceId = "android-test-1")

            val outcome = engine.syncOnce(baseUrl, "sync-tok-99", sinceMs = 0L)
            assertTrue("Expected sync ok, got error=${outcome.error}", outcome.ok)
            assertEquals(2_000_000L, outcome.serverTimeMs)
            assertTrue("Expected local items uploaded", outcome.uploadedCount >= 4)
            assertTrue("Expected server items applied", outcome.downloadedCount >= 5)
            assertEquals(2, outcome.photosSynced)

            // Verify outgoing delta payload structure has all 8 keys
            val sent = receivedDeltaBody.get()!!
            assertEquals("android-test-1", sent.getString("device_id"))
            val sentChanges = sent.getJSONObject("changes")
            for (k in listOf("personas", "memories", "visual_memories", "diary_entries", "todos", "notes", "reminders", "markdown_files")) {
                assertTrue("Missing key $k in outgoing delta", sentChanges.has(k))
            }

            // Verify server records applied locally (including legacy Azure persona normalization & MiMo preservation)
            assertNotNull(repo.getMemory("mem_pc_1"))
            assertNotNull(repo.getDiaryEntry("diary_pc_1"))
            assertNotNull(repo.getVisualMemory("vis_pc_photo_1"))
            val legacyPersona = repo.getPersona("pc_legacy_azure")
            assertNotNull(legacyPersona)
            assertNull(legacyPersona!!.ttsProvider)
            assertEquals("", legacyPersona.ttsVoiceId)
            val mimoPersona = repo.getPersona("pc_mimo_persona")
            assertNotNull(mimoPersona)
            assertEquals("mimo", mimoPersona!!.ttsProvider)
            assertEquals("冰糖", mimoPersona.ttsVoiceId)

            // Verify tombstone deleted `todo_tomb_1`
            assertTrue(repo.listTodos(includeCompleted = true).none { it.id == "todo_tomb_1" })

            // Verify Markdown `## 自动沉淀` union merge preserved BOTH phone and PC bullets
            val mergedMd = repo.getMarkdownDoc(MarkdownMemoryMerger.FILE_USER_PROFILE).content
            assertTrue("Phone auto bullet must be preserved", mergedMd.contains("手机沉淀：喜欢冰美式"))
            assertTrue("PC auto bullet must be merged", mergedMd.contains("电脑沉淀：常在晚上写代码"))

            // Verify bidirectional visual photo sync
            val rawMultipart = uploadedPhotoBytes.get()
            assertNotNull("Expected phone photo upload", rawMultipart)
            assertTrue(String(rawMultipart!!, Charsets.ISO_8859_1).contains("name=\"image\""))
            assertArrayEquals(pcJpeg, repo.getVisualPhotoBytes("vis_pc_photo_1"))

            // Verify observable StateFlow status
            val st = engine.status.value
            assertFalse(st.syncing)
            assertEquals(2_000_000L, st.lastSyncMs)
            assertEquals("", st.lastError)
            assertEquals(2, st.lastPhotosSynced)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun syncEngineGuardsConcurrentOverlapAndScrubsAuthErrors() {
        val repo = SoulMemoryRepository(InMemorySoulDataStore())
        val serverStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Authorization") == "Bearer bad-secret-tok") {
                    return MockResponse().setResponseCode(401).setBody("bad token bad-secret-tok")
                }
                serverStarted.countDown()
                allowFinish.await(2, TimeUnit.SECONDS)
                return MockResponse().setBody("""{"ok": true, "server_time_ms": 3000000, "changes": {}, "missing_visual_photos": []}""")
            }
        }
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val engine = SyncEngine(OkHttpClient(), repo, deviceId = "dev-2")

            // 1. Auth error scrubs token
            val authFail = engine.syncOnce(baseUrl, "bad-secret-tok", 0L)
            assertFalse(authFail.ok)
            assertFalse(authFail.error.contains("bad-secret-tok"))
            assertFalse(engine.status.value.lastError.contains("bad-secret-tok"))

            // 2. Concurrent overlap guard
            val firstOutcome = AtomicReference<wtf.mahdi.glassesconnect.soul.pc.SyncOutcome?>()
            val worker = Thread {
                firstOutcome.set(engine.syncOnce(baseUrl, "good-tok", 0L))
            }
            worker.start()
            assertTrue(serverStarted.await(2, TimeUnit.SECONDS))

            val overlap = engine.syncOnce(baseUrl, "good-tok", 0L)
            assertFalse(overlap.ok)
            assertTrue(overlap.error.contains("正在进行"))

            allowFinish.countDown()
            worker.join(3_000)
            assertTrue(firstOutcome.get()?.ok == true)
            assertFalse(engine.status.value.syncing)
        } finally {
            server.shutdown()
        }
    }
}
