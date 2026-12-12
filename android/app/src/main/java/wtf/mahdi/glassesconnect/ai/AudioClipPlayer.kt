package wtf.mahdi.glassesconnect.ai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRouting
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Plays encoded audio clips (MP3/WAV/OGG returned by the PC gateway or standalone TTS) through
 * Android [MediaPlayer] with [AudioAttributes.USAGE_MEDIA] + [AudioAttributes.CONTENT_TYPE_SPEECH]
 * so audio routes over Bluetooth A2DP to the glasses speakers identically to [PcmPlayer].
 *
 * When [context] is supplied, acquires [AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK] while
 * playing so background music/video ducks politely and restores automatically when finished.
 *
 * Supports both single-clip playback ([play]) and gapless FIFO streaming ([beginStream], [enqueue],
 * [finishStream]) with next-MediaPlayer pre-preparation and automatic fallback.
 */
class AudioClipPlayer(
    threadName: String,
    private val cacheDir: File,
    private val log: ((String) -> Unit)? = null,
    private val context: Context? = null,
) {
    private class StreamClip(
        val file: File,
        var player: MediaPlayer? = null,
        @Volatile var completed: Boolean = false,
    )

    private val thread = Executors.newSingleThreadExecutor { Thread(it, threadName) }
    private val generation = AtomicLong(0L)

    // Audio focus state (accessed only on [thread])
    private val audioManager: AudioManager? by lazy {
        runCatching {
            context?.applicationContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()
    }
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { /* transient ducking clip */ }
    private var focusHeld = false
    private var focusRequest: Any? = null // AudioFocusRequest on API 26+

    // Single-clip state
    private var player: MediaPlayer? = null
    private var routeListener: AudioRouting.OnRoutingChangedListener? = null
    private var tempFile: File? = null

    // Streaming FIFO queue state (accessed only on [thread])
    private var streamActive = false
    private var streamGen = 0L
    private var streamFinished = false
    private var firstStart: (() -> Unit)? = null
    private var streamOnComplete: (() -> Unit)? = null
    private var streamOnError: ((String) -> Unit)? = null
    private var currentClip: StreamClip? = null
    private var nextClip: StreamClip? = null
    private var linkedNextWithAndroid = false
    private val queue = ArrayDeque<StreamClip>()

    /**
     * Stops any active playback and plays [bytes] written to a temporary file in [cacheDir].
     * Callbacks fire only if this clip has not been interrupted by [stop], [beginStream], or a newer [play].
     */
    fun play(
        bytes: ByteArray,
        mime: String,
        onComplete: () -> Unit,
        onError: (String) -> Unit,
        requiredOutput: (() -> AudioDeviceInfo?)? = null,
    ) {
        val gen = generation.incrementAndGet()
        thread.execute {
            if (generation.get() != gen) return@execute
            releaseAll()
            if (bytes.isEmpty()) {
                onComplete()
                return@execute
            }
            val file = try {
                writeTempAudio(bytes, mime)
            } catch (e: Exception) {
                log?.invoke("AudioClipPlayer: temp write failed: ${e.message}")
                if (generation.get() == gen) onError(e.message ?: "Failed to cache audio")
                return@execute
            }
            tempFile = file

            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(speechAudioAttributes())
                    setOnCompletionListener { finished ->
                        thread.execute {
                            if (generation.get() != gen || player !== finished) return@execute
                            releaseAll()
                            onComplete()
                        }
                    }
                    setOnErrorListener { failed, what, extra ->
                        thread.execute {
                            if (generation.get() != gen || player !== failed) return@execute
                            releaseAll()
                            onError("MediaPlayer error ($what/$extra)")
                        }
                        true
                    }
                    setDataSource(file.absolutePath)
                    prepare()
                }
                if (generation.get() != gen) {
                    runCatching { mp.release() }
                    releaseAll()
                    return@execute
                }
                player = mp
                requestTransientDuckFocus()
                if (requiredOutput == null) {
                    mp.start()
                } else {
                    check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) { "Cannot verify audio route" }
                    val target = checkNotNull(requiredOutput()) { "Glasses audio unavailable" }
                    mp.setVolume(0f, 0f)
                    check(mp.setPreferredDevice(target)) { "Glasses audio route rejected" }
                    // The preferred device is only a request. Check the actual route while muted.
                    val listener = AudioRouting.OnRoutingChangedListener {
                        if (generation.get() == gen) thread.execute {
                            if (generation.get() == gen && player === mp && !mp.routedOnlyTo(target)) {
                                releaseAll()
                                onError("Glasses audio route changed")
                            }
                        }
                    }
                    routeListener = listener
                    mp.addOnRoutingChangedListener(listener, Handler(Looper.getMainLooper()))
                    mp.start()
                    // Some Bluetooth stacks expose the route shortly after start. Stay muted
                    // during this bounded wait on the clip worker, never on the UI thread.
                    for (attempt in 1..10) {
                        if (generation.get() != gen) return@execute
                        if (mp.routedOnlyTo(target)) break
                        Thread.sleep(10)
                    }
                    check(requiredOutput()?.id == target.id && mp.routedOnlyTo(target)) {
                        "Glasses audio route not confirmed"
                    }
                    if (mp.currentPosition > 30) mp.seekTo(0)
                    if (generation.get() == gen) mp.setVolume(1f, 1f)
                }
            } catch (e: Exception) {
                log?.invoke("AudioClipPlayer: playback failed: ${e.message}")
                releaseAll()
                if (generation.get() == gen) onError(e.message ?: "Playback failed")
            }
        }
    }

    /**
     * Starts a new streaming FIFO playback session. Call [enqueue] for each audio chunk and
     * [finishStream] once no more chunks will arrive; [onAllComplete] fires after the last chunk ends.
     */
    fun beginStream(
        onAllComplete: () -> Unit,
        onError: (String) -> Unit,
        onFirstStart: (() -> Unit)? = null,
    ) {
        val gen = generation.incrementAndGet()
        thread.execute {
            if (generation.get() != gen) return@execute
            releaseAll()
            requestTransientDuckFocus()
            streamActive = true
            streamGen = gen
            streamFinished = false
            firstStart = onFirstStart
            streamOnComplete = onAllComplete
            streamOnError = onError
        }
    }

    /** Appends an encoded audio chunk to the active streaming FIFO queue. */
    fun enqueue(bytes: ByteArray, mime: String) {
        val gen = generation.get()
        thread.execute {
            if (generation.get() != gen || !streamActive || streamGen != gen) return@execute
            if (bytes.isEmpty()) return@execute
            val file = try {
                writeTempAudio(bytes, mime)
            } catch (e: Exception) {
                log?.invoke("AudioClipPlayer: stream temp write failed: ${e.message}")
                failStream(gen, e.message ?: "Failed to cache audio chunk")
                return@execute
            }
            val clip = StreamClip(file)
            when {
                currentClip == null -> {
                    val mp = try {
                        prepareStreamPlayer(gen, clip)
                    } catch (e: Exception) {
                        log?.invoke("AudioClipPlayer: stream prepare failed: ${e.message}")
                        runCatching { clip.file.delete() }
                        failStream(gen, e.message ?: "Playback prepare failed")
                        return@execute
                    }
                    clip.player = mp
                    currentClip = clip
                    runCatching {
                        mp.start()
                        firstStart?.invoke()
                        firstStart = null
                    }.onFailure { e ->
                        log?.invoke("AudioClipPlayer: stream start failed: ${e.message}")
                        failStream(gen, e.message ?: "Playback failed")
                    }
                }
                nextClip == null -> attachNextClip(gen, clip)
                else -> queue.addLast(clip)
            }
        }
    }

    /** Signals that all chunks for the current stream have been enqueued. */
    fun finishStream() {
        val gen = generation.get()
        thread.execute {
            if (generation.get() != gen || !streamActive || streamGen != gen) return@execute
            streamFinished = true
            if (currentClip == null && nextClip == null && queue.isEmpty()) {
                val cb = streamOnComplete
                releaseAll()
                cb?.invoke()
            }
        }
    }

    /** Interrupts current single-clip or streaming playback and deletes all temp files. */
    fun stop() {
        generation.incrementAndGet()
        thread.execute { releaseAll() }
    }

    fun shutdown() {
        stop()
        thread.shutdown()
    }

    private fun prepareStreamPlayer(gen: Long, clip: StreamClip): MediaPlayer =
        MediaPlayer().apply {
            setAudioAttributes(speechAudioAttributes())
            setOnCompletionListener {
                clip.completed = true
                thread.execute { onStreamClipCompleted(gen, clip) }
            }
            setOnErrorListener { _, what, extra ->
                thread.execute {
                    if (generation.get() != gen || !streamActive || streamGen != gen) return@execute
                    failStream(gen, "MediaPlayer error ($what/$extra)")
                }
                true
            }
            setDataSource(clip.file.absolutePath)
            prepare()
        }

    private fun attachNextClip(gen: Long, next: StreamClip) {
        val mp = try {
            prepareStreamPlayer(gen, next)
        } catch (e: Exception) {
            log?.invoke("AudioClipPlayer: pre-prepare failed: ${e.message}")
            runCatching { next.file.delete() }
            failStream(gen, e.message ?: "Playback prepare failed")
            return
        }
        next.player = mp
        nextClip = next
        val curMp = currentClip?.player
        if (curMp != null && runCatching { curMp.isPlaying }.getOrDefault(false)) {
            runCatching { curMp.setNextMediaPlayer(mp) }
                .onSuccess { linkedNextWithAndroid = true }
                .onFailure { e ->
                    log?.invoke("AudioClipPlayer: setNextMediaPlayer fallback: ${e.message}")
                    linkedNextWithAndroid = false
                }
        } else {
            linkedNextWithAndroid = false
        }
    }

    private fun onStreamClipCompleted(gen: Long, clip: StreamClip) {
        if (generation.get() != gen || !streamActive || streamGen != gen) return
        if (clip !== currentClip) return
        releaseStreamClip(clip)
        currentClip = null

        val promoted = nextClip
        if (promoted != null) {
            nextClip = null
            val wasLinked = linkedNextWithAndroid
            linkedNextWithAndroid = false
            currentClip = promoted
            val alreadyPlaying = wasLinked && runCatching { promoted.player?.isPlaying == true }.getOrDefault(false)
            if (!alreadyPlaying && !promoted.completed) {
                runCatching { promoted.player?.start() }.onFailure { e ->
                    log?.invoke("AudioClipPlayer: fallback start failed: ${e.message}")
                    failStream(gen, e.message ?: "Playback failed")
                    return
                }
            }
            if (queue.isNotEmpty()) {
                attachNextClip(gen, queue.removeFirst())
            }
            return
        }

        if (queue.isNotEmpty()) {
            val head = queue.removeFirst()
            val mp = try {
                prepareStreamPlayer(gen, head)
            } catch (e: Exception) {
                log?.invoke("AudioClipPlayer: queued prepare failed: ${e.message}")
                runCatching { head.file.delete() }
                failStream(gen, e.message ?: "Playback failed")
                return
            }
            head.player = mp
            currentClip = head
            runCatching { mp.start() }.onFailure { e ->
                log?.invoke("AudioClipPlayer: queued start failed: ${e.message}")
                failStream(gen, e.message ?: "Playback failed")
                return
            }
            if (queue.isNotEmpty()) {
                attachNextClip(gen, queue.removeFirst())
            }
            return
        }

        if (streamFinished) {
            val cb = streamOnComplete
            releaseAll()
            cb?.invoke()
        }
    }

    private fun failStream(gen: Long, message: String) {
        val cb = streamOnError
        releaseAll()
        if (generation.get() == gen) cb?.invoke(message)
    }

    private fun writeTempAudio(bytes: ByteArray, mime: String): File {
        cacheDir.mkdirs()
        return File.createTempFile("gw_tts_", extensionForMime(mime), cacheDir).apply {
            writeBytes(bytes)
        }
    }

    private fun speechAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    private fun releaseStreamClip(clip: StreamClip) {
        clip.player?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        clip.player = null
        runCatching { clip.file.delete() }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun MediaPlayer.routedOnlyTo(target: AudioDeviceInfo): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 36) routedDevices.singleOrNull()?.id == target.id
        else routedDevice?.id == target.id
    }.getOrDefault(false)

    private fun releaseAll() {
        player?.let { mp ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                routeListener?.let { listener -> runCatching { mp.removeOnRoutingChangedListener(listener) } }
            }
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        player = null
        routeListener = null
        tempFile?.let { runCatching { it.delete() } }
        tempFile = null

        currentClip?.let(::releaseStreamClip)
        currentClip = null
        nextClip?.let(::releaseStreamClip)
        nextClip = null
        while (queue.isNotEmpty()) {
            releaseStreamClip(queue.removeFirst())
        }
        streamActive = false
        streamFinished = false
        linkedNextWithAndroid = false
        firstStart = null
        streamOnComplete = null
        streamOnError = null
        abandonAudioFocus()
    }

    private fun requestTransientDuckFocus() {
        if (focusHeld) return
        val am = audioManager ?: return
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
            log?.invoke("AudioClipPlayer: requestAudioFocus failed: ${e.message}")
        }
    }

    private fun abandonAudioFocus() {
        if (!focusHeld) return
        focusHeld = false
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (focusRequest as? AudioFocusRequest)?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        }.onFailure { e ->
            log?.invoke("AudioClipPlayer: abandonAudioFocus failed: ${e.message}")
        }
    }

    companion object {
        internal fun extensionForMime(mime: String): String = when {
            mime.contains("wav", ignoreCase = true) -> ".wav"
            mime.contains("ogg", ignoreCase = true) -> ".ogg"
            mime.contains("aac", ignoreCase = true) || mime.contains("mp4", ignoreCase = true) -> ".m4a"
            else -> ".mp3"
        }
    }
}
