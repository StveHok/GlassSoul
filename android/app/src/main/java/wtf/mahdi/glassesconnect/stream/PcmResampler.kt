package wtf.mahdi.glassesconnect.stream

/**
 * Pure Kotlin s16le PCM downmixer + resampler to 16 kHz mono (what Gemini Live expects).
 * Fast 3:1 box-filter path for 48 kHz (glasses RTMP AAC output), linear interpolation fallback for other rates.
 */
object PcmResampler {
    const val TARGET_RATE = 16_000

    fun to16kMono(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        if (pcm.isEmpty() || sampleRate <= 0 || channels <= 0) return ByteArray(0)
        val frameBytes = channels * 2
        val inFrames = pcm.size / frameBytes
        if (inFrames == 0) return ByteArray(0)
        if (sampleRate == TARGET_RATE && channels == 1) return pcm.copyOf(inFrames * 2)

        val mono = ShortArray(inFrames)
        if (channels == 1) {
            for (i in 0 until inFrames) {
                mono[i] = readS16Le(pcm, i * 2)
            }
        } else if (channels == 2) {
            for (i in 0 until inFrames) {
                val o = i * 4
                val l = readS16Le(pcm, o).toInt()
                val r = readS16Le(pcm, o + 2).toInt()
                mono[i] = ((l + r) / 2).toShort()
            }
        } else {
            for (i in 0 until inFrames) {
                val base = i * frameBytes
                var sum = 0
                for (c in 0 until channels) sum += readS16Le(pcm, base + c * 2).toInt()
                mono[i] = (sum / channels).toShort()
            }
        }

        if (sampleRate == TARGET_RATE) return encodeS16Le(mono, inFrames)

        if (sampleRate == 48_000) {
            val outFrames = inFrames / 3
            if (outFrames == 0) return ByteArray(0)
            val out = ByteArray(outFrames * 2)
            for (i in 0 until outFrames) {
                val b = i * 3
                val v = (mono[b].toInt() + mono[b + 1].toInt() + mono[b + 2].toInt()) / 3
                writeS16Le(out, i * 2, v)
            }
            return out
        }

        val outFrames = ((inFrames.toLong() * TARGET_RATE) / sampleRate).toInt()
        if (outFrames == 0) return ByteArray(0)
        val out = ByteArray(outFrames * 2)
        val step = sampleRate.toDouble() / TARGET_RATE.toDouble()
        val last = inFrames - 1
        for (i in 0 until outFrames) {
            val pos = i * step
            val idx = pos.toInt().coerceAtMost(last)
            val frac = pos - idx
            val s0 = mono[idx].toInt()
            val s1 = mono[if (idx < last) idx + 1 else last].toInt()
            val v = (s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            writeS16Le(out, i * 2, v)
        }
        return out
    }

    private fun readS16Le(b: ByteArray, o: Int): Short =
        ((b[o].toInt() and 0xff) or (b[o + 1].toInt() shl 8)).toShort()

    private fun writeS16Le(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xff).toByte()
        b[o + 1] = ((v ushr 8) and 0xff).toByte()
    }

    private fun encodeS16Le(samples: ShortArray, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        for (i in 0 until count) writeS16Le(out, i * 2, samples[i].toInt())
        return out
    }
}
