package wtf.mahdi.glassesconnect.soul

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.ai.PcmPlayer
import wtf.mahdi.glassesconnect.soul.tts.BreezeBlueTtsProvider
import wtf.mahdi.glassesconnect.soul.tts.CustomHttpTtsProvider
import wtf.mahdi.glassesconnect.soul.tts.Ipv4FirstDns
import wtf.mahdi.glassesconnect.soul.tts.MimoTtsProvider
import wtf.mahdi.glassesconnect.soul.tts.OddBytePcmAligner
import wtf.mahdi.glassesconnect.soul.tts.OrderedStreamingPcmTts
import wtf.mahdi.glassesconnect.soul.tts.OrderedStreamingTts
import wtf.mahdi.glassesconnect.soul.tts.PersonaTtsOverride
import wtf.mahdi.glassesconnect.soul.tts.SentenceBuffer
import wtf.mahdi.glassesconnect.soul.tts.StreamingPcmTtsProvider
import wtf.mahdi.glassesconnect.soul.tts.TtsAudio
import wtf.mahdi.glassesconnect.soul.tts.TtsProvider
import wtf.mahdi.glassesconnect.soul.tts.TtsProviderFactory
import wtf.mahdi.glassesconnect.soul.tts.TtsStreamSummary
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TtsProvidersTest {

    private fun mimoSse(vararg audioChunks: ByteArray): String = buildString {
        for (chunk in audioChunks) {
            val b64 = chunk.toByteString().base64()
            append("data: ")
            append("""{"choices":[{"delta":{"audio":{"data":"$b64"}}}]}""")
            append("\n\n")
        }
        append("data: [DONE]\n\n")
    }

    @Test
    fun mimoPresetStreamsPcm16WithOddByteCarryAlignmentAndSynthesizesSingleClip() {
        val server = MockWebServer()
        // Odd-length PCM chunks: 3 bytes + 3 bytes + 2 bytes = 8 bytes total (4 16-bit samples)
        val c1 = byteArrayOf(0x01, 0x02, 0x03)
        val c2 = byteArrayOf(0x04, 0x05, 0x06)
        val c3 = byteArrayOf(0x07, 0x08)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(mimoSse(c1, c2, c3)),
        )
        // Single-clip MP3 synthesis
        val wav = wtf.mahdi.glassesconnect.ai.WavEncoder.pcmToWav(byteArrayOf(0, 0, 1, 0),
            sampleRate = 24000, channels = 1, bitsPerSample = 16)
        val encoded = java.util.Base64.getEncoder().encodeToString(wav)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"audio":{"data":"$encoded"}}}]}"""))
        server.start()
        try {
            val provider = MimoTtsProvider(
                client = OkHttpClient(),
                apiKey = "mimo-secret-token",
                voice = "冰糖",
                rate = "+5%",
                emotionDrivesTts = true,
                endpoint = server.url("/v1/chat/completions").toString(),
            )
            assertEquals(24_000, provider.pcmSampleRateHz)

            val receivedChunks = mutableListOf<ByteArray>()
            val summary = provider.synthesizePcmStream(
                text = "早安呀，今天也加油！",
                toneHint = "语气轻快带点小得意",
                onPcmChunk = { receivedChunks.add(it) },
                cancelSignal = AtomicBoolean(false),
            )

            assertFalse(summary.cancelled)
            assertEquals("mimo", summary.provider)
            assertEquals(24_000, summary.sampleRateHz)
            assertEquals(8L, summary.totalBytes)
            assertEquals(3, receivedChunks.size)
            // Every delivered chunk MUST be even-byte aligned!
            assertArrayEquals(byteArrayOf(0x01, 0x02), receivedChunks[0])
            assertArrayEquals(byteArrayOf(0x03, 0x04, 0x05, 0x06), receivedChunks[1])
            assertArrayEquals(byteArrayOf(0x07, 0x08), receivedChunks[2])

            val req1 = server.takeRequest()
            assertEquals("/v1/chat/completions", req1.path)
            assertEquals("Bearer mimo-secret-token", req1.getHeader("Authorization"))
            val body1 = JSONObject(req1.body.readUtf8())
            assertEquals(MimoTtsProvider.MODEL_PRESET, body1.getString("model"))
            assertTrue(body1.getBoolean("stream"))
            val audioObj = body1.getJSONObject("audio")
            assertEquals("pcm16", audioObj.getString("format"))
            assertEquals("冰糖", audioObj.getString("voice"))
            val messages = body1.getJSONArray("messages")
            assertEquals("user", messages.getJSONObject(0).getString("role"))
            assertEquals("语速调整为 +5%；语气轻快带点小得意", messages.getJSONObject(0).getString("content"))
            assertEquals("assistant", messages.getJSONObject(1).getString("role"))
            assertEquals("早安呀，今天也加油！", messages.getJSONObject(1).getString("content"))

            // A single WAV avoids per-fragment encoder delay.
            val clip = provider.synthesize("试听一下声音", toneHint = "语气温柔")
            assertEquals("audio/wav", clip.mimeType)
            assertEquals("mimo", clip.provider)
            assertArrayEquals(wav, clip.bytes)
            val body2 = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse(body2.getBoolean("stream"))
            assertEquals("wav", body2.getJSONObject("audio").getString("format"))
            assertEquals("冰糖", body2.getJSONObject("audio").getString("voice"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun mimoDefaultSendsOfficialVoiceWithLiveToneAndScrubsSecrets() {
        val server = MockWebServer()
        val pcmChunk = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(mimoSse(pcmChunk)),
        )
        // HTTP 401 containing the API key (must not echo body at all)
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"invalid bearer mimo-top-secret-999"}}"""),
        )
        // HTTP 500 containing the API key (must scrub body snippet with ***)
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("""{"error":"upstream failed for mimo-top-secret-999"}"""),
        )
        // SSE error event containing the API key
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"error\":{\"message\":\"quota exceeded for mimo-top-secret-999\"}}\n\n"),
        )
        server.start()
        try {
            val provider = MimoTtsProvider(
                client = OkHttpClient(),
                apiKey = "mimo-top-secret-999",
                emotionDrivesTts = true,
                endpoint = server.url("/v1/chat/completions").toString(),
            )
            assertTrue(provider.supportsPcmStreaming)

            val received = mutableListOf<ByteArray>()
            provider.synthesizePcmStream(
                text = "你好呀！",
                toneHint = "轻快活泼",
                onPcmChunk = { received.add(it) },
                cancelSignal = AtomicBoolean(false),
            )
            assertEquals(1, received.size)
            assertArrayEquals(pcmChunk, received[0])

            val req = server.takeRequest()
            val body = JSONObject(req.body.readUtf8())
            assertEquals("mimo-v2.5-tts", body.getString("model"))
            val audioObj = body.getJSONObject("audio")
            assertEquals("pcm16", audioObj.getString("format"))
            assertEquals("mimo_default", audioObj.getString("voice"))
            val userPrompt = body.getJSONArray("messages").getJSONObject(0).getString("content")
            assertEquals("轻快活泼", userPrompt)

            // HTTP 401 must never leak API key and returns clean auth failure
            var err401: IOException? = null
            try {
                provider.synthesizePcmStream("测试401", onPcmChunk = {}, cancelSignal = AtomicBoolean(false))
            } catch (e: IOException) {
                err401 = e
            }
            assertTrue(err401 != null)
            assertFalse("API key must never leak in 401 error", err401!!.message!!.contains("mimo-top-secret-999"))
            assertTrue(err401.message!!.contains("401"))

            // HTTP 500 must scrub API key from response body snippet
            var err500: IOException? = null
            try {
                provider.synthesizePcmStream("测试500", onPcmChunk = {}, cancelSignal = AtomicBoolean(false))
            } catch (e: IOException) {
                err500 = e
            }
            assertTrue(err500 != null)
            assertFalse("API key must never leak in 500 error", err500!!.message!!.contains("mimo-top-secret-999"))
            assertTrue(err500.message!!.contains("***"))

            // SSE error payload must also scrub API key
            var errSse: IOException? = null
            try {
                provider.synthesizePcmStream("测试SSE错误", onPcmChunk = {}, cancelSignal = AtomicBoolean(false))
            } catch (e: IOException) {
                errSse = e
            }
            assertTrue(errSse != null)
            assertFalse("API key must never leak in SSE error", errSse!!.message!!.contains("mimo-top-secret-999"))
            assertTrue(errSse.message!!.contains("***"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun mimoMidStreamCancellationHaltsImmediatelyWithoutFurtherChunks() {
        val server = MockWebServer()
        val c1 = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val c2 = byteArrayOf(0x05, 0x06, 0x07, 0x08)
        val c3 = byteArrayOf(0x09, 0x0A, 0x0B, 0x0C)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(mimoSse(c1, c2, c3)),
        )
        server.start()
        try {
            val provider = MimoTtsProvider(
                client = OkHttpClient(),
                apiKey = "mimo-key",
                endpoint = server.url("/v1/chat/completions").toString(),
            )
            val cancel = AtomicBoolean(false)
            val received = mutableListOf<ByteArray>()
            val summary = provider.synthesizePcmStream(
                text = "这是一段会被立即打断的测试语音。",
                onPcmChunk = { chunk ->
                    received.add(chunk)
                    // Trigger immediate barge-in cancellation on first chunk
                    cancel.set(true)
                },
                cancelSignal = cancel,
            )
            assertTrue("Expected cancelled summary after barge-in", summary.cancelled)
            assertEquals("No further chunks may be delivered after cancelSignal=true", 1, received.size)
            assertArrayEquals(c1, received[0])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun orderedStreamingPcmTtsEmitsSentence0ImmediatelyWhilePrefetchingSentence1InOrder() {
        val s0FirstChunkDelivered = CountDownLatch(1)
        val allowS0Finish = CountDownLatch(1)
        val s1Started = CountDownLatch(1)
        val emittedLog = CopyOnWriteArrayList<String>()

        val fakeStreamingProvider = object : StreamingPcmTtsProvider {
            override val name = "fake_mimo"
            override val pcmSampleRateHz = 24_000
            override fun synthesize(text: String, toneHint: String): TtsAudio =
                TtsAudio(text.toByteArray(), "audio/wav", 5L, name)

            override fun synthesizePcmStream(
                text: String,
                toneHint: String,
                onPcmChunk: (ByteArray) -> Unit,
                cancelSignal: AtomicBoolean,
            ): TtsStreamSummary {
                return if (text == "第一句。") {
                    onPcmChunk("S0-A".toByteArray())
                    // Wait until consumer actually receives S0-A and S1 has already prefetched!
                    allowS0Finish.await(2_000, TimeUnit.MILLISECONDS)
                    onPcmChunk("S0-B".toByteArray())
                    TtsStreamSummary(name, pcmSampleRateHz, 8L, 2, 5L, 20L, cancelled = false)
                } else {
                    s1Started.countDown()
                    // S1 finishes quickly while S0 is still streaming -> must wait in FIFO queue without overlapping!
                    onPcmChunk("S1-A".toByteArray())
                    onPcmChunk("S1-B".toByteArray())
                    TtsStreamSummary(name, pcmSampleRateHz, 8L, 2, 2L, 5L, cancelled = false)
                }
            }
        }

        val ordered = OrderedStreamingPcmTts(fakeStreamingProvider, maxConcurrency = 2)
        assertEquals(0, ordered.submit("第一句。"))
        assertEquals(1, ordered.submit("第二句。"))
        ordered.finish()

        val doneSeqs = CopyOnWriteArrayList<Int>()
        val drainThread = Thread {
            ordered.drainOrdered(
                onPcmChunk = { rate, bytes ->
                    assertEquals(24_000, rate)
                    val tag = String(bytes)
                    emittedLog.add(tag)
                    if (tag == "S0-A") {
                        s0FirstChunkDelivered.countDown()
                    }
                },
                onSentenceDone = { seq, _, _ -> doneSeqs.add(seq) },
            )
        }
        drainThread.start()

        // S0-A must arrive live BEFORE S0 finishes!
        assertTrue("Sentence 0 first chunk must stream immediately", s0FirstChunkDelivered.await(2, TimeUnit.SECONDS))
        // S1 must also have started prefetching concurrently
        assertTrue("Sentence 1 should prefetch concurrently", s1Started.await(2, TimeUnit.SECONDS))
        // Still NO S1 chunks emitted before S0 finishes
        assertEquals(listOf("S0-A"), emittedLog.toList())

        // Release S0 -> S0-B emits, then prefetched S1-A and S1-B emit in strict order!
        allowS0Finish.countDown()
        drainThread.join(3_000)

        assertEquals(listOf("S0-A", "S0-B", "S1-A", "S1-B"), emittedLog.toList())
        assertEquals(listOf(0, 1), doneSeqs.toList())
    }

    @Test
    fun pcmPlayerPureJvmHelpersAlignOddBytesAndCountPartialWritesAccurately() {
        // OddBytePcmAligner and PcmPlayer.alignOddPcmBytes
        val aligner = OddBytePcmAligner()
        assertArrayEquals(byteArrayOf(1, 2), aligner.align(byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(3, 4), aligner.align(byteArrayOf(4)))
        assertArrayEquals(byteArrayOf(), aligner.align(byteArrayOf(5)))
        assertArrayEquals(byteArrayOf(5, 6), aligner.align(byteArrayOf(6)))

        val (even1, carry1) = PcmPlayer.alignOddPcmBytes(null, byteArrayOf(10, 11, 12))
        assertArrayEquals(byteArrayOf(10, 11), even1)
        assertEquals(12.toByte(), carry1)
        val (even2, carry2) = PcmPlayer.alignOddPcmBytes(carry1, byteArrayOf(13, 14, 15))
        assertArrayEquals(byteArrayOf(12, 13, 14, 15), even2)
        assertNull(carry2)

        // PcmPlayer.writeAllPcmBytes handles partial writes cleanly and reports accurate frame count
        val payload = ByteArray(10) { it.toByte() }
        val writtenSegments = mutableListOf<Int>()
        val outcome = PcmPlayer.writeAllPcmBytes(
            bytes = payload,
            isCancelled = { false },
            writer = { _, _, remaining ->
                val chunk = minOf(4, remaining)
                writtenSegments.add(chunk)
                chunk
            },
        )
        assertEquals(0, outcome.errorCode)
        assertEquals(10L, outcome.bytesWritten)
        assertEquals(5L, outcome.framesWritten)
        assertEquals(listOf(4, 4, 2), writtenSegments)

        // Cancellation stops loop immediately without further writes
        var cancelFlag = false
        val cancelledOutcome = PcmPlayer.writeAllPcmBytes(
            bytes = payload,
            isCancelled = { cancelFlag },
            writer = { _, _, _ ->
                cancelFlag = true
                4
            },
        )
        assertEquals(4L, cancelledOutcome.bytesWritten)
        assertEquals(2L, cancelledOutcome.framesWritten)
        assertEquals(0, cancelledOutcome.errorCode)
    }

    @Test
    fun breezeBlueSendsHeaderMergesToneHintAndValidatesAudioContentType() {
        val server = MockWebServer()
        val fakeMp3 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 0x03, 0x00)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "audio/mp3")
                .setBody(Buffer().write(fakeMp3)),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "audio/mp3")
                .setBody(Buffer().write(fakeMp3)),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"bad voice bb-secret-key"}"""),
        )
        server.start()
        try {
            val provider = BreezeBlueTtsProvider(
                client = OkHttpClient(),
                apiKey = "bb-secret-key",
                voiceId = "voc/special voice",
                modelId = "breeze-tts-2",
                languageCode = "zh",
                baseInstructions = "语速自然",
                personaInstructions = "带点大肥鱼俏皮",
                emotionDrivesTts = true,
                baseUrl = server.url("/v1/text-to-speech").toString(),
            )

            val audio = provider.synthesize("早安呀！", toneHint = "语气轻快带点小得意")
            assertEquals("audio/mpeg", audio.mimeType)
            assertEquals("breezeblue", audio.provider)
            assertArrayEquals(fakeMp3, audio.bytes)

            val req = server.takeRequest()
            assertEquals("/v1/text-to-speech/voc%2Fspecial%20voice?output_format=mp3", req.path)
            assertEquals("bb-secret-key", req.getHeader("xi-api-key"))
            val body = JSONObject(req.body.readUtf8())
            assertEquals("早安呀！", body.getString("text"))
            assertEquals("breeze-tts-2", body.getString("model_id"))
            assertEquals("zh", body.getString("language_code"))
            assertEquals("语速自然；带点大肥鱼俏皮；语气轻快带点小得意", body.getString("instructions"))

            // When emotionDrivesTts = false, dynamic toneHint is NOT appended
            val noEmotionProvider = BreezeBlueTtsProvider(
                client = OkHttpClient(),
                apiKey = "bb-secret-key",
                voiceId = "voc_plain",
                baseInstructions = "语速自然",
                emotionDrivesTts = false,
                baseUrl = server.url("/v1/text-to-speech").toString(),
            )
            noEmotionProvider.synthesize("晚安。", toneHint = "语气微困")
            val bodyNoEmotion = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("语速自然", bodyNoEmotion.getString("instructions"))

            // Non-audio content-type must throw and scrub apiKey
            var err: IOException? = null
            try {
                provider.synthesize("测试")
            } catch (e: IOException) {
                err = e
            }
            assertTrue(err != null)
            assertFalse(err!!.message!!.contains("bb-secret-key"))
            assertTrue(err.message!!.contains("***"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun customHttpSupportsAllFormatsExtraJsonAndMagicByteMimeDetection() {
        val server = MockWebServer()
        val wavMagic = "RIFF\u0024\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.US_ASCII)
        val mp3Magic = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 0x04)

        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(mp3Magic)),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(wavMagic)),
        )
        server.start()
        try {
            val openai = CustomHttpTtsProvider(
                client = OkHttpClient(),
                url = server.url("/v1").toString().trimEnd('/'),
                format = CustomTtsFormat.OPENAI_SPEECH,
                apiKey = "custom-tok",
                model = "tts-1",
                voice = "nova",
                extraJson = """{"speed":1.15}""",
            )
            val res1 = openai.synthesize("你好世界")
            assertEquals("audio/mpeg", res1.mimeType)
            val req1 = server.takeRequest()
            assertEquals("/v1/audio/speech", req1.path)
            assertEquals("Bearer custom-tok", req1.getHeader("Authorization"))
            val body1 = JSONObject(req1.body.readUtf8())
            assertEquals("tts-1", body1.getString("model"))
            assertEquals("nova", body1.getString("voice"))
            assertEquals("你好世界", body1.getString("input"))
            assertEquals(1.15, body1.getDouble("speed"), 0.001)

            val sovits = CustomHttpTtsProvider(
                client = OkHttpClient(),
                url = server.url("/tts").toString(),
                format = CustomTtsFormat.GPTSOVITS,
                refAudio = "/ref/fish.wav",
            )
            val res2 = sovits.synthesize("测试一下")
            assertEquals("audio/wav", res2.mimeType)
            val body2 = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("/ref/fish.wav", body2.getString("ref_audio_path"))
            assertEquals("测试一下", body2.getString("text"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun mimoUsesOfficialVoicesForPreviewAndConversationAndIgnoresOldPrompts() {
        val settings = SoulSettings(ttsProvider = SoulTtsProvider.MIMO, mimoApiKey = "test")
        val client = OkHttpClient()
        fun voice(override: PersonaTtsOverride?) = TtsProviderFactory.create(settings, client, override) as MimoTtsProvider
        assertTrue(voice(null).supportsPcmStreaming)
        val official = voice(PersonaTtsOverride(SoulTtsProvider.MIMO, "苏打", "+5%", "温柔"))
        assertTrue(official.supportsPcmStreaming)
        assertTrue(official.buildUserPrompt("").contains("+5%"))
        assertFalse(official.buildUserPrompt("").contains("温柔"))
        fun name(provider: MimoTtsProvider, format: String) =
            provider.buildRequestPayload("你好", "", format).getJSONObject("audio").getString("voice")
        val stale = voice(PersonaTtsOverride(SoulTtsProvider.MIMO, "自定义", "自由描述", "旧提示词"))
        for (format in listOf("pcm16", "wav")) {
            assertEquals("mimo_default", name(voice(null), format))
            assertEquals("mimo_default", name(stale, format))
            assertEquals("苏打", name(official, format))
        }
        assertEquals(voice(null).buildUserPrompt(""), stale.buildUserPrompt(""))
    }

    @Test
    fun factoryCreatesMimoAndAppliesPersonaOverrideCorrectly() {
        val mimoSettings = SoulSettings(
            ttsProvider = SoulTtsProvider.MIMO,
            mimoApiKey = "mimo-key-1",
            mimoVoice = "冰糖",
            mimoStreamingPcm = true,
        )
        val mimoCreated = TtsProviderFactory.create(
            settings = mimoSettings,
            client = OkHttpClient(),
            personaOverride = PersonaTtsOverride(
                provider = SoulTtsProvider.MIMO,
                voiceId = "茉莉",
                instructions = "温柔软萌",
            ),
            context = null,
            fallbackToAndroidOnMissingConfig = false,
        )
        assertTrue(mimoCreated is MimoTtsProvider)
        val mimoProvider = mimoCreated as MimoTtsProvider
        assertTrue(mimoProvider.supportsPcmStreaming)
        assertEquals(
            "茉莉",
            mimoProvider.buildRequestPayload("你好", "", "pcm16").getJSONObject("audio").getString("voice"),
        )

        val settings = SoulSettings(
            ttsProvider = SoulTtsProvider.ANDROID_TTS,
            breezeBlueApiKey = "bb-key",
            breezeBlueVoiceId = "default_voice",
        )
        val created = TtsProviderFactory.create(
            settings = settings,
            client = OkHttpClient(),
            personaOverride = PersonaTtsOverride(
                provider = SoulTtsProvider.BREEZEBLUE,
                voiceId = "voc_dafeiyu_override",
                instructions = "软萌俏皮",
            ),
            context = null,
            fallbackToAndroidOnMissingConfig = false,
        )
        assertTrue(created is BreezeBlueTtsProvider)
        assertTrue((created as BreezeBlueTtsProvider).endpoint.contains("voc_dafeiyu_override"))
    }

    @Test
    fun sentenceBufferSplitsChineseEnglishAndPreservesDecimalsAndDomains() {
        val buf = SentenceBuffer(minVisibleChars = 2, enableSoftSplit = true, softSplitThreshold = 30, softMinChars = 12)
        val out = mutableListOf<String>()
        out.addAll(buf.push("圆周率大约是 3."))
        assertTrue("Must not split on pending decimal", out.isEmpty())
        out.addAll(buf.push("14，网站是 example.com。第二句来啦！"))
        assertEquals(listOf("圆周率大约是 3.14，网站是 example.com。", "第二句来啦！"), out)

        val longClause = buf.push("今天一共消耗了 1,000 个 token，并且大肥鱼帮我整理好了所有待办事项和提醒清单，现在非常清爽")
        assertTrue("Expected soft split on long clause", longClause.isNotEmpty())
        val tail = buf.flush()
        assertTrue(tail.isNotEmpty())
    }

    @Test
    fun orderedStreamingTtsSynthesizesConcurrentlyAndDeliversStrictlyInOrder() {
        val activeCount = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val bothRunningLatch = CountDownLatch(2)

        val slowFirstProvider = object : TtsProvider {
            override val name = "fake"
            override fun synthesize(text: String, toneHint: String): TtsAudio {
                val cur = activeCount.incrementAndGet()
                maxObservedConcurrency.updateAndGet { prev -> maxOf(prev, cur) }
                bothRunningLatch.countDown()
                try {
                    if (text == "第一句。") {
                        bothRunningLatch.await(1_000, TimeUnit.MILLISECONDS)
                        Thread.sleep(80)
                    } else {
                        Thread.sleep(10)
                    }
                    return TtsAudio(text.toByteArray(), "audio/mpeg", 10L, name)
                } finally {
                    activeCount.decrementAndGet()
                }
            }
        }

        val streaming = OrderedStreamingTts(slowFirstProvider, maxConcurrency = 2)
        assertEquals(0, streaming.submit("第一句。"))
        assertEquals(1, streaming.submit("第二句。"))
        assertEquals(2, streaming.submit("第三句。"))

        val chunks = streaming.collectAll()
        assertEquals(listOf(0, 1, 2), chunks.map { it.seq })
        assertEquals(listOf("第一句。", "第二句。", "第三句。"), chunks.map { it.text })
        assertTrue("Expected concurrent 2-worker overlap", maxObservedConcurrency.get() >= 2)
    }

    @Test
    fun ipv4FirstDnsPrioritizesIpv4WhilePreservingIpv6OnlyHosts() {
        val v6a = InetAddress.getByName("2606:4700:3037::ac43:9f82")
        val v6b = InetAddress.getByName("2606:4700:3037::6815:2922")
        val v4a = InetAddress.getByName("172.67.159.130")
        val v4b = InetAddress.getByName("104.21.41.34")

        val sorted = Ipv4FirstDns.sortIpv4First(listOf(v6a, v6b, v4a, v4b))
        assertEquals(listOf(v4a, v4b, v6a, v6b), sorted)

        val ipv6Only = Ipv4FirstDns.sortIpv4First(listOf(v6a, v6b))
        assertEquals(listOf(v6a, v6b), ipv6Only)
    }

    @Test
    fun customHttpTtsReusesSameOriginKeyWithoutCrossHostLeak() {
        val sameHostSettings = SoulSettings(
            asrBaseUrl = "https://api.siliconflow.cn/v1",
            asrApiKey = "sk-sf-shared",
            llmBaseUrl = "https://api.deepseek.com/v1",
            llmApiKey = "sk-ds-secret",
            ttsProvider = SoulTtsProvider.CUSTOM_HTTP,
            customTtsUrl = "https://api.siliconflow.cn/v1/audio/speech",
            customTtsApiKey = "",
        )
        assertEquals("sk-sf-shared", TtsProviderFactory.resolveCustomTtsApiKey(sameHostSettings))

        val crossHostSettings = sameHostSettings.copy(
            customTtsUrl = "https://tts.thirdparty.example/v1/audio/speech",
            customTtsApiKey = "",
        )
        assertEquals("", TtsProviderFactory.resolveCustomTtsApiKey(crossHostSettings))

        val explicitKeySettings = sameHostSettings.copy(customTtsApiKey = "sk-explicit")
        assertEquals("sk-explicit", TtsProviderFactory.resolveCustomTtsApiKey(explicitKeySettings))
    }

    @Test
    fun remoteMinVisibleCharsAvoidsSplittingShortInterjections() {
        val buf = SentenceBuffer(minVisibleChars = 8, enableSoftSplit = true, softSplitThreshold = 38)
        val mid = buf.push("晚上好呀！不过现在是下午两点多的午后。")
        assertEquals(listOf("晚上好呀！不过现在是下午两点多的午后。"), mid)
    }
}
