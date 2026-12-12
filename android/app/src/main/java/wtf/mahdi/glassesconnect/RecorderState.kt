package wtf.mahdi.glassesconnect

/** Normal recordings share the wire command with the assistant mic. Only an outstanding
 * normal command can consume an acknowledgement. Never resend a start/stop on timeout. */
enum class RecorderPhase(val label: String) {
    CHECKING("查询录音中…"), IDLE("录音"), STARTING("正在开始…"),
    ACTIVE("停止录音"), STOPPING("正在停止…"), UNKNOWN("刷新录音状态")
}

data class RecorderState(
    val phase: RecorderPhase = RecorderPhase.UNKNOWN,
    val since: Long? = null,
    val issuedAt: Long? = null,
    val target: Boolean? = null,
) {
    val busy get() = phase == RecorderPhase.STARTING || phase == RecorderPhase.STOPPING || phase == RecorderPhase.CHECKING
    val blocksAudio get() = since != null || phase == RecorderPhase.STARTING || phase == RecorderPhase.STOPPING

    fun begin(start: Boolean, elapsed: Long, wall: Long): RecorderState? {
        if (phase != (if (start) RecorderPhase.IDLE else RecorderPhase.ACTIVE)) return null
        if (start && issuedAt != null && elapsed - issuedAt < 650L) return null
        return RecorderState(if (start) RecorderPhase.STARTING else RecorderPhase.STOPPING,
            if (start) wall else since, elapsed, start)
    }

    fun response(code: Long): RecorderState {
        val start = target ?: return this
        return when (code) {
            0L -> copy(phase = if (start) RecorderPhase.ACTIVE else RecorderPhase.IDLE, since = if (start) since else null, target = null)
            10L -> copy(phase = RecorderPhase.ACTIVE, target = null)
            else -> RecorderState(RecorderPhase.CHECKING)
        }
    }

    fun report(status: Long?, durationSec: Long?, elapsed: Long, wall: Long): RecorderState {
        if (status != 0L && status != 1L && status != 2L) return this
        val active = status == 0L
        // An older query can complete just after a tap or its ACK. Recheck rather than flip the button.
        val expected = target ?: (phase == RecorderPhase.ACTIVE)
        if (active != expected && (target != null || (issuedAt != null && elapsed - issuedAt < 1200L))) return this
        val startTime = if (active) since ?: (wall - (durationSec ?: 0L).coerceIn(0, 86400) * 1000) else null
        return RecorderState(if (active) RecorderPhase.ACTIVE else RecorderPhase.IDLE, startTime, issuedAt)
    }
    fun timeout() = if (busy) RecorderState() else this
}

internal fun reconnectDelaySeconds(failures: Int, previousReadyMs: Long): Int {
    if (previousReadyMs >= 30_000) return 1
    return listOf(1, 2, 4, 8, 15, 30)[failures.coerceIn(0, 5)]
}
