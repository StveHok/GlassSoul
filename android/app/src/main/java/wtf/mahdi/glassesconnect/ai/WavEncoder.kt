package wtf.mahdi.glassesconnect.ai

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Shared PCM-to-RIFF/WAVE encoder (canonical 44-byte header, little-endian signed PCM).
 * Pure JVM implementation runnable directly in unit tests without Android stubs.
 */
object WavEncoder {
    const val WAV_HEADER_BYTES = 44

    /**
     * Wraps raw little-endian PCM bytes in a canonical 44-byte RIFF/WAVE header.
     */
    fun pcmToWav(
        pcm: ByteArray,
        sampleRate: Int = 16_000,
        channels: Int = 1,
        bitsPerSample: Int = 16,
    ): ByteArray {
        require(sampleRate > 0) { "sampleRate must be positive: $sampleRate" }
        require(channels > 0) { "channels must be positive: $channels" }
        require(bitsPerSample > 0 && bitsPerSample % 8 == 0) {
            "bitsPerSample must be a positive multiple of 8: $bitsPerSample"
        }

        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcm.size
        val chunkSize = 36 + dataSize

        val out = ByteArray(WAV_HEADER_BYTES + dataSize)
        val header = ByteBuffer.wrap(out, 0, WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        header.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        header.putInt(chunkSize)
        header.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        header.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        header.putInt(16) // PCM fmt subchunk size
        header.putShort(1) // AudioFormat = 1 (PCM)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        header.putInt(dataSize)
        System.arraycopy(pcm, 0, out, WAV_HEADER_BYTES, dataSize)
        return out
    }
}
