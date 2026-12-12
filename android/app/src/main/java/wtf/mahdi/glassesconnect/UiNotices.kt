package wtf.mahdi.glassesconnect

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import wtf.mahdi.glassesconnect.soul.pc.SyncOutcome

/** A transient notice belongs to the active app host, never to a screen's saved state. */
internal class UiNotices {
    private val pending = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events = pending.asSharedFlow()

    fun post(message: String) {
        if (message.isNotBlank()) pending.tryEmit(message.trim())
    }

    fun syncFinished(outcome: SyncOutcome, manual: Boolean) {
        // SyncStatus keeps the last detailed error visible in the PC settings page.
        if (!manual) return
        post(when {
            outcome.ok -> "同步完成：上传 ${outcome.uploadedCount}，拉取 ${outcome.downloadedCount}，照片 ${outcome.photosSynced}"
            outcome.error == "同步正在进行中" -> outcome.error
            else -> "同步失败，请在 PC 插件设置中查看详情"
        })
    }
}
