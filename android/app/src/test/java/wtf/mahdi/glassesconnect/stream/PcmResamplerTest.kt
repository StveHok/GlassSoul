package wtf.mahdi.glassesconnect.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PcmResamplerTest {
    private fun packS16Le(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xff).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xff).toByte()
        }
        return out
    }

    private fun unpackS16Le(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            out[i] = ((bytes[i * 2].toInt() and 0xff) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
        }
        return out
    }

    @Test fun mono16kPassthrough() {
        val input = packS16Le(shortArrayOf(0, 1000, -1000, 32767, -32768))
        val out = PcmResampler.to16kMono(input, 16_000, 1)
        assertArrayEquals(input, out)
    }

    @Test fun stereo16kDownmixAveragesChannels() {
        val stereo = packS16Le(shortArrayOf(1000, 3000, -2000, 2000, 30000, 30000))
        val out = unpackS16Le(PcmResampler.to16kMono(stereo, 16_000, 2))
        assertArrayEquals(shortArrayOf(2000, 0, 30000), out)
    }

    @Test fun stereo48kToMono16kLengthRatio() {
        // 1024 stereo frames at 48 kHz = 4096 bytes -> floor(1024 / 3) = 341 mono frames = 682 bytes.
        val frames = 1023 // divisible by 3 -> exact 1/6 byte ratio
        val stereo = ByteArray(frames * 4)
        val out = PcmResampler.to16kMono(stereo, 48_000, 2)
        assertEquals(stereo.size / 6, out.size)
    }

    @Test fun resample48kTo16kPreservesSineWave() {
        val freq = 440.0
        val inRate = 48_000
        val inFrames = 4800 // 100 ms
        val stereo = ShortArray(inFrames * 2)
        for (i in 0 until inFrames) {
            val s = (sin(2.0 * PI * freq * i / inRate) * 20000.0).toInt().toShort()
            stereo[i * 2] = s
            stereo[i * 2 + 1] = s
        }
        val out = unpackS16Le(PcmResampler.to16kMono(packS16Le(stereo), inRate, 2))
        assertEquals(1600, out.size)
        // Check RMS amplitude and zero-crossing frequency (~88 crossings in 100 ms for 440 Hz).
        var crossings = 0
        var maxAmp = 0
        for (i in 1 until out.size) {
            if ((out[i - 1] < 0 && out[i] >= 0) || (out[i - 1] >= 0 && out[i] < 0)) crossings++
            maxAmp = maxOf(maxAmp, abs(out[i].toInt()))
        }
        assertTrue("expected strong amplitude, got $maxAmp", maxAmp > 18_000)
        assertTrue("expected ~88 zero crossings for 440 Hz, got $crossings", crossings in 85..91)
    }

    @Test fun resample44100LinearFallback() {
        val inRate = 44_100
        val inFrames = 4410 // 100 ms
        val mono = ShortArray(inFrames) { i -> (sin(2.0 * PI * 440.0 * i / inRate) * 16000.0).toInt().toShort() }
        val out = unpackS16Le(PcmResampler.to16kMono(packS16Le(mono), inRate, 1))
        assertEquals(1600, out.size)
        var crossings = 0
        for (i in 1 until out.size) {
            if ((out[i - 1] < 0 && out[i] >= 0) || (out[i - 1] >= 0 && out[i] < 0)) crossings++
        }
        assertTrue("expected ~88 zero crossings, got $crossings", crossings in 85..91)
    }

    @Test fun emptyAndInvalidInputsReturnEmpty() {
        assertEquals(0, PcmResampler.to16kMono(ByteArray(0), 48_000, 2).size)
        assertEquals(0, PcmResampler.to16kMono(ByteArray(4), 0, 2).size)
        assertEquals(0, PcmResampler.to16kMono(ByteArray(4), 48_000, 0).size)
    }
}
