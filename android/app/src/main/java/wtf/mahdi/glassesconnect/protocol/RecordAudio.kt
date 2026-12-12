package wtf.mahdi.glassesconnect.protocol

/**
 * Recording audio on the voice channel (L2 ch3), e.g. the AI Interpreter stream (RequestRecord type 3).
 * Layout (MiWearRecordHandler.N, MiWearRecordHandler.java:61-80): b1 cmd 0x43 REAL_TIME_TRANSLATION_DATA or
 * 0x44 SPEECH_HUB_DATA (VoiceMassData.java:54-58), b2 format, b3-4 big-endian length, audio from b5.
 * Device-verified 2026-11-23 for type 3: `00 43 04 00 e4` + 4 × 57-byte mSBC frames.
 */
object RecordAudio {
    const val CMD_TRANSLATION = 0x43
    const val CMD_SPEECH_HUB = 0x44

    /** Format byte (REC/b.java:31-35). */
    const val FORMAT_PCM = 1
    const val FORMAT_OPUS = 2
    const val FORMAT_MBC = 3
    const val FORMAT_MSBC = 4

    private const val HEADER = 5

    class Chunk(val format: Int, val audio: ByteArray)

    /** True when [data] is a recording-stream packet (cheap check, no copy). */
    fun isRecordAudio(data: ByteArray): Boolean =
        data.size > 1 && (data[1].toInt() and 255).let { it == CMD_TRANSLATION || it == CMD_SPEECH_HUB }

    /**
     * Audio of one packet, or null when it is not a recording packet or is too short for its header.
     * A length larger than the packet is cut to the bytes that arrived.
     */
    fun parse(data: ByteArray): Chunk? {
        if (!isRecordAudio(data) || data.size <= HEADER) return null
        val length = ((data[3].toInt() and 255) shl 8) or (data[4].toInt() and 255)
        val end = minOf(data.size, HEADER + length)
        return Chunk(data[2].toInt() and 255, data.copyOfRange(HEADER, end))
    }
}
