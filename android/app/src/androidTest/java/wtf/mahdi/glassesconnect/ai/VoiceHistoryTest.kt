package wtf.mahdi.glassesconnect.ai

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import wtf.mahdi.glassesconnect.protocol.GlassesCommands
import wtf.mahdi.glassesconnect.soul.*
import wtf.mahdi.glassesconnect.soul.asr.OpenAiCompatAsrProvider
import wtf.mahdi.glassesconnect.soul.emotion.*
import wtf.mahdi.glassesconnect.soul.llm.OpenAiCompatClient
import wtf.mahdi.glassesconnect.soul.memory.*
import wtf.mahdi.glassesconnect.soul.pc.*
import wtf.mahdi.glassesconnect.soul.tools.PhoneToolbox
import wtf.mahdi.glassesconnect.soul.tts.*
import wtf.mahdi.glassesconnect.soul.usage.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Real assistant, history and Android audio queues. Only the glasses and network are simulated. */
class VoiceHistoryTest {
    @Test fun pcmAnswerSurvivesPlayback() = checkHistory(pcm = true)
    @Test fun clipAnswerSurvivesStop() = checkHistory(pcm = false, interrupt = true)
    @Test fun followUpDoesNotDuplicateAnswer() = checkHistory(pcm = true, continuous = true)
    @Test fun cameraReplySurvivesDisconnect() = checkHistory(pcm = true, photo = true)

    private fun checkHistory(
        pcm: Boolean, interrupt: Boolean = false, continuous: Boolean = false, photo: Boolean = false,
    ) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("voice-history", ".json", cache)
        val history = AiHistory(file)
        val speaking = CountDownLatch(1)
        val saved = CountDownLatch(1)
        val followUp = CountDownLatch(1)
        val idle = CountDownLatch(1)
        val phase = AtomicReference("")
        val draftAtSave = AtomicReference<StreamingChatDraft?>()
        val image = if (photo) File.createTempFile("camera", ".jpg", cache) else null
        val question = if (photo) "看看这张照片" else "今天给我打打气"
        val settings = SoulSettings(
            asrBaseUrl = "https://example.invalid/v1", asrApiKey = "test",
            llmBaseUrl = "https://example.invalid/v1", llmApiKey = "test",
            llmSupportsVision = true, memoryEnabled = false, ttsProvider = SoulTtsProvider.MIMO, mimoApiKey = "test",
        )
        lateinit var assistant: AiAssistant
        assistant = AiAssistant(
            settings = { AiSettings(uploadCueEnabled = false, continuousChatEnabled = continuous) },
            sendToGlasses = { if (it.contentEquals(GlassesCommands.translateRecord(true))) followUp.countDown() },
            log = { Log.i("VoiceHistory", it) },
            onState = {
                phase.set(it)
                if (it == "Speaking") speaking.countDown()
                if (it == "Idle") idle.countDown()
            },
            onTurn = {
                draftAtSave.set(assistant.streamingDraft.value)
                history.add(it)
                saved.countDown()
            },
            cacheDir = cache, soulSettings = { settings }, standaloneBrain = brain(settings, pcm),
        )
        try {
            if (image != null) {
                assistant.askGlassesCamera(question)
                assistant.onImage(byteArrayOf(42), image)
            } else {
                assistant.onWake(2)
                assistant.onVoice(ByteArray(12 + 57 * 10).also { packet ->
                    packet[1] = 2
                    packet[5] = 1
                    repeat(10) { packet[12 + it * 57] = 0xad.toByte() }
                })
                assistant.onStopCapture()
            }
            assertTrue("Playback never started: ${history.turns.value}", speaking.await(8, TimeUnit.SECONDS))
            assertTrue("Reply missing during playback", saved.await(1200, TimeUnit.MILLISECONDS))
            assertEquals("Speaking", phase.get())
            val turn = history.turns.value.single()
            assertEquals(turn.time, draftAtSave.get()?.startedAtMs)
            assertEquals(question, draftAtSave.get()?.userText)
            assertEquals(question, turn.question)
            assertEquals(image?.absolutePath, turn.photo)
            assertEquals("今天也要加油哦！", turn.answer)
            if (continuous) assertTrue(followUp.await(8, TimeUnit.SECONDS))
            if (continuous || interrupt) assistant.stop()
            if (photo) assistant.onDisconnected()
            assertTrue(idle.await(8, TimeUnit.SECONDS))
            assertNull(assistant.streamingDraft.value)
            assertEquals(listOf(turn), AiHistory(file).turns.value)
        } finally {
            assistant.stop()
            idle.await(2, TimeUnit.SECONDS)
            assistant.close()
            file.delete()
            image?.delete()
        }
    }

    private fun brain(settings: SoulSettings, pcm: Boolean): StandaloneBrain {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = if (chain.request().url.encodedPath.endsWith("/audio/transcriptions")) {
                """{"text":"今天给我打打气"}"""
            } else {
                """{"choices":[{"message":{"role":"assistant","content":"今天也要加油哦！"},"finish_reason":"stop"}]}"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Content-Type", "application/json")
                .body(body.toResponseBody()).build()
        }.build()
        val repo = SoulMemoryRepository(InMemorySoulDataStore())
        val usage = UsageLedger(InMemoryUsageStore(), tokensPerRiceBowlProvider = { 10_000 })
        val balance = BalanceChecker(http)
        val consolidator = NightlyConsolidator(repo)
        val tts = object : StreamingPcmTtsProvider {
            override val name = "test"
            override val pcmSampleRateHz = 16_000
            override val supportsPcmStreaming = pcm
            private val silence = ByteArray(pcmSampleRateHz * 2 * 3)
            override fun synthesize(text: String, toneHint: String) =
                TtsAudio(WavEncoder.pcmToWav(silence), "audio/wav", 1L, name)
            override fun synthesizePcmStream(
                text: String, toneHint: String, onPcmChunk: (ByteArray) -> Unit, cancelSignal: AtomicBoolean,
            ): TtsStreamSummary {
                onPcmChunk(silence)
                return TtsStreamSummary(name, pcmSampleRateHz, silence.size.toLong(), 1, 1L, 1L)
            }
        }
        return StandaloneBrain(
            asrProvider = OpenAiCompatAsrProvider(http) { settings },
            openAiClient = OpenAiCompatClient(http), httpClient = http, repository = repo,
            memoryExtractor = MemoryExtractor(repo), consolidator = consolidator,
            promptBuilder = PromptContextBuilder(repo), affectEngine = AffectEngine(InMemoryAffectStateStore()),
            usageLedger = usage, balanceChecker = balance,
            phoneToolbox = PhoneToolbox(
                repository = repo, consolidator = consolidator, usageLedger = usage,
                balanceChecker = balance, httpClient = http, settingsProvider = { settings },
            ),
            pcPluginClient = PcPluginClient(http), pendingConfirmations = PendingPcConfirmationStore(),
            settingsProvider = { settings }, ttsProviderFactory = { _, _ -> tts }, extractionScope = null,
        )
    }
}
