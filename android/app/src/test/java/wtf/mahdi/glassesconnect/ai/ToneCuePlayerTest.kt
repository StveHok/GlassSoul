package wtf.mahdi.glassesconnect.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ceil

class ToneCuePlayerTest {
    private fun readSample(pcm: ByteArray, index: Int): Int {
        val lo = pcm[index * 2].toInt() and 0xFF
        val hi = pcm[index * 2 + 1].toInt() shl 8
        return (lo or hi).toShort().toInt()
    }

    @Test fun listenReadyWaveformHasExpectedLengthPreSilenceAndSoftAmplitude() {
        val pcm = ToneCuePlayer.buildListenReadyPcm()
        val preSamples = 480
        val expectedSamples = 1680
        assertEquals(expectedSamples * 2, pcm.size)
        for (i in 0 until preSamples) {
            assertEquals("pre-silence sample $i must be zero", 0, readSample(pcm, i))
        }
        assertEquals(0, readSample(pcm, preSamples))
        assertEquals(0, readSample(pcm, expectedSamples - 1))

        val peak = (preSamples until expectedSamples).maxOf { abs(readSample(pcm, it)) }
        val upperBound = ceil(32767.0 * 0.14).toInt()
        assertTrue("Expected audible, soft tone peak, got $peak", peak in 1001..upperBound)
    }

    @Test fun uploadAckWaveformHasExpectedLengthPreSilenceAndSoftAmplitude() {
        val pcm = ToneCuePlayer.generateUploadAckPcm()
        val expectedSamples = (ToneCuePlayer.PRE_SILENCE_MS + ToneCuePlayer.UPLOAD_DURATION_MS) * ToneCuePlayer.SAMPLE_RATE / 1000
        assertEquals(expectedSamples * 2, pcm.size)

        val preSamples = ToneCuePlayer.PRE_SILENCE_MS * ToneCuePlayer.SAMPLE_RATE / 1000
        for (i in 0 until preSamples) {
            assertEquals("pre-silence sample $i must be zero", 0, readSample(pcm, i))
        }

        // Hann window endpoints must be zero to avoid DC click.
        assertEquals(0, readSample(pcm, preSamples))
        assertEquals(0, readSample(pcm, expectedSamples - 1))

        var maxAbs = 0
        for (i in preSamples until expectedSamples) {
            val v = abs(readSample(pcm, i))
            if (v > maxAbs) maxAbs = v
        }
        val upperBound = ceil(32767.0 * ToneCuePlayer.UPLOAD_AMPLITUDE).toInt() + 2
        assertTrue("Expected audible tone peak > 1000, got $maxAbs", maxAbs > 1000)
        assertTrue("Expected soft tone peak <= $upperBound, got $maxAbs", maxAbs <= upperBound)
    }

    @Test fun exitCueWaveformHasExpectedLengthPreSilenceAndSoftAmplitude() {
        val pcm = ToneCuePlayer.generateExitCuePcm()
        val expectedSamples = (ToneCuePlayer.PRE_SILENCE_MS + ToneCuePlayer.EXIT_DURATION_MS) * ToneCuePlayer.SAMPLE_RATE / 1000
        assertEquals(expectedSamples * 2, pcm.size)

        val preSamples = ToneCuePlayer.PRE_SILENCE_MS * ToneCuePlayer.SAMPLE_RATE / 1000
        for (i in 0 until preSamples) {
            assertEquals("pre-silence sample $i must be zero", 0, readSample(pcm, i))
        }

        assertEquals(0, readSample(pcm, preSamples))
        assertEquals(0, readSample(pcm, expectedSamples - 1))

        var maxAbs = 0
        for (i in preSamples until expectedSamples) {
            val v = abs(readSample(pcm, i))
            if (v > maxAbs) maxAbs = v
        }
        val upperBound = ceil(32767.0 * ToneCuePlayer.EXIT_AMPLITUDE).toInt() + 2
        assertTrue("Expected audible exit tone peak > 1000, got $maxAbs", maxAbs > 1000)
        assertTrue("Expected soft exit tone peak <= $upperBound, got $maxAbs", maxAbs <= upperBound)
    }
}
