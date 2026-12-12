package wtf.mahdi.glassesconnect.ai

import java.io.ByteArrayOutputStream

/** One session, serialized on the player thread. Arrival timestamps are captured before AudioTrack.write. */
internal class PcmReserve(private val rate: Int, initialMs: Int = 180) {
    private val pending = ByteArrayOutputStream()
    var targetMs = initialMs.coerceIn(120, 480)
        private set
    private var priming = true
    private var lastMs = -1L
    private var lastDurationMs = 0L
    private var stable = 0
    private var lastUnderruns = 0

    fun push(chunk: ByteArray, nowMs: Long, underruns: Int): ByteArray? {
        val late = if (lastMs < 0) 0 else nowMs - lastMs - lastDurationMs
        lastMs = nowMs
        lastDurationMs = chunk.size * 500L / rate
        val stalled = underruns > lastUnderruns
        lastUnderruns = underruns
        if (stalled || late > 45) {
            targetMs = (targetMs + maxOf(if (stalled) 120 else 60, late.coerceAtMost(200).toInt())).coerceAtMost(480)
            stable = 0
            // Refill only after a real starvation. Holding back audio mid-play causes its own gaps.
            if (stalled) priming = true
        } else if (++stable >= 6) {
            targetMs = maxOf(120, targetMs - 20)
            stable = 0
        }
        if (!priming) return chunk
        pending.write(chunk)
        if (pending.size() * 500L < rate * targetMs) return null
        priming = false
        return finish()
    }

    fun finish(): ByteArray? = if (pending.size() == 0) null else pending.toByteArray().also { pending.reset() }
}
