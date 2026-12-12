package wtf.mahdi.glassesconnect.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordAudioTest {
    private fun packet(cmd: Int, format: Int, length: Int, audio: ByteArray) =
        byteArrayOf(0, cmd.toByte(), format.toByte(), (length shr 8).toByte(), length.toByte()) + audio

    /** Packet as seen on device 2026-11-23: 00 43 04 00 e4 + 228 B of mSBC. */
    @Test fun parsesDeviceMsbcPacket() {
        val audio = ByteArray(228) { if (it % 57 == 0) 0xAD.toByte() else it.toByte() }
        val chunk = RecordAudio.parse(packet(0x43, 4, 228, audio))!!
        assertEquals(RecordAudio.FORMAT_MSBC, chunk.format)
        assertArrayEquals(audio, chunk.audio)
    }

    @Test fun parsesSpeechHubPcm() {
        val chunk = RecordAudio.parse(packet(0x44, 1, 4, byteArrayOf(1, 2, 3, 4)))!!
        assertEquals(RecordAudio.FORMAT_PCM, chunk.format)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), chunk.audio)
    }

    @Test fun ignoresTrailingBytesAfterLength() {
        val chunk = RecordAudio.parse(packet(0x43, 4, 2, byteArrayOf(9, 8, 7, 6)))!!
        assertArrayEquals(byteArrayOf(9, 8), chunk.audio)
    }

    @Test fun cutsLengthLargerThanPacket() {
        val chunk = RecordAudio.parse(packet(0x43, 4, 228, byteArrayOf(5, 6, 7)))!!
        assertArrayEquals(byteArrayOf(5, 6, 7), chunk.audio)
    }

    @Test fun rejectsOtherCommandsAndShortPackets() {
        // AIVS voice DATA (cmd 2) must stay on the assistant path.
        val aivs = byteArrayOf(0, 2, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0xAD.toByte())
        assertFalse(RecordAudio.isRecordAudio(aivs))
        assertNull(RecordAudio.parse(aivs))
        assertNull(RecordAudio.parse(byteArrayOf(0, 0x43, 4, 0, 0)))
        assertNull(RecordAudio.parse(byteArrayOf(0)))
        assertNull(RecordAudio.parse(ByteArray(0)))
        assertTrue(RecordAudio.isRecordAudio(byteArrayOf(0, 0x43)))
    }
}
