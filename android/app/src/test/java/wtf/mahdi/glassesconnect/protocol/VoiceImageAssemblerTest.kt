package wtf.mahdi.glassesconnect.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class VoiceImageAssemblerTest {
    private fun packet(type: Int, total: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(12 + payload.size)
        out[0] = 0x00
        out[1] = 0x02 // DATA
        out[4] = ((type shr 8) and 0xFF).toByte()
        out[5] = (type and 0xFF).toByte()
        ByteBuffer.wrap(out, 6, 4).putInt(total)
        out[10] = ((payload.size shr 8) and 0xFF).toByte()
        out[11] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 12, payload.size)
        return out
    }

    @Test fun interleavedType5MetadataDoesNotTruncateType3Jpeg() {
        // Replays real M2442G1 hardware log: 62,379 B JPEG split into 4088 B chunks with a 551 B type=5 packet mid-stream.
        val totalJpeg = 62_379
        val expectedJpeg = ByteArray(totalJpeg) { i -> ((i * 31 + 7) and 0xFF).toByte() }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
            this[3] = 0xE0.toByte()
        }
        val meta5 = ByteArray(551) { (it and 0x7F).toByte() }

        val assembler = VoiceImageAssembler()
        val completed = mutableListOf<VoiceImageAssembler.Completed>()
        val chunkSize = 4088
        var offset = 0
        var chunkIdx = 0

        while (offset < totalJpeg) {
            // Interleave type=5 right after 6 JPEG packets (24,528 B), matching real log.
            if (chunkIdx == 6) {
                completed += assembler.feed(5, packet(5, meta5.size, meta5))
            }
            val end = minOf(offset + chunkSize, totalJpeg)
            val slice = expectedJpeg.copyOfRange(offset, end)
            val pktType = if (chunkIdx == 0) 3 else 4
            completed += assembler.feed(pktType, packet(pktType, if (chunkIdx == 0) totalJpeg else 0, slice))
            offset = end
            chunkIdx++
        }

        assertEquals(2, completed.size)
        val first = completed[0]
        assertEquals(5, first.type)
        assertEquals("bin", first.ext)
        assertFalse(first.isCompletePhoto)
        assertArrayEquals(meta5, first.bytes)

        val photo = completed[1]
        assertEquals(3, photo.type)
        assertEquals("jpg", photo.ext)
        assertTrue(photo.isCompletePhoto)
        assertEquals(totalJpeg, photo.bytes.size)
        assertArrayEquals(expectedJpeg, photo.bytes)
        assertTrue(assembler.flushAll().isEmpty())
    }
}
