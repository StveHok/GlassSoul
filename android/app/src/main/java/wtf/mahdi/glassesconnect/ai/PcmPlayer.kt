package wtf.mahdi.glassesconnect.ai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Streams mono s16le PCM chunks as media on its own thread (`AudioTrack.MODE_STREAM`).
 *
 * - [Output.Default] uses the default media route (BT A2DP / glasses when connected).
 * - [Output.PhoneSpeaker] forces the phone's built-in speaker via [AudioTrack.setPreferredDevice].
 * - Acquires [AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK] while playing when [audioManager] or
 *   [context] is provided, and abandons focus cleanly on completion or [stop].
 * - Provides generation-guarded streaming ([beginPcmStream], [enqueuePcm], [finishPcmStream]) with
 *   odd-byte alignment, loop-checked `AudioTrack.write()` frame accounting, drain-before-complete,
 *   and instant millisecond interruption on [stop].
 */
class PcmPlayer(
    threadName: String,
    audioManager: AudioManager? = null,
    private val log: ((String) -> Unit)? = null,
    private val context: Context? = null,
) {
    enum class Output { Default, PhoneSpeaker }

    private val resolvedAudioManager: AudioManager? by lazy {
        audioManager ?: runCatching {
            context?.applicationContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()
    }

    private val thread = Executors.newSingleThreadExecutor { Thread(it, threadName) }
    private val generation = AtomicLong(0L)
    private val trackLock = Any()

    private var track: AudioTrack? = null
    private var trackRate = 0
    private var trackOutput = Output.Default
    private var desiredOutput = Output.Default
    private var bytesWritten = 0L
    private var pendingOddByte: Byte? = null

    // Audio focus state (accessed only on [thread])
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { /* transient ducking stream */ }
    private var focusHeld = false
    private var focusRequest: Any? = null // AudioFocusRequest on API 26+

    // Generation-guarded streaming session state (accessed only on [thread])
    private var reserve: PcmReserve? = null
    private var nextReserveMs = 180
    private var firstArrival = -1L
    private var streamActive = false
    private var streamGen = 0L
    private var streamSampleRate = 0
    private var firstStart: (() -> Unit)? = null
    private var streamOnComplete: (() -> Unit)? = null
    private var streamOnError: ((String) -> Unit)? = null

    fun setOutput(output: Output) = thread.execute {
        if (desiredOutput == output) return@execute
        desiredOutput = output
        releaseTrack()
    }

    /**
     * Begins a generation-guarded PCM16 streaming session (e.g. MiMo-V2.5-TTS 24 kHz live chunks).
     * Call [enqueuePcm] for each chunk and [finishPcmStream] when done; [onAllComplete] fires ONLY
     * after the queued audio finishes draining through `AudioTrack` without interruption.
     */
    fun beginPcmStream(
        sampleRate: Int,
        onAllComplete: () -> Unit,
        onError: (String) -> Unit = {},
        onFirstStart: (() -> Unit)? = null,
    ): Long {
        val gen = generation.incrementAndGet()
        pauseAndFlushActiveTrack()
        thread.execute {
            if (generation.get() != gen) return@execute
            releaseTrack()
            requestTransientDuckFocus()
            streamActive = true
            streamGen = gen
            streamSampleRate = sampleRate
            firstArrival = -1L
            reserve = PcmReserve(sampleRate, nextReserveMs)
            firstStart = onFirstStart
            streamOnComplete = onAllComplete
            streamOnError = onError
        }
        return gen
    }

    /** Appends raw s16le PCM bytes to the active streaming session (odd-byte aligned, generation-guarded). */
    fun enqueuePcm(bytes: ByteArray) {
        val gen = generation.get()
        enqueuePcm(bytes, gen)
    }

    /** Appends raw s16le PCM bytes only if [expectedGen] is still the active streaming generation. */
    fun enqueuePcm(bytes: ByteArray, expectedGen: Long) {
        if (bytes.isEmpty()) return
        val arrival = android.os.SystemClock.elapsedRealtime()
        thread.execute {
            if (generation.get() != expectedGen || !streamActive || streamGen != expectedGen) return@execute
            if (firstArrival < 0L) firstArrival = arrival
            val block = reserve?.push(bytes, arrival, track?.underrunCount ?: 0) ?: return@execute
            val err = playChunk(block, streamSampleRate, expectedGen)
            if (err != null) {
                failStream(expectedGen, err)
            }
        }
    }

    /**
     * Signals that no more PCM chunks will be enqueued for the current stream, waits for hardware
     * playback to drain completely, releases the track & audio focus, and then fires `onAllComplete`.
     */
    fun finishPcmStream() {
        val gen = generation.get()
        finishPcmStream(gen)
    }

    fun finishPcmStream(expectedGen: Long) {
        thread.execute {
            if (generation.get() != expectedGen || !streamActive || streamGen != expectedGen) return@execute
            reserve?.finish()?.let { tail ->
                playChunk(tail, streamSampleRate, expectedGen)?.let { error ->
                    failStream(expectedGen, error)
                    return@execute
                }
            }
            drainNow(expectedGen)
            if (generation.get() == expectedGen) {
                log?.invoke("PCM 完成 · 缓冲 ${reserve?.targetMs}ms · 欠载 ${track?.underrunCount ?: 0} 次")
            }
            if (generation.get() != expectedGen || !streamActive || streamGen != expectedGen) return@execute
            val cb = streamOnComplete
            releaseTrack()
            cb?.invoke()
        }
    }

    fun stop() {
        generation.incrementAndGet()
        pauseAndFlushActiveTrack()
        thread.execute { releaseTrack() }
    }

    fun shutdown() {
        stop()
        thread.shutdown()
    }

    private fun pauseAndFlushActiveTrack() {
        synchronized(trackLock) {
            track?.let { t ->
                runCatching {
                    t.pause()
                    t.flush()
                }
            }
        }
    }

    private fun playChunk(pcm: ByteArray, rate: Int, expectedGen: Long): String? {
        if (pcm.isEmpty()) return null
        if (generation.get() != expectedGen) return null

        // Ensure track BEFORE odd-byte alignment so lazy track creation (or rate/output switch)
        // resets any stale carry byte from a prior stream without dropping the current chunk's carry.
        val activeTrack = try {
            ensureTrack(rate)
        } catch (e: Exception) {
            log?.invoke("PcmPlayer: AudioTrack init failed: ${e.message}")
            return e.message ?: "AudioTrack initialization failed"
        }

        val aligned = alignOddBytes(pcm)
        if (aligned.isEmpty()) return null

        val outcome = writeAllPcmBytes(
            bytes = aligned,
            isCancelled = { generation.get() != expectedGen },
            writer = { data, offset, length ->
                val written = activeTrack.write(data, offset, length)
                if (written > 0 && generation.get() == expectedGen) {
                    firstStart?.invoke()
                    firstStart = null
                }
                written
            },
        )
        bytesWritten += outcome.bytesWritten
        if (outcome.errorCode != 0 && generation.get() == expectedGen) {
            log?.invoke("PcmPlayer: AudioTrack.write returned ${outcome.errorCode}")
            return "AudioTrack write error (${outcome.errorCode})"
        }
        return null
    }

    private fun ensureTrack(rate: Int): AudioTrack {
        val existing = track
        if (existing != null && trackRate == rate && trackOutput == desiredOutput) {
            if (!focusHeld) requestTransientDuckFocus()
            return existing
        }

        releaseTrackOnly()
        requestTransientDuckFocus()

        val out = desiredOutput
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(rate / 5)
        val t = AudioTrack.Builder()
            .setAudioAttributes(speechAudioAttributes())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(min, rate / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        when (out) {
            Output.PhoneSpeaker -> {
                val speaker = resolvedAudioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    val ok = t.setPreferredDevice(speaker)
                    log?.invoke("Audio: preferred PhoneSpeaker (${speaker.productName}) ok=$ok")
                } else {
                    log?.invoke("Audio: built-in speaker not found")
                }
            }
            Output.Default -> {
                t.setPreferredDevice(null)
                log?.invoke("Audio: default output (A2DP)")
            }
        }

        if (firstArrival >= 0L) log?.invoke("PCM 开播 · 预缓冲 ${android.os.SystemClock.elapsedRealtime() - firstArrival}ms")
        t.play()
        synchronized(trackLock) {
            track = t
        }
        trackRate = rate
        trackOutput = out
        bytesWritten = 0L
        pendingOddByte = null
        return t
    }

    private fun alignOddBytes(input: ByteArray): ByteArray {
        val (aligned, nextCarry) = alignOddPcmBytes(pendingOddByte, input)
        pendingOddByte = nextCarry
        return aligned
    }

    private fun failStream(gen: Long, message: String) {
        val cb = streamOnError
        releaseTrack()
        if (generation.get() == gen) cb?.invoke(message)
    }

    private fun releaseTrackOnly() {
        val old = synchronized(trackLock) {
            val t = track
            track = null
            t
        }
        old?.let {
            runCatching {
                it.pause()
                it.flush()
                it.release()
            }
        }
        trackRate = 0
        bytesWritten = 0L
        pendingOddByte = null
    }

    private fun releaseTrack() {
        releaseTrackOnly()
        reserve?.let { nextReserveMs = it.targetMs }
        reserve = null
        streamActive = false
        streamGen = 0L
        streamSampleRate = 0
        firstStart = null
        streamOnComplete = null
        streamOnError = null
        abandonAudioFocus()
    }

    private fun drainNow(expectedGen: Long) {
        val t = track ?: return
        val targetFrames = bytesWritten / 2L
        if (targetFrames <= 0L) return

        val deadline = System.currentTimeMillis() + MAX_DRAIN_MS
        var lastHead = -1L
        var lastAdvanceMs = System.currentTimeMillis()

        while (System.currentTimeMillis() < deadline) {
            if (generation.get() != expectedGen) return
            val playState = runCatching { t.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
            if (playState != AudioTrack.PLAYSTATE_PLAYING) return
            val head = runCatching { t.playbackHeadPosition.toLong() and 0xffffffffL }.getOrDefault(targetFrames)
            if (head >= targetFrames) return
            val now = System.currentTimeMillis()
            if (head != lastHead) {
                lastHead = head
                lastAdvanceMs = now
            } else if (now - lastAdvanceMs >= STALL_DRAIN_MS) {
                log?.invoke("PcmPlayer: drain stalled at $head/$targetFrames frames; finishing")
                return
            }
            try {
                Thread.sleep(DRAIN_POLL_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun speechAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    private fun requestTransientDuckFocus() {
        if (focusHeld) return
        val am = resolvedAudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(speechAudioAttributes())
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                val res = am.requestAudioFocus(req)
                if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focusRequest = req
                    focusHeld = true
                }
            } else {
                @Suppress("DEPRECATION")
                val res = am.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                )
                if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focusHeld = true
                }
            }
        }.onFailure { e ->
            log?.invoke("PcmPlayer: requestAudioFocus failed: ${e.message}")
        }
    }

    private fun abandonAudioFocus() {
        if (!focusHeld) return
        focusHeld = false
        val am = resolvedAudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (focusRequest as? AudioFocusRequest)?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        }.onFailure { e ->
            log?.invoke("PcmPlayer: abandonAudioFocus failed: ${e.message}")
        }
    }

    internal data class WriteOutcome(
        val bytesWritten: Long,
        val errorCode: Int = 0,
    ) {
        val framesWritten: Long
            get() = bytesWritten / 2L
    }

    companion object {
        private const val MAX_DRAIN_MS = 30_000L
        private const val STALL_DRAIN_MS = 1_500L
        private const val DRAIN_POLL_MS = 20L

        /**
         * Pure-JVM helper aligning odd-length PCM16 buffers with a 1-byte carry.
         * Returns `(evenAlignedBytes, nextCarryByte)`.
         */
        internal fun alignOddPcmBytes(carry: Byte?, input: ByteArray): Pair<ByteArray, Byte?> {
            if (input.isEmpty()) return ByteArray(0) to carry
            val combined = if (carry != null) {
                ByteArray(input.size + 1).also { out ->
                    out[0] = carry
                    System.arraycopy(input, 0, out, 1, input.size)
                }
            } else {
                input
            }
            if (combined.size == 1) {
                return ByteArray(0) to combined[0]
            }
            return if (combined.size % 2 != 0) {
                combined.copyOf(combined.size - 1) to combined[combined.lastIndex]
            } else {
                combined to null
            }
        }

        /**
         * Pure-JVM write loop handling partial writes and accurate byte/frame accounting.
         */
        internal fun writeAllPcmBytes(
            bytes: ByteArray,
            isCancelled: () -> Boolean,
            writer: (ByteArray, Int, Int) -> Int,
        ): WriteOutcome {
            var offset = 0
            var writtenTotal = 0L
            while (offset < bytes.size) {
                if (isCancelled()) break
                val written = writer(bytes, offset, bytes.size - offset)
                if (written <= 0) {
                    return WriteOutcome(bytesWritten = writtenTotal, errorCode = if (written == 0) -1 else written)
                }
                offset += written
                writtenTotal += written.toLong()
            }
            return WriteOutcome(bytesWritten = writtenTotal, errorCode = 0)
        }
    }
}
