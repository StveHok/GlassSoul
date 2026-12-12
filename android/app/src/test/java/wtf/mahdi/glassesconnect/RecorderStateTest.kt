package wtf.mahdi.glassesconnect

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import wtf.mahdi.glassesconnect.protocol.WearSession

class RecorderStateTest {
    private val idle = RecorderState(RecorderPhase.IDLE)
    private val pending = idle.begin(true, 100, 10_000)!!

    @Test fun oneStartAndOneStopWithDuplicateTapsAndOutOfOrderReports() {
        assertTrue(pending.busy && pending.blocksAudio)
        assertNull(pending.begin(true, 155, 10_055))
        assertEquals(pending, pending.report(1, null, 1850, 11_750))
        val active = pending.response(0)
        assertEquals(RecorderPhase.ACTIVE, active.phase)
        assertNull(active.begin(true, 2000, 11_900))
        val stopping = active.begin(false, 2100, 12_000)!!
        assertTrue(stopping.busy && stopping.blocksAudio)
        repeat(20) { assertNull(stopping.begin(it % 2 == 0, 2200L + it, 12_100)) }
        assertEquals(stopping, stopping.report(0, 3, 2600, 12_500))
        val ended = stopping.response(0)
        assertEquals(RecorderPhase.IDLE, ended.phase)
        assertFalse(ended.blocksAudio)
        assertEquals(ended, ended.report(0, 4, 2700, 12_600))
        assertNull(ended.begin(false, 3600, 13_500))
    }

    @Test fun stopImmediatelyAfterAckAndDoNotRestartOnSecondTap() {
        val end = pending.response(0).begin(false, 190, 10_090)!!.response(0)
        assertNull(end.begin(true, 250, 10_150))
        assertNotNull(end.begin(true, 2000, 11_900))
    }

    @Test fun missedAckCanBeResolvedByStatusAndPhysicalStop() {
        val active = pending.report(0, null, 270, 10_170)
        assertEquals(10_000L, active.since)
        assertFalse(active.busy)
        assertEquals(active, active.response(7))
        assertEquals(RecorderPhase.IDLE, active.report(2, null, 2000, 11_900).phase)
        assertEquals(RecorderPhase.IDLE, active.report(1, null, 2000, 11_900).phase)
    }

    @Test fun timeoutAndReconnectRequireAReadBeforeAnotherAction() {
        val unknown = pending.timeout()
        assertEquals(RecorderPhase.UNKNOWN, unknown.phase)
        assertNull(unknown.begin(true, 8000, 18_000))
        assertNull(unknown.begin(false, 8100, 18_100))
        assertEquals(unknown, unknown.report(null, null, 8300, 18_300))
        val restored = unknown.report(0, 5, 8500, 18_500)
        assertEquals(13_500L, restored.since)
        assertEquals(RecorderPhase.ACTIVE, restored.phase)
    }

    @Test fun refusedAndAssistantRepliesCannotInventARecording() {
        assertEquals(idle, idle.response(0))
        assertEquals(RecorderPhase.CHECKING, pending.response(11).phase)
        assertEquals(RecorderPhase.ACTIVE, pending.response(10).phase)
        assertEquals(RecorderPhase.IDLE, pending.response(11).report(1, null, 250, 10_150).phase)
    }

    @Test fun reconnectBackoffSurvivesShortLivedSessions() {
        assertEquals(listOf(1,2,4,8,15,30,30), (0..6).map { reconnectDelaySeconds(it, 2300) })
        assertEquals(1, reconnectDelaySeconds(7, 30_000))
    }

    @Test fun closedSessionIgnoresLatePacketsCommandsAndExtraClose() {
        val done = CountDownLatch(1)
        val writes = java.util.concurrent.atomic.AtomicInteger()
        val session = WearSession(null, "test", 30, { writes.incrementAndGet() }, object: WearSession.Listener {
            override fun onState(state: WearSession.State, detail: String) {
                if (state == WearSession.State.Closed) done.countDown()
            }
            override fun onLog(line: String) {}
            override fun onPacket(packet: ByteArray, response: Boolean) {}
        })
        session.close()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        session.close()
        session.start()
        session.receive(byteArrayOf(1))
        session.send(byteArrayOf(2))
        session.sendPlain(byteArrayOf(3))
        assertEquals(0, writes.get())
    }
}
