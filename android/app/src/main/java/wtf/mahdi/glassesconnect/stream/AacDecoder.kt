package wtf.mahdi.glassesconnect.stream

import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer

/**
 * Decodes RTMP FLV AAC tags (type 8) via Android MediaCodec and resamples to 16 kHz mono s16le PCM.
 * Thread-safe; caller may invoke [feed] from the RTMP thread and [reset]/[release] from the session thread.
 */
class AacDecoder(
    private val log: (String) -> Unit,
    private val onPcm: (ByteArray) -> Unit,
) {
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var config: Flv.AudioConfig? = null
    private var outRate = 48_000
    private var outChannels = 2
    private var unsupportedLogged = false

    fun feed(tag: ByteArray, timestampMs: Long) {
        val pcmChunks = mutableListOf<ByteArray>()
        synchronized(lock) {
            when (val a = Flv.parseAudio(tag)) {
                is Flv.AudioConfig -> {
                    if (config != a) {
                        log("RTMP: audio config AAC ${a.sampleRate} Hz ${a.channels} ch")
                        config = a
                        releaseCodec()
                        codec = createCodec(a)
                    }
                }
                is Flv.AudioFrame -> decodeFrame(a, timestampMs, pcmChunks)
                is Flv.UnsupportedAudio -> if (!unsupportedLogged) {
                    unsupportedLogged = true
                    log("RTMP: unsupported audio ${a.what}")
                }
                null -> Unit
            }
        }
        pcmChunks.forEach(onPcm)
    }

    fun reset() = synchronized(lock) {
        releaseCodec()
        config = null
        unsupportedLogged = false
    }

    fun release() = reset()

    private fun decodeFrame(frame: Flv.AudioFrame, timestampMs: Long, outChunks: MutableList<ByteArray>) {
        val cfg = config ?: return
        val c = codec ?: createCodec(cfg)?.also { codec = it } ?: return
        try {
            val inIdx = c.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val buf = c.getInputBuffer(inIdx) ?: return
                buf.clear()
                if (frame.data.size <= buf.capacity()) {
                    buf.put(frame.data)
                    c.queueInputBuffer(inIdx, 0, frame.data.size, timestampMs * 1000L, 0)
                } else {
                    c.queueInputBuffer(inIdx, 0, 0, timestampMs * 1000L, 0)
                }
            }
            val info = MediaCodec.BufferInfo()
            while (true) {
                val outIdx = c.dequeueOutputBuffer(info, 0)
                when {
                    outIdx >= 0 -> {
                        try {
                            if (info.size > 0) {
                                val outBuf = c.getOutputBuffer(outIdx)
                                if (outBuf != null) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    val raw = ByteArray(info.size)
                                    outBuf.get(raw)
                                    val pcm16k = PcmResampler.to16kMono(raw, outRate, outChannels)
                                    if (pcm16k.isNotEmpty()) outChunks += pcm16k
                                }
                            }
                        } finally {
                            c.releaseOutputBuffer(outIdx, false)
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = c.outputFormat
                        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) outRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) outChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        log("AAC: output $outRate Hz $outChannels ch")
                    }
                    else -> break
                }
            }
        } catch (e: Exception) {
            log("AAC: decoder error ${e.javaClass.simpleName}: ${e.message}")
            releaseCodec()
        }
    }

    private fun createCodec(cfg: Flv.AudioConfig): MediaCodec? {
        val c = runCatching { MediaCodec.createDecoderByType(MIME) }
            .getOrElse { log("AAC: no $MIME decoder: ${it.message}"); return null }
        return try {
            val format = MediaFormat.createAudioFormat(MIME, cfg.sampleRate, cfg.channels).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(cfg.specConfig))
                setInteger(MediaFormat.KEY_IS_ADTS, 0)
            }
            c.configure(format, null, null, 0)
            c.start()
            outRate = cfg.sampleRate
            outChannels = cfg.channels
            log("AAC: decoder ${c.name} started (${cfg.sampleRate} Hz ${cfg.channels} ch)")
            c
        } catch (e: Exception) {
            log("AAC: configure failed: ${e.message}")
            runCatching { c.release() }
            null
        }
    }

    private fun releaseCodec() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC // "audio/mp4a-latm"
    }
}
