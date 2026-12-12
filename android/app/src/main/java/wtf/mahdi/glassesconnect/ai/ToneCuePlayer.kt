package wtf.mahdi.glassesconnect.ai

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Plays ultra-lightweight pure-Kotlin synthesized 16 kHz mono PCM confirmation tones asynchronously
 * over the default media audio route (Bluetooth A2DP to the glasses) with 0 ms caller blocking.
 */
class ToneCuePlayer(
    threadName: String = "ai-tone",
    private val log: ((String) -> Unit)? = null,
) {
    private val thread = Executors.newSingleThreadExecutor { Thread(it, threadName) }
    private val uploadAckPcm: ByteArray by lazy { generateUploadAckPcm() }
    private val exitCuePcm: ByteArray by lazy { generateExitCuePcm() }
    private val listenReadyPcm: ByteArray by lazy { buildListenReadyPcm() }
    private var listenReadyPlayback: Future<*>? = null

    /** 40 ms A2DP pre-silence + 100 ms soft rising chime (660 Hz -> 880 Hz). */
    fun playUploadAck() {
        runCatching {
            thread.execute { playPcmBlocking(uploadAckPcm, "uploadAck") }
        }
    }

    /** 40 ms A2DP pre-silence + 110 ms soft low descending tone (520 Hz -> 390 Hz). */
    fun playExitCue() {
        runCatching {
            thread.execute { playPcmBlocking(exitCuePcm, "exitCue") }
        }
    }

    /** 30 ms A2DP pre-silence + 75 ms soft G5 chime. */
    fun playListenReady() {
        runCatching {
            listenReadyPlayback = thread.submit { playPcmBlocking(listenReadyPcm, "listenReady") }
        }
    }

    fun stopListenReady() {
        listenReadyPlayback?.cancel(true)
        listenReadyPlayback = null
    }

    fun shutdown() {
        thread.shutdownNow()
    }

    private fun playPcmBlocking(pcm: ByteArray, label: String) {
        var track: AudioTrack? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val tailSilence = ByteArray(SAMPLE_RATE * 2 * POST_SILENCE_MS / 1000)
            val bufferBytes = maxOf(minBuf, pcm.size + tailSilence.size)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            val writtenMain = track.write(pcm, 0, pcm.size)
            val writtenTail = track.write(tailSilence, 0, tailSilence.size)
            val totalFrames = (maxOf(0, writtenMain) + maxOf(0, writtenTail)) / 2L
            val expectedMs = totalFrames * 1000L / SAMPLE_RATE
            val deadline = System.currentTimeMillis() + expectedMs + 250L
            while (System.currentTimeMillis() < deadline &&
                (track.playbackHeadPosition.toLong() and 0xffffffffL) < totalFrames
            ) {
                Thread.sleep(15)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log?.invoke("ToneCuePlayer($label): ${e.message}")
        } finally {
            track?.let { t ->
                runCatching { t.pause() }
                runCatching { t.flush() }
                runCatching { t.stop() }
                runCatching { t.release() }
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val PRE_SILENCE_MS = 40
        private const val POST_SILENCE_MS = 40

        const val UPLOAD_DURATION_MS = 100
        const val UPLOAD_START_HZ = 660.0
        const val UPLOAD_END_HZ = 880.0
        const val UPLOAD_AMPLITUDE = 0.16

        const val EXIT_DURATION_MS = 110
        const val EXIT_START_HZ = 520.0
        const val EXIT_END_HZ = 390.0
        const val EXIT_AMPLITUDE = 0.15

        /** Pure-JVM PCM generator for the follow-up mic ready chime. */
        internal fun buildListenReadyPcm(): ByteArray = synthesizeChirpPcm(
            preSilenceMs = 30,
            durationMs = 75,
            startHz = 784.0,
            endHz = 784.0,
            amplitude = 0.14,
        )

        /** Pure-JVM PCM generator for the 0.1 s soft rising upload confirmation chime. */
        internal fun generateUploadAckPcm(): ByteArray = synthesizeChirpPcm(
            preSilenceMs = PRE_SILENCE_MS,
            durationMs = UPLOAD_DURATION_MS,
            startHz = UPLOAD_START_HZ,
            endHz = UPLOAD_END_HZ,
            amplitude = UPLOAD_AMPLITUDE,
            sampleRate = SAMPLE_RATE,
        )

        /** Pure-JVM PCM generator for the 0.11 s soft low descending exit cue. */
        internal fun generateExitCuePcm(): ByteArray = synthesizeChirpPcm(
            preSilenceMs = PRE_SILENCE_MS,
            durationMs = EXIT_DURATION_MS,
            startHz = EXIT_START_HZ,
            endHz = EXIT_END_HZ,
            amplitude = EXIT_AMPLITUDE,
            sampleRate = SAMPLE_RATE,
        )

        /**
         * Generates 16-bit little-endian mono PCM containing [preSilenceMs] leading zeros followed by a
         * Hann-windowed linear frequency sweep from [startHz] to [endHz].
         */
        internal fun synthesizeChirpPcm(
            preSilenceMs: Int,
            durationMs: Int,
            startHz: Double,
            endHz: Double,
            amplitude: Double,
            sampleRate: Int = SAMPLE_RATE,
        ): ByteArray {
            val preSamples = maxOf(0, sampleRate * preSilenceMs / 1000)
            val toneSamples = maxOf(0, sampleRate * durationMs / 1000)
            val totalSamples = preSamples + toneSamples
            val out = ByteArray(totalSamples * 2)
            if (toneSamples <= 0) return out

            val clampedAmp = amplitude.coerceIn(0.0, 1.0)
            val totalSec = toneSamples.toDouble() / sampleRate
            val freqSlope = (endHz - startHz) / totalSec
            val denom = maxOf(1, toneSamples - 1).toDouble()

            for (i in 0 until toneSamples) {
                val t = i.toDouble() / sampleRate
                val phase = 2.0 * PI * (startHz * t + 0.5 * freqSlope * t * t)
                val hann = 0.5 * (1.0 - cos(2.0 * PI * i / denom))
                val sample = (32767.0 * clampedAmp * hann * sin(phase))
                    .roundToInt()
                    .coerceIn(-32768, 32767)
                val byteIdx = (preSamples + i) * 2
                out[byteIdx] = (sample and 0xFF).toByte()
                out[byteIdx + 1] = ((sample shr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}
