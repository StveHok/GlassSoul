package wtf.mahdi.glassesconnect.soul.companion

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import wtf.mahdi.glassesconnect.soul.asr.encodePcm16MonoWav

/** Decode a bounded window at a time. Alignment is based on PCM frames, not file size. */
internal class Segmenter(private val consume: (Int,Long,Long,ShortArray)->Unit) {
    private val samples = ShortArray(16000 * 20)
    private var size = 0
    private var phase = 0
    private var index = 0
    private var emitted = 0L
    fun sample(value: Int, hz: Int) {
        phase += 16000
        while (phase >= hz) {
            phase -= hz
            samples[size++] = value.coerceIn(-32768,32767).toShort()
            if (size==samples.size) flush()
        }
    }
    fun flush() {
        if (size==0) return
        consume(index++,emitted/16,(emitted+size)/16,samples.copyOf(size))
        emitted+=size
        size=0
    }
}

internal fun decodeSegments(source: File, active: () -> Boolean, consume: (Int,Long,Long,ByteArray)->Unit) {
    val reader = MediaExtractor()
    try {
        reader.setDataSource(source.absolutePath)
        val track = (0 until reader.trackCount).firstOrNull {
            reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
        } ?: error("未找到音轨")
        reader.selectTrack(track)
        val format = reader.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val segments = Segmenter { i,a,b,pcm -> consume(i,a,b,encodePcm16MonoWav(pcm)) }
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        fun configure(f: MediaFormat) {
            rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(rate in 4000..384000 && channels in 1..32)
            encoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            require(encoding==AudioFormat.ENCODING_PCM_16BIT || encoding==AudioFormat.ENCODING_PCM_FLOAT)
        }
        fun accept(buf: java.nio.ByteBuffer) {
            buf.order(ByteOrder.LITTLE_ENDIAN)
            val floating = encoding==AudioFormat.ENCODING_PCM_FLOAT
            while (buf.remaining() >= channels * (if (floating) 4 else 2)) {
                var sum = 0
                repeat(channels) { sum += if (floating) (buf.float.coerceIn(-1f,1f)*32767).toInt() else buf.short.toInt() }
                segments.sample(sum/channels,rate)
            }
        }
        configure(format)
        if (mime=="audio/raw") {
            val raw = java.nio.ByteBuffer.allocateDirect(256*1024)
            while(active()) {
                raw.clear()
                val n = reader.readSampleData(raw,0)
                if (n<0) break
                raw.position(0); raw.limit(n)
                accept(raw)
                reader.advance()
            }
        } else {
            val decoder = MediaCodec.createDecoderByType(mime)
            try {
                decoder.configure(format,null,null,0)
                decoder.start()
                val info = MediaCodec.BufferInfo()
                var end = false
                var idle = 0
                while(active()) {
                    check(++idle < 1500)
                    if (!end) {
                        val input = decoder.dequeueInputBuffer(10000)
                        if (input>=0) {
                            val buffer = decoder.getInputBuffer(input)!!
                            buffer.clear()
                            val n = reader.readSampleData(buffer,0)
                            end = n<0
                            decoder.queueInputBuffer(input,0,n.coerceAtLeast(0),reader.sampleTime.coerceAtLeast(0L),
                                if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                            if (!end) reader.advance()
                        }
                    }
                    val out = decoder.dequeueOutputBuffer(info,10000)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) configure(decoder.outputFormat)
                    if (out>=0) {
                        idle = 0
                        try {
                            if (info.size>0) {
                                val buf=decoder.getOutputBuffer(out)!!
                                buf.position(info.offset); buf.limit(info.offset+info.size)
                                accept(buf)
                            }
                        } finally { decoder.releaseOutputBuffer(out,false) }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            } finally { decoder.release() }
        }
        if (active()) segments.flush()
    } finally { reader.release() }
}
