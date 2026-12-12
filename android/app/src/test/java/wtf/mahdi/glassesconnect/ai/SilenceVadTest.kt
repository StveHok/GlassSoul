package wtf.mahdi.glassesconnect.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SilenceVadTest {
    private fun tonePcm(durationMs: Int, amplitude: Int, sampleRate: Int = 16_000): ByteArray {
        val samples = sampleRate * durationMs / 1000
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (amplitude * sin(2.0 * PI * 440.0 * i / sampleRate)).toInt().coerceIn(-32768, 32767)
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun silencePcm(durationMs: Int, sampleRate: Int = 16_000): ByteArray =
        ByteArray((sampleRate * durationMs / 1000) * 2)

    @Test fun triggersNoSpeechTimeoutOnSilence() {
        val vad = SilenceVad()
        val chunk = silencePcm(20)
        repeat(399) {
            assertEquals("chunk $it", SilenceVad.Event.Continue, vad.feed(chunk))
        }
        assertFalse(vad.hasSpeech)
        assertEquals(SilenceVad.Event.NoSpeechTimeout, vad.feed(chunk))
        assertFalse(vad.hasSpeech)
        assertEquals(8_000L, vad.totalDurationMs)
        assertEquals(0.0, vad.peakRms, 0.1)
    }

    @Test fun ignoresBriefClickBelowMinSpeechDuration() {
        val vad = SilenceVad()
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(40, 4000)))
        assertFalse(vad.hasSpeech)
        var event = SilenceVad.Event.Continue
        repeat(400) {
            if (event == SilenceVad.Event.Continue) event = vad.feed(silencePcm(20))
        }
        assertEquals(SilenceVad.Event.NoSpeechTimeout, event)
        assertFalse(vad.hasSpeech)
    }

    @Test fun detectsQuietGlassesSpeechWithBriefConsonantDip() {
        val vad = SilenceVad()
        // Glasses DSP noise gate leaves silence near ~15 RMS.
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(400, 20)))
        assertFalse(vad.hasSpeech)

        // Quiet indoor speech (~180 RMS = amplitude ~260) with a 20 ms dip between syllables.
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(60, 260)))
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(20, 30)))
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(60, 260)))
        assertTrue("Quiet speech with dip should trigger onset", vad.hasSpeech)
        assertTrue(vad.peakRms > 150.0)

        // Ends after 1500 ms of quiet floor.
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(1480, 20)))
        assertEquals(SilenceVad.Event.SpeechEnded, vad.feed(tonePcm(20, 20)))
    }

    @Test fun adaptsToModerateBackgroundNoiseWithoutFalseTrigger() {
        val vad = SilenceVad()
        // Steady 180 RMS room noise (~255 sine amplitude) should raise adaptive floor, not trigger speech.
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(1000, 255)))
        assertFalse(vad.hasSpeech)
        assertTrue(vad.effectiveSpeechThreshold > 300.0)

        // Voice above adaptive threshold (~1400 RMS) triggers speech, then returns to 180 RMS room noise.
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(300, 2000)))
        assertTrue(vad.hasSpeech)
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(1480, 255)))
        assertEquals(SilenceVad.Event.SpeechEnded, vad.feed(tonePcm(20, 255)))
    }

    @Test fun detectsSpeechOnsetAndEndsAfter1500msSilence() {
        val vad = SilenceVad()
        assertEquals(SilenceVad.Event.Continue, vad.feed(silencePcm(300)))
        assertFalse(vad.hasSpeech)

        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(600, 3000)))
        assertTrue(vad.hasSpeech)

        assertEquals(SilenceVad.Event.Continue, vad.feed(silencePcm(1480)))
        assertEquals(SilenceVad.Event.SpeechEnded, vad.feed(silencePcm(20)))
        assertTrue(vad.hasSpeech)
    }

    @Test fun pausesShorterThanEndSilenceDoNotCutOffSpeech() {
        val vad = SilenceVad()
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(400, 3000)))
        assertTrue(vad.hasSpeech)
        assertEquals(SilenceVad.Event.Continue, vad.feed(silencePcm(900)))
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(500, 3000)))
        assertEquals(SilenceVad.Event.Continue, vad.feed(silencePcm(1300)))
        assertEquals(SilenceVad.Event.SpeechEnded, vad.feed(silencePcm(200)))
    }

    @Test fun triggersMaxDurationCapOnContinuousSpeech() {
        val vad = SilenceVad()
        val speechChunk = tonePcm(100, 3000)
        repeat(199) {
            assertEquals("chunk $it", SilenceVad.Event.Continue, vad.feed(speechChunk))
        }
        assertTrue(vad.hasSpeech)
        assertEquals(SilenceVad.Event.MaxDurationReached, vad.feed(speechChunk))
        assertEquals(20_000L, vad.totalDurationMs)
    }

    @Test fun handlesMsbcFrameChunksAndReset() {
        val vad = SilenceVad()
        val speechFrame = ByteArray(240).apply {
            for (i in 0 until 120) {
                val v = if (i % 2 == 0) 2500 else -2500
                this[2 * i] = (v and 0xFF).toByte()
                this[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
        val silentFrame = ByteArray(240)
        repeat(40) { assertEquals(SilenceVad.Event.Continue, vad.feed(speechFrame)) }
        assertTrue(vad.hasSpeech)

        var ended = false
        for (i in 0 until 240) {
            if (vad.feed(silentFrame) == SilenceVad.Event.SpeechEnded) {
                ended = true
                assertTrue("ended at frame $i (~${i * 7.5} ms)", i in 198..202)
                break
            }
        }
        assertTrue("Expected SpeechEnded around 1500 ms", ended)

        vad.reset()
        assertFalse(vad.hasSpeech)
        assertEquals(0L, vad.totalDurationMs)
        assertEquals(0.0, vad.peakRms, 0.1)
        assertEquals(0.0, vad.noiseFloorRms, 0.1)
    }

    @Test fun resetAppliesCustomEndSilenceAndNoSpeechTimeout() {
        val vad = SilenceVad()
        vad.reset(endSilenceMs = 900L, noSpeechTimeoutMs = 5_000L)
        assertEquals(900L, vad.currentEndSilenceMs)
        assertEquals(5_000L, vad.currentNoSpeechTimeoutMs)

        // Speech followed by 880 ms silence continues; 900 ms triggers SpeechEnded.
        assertEquals(SilenceVad.Event.Continue, vad.feed(tonePcm(400, 3000)))
        assertTrue(vad.hasSpeech)
        assertEquals(SilenceVad.Event.Continue, vad.feed(silencePcm(880)))
        assertEquals(SilenceVad.Event.SpeechEnded, vad.feed(silencePcm(20)))

        // Reset with 5 s follow-up no-speech timeout.
        vad.reset(endSilenceMs = 1_000L, noSpeechTimeoutMs = 5_000L)
        assertEquals(SilenceVad.Event.Continue, vad.feed(silencePcm(4_980)))
        assertEquals(SilenceVad.Event.NoSpeechTimeout, vad.feed(silencePcm(20)))
        assertFalse(vad.hasSpeech)

        // Default reset() restores constructor defaults (1500 ms / 8000 ms).
        vad.reset()
        assertEquals(1_500L, vad.currentEndSilenceMs)
        assertEquals(8_000L, vad.currentNoSpeechTimeoutMs)
    }
}
