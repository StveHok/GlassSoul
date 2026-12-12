package wtf.mahdi.glassesconnect.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Reassembles AI image/metadata payloads streamed over the glasses voice channel (VoiceMassData).
 *
 * Device-verified on O95/M2442G1: the glasses can interleave a type=5 (IMAGE_OCR / metadata) packet
 * in the middle of a multi-packet type=3/4 JPEG transfer. Keeping independent buffers per logical
 * stream prevents interleaved metadata packets from truncating an in-progress JPEG.
 *
 * Types: 3 FIRST_IMAGE + 4 FOLLOW_IMAGE (AI photo JPEG), 5 IMAGE_OCR, 8/9/10 + 11 HD follow.
 */
class VoiceImageAssembler {
    data class Completed(val type: Int, val total: Int, val bytes: ByteArray) {
        val ext: String
            get() = when {
                bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "jpg"
                bytes.size > 3 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "png"
                else -> "bin"
            }

        val isCompletePhoto: Boolean
            get() = type == 3 && ext == "jpg" && total > 0 && bytes.size >= total
    }

    private class Buffer(val type: Int, val total: Int, val out: ByteArrayOutputStream = ByteArrayOutputStream())

    private val active = LinkedHashMap<Int, Buffer>()
    private var lastHdStreamType: Int? = null

    /** Feeds one voice-channel image/metadata packet; returns zero or more completed buffers. */
    fun feed(type: Int, data: ByteArray, onStart: ((type: Int, total: Int, content: Int) -> Unit)? = null): List<Completed> {
        val total = if (data.size >= 12) ByteBuffer.wrap(data, 6, 4).int else -1
        val content = if (data.size >= 12) ((data[10].toInt() and 255) shl 8) or (data[11].toInt() and 255) else -1
        val payload = if (data.size > 12) data.copyOfRange(12, data.size) else ByteArray(0)

        val completed = mutableListOf<Completed>()
        val targetKey: Int = when (type) {
            4 -> 3
            11 -> lastHdStreamType ?: active.keys.lastOrNull { it == 9 || it == 8 || it == 10 } ?: 3
            else -> {
                onStart?.invoke(type, total, content)
                active.remove(type)?.let { completed += Completed(it.type, it.total, it.out.toByteArray()) }
                active[type] = Buffer(type, total)
                if (type == 8 || type == 9 || type == 10) lastHdStreamType = type
                type
            }
        }

        val buf = active[targetKey] ?: return completed
        if (payload.isNotEmpty()) buf.out.write(payload)
        if (buf.total > 0 && buf.out.size() >= buf.total) {
            active.remove(targetKey)
            if (lastHdStreamType == targetKey) lastHdStreamType = null
            completed += Completed(buf.type, buf.total, buf.out.toByteArray())
        }
        return completed
    }

    /** Flushes any still-open buffers (e.g. when the voice capture stream ends). */
    fun flushAll(): List<Completed> {
        if (active.isEmpty()) return emptyList()
        val results = active.values.map { Completed(it.type, it.total, it.out.toByteArray()) }
        active.clear()
        lastHdStreamType = null
        return results
    }
}
