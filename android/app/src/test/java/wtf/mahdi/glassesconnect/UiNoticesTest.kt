package wtf.mahdi.glassesconnect

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.pc.SyncOutcome

class UiNoticesTest {
    @Test
    fun previousFailureDoesNotReplayButIdenticalRetryStillShows() = runBlocking {
        val notices = UiNotices()
        val seen = mutableListOf<String>()
        fun observe() = launch(start = CoroutineStart.UNDISPATCHED) {
            notices.events.collect { seen.add(it) }
        }
        val failed = SyncOutcome(ok = false, error = "failed to connect to private-host")
        val first = observe()
        notices.syncFinished(failed, manual = true)
        yield()
        assertEquals(1, seen.size)
        assertTrue("private-host" !in seen.single())
        first.cancelAndJoin()
        notices.post("后台事件")
        val second = observe()
        yield()
        assertEquals(1, seen.size)
        notices.syncFinished(failed, manual = true)
        yield()
        assertEquals(2, seen.size)
        assertEquals(seen.first(), seen.last())
        second.cancelAndJoin()
    }

    @Test
    fun backgroundSyncIsSilentAndManualSuccessReportsCounts() = runBlocking {
        val notices = UiNotices()
        val seen = mutableListOf<String>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            notices.events.collect { seen.add(it) }
        }
        val success = SyncOutcome(ok = true, uploadedCount = 2, downloadedCount = 3)
        notices.syncFinished(SyncOutcome(ok = false, error = "timeout"), manual = false)
        notices.syncFinished(success, manual = false)
        notices.syncFinished(success, manual = true)
        yield()
        assertEquals(listOf("同步完成：上传 2，拉取 3，照片 0"), seen)
        observer.cancelAndJoin()
    }
}
