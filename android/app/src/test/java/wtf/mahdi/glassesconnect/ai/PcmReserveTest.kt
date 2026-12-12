package wtf.mahdi.glassesconnect.ai

import org.junit.Assert.*
import org.junit.Test

class PcmReserveTest {
    @Test fun jitterIncreasesReserveAndStableStreamRelaxesWithoutDroppingFrames() {
        val b = PcmReserve(24_000)
        val packet = ByteArray(4800) { it.toByte() }
        assertNull(b.push(packet, 0, 0))
        assertArrayEquals(packet + packet, b.push(packet, 100, 0))
        assertNull(b.push(packet, 400, 1))
        assertTrue(b.targetMs > 180)
        val raised = b.targetMs
        val received = java.io.ByteArrayOutputStream()
        repeat(24) { n -> b.push(packet, 500L + n * 100L, 1)?.let(received::write) }
        assertTrue(b.targetMs < raised)
        assertEquals(25 * packet.size, received.size())
        assertNull(b.finish())
    }

    @Test fun shortClipFlushesOnceAndNewStreamCannotInheritCancelledBytes() {
        val b = PcmReserve(24_000)
        val tail = byteArrayOf(12, 2)
        assertNull(b.push(tail, 0, 0))
        assertArrayEquals(tail, b.finish())
        assertNull(b.finish())
        assertNull(PcmReserve(24_000).finish())
    }
}
