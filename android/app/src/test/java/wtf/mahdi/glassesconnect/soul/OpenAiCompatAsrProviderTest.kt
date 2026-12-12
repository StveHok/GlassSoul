package wtf.mahdi.glassesconnect.soul

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.asr.OpenAiCompatAsrProvider
import wtf.mahdi.glassesconnect.soul.asr.encodePcm16MonoWav
import wtf.mahdi.glassesconnect.soul.asr.estimateWavDurationSeconds
import wtf.mahdi.glassesconnect.soul.asr.normalizeAsrLanguage
import wtf.mahdi.glassesconnect.soul.asr.normalizeQuietWavBytes
import wtf.mahdi.glassesconnect.soul.asr.parseWavHeader
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.abs

class OpenAiCompatAsrProviderTest {

    private fun extractPeakPcm16(wavBytes: ByteArray): Int {
        val info = parseWavHeader(wavBytes)!!
        var maxAbs = 0
        var i = info.dataOffset
        val end = info.dataOffset + info.dataLength
        while (i + 1 < end) {
            val lo = wavBytes[i].toInt() and 0xFF
            val hi = wavBytes[i + 1].toInt() and 0xFF
            val unsigned = lo or (hi shl 8)
            val signed = if (unsigned >= 0x8000) unsigned - 0x10000 else unsigned
            val a = abs(signed)
            if (a > maxAbs) maxAbs = a
            i += 2
        }
        return maxAbs
    }

    @Test
    fun normalizeQuietWavBytesBoostsQuietSpeechWithoutAmplifyingSilenceOrClippingLoud() {
        // 1. Quiet glasses mic audio (peak ~320 / 32768 ~= 0.0098) -> should boost toward ~0.65 peak (~21298)
        val quietSamples = ShortArray(1600) { idx -> if (idx % 2 == 0) 320 else -320 }
        val quietWav = encodePcm16MonoWav(quietSamples, 16_000)
        val normalizedQuiet = normalizeQuietWavBytes(quietWav)
        val boostedPeak = extractPeakPcm16(normalizedQuiet)
        // gain = min(0.65 / (320/32768), 30.0) = 30.0 -> 320 * 30 = 9600
        assertTrue("Expected quiet audio to be boosted significantly, peak=$boostedPeak", boostedPeak in 9_400..9_800)

        // Moderately quiet audio (peak 1600 -> gain ~= 13.3 -> peak ~= 21298)
        val medQuiet = encodePcm16MonoWav(ShortArray(1600) { 1600 }, 16_000)
        val boostedMedPeak = extractPeakPcm16(normalizeQuietWavBytes(medQuiet))
        assertTrue("Expected target peak ~21298, got $boostedMedPeak", boostedMedPeak in 20_800..21_500)

        // 2. Dead silence (peak 10 / 32768 ~= 0.0003 < 0.0008) -> returned untouched
        val silentWav = encodePcm16MonoWav(ShortArray(1600) { 10 }, 16_000)
        assertArrayEquals(silentWav, normalizeQuietWavBytes(silentWav))

        // 3. Already loud audio (peak 25000 / 32768 ~= 0.76 >= 0.65) -> returned untouched
        val loudWav = encodePcm16MonoWav(ShortArray(1600) { 25000 }, 16_000)
        assertArrayEquals(loudWav, normalizeQuietWavBytes(loudWav))

        // 4. Extra JUNK subchunk before data chunk is parsed cleanly
        val extraChunkWav = buildWavWithJunkChunk(ShortArray(1600) { 1600 }, 16_000)
        val info = parseWavHeader(extraChunkWav)
        assertEquals(16_000, info?.sampleRate)
        assertEquals(0.1, estimateWavDurationSeconds(extraChunkWav), 0.001)
        assertTrue(extractPeakPcm16(normalizeQuietWavBytes(extraChunkWav)) > 20_000)
    }

    @Test
    fun transcribeUploadsMultipartWavWithBearerAuthAndParsesJson() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"text": "帮我看看桌上放着什么"}"""),
        )
        server.start()
        try {
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val settings = SoulSettings(
                asrBaseUrl = baseUrl,
                asrApiKey = "sk-asr-secret-key",
                asrModel = "FunAudioLLM/SenseVoiceSmall",
                asrLanguage = "zh-CN",
            )
            val provider = OpenAiCompatAsrProvider(OkHttpClient()) { settings }
            // 0.5 second quiet 16kHz mono WAV (8000 samples)
            val wav = encodePcm16MonoWav(ShortArray(8_000) { 1_000 }, 16_000)

            val result = provider.transcribe(wav, language = "中文")
            assertEquals("帮我看看桌上放着什么", result.text)
            assertEquals(0.5, result.audioSeconds, 0.01)

            val recorded = server.takeRequest()
            assertEquals("/v1/audio/transcriptions", recorded.path)
            assertEquals("Bearer sk-asr-secret-key", recorded.getHeader("Authorization"))
            val bodyText = recorded.body.readUtf8()
            assertTrue(bodyText.contains("name=\"file\"; filename=\"turn.wav\""))
            assertTrue(bodyText.contains("name=\"model\""))
            assertTrue(bodyText.contains("FunAudioLLM/SenseVoiceSmall"))
            assertTrue(bodyText.contains("name=\"language\""))
            assertTrue(bodyText.contains("\r\n\r\nzh\r\n"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun autoLanguageOmitsLanguagePartAndHttpErrorRedactsApiKey() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"text": "hello world"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("upstream error echoing sk-top-secret-999"),
        )
        server.start()
        try {
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val settings = SoulSettings(
                asrBaseUrl = baseUrl,
                asrApiKey = "sk-top-secret-999",
                asrModel = "whisper-1",
                asrLanguage = "auto",
            )
            val provider = OpenAiCompatAsrProvider(OkHttpClient()) { settings }
            val wav = encodePcm16MonoWav(ShortArray(3_200) { 10_000 }, 16_000)

            val ok = provider.transcribe(wav, language = "auto")
            assertEquals("hello world", ok.text)
            val req1 = server.takeRequest()
            assertFalse(req1.body.readUtf8().contains("name=\"language\""))

            var thrown: IOException? = null
            try {
                provider.transcribe(wav, language = "en")
            } catch (e: IOException) {
                thrown = e
            }
            assertTrue(thrown != null)
            assertFalse("API key must never leak in error message", thrown!!.message!!.contains("sk-top-secret-999"))
            assertTrue(thrown.message!!.contains("***"))

            // Tiny (<10ms) WAV returns empty without hitting server
            val tiny = encodePcm16MonoWav(ShortArray(80) { 500 }, 16_000)
            val tinyRes = provider.transcribe(tiny)
            assertEquals("", tinyRes.text)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun normalizeAsrLanguageHandlesAliasesAndAuto() {
        assertEquals("zh", normalizeAsrLanguage("zh-CN"))
        assertEquals("zh", normalizeAsrLanguage("普通话"))
        assertEquals("en", normalizeAsrLanguage("en_US"))
        assertEquals("ja", normalizeAsrLanguage("日语"))
        assertNull(normalizeAsrLanguage("auto"))
        assertNull(normalizeAsrLanguage("自动"))
        assertNull(normalizeAsrLanguage(""))
    }

    private fun buildWavWithJunkChunk(samples: ShortArray, sampleRate: Int): ByteArray {
        val dataSize = samples.size * 2
        val junkSize = 4
        val out = ByteArrayOutputStream()
        fun w32(v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
        }
        fun w16(v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
        }
        out.write("RIFF".toByteArray())
        w32(4 + 24 + 8 + junkSize + 8 + dataSize)
        out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); w32(16); w16(1); w16(1); w32(sampleRate); w32(sampleRate * 2); w16(2); w16(16)
        out.write("JUNK".toByteArray()); w32(junkSize); out.write(ByteArray(junkSize))
        out.write("data".toByteArray()); w32(dataSize)
        for (s in samples) w16(s.toInt())
        return out.toByteArray()
    }
}
