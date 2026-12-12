package wtf.mahdi.glassesconnect.stream

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Off-screen H.264/HEVC → periodic JPEG sampler for Gemini Live video chat.
 * Uses MediaCodec with surface = null (YUV_420_888 output), so it keeps running with the phone screen off.
 * Decoding runs on a dedicated single-thread executor and JPEG compression runs on a separate executor (dropping
 * if still busy), so RTMP socket reads never stall.
 */
class FrameSampler(
    private val intervalMs: Long = 1000L,
    private val jpegQuality: Int = 70,
    private val maxWidth: Int = 768,
    private val log: (String) -> Unit,
    private val onFrame: (ByteArray) -> Unit,
) {
    private val decodeExec = Executors.newSingleThreadExecutor { Thread(it, "frame-sampler-dec") }
    private val encodeExec = Executors.newSingleThreadExecutor { Thread(it, "frame-sampler-enc") }
    private val encoding = AtomicBoolean(false)
    @Volatile private var closed = false

    // Accessed only on decodeExec:
    private var codec: MediaCodec? = null
    private var config: Flv.Config? = null
    private var initWidth = 640
    private var initHeight = 480
    private var lastEmittedMs = 0L

    fun onConfig(cfg: Flv.Config, width: Int, height: Int) {
        if (closed) return
        decodeExec.execute {
            if (closed) return@execute
            if (width > 0 && height > 0) {
                initWidth = width
                initHeight = height
            }
            val same = config?.let { old ->
                old.codec == cfg.codec && old.lengthSize == cfg.lengthSize && old.nalus.size == cfg.nalus.size &&
                    old.nalus.zip(cfg.nalus).all { (a, b) -> a.contentEquals(b) }
            } == true
            if (!same) {
                config = cfg
                releaseCodec()
            }
        }
    }

    fun onFrame(frame: Flv.Frame, timestampMs: Long) {
        if (closed) return
        decodeExec.execute {
            if (closed) return@execute
            decodeFrame(frame, timestampMs)
        }
    }

    fun reset() {
        if (closed) return
        decodeExec.execute {
            releaseCodec()
            config = null
            lastEmittedMs = 0L
        }
    }

    fun release() {
        if (closed) return
        closed = true
        decodeExec.execute {
            releaseCodec()
            config = null
        }
        decodeExec.shutdown()
        encodeExec.shutdown()
    }

    private fun decodeFrame(frame: Flv.Frame, timestampMs: Long) {
        val cfg = config ?: return
        val c = codec ?: run {
            if (!frame.key) return
            createCodec(cfg) ?: return
        }.also { codec = it }

        try {
            val annexB = Flv.annexB(frame.data, cfg.lengthSize)
            if (annexB.isEmpty()) return
            val inIdx = c.dequeueInputBuffer(20_000)
            if (inIdx >= 0) {
                val buf = c.getInputBuffer(inIdx) ?: return
                buf.clear()
                if (annexB.size <= buf.capacity()) {
                    buf.put(annexB)
                    val flags = if (frame.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    c.queueInputBuffer(inIdx, 0, annexB.size, timestampMs * 1000L, flags)
                } else {
                    c.queueInputBuffer(inIdx, 0, 0, timestampMs * 1000L, 0)
                }
            }
            drain(c)
        } catch (e: Exception) {
            log("FrameSampler: decoder error ${e.javaClass.simpleName}: ${e.message}")
            releaseCodec()
        }
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = c.dequeueOutputBuffer(info, 0)
            when {
                outIdx >= 0 -> {
                    val now = System.currentTimeMillis()
                    val shouldSample = (lastEmittedMs == 0L || now - lastEmittedMs >= intervalMs) && !encoding.get()
                    if (shouldSample) {
                        var nv21: ByteArray? = null
                        var w = 0
                        var h = 0
                        var image: Image? = null
                        try {
                            image = c.getOutputImage(outIdx)
                            if (image != null) {
                                val extracted = extractNv21(image, maxWidth)
                                if (extracted != null) {
                                    nv21 = extracted.first
                                    w = extracted.second
                                    h = extracted.third
                                    lastEmittedMs = now
                                }
                            }
                        } finally {
                            runCatching { image?.close() }
                            c.releaseOutputBuffer(outIdx, false)
                        }
                        if (nv21 != null && w > 0 && h > 0 && encoding.compareAndSet(false, true)) {
                            val bytes = nv21
                            val width = w
                            val height = h
                            runCatching {
                                encodeExec.execute {
                                    try {
                                        if (closed) return@execute
                                        val baos = ByteArrayOutputStream(32 * 1024)
                                        val yuv = YuvImage(bytes, ImageFormat.NV21, width, height, null)
                                        if (yuv.compressToJpeg(Rect(0, 0, width, height), jpegQuality, baos)) {
                                            val jpeg = baos.toByteArray()
                                            if (jpeg.isNotEmpty() && !closed) onFrame(jpeg)
                                        }
                                    } catch (e: Exception) {
                                        log("FrameSampler: JPEG encode error: ${e.message}")
                                    } finally {
                                        encoding.set(false)
                                    }
                                }
                            }.onFailure { encoding.set(false) }
                        }
                    } else {
                        c.releaseOutputBuffer(outIdx, false)
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    log("FrameSampler: output format ${f.getInteger(MediaFormat.KEY_WIDTH)}x${f.getInteger(MediaFormat.KEY_HEIGHT)}")
                }
                else -> return
            }
        }
    }

    private fun createCodec(cfg: Flv.Config): MediaCodec? {
        fun format(lowLatency: Boolean) = MediaFormat.createVideoFormat(cfg.codec.mime, initWidth, initHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            if (cfg.codec == Flv.Codec.AVC) {
                val sps = cfg.nalus.filter { it.isNotEmpty() && it[0].toInt() and 31 == 7 }
                val pps = cfg.nalus.filter { it.isNotEmpty() && it[0].toInt() and 31 == 8 }
                if (sps.isNotEmpty()) setByteBuffer("csd-0", ByteBuffer.wrap(Flv.annexB(sps)))
                if (pps.isNotEmpty()) setByteBuffer("csd-1", ByteBuffer.wrap(Flv.annexB(pps)))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(Flv.annexB(cfg.nalus)))
            }
            if (lowLatency && Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        for (lowLatency in listOf(true, false)) {
            val c = runCatching { MediaCodec.createDecoderByType(cfg.codec.mime) }
                .getOrElse { log("FrameSampler: no ${cfg.codec.mime} decoder: ${it.message}"); return null }
            try {
                c.configure(format(lowLatency), null, null, 0)
                c.start()
                log("FrameSampler: decoder ${c.name} started (${initWidth}x$initHeight)")
                return c
            } catch (e: Exception) {
                log("FrameSampler: configure failed (lowLatency=$lowLatency): ${e.message}")
                runCatching { c.release() }
            }
        }
        return null
    }

    private fun releaseCodec() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    companion object {
        /**
         * Converts a YUV_420_888 [Image] to NV21, honoring cropRect, rowStride, and pixelStride,
         * and downscaling proportionally when wider than [maxWidth].
         */
        private fun extractNv21(image: Image, maxWidth: Int): Triple<ByteArray, Int, Int>? {
            val planes = image.planes
            if (planes.size < 3) return null
            val crop = image.cropRect.let { if (it.width() > 0 && it.height() > 0) it else Rect(0, 0, image.width, image.height) }
            val srcW = crop.width() and 1.inv()
            val srcH = crop.height() and 1.inv()
            if (srcW <= 0 || srcH <= 0) return null

            val scaleDown = srcW > maxWidth && maxWidth >= 2
            val dstW = if (scaleDown) (maxWidth and 1.inv()) else srcW
            val dstH = if (scaleDown) (((srcH * dstW) / srcW) and 1.inv()).coerceAtLeast(2) else srcH
            val nv21 = ByteArray(dstW * dstH * 3 / 2)

            val yPlane = planes[0]
            val uPlane = planes[1]
            val vPlane = planes[2]
            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val yRowStride = yPlane.rowStride
            val yPixStride = yPlane.pixelStride
            val uRowStride = uPlane.rowStride
            val uPixStride = uPlane.pixelStride
            val vRowStride = vPlane.rowStride
            val vPixStride = vPlane.pixelStride

            if (!scaleDown && yPixStride == 1) {
                for (row in 0 until dstH) {
                    yBuf.position((crop.top + row) * yRowStride + crop.left)
                    yBuf.get(nv21, row * dstW, dstW)
                }
            } else {
                var dstIdx = 0
                for (row in 0 until dstH) {
                    val sy = crop.top + if (scaleDown) (row * srcH) / dstH else row
                    val rowBase = sy * yRowStride
                    for (col in 0 until dstW) {
                        val sx = crop.left + if (scaleDown) (col * srcW) / dstW else col
                        nv21[dstIdx++] = yBuf.get(rowBase + sx * yPixStride)
                    }
                }
            }

            val chromaW = dstW / 2
            val chromaH = dstH / 2
            val srcChromaW = srcW / 2
            val srcChromaH = srcH / 2
            val cropLeftC = crop.left / 2
            val cropTopC = crop.top / 2
            var uvDst = dstW * dstH
            val uLimit = uBuf.limit() - 1
            val vLimit = vBuf.limit() - 1
            for (row in 0 until chromaH) {
                val sy = cropTopC + if (scaleDown) (row * srcChromaH) / chromaH else row
                val uRow = sy * uRowStride
                val vRow = sy * vRowStride
                for (col in 0 until chromaW) {
                    val sx = cropLeftC + if (scaleDown) (col * srcChromaW) / chromaW else col
                    val vPos = (vRow + sx * vPixStride).coerceIn(0, vLimit)
                    val uPos = (uRow + sx * uPixStride).coerceIn(0, uLimit)
                    nv21[uvDst++] = vBuf.get(vPos)
                    nv21[uvDst++] = uBuf.get(uPos)
                }
            }
            return Triple(nv21, dstW, dstH)
        }
    }
}
