package wtf.mahdi.glassesconnect.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavEncoderTest {
    @Test
    fun pcmToWavWritesCanonical44ByteHeader16kMono() {
        val pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x7F, 0x80.toByte(), 0x10, 0x20)
        val wav = WavEncoder.pcmToWav(pcm, sampleRate = 16_000, channels = 1, bitsPerSample = 16)
        assertEquals(44 + pcm.size, wav.size)

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + pcm.size, buf.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(16, buf.getInt(16))
        assertEquals(1.toShort(), buf.getShort(20)) // PCM
        assertEquals(1.toShort(), buf.getShort(22)) // mono
        assertEquals(16_000, buf.getInt(24)) // sample rate
        assertEquals(32_000, buf.getInt(28)) // byte rate
        assertEquals(2.toShort(), buf.getShort(32)) // block align
        assertEquals(16.toShort(), buf.getShort(34)) // bits per sample
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(pcm.size, buf.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun pcmToWavSupports24kHzAndEmptyPayload() {
        val pcm24k = byteArrayOf(0x10, 0x00, 0x20, 0x00)
        val wav24k = WavEncoder.pcmToWav(pcm24k, sampleRate = 24_000, channels = 1, bitsPerSample = 16)
        val buf24k = ByteBuffer.wrap(wav24k).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(24_000, buf24k.getInt(24))
        assertEquals(48_000, buf24k.getInt(28))
        assertEquals(4, buf24k.getInt(40))

        val emptyWav = WavEncoder.pcmToWav(ByteArray(0))
        assertEquals(44, emptyWav.size)
        val emptyBuf = ByteBuffer.wrap(emptyWav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36, emptyBuf.getInt(4))
        assertEquals(0, emptyBuf.getInt(40))
    }

    @Test
    fun pcmToWavRejectsInvalidAudioParams() {
        var threw = false
        try {
            WavEncoder.pcmToWav(ByteArray(4), sampleRate = 0)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun audioClipPlayerExtensionMapping() {
        assertEquals(".mp3", AudioClipPlayer.extensionForMime("audio/mpeg"))
        assertEquals(".wav", AudioClipPlayer.extensionForMime("audio/wav"))
        assertEquals(".ogg", AudioClipPlayer.extensionForMime("audio/ogg"))
        assertEquals(".m4a", AudioClipPlayer.extensionForMime("audio/mp4"))
    }
}
