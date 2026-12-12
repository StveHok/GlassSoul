package wtf.mahdi.glassesconnect.ai

import kotlin.math.sqrt

/**
 * Pure-Kotlin adaptive energy-based voice activity detector (VAD) for 16 kHz mono s16le PCM.
 *
 * Tuned for Xiaomi AI Glasses mSBC streams whose on-device DSP noise gate suppresses silence
 * near zero while keeping quiet indoor speech around 120-400 RMS:
 * - Tracks an adaptive noise floor while waiting for speech so noisy rooms do not false-trigger.
 * - Uses a leaky onset counter so brief syllable/consonant dips do not wipe speech onset.
 * - After speech onset, triggers [Event.SpeechEnded] once consecutive silence lasts [endSilenceMs].
 * - Triggers [Event.NoSpeechTimeout] if no speech occurs within [noSpeechTimeoutMs].
 * - Caps total capture at [maxDurationMs] with [Event.MaxDurationReached].
 */
class SilenceVad(
    val sampleRate: Int = 16_000,
    val speechThresholdRms: Double = 85.0,
    val silenceThresholdRms: Double = 55.0,
    val minSpeechMs: Long = 80L,
    val endSilenceMs: Long = 1_500L,
    val noSpeechTimeoutMs: Long = 8_000L,
    val maxDurationMs: Long = 20_000L,
    val frameMs: Int = 20,
) {
    enum class Event {
        Continue,
        SpeechEnded,
        NoSpeechTimeout,
        MaxDurationReached,
    }

    private val frameSamples = maxOf(1, sampleRate * frameMs / 1000)
    private var activeEndSilenceMs: Long = endSilenceMs
    private var activeNoSpeechTimeoutMs: Long = noSpeechTimeoutMs
    private var totalSamples = 0L
    private var onsetSamples = 0L
    private var silenceSamples = 0L
    private var speechDetected = false
    private var floorInitialized = false

    var peakRms: Double = 0.0; private set
    var noiseFloorRms: Double = 0.0; private set

    val hasSpeech: Boolean get() = speechDetected
    val totalDurationMs: Long get() = totalSamples * 1000L / sampleRate
    val currentEndSilenceMs: Long get() = activeEndSilenceMs
    val currentNoSpeechTimeoutMs: Long get() = activeNoSpeechTimeoutMs

    val effectiveSpeechThreshold: Double
        get() = maxOf(speechThresholdRms, minOf(600.0, noiseFloorRms * 1.8))

    val effectiveSilenceThreshold: Double
        get() = maxOf(silenceThresholdRms, minOf(450.0, noiseFloorRms * 1.35))

    fun reset(
        endSilenceMs: Long = this.endSilenceMs,
        noSpeechTimeoutMs: Long = this.noSpeechTimeoutMs,
    ) {
        activeEndSilenceMs = maxOf(100L, endSilenceMs)
        activeNoSpeechTimeoutMs = maxOf(500L, noSpeechTimeoutMs)
        totalSamples = 0L
        onsetSamples = 0L
        silenceSamples = 0L
        speechDetected = false
        floorInitialized = false
        peakRms = 0.0
        noiseFloorRms = 0.0
    }

    /**
     * Feeds 16-bit little-endian mono PCM bytes and returns the first terminal event triggered,
     * or [Event.Continue] to keep listening.
     */
    fun feed(pcm: ByteArray, length: Int = pcm.size): Event {
        val sampleCount = minOf(length, pcm.size) / 2
        if (sampleCount <= 0) return Event.Continue

        var offset = 0
        while (offset < sampleCount) {
            val count = minOf(frameSamples, sampleCount - offset)
            val rms = computeRms(pcm, offset, count)
            if (rms > peakRms) peakRms = rms
            totalSamples += count
            val elapsedMs = totalSamples * 1000L / sampleRate

            if (!speechDetected) {
                val speechThresh = effectiveSpeechThreshold
                if (rms < 250.0) {
                    if (!floorInitialized) {
                        noiseFloorRms = rms
                        floorInitialized = true
                    } else if (rms < speechThresh) {
                        noiseFloorRms = noiseFloorRms * 0.9 + rms * 0.1
                    }
                }
                val updatedSpeechThresh = effectiveSpeechThreshold
                if (rms >= updatedSpeechThresh) {
                    onsetSamples += count
                    if (onsetSamples * 1000L / sampleRate >= minSpeechMs) {
                        speechDetected = true
                        silenceSamples = 0L
                    }
                } else {
                    onsetSamples = maxOf(0L, onsetSamples - count / 2)
                }
                if (!speechDetected && elapsedMs >= activeNoSpeechTimeoutMs) {
                    return Event.NoSpeechTimeout
                }
            } else {
                if (rms >= effectiveSilenceThreshold) {
                    silenceSamples = 0L
                } else {
                    silenceSamples += count
                    if (silenceSamples * 1000L / sampleRate >= activeEndSilenceMs) {
                        return Event.SpeechEnded
                    }
                }
            }

            if (elapsedMs >= maxDurationMs) {
                return if (speechDetected) Event.MaxDurationReached else Event.NoSpeechTimeout
            }
            offset += count
        }
        return Event.Continue
    }

    companion object {
        internal fun computeRms(pcm: ByteArray, sampleOffset: Int, sampleCount: Int): Double {
            if (sampleCount <= 0) return 0.0
            var sumSq = 0.0
            for (i in 0 until sampleCount) {
                val idx = (sampleOffset + i) * 2
                val raw = (pcm[idx].toInt() and 0xFF) or (pcm[idx + 1].toInt() shl 8)
                val s = raw.toShort().toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / sampleCount)
        }
    }
}
